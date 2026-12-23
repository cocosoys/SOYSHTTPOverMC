package com.github.cocosoys.mc.soyshttpovermc.identity;

import lombok.CustomLog;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.function.Function;

/**
 * 玩家名字访问器 —— <b>大小写精确</b>（1.5.0 修正）。
 *
 * <p><b>为什么不归一</b>：Minecraft <b>离线服</b>（{@code online-mode=false}）中玩家名区分大小写，
 * {@code Admin} 与 {@code admin} 是两个独立玩家：离线 UUID =
 * {@code UUID.nameUUIDFromBytes("OfflinePlayer:" + name)}，名字<b>原样</b>参与派生，
 * 二者 UUID 不同、存档不同、权限与 OP 记录也不同。</p>
 *
 * <p>1.5.0 初版曾把名字统一折叠成小写（在线名单 / OP 名单 / 登录插件真名 / 服务端 .dat 纠正），
 * 试图修复"同一玩家三种拼写导致 403"。实测确认那些拼写<b>本就是不同玩家</b>，403 是正确拒绝；
 * 归一反而让 {@code Admin} 继承 {@code admin} 的 OP 权限，可越权编辑 MCERP 等管理端内容。
 * 故此修正撤销全部折叠，恢复大小写精确语义（等同 1.4.1 的 {@code getPlayerExact} 行为）。</p>
 *
 * <p>本类仅提供三个精确访问入口，权威拼写即输入本身（仅 trim）：
 * <ul>
 *   <li>{@link #canonical(String)} — 名字归一＝trim，不再改大小写；</li>
 *   <li>{@link #online(String)} — {@code Bukkit.getPlayerExact}（大小写敏感）；</li>
 *   <li>{@link #isOp(String)} — 在线用 {@code Player#isOp()}，离线用
 *       {@code Bukkit.getOfflinePlayer(name).isOp()}（离线 UUID 按原样名字派生，天然区分大小写）。</li>
 * </ul>
 *
 * <p>不再维护权威名缓存（无解析链，trim 为 O(n) 纯函数）。
 * {@link #setNameResolver(Function)} / {@link #clearCache()} / {@link #invalidate(String)}
 * 保留为兼容空实现，供 1.5.0 初版调用方无感过渡。</p>
 *
 * @since 1.5.0
 */
@CustomLog
public final class PlayerNames {

    private PlayerNames() {
    }

    /**
     * 名字归一：仅去首尾空白，<b>保留原始大小写</b>。
     *
     * @param raw 玩家名
     * @return trim 后的名字；空白返回 null
     */
    public static String canonical(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * 在线玩家查找（大小写精确）。{@code Bukkit#getPlayerExact} 的薄封装；
     * 该方法在 1.6.4~1.26 均存在且签名稳定，无需反射。
     *
     * @param raw 玩家名
     * @return 大小写完全匹配的在线玩家；不在线返回 null
     */
    public static Player online(String raw) {
        String name = canonical(raw);
        if (name == null) {
            return null;
        }
        return Bukkit.getPlayerExact(name);
    }

    /**
     * 玩家是否在线（大小写精确）。
     */
    public static boolean isOnline(String raw) {
        return online(raw) != null;
    }

    /**
     * 是否 OP（大小写精确）。
     *
     * <p>在线：用 {@code Player#isOp()}（该玩家自己的 OP 状态）；
     * 离线：{@code Bukkit.getOfflinePlayer(name).isOp()} —— 离线状况下服务端按<b>原样名字</b>
     * 派生 UUID，{@code Admin} 与 {@code admin} 落到两条不同记录，互不继承。</p>
     *
     * @param raw 玩家名
     * @return 是否 OP
     */
    public static boolean isOp(String raw) {
        String name = canonical(raw);
        if (name == null) {
            return false;
        }
        try {
            Player online = Bukkit.getPlayerExact(name);
            if (online != null) {
                return online.isOp();
            }
            OfflinePlayer offline = Bukkit.getOfflinePlayer(name);
            return offline != null && offline.isOp();
        } catch (Throwable t) {
            log.debugT(t, "log.identity.op-check-fail", "[identity] OP 判定失败: {0} ({1})", name, t);
            return false;
        }
    }

    /**
     * @deprecated 大小写精确模式下不再有登录插件真名解析；保留空实现仅为兼容 1.5.0 初版调用方。
     */
    @Deprecated
    public static void setNameResolver(Function<String, String> resolver) {
        // no-op：精确语义下权威拼写即输入本身，不接受外部改写
    }

    /**
     * 兼容空实现：精确模式下无缓存。
     */
    public static void invalidate(String raw) {
        // no-op
    }

    /**
     * 兼容空实现：精确模式下无缓存。
     */
    public static void clearCache() {
        // no-op
    }
}
