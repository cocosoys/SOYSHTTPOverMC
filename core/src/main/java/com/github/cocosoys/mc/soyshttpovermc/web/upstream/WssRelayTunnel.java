package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.ReferenceCountUtil;
import lombok.CustomLog;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket 升级隧道：<b>参与握手，但不参与 WebSocket 协议</b>。
 *
 * <p>这是实现上的关键取舍。WebSocket 帧的掩码是"角色规则"：客户端必须带 mask、
 * 服务端必须不带。只要中间层不改写两端的角色（浏览器仍是 client、上游仍是 server），
 * 原样搬运字节流时掩码语义天然保持，因此<b>不需要解帧重组</b>。</p>
 *
 * <p>反过来，一旦用 Netty 的 WebSocket 处理器终结握手，本层就变成了浏览器眼中的 server、
 * 上游眼中的 client，两端角色都被改写，就必须解帧→解掩码→重新加掩码。本类刻意避开这条路。</p>
 *
 * <p>因此本类只做四件事：</p>
 * <ol>
 *   <li>把浏览器的 Upgrade 请求改写必要头后发给上游（{@code Sec-WebSocket-Key} 与
 *       {@code Sec-WebSocket-Protocol} <b>必须原样</b>，改一个字节就 401 或握手失败）；</li>
 *   <li>把上游的 {@code 101} 响应头<b>原样</b>回写浏览器（{@code Sec-WebSocket-Accept}
 *       由上游计算，本层绝不自己算）；</li>
 *   <li>摘除 HTTP 嗅探器，把 pipeline 切成裸字节；</li>
 *   <li>双向搬运 {@link ByteBuf}，带背压与关闭传播。</li>
 * </ol>
 */
@CustomLog
public final class WssRelayTunnel implements UpgradeTunnel {

    /** 隧道 handler 在客户端 pipeline 中的注册名。 */
    private static final String CLIENT_RELAY_NAME = "soys-upstream-ws";
    /** 上游 pipeline 的 handler 名。 */
    private static final String UPSTREAM_HANDSHAKE_NAME = "soys-upstream-handshake";
    /** 上游响应头最大字节数（防止异常上游把内存打爆）。 */
    private static final int MAX_HANDSHAKE_HEAD_BYTES = 64 * 1024;
    /** 空闲超时（秒）：双向都无数据则关闭。 */
    private static final int IDLE_SECONDS = 300;

    /** 按上游 baseUrl 统计活跃隧道数，用于 maxTunnels 限流。 */
    private static final Map<String, AtomicInteger> ACTIVE = new ConcurrentHashMap<String, AtomicInteger>();

    @Override
    public boolean matches(String method, String path, Map<String, String> headers) {
        if (method == null || !"GET".equalsIgnoreCase(method.trim())) {
            return false;
        }
        return UpgradeTunnel.isWebSocketUpgrade(headers);
    }

    @Override
    public void start(UpgradeContext ctx) {
        final Channel client = ctx.getSnifferCtx().channel();
        // pipeline 变更与建连必须在 client 的 eventLoop 上；此处可能位于 worker 线程
        client.eventLoop().execute(() -> connect(ctx));
    }

    // ================================================================
    // 建连
    // ================================================================

