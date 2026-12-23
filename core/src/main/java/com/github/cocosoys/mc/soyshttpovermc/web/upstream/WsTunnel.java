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
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.ReferenceCountUtil;
import lombok.CustomLog;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket 升级隧道共享状态机：<b>参与握手，但不参与 WebSocket 协议</b>。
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
 *   <li>通知客户端桥把 pipeline 切成裸字节（{@link WsClientBridge#installClientRelay(WsTunnel)}）；</li>
 *   <li>双向搬运字节，带背压与关闭传播。</li>
 * </ol>
 *
 * <p>与传输层的耦合被收敛到 {@link WsClientBridge}：客户端可能是 core 内置 netty 连接、
 * 各版本 adapter 经反射操作的 relocated netty 连接，或 standalone-server 的 HTTP 连接；
 * 上游侧统一使用 core io.netty（{@link UpstreamTls#createClientSSLEngine(UpstreamTarget)} 处理自签名上游）。</p>
 */
@CustomLog
public final class WsTunnel {

    /** 隧道 relay handler 在客户端 pipeline 中的注册名。 */
    public static final String CLIENT_RELAY_NAME = "soys-upstream-ws";
    /** 上游 pipeline 的 handler 名。 */
    private static final String UPSTREAM_HANDSHAKE_NAME = "soys-upstream-handshake";
    /** 上游响应头最大字节数（防止异常上游把内存打爆）。 */
    private static final int MAX_HANDSHAKE_HEAD_BYTES = 64 * 1024;
    /** 空闲超时（秒）：双向都无数据则关闭。 */
    private static final int IDLE_SECONDS = 300;

    /** 按上游 baseUrl 统计活跃隧道数，用于 maxTunnels 限流。 */
    private static final Map<String, AtomicInteger> ACTIVE = new ConcurrentHashMap<String, AtomicInteger>();
    /** 当前活跃隧道实例（用于插件卸载/重载时统一关闭上游与客户端连接）。 */
    private static final Set<WsTunnel> ACTIVE_TUNNELS =
            Collections.newSetFromMap(new ConcurrentHashMap<WsTunnel, Boolean>());

    /** 上游侧共享 eventLoop（独立于客户端/服务端 eventLoop，避免跨版本 relocated netty 线程耦合）。 */
    private static final Object GROUP_LOCK = new Object();
    private static volatile EventLoopGroup SHARED_GROUP;

    private final WsTunnelMeta meta;
    private final WsClientBridge client;
    private final AtomicInteger counter;
    private final AtomicBoolean released = new AtomicBoolean(false);
    private final ByteArrayOutputStream headBuffer = new ByteArrayOutputStream();

    private volatile boolean handshakeDone;
    private volatile Channel upstream;

    private WsTunnel(WsTunnelMeta meta, WsClientBridge client) {
        this.meta = meta;
        this.client = client;
        UpstreamTarget target = meta.getTarget();
        this.counter = ACTIVE.computeIfAbsent(target.getBaseUrl(), k -> new AtomicInteger(0));
    }

    /**
     * 发起隧道：立即返回（建连/握手在异步回调中推进）。
     * 可在任意线程调用；失败时会向客户端写错误响应并关闭客户端连接。
     */
    public static WsTunnel start(WsTunnelMeta meta, WsClientBridge client) {
        WsTunnel tunnel = new WsTunnel(meta, client);
        ACTIVE_TUNNELS.add(tunnel);
        tunnel.connect();
        return tunnel;
    }

    // ================================================================
    // 建连
    // ================================================================

    private void connect() {
        final UpstreamTarget target = meta.getTarget();
        final int current = counter.incrementAndGet();
        if (current > target.getMaxTunnels()) {
            releaseCounter();
            log.warnT("log.upstream.ws-limit", "WebSocket 隧道数已达上限({0})，拒绝 {1}",
                    String.valueOf(target.getMaxTunnels()), meta.getCleanPath());
            writeErrorAndClose(503, "Service Unavailable", "too many tunnels");
            return;
        }

        final boolean ssl = "https".equals(target.getScheme());
        Bootstrap b = new Bootstrap()
                .group(sharedGroup())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, target.getConnectTimeoutMs())
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        if (ssl) {
                            try {
                                ch.pipeline().addLast("soys-upstream-ssl",
                                        new SslHandler(UpstreamTls.createClientSSLEngine(target)));
                            } catch (Throwable e) {
                                log.warnT(e, "log.upstream.ws-tls-fail", "构建上游 TLS 失败: {0}", String.valueOf(e));
                                ch.close();
                                return;
                            }
                        }
                        ch.pipeline().addLast(new IdleStateHandler(0, 0, IDLE_SECONDS));
                        ch.pipeline().addLast(UPSTREAM_HANDSHAKE_NAME, new UpstreamHandler());
                    }
                });

        ChannelFuture future = b.connect(target.getHost(), target.getPort());
        this.upstream = future.channel();
        future.addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                releaseCounter();
                log.warnT("log.upstream.ws-connect-fail", "上游连接失败 {0}: {1}",
                        target.authority(), String.valueOf(f.cause()));
                writeErrorAndClose(502, "Bad Gateway", "upstream connect failed");
            }
        });
    }

    private static EventLoopGroup sharedGroup() {
        EventLoopGroup g = SHARED_GROUP;
        if (g == null) {
            synchronized (GROUP_LOCK) {
                g = SHARED_GROUP;
                if (g == null) {
                    g = new NioEventLoopGroup(2, new ThreadFactory() {
                        private final AtomicInteger seq = new AtomicInteger(1);

                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "SOYS-WS-Upstream-" + seq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        }
                    });
                    SHARED_GROUP = g;
                }
            }
        }
        return g;
    }

    // ================================================================
    // 客户端回调（由各桥的 relay handler 调用）
    // ================================================================

    /** 当前是否已完成 101 握手并进入透传阶段。 */
    public boolean isHandshakeDone() {
        return handshakeDone;
    }

    /** 客户端入站 ByteBuf（core io.netty 路径：所有权转移给本隧道，不 release）。 */
    public void onClientByteBuf(ByteBuf buf) {
        if (!buf.isReadable()) {
            ReferenceCountUtil.release(buf);
            return;
        }
        Channel up = upstream;
        if (up != null && up.isActive()) {
            up.writeAndFlush(buf);
        } else {
            ReferenceCountUtil.release(buf);
            client.closeClient();
        }
    }

    /** 客户端入站字节（反射/standalone 路径：引擎自行包装为 core ByteBuf）。 */
    public void onClientBytes(byte[] data) {
        if (data == null || data.length == 0) {
            return;
        }
        Channel up = upstream;
        if (up != null && up.isActive()) {
            up.writeAndFlush(Unpooled.wrappedBuffer(data));
        } else {
            client.closeClient();
        }
    }

    /** 客户端连接断开。 */
    public void onClientInactive() {
        Channel up = upstream;
        if (up != null) {
            up.close();
        } else {
            releaseCounter();
            client.closeClient();
        }
    }

    /** 客户端可写性变化 → 通知上游暂停/恢复读。 */
    public void onClientWritabilityChanged(boolean clientWritable) {
        Channel up = upstream;
        if (up != null) {
            up.config().setAutoRead(clientWritable);
        }
    }

    // ================================================================
    // 上游握手
    // ================================================================

    private final class UpstreamHandler extends ChannelInboundHandlerAdapter {

        @Override
        public void handlerAdded(ChannelHandlerContext chCtx) {
            upstream = chCtx.channel();
        }

        @Override
        public void channelActive(ChannelHandlerContext chCtx) {
            chCtx.writeAndFlush(Unpooled.wrappedBuffer(buildHandshakeRequest(meta)));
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
                    // 透传阶段：复制为字节后交客户端桥（原 buf 在 finally 释放）
                    int n = buf.readableBytes();
                    if (n > 0) {
                        byte[] data = new byte[n];
                        buf.readBytes(data);
                        client.writeToClient(data);
                    }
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
                            meta.getCleanPath(), String.valueOf(status));
                    fail(502, "upstream rejected upgrade (status " + status + ")");
                    return;
                }

                handshakeDone = true;

                // 1) 原样回写上游 101（含 Sec-WebSocket-Accept / 选中的 Sec-WebSocket-Protocol）
                client.writeToClient(Arrays.copyOfRange(all, 0, headEnd + 4));

                // 2) 同一批字节里可能已带首帧数据，先转发
                int restStart = headEnd + 4;
                if (restStart < all.length) {
                    client.writeToClient(Arrays.copyOfRange(all, restStart, all.length));
                }

                // 3) 客户端 pipeline 切换为裸字节 relay（桥内部负责恢复 autoRead）
                installRelay();
            } finally {
                ReferenceCountUtil.release(buf);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext chCtx) {
            releaseCounter();
            client.closeClient();
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext chCtx) {
            // 上游写不动 → 暂停读客户端
            if (handshakeDone) {
                client.setClientAutoRead(chCtx.channel().isWritable());
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext chCtx, Object evt) {
            if (evt instanceof IdleStateEvent) {
                IdleStateEvent e = (IdleStateEvent) evt;
                if (e.state() == IdleState.ALL_IDLE) {
                    log.infoT("log.upstream.ws-idle", "WebSocket 隧道空闲超时关闭: {0}", meta.getCleanPath());
                    chCtx.close();
                }
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext chCtx, Throwable cause) {
            log.warnT(cause, "log.upstream.ws-upstream-error", "上游隧道异常: {0}", String.valueOf(cause));
            chCtx.close();
        }

        private void installRelay() {
            client.installClientRelay(WsTunnel.this);
            Channel up = upstream;
            if (up != null) {
                up.config().setAutoRead(true);
            }
            log.infoT("log.upstream.ws-open", "WebSocket 隧道已建立: {0} -> {1}{2}",
                    meta.getCleanPath(), meta.getTarget().origin(), meta.upstreamPath());
        }
    }

    private void fail(int status, String reason) {
        log.warnT("log.upstream.ws-fail", "WebSocket 隧道失败 {0}: {1}",
                meta.getCleanPath(), reason);
        writeErrorAndClose(status, status == 503 ? "Service Unavailable" : "Bad Gateway", reason);
        releaseCounter();
        Channel up = upstream;
        if (up != null) {
            up.close();
        }
    }

    private void releaseCounter() {
        if (released.compareAndSet(false, true)) {
            ACTIVE_TUNNELS.remove(this);
            counter.decrementAndGet();
        }
    }

    // ================================================================
    // 握手报文与错误响应
    // ================================================================

    /**
     * 构造发往上游的握手请求。
     *
     * <p>必须原样透传的头：{@code Sec-WebSocket-Key}（上游据此计算 Accept，替换后浏览器校验必失败）、
     * {@code Sec-WebSocket-Protocol}（selkies 用 {@code selkies.token.<b64>} 鉴权）、
     * {@code Sec-WebSocket-Extensions}、{@code Cookie}。</p>
     */
    public static byte[] buildHandshakeRequest(WsTunnelMeta meta) {
        UpstreamTarget t = meta.getTarget();
        StringBuilder sb = new StringBuilder(512);
        sb.append("GET ").append(meta.upstreamPathWithQuery()).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(t.getHost()).append(':').append(t.getPort()).append("\r\n");
        sb.append("Upgrade: websocket\r\n");
        sb.append("Connection: Upgrade\r\n");

        appendHeader(sb, meta, "Sec-WebSocket-Key", null);
        String version = meta.header("Sec-WebSocket-Version");
        sb.append("Sec-WebSocket-Version: ").append(version == null ? "13" : sanitize(version)).append("\r\n");
        appendHeader(sb, meta, "Sec-WebSocket-Protocol", null);
        appendHeader(sb, meta, "Sec-WebSocket-Extensions", null);
        appendHeader(sb, meta, "Cookie", null);
        appendHeader(sb, meta, "User-Agent", null);

        sb.append("Origin: ").append(t.origin()).append("\r\n");
        sb.append("X-Forwarded-For: ").append(sanitize(meta.getRemoteIp())).append("\r\n");
        sb.append("X-Forwarded-Proto: ").append(meta.isTls() ? "https" : "http").append("\r\n");
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static void appendHeader(StringBuilder sb, WsTunnelMeta meta, String name, String fallback) {
        String v = meta.header(name);
        if (v == null || v.isEmpty()) {
            v = fallback;
        }
        if (v != null && !v.isEmpty()) {
            sb.append(name).append(": ").append(sanitize(v)).append("\r\n");
        }
    }

    /** 去掉 CR/LF，防头注入。 */
    static String sanitize(String v) {
        if (v == null) {
            return "";
        }
        return v.replace("\r", "").replace("\n", "");
    }

    /** 返回 {@code \r\n\r\n} 的起始下标；未找到返回 -1。 */
    public static int indexOfHeaderEnd(byte[] data) {
        for (int i = 0; i + 3 < data.length; i++) {
            if (data[i] == '\r' && data[i + 1] == '\n' && data[i + 2] == '\r' && data[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /** 从状态行解析状态码；解析失败返回 -1。 */
    public static int parseStatusCode(String head) {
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

    /** 构造错误响应字节（JSON 错误体 + Connection: close）。 */
    public static byte[] buildErrorResponse(int status, String statusText, String reason) {
        String json = "{\"code\":" + status + ",\"msg\":\"" + sanitize(reason) + "\",\"data\":null}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n");
        sb.append("Content-Type: application/json; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        byte[] head = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[head.length + body.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(body, 0, out, head.length, body.length);
        return out;
    }

    /** 向客户端回一个错误响应并关闭连接。 */
    private void writeErrorAndClose(int status, String statusText, String reason) {
        client.writeToClient(buildErrorResponse(status, statusText, reason));
        client.closeClient();
    }

    /** 当前活跃隧道数（诊断用）。 */
    public static int activeTunnels() {
        int total = 0;
        for (AtomicInteger c : ACTIVE.values()) {
            total += c.get();
        }
        return total;
    }

    /** 插件卸载时关闭本隧道：立即释放计数、关闭上游 channel 与客户端连接（幂等）。 */
    private void closeFromShutdown() {
        releaseCounter();
        Channel up = upstream;
        if (up != null) {
            try {
                up.close();
            } catch (Throwable ignored) {
            }
        }
        try {
            client.closeClient();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 关停共享上游 eventLoop（插件卸载时调用；可被再次 start 重建）。
     *
     * <p>先主动关闭所有活跃隧道（上游 channel + 客户端桥），再同步等待共享 eventLoop 终止
     * （有界等待，避免 stop 挂死）。这样 {@code onDisable()} 返回时不会再有 SOYS-WS-Upstream 线程
     * 回调插件类，避免低版本服务端卸载插件时 ClassLoader 并发触发 CME。</p>
     */
    public static void shutdown() {
        EventLoopGroup g;
        synchronized (GROUP_LOCK) {
            g = SHARED_GROUP;
            SHARED_GROUP = null;
        }
        for (WsTunnel t : new ArrayList<WsTunnel>(ACTIVE_TUNNELS)) {
            try {
                t.closeFromShutdown();
            } catch (Throwable ignored) {
            }
        }
        ACTIVE_TUNNELS.clear();
        if (g != null) {
            io.netty.util.concurrent.Future<?> f = g.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            f.awaitUninterruptibly(3000);
            if (!f.isDone()) {
                g.shutdownNow();
                f.awaitUninterruptibly(1000);
            }
            if (!f.isDone()) {
                log.warnT("log.upstream.ws-shutdown-timeout", "WebSocket 上游 eventLoop 未在限时内终止");
            }
        }
    }
}