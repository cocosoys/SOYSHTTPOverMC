package com.github.cocosoys.mc.soyshttpovermc.web.http.handler.standalone;

import com.github.cocosoys.mc.soyshttpovermc.i18n.I18n;
import com.github.cocosoys.mc.soyshttpovermc.web.RequestStats;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.Credential;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayContext;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayFilter;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.PolicyResult;
import com.github.cocosoys.mc.soyshttpovermc.web.http.HttpRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.TrustedProxyPolicy;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpgradeTunnel;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpstreamRegistry;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsClientBridge;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsTunnel;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsTunnelMeta;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import org.bukkit.plugin.java.JavaPlugin;
import lombok.CustomLog;

import javax.net.ssl.SSLEngine;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 独立 HTTP 服务器模式：在独立端口启动 Netty HTTP 服务器，不占用 MC 端口，无需嗅探器。
 *
 * <p>与同端口嗅探模式（SocketSniffer）的区别：
 * <ul>
 *   <li>独立端口：HTTP 和 MC 完全分离，互不干扰</li>
 *   <li>无需嗅探：不修改 Spigot 的 Netty pipeline，稳定性更高</li>
 *   <li>延迟更低：直接 HTTP 编解码，无需首包嗅探判断协议类型</li>
 *   <li>不支持同端口：访问网页需使用独立端口（如 http://127.0.0.1:25565/）</li>
 * </ul>
 *
 * <p>支持 TLS（HTTPS）、网关策略链、跨服路由（通过 HttpRequestHandler）。
 */
@CustomLog
public class StandaloneHttpServer {

    private final JavaPlugin plugin;
    private final HttpRequestHandler handler;
    private final GatewayFilter gateway;
    private final RequestStats stats;
    private final int port;
    private final String host;
    private final Supplier<SSLEngine> tlsEngineSupplier;
    private final int maxBodyBytes;
    /** 上游转播路由表（WebSocket 升级隧道按前缀匹配）；为 null 时不启用 WS 隧道。 */
    private final UpstreamRegistry upstreamRegistry;
    private final TrustedProxyPolicy trustedProxyPolicy;
    private final int workerThreads;
    private final int requestQueueCapacity;

    private static final int DEFAULT_WORKER_THREADS = 4;
    private static final int DEFAULT_REQUEST_QUEUE_CAPACITY = 64;

    /**
     * 500 内部错误响应体（预编译常量；键序与 JsonWriter 输出一致：msg, code）。
     */
    private static final byte[] INTERNAL_ERROR_BODY =
            "{\"msg\":\"Internal Server Error\",\"code\":500}".getBytes(CharsetUtil.UTF_8);
    private static final byte[] SERVICE_UNAVAILABLE_BODY =
            "{\"msg\":\"Service Unavailable (standalone worker pool full)\",\"code\":503}"
                    .getBytes(CharsetUtil.UTF_8);

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private volatile boolean running = false;
    private volatile ThreadPoolExecutor requestPool;

    public StandaloneHttpServer(JavaPlugin plugin, HttpRequestHandler handler,
                                GatewayFilter gateway, RequestStats stats,
                                String host, int port,
                                Supplier<SSLEngine> tlsEngineSupplier,
                                int maxBodyBytes) {
        this(plugin, handler, gateway, stats, host, port, tlsEngineSupplier, maxBodyBytes, null);
    }

    public StandaloneHttpServer(JavaPlugin plugin, HttpRequestHandler handler,
                                GatewayFilter gateway, RequestStats stats,
                                String host, int port,
                                Supplier<SSLEngine> tlsEngineSupplier,
                                int maxBodyBytes,
                                UpstreamRegistry upstreamRegistry) {
        this(plugin, handler, gateway, stats, host, port, tlsEngineSupplier, maxBodyBytes,
                upstreamRegistry, TrustedProxyPolicy.disabled());
    }

