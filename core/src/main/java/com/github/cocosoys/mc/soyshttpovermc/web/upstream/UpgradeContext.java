package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import io.netty.channel.ChannelHandlerContext;

import java.util.Map;

/**
 * 一次 WebSocket 升级请求的上下文（在 SOYS 嗅探器完成 TLS 解密与网关策略之后构建）。
 *
 * <p>关键约束：{@link #getSnifferCtx()} 位于 {@code SslHandler} 之后，
 * TLS 连接写回必须经它（否则浏览器收到明文）；明文连接写回需走
 * {@code pipeline().firstContext()}，由 {@link #writeToClient(io.netty.buffer.ByteBuf)}
 * 统一处理这个差异。</p>
 *
 * <p>纯数据部分由 {@link WsTunnelMeta} 承载，本类仅额外持有 core netty 的
 * {@link ChannelHandlerContext}，以兼容核心路径既有的写入语义。</p>
 *
 * <p>该类不可变，可安全跨线程使用（channel 与 ctx 的写操作由 Netty 内部调度）。</p>
 */
public final class UpgradeContext {

    /** 嗅探器 handler 在 pipeline 中的名字（与 SocketSniffer#install 一致）。 */
    public static final String SNIFFER_HANDLER_NAME = "http-over-mc-sniffer";

    private final ChannelHandlerContext snifferCtx;
    private final WsTunnelMeta meta;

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
        this(snifferCtx, new WsTunnelMeta(tls, method, rawPath, remoteIp, headers, target, localPrefix, handlerName));
    }

    public UpgradeContext(ChannelHandlerContext snifferCtx, WsTunnelMeta meta) {
        this.snifferCtx = snifferCtx;
        this.meta = meta == null
                ? new WsTunnelMeta(false, "GET", "/", "0.0.0.0", null, null, null) : meta;
    }

    public ChannelHandlerContext getSnifferCtx() {
        return snifferCtx;
    }

    /** 纯数据上下文（供共享 WS 状态机使用）。 */
    public WsTunnelMeta getMeta() {
        return meta;
    }

    public boolean isTls() {
        return meta.isTls();
    }

    public String getMethod() {
        return meta.getMethod();
    }

    public String getRawPath() {
        return meta.getRawPath();
    }

    public String getCleanPath() {
        return meta.getCleanPath();
    }

    public String getQuery() {
        return meta.getQuery();
    }

    public String getRemoteIp() {
        return meta.getRemoteIp();
    }

    public Map<String, String> getHeaders() {
        return meta.getHeaders();
    }

    public UpstreamTarget getTarget() {
        return meta.getTarget();
    }

    public String getLocalPrefix() {
        return meta.getLocalPrefix();
    }

    public String getHandlerName() {
        return meta.getHandlerName();
    }

    public String upstreamPath() {
        return meta.upstreamPath();
    }

    /** 上游路径 + 原始 query（用于握手请求行）。 */
    public String upstreamPathWithQuery() {
        return meta.upstreamPathWithQuery();
    }

    /** 大小写不敏感地取请求头。 */
    public String header(String name) {
        return meta.header(name);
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
        if (meta.isTls()) {
            snifferCtx.writeAndFlush(buf);
        } else {
            snifferCtx.pipeline().firstContext().writeAndFlush(buf);
        }
    }
}