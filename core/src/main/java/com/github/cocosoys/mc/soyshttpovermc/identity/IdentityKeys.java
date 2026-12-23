package com.github.cocosoys.mc.soyshttpovermc.identity;

import com.github.cocosoys.mc.soyshttpovermc.util.UuidUtil;
import lombok.CustomLog;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.Locale;
import java.util.UUID;

/**
 * 玩家身份键的唯一计算入口（1.6.4 / 1.7.10+ 双语义）。
 *
 * <p><b>INVARIANT（不变量，改动前必读）</b>：{@code identity_key} 的语义由服务端能力决定，
 * <b>不是恒为 UUID</b>：</p>
 * <ul>
 *   <li><b>1.7.10+</b>：值为标准小写 UUID（36 位，含 {@code -}）；
 *       {@code soys_perm_user.uuid} 同值；{@code player} 为权威真名。</li>
 *   <li><b>1.6.4</b>：值为玩家名（{@code [a-zA-Z0-9_]{1,16}}，<b>不含 {@code -}</b>）；
 *       {@code soys_perm_user.uuid} 恒为 {@code null}；{@code player} 为权威真名。</li>
 * </ul>
 *
 * <p><b>禁止</b>：</p>
 * <ol>
 *   <li>在业务层对该值调用 {@link UUID#fromString(String)}（1.6.4 会直接抛异常）；</li>
 *   <li>假设该值长度恒为 36；</li>
 *   <li>在日志 / 审计 / 前端把它无条件标为 "uuid"（1.6.4 上它其实是名字）；</li>
 *   <li>在 1.6.4 上调用 {@link OfflinePlayer#getUniqueId()}（该方法在 1.6.4 不存在，
 *       编译期绑定会在运行期抛 {@code NoSuchMethodError}，本类已统一做能力探测）。</li>
 * </ol>
 *
 * <p>值域可判别性：玩家名不含 {@code -}，UUID 必含 4 个 {@code -}，两者值域不相交，
 * 因此同一列可以安全承载两种语义（升级后可按格式分流识别遗留键）。</p>
 *
 * @since 1.5.0
 */
@CustomLog
public final class IdentityKeys {

    /** 是否处于「名字即身份」模式（1.6.4 或运维强制 name）。 */
    private static volatile boolean nameMode = false;

    /**
     * 名字模式是否保留原始大小写（true=大小写敏感；false=统一小写）。
     * 默认 true（安全侧）：离线服下 lowercase 会让 Admin 继承 admin 的 OP 权限（跨玩家越权），
     * 只有在 {@code IdentityConfig} 显式配置 lowercase 时才置 false。
     */
    private static volatile boolean exactNames = true;

    /** 是否已完成一次装配（避免未装配时静默走默认值）。 */
    private static volatile boolean configured = false;

    /** 服务端是否提供 {@code OfflinePlayer#getUniqueId()}（1.6.4 为 false）；null=未探测。 */
    private static volatile Boolean uuidApiAvailable;

    private IdentityKeys() {
    }

    /**
     * 装配身份模型（启动 / 热重载时调用一次，幂等）。
     *
     * @param name       是否名字即身份
     * @param exactNames 名字模式是否保留原始大小写
     */
    public static void configure(boolean name, boolean exactNames) {
        IdentityKeys.nameMode = name;
        IdentityKeys.exactNames = exactNames;
        IdentityKeys.configured = true;
        log.infoT("log.identity.configured", "[identity] 身份模型已装配: nameMode={0}, exactNames={1}, uuidApi={2}",
                name, exactNames, uuidApiAvailable());
    }

    /** 是否已装配（未装配时按「UUID 模式」的默认行为运行）。 */
    public static boolean isConfigured() {
        return configured;
    }

    /** 是否名字即身份（1.6.4 / 强制 name）。 */
    public static boolean nameMode() {
        return nameMode;
    }

    /** 名字模式是否保留原始大小写。 */
    public static boolean exactNames() {
        return exactNames;
    }

    /**
     * 当前服务端是否具备 UUID API（{@code OfflinePlayer#getUniqueId()}）。
     * 反射探测一次后缓存；1.6.4 为 false。
     */
    public static boolean uuidApiAvailable() {
        Boolean cached = uuidApiAvailable;
        if (cached != null) {
            return cached;
        }
        boolean available;
        try {
            Class.forName("org.bukkit.OfflinePlayer").getMethod("getUniqueId");
            available = true;
        } catch (Throwable t) {
            available = false;
            log.infoT("log.identity.no-uuid-api",
                    "[identity] 当前服务端无 OfflinePlayer#getUniqueId（1.6.4），身份键降级为玩家名");
        }
        uuidApiAvailable = available;
        return available;
    }