    public StandaloneHttpServer(JavaPlugin plugin, HttpRequestHandler handler,
                                GatewayFilter gateway, RequestStats stats,
                                String host, int port,
                                Supplier<SSLEngine> tlsEngineSupplier,
                                int maxBodyBytes,
                                UpstreamRegistry upstreamRegistry,
                                TrustedProxyPolicy trustedProxyPolicy) {
        this(plugin, handler, gateway, stats, host, port, tlsEngineSupplier, maxBodyBytes,
                upstreamRegistry, trustedProxyPolicy, DEFAULT_WORKER_THREADS, DEFAULT_REQUEST_QUEUE_CAPACITY);
    }

    public StandaloneHttpServer(JavaPlugin plugin, HttpRequestHandler handler,
                                GatewayFilter gateway, RequestStats stats,
                                String host, int port,
                                Supplier<SSLEngine> tlsEngineSupplier,
                                int maxBodyBytes,
                                UpstreamRegistry upstreamRegistry,
                                TrustedProxyPolicy trustedProxyPolicy,
                                int workerThreads, int requestQueueCapacity) {
        this.plugin = plugin;
        this.handler = handler;
        this.gateway = gateway;
        this.stats = stats;
        this.host = host == null || host.isEmpty() ? "0.0.0.0" : host;
        this.port = port;
        this.tlsEngineSupplier = tlsEngineSupplier;
        this.maxBodyBytes = Math.max(1024, maxBodyBytes);
        this.upstreamRegistry = upstreamRegistry;
        this.trustedProxyPolicy = trustedProxyPolicy == null ? TrustedProxyPolicy.disabled() : trustedProxyPolicy;
        this.workerThreads = Math.max(1, workerThreads);
        this.requestQueueCapacity = Math.max(1, requestQueueCapacity);
    }

