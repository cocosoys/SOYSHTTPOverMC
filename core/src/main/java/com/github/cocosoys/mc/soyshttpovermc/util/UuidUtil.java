package com.github.cocosoys.mc.soyshttpovermc.util;

import com.github.cocosoys.mc.soyshttpovermc.identity.IdentityKeys;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.UUID;

/**
 * 玩家身份工具：UUID 解析 / 身份键归一（版本安全封装）。
 *
 * <ul>
 *   <li>玩家名 → 离线 UUID：1.7.10+ 复用 MC 自带 {@link Bukkit#getOfflinePlayer(String)}
 *       → {@link OfflinePlayer#getUniqueId()}；<b>1.6.4 无该方法，恒返回 null</b>
 *       （能力探测见 {@link IdentityKeys#uuidApiAvailable()}，绝不触发 NoSuchMethodError）；</li>
 *   <li>UUID 解析：复用 JDK 标准 {@link UUID#fromString(String)}（宽容封装带/不带横线），无自造算法；</li>
 *   <li>身份归一 {@link #keyOf(String)}：<b>语义由版本决定</b>——见 {@link IdentityKeys} 的不变量说明。
 *       1.7.10+ 返回标准 UUID；1.6.4 返回玩家名（大小写规则见 {@code permission.identity.name-key}）。</li>
 * </ul>
 *
 * <p><b>INVARIANT</b>：{@code keyOf} 的返回值不是恒为 UUID，禁止对其调用
 * {@link UUID#fromString(String)}，也禁止在日志里无条件标记为 "uuid"。</p>
 *
 * @since 1.5.0（1.5.0 起改为版本安全 + 委托 {@link IdentityKeys}）
 */
public final class UuidUtil {

    private UuidUtil() {
    }

    /**
     * 由玩家名取 MC 自带离线 UUID（算法跟随服务器版本）。
     * <p>1.6.4 无 {@code OfflinePlayer#getUniqueId()} → 恒返回 null。</p>
     *
     * @param name 玩家名
     * @return 离线 UUID；空白 / 1.6.4 / 失败返回 null
     */
    public static UUID uuidOf(String name) {
        String s = IdentityKeys.uuidOfName(name);
        return s == null ? null : parseUuid(s);
    }

    /**
     * 由 UUID 取 MC 玩家名。
     * <p>1.6.4 无 {@code Bukkit#getOfflinePlayer(UUID)} 重载 → 恒返回 null。</p>
     *
     * @param uuid 玩家 UUID
     * @return 玩家名；不可用 / 失败返回 null
     */
    public static String nameOf(UUID uuid) {
        return IdentityKeys.nameOfUuid(uuid);
    }

    /**
     * 宽容解析 UUID：基于 JDK 标准 {@link UUID#fromString(String)}；带横线 / 无横线均可；非法返回 null。
     */
    public static UUID parseUuid(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        try {
            if (t.length() == 32 && t.indexOf('-') < 0) {
                // 无横线 32 位：补回标准 8-4-4-4-12 横线位置后再交给 JDK 解析
                return UUID.fromString(t.replaceFirst(
                        "(\\w{8})(\\w{4})(\\w{4})(\\w{4})(\\w{12})", "$1-$2-$3-$4-$5"));
            }
            return UUID.fromString(t);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 是否为合法 UUID 字符串（带/不带横线）。
     */
    public static boolean isUuid(String s) {
        return parseUuid(s) != null;
    }

    /**
     * 身份标识 → 身份键（{@code identity_key}）。
     *
     * <p>1.7.10+：标准小写 UUID 字符串；1.6.4：玩家名（{@code name-key} 规则归一）。
     * 空白输入返回空串。</p>
     *
     * @param identity 玩家名或 UUID（带/不带横线）
     * @return 身份键；空白返回空串
     */
    public static String keyOf(String identity) {
        return IdentityKeys.keyOf(identity);
    }
}