    private void connect(UpgradeContext ctx) {
        UpstreamTarget target = ctx.getTarget();
        AtomicInteger counter = ACTIVE.computeIfAbsent(target.getBaseUrl(),
                k -> new AtomicInteger(0));
        int current = counter.incrementAndGet();
        if (current > target.getMaxTunnels()) {
            counter.decrementAndGet();
            log.warnT("log.upstream.ws-limit", "WebSocket 隧道数已达上限({0})，拒绝 {1}",
                    String.valueOf(target.getMaxTunnels()), ctx.getCleanPath());
            writeErrorAndClose(ctx, 503, "Service Unavailable", "too many tunnels");
            return;
        }

        boolean ssl = "https".equals(target.getScheme());
        Bootstrap b = new Bootstrap()
                .group(ctx.getSnifferCtx().channel().eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, target.getConnectTimeoutMs())
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        if (ssl) {
                            try {
                                ch.pipeline().addLast("soys-upstream-ssl", new SslHandler(buildClientEngine(target)));
                            } catch (Throwable e) {
                                log.warnT("log.upstream.ws-tls-fail", "构建上游 TLS 失败: {0}", String.valueOf(e));
                                ch.close();
                                return;
                            }
                        }
                        ch.pipeline().addLast(new IdleStateHandler(0, 0, IDLE_SECONDS));
                        ch.pipeline().addLast(UPSTREAM_HANDSHAKE_NAME, new UpstreamHandler(ctx, counter));
                    }
                });

        ChannelFuture future = b.connect(target.getHost(), target.getPort());
        future.addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                counter.decrementAndGet();
                log.warnT("log.upstream.ws-connect-fail", "上游连接失败 {0}: {1}",
                        target.authority(), String.valueOf(f.cause()));
                writeErrorAndClose(ctx, 502, "Bad Gateway", "upstream connect failed");
            }
        });
    }

    private static SSLEngine buildClientEngine(UpstreamTarget target) throws Exception {
        SSLContext sc = SSLContext.getInstance("TLS");
        if (target.isInsecureTls()) {
            sc.init(null, new TrustManager[]{TRUST_ALL}, new java.security.SecureRandom());
        } else {
            sc.init(null, null, new java.security.SecureRandom());
        }
        SSLEngine engine = sc.createSSLEngine(target.getHost(), target.getPort());
        engine.setUseClientMode(true);
        return engine;
    }

    /** 自签证书场景的信任全部实现（仅在 insecureTls=true 时使用）。 */
    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    // ================================================================
    // 上游握手
    // ================================================================

    private static final class UpstreamHandler extends ChannelInboundHandlerAdapter {

        private final UpgradeContext ctx;
        private final AtomicInteger counter;
        private final java.io.ByteArrayOutputStream headBuffer = new java.io.ByteArrayOutputStream();
        private final AtomicBoolean released = new AtomicBoolean(false);

        private boolean handshakeDone;
        private Channel channel;
        private Channel peer;
        private Sink sink;

        UpstreamHandler(UpgradeContext ctx, AtomicInteger counter) {
            this.ctx = ctx;
            this.counter = counter;
        }

        void bindPeer(Channel peer, Sink sink) {
            this.peer = peer;
            this.sink = sink;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext chCtx) {
            this.channel = chCtx.channel();
        }

        @Override
        public void channelActive(ChannelHandlerContext chCtx) {
            chCtx.writeAndFlush(Unpooled.wrappedBuffer(buildHandshakeRequest(ctx)));
        }

        @Override
        public void channelRead(ChannelHandlerContext chCtx, Object msg) {
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            ByteBuf buf = (ByteBuf) msg;
            try {
                if (handshakeDone) {
                    // 透传阶段：所有权转移给客户端，不 release
                    forwardToClient(buf);
                    return;
                }

                byte[] chunk = new byte[buf.readableBytes()];
                buf.readBytes(chunk);
                headBuffer.write(chunk, 0, chunk.length);

                if (headBuffer.size() > MAX_HANDSHAKE_HEAD_BYTES) {
                    fail(502, "upstream handshake head too large");
                    return;
                }

                byte[] all = headBuffer.toByteArray();
                int headEnd = indexOfHeaderEnd(all);
                if (headEnd < 0) {
                    return; // 头还没收全，继续等
                }

                String head = new String(all, 0, headEnd, StandardCharsets.US_ASCII);
                int status = parseStatusCode(head);
                if (status != 101) {
                    log.warnT("log.upstream.ws-reject", "上游拒绝升级 {0}: status={1}",
                            ctx.getCleanPath(), String.valueOf(status));
                    fail(502, "upstream rejected upgrade (status " + status + ")");
                    return;
                }

                handshakeDone = true;

                // 1) 原样回写上游 101（含 Sec-WebSocket-Accept / 选中的 Sec-WebSocket-Protocol）
                ByteBuf respHead = Unpooled.wrappedBuffer(Arrays.copyOfRange(all, 0, headEnd + 4));
                ctx.writeToClient(respHead);

                // 2) 同一批字节里可能已带首帧数据，先转发
                int restStart = headEnd + 4;
                if (restStart < all.length) {
                    ByteBuf rest = Unpooled.wrappedBuffer(Arrays.copyOfRange(all, restStart, all.length));
                    forwardToClient(rest);
                }

                // 3) 摘除 HTTP 嗅探器，切成裸字节
                installRelay();
            } finally {
                // 握手阶段已把字节读进 headBuffer，原 buf 可以释放；
                // 透传阶段已在上面 return，不会走到这里
                if (!handshakeDone) {
                    ReferenceCountUtil.release(buf);
                }
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext chCtx) {
            releaseCounter();
            if (peer != null) {
                peer.close();
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext chCtx) {
            // 上游写不动 → 暂停读客户端
            if (peer != null) {
                peer.config().setAutoRead(chCtx.channel().isWritable());
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext chCtx, Object evt) {
            if (evt instanceof IdleStateEvent) {
                IdleStateEvent e = (IdleStateEvent) evt;
                if (e.state() == IdleState.ALL_IDLE) {
                    log.infoT("log.upstream.ws-idle", "WebSocket 隧道空闲超时关闭: {0}", ctx.getCleanPath());
                    chCtx.close();
                }
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext chCtx, Throwable cause) {
            log.warnT("log.upstream.ws-upstream-error", "上游隧道异常: {0}", String.valueOf(cause));
            chCtx.close();
        }

        private void forwardToClient(ByteBuf buf) {
            if (sink == null) {
                buf.release();
                return;
            }
            sink.write(buf);
        }

        private void installRelay() {
            ChannelPipeline p = ctx.getSnifferCtx().pipeline();
            RelayHandler relay = new RelayHandler(channel, ctx.isTls(), this);
            if (p.get(ctx.getHandlerName()) != null) {
                p.replace(ctx.getHandlerName(), CLIENT_RELAY_NAME, relay);
            } else {
                p.addLast(CLIENT_RELAY_NAME, relay);
            }
            // 切换完成后再恢复读取，避免窗口期丢字节
            ctx.getSnifferCtx().channel().config().setAutoRead(true);
            channel.config().setAutoRead(true);
            log.infoT("log.upstream.ws-open", "WebSocket 隧道已建立: {0} -> {1}{2}",
                    ctx.getCleanPath(), ctx.getTarget().origin(), ctx.upstreamPath());
        }

        private void fail(int status, String reason) {
            log.warnT("log.upstream.ws-fail", "WebSocket 隧道失败 {0}: {1}",
                    ctx.getCleanPath(), reason);
            writeErrorAndClose(ctx, status, status == 503 ? "Service Unavailable" : "Bad Gateway", reason);
            releaseCounter();
            if (channel != null) {
                channel.close();
            }
        }

        private void releaseCounter() {
            if (released.compareAndSet(false, true)) {
                counter.decrementAndGet();
            }
        }
    }

    // ================================================================
    // 客户端侧透传
    // ================================================================

    /**
     * 客户端写出口。{@code replace} 之后 snifferCtx 失效，因此在 relay 的
     * {@code handlerAdded} 中把 ctx 换成本 relay 的 ctx（位置相同，出站路径一致）。
     */
    private static final class Sink {
        private volatile boolean tls;
        private volatile ChannelHandlerContext ctx;

        Sink(ChannelHandlerContext initial, boolean tls) {
            this.tls = tls;
            this.ctx = initial;
        }

        void rebind(ChannelHandlerContext newCtx) {
            this.ctx = newCtx;
        }

        void write(ByteBuf buf) {
            ChannelHandlerContext c = ctx;
            if (c == null) {
                buf.release();
                return;
            }
            if (tls) {
                c.writeAndFlush(buf);
            } else {
                c.pipeline().firstContext().writeAndFlush(buf);
            }
        }
    }

    private static final class RelayHandler extends ChannelInboundHandlerAdapter {

        private final Channel upstream;
        private final boolean tls;
        private final UpstreamHandler upstreamHandler;
        private final Sink sink;

        RelayHandler(Channel upstream, boolean tls, UpstreamHandler upstreamHandler) {
            this.upstream = upstream;
            this.tls = tls;
            this.upstreamHandler = upstreamHandler;
            this.sink = new Sink(null, tls);
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            sink.rebind(ctx);
            upstreamHandler.bindPeer(ctx.channel(), sink);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            if (!upstream.isActive()) {
                ReferenceCountUtil.release(msg);
                ctx.close();
                return;
            }
            upstream.writeAndFlush(msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            upstream.close();
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            // 客户端写不动 → 暂停读上游
            upstream.config().setAutoRead(ctx.channel().isWritable());
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.warnT("log.upstream.ws-client-error", "客户端隧道异常: {0}", String.valueOf(cause));
            ctx.close();
        }
    }

    // ================================================================
    // 握手报文
    // ================================================================

    /**
     * 构造发往上游的握手请求。
     *
     * <p>必须原样透传的头：{@code Sec-WebSocket-Key}（上游据此计算 Accept，替换后浏览器校验必失败）、
     * {@code Sec-WebSocket-Protocol}（selkies 用 {@code selkies.token.<b64>} 鉴权）、
     * {@code Sec-WebSocket-Extensions}、{@code Cookie}。</p>
     */
    static byte[] buildHandshakeRequest(UpgradeContext ctx) {
        UpstreamTarget t = ctx.getTarget();
        StringBuilder sb = new StringBuilder(512);
        sb.append("GET ").append(ctx.upstreamPathWithQuery()).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(t.getHost()).append(':').append(t.getPort()).append("\r\n");
        sb.append("Upgrade: websocket\r\n");
        sb.append("Connection: Upgrade\r\n");

        appendHeader(sb, ctx, "Sec-WebSocket-Key", null);
        String version = ctx.header("Sec-WebSocket-Version");
        sb.append("Sec-WebSocket-Version: ").append(version == null ? "13" : sanitize(version)).append("\r\n");
        appendHeader(sb, ctx, "Sec-WebSocket-Protocol", null);
        appendHeader(sb, ctx, "Sec-WebSocket-Extensions", null);
        appendHeader(sb, ctx, "Cookie", null);
        appendHeader(sb, ctx, "User-Agent", null);

        sb.append("Origin: ").append(t.origin()).append("\r\n");
        sb.append("X-Forwarded-For: ").append(sanitize(ctx.getRemoteIp())).append("\r\n");
        sb.append("X-Forwarded-Proto: ").append(ctx.isTls() ? "https" : "http").append("\r\n");
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static void appendHeader(StringBuilder sb, UpgradeContext ctx, String name, String fallback) {
        String v = ctx.header(name);
        if (v == null || v.isEmpty()) {
            v = fallback;
        }
        if (v != null && !v.isEmpty()) {
            sb.append(name).append(": ").append(sanitize(v)).append("\r\n");
        }
    }

    /** 去掉 CR/LF，防头注入。 */
    private static String sanitize(String v) {
        if (v == null) {
            return "";
        }
        return v.replace("\r", "").replace("\n", "");
    }

    /** 返回 {@code \r\n\r\n} 的起始下标；未找到返回 -1。 */
    static int indexOfHeaderEnd(byte[] data) {
        for (int i = 0; i + 3 < data.length; i++) {
            if (data[i] == '\r' && data[i + 1] == '\n' && data[i + 2] == '\r' && data[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /** 从状态行解析状态码；解析失败返回 -1。 */
    static int parseStatusCode(String head) {
        if (head == null) {
            return -1;
        }
        int firstLineEnd = head.indexOf("\r\n");
        String line = firstLineEnd > 0 ? head.substring(0, firstLineEnd) : head;
        // 形如 "HTTP/1.1 101 Switching Protocols"
        int sp1 = line.indexOf(' ');
        if (sp1 < 0) {
            return -1;
        }
        int sp2 = line.indexOf(' ', sp1 + 1);
        String codeStr = sp2 > 0 ? line.substring(sp1 + 1, sp2) : line.substring(sp1 + 1);
        try {
            return Integer.parseInt(codeStr.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 向浏览器回一个错误响应并关闭连接。 */
    static void writeErrorAndClose(UpgradeContext ctx, int status, String statusText, String reason) {
        String json = "{\"code\":" + status + ",\"msg\":\"" + sanitize(reason) + "\",\"data\":null}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n");
        sb.append("Content-Type: application/json; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        byte[] head = sb.toString().getBytes(StandardCharsets.US_ASCII);
        ByteBuf out = Unpooled.buffer(head.length + body.length);
        out.writeBytes(head);
        out.writeBytes(body);
        ctx.writeToClient(out);
        ctx.getSnifferCtx().channel().close();
    }

    /** 当前活跃隧道数（诊断用）。 */
    public static int activeTunnels() {
        int total = 0;
        for (AtomicInteger c : ACTIVE.values()) {
            total += c.get();
        }
        return total;
    }
}