    /**
     * 启动独立 HTTP 服务器。
     */
    public void start() {
        if (running) return;
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(2);
        final AtomicInteger workerSeq = new AtomicInteger(1);
        ThreadFactory workerFactory = r -> {
            Thread t = new Thread(r, "SOYSHTTP-Standalone-Worker-" + workerSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        requestPool = new ThreadPoolExecutor(
                workerThreads, workerThreads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(requestQueueCapacity),
                workerFactory, new ThreadPoolExecutor.AbortPolicy());
        try {
            ServerBootstrap b = new ServerBootstrap();
            b.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            if (tlsEngineSupplier != null) {
                                SSLEngine engine = tlsEngineSupplier.get();
                                engine.setUseClientMode(false);
                                ch.pipeline().addLast("ssl", new SslHandler(engine));
                            }
                            ch.pipeline().addLast("codec", new HttpServerCodec());
                            ch.pipeline().addLast("aggregator", new HttpObjectAggregator(maxBodyBytes));
                            ch.pipeline().addLast("handler", new StandaloneHandler());
                        }
                    })
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .childOption(ChannelOption.SO_KEEPALIVE, true);

            ChannelFuture f = b.bind(host, port).sync();
            serverChannel = f.channel();
            running = true;
            log.infoT("log.server.standalone-started", "独立 HTTP 服务器已启动: {0}:{1} {2}", host, port, (tlsEngineSupplier != null ? " (TLS/HTTPS)" : " (HTTP)"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            shutdown();
            throw new RuntimeException(I18n.t("exception.http.server-start-failed", "启动独立 HTTP 服务器失败"), e);
        } catch (Exception e) {
            shutdown();
            throw new RuntimeException(I18n.t("exception.http.server-start-failed", "启动独立 HTTP 服务器失败"), e);
        }
    }

    /**
     * 关闭独立 HTTP 服务器。
     */
    public void shutdown() {
        running = false;
        if (serverChannel != null) {
            try {
                serverChannel.close().sync();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            serverChannel = null;
        }
        ThreadPoolExecutor pool = requestPool;
        requestPool = null;
        if (pool != null) {
            pool.shutdownNow();
            try {
                if (!pool.awaitTermination(2, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pool.shutdownNow();
            }
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
            workerGroup = null;
        }
        log.infoT("log.server.standalone-stopped", "独立 HTTP 服务器已关闭");
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        return port;
    }

    /**
     * 独立服务器的请求处理器。
     */
    private class StandaloneHandler extends ChannelInboundHandlerAdapter {

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof FullHttpRequest)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            FullHttpRequest req = (FullHttpRequest) msg;
            long t0 = System.nanoTime();
            try {
                String method = req.method().name();
                String path = req.uri();
                Map<String, String> headers = convertHeaders(req.headers());
                byte[] body = readBody(req.content());
                String clientIp = getClientIp(ctx, headers);
                boolean tls = ctx.pipeline().get(SslHandler.class) != null;

                // 网关策略链
                if (gateway != null) {
                    Credential cred = gateway.resolveCredential(headers);
                    GatewayContext gctx = new GatewayContext(method, handler.policyPath(path),
                            headers, clientIp, tls, cred, path);
                    GatewayFilter.Outcome oc = gateway.filterDetailed(gctx);
                    PolicyResult res = oc.result;
                    if (!res.isAllow()) {
                        writeResponse(ctx, res.getStatusCode(), res.getBodyBytes(),
                                res.getHeaders(), "application/json; charset=utf-8",
                                HttpUtil.isKeepAlive(req));
                        return;
                    }
                }

                // WebSocket 升级隧道：命中上游前缀则接管为长连接（与同端口嗅探路径行为一致）
                UpstreamRegistry upstreams = upstreamRegistry;
                if (upstreams != null && UpgradeTunnel.isWebSocketUpgrade(headers)) {
                    UpstreamRegistry.Route route = upstreams.match(path);
                    if (route != null && route.getTarget().isWebsocket()) {
                        startWebSocketTunnel(ctx, method, path, headers, clientIp, tls, route);
                        return;
                    }
                }

                // 业务处理：提交到独立有界工作池，避免在 Netty IO 线程同步执行 handler.handle()
                if (!ctx.channel().isActive()) {
                    return;
                }
                ThreadPoolExecutor pool = requestPool;
                if (pool == null || pool.isShutdown()) {
                    writeResponse(ctx, 503, SERVICE_UNAVAILABLE_BODY, null,
                            "application/json; charset=utf-8", false);
                    return;
                }
                boolean keepAlive = HttpUtil.isKeepAlive(req);
                ctx.channel().config().setAutoRead(false);
                try {
                    pool.execute(() -> processRequest(ctx, method, path, headers, body, keepAlive, t0));
                } catch (RejectedExecutionException e) {
                    log.warnT("log.server.standalone-concurrency-limit",
                            "独立服务器工作池已满，拒绝新请求: {0} {1}", method, path);
                    writeResponse(ctx, 503, SERVICE_UNAVAILABLE_BODY, null,
                            "application/json; charset=utf-8", false);
                }
            } catch (Throwable t) {
                log.warnT(t, "log.server.standalone-request-error", "独立服务器处理请求异常: {0}", t);
                writeResponse(ctx, 500, INTERNAL_ERROR_BODY, null,
                        "application/json; charset=utf-8", false);
            } finally {
                ReferenceCountUtil.release(req);
            }
        }

        private void processRequest(ChannelHandlerContext ctx, String method, String path,
                                    Map<String, String> headers, byte[] body,
                                    boolean keepAlive, long t0) {
            if (!ctx.channel().isActive()) {
                return;
            }
            try {
                FrameProto.HttpResponseFrame resp = handler.handle(method, path, headers, body);
                int statusCode = resp.getStatusCode();
                byte[] respBody = resp.getBody().toByteArray();
                if (!ctx.channel().isActive()) {
                    return;
                }
                writeResponse(ctx, statusCode, respBody, resp.getHeadersMap(),
                        "application/octet-stream", keepAlive);
                if (stats != null) {
                    long elapsedUs = (System.nanoTime() - t0) / 1000;
                    stats.recordRequest(method, path, statusCode, elapsedUs);
                }
            } catch (Throwable t) {
                log.warnT(t, "log.server.standalone-request-error", "独立服务器处理请求异常: {0}", t);
                if (ctx.channel().isActive()) {
                    writeResponse(ctx, 500, INTERNAL_ERROR_BODY, null,
                            "application/json; charset=utf-8", false);
                } else {
                    ctx.close();
                }
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.warnT(cause, "log.server.standalone-connection-error", "独立服务器连接异常: {0}", cause);
            ctx.close();
        }

        /**
         * 接管 WebSocket 升级：移除 HTTP 编解码器，把当前 handler 替换为裸字节 relay，
         * 交给共享的 {@link WsTunnel} 状态机完成「转发握手 → 回写 101 → 双向泵」。
         * 调用发生在客户端 eventLoop 的 channelRead 回调内。
         */
        private void startWebSocketTunnel(ChannelHandlerContext ctx, String method, String path,
                                          Map<String, String> headers, String clientIp,
                                          boolean tls, UpstreamRegistry.Route route) {
            Channel ch = ctx.channel();
            // 暂停读取，避免切换窗口期新到的字节被 HTTP codec/handler 处理
            ch.config().setAutoRead(false);
            ChannelPipeline p = ctx.pipeline();
            if (p.get("aggregator") != null) {
                try {
                    p.remove("aggregator");
                } catch (Throwable ignored) {
                }
            }
            if (p.get("codec") != null) {
                try {
                    p.remove("codec");
                } catch (Throwable ignored) {
                }
            }
            WsTunnelMeta meta = new WsTunnelMeta(tls, method, path, clientIp, headers,
                    route.getTarget(), route.getPrefix(), "handler");
            StandaloneClientBridge bridge = new StandaloneClientBridge(ch, ctx, tls);
            WsTunnel tunnel = WsTunnel.start(meta, bridge);
            // 把当前 HTTP handler 就地替换为 relay（handlerAdded 会 rebind 写回 ctx 并标记 relayInstalled）
            if (p.get("handler") != null) {
                p.replace("handler", WsTunnel.CLIENT_RELAY_NAME, new StandaloneRelayHandler(tunnel, bridge));
            } else if (p.get(WsTunnel.CLIENT_RELAY_NAME) == null) {
                p.addLast(WsTunnel.CLIENT_RELAY_NAME, new StandaloneRelayHandler(tunnel, bridge));
            }
            ch.config().setAutoRead(true);
            if (stats != null) {
                stats.recordRequest(method, path, 101, 0);
            }
        }

        private Map<String, String> convertHeaders(HttpHeaders headers) {
            Map<String, String> map = new HashMap<>();
            for (Map.Entry<String, String> e : headers) {
                map.put(e.getKey(), e.getValue());
            }
            return map;
        }

        private byte[] readBody(ByteBuf buf) {
            if (buf == null || buf.readableBytes() == 0) return new byte[0];
            byte[] bytes = new byte[buf.readableBytes()];
            buf.getBytes(buf.readerIndex(), bytes);
            return bytes;
        }

        private String getClientIp(ChannelHandlerContext ctx, Map<String, String> headers) {
            String remoteIp = "0.0.0.0";
            if (ctx.channel().remoteAddress() instanceof InetSocketAddress) {
                remoteIp = ((InetSocketAddress) ctx.channel().remoteAddress()).getAddress().getHostAddress();
            }
            return trustedProxyPolicy.resolveClientIp(remoteIp, headers);
        }

        private void writeResponse(ChannelHandlerContext ctx, int statusCode, byte[] body,
                                   Map<String, String> headers, String defaultContentType,
                                   boolean keepAlive) {
            if (!ctx.channel().isActive()) {
                return;
            }
            ByteBuf content = Unpooled.wrappedBuffer(body == null ? new byte[0] : body);
            FullHttpResponse resp = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(statusCode), content);
            boolean hasContentType = false;
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    String name = e.getKey();
                    if (name == null || name.isEmpty() || e.getValue() == null) {
                        continue;
                    }
                    if (HttpHeaderNames.CONTENT_LENGTH.toString().equalsIgnoreCase(name)
                            || HttpHeaderNames.CONNECTION.toString().equalsIgnoreCase(name)) {
                        continue;
                    }
                    resp.headers().set(name, e.getValue());
                    if (HttpHeaderNames.CONTENT_TYPE.toString().equalsIgnoreCase(name)) {
                        hasContentType = true;
                    }
                }
            }
            if (!hasContentType) {
                resp.headers().set(HttpHeaderNames.CONTENT_TYPE, defaultContentType);
            }
            resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
            resp.headers().set(HttpHeaderNames.CONNECTION, keepAlive ? "keep-alive" : "close");
            ChannelFuture future = ctx.writeAndFlush(resp);
            if (!keepAlive) {
                future.addListener(ChannelFutureListener.CLOSE);
            } else {
                future.addListener(f -> {
                    if (f.isSuccess() && ctx.channel().isActive()) {
                        // 异步业务处理期间暂停了 autoRead，写出完成后恢复读取同连接的下一请求
                        if (!ctx.channel().config().isAutoRead()) {
                            ctx.channel().config().setAutoRead(true);
                            ctx.read();
                        }
                    } else {
                        ctx.close();
                    }
                });
            }
        }
    }

