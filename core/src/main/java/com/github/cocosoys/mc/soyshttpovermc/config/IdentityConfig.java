package com.github.cocosoys.mc.soyshttpovermc.config;

import com.github.cocosoys.mc.soyshttpovermc.identity.IdentityKeys;
import com.github.cocosoys.mc.soyshttpovermc.identity.PlayerNames;
import lombok.CustomLog;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.Locale;

/**
 * 玩家身份模型配置（{@code config.yml → permission.identity}）。
 *
 * <pre>
 * permission:
 *   identity:
 *     mode: auto            # auto | name | uuid
 *     name-key: exact       # exact | lowercase
 *     legacy-warn: true
 * </pre>
 *
 * <p><b>mode</b>：</p>
 * <ul>
 *   <li>{@code auto}（默认）— 按服务端能力选择：无 {@code OfflinePlayer#getUniqueId()}（1.6.4）→ name，否则 → uuid；</li>
 *   <li>{@code name} — 强制“玩家名即身份键”。1.7.10+ 上也可用（仅测试/迁移场景，会打印告警）；</li>
 *   <li>{@code uuid} — 强制“UUID 即身份键”。1.6.4 上无此 API → <b>拒绝该值并回退 auto</b>（不会静默崩溃）。</li>
 * </ul>
 *
 * <p><b>name-key</b>（仅 name 模式生效）：</p>
 * <ul>
 *   <li>{@code exact}（默认）— 保留原始大小写，{@code Admin} 与 {@code admin} <b>是两个不同玩家</b>。
 *       MC 离线服（{@code online-mode=false}）下玩家名区分大小写，必须保持该值；</li>
 *   <li>{@code lowercase} — 名字统一小写，{@code Admin} / {@code ADMIN} / {@code admin} 视为同一人。
 *       ⚠ 离线服下这会让 {@code Admin} 继承 {@code admin} 的 OP 权限（跨玩家越权），仅限正版服/特殊场景。</li>
 * </ul>
 *
 * @since 1.5.0
 */
@CustomLog
public final class IdentityConfig {

    /** 配置路径前缀。 */
    public static final String BASE = "permission.identity";

    public static final String MODE_AUTO = "auto";
    public static final String MODE_NAME = "name";
    public static final String MODE_UUID = "uuid";

    public static final String NAME_KEY_LOWERCASE = "lowercase";
    public static final String NAME_KEY_EXACT = "exact";

    private final String mode;
    private final String nameKey;
    private final boolean legacyWarn;

    private IdentityConfig(String mode, String nameKey, boolean legacyWarn) {
        this.mode = mode;
        this.nameKey = nameKey;
        this.legacyWarn = legacyWarn;
    }

    /**
     * 从 config.yml 读取（缺失时全部走默认：auto / exact / legacy-warn=true）。
     */
    public static IdentityConfig load(YamlConfiguration cfg) {
        if (cfg == null) {
            return new IdentityConfig(MODE_AUTO, NAME_KEY_EXACT, true);
        }
        ConfigurationSection s = cfg.getConfigurationSection(BASE);
        String mode = s == null ? MODE_AUTO : s.getString("mode", MODE_AUTO);
        String nameKey = s == null ? NAME_KEY_EXACT : s.getString("name-key", NAME_KEY_EXACT);
        boolean legacyWarn = s == null || s.getBoolean("legacy-warn", true);
        return new IdentityConfig(normalizeMode(mode), normalizeNameKey(nameKey), legacyWarn);
    }

    /**
     * 生效：解析最终模式 → 装配 {@link IdentityKeys} → 打印一次性提醒（含 exact 的额外告警）。
     *
     * <p>幂等：/soyshttp reload 后重复调用无副作用（只重设静态配置）。</p>
     */
    public void apply() {
        boolean uuidApi = IdentityKeys.uuidApiAvailable();
        boolean nameMode;
        String effectiveMode;

        if (MODE_NAME.equals(mode)) {
            nameMode = true;
            effectiveMode = MODE_NAME;
            if (uuidApi) {
                log.warnT("log.identity.force-name-on-uuid-server",
                        "[identity] mode=name 已强制启用：本服具备 UUID API（{0}+），但身份键将使用玩家名。"
                                + "仅建议用于迁移/对照测试；正式服请改回 auto。",
                        "1.7.10");
            }
        } else if (MODE_UUID.equals(mode)) {
            if (!uuidApi) {
                nameMode = true;
                effectiveMode = MODE_AUTO;
                log.errorT("log.identity.uuid-mode-unsupported",
                        "[identity] mode=uuid 不被当前服务端支持（1.6.4 无 OfflinePlayer#getUniqueId），已回退 auto→name。"
                                + "请修改 {0}.mode 为 auto 或 name。", BASE);
            } else {
                nameMode = false;
                effectiveMode = MODE_UUID;
            }
        } else {
            nameMode = !uuidApi;
            effectiveMode = MODE_AUTO;
        }

        boolean exact = NAME_KEY_EXACT.equals(nameKey);
        IdentityKeys.configure(nameMode, exact);
        PlayerNames.clearCache();

        if (legacyWarn && nameMode) {
            log.warnT("log.identity.legacy-mode",
                    "[SOYS] 身份模式 = NAME（mode={0}，服务端 UUID API={1}）", effectiveMode, uuidApi);
            log.warnT("log.identity.legacy-uuid-column",
                    "[SOYS] 注意：soys_perm_user.uuid 在本版本恒为 null，身份键存于 identity_key");
            log.warnT("log.identity.legacy-key-rule",
                    "[SOYS] 键规则：name-key={0}（{1}）", nameKey,
                    exact ? "保留原始大小写，Admin 与 admin 是两个不同玩家（安全）"
                            : "统一小写，Admin 与 admin 视为同一人");
            if (!exact) {
                log.errorT("log.identity.lowercase-privilege-risk",
                        "[SOYS] ⚠ name-key=lowercase 在离线服会让 Admin 继承 admin 的 OP 权限（跨玩家越权）。"
                                + "Admin 与 admin 本就是两个玩家，403 是正确的权限拒绝，不是缺陷。"
                                + "请改回 name-key=exact（除非你明确运行正版服且需要兼容旧数据）");
            }
        }
    }

    /** 原始配置值（日志/命令展示用）。 */
    public String mode() {
        return mode;
    }

    /** 原始配置值（日志/命令展示用）。 */
    public String nameKey() {
        return nameKey;
    }

    private static String normalizeMode(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (MODE_NAME.equals(v) || MODE_UUID.equals(v)) {
            return v;
        }
        return MODE_AUTO;
    }

    private static String normalizeNameKey(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        // 未知值一律落到 exact（安全侧）：lowercase 在离线服会跨玩家越权，不能被拼写错误误开启
        return NAME_KEY_LOWERCASE.equals(v) ? NAME_KEY_LOWERCASE : NAME_KEY_EXACT;
    }
}