    /**
     * 身份键（{@code soys_perm_user.identity_key} / 权限表 {@code ownerId} / API Key 绑定值）。
     *
     * <p>名字模式：UUID 形态的输入原样保留（视为外部显式指定的不透明键），
     * 否则按 {@code name-key} 规则归一（lowercase=统一小写，exact=保留原样）。</p>
     * <p>UUID 模式：UUID 形态原样归一；玩家名则取服务端派生 UUID（算法跟随版本）。</p>
     *
     * @param identity 玩家名或 UUID（带/不带横线）
     * @return 身份键；空白输入返回空串
     */
    public static String keyOf(String identity) {
        if (identity == null) {
            return "";
        }
        String s = identity.trim();
        if (s.isEmpty()) {
            return "";
        }
        UUID parsed = UuidUtil.parseUuid(s);
        if (nameMode) {
            if (parsed != null) {
                return parsed.toString();
            }
            return exactNames ? s : s.toLowerCase(Locale.ROOT);
        }
        if (parsed != null) {
            return parsed.toString();
        }
        String uuid = uuidOfName(s);
        return uuid == null ? "" : uuid;
    }

    /**
     * 写入 {@code soys_perm_user.uuid} 列的值：名字模式恒为 {@code null}，UUID 模式为身份键。
     *
     * @param identity 玩家名或 UUID
     * @return 可写入 uuid 列的值；名字模式或无法解析返回 null
     */
    public static String uuidColumnOf(String identity) {
        if (nameMode) {
            return null;
        }
        String key = keyOf(identity);
        return key.isEmpty() ? null : key;
    }

    /**
     * 身份键对应的人类可读名字（写入 {@code player} 列 / 展示用）。
     *
     * @param identity 玩家名或 UUID
     * @return 玩家名；UUID 形态在 1.6.4 上无法反查返回 null；空白返回 null
     */
    public static String playerNameOf(String identity) {
        if (identity == null) {
            return null;
        }
        String s = identity.trim();
        if (s.isEmpty()) {
            return null;
        }
        UUID parsed = UuidUtil.parseUuid(s);
        if (parsed == null) {
            return s;
        }
        return nameOfUuid(parsed);
    }

    /**
     * 由玩家名取服务端派生 UUID（1.6.4 上恒返回 null，<b>绝不</b>调用不存在的 API）。
     *
     * @param name 玩家名
     * @return UUID 字符串；不可用 / 失败返回 null
     */
    public static String uuidOfName(String name) {
        if (name == null || name.trim().isEmpty() || !uuidApiAvailable()) {
            return null;
        }
        try {
            OfflinePlayer player = Bukkit.getOfflinePlayer(name.trim());
            if (player == null) {
                return null;
            }
            UUID uuid = player.getUniqueId();
            return uuid == null ? null : uuid.toString();
        } catch (Throwable t) {
            log.debugT(t, "log.identity.uuid-derive-fail", "[identity] 名字派生 UUID 失败: {0} ({1})", name, t);
            return null;
        }
    }

    /**
     * 由 UUID 反查玩家名（1.6.4 无 {@code getOfflinePlayer(UUID)} 重载，恒返回 null）。
     *
     * @param uuid 玩家 UUID
     * @return 玩家名；不可用 / 失败返回 null
     */
    public static String nameOfUuid(UUID uuid) {
        if (uuid == null || !uuidApiAvailable()) {
            return null;
        }
        try {
            OfflinePlayer player = Bukkit.getOfflinePlayer(uuid);
            return player == null ? null : player.getName();
        } catch (Throwable t) {
            log.debugT(t, "log.identity.name-lookup-fail", "[identity] UUID 反查名字失败: {0} ({1})", uuid, t);
            return null;
        }
    }

    /**
     * 名字归一：lowercase 模式统一小写；exact 模式仅去首尾空白。
     *
     * @param raw 原始名字
     * @return 归一后的名字；空白返回空串
     */
    public static String normalizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        return exactNames ? s : s.toLowerCase(Locale.ROOT);
    }
}