    // ================================================================
    // WebSocket 客户端桥（独立服务器：core io.netty）
    // ================================================================

    private static final class StandaloneClientBridge implements WsClientBridge {

        private final Channel channel;
        private final boolean tls;
        private volatile ChannelHandlerContext writeCtx;
        private volatile boolean relayInstalled;

        StandaloneClientBridge(Channel channel, ChannelHandlerContext initial, boolean tls) {
            this.channel = channel;
            this.writeCtx = initial;
            this.tls = tls;
        }

        void rebind(ChannelHandlerContext relayCtx) {
            this.writeCtx = relayCtx;
            this.relayInstalled = true;
        }

        @Override
        public boolean isTls() {
            return tls;
        }

        @Override
        public void writeToClient(final byte[] data) {
            if (data == null || data.length == 0) {
                return;
            }
            channel.eventLoop().execute(() -> {
                ChannelHandlerContext c = writeCtx;
                if (c == null) {
                    return;
                }
                ByteBuf buf = Unpooled.wrappedBuffer(data);
                if (tls) {
                    c.writeAndFlush(buf);
                } else {
                    c.pipeline().firstContext().writeAndFlush(buf);
                }
            });
        }

        @Override
        public void closeClient() {
            channel.eventLoop().execute(channel::close);
        }

