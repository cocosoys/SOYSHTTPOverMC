package com.github.cocosoys.mc.soyshttpovermc.web.http.sniffer;

import com.github.cocosoys.mc.soyshttpovermc.web.ApiRequestContext;
import com.github.cocosoys.mc.soyshttpovermc.web.MimeTypes;
import com.github.cocosoys.mc.soyshttpovermc.web.RequestStats;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.Credential;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayContext;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayFilter;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.PolicyResult;
import com.github.cocosoys.mc.soyshttpovermc.web.http.HttpRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.TrustedProxyPolicy;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpgradeTunnel;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpstreamRegistry;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsClientBridge;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsTunnel;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsTunnelMeta;
import com.github.cocosoys.mc.soyshttpovermc.util.HttpFrames;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;
import lombok.CustomLog;

import javax.net.ssl.SSLEngine;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Netty 同端口嗅探器抽象基类（纯反射 + JDK 动态代理，版本无关）。
 *
 * <p>把 v1_7 已验证的「父 Channel 注入 ParentInjector → 子连接 pipeline 注入首包嗅探 →
 * 明文 HTTP / TLS / MC 三分流」整套机制固化在 core，版本子类只需提供：</p>
 * <ul>
 *   <li>{@link #nettyPackagePrefix()}：服务端 netty 类名前缀
 *       （1.7 = {@code net.minecraft.util.io.netty.}（relocate）；1.16+ = {@code io.netty.}）；</li>
 *   <li>{@link #locateListenerChannels()}：定位父 ServerChannel 的 ChannelFuture 列表
 *       （各版本经自己的 SocketSnifferAdapter 反射 NMS 取得）；</li>
 *   <li>{@link #logTag()}：日志前缀（如 {@code "v1_20"}）。</li>
 * </ul>
 *
 * <p>协议解析、响应构建、网关策略链全部复用 core（{@link HttpByteProtocol} /
 * {@link HttpRequestHandler} / {@link GatewayFilter}）；仅传输层（pipeline 挂接 / 写回）经反射完成。</p>
 */
@CustomLog
public abstract class AbstractNettyHttpSniffer {

    // 模式常量
    protected static final int MODE_UNKNOWN = 0;
    protected static final int MODE_MC = 1;
    protected static final int MODE_HTTP_PLAIN = 2;
    protected static final int MODE_HTTP_TLS = 3;
    /** 已升级为 WebSocket 隧道（后续由 relay 接管，嗅探器 proxy 已被替换）。 */
    protected static final int MODE_WS = 4;

    private static final String NAME_INJECTOR = "soys-parent-injector";
    private static final String NAME_SNIFFER = "soys-http-sniffer";
    private static final String NAME_SSL = "soys-ssl";
    /** 握手完成后在客户端 pipeline 中的 relay 名（与 core WsTunnel.CLIENT_RELAY_NAME 一致）。 */
    private static final String NAME_RELAY = WsTunnel.CLIENT_RELAY_NAME;

    /**
     * 判定为 HTTP 后要摘除的 MC 协议 handler 名（1.7.10：timeout/legacy_query/splitter/decoder/prepender/encoder；
     * 高版本同名或由本人按名容错忽略）。
     *
     * <p>刻意保留 {@code packet_handler}（NetworkManager 等）：HTTP/WS 连接由嗅探器/relay 吞掉全部入站字节，
     * MC handler 收不到任何数据；保留它可让 channelInactive 继续完成 MC 侧连接清理（ServerConnection 追踪等）。</p>
     */
    private static final String[] MC_HANDLER_NAMES = {
            "timeout", "legacy_query", "splitter", "decoder", "prepender", "encoder"
    };

    // ===== netty Class 缓存（按类加载器隔离；子类各自静态加载） =====
    private volatile Class<?> C_PIPELINE;
    private volatile Class<?> C_CTX;
    private volatile Class<?> C_CHANNEL;
    private volatile Class<?> C_BYTEBUF;
    private volatile Class<?> C_UNPOOLED;
    private volatile Class<?> C_INBOUND;
    private volatile Class<?> C_HANDLER;
    private volatile Class<?> C_SSLHANDLER;
    private volatile Class<?> C_CFLISTENER;
    private volatile Class<?> C_GFLISTENER;
    private volatile ClassLoader nettyLoader;

    // ===== core 依赖 =====
    protected final HttpSnifferDeps deps;
    private final HttpRequestHandler handler;
    private final BooleanSupplier ready;
    private final RequestStats stats;
    private final GatewayFilter gateway;
    private final Supplier<SSLEngine> tlsEngineSupplier;
    private final boolean trustProxy;
    private final TrustedProxyPolicy trustedProxyPolicy;
    private final int maxBodyBytes;
    private final int keepAliveIdleSeconds;
    /** 上游转播路由表（WebSocket 升级隧道用）；为 null 时仅做普通 HTTP 处理。 */
    private final UpstreamRegistry upstreamRegistry;

    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService idleExecutor;
    private final List<Object> installedParents = new ArrayList<>();
    /** 已判定为 HTTP/TLS 的客户端 channel（reflection Object）；卸载时只关闭这些连接，不动正常 MC 连接。 */
    private final Set<Object> activeHttpChannels =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<Object, Boolean>());
    private final AtomicBoolean mcHandlersLogged = new AtomicBoolean(false);

    /**
     * 每连接嗅探状态（由 JDK Proxy 的 InvocationHandler 持有）。
     */
    protected static final class SnifferState {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        int mode = MODE_UNKNOWN;
        boolean httpHandled = false;
        ScheduledFuture<?> idleFuture;
        /** WebSocket 隧道（选定上游前缀后非空；此后到达嗅探器的字节直接喂给隧道）。 */
        volatile WsTunnel wsTunnel;
        /** 当前有效的客户端写回 ctx（relay 安装前为嗅探器 ctx，安装后在 relay 的 handlerAdded 中更新；仅客户端 eventLoop 线程读写）。 */
        Object activeWriteCtx;
    }

    protected AbstractNettyHttpSniffer(HttpSnifferDeps deps) {
        this.deps = deps;
        this.handler = deps.handler();
        this.ready = deps.ready();
        this.stats = deps.stats();
        this.gateway = deps.gateway();
        this.tlsEngineSupplier = deps.tlsEngineSupplier();
        this.trustProxy = deps.trustProxy();
        this.trustedProxyPolicy = deps.trustedProxyPolicy();
        this.maxBodyBytes = deps.maxBody();
        this.keepAliveIdleSeconds = Math.max(1, deps.keepAliveIdleSeconds());
        this.upstreamRegistry = deps.upstreamRegistry();
        String tag = logTag();
        int concurrency = Math.max(1, deps.httpConcurrency());
        int queue = Math.max(1, deps.httpQueue());
        this.executor = new ThreadPoolExecutor(concurrency, concurrency, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(queue),
                r -> {
                    Thread t = new Thread(r, "HTTP-Over-MC-Sniffer-" + tag);
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.idleExecutor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "HTTP-Over-MC-Idle-" + tag);
            t.setDaemon(true);
            return t;
        });
    }

    // ===== 子类钩子 =====

    /** 服务端 netty 类名前缀（末尾带点）：1.7 = {@code "net.minecraft.util.io.netty."}；1.16+ = {@code "io.netty."}。 */
    protected abstract String nettyPackagePrefix();

    /** 日志标签（如 {@code "v1_20"}），用于线程名与日志前缀。 */
    protected abstract String logTag();

    /** 定位父 ServerChannel 的 ChannelFuture 列表（子类经自己的 SocketSnifferAdapter 反射 NMS 取得）。 */
    protected abstract List<?> locateListenerChannels();

    // ===== 安装 / 卸载 =====

    /**
     * 定位父 ServerChannel 并在其 pipeline 前插 ParentInjector。
     *
     * @return 安装句柄（本实例）；失败抛异常由调用方回退内置嗅探器
     */
    public Object install() throws Exception {
        loadNettyClasses();
        Object serverChannel = findServerChannel();
        if (serverChannel == null) {
            throw new IllegalStateException("无法定位服务端 ServerChannel（netty 反射桥安装失败，" + logTag() + "）");
        }
        Object pipeline = pipeline(serverChannel);
        Object injector = createParentInjectorProxy();
        findMethod(pipeline.getClass(), "addFirst", String.class, C_HANDLER)
                .invoke(pipeline, NAME_INJECTOR, injector);
        installedParents.add(serverChannel);
        log.infoT("log.adapter." + logTag().replace(".", "") + ".installed",
                "[adapter/{0}] 已在父 ServerChannel 上安装同端口嗅探器（netty 反射桥）", logTag());
        return this;
    }

    public void uninstall() {
        for (Object parent : installedParents) {
            try {
                Object pipe = pipeline(parent);
                findMethod(pipe.getClass(), "remove", String.class).invoke(pipe, NAME_INJECTOR);
            } catch (Throwable ignored) {
            }
        }
        installedParents.clear();
        // 关闭已判定为 HTTP/TLS 的客户端 channel（仅这些连接，不动正常 MC 连接）
        for (Object ch : new ArrayList<Object>(activeHttpChannels)) {
            try {
                Object future = findMethod(ch.getClass(), "close").invoke(ch);
                try {
                    findMethod(future.getClass(), "awaitUninterruptibly", long.class).invoke(future, 1000L);
                } catch (Throwable ignored) {
                }
            } catch (Throwable ignored) {
            }
        }
        activeHttpChannels.clear();
        executor.shutdownNow();
        idleExecutor.shutdownNow();
        awaitExecutorTermination(executor, 2000);
        awaitExecutorTermination(idleExecutor, 1000);
    }

    private static void awaitExecutorTermination(java.util.concurrent.ExecutorService ex, long timeoutMs) {
        try {
            if (!ex.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)) {
                ex.shutdownNow();
                ex.awaitTermination(1000, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ex.shutdownNow();
        }
    }

    // ===== 定位父 ServerChannel =====

    private Object findServerChannel() throws Exception {
        List<?> futures = locateListenerChannels();
        for (Object f : futures) {
            if (f == null) {
                continue;
            }
            try {
                Object ch = findMethod(f.getClass(), "channel").invoke(f);
                if (ch != null && C_CHANNEL.isInstance(ch)
                        && Boolean.TRUE.equals(findMethod(ch.getClass(), "isActive").invoke(ch))) {
                    log.infoT("log.adapter." + logTag().replace(".", "") + ".parent-channel-found",
                            "[adapter/{0}] 定位父 ServerChannel 成功: {1}", logTag(), ch.getClass().getName());
                    return ch;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 反射查找方法并强制可访问（netty 实现类多为 package-private，需 setAccessible 才能 invoke）。
     */
    protected static java.lang.reflect.Method findMethod(Class<?> owner, String name, Class<?>... types)
            throws NoSuchMethodException {
        java.lang.reflect.Method m;
        try {
            m = owner.getMethod(name, types);
        } catch (NoSuchMethodException e) {
            m = owner.getDeclaredMethod(name, types);
        }
        m.setAccessible(true);
        return m;
    }

    // ===== netty 类加载（前缀由子类提供） =====

    private synchronized void loadNettyClasses() throws Exception {
        if (C_INBOUND != null) {
            return;
        }
        String n = nettyPackagePrefix();
        C_PIPELINE = Class.forName(n + "channel.ChannelPipeline");
        C_CTX = Class.forName(n + "channel.ChannelHandlerContext");
        C_CHANNEL = Class.forName(n + "channel.Channel");
        C_BYTEBUF = Class.forName(n + "buffer.ByteBuf");
        C_UNPOOLED = Class.forName(n + "buffer.Unpooled");
        C_INBOUND = Class.forName(n + "channel.ChannelInboundHandler");
        C_HANDLER = Class.forName(n + "channel.ChannelHandler");
        C_SSLHANDLER = Class.forName(n + "handler.ssl.SslHandler");
        C_CFLISTENER = Class.forName(n + "channel.ChannelFutureListener");
        C_GFLISTENER = Class.forName(n + "util.concurrent.GenericFutureListener");
        nettyLoader = C_INBOUND.getClassLoader();
    }

    // ===== JDK Proxy：父 Channel ParentInjector =====

    private Object createParentInjectorProxy() {
        return Proxy.newProxyInstance(nettyLoader, new Class<?>[]{C_INBOUND}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                if ("channelRead".equals(name)) {
                    Object ctx = args[0];
                    Object msg = args[1];
                    try {
                        if (C_CHANNEL.isInstance(msg)) {
                            Object childPipe = findMethod(msg.getClass(), "pipeline").invoke(msg);
                            Object childSniffer = createChildSnifferProxy();
                            findMethod(childPipe.getClass(), "addFirst", String.class, C_HANDLER)
                                    .invoke(childPipe, NAME_SNIFFER, childSniffer);
                        }
                        fireChannelRead(ctx, msg);
                    } catch (Throwable t) {
                        log.warnT(t, "log.adapter." + logTag().replace(".", "") + ".parent-inject-failed",
                                "[adapter/{0}] ParentInjector.channelRead 异常", logTag(), t);
                    }
                } else if (isForwardableLifecycle(name) || "exceptionCaught".equals(name)) {
                    // 父代理同样必须全量透传生命周期事件（channelRegistered / channelActive / channelReadComplete 等），
                    // 否则挂在父 pipeline 首位的代理会吞掉后续事件，影响 accept 链路的初始化。
                    try {
                        fireLifecycle(args[0], name, args);
                    } catch (Throwable t) {
                        log.warnT(t, "log.adapter." + logTag().replace(".", "") + ".parent-inject-failed",
                                "[adapter/{0}] ParentInjector.{1} 透传异常", logTag(), name, t);
                    }
                }
                return null;
            }
        });
    }

    // ===== JDK Proxy：子连接 HttpSniffer =====

    private Object createChildSnifferProxy() {
        SnifferState st = new SnifferState();
        return Proxy.newProxyInstance(nettyLoader, new Class<?>[]{C_INBOUND}, new HttpSnifferInvoker(st));
    }

    /**
     * 可由 JDK Proxy 按名反射转发的 ChannelInboundHandler 生命周期事件。
     * 这些事件的默认语义都是「继续 fire 给 pipeline 中的下一个 handler」，
     * 代理若直接返回 null 会把事件链掐断（1.7.10 的 ServerConnectionChannel 就是在
     * channelRegistered 里挂载 MC 全部 handler 的）。
     */
    private static boolean isForwardableLifecycle(String name) {
        return "channelRegistered".equals(name)
                || "channelUnregistered".equals(name)
                || "channelActive".equals(name)
                || "channelInactive".equals(name)
                || "channelReadComplete".equals(name)
                || "channelWritabilityChanged".equals(name)
                || "userEventTriggered".equals(name);
    }

    /**
     * 经反射把一次生命周期事件按原名 fire 给下一个 handler。
     * 参数类型需与 netty 方法签名严格匹配（exceptionCaught 固定为 Throwable，userEventTriggered 固定为 Object）。
     */
    private static void fireLifecycle(Object ctx, String name, Object[] args) throws Exception {
        if ("channelRegistered".equals(name)) {
            findMethod(ctx.getClass(), "fireChannelRegistered").invoke(ctx);
        } else if ("channelUnregistered".equals(name)) {
            findMethod(ctx.getClass(), "fireChannelUnregistered").invoke(ctx);
        } else if ("channelActive".equals(name)) {
            findMethod(ctx.getClass(), "fireChannelActive").invoke(ctx);
        } else if ("channelInactive".equals(name)) {
            findMethod(ctx.getClass(), "fireChannelInactive").invoke(ctx);
        } else if ("channelReadComplete".equals(name)) {
            findMethod(ctx.getClass(), "fireChannelReadComplete").invoke(ctx);
        } else if ("channelWritabilityChanged".equals(name)) {
            findMethod(ctx.getClass(), "fireChannelWritabilityChanged").invoke(ctx);
        } else if ("userEventTriggered".equals(name)) {
            findMethod(ctx.getClass(), "fireUserEventTriggered", Object.class).invoke(ctx, args[1]);
        } else if ("exceptionCaught".equals(name)) {
            findMethod(ctx.getClass(), "fireExceptionCaught", Throwable.class).invoke(ctx, (Throwable) args[1]);
        }
    }

    private final class HttpSnifferInvoker implements InvocationHandler {
        private final SnifferState st;

        HttpSnifferInvoker(SnifferState st) {
            this.st = st;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            try {
                if ("channelRead".equals(name)) {
                    onChannelRead((Object) args[0], (Object) args[1]);
                } else if ("channelInactive".equals(name)) {
                    cancelIdle();
                    st.buf = null;
                    try {
                        activeHttpChannels.remove(channel(args[0]));
                    } catch (Throwable ignored) {
                    }
                    WsTunnel tunnel = st.wsTunnel;
                    if (tunnel != null) {
                        // 握手阶段（relay 尚未安装）客户端就断开：通知隧道关闭上游
                        tunnel.onClientInactive();
                    }
                    fireLifecycle(args[0], name, args);
                } else if ("exceptionCaught".equals(name)) {
                    if (st.mode == MODE_MC) {
                        Object ctx = args[0];
                        findMethod(ctx.getClass(), "fireExceptionCaught", Throwable.class)
                                .invoke(ctx, (Throwable) args[1]);
                    } else {
                        closeChannel((Object) args[0]);
                    }
                } else if ("channelWritabilityChanged".equals(name)) {
                    WsTunnel tunnel = st.wsTunnel;
                    if (tunnel != null) {
                        Object ch = channel(args[0]);
                        boolean writable = Boolean.TRUE.equals(findMethod(ch.getClass(), "isWritable").invoke(ch));
                        tunnel.onClientWritabilityChanged(writable);
                    }
                    fireLifecycle(args[0], name, args);
                } else if (isForwardableLifecycle(name)) {
                    // 子代理全量生命周期透传：channelRegistered / channelActive / channelReadComplete 等
                    // 必须按默认语义继续 fire 给下一个 handler（1.7.10 的 MC handler 链正是在
                    // channelRegistered → ServerConnectionChannel.initChannel 时挂载的）。
                    fireLifecycle(args[0], name, args);
                }
            } catch (Throwable t) {
                log.warnT(t, "log.adapter." + logTag().replace(".", "") + ".callback-failed",
                        "[adapter/{0}] HttpSniffer 回调异常({1})", logTag(), name, t);
                try {
                    closeChannel((Object) args[0]);
                } catch (Throwable ignored) {
                }
            }
            return null;
        }

        // ===== 核心：嗅探首包三分流 =====

        private void onChannelRead(Object ctx, Object msg) throws Exception {
            // WebSocket 隧道已选定：relay 安装前的窗口期（或尚未替换 handler 时）字节直接喂给隧道
            WsTunnel tunnel = st.wsTunnel;
            if (tunnel != null) {
                if (C_BYTEBUF.isInstance(msg)) {
                    byte[] b = toBytes(msg);
                    release(msg);
                    tunnel.onClientBytes(b);
                } else {
                    release(msg);
                }
                return;
            }
            if (st.mode == MODE_MC) {
                fireChannelRead(ctx, msg);
                return;
            }
            if (st.httpHandled) {
                release(msg);
                return;
            }
            if (!C_BYTEBUF.isInstance(msg)) {
                fireChannelRead(ctx, msg);
                return;
            }
            byte[] in = toBytes(msg);
            release(msg);
            if (st.buf == null) {
                st.buf = new ByteArrayOutputStream(1024);
            }
            st.buf.write(in, 0, in.length);
            cancelIdle();

            if (st.mode == MODE_UNKNOWN) {
                int c = classify(st.buf);
                switch (c) {
                    case MODE_HTTP_TLS:
                        st.mode = MODE_HTTP_TLS;
                        activeHttpChannels.add(channel(ctx));
                        removeMcHandlers(ctx);
                        upgradeToTls(ctx);
                        return;
                    case MODE_MC:
                        switchToMc(ctx);
                        return;
                    case MODE_HTTP_PLAIN:
                        st.mode = MODE_HTTP_PLAIN;
                        activeHttpChannels.add(channel(ctx));
                        removeMcHandlers(ctx);
                        break;
                    default:
                        if (st.buf.size() > 64 * 1024) {
                            switchToMc(ctx);
                        }
                        return;
                }
            }

            if (st.mode == MODE_HTTP_PLAIN || st.mode == MODE_HTTP_TLS) {
                byte[] all = st.buf.toByteArray();
                HttpByteProtocol.ParsedRequest parsed = HttpByteProtocol.tryParseHttp(all, 0, all.length);
                if (parsed == null) {
                    if (st.buf.size() > maxBodyBytes + 1024 * 1024) {
                        writeRaw(ctx, st, "Payload Too Large", 413, st.mode == MODE_HTTP_TLS);
                    }
                    return;
                }
                st.buf = null;
                st.httpHandled = true;
                setAutoRead(ctx, false);
                final boolean tls = st.mode == MODE_HTTP_TLS;
                try {
                    executor.submit(() -> handleHttp(ctx, st, parsed, tls));
                } catch (RejectedExecutionException e) {
                    log.warnT("log.adapter." + logTag().replace(".", "") + ".concurrent-limit",
                            "[adapter/{0}] HTTP 并发已达上限，拒绝新请求: {1} {2}", logTag(), parsed.method, parsed.path);
                    writeRaw(ctx, st, "Service Unavailable (HTTP concurrency limit)", 503, tls);
                    st.httpHandled = false;
                    setAutoRead(ctx, true);
                }
            }
        }

        /**
         * 判定为 HTTP 后摘除 MC 协议 handler（按名容错；保留 packet_handler 以便 channelInactive 仍能完成 MC 侧清理）。
         * 必须在判定 HTTP 的同一 eventLoop 回调内调用（此时 pipeline 变更无并发）。
         */
        private void removeMcHandlers(Object ctx) {
            List<String> removed = new ArrayList<String>();
            try {
                Object pipe = channelPipeline(ctx);
                for (String h : MC_HANDLER_NAMES) {
                    try {
                        Object existing = findMethod(pipe.getClass(), "get", String.class).invoke(pipe, h);
                        if (existing != null) {
                            findMethod(pipe.getClass(), "remove", String.class).invoke(pipe, h);
                            removed.add(h);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            if (!removed.isEmpty()) {
                String list = String.join(", ", removed);
                if (mcHandlersLogged.compareAndSet(false, true)) {
                    log.infoT("log.sniffer.mc-handlers-removed",
                            "判定为 HTTP/TLS，已摘除 MC pipeline handlers: {0}", list);
                } else {
                    log.debugT("log.sniffer.mc-handlers-removed",
                            "判定为 HTTP/TLS，已摘除 MC pipeline handlers: {0}", list);
                }
            }
        }

        private void upgradeToTls(Object ctx) throws Exception {
            SSLEngine engine = tlsEngineSupplier.get();
            Object ssl = C_SSLHANDLER.getConstructor(SSLEngine.class).newInstance(engine);
            Object pipe = pipeline(ctx);
            findMethod(pipe.getClass(), "addFirst", String.class, C_HANDLER).invoke(pipe, NAME_SSL, ssl);
            byte[] replay = st.buf.toByteArray();
            st.buf = null;
            Object replayBuf = findMethod(C_UNPOOLED, "wrappedBuffer", byte[].class).invoke(null, replay);
            findMethod(pipe.getClass(), "fireChannelRead", Object.class).invoke(pipe, replayBuf);
        }

        private void switchToMc(Object ctx) throws Exception {
            st.mode = MODE_MC;
            byte[] copy = st.buf.toByteArray();
            st.buf = null;
            Object copyBuf = findMethod(C_UNPOOLED, "wrappedBuffer", byte[].class).invoke(null, copy);
            fireChannelRead(ctx, copyBuf);
            Object pipe = pipeline(ctx);
            findMethod(pipe.getClass(), "remove", String.class).invoke(pipe, NAME_SNIFFER);
        }

        private int classify(ByteArrayOutputStream baos) {
            byte[] raw = baos.toByteArray();
            switch (HttpByteProtocol.classify(raw, raw.length, tlsEngineSupplier != null)) {
                case HTTP_TLS:
                    return MODE_HTTP_TLS;
                case MC:
                    return MODE_MC;
                case HTTP_PLAIN:
                    return MODE_HTTP_PLAIN;
                default:
                    return MODE_UNKNOWN;
            }
        }

        private void cancelIdle() {
            if (st.idleFuture != null) {
                st.idleFuture.cancel(false);
                st.idleFuture = null;
            }
        }
    }

    // ===== HTTP 处理（worker 线程） =====

    private void handleHttp(Object ctx, SnifferState st, HttpByteProtocol.ParsedRequest p, boolean tls) {
        if (!isChannelActive(ctx)) {
            return;
        }
        long t0 = System.nanoTime();
        int code = 200;
        final String ip = clientIp(ctx, p.headers);
        try {
            GatewayFilter gw = gateway;
            if (gw != null) {
                Credential cred = gw.resolveCredential(p.headers);
                if (cred != null && !tls && tlsEngineSupplier != null) {
                    log.warnT("log.adapter." + logTag().replace(".", "") + ".plaintext-cred",
                            "[adapter/{0}] 凭证经明文 HTTP 传输（建议启用 TLS）: {1}", logTag(), ip);
                }
                GatewayContext gctx = new GatewayContext(p.method, handler.policyPath(p.path),
                        p.headers, ip, tls, cred, p.path);
                GatewayFilter.Outcome oc = gw.filterDetailed(gctx);
                PolicyResult res = oc.result;
                if (!res.isAllow()) {
                    code = res.getStatusCode();
                    writeDeny(ctx, st, res, tls);
                    return;
                }
            }
            if (!ready.getAsBoolean()) {
                code = 503;
                writeRaw(ctx, st, "HTTP-Over-MC tunnel not ready", 503, tls);
                return;
            }
            if (p.headers != null) {
                p.headers.put(ApiRequestContext.HEADER_REMOTE_IP, ip);
            }

            // WebSocket 升级隧道：命中上游前缀则接管为长连接（与 core SocketSniffer 行为一致）。
            // 必须在这里 return —— 一旦继续走 handler.handle，101 会被当成普通 HTTP 响应写回，
            // 浏览器判定握手失败并无限重连。
            UpstreamRegistry upstreams = upstreamRegistry;
            if (upstreams != null && UpgradeTunnel.isWebSocketUpgrade(p.headers)) {
                UpstreamRegistry.Route route = upstreams.match(p.path);
                if (route != null && route.getTarget().isWebsocket()) {
                    if (!isChannelActive(ctx)) {
                        code = 499;
                        return;
                    }
                    WsTunnelMeta meta = new WsTunnelMeta(tls, p.method, p.path, ip, p.headers,
                            route.getTarget(), route.getPrefix(), NAME_SNIFFER);
                    AdapterClientBridge clientBridge = new AdapterClientBridge(ctx, st, tls);
                    WsTunnel tunnel = WsTunnel.start(meta, clientBridge);
                    st.mode = MODE_WS;
                    st.wsTunnel = tunnel;
                    if (!isChannelActive(ctx)) {
                        // 提交任务到 start 之间客户端已断开：channelInactive 可能错过 wsTunnel 赋值
                        tunnel.onClientInactive();
                    }
                    code = 101;
                    return;
                }
            }

            if (!isChannelActive(ctx)) {
                code = 499;
                return;
            }
            FrameProto.HttpResponseFrame resp = handler.handle(p.method, p.path, p.headers, p.body);
            code = resp.getStatusCode();
            if (!isChannelActive(ctx)) {
                return;
            }
            byte[] body = resp.getBody().toByteArray();
            String contentType = resp.getHeadersMap().get("Content-Type");
            if (contentType == null) {
                contentType = MimeTypes.OCTET_STREAM;
            }

            String etag = null;
            if ("GET".equals(p.method) && code == 200 && body.length > 0) {
                etag = '"' + HttpByteProtocol.sha256hex(body) + '"';
                String inm = p.headers.get("If-None-Match");
                if (inm != null && inm.trim().equals(etag)) {
                    writeNotModified(ctx, st, etag, HttpByteProtocol.cacheControlFor(p.path, contentType), tls);
                    return;
                }
            }

            boolean compressed = false;
            String ae = p.headers.get("Accept-Encoding");
            if (HttpByteProtocol.isCompressible(contentType) && body.length >= 512
                    && ae != null && ae.contains("gzip")) {
                byte[] gz = HttpByteProtocol.gzip(body);
                if (gz.length < body.length) {
                    body = gz;
                    compressed = true;
                }
            }

            boolean keepAlive = HttpByteProtocol.isKeepAlive(p.version, p.headers);
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(code).append(' ').append(HttpByteProtocol.statusText(code)).append("\r\n");
            for (Map.Entry<String, String> h : resp.getHeadersMap().entrySet()) {
                String k = h.getKey();
                if ("Content-Length".equalsIgnoreCase(k) || "Connection".equalsIgnoreCase(k)
                        || "Content-Encoding".equalsIgnoreCase(k) || "ETag".equalsIgnoreCase(k)
                        || "Cache-Control".equalsIgnoreCase(k)) {
                    continue;
                }
                sb.append(k).append(": ").append(h.getValue()).append("\r\n");
            }
            if (compressed) {
                sb.append("Content-Encoding: gzip\r\n");
            }
            if (etag != null) {
                sb.append("ETag: ").append(etag).append("\r\n");
            }
            String cc = HttpByteProtocol.cacheControlFor(p.path, contentType);
            if (cc != null) {
                sb.append("Cache-Control: ").append(cc).append("\r\n");
            }
            sb.append("Content-Length: ").append(body.length).append("\r\n");
            sb.append(keepAlive ? "Connection: keep-alive\r\n" : "Connection: close\r\n");
            sb.append("\r\n");
            byte[] head = sb.toString().getBytes(StandardCharsets.US_ASCII);
            byte[] out = new byte[head.length + body.length];
            System.arraycopy(head, 0, out, 0, head.length);
            System.arraycopy(body, 0, out, head.length, body.length);
            writeResponse(ctx, st, out, tls, keepAlive);
        } catch (Throwable e) {
            code = 502;
            log.warnT(e, "log.adapter." + logTag().replace(".", "") + ".tunnel-failed",
                    "[adapter/{0}] 隧道转换失败: {1} {2}", logTag(), String.valueOf(e), e);
            writeRaw(ctx, st, "HTTP-Over-MC tunnel error: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), 502, tls);
        } finally {
            long dtUs = (System.nanoTime() - t0) / 1000;
            stats.recordRequest(p.method, p.path, code, dtUs);
        }
    }

    // ===== 响应写出（反射 netty） =====

    private void writeResponse(Object ctx, SnifferState st, byte[] bytes, boolean tls, boolean keepAlive) {
        try {
            if (!isChannelActive(ctx)) {
                closeChannel(ctx);
                return;
            }
            Object out = findMethod(C_UNPOOLED, "wrappedBuffer", byte[].class).invoke(null, bytes);
            Object pipe = pipeline(ctx);
            Object target = tls ? ctx : findMethod(pipe.getClass(), "firstContext").invoke(pipe);
            Object future = findMethod(target.getClass(), "writeAndFlush", Object.class).invoke(target, out);
            if (keepAlive) {
                Object listener = Proxy.newProxyInstance(nettyLoader, new Class<?>[]{C_GFLISTENER},
                        (p, m, a) -> {
                            if ("operationComplete".equals(m.getName())) {
                                Object writeFuture = (a != null && a.length > 0) ? a[0] : null;
                                if (isFutureSuccess(writeFuture)) {
                                    onWriteDone(ctx, st);
                                } else {
                                    closeChannel(ctx);
                                }
                            }
                            return null;
                        });
                findMethod(future.getClass(), "addListener", C_GFLISTENER).invoke(future, listener);
            } else {
                Object closeL = C_CFLISTENER.getField("CLOSE").get(null);
                findMethod(future.getClass(), "addListener", C_GFLISTENER).invoke(future, closeL);
            }
        } catch (Throwable t) {
            log.warnT(t, "log.adapter." + logTag().replace(".", "") + ".write-failed",
                    "[adapter/{0}] 写出 HTTP 响应失败", logTag(), t);
            closeChannel(ctx);
        }
    }

    private void onWriteDone(Object ctx, SnifferState st) {
        try {
            if (!isChannelActive(ctx)) {
                closeChannel(ctx);
                return;
            }
            Object ch = channel(ctx);
            Object cfg = findMethod(ch.getClass(), "config").invoke(ch);
            findMethod(cfg.getClass(), "setAutoRead", boolean.class).invoke(cfg, true);
            findMethod(ctx.getClass(), "read").invoke(ctx);
            st.httpHandled = false;
            st.buf = new ByteArrayOutputStream(1024);
            scheduleIdle(ctx, st);
        } catch (Throwable t) {
            closeChannel(ctx);
        }
    }

    private void scheduleIdle(Object ctx, SnifferState st) {
        try {
            st.idleFuture = idleExecutor.schedule(() -> {
                if (!st.httpHandled) {
                    try {
                        closeChannel(ctx);
                    } catch (Throwable ignored) {
                    }
                }
            }, keepAliveIdleSeconds, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    private void writeRaw(Object ctx, SnifferState st, String bodyText, int code, boolean tls) {
        try {
            byte[] body = HttpFrames.jsonError(code, bodyText).getBody().toByteArray();
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(code).append(' ').append(HttpByteProtocol.statusText(code)).append("\r\n");
            sb.append("Content-Type: ").append(MimeTypes.forExt("json")).append("\r\n");
            sb.append("Content-Length: ").append(body.length).append("\r\n");
            sb.append("Connection: close\r\n\r\n");
            byte[] head = sb.toString().getBytes(StandardCharsets.US_ASCII);
            byte[] out = new byte[head.length + body.length];
            System.arraycopy(head, 0, out, 0, head.length);
            System.arraycopy(body, 0, out, head.length, body.length);
            writeResponse(ctx, st, out, tls, false);
        } catch (Throwable t) {
            closeChannel(ctx);
        }
    }

    private void writeNotModified(Object ctx, SnifferState st, String etag, String cc, boolean tls) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 304 Not Modified\r\n");
            if (etag != null) {
                sb.append("ETag: ").append(etag).append("\r\n");
            }
            if (cc != null) {
                sb.append("Cache-Control: ").append(cc).append("\r\n");
            }
            sb.append("Content-Length: 0\r\n");
            sb.append("Connection: keep-alive\r\n\r\n");
            byte[] out = sb.toString().getBytes(StandardCharsets.US_ASCII);
            writeResponse(ctx, st, out, tls, true);
        } catch (Throwable t) {
            closeChannel(ctx);
        }
    }

    private void writeDeny(Object ctx, SnifferState st, PolicyResult res, boolean tls) {
        try {
            String msg = new String(res.getBodyBytes(), StandardCharsets.UTF_8);
            byte[] body = HttpFrames.jsonError(res.getStatusCode(), msg).getBody().toByteArray();
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(res.getStatusCode()).append(' ')
                    .append(HttpByteProtocol.statusText(res.getStatusCode())).append("\r\n");
            for (Map.Entry<String, String> h : res.getHeaders().entrySet()) {
                sb.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
            }
            sb.append("Content-Type: ").append(MimeTypes.forExt("json")).append("\r\n");
            sb.append("Content-Length: ").append(body.length).append("\r\n");
            sb.append("Connection: close\r\n\r\n");
            byte[] head = sb.toString().getBytes(StandardCharsets.US_ASCII);
            byte[] out = new byte[head.length + body.length];
            System.arraycopy(head, 0, out, 0, head.length);
            System.arraycopy(body, 0, out, head.length, body.length);
            writeResponse(ctx, st, out, tls, false);
        } catch (Throwable t) {
            closeChannel(ctx);
        }
    }

    private String clientIp(Object ctx, Map<String, String> headers) {
        String remoteIp = "0.0.0.0";
        try {
            Object sa = findMethod(channel(ctx).getClass(), "remoteAddress").invoke(channel(ctx));
            if (sa instanceof InetSocketAddress) {
                remoteIp = ((InetSocketAddress) sa).getAddress().getHostAddress();
            }
        } catch (Throwable ignored) {
        }
        return trustedProxyPolicy.resolveClientIp(remoteIp, headers);
    }

    // ===== 适配层 WebSocket 客户端桥（反射操作 relocated netty） =====

    /**
     * 适配层客户端桥：引擎回调可能位于共享上游 eventLoop 线程，这里所有对客户端
     * pipeline/channel 的操作都经 relocated {@code channel.eventLoop().execute(...)} 切回客户端 eventLoop。
     */
    private final class AdapterClientBridge implements WsClientBridge {
        private final Object ctx;
        private final SnifferState st;
        private final boolean tls;

        AdapterClientBridge(Object ctx, SnifferState st, boolean tls) {
            this.ctx = ctx;
            this.st = st;
            this.tls = tls;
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
            runOnClientEventLoop(ctx, () -> {
                try {
                    Object buf = findMethod(C_UNPOOLED, "wrappedBuffer", byte[].class).invoke(null, (Object) data);
                    Object target;
                    if (tls) {
                        target = st.activeWriteCtx != null ? st.activeWriteCtx : ctx;
                        findMethod(target.getClass(), "writeAndFlush", Object.class).invoke(target, buf);
                    } else {
                        Object pipe = channelPipeline(ctx);
                        target = findMethod(pipe.getClass(), "firstContext").invoke(pipe);
                        findMethod(target.getClass(), "writeAndFlush", Object.class).invoke(target, buf);
                    }
                } catch (Throwable t) {
                    log.warnT(t, "log.adapter." + logTag().replace(".", "") + ".ws-write-failed",
                            "[adapter/{0}] WebSocket 写回客户端失败: {1}", logTag(), String.valueOf(t));
                }
            });
        }

        @Override
        public void closeClient() {
            runOnClientEventLoop(ctx, () -> closeChannel(ctx));
        }

        @Override
        public void setClientAutoRead(final boolean autoRead) {
            runOnClientEventLoop(ctx, () -> {
                try {
                    setAutoRead(ctx, autoRead);
                } catch (Throwable ignored) {
                }
            });
        }

        @Override
        public boolean isClientWritable() {
            try {
                Object ch = channel(ctx);
                return Boolean.TRUE.equals(findMethod(ch.getClass(), "isWritable").invoke(ch));
            } catch (Throwable t) {
                return true;
            }
        }

        @Override
        public boolean isClientActive() {
            try {
                Object ch = channel(ctx);
                return Boolean.TRUE.equals(findMethod(ch.getClass(), "isActive").invoke(ch));
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public void installClientRelay(final WsTunnel tunnel) {
            runOnClientEventLoop(ctx, () -> {
                try {
                    Object pipe = channelPipeline(ctx);
                    Object relay = createRelayProxy(tunnel, st);
                    Object existing = null;
                    try {
                        existing = findMethod(pipe.getClass(), "get", String.class).invoke(pipe, NAME_SNIFFER);
                    } catch (Throwable ignored) {
                    }
                    if (existing != null) {
                        findMethod(pipe.getClass(), "replace", String.class, String.class, C_HANDLER)
                                .invoke(pipe, NAME_SNIFFER, NAME_RELAY, relay);
                    } else {
                        Object relayExisting = null;
                        try {
                            relayExisting = findMethod(pipe.getClass(), "get", String.class).invoke(pipe, NAME_RELAY);
                        } catch (Throwable ignored) {
                        }
                        if (relayExisting == null) {
                            findMethod(pipe.getClass(), "addLast", String.class, C_HANDLER)
                                    .invoke(pipe, NAME_RELAY, relay);
                        }
                    }
                    // 切换完成后再恢复读取，避免窗口期丢字节
                    setAutoRead(ctx, true);
                } catch (Throwable t) {
                    log.warnT(t, "log.adapter." + logTag().replace(".", "") + ".ws-relay-failed",
                            "[adapter/{0}] 安装 WebSocket relay 失败: {1}", logTag(), String.valueOf(t));
                    closeChannel(ctx);
                }
            });
        }
    }

    /** 构造客户端 relay handler 代理（裸字节透传：客户端 ↔ 隧道引擎）。 */
    private Object createRelayProxy(final WsTunnel tunnel, final SnifferState st) {
        return Proxy.newProxyInstance(nettyLoader, new Class<?>[]{C_INBOUND}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                try {
                    if ("handlerAdded".equals(name)) {
                        st.activeWriteCtx = args[0];
                    } else if ("channelRead".equals(name)) {
                        Object msg = args[1];
                        if (C_BYTEBUF.isInstance(msg)) {
                            byte[] b = toBytes(msg);
                            release(msg);
                            tunnel.onClientBytes(b);
                        } else {
                            release(msg);
                        }
                    } else if ("channelInactive".equals(name)) {
                        tunnel.onClientInactive();
                        try {
                            fireLifecycle(args[0], name, args);
                        } catch (Throwable ignored) {
                        }
                    } else if ("channelWritabilityChanged".equals(name)) {
                        Object ch = channel(args[0]);
                        boolean writable = Boolean.TRUE.equals(findMethod(ch.getClass(), "isWritable").invoke(ch));
                        tunnel.onClientWritabilityChanged(writable);
                        fireLifecycle(args[0], name, args);
                    } else if ("exceptionCaught".equals(name)) {
                        log.warnT("log.upstream.ws-client-error", "客户端隧道异常: {0}", String.valueOf(args[1]));
                        closeChannel(args[0]);
                    } else if (isForwardableLifecycle(name)) {
                        fireLifecycle(args[0], name, args);
                    }
                } catch (Throwable t) {
                    log.warnT(t, "log.adapter." + logTag().replace(".", "") + ".callback-failed",
                            "[adapter/{0}] WebSocket relay 回调异常({1})", logTag(), name, t);
                }
                return null;
            }
        });
    }

    /** 把 Runnable 投递到 ctx 所属 channel 的 eventLoop（跨 relocated netty 反射 invoke execute）。 */
    private static void runOnClientEventLoop(Object ctx, Runnable task) {
        try {
            Object ch = channel(ctx);
            Object loop = findMethod(ch.getClass(), "eventLoop").invoke(ch);
            findMethod(loop.getClass(), "execute", Runnable.class).invoke(loop, task);
        } catch (Throwable t) {
            task.run();
        }
    }

    /** 经 channel().pipeline() 取 pipeline（ctx 被 replace/remove 后仍能拿到当前 pipeline）。 */
    private static Object channelPipeline(Object ctx) throws Exception {
        Object ch = channel(ctx);
        return findMethod(ch.getClass(), "pipeline").invoke(ch);
    }

    // ===== 反射工具 =====

    private static Object pipeline(Object target) throws Exception {
        return findMethod(target.getClass(), "pipeline").invoke(target);
    }

    private static Object channel(Object ctx) throws Exception {
        return findMethod(ctx.getClass(), "channel").invoke(ctx);
    }

    private static void closeChannel(Object ctx) {
        try {
            Object ch = channel(ctx);
            findMethod(ch.getClass(), "close").invoke(ch);
        } catch (Throwable ignored) {
        }
    }

    /** 反射调用 channel().isActive()；反射链异常时按不可用处理，避免继续向已关闭连接执行业务。 */
    private static boolean isChannelActive(Object ctx) {
        try {
            Object ch = channel(ctx);
            return Boolean.TRUE.equals(findMethod(ch.getClass(), "isActive").invoke(ch));
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isFutureSuccess(Object future) {
        if (future == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(findMethod(future.getClass(), "isSuccess").invoke(future));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void fireChannelRead(Object ctx, Object msg) throws Exception {
        findMethod(ctx.getClass(), "fireChannelRead", Object.class).invoke(ctx, msg);
    }

    private static void setAutoRead(Object ctx, boolean auto) throws Exception {
        Object ch = channel(ctx);
        Object cfg = findMethod(ch.getClass(), "config").invoke(ch);
        findMethod(cfg.getClass(), "setAutoRead", boolean.class).invoke(cfg, auto);
    }

    private static void release(Object msg) {
        try {
            findMethod(msg.getClass(), "release").invoke(msg);
        } catch (Throwable ignored) {
        }
    }

    private static byte[] toBytes(Object buf) throws Exception {
        int len = ((Number) findMethod(buf.getClass(), "readableBytes").invoke(buf)).intValue();
        int ri = ((Number) findMethod(buf.getClass(), "readerIndex").invoke(buf)).intValue();
        byte[] raw = new byte[len];
        findMethod(buf.getClass(), "getBytes", int.class, byte[].class).invoke(buf, ri, raw);
        return raw;
    }
}
