package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次 WebSocket 升级请求的纯数据上下文（与 netty 传输层解耦）。
 *
 * <p>core 内置路径（{@link UpgradeContext}）与 adapter 反射路径（{@code AbstractNettyHttpSniffer}）
 * 以及 standalone-server 都统一构造本类，交给共享的 {@link WsTunnel} 状态机使用。</p>
 */
public final class WsTunnelMeta {

    /** 默认嗅探器 handler 名（与 SocketSniffer / AbstractNettyHttpSniffer 一致）。 */
    public static final String DEFAULT_HANDLER_NAME = "http-over-mc-sniffer";

    private final boolean tls;
    private final String method;
    private final String rawPath;
    private final String cleanPath;
    private final String query;
    private final String remoteIp;
    private final Map<String, String> headers;
    private final UpstreamTarget target;
    private final String localPrefix;
    private final String handlerName;

    public WsTunnelMeta(boolean tls, String method, String rawPath, String remoteIp,
                        Map<String, String> headers, UpstreamTarget target, String localPrefix) {
        this(tls, method, rawPath, remoteIp, headers, target, localPrefix, DEFAULT_HANDLER_NAME);
    }

    public WsTunnelMeta(boolean tls, String method, String rawPath, String remoteIp,
                        Map<String, String> headers, UpstreamTarget target, String localPrefix,
                        String handlerName) {
        this.tls = tls;
        this.method = method;
        this.rawPath = rawPath == null ? "/" : rawPath;
        this.cleanPath = UpstreamRegistry.stripQuery(this.rawPath);
        this.query = UpstreamRegistry.queryOf(this.rawPath);
        this.remoteIp = remoteIp == null ? "0.0.0.0" : remoteIp;
        this.headers = headers == null
                ? Collections.<String, String>emptyMap()
                : new LinkedHashMap<String, String>(headers);
        this.target = target;
        this.localPrefix = UpstreamRegistry.normalizePrefix(localPrefix);
        this.handlerName = handlerName == null ? DEFAULT_HANDLER_NAME : handlerName;
    }

    public boolean isTls() {
        return tls;
    }

    public String getMethod() {
        return method;
    }

    public String getRawPath() {
        return rawPath;
    }

    public String getCleanPath() {
        return cleanPath;
    }

    public String getQuery() {
        return query;
    }

    public String getRemoteIp() {
        return remoteIp;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public UpstreamTarget getTarget() {
        return target;
    }

    public String getLocalPrefix() {
        return localPrefix;
    }

    public String getHandlerName() {
        return handlerName;
    }

    /**
     * 剥离本地前缀后的上游路径（以 / 开头）。
     * 例：本地 {@code /web/plugins/WebGame/cloud/1/live/api/status} + 前缀
     * {@code /web/plugins/WebGame/cloud/1/live} → {@code /api/status}。
     */
    public String upstreamPath() {
        if (localPrefix == null || localPrefix.isEmpty()) {
            return cleanPath;
        }
        String rest;
        if (cleanPath.equals(localPrefix)) {
            rest = "/";
        } else if (cleanPath.startsWith(localPrefix + "/")) {
            rest = cleanPath.substring(localPrefix.length());
        } else {
            // 理论上不会走到（调用方已按前缀匹配）；保守回退为原路径，避免误切
            rest = cleanPath;
        }
        if (rest.isEmpty()) {
            rest = "/";
        }
        if (!rest.startsWith("/")) {
            rest = "/" + rest;
        }
        return rest;
    }

    /** 上游路径 + 原始 query（用于握手请求行）。 */
    public String upstreamPathWithQuery() {
        String p = upstreamPath();
        return query == null || query.isEmpty() ? p : p + "?" + query;
    }

    /** 大小写不敏感地取请求头。 */
    public String header(String name) {
        if (name == null || headers.isEmpty()) {
            return null;
        }
        String direct = headers.get(name);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }
}