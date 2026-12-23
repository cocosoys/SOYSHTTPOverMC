package com.github.cocosoys.mc.soyshttpovermc.adapter.v1_6;

import lombok.CustomLog;
import com.github.cocosoys.mc.soyshttpovermc.i18n.I18n;
import com.github.cocosoys.mc.soyshttpovermc.web.ApiRequestContext;
import com.github.cocosoys.mc.soyshttpovermc.web.MimeTypes;
import com.github.cocosoys.mc.soyshttpovermc.web.RequestStats;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.Credential;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayContext;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayFilter;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.PolicyResult;
import com.github.cocosoys.mc.soyshttpovermc.web.http.HttpRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.sniffer.HttpByteProtocol;
import com.github.cocosoys.mc.soyshttpovermc.web.http.sniffer.HttpSnifferDeps;
import com.github.cocosoys.mc.soyshttpovermc.util.HttpFrames;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpgradeTunnel;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpstreamRegistry;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsClientBridge;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsTunnel;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsTunnelMeta;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * 1.6.x 连接级接入嗅探器（无 Netty，反射替换监听 ServerSocket）。
 *
 * <p>1.6.4 网络层为自研阻塞 NIO（{@code DedicatedServerConnectionThread} 持有
 * {@code ServerSocket d} 并在 {@code run()} 循环中逐轮 {@code getfield d} 再 {@code accept()}；
 * 已 javap 实证其 accept 的 IOException 处理器会回到循环继续）。本实现：</p>
 * <ul>
 *   <li>运行期经 {@code Thread.getAllStackTraces()} 定位 {@code DedicatedServerConnectionThread}；
 *       反射替换其 final 字段 {@code d} 为 {@link SniffingServerSocket}（内部起转发线程
 *       包装 {@code accept()} 返回 {@link SmartSocket}）；</li>
 *   <li>{@link SmartSocket#getInputStream()} 首次调用时嗅探首包：明文 HTTP → 把
 *       真实 Socket 交给插件线程池独立处理，向 MC 侧返回 EOF 流（PendingConnection 快速失败）；
 *       MC（含不支持的 TLS，按决策点④暂缓）→ 返回「首包 + 原流」拼接流，MC 流程不受影响；</li>
 *   <li>HTTP 处理为纯阻塞 Socket 流（复用 {@link HttpByteProtocol} 解析 + core 网关策略链 + 后端），
 *       不依赖 netty。</li>
 * </ul>
 */
@CustomLog
public class V1_6HttpSniffer {

    private static final String THREAD_CLASS_HINT = "DedicatedServerConnectionThread";
    private static final String FIELD_D = "d";
    private static final int SNIFF_TIMEOUT_MS = 5000;
    private static final int SNIFF_MAX_BYTES = 4096;

    // ===== core 依赖 =====
    private final HttpSnifferDeps deps;
    private final HttpRequestHandler handler;
    private final BooleanSupplier ready;
    private final RequestStats stats;
    private final GatewayFilter gateway;
    private final Supplier<javax.net.ssl.SSLEngine> tlsEngineSupplier;
    private final Supplier<javax.net.ssl.SSLContext> sslContextSupplier;
    private final boolean trustProxy;
    private final int maxBodyBytes;
    private final int keepAliveIdleSeconds;

    private final ThreadPoolExecutor executor;
    /** 已进入 HTTP 处理的 Socket（卸载时关闭，解除阻塞读）。 */
    private final Set<Socket> activeSockets =
            Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    /** 活跃 WebSocket 客户端桥（卸载时关闭并等待线程退出）。 */
    private final Set<V1_6SocketClientBridge> activeBridges =
            Collections.newSetFromMap(new ConcurrentHashMap<V1_6SocketClientBridge, Boolean>());

    private static final class Replaced {
        Thread thread;
        Field dField;
        ServerSocket original;
        SniffingServerSocket sniffing;
    }

    /** 单个 HTTP 请求处理结果：普通响应字节，或已升级为 WebSocket 并移交桥线程。 */
    private static final class HttpOutcome {
        final byte[] response;
        final boolean websocketUpgraded;

        private HttpOutcome(byte[] response, boolean websocketUpgraded) {
            this.response = response;
            this.websocketUpgraded = websocketUpgraded;
        }

        static HttpOutcome of(byte[] response) {
            return new HttpOutcome(response, false);
        }

        static final HttpOutcome WS = new HttpOutcome(null, true);
    }

    private final List<Replaced> replaced = new ArrayList<>();

    public V1_6HttpSniffer(HttpSnifferDeps deps) {
        this.deps = deps;
        this.handler = deps.handler();
        this.ready = deps.ready();
        this.stats = deps.stats();
        this.gateway = deps.gateway();
        this.tlsEngineSupplier = deps.tlsEngineSupplier();
        this.sslContextSupplier = deps.sslContextSupplier();
        this.trustProxy = deps.trustProxy();
        this.maxBodyBytes = deps.maxBody();
        this.keepAliveIdleSeconds = Math.max(1, deps.keepAliveIdleSeconds());
        int concurrency = Math.max(1, deps.httpConcurrency());
        int queue = Math.max(1, deps.httpQueue());
        this.executor = new ThreadPoolExecutor(concurrency, concurrency, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(queue),
                r -> {
                    Thread t = new Thread(r, "HTTP-Over-MC-Sniffer-1_6");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    // ===== 安装 / 卸载 =====

    public Object install() throws Exception {
        List<Thread> threads = findConnectionThreads();
        if (threads.isEmpty()) {
            throw new IllegalStateException(I18n.t("exception.adapter.v16.no-conn-thread",
                    "未找到 DedicatedServerConnectionThread（1.6 连接级接入安装失败）"));
        }
        int n = 0;
        for (Thread t : threads) {
            try {
                Field d = t.getClass().getDeclaredField(FIELD_D);
                d.setAccessible(true);
                ServerSocket orig = (ServerSocket) d.get(t);
                if (orig instanceof SniffingServerSocket) {
                    continue; // 已替换过
                }
                SniffingServerSocket sniffing = new SniffingServerSocket(orig);
                d.set(t, sniffing); // final 实例字段反射 set（服务端 Java 8 运行）
                // 竞态修复：Listen thread 可能正阻塞在旧 ServerSocket.accept()（字段替换不影响已发出的 accept）。
                // 实证：setSoTimeout 无法唤醒已阻塞的原生 accept0（Java8/Windows），旧 accept 只在拿到连接后 goto 0
                // 才重新 getfield 新字段。因此：主动向旧端口发一个占位连接，让旧 accept 返回
                // （run() 处理占位连接→goto 0→getfield 新字段 SniffingServerSocket）。
                sendWake(orig.getLocalPort(), "log.adapter.v16.wake-failed", "[adapter/v1_6] 占位连接唤醒旧 accept 失败");
                Replaced r = new Replaced();
                r.thread = t;
                r.dField = d;
                r.original = orig;
                r.sniffing = sniffing;
                replaced.add(r);
                n++;
                log.infoT("log.adapter.v16.replaced",
                        "[adapter/v1_6] 已替换监听 ServerSocket → 连接级接入嗅探器生效（{0}）", t.getName());
            } catch (Throwable ex) {
                log.warnT(ex, "log.adapter.v16.replace-failed", "[adapter/v1_6] 替换连接线程失败: {0}", t.getName(), ex);
            }
        }
        if (n == 0) {
            throw new IllegalStateException(I18n.t("exception.adapter.v16.replace-all-failed", "所有连接线程替换均失败"));
        }
        return this;
    }

    public void uninstall() {
        // 1) 恢复原 ServerSocket，并让可能仍阻塞在旧 wrapper.accept() 的 MC 连接线程尽快返回并重读字段
        for (Replaced r : replaced) {
            try {
                boolean waiting = r.sniffing.markStopped();
                r.dField.set(r.thread, r.original); // 恢复原 ServerSocket
                if (waiting) {
                    sendWake(r.original.getLocalPort(), "log.adapter.v16.wake-failed",
                            "[adapter/v1_6] 占位连接唤醒旧 accept 失败");
                }
            } catch (Throwable ignored) {
            }
        }
        replaced.clear();
        // 2) 关闭活跃 WS 桥与普通 HTTP socket，解除阻塞 read
        List<V1_6SocketClientBridge> bridges = new ArrayList<V1_6SocketClientBridge>(activeBridges);
        for (V1_6SocketClientBridge b : bridges) {
            try {
                b.closeNow();
            } catch (Throwable ignored) {
            }
        }
        for (Socket s : new ArrayList<Socket>(activeSockets)) {
            closeQuietly(s);
        }
        // 3) 停 HTTP 线程池并等待终止
        executor.shutdownNow();
        awaitExecutorTermination(executor, 2000);
        // 4) 等待 WS 读写线程退出（有界；使用关闭前快照，避免桥自我摘除后漏 join）
        for (V1_6SocketClientBridge b : bridges) {
            try {
                b.joinThreads(2000);
            } catch (Throwable ignored) {
            }
        }
        activeBridges.clear();
        activeSockets.clear();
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

    private void sendWake(int port, String logKey, String logDefault) {
        Socket wake = null;
        try {
            wake = new Socket();
            wake.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1000);
        } catch (Throwable wakeEx) {
            log.warnT(logKey, logDefault, wakeEx);
        } finally {
            closeQuietly(wake);
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }

    private List<Thread> findConnectionThreads() {
        List<Thread> out = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t != null && t.getClass().getName().contains(THREAD_CLASS_HINT)) {
                out.add(t);
            }
        }
        return out;
    }

    // ===== HTTP 处理（纯阻塞 Socket 流） =====

    private void handleHttpConnection(InputStream in, OutputStream out, Socket socket, InetAddress addr, boolean tls) {
        final String ip = addr == null ? "0.0.0.0" : addr.getHostAddress();
        try {
            executor.submit(() -> serveHttp(in, out, socket, ip, tls));
        } catch (RejectedExecutionException e) {
            log.warnT("log.adapter.v16.concurrent-limit", "[adapter/v1_6] HTTP 并发已达上限，拒绝新连接: {0}", ip);
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void serveHttp(InputStream in, OutputStream out, Socket socket, String ip, boolean tls) {
        boolean handedOff = false;
        try {
            activeSockets.add(socket);
            BufferedInputStream bin = new BufferedInputStream(in);
            ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
            while (true) {
                int b;
                try {
                    b = bin.read();
                } catch (SocketTimeoutException ste) {
                    // keep-alive 等待下一请求期间的空闲超时：正常关闭，不刷 WARN
                    log.debugT("log.adapter.v16.keepalive-timeout", "[adapter/v1_6] keep-alive 空闲超时关闭: {0}", ip);
                    break;
                }
                if (b < 0) {
                    break;
                }
                buf.write(b);
                byte[] all = buf.toByteArray();
                HttpByteProtocol.ParsedRequest p = HttpByteProtocol.tryParseHttp(all, 0, all.length);
                if (p == null) {
                    if (buf.size() > maxBodyBytes + 1024 * 1024) {
                        out.write(buildRaw("Payload Too Large", 413));
                        out.flush();
                        break;
                    }
                    continue;
                }
                boolean keepAlive = HttpByteProtocol.isKeepAlive(p.version, p.headers);
                HttpOutcome outcome = handleHttp(p, ip, tls, bin, out, socket);
                if (outcome.websocketUpgraded) {
                    handedOff = true;
                    return;
                }
                out.write(outcome.response);
                out.flush();
                if (!keepAlive) {
                    break;
                }
                try {
                    socket.setSoTimeout(Math.max(1, keepAliveIdleSeconds) * 1000);
                } catch (Throwable ignored) {
                }
                buf.reset();
            }
        } catch (Exception e) {
            if (isNormalDisconnect(e)) {
                log.debugT("log.adapter.v16.handle-closed", "[adapter/v1_6] HTTP 连接断开: {0} - {1}", ip, e.toString());
            } else {
                log.warnT(e, "log.adapter.v16.handle-failed", "[adapter/v1_6] HTTP 连接处理异常: {0} - {1}", ip, String.valueOf(e), e);
            }
        } finally {
            activeSockets.remove(socket);
            if (!handedOff) {
                closeQuietly(socket);
            }
        }
    }

    /** EOF / SocketException / SocketTimeoutException / 连接关闭类 SSLException 均视为正常断开。 */
    private static boolean isNormalDisconnect(Throwable t) {
        if (t instanceof EOFException || t instanceof SocketException || t instanceof SocketTimeoutException) {
            return true;
        }
        if (t instanceof SSLException) {
            String msg = t.getMessage();
            if (msg != null) {
                String low = msg.toLowerCase();
                if (low.contains("socket is closed") || low.contains("connection reset")
                        || low.contains("broken pipe") || low.contains("closed")) {
                    return true;
                }
            }
            if (t.getCause() instanceof SocketException) {
                return true;
            }
            if (t.getCause() instanceof IOException) {
                return isNormalDisconnect(t.getCause());
            }
        }
        if (t.getCause() != null && t.getCause() != t && !(t instanceof SSLException)) {
            return isNormalDisconnect(t.getCause());
        }
        return false;
    }

    /**
     * 处理单个 HTTP 请求（core 网关策略链 + 后端），返回完整响应字节或 WebSocket 升级移交结果。
     * WebSocket 升级同样先经过网关准入与 ready 检查，不能绕过鉴权。
     */
    private HttpOutcome handleHttp(HttpByteProtocol.ParsedRequest p, String ip, boolean tls,
                                   BufferedInputStream bin, OutputStream out, Socket socket) {
        long t0 = System.nanoTime();
        int code = 200;
        try {
            GatewayFilter gw = gateway;
            if (gw != null) {
                Credential cred = gw.resolveCredential(p.headers);
                if (cred != null && !tls && tlsEngineSupplier != null) {
                    log.warnT("log.adapter.v16.plaintext-cred", "[adapter/v1_6] 凭证经明文 HTTP 传输（建议启用 TLS）: {0}", ip);
                }
                GatewayContext gctx = new GatewayContext(p.method, handler.policyPath(p.path),
                        p.headers, ip, tls, cred, p.path);
                GatewayFilter.Outcome oc = gw.filterDetailed(gctx);
                PolicyResult res = oc.result;
                if (!res.isAllow()) {
                    code = res.getStatusCode();
                    return HttpOutcome.of(buildDeny(res));
                }
            }
            if (!ready.getAsBoolean()) {
                code = 503;
                return HttpOutcome.of(buildRaw("HTTP-Over-MC tunnel not ready", 503));
            }
            if (p.headers != null) {
                p.headers.put(ApiRequestContext.HEADER_REMOTE_IP, ip);
            }

            // WebSocket 升级隧道：复用共享 WsTunnel 状态机，连接级读写由 V1_6SocketClientBridge 桥接
            UpstreamRegistry upstreams = deps.upstreamRegistry();
            if (upstreams != null && UpgradeTunnel.isWebSocketUpgrade(p.headers)) {
                UpstreamRegistry.Route route = upstreams.match(p.path);
                if (route != null && route.getTarget().isWebsocket()) {
                    code = 101;
                    WsTunnelMeta meta = new WsTunnelMeta(tls, p.method, p.path, ip, p.headers,
                            route.getTarget(), route.getPrefix());
                    V1_6SocketClientBridge bridge = new V1_6SocketClientBridge(bin, out, socket, ip, tls);
                    try {
                        WsTunnel tunnel = WsTunnel.start(meta, bridge);
                        bridge.bindTunnel(tunnel);
                    } catch (Throwable t) {
                        bridge.closeNow();
                        throw t instanceof Exception ? (Exception) t : new RuntimeException(t);
                    }
                    return HttpOutcome.WS;
                }
            }

            FrameProto.HttpResponseFrame resp = handler.handle(p.method, p.path, p.headers, p.body);
            code = resp.getStatusCode();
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
                    return HttpOutcome.of(buildNotModified(etag, HttpByteProtocol.cacheControlFor(p.path, contentType)));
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
            byte[] respBytes = new byte[head.length + body.length];
            System.arraycopy(head, 0, respBytes, 0, head.length);
            System.arraycopy(body, 0, respBytes, head.length, body.length);
            return HttpOutcome.of(respBytes);
        } catch (Exception e) {
            code = 502;
            log.warnT(e, "log.adapter.v16.tunnel-failed", "[adapter/v1_6] 隧道转换失败", e);
            return HttpOutcome.of(buildRaw("HTTP-Over-MC tunnel error: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), 502));
        } finally {
            long dtUs = (System.nanoTime() - t0) / 1000;
            stats.recordRequest(p.method, p.path, code, dtUs);
        }
    }

    private byte[] buildRaw(String bodyText, int code) {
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
            return out;
        } catch (Exception e) {
            return ("HTTP/1.1 " + code + " Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
        }
    }

    private byte[] buildNotModified(String etag, String cc) {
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
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private byte[] buildDeny(PolicyResult res) {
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
            return out;
        } catch (Exception e) {
            return ("HTTP/1.1 " + res.getStatusCode() + " Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
        }
    }

    // ===== 连接级 WebSocket 客户端桥（纯阻塞 Socket，复用共享 WsTunnel 状态机） =====

    /**
     * 把阻塞 Socket 的读写桥接为 {@link WsClientBridge}：
     * <ul>
     *   <li>写回（101 / 上游数据 / 错误响应）经有界队列 + 独立写线程按序写入 {@code out}，
     *       避免阻塞共享上游 Netty eventLoop；队列高/低水位主动调用
     *       {@link WsTunnel#onClientWritabilityChanged(boolean)} 驱动上游背压；</li>
     *   <li>握手完成后启动独立 daemon 读线程，循环把客户端字节交给
     *       {@link WsTunnel#onClientBytes(byte[])}，释放原 HTTP 线程池 worker；</li>
     *   <li>握手期间复用 {@code serveHttp} 已创建的 {@link BufferedInputStream}，不丢失预读字节；
     *       TLS 连接下 {@code out} 即 SSLSocket 输出流，写回自然经过 TLS 加密。</li>
     * </ul>
     */
    private final class V1_6SocketClientBridge implements WsClientBridge {
        private static final int MAX_WRITE_QUEUE_BYTES = 256 * 1024;
        private static final int HIGH_WATER_BYTES = 128 * 1024;
        private static final int LOW_WATER_BYTES = 32 * 1024;
        private static final int READ_BUF_BYTES = 8192;

        private final BufferedInputStream in;
        private final OutputStream out;
        private final Socket socket;
        private final String ip;
        private final boolean tls;
        private final Object lock = new Object();
        private final Deque<byte[]> queue = new ArrayDeque<byte[]>();
        private int queuedBytes;
        private boolean writing;
        private boolean closing;
        private volatile boolean closed;
        private boolean backpressured;
        private volatile boolean autoRead = true;
        private volatile WsTunnel tunnel;
        private final AtomicBoolean inactiveNotified = new AtomicBoolean(false);
        private volatile Thread writerThread;
        private volatile Thread readerThread;

        V1_6SocketClientBridge(BufferedInputStream in, OutputStream out, Socket socket, String ip, boolean tls) {
            this.in = in;
            this.out = out;
            this.socket = socket;
            this.ip = ip;
            this.tls = tls;
            activeBridges.add(this);
            Thread w = new Thread(this::writeLoop, "SOYS-1_6-WS-Write-" + ip);
            w.setDaemon(true);
            this.writerThread = w;
            w.start();
        }

        void bindTunnel(WsTunnel t) {
            this.tunnel = t;
            boolean bp;
            synchronized (lock) {
                bp = backpressured;
            }
            if (bp) {
                try {
                    t.onClientWritabilityChanged(false);
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public boolean isTls() {
            return tls;
        }

        @Override
        public void writeToClient(byte[] data) {
            if (data == null || data.length == 0) {
                return;
            }
            boolean notifyBlocked = false;
            boolean overflow = false;
            synchronized (lock) {
                if (closing || closed) {
                    return;
                }
                if (queuedBytes + data.length > MAX_WRITE_QUEUE_BYTES) {
                    overflow = true;
                } else {
                    queue.addLast(data);
                    queuedBytes += data.length;
                    if (!backpressured && queuedBytes >= HIGH_WATER_BYTES) {
                        backpressured = true;
                        notifyBlocked = true;
                    }
                    lock.notifyAll();
                }
            }
            if (overflow) {
                log.warnT("log.adapter.v16.ws-write-overflow",
                        "[adapter/v1_6] WebSocket 客户端写队列溢出({0} bytes 待写)，关闭连接: {1}",
                        String.valueOf(MAX_WRITE_QUEUE_BYTES), ip);
                closeNow();
                return;
            }
            if (notifyBlocked) {
                WsTunnel t = tunnel;
                if (t != null) {
                    try {
                        t.onClientWritabilityChanged(false);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        @Override
        public void closeClient() {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                closing = true;
                // 写线程会先按序写完队列中剩余字节（如错误响应），再关闭 socket
                lock.notifyAll();
            }
        }

        /** 卸载/异常时立即强关：清空队列并直接关闭底层 socket。 */
        void closeNow() {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                closed = true;
                closing = true;
                queue.clear();
                queuedBytes = 0;
                writing = false;
                lock.notifyAll();
            }
            closeQuietly(socket);
            notifyInactiveOnce();
        }

        @Override
        public void setClientAutoRead(boolean autoRead) {
            this.autoRead = autoRead;
            synchronized (lock) {
                lock.notifyAll();
            }
        }

        @Override
        public boolean isClientWritable() {
            synchronized (lock) {
                return !closed && !closing && queuedBytes < HIGH_WATER_BYTES;
            }
        }

        @Override
        public boolean isClientActive() {
            return !closed && !socket.isClosed();
        }

        @Override
        public void installClientRelay(WsTunnel t) {
            this.tunnel = t;
            boolean isClosed;
            boolean bp;
            synchronized (lock) {
                isClosed = closed || closing;
                bp = backpressured;
            }
            if (isClosed) {
                try {
                    t.onClientInactive();
                } catch (Throwable ignored) {
                }
                return;
            }
            if (bp) {
                try {
                    t.onClientWritabilityChanged(false);
                } catch (Throwable ignored) {
                }
            }
            startReaderThread();
        }

        private void startReaderThread() {
            synchronized (lock) {
                if (readerThread != null || closed || closing) {
                    return;
                }
                Thread r = new Thread(this::readLoop, "SOYS-1_6-WS-Read-" + ip);
                r.setDaemon(true);
                readerThread = r;
                r.start();
            }
        }

        private void writeLoop() {
            try {
                while (true) {
                    byte[] data;
                    synchronized (lock) {
                        while (queue.isEmpty() && !closing && !closed) {
                            lock.wait();
                        }
                        if (closed) {
                            break;
                        }
                        if (queue.isEmpty() && closing) {
                            break;
                        }
                        data = queue.pollFirst();
                        if (data == null) {
                            continue;
                        }
                        // queuedBytes 包含正在写入的块，写成功后才扣减，保证背压水位反映真实未完成字节
                        writing = true;
                    }
                    boolean writeOk = false;
                    try {
                        out.write(data);
                        out.flush();
                        writeOk = true;
                    } catch (Throwable e) {
                        if (isNormalDisconnect(e)) {
                            log.debugT("log.adapter.v16.ws-write-closed",
                                    "[adapter/v1_6] WebSocket 客户端写端断开: {0} - {1}", ip, e.toString());
                        } else {
                            log.warnT(e, "log.adapter.v16.ws-write-failed",
                                    "[adapter/v1_6] WebSocket 写回客户端失败: {0} - {1}", ip, String.valueOf(e), e);
                        }
                        synchronized (lock) {
                            queue.clear();
                            queuedBytes = 0;
                            closing = true;
                            writing = false;
                            lock.notifyAll();
                        }
                        closeQuietly(socket);
                        return;
                    } finally {
                        if (writeOk) {
                            boolean notifyWritable = false;
                            synchronized (lock) {
                                if (!closed) {
                                    queuedBytes = Math.max(0, queuedBytes - data.length);
                                    if (backpressured && queuedBytes <= LOW_WATER_BYTES) {
                                        backpressured = false;
                                        notifyWritable = true;
                                    }
                                }
                                writing = false;
                                if (queue.isEmpty() && closing) {
                                    lock.notifyAll();
                                }
                            }
                            if (notifyWritable) {
                                WsTunnel t = tunnel;
                                if (t != null) {
                                    try {
                                        t.onClientWritabilityChanged(true);
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                finishClose();
            }
        }

        private void readLoop() {
            byte[] buf = new byte[READ_BUF_BYTES];
            try {
                while (!closed) {
                    waitWhilePaused();
                    if (closed) {
                        break;
                    }
                    int n = in.read(buf);
                    if (n < 0) {
                        break;
                    }
                    if (n == 0) {
                        continue;
                    }
                    waitWhilePaused();
                    if (closed) {
                        break;
                    }
                    WsTunnel t = tunnel;
                    if (t == null) {
                        break;
                    }
                    t.onClientBytes(Arrays.copyOf(buf, n));
                }
            } catch (Throwable e) {
                if (!closed) {
                    if (isNormalDisconnect(e)) {
                        log.debugT("log.adapter.v16.ws-client-closed",
                                "[adapter/v1_6] WebSocket 客户端读端断开: {0} - {1}", ip, e.toString());
                    } else {
                        log.warnT(e, "log.adapter.v16.ws-client-error",
                                "[adapter/v1_6] WebSocket 客户端读异常: {0} - {1}", ip, String.valueOf(e), e);
                    }
                }
            } finally {
                notifyInactiveOnce();
                closeClient();
            }
        }

        private void waitWhilePaused() throws InterruptedException {
            synchronized (lock) {
                while (!autoRead && !closed && !closing) {
                    lock.wait();
                }
            }
        }

        private void notifyInactiveOnce() {
            if (inactiveNotified.compareAndSet(false, true)) {
                WsTunnel t = tunnel;
                if (t != null) {
                    try {
                        t.onClientInactive();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private void finishClose() {
            synchronized (lock) {
                closed = true;
                closing = true;
                queue.clear();
                queuedBytes = 0;
                writing = false;
                lock.notifyAll();
            }
            closeQuietly(socket);
            activeBridges.remove(this);
            activeSockets.remove(socket);
            notifyInactiveOnce();
        }

        void joinThreads(long timeoutMs) {
            long deadline = System.currentTimeMillis() + Math.max(100, timeoutMs);
            joinOne(readerThread, deadline);
            joinOne(writerThread, deadline);
        }

        private void joinOne(Thread t, long deadline) {
            if (t == null || t == Thread.currentThread()) {
                return;
            }
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                return;
            }
            try {
                t.join(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 回放首包字节的 Socket 包装：SSLSocketFactory.createSocket(Socket, host, port, autoClose) 需要已连接的
     * Socket；嗅探器已消费了 ClientHello 前若干字节，这里把其副本与原输入流拼接，供 SSLSocket 继续握手。
     */
    private static final class ReplaySocket extends Socket {
        private final Socket real;
        private final InputStream in;
        private final OutputStream out;

        ReplaySocket(Socket real, byte[] replay) throws IOException {
            this.real = real;
            this.in = new SequenceInputStream(new ByteArrayInputStream(replay), real.getInputStream());
            this.out = real.getOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return in;
        }

        @Override
        public OutputStream getOutputStream() {
            return out;
        }

        @Override
        public InetAddress getInetAddress() {
            return real.getInetAddress();
        }

        @Override
        public int getPort() {
            return real.getPort();
        }

        @Override
        public InetAddress getLocalAddress() {
            return real.getLocalAddress();
        }

        @Override
        public int getLocalPort() {
            return real.getLocalPort();
        }

        @Override
        public SocketAddress getRemoteSocketAddress() {
            return real.getRemoteSocketAddress();
        }

        @Override
        public SocketAddress getLocalSocketAddress() {
            return real.getLocalSocketAddress();
        }

        @Override
        public boolean isConnected() {
            return real.isConnected();
        }

        @Override
        public boolean isBound() {
            return real.isBound();
        }

        @Override
        public boolean isClosed() {
            return real.isClosed();
        }

        @Override
        public void close() throws IOException {
            real.close();
        }
    }

    // ===== 内部类：直连型 ServerSocket 包装 =====

    /**
     * 包装原监听 ServerSocket：MC 连接线程每次调用 {@code accept()} 时直接委托给 {@code real.accept()}
     * 并包装为 {@link SmartSocket}。
     *
     * <p>不再使用独立的转发 accept 线程与队列：1.6.4 的连接线程本身在 run() 循环里逐轮
     * {@code getfield d} 后调用 {@code accept()}，直连委托可以避免插件卸载时 accept 线程
     * 永久阻塞在 {@code real.accept()} 而持有 PluginClassLoader（导致停服 CME / 类加载器泄漏）。</p>
     */
    final class SniffingServerSocket extends ServerSocket {
        private final ServerSocket real;
        private final Object gate = new Object();
        private volatile boolean stopped;
        /** 当前是否有 MC 线程正阻塞在本包装器的 real.accept() 中（受 gate 保护）。 */
        private boolean waiting;

        SniffingServerSocket(ServerSocket real) throws IOException {
            super();
            this.real = real;
        }

        @Override
        public Socket accept() throws IOException {
            synchronized (gate) {
                if (stopped) {
                    throw new SocketException("sniffing server socket stopped");
                }
                waiting = true;
            }
            Socket s;
            try {
                s = real.accept();
            } finally {
                synchronized (gate) {
                    waiting = false;
                }
            }
            if (stopped) {
                closeQuietly(s);
                throw new SocketException("sniffing server socket stopped");
            }
            return new SmartSocket(s);
        }

        /** 标记停止并返回停止前是否有 MC 线程阻塞在 accept()（供卸载时发占位连接唤醒）。 */
        boolean markStopped() {
            synchronized (gate) {
                stopped = true;
                return waiting;
            }
        }

        @Override
        public void close() throws IOException {
            markStopped();
            try {
                real.close();
            } catch (Throwable ignored) {
            }
        }

        // 委托给 real（run() 循环可能查询端口信息）
        @Override
        public InetAddress getInetAddress() {
            return real.getInetAddress();
        }

        @Override
        public int getLocalPort() {
            return real.getLocalPort();
        }

        @Override
        public SocketAddress getLocalSocketAddress() {
            return real.getLocalSocketAddress();
        }

        @Override
        public boolean isBound() {
            return real.isBound();
        }
    }

    // ===== 内部类：智能 Socket（首包嗅探分流） =====

    /**
     * 包装真实 Socket：首次 getInputStream() 嗅探首包；HTTP 分流、MC 放行。
     */
    final class SmartSocket extends Socket {
        private final Socket real;
        private volatile InputStream sniffedStream;
        private volatile boolean httpTaken;

        SmartSocket(Socket real) {
            this.real = real;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            InputStream s = sniffedStream;
            if (s != null) {
                return s;
            }
            synchronized (this) {
                if (sniffedStream == null) {
                    sniffedStream = doSniff();
                }
                return sniffedStream;
            }
        }

        private InputStream doSniff() throws IOException {
            try {
                return doSniffInner();
            } catch (Exception e) {
                log.warnT(e, "log.adapter.v16.dosniff-failed", "[adapter/v1_6] doSniff 异常", e);
                throw e;
            }
        }

        private InputStream doSniffInner() throws IOException {
            log.debugT("log.adapter.v16.dosniff-start", "[adapter/v1_6] doSniff 开始: {0}", real.getRemoteSocketAddress());
            InputStream raw = real.getInputStream();
            int oldTimeout;
            try {
                oldTimeout = real.getSoTimeout();
            } catch (SocketException se) {
                oldTimeout = 0;
            }
            real.setSoTimeout(SNIFF_TIMEOUT_MS);
            // TLS 识别：仅当插件已配置 TLS 上下文时开启，避免把真实 MC 连接（首字节 0x02/0xFE/VarInt）误判为 TLS
            final boolean tlsEnabled = sslContextSupplier != null && sslContextSupplier.get() != null;
            ByteArrayOutputStream head = new ByteArrayOutputStream(SNIFF_MAX_BYTES);
            boolean http = false;
            boolean tls = false;
            try {
                while (true) {
                    int b = raw.read();
                    if (b < 0) {
                        break;
                    }
                    head.write(b);
                    byte[] h = head.toByteArray();
                    HttpByteProtocol.State st = HttpByteProtocol.classify(h, h.length, tlsEnabled);
                    log.debugT("log.adapter.v16.dosniff-classify", "[adapter/v1_6] doSniff classify: bytes={0} state={1} data={2}",
                            h.length, st, new String(h, java.nio.charset.StandardCharsets.ISO_8859_1));
                    if (st == HttpByteProtocol.State.HTTP_PLAIN) {
                        http = true;
                        break;
                    }
                    if (st == HttpByteProtocol.State.HTTP_TLS) {
                        tls = true;
                        break;
                    }
                    if (st == HttpByteProtocol.State.MC || h.length >= SNIFF_MAX_BYTES) {
                        break;
                    }
                }
            } catch (SocketTimeoutException e) {
                // 超时：按已读内容分类（不足则按 MC 放行）
            } finally {
                try {
                    real.setSoTimeout(oldTimeout);
                } catch (SocketException ignored) {
                }
            }
            byte[] h = head.toByteArray();
            if (tls) {
                // TLS 握手：在原生 Socket 上就地终止 TLS，解密后走现有 HTTP 链（与 1.7/1.8 同端口 HTTPS 一致）
                return doTls(h);
            }
            if (!http) {
                log.debugT("log.adapter.v16.dosniff-mc", "[adapter/v1_6] doSniff 判定非HTTP放行MC: bytes={0}", h.length);
                // MC / UNKNOWN（无 TLS 上下文时 TLS 也落此分支）→ 首包+原流拼接
                return new SequenceInputStream(new ByteArrayInputStream(h), raw);
            }
            log.debugT("log.adapter.v16.dosniff-http", "[adapter/v1_6] doSniff 判定明文HTTP，分流HTTP线程: bytes={0}", h.length);
            // HTTP 分流：真实 Socket 交给插件线程池；向 MC 侧返回 EOF 流（PendingConnection 快速失败）
            httpTaken = true;
            InputStream httpIn = new SequenceInputStream(new ByteArrayInputStream(h), raw);
            OutputStream httpOut = real.getOutputStream();
            handleHttpConnection(httpIn, httpOut, real, real.getInetAddress(), false);
            return new ByteArrayInputStream(new byte[0]);
        }

        /**
         * TLS 分支：把已嗅探出的 ClientHello 首包回放给 SSLSocket，在原生连接上就地完成 TLS 握手，
         * 解密后的明文流交给 HTTP 线程池（与 1.7/1.8 同端口 HTTPS 语义一致）。MC 侧拿到 EOF 流快速失败。
         */
        private InputStream doTls(byte[] peeked) throws IOException {
            SSLContext ctx = sslContextSupplier == null ? null : sslContextSupplier.get();
            if (ctx == null) {
                // 防御：上下文在并发下不可用，回退 MC 放行
                log.warnT("log.adapter.v16.tls-unavailable", "[adapter/v1_6] TLS 上下文不可用，按 MC 放行: bytes={0}", peeked.length);
                return new SequenceInputStream(new ByteArrayInputStream(peeked), real.getInputStream());
            }
            Socket replay = new ReplaySocket(real, peeked);
            SSLSocket ssl = (SSLSocket) ctx.getSocketFactory()
                    .createSocket(replay, real.getInetAddress().getHostAddress(), real.getPort(), true);
            ssl.setUseClientMode(false);
            log.debugT("log.adapter.v16.dosniff-tls", "[adapter/v1_6] doSniff 判定TLS，就地升级 HTTPS: bytes={0}", peeked.length);
            httpTaken = true;
            handleHttpConnection(ssl.getInputStream(), ssl.getOutputStream(), ssl, real.getInetAddress(), true);
            return new ByteArrayInputStream(new byte[0]);
        }

        // ===== 委托给真实 Socket（PendingConnection 对 Socket 的所有访问透明） =====

        @Override
        public OutputStream getOutputStream() throws IOException {
            OutputStream realOut = real.getOutputStream();
            if (httpTaken) {
                // HTTP 分流后：MC 侧 NetworkManager 断开时会 close() 该流（DataOutputStream→BufferedOutputStream→本流），
                // 若放行会关闭 real 写端，导致 HTTP 线程写响应失败（Socket closed）。
                // 拦截 close（仅 flush），连接生命周期由 HTTP 线程管理。
                return new FilterOutputStream(realOut) {
                    @Override
                    public void close() throws IOException {
                        flush();
                    }
                };
            }
            return realOut;
        }

        @Override
        public InetAddress getInetAddress() {
            return real.getInetAddress();
        }

        @Override
        public int getPort() {
            return real.getPort();
        }

        @Override
        public InetAddress getLocalAddress() {
            return real.getLocalAddress();
        }

        @Override
        public int getLocalPort() {
            return real.getLocalPort();
        }

        @Override
        public SocketAddress getRemoteSocketAddress() {
            return real.getRemoteSocketAddress();
        }

        @Override
        public SocketAddress getLocalSocketAddress() {
            return real.getLocalSocketAddress();
        }

        @Override
        public boolean isConnected() {
            return real.isConnected();
        }

        @Override
        public boolean isClosed() {
            return real.isClosed();
        }

        @Override
        public boolean isBound() {
            return real.isBound();
        }

        @Override
        public boolean isInputShutdown() {
            return real.isInputShutdown();
        }

        @Override
        public boolean isOutputShutdown() {
            return real.isOutputShutdown();
        }

        @Override
        public void setSoTimeout(int timeout) throws SocketException {
            real.setSoTimeout(timeout);
        }

        @Override
        public int getSoTimeout() throws SocketException {
            return real.getSoTimeout();
        }

        @Override
        public void setTcpNoDelay(boolean on) throws SocketException {
            real.setTcpNoDelay(on);
        }

        @Override
        public boolean getTcpNoDelay() throws SocketException {
            return real.getTcpNoDelay();
        }

        @Override
        public void shutdownInput() throws IOException {
            real.shutdownInput();
        }

        @Override
        public void shutdownOutput() throws IOException {
            real.shutdownOutput();
        }

        @Override
        public void close() throws IOException {
            if (httpTaken) {
                return; // 已移交给 HTTP 线程，由 HTTP 线程管理连接生命周期
            }
            real.close();
        }
    }
}
