package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import java.net.MalformedURLException;
import java.net.URL;

/**
 * 上游转播目标（不可变值对象）。
 *
 * <p>描述"把某个本地路径前缀转播到哪个外部服务"：baseUrl 指向上游根地址，
 * 其余字段控制 TLS 校验、超时、体积上限与并发隧道的上限。</p>
 *
 * <p><b>为什么不复用 NetworkPage / WebInterceptor</b>：前者是"固定路径返回预先准备的一份内容"
 * （{@code load()} 无参、注册键写死 {@code "GET " + path}），后者只能返回有限字节 body，
 * 都无法表达"按请求转发到上游"与"101 之后接管连接"的语义。</p>
 */
public final class UpstreamTarget {

    /** 默认连接超时（毫秒）。 */
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
    /** 默认读超时（毫秒）。 */
    private static final int DEFAULT_READ_TIMEOUT_MS = 20000;
    /** 默认响应体上限（字节）：8 MiB，足以覆盖 selkies 约 759 KB 的主 JS。 */
    private static final int DEFAULT_MAX_BODY_BYTES = 8 * 1024 * 1024;
    /** 默认并发隧道上限。 */
    private static final int DEFAULT_MAX_TUNNELS = 8;

    private final String baseUrl;
    private final String scheme;
    private final String host;
    private final int port;
    private final boolean insecureTls;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int maxBodyBytes;
    private final int maxTunnels;
    private final boolean websocket;

    /**
     * 全参构造。
     *
     * @param baseUrl         上游根地址，如 {@code https://192.168.59.128:8080}（末尾斜杠可省略）
     * @param insecureTls     是否跳过上游证书校验（自签证书场景需为 true）
     * @param connectTimeoutMs 连接超时（&lt;=0 取默认 5000）
     * @param readTimeoutMs    读超时（&lt;=0 取默认 20000）
     * @param maxBodyBytes     普通请求响应体上限（&lt;=0 取默认 8 MiB）
     * @param maxTunnels       并发 WebSocket 隧道上限（&lt;=0 取默认 8）
     * @param websocket        是否允许该前缀上的 Upgrade 隧道
     */
    public UpstreamTarget(String baseUrl, boolean insecureTls, int connectTimeoutMs,
                          int readTimeoutMs, int maxBodyBytes, int maxTunnels, boolean websocket) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("baseUrl 不能为空");
        }
        String b = baseUrl.trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        URL u;
        try {
            u = new URL(b);
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("baseUrl 非法: " + baseUrl, e);
        }
        String proto = u.getProtocol() == null ? "https" : u.getProtocol().toLowerCase();
        if (!"http".equals(proto) && !"https".equals(proto)) {
            throw new IllegalArgumentException("仅支持 http/https 上游: " + baseUrl);
        }
        String h = u.getHost();
        if (h == null || h.isEmpty()) {
            throw new IllegalArgumentException("baseUrl 缺少主机: " + baseUrl);
        }
        this.baseUrl = b;
        this.scheme = proto;
        this.host = h;
        this.port = u.getPort() > 0 ? u.getPort() : u.getDefaultPort();
        this.insecureTls = insecureTls;
        this.connectTimeoutMs = connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_CONNECT_TIMEOUT_MS;
        this.readTimeoutMs = readTimeoutMs > 0 ? readTimeoutMs : DEFAULT_READ_TIMEOUT_MS;
        this.maxBodyBytes = maxBodyBytes > 0 ? maxBodyBytes : DEFAULT_MAX_BODY_BYTES;
        this.maxTunnels = maxTunnels > 0 ? maxTunnels : DEFAULT_MAX_TUNNELS;
        this.websocket = websocket;
    }

    /** 便捷构造：默认不跳过证书校验。 */
    public static UpstreamTarget of(String baseUrl) {
        return of(baseUrl, false);
    }

    /** 便捷构造：insecureTls=true 时跳过上游证书校验（自签证书）。 */
    public static UpstreamTarget of(String baseUrl, boolean insecureTls) {
        return new UpstreamTarget(baseUrl, insecureTls, DEFAULT_CONNECT_TIMEOUT_MS,
                DEFAULT_READ_TIMEOUT_MS, DEFAULT_MAX_BODY_BYTES, DEFAULT_MAX_TUNNELS, true);
    }

    /** 仅用于普通 HTTP 转播（关闭 WebSocket 隧道）。 */
    public UpstreamTarget withoutWebSocket() {
        return new UpstreamTarget(baseUrl, insecureTls, connectTimeoutMs, readTimeoutMs,
                maxBodyBytes, maxTunnels, false);
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getScheme() {
        return scheme;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public boolean isInsecureTls() {
        return insecureTls;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public int getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public int getMaxTunnels() {
        return maxTunnels;
    }

    public boolean isWebsocket() {
        return websocket;
    }

    /** 上游 authority（host:port），用于 Host 头与日志。 */
    public String authority() {
        return host + ":" + port;
    }

    /** 上游 origin（scheme://host:port），用于 WebSocket Origin 头。 */
    public String origin() {
        return scheme + "://" + authority();
    }

    /**
     * 拼出上游完整 URL。
     *
     * @param upstreamPath 已剥离本地前缀的上游路径（以 / 开头）
     * @param query        原始 query（不含 ?），可为 null
     */
    public String resolve(String upstreamPath, String query) {
        String p = upstreamPath == null || upstreamPath.isEmpty() ? "/" : upstreamPath;
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        StringBuilder sb = new StringBuilder(baseUrl.length() + p.length() + 64);
        sb.append(baseUrl).append(p);
        if (query != null && !query.isEmpty()) {
            sb.append('?').append(query);
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return "UpstreamTarget{" + baseUrl + ", insecureTls=" + insecureTls
                + ", maxTunnels=" + maxTunnels + ", websocket=" + websocket + '}';
    }
}
