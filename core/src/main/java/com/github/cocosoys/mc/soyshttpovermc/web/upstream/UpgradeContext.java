package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import io.netty.channel.ChannelHandlerContext;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次 WebSocket 升级请求的上下文（在 SOYS 嗅探器完成 TLS 解密与网关策略之后构建）。
 *
 * <p>关键约束：{@link #getSnifferCtx()} 位于 {@code SslHandler} 之后，
 * TLS 连接写回必须经它（否则浏览器收到明文）；明文连接写回需走
 * {@code pipeline().firstContext()}，由 {@link #writeToClient(io.netty.buffer.ByteBuf)}
 * 统一处理这个差异。</p>
 *
 * <p>该类不可变，可安全跨线程使用（channel 与 ctx 的写操作由 Netty 内部调度）。</p>
 */
public final class UpgradeContext {

    /** 嗅探器 handler 在 pipeline 中的名字（与 SocketSniffer#install 一致）。 */
    public static final String SNIFFER_HANDLER_NAME = "http-over-mc-sniffer";

    private final ChannelHandlerContext snifferCtx;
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

    public UpgradeContext(ChannelHandlerContext snifferCtx, boolean tls,
                          String method, String rawPath, String remoteIp,
                          Map<String, String> headers, UpstreamTarget target,
                          String localPrefix) {
        this(snifferCtx, tls, method, rawPath, remoteIp, headers, target, localPrefix, SNIFFER_HANDLER_NAME);
    }

    public UpgradeContext(ChannelHandlerContext snifferCtx, boolean tls,
                          String method, String rawPath, String remoteIp,
                          Map<String, String> headers, UpstreamTarget target,
                          String localPrefix, String handlerName) {
        this.snifferCtx = snifferCtx;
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
        this.handlerName = handlerName == null ? SNIFFER_HANDLER_NAME : handlerName;
    }

    public ChannelHandlerContext getSnifferCtx() {
        return snifferCtx;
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

    /**
     * 统一写回出口：
     * <ul>
     *   <li>TLS：经 {@code ctx} 出站，先过 {@code SslHandler} 加密；</li>
     *   <li>明文：经 {@code pipeline().firstContext()} 直接写 socket，绕过 MC 出站编码器。</li>
     * </ul>
     * 与 {@code SocketSniffer#writeResponse} 的既有经验保持一致，不要新写一套。
     */
    public void writeToClient(io.netty.buffer.ByteBuf buf) {
        if (tls) {
            snifferCtx.writeAndFlush(buf);
        } else {
            snifferCtx.pipeline().firstContext().writeAndFlush(buf);
        }
    }
}
