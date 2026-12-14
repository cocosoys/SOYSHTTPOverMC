package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import java.util.Map;

/**
 * 升级隧道 SPI：把一个命中上游前缀的 HTTP Upgrade 请求接管为长连接。
 *
 * <p>实现方必须在 {@link #start(UpgradeContext)} 内完成：
 * 上游建连 → 转发握手 → 回写 101 → 摘除 HTTP 嗅探器 → 双向字节泵。
 * <b>注意：101 之后不能再复用 FrameProto 的整包响应模型</b>，否则 30fps 码流会被逐帧
 * 拆成独立响应帧，既丢语义又打爆内存。</p>
 */
public interface UpgradeTunnel {

    /**
     * 是否认领该请求。
     *
     * @param method  请求方法（本实现只认 GET）
     * @param path    请求路径（含 query）
     * @param headers 请求头
     */
    boolean matches(String method, String path, Map<String, String> headers);

    /**
     * 接管并建立隧道（调用后调用方必须立即 return，不得再走普通响应写回）。
     */
    void start(UpgradeContext ctx);

    /**
     * 判断是否为 WebSocket 升级请求（{@code Upgrade: websocket} 且 {@code Connection} 含 Upgrade）。
     */
    static boolean isWebSocketUpgrade(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        String upgrade = null;
        String connection = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() == null) {
                continue;
            }
            if ("Upgrade".equalsIgnoreCase(e.getKey())) {
                upgrade = e.getValue();
            } else if ("Connection".equalsIgnoreCase(e.getKey())) {
                connection = e.getValue();
            }
        }
        if (upgrade == null || connection == null) {
            return false;
        }
        return upgrade.toLowerCase().contains("websocket")
                && connection.toLowerCase().contains("upgrade");
    }
}