        @Override
        public void setClientAutoRead(final boolean autoRead) {
            channel.eventLoop().execute(() -> channel.config().setAutoRead(autoRead));
        }

        @Override
        public boolean isClientWritable() {
            return channel.isWritable();
        }

        @Override
        public boolean isClientActive() {
            return channel.isActive();
        }

        @Override
        public void installClientRelay(WsTunnel tunnel) {
            channel.eventLoop().execute(() -> {
                if (!relayInstalled) {
                    ChannelPipeline p = channel.pipeline();
                    StandaloneRelayHandler relay = new StandaloneRelayHandler(tunnel, this);
                    if (p.get("handler") != null) {
                        p.replace("handler", WsTunnel.CLIENT_RELAY_NAME, relay);
                    } else if (p.get(WsTunnel.CLIENT_RELAY_NAME) == null) {
                        p.addLast(WsTunnel.CLIENT_RELAY_NAME, relay);
                    }
                }
                channel.config().setAutoRead(true);
            });
        }
    }

    private static final class StandaloneRelayHandler extends ChannelInboundHandlerAdapter {

        private final WsTunnel tunnel;
        private final StandaloneClientBridge bridge;

        StandaloneRelayHandler(WsTunnel tunnel, StandaloneClientBridge bridge) {
            this.tunnel = tunnel;
            this.bridge = bridge;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            bridge.rebind(ctx);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            tunnel.onClientByteBuf((ByteBuf) msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            tunnel.onClientInactive();
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            tunnel.onClientWritabilityChanged(ctx.channel().isWritable());
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.warnT(cause, "log.upstream.ws-client-error", "客户端隧道异常: {0}", String.valueOf(cause));
            ctx.close();
        }
    }
}
