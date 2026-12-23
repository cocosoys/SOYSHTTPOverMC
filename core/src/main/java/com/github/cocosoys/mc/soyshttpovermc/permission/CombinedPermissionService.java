package com.github.cocosoys.mc.soyshttpovermc.permission;

import com.github.cocosoys.mc.soyshttpovermc.identity.PlayerNames;
import com.github.cocosoys.mc.soyshttpovermc.permission.local.ApiKeyStore;
import com.github.cocosoys.mc.soyshttpovermc.permission.local.LocalPermissionStore;
import com.github.cocosoys.mc.soyshttpovermc.spring.impl.LocalPermStorageImpl;
import com.github.cocosoys.mc.soyshttpovermc.permission.provider.PermissionProvider;
import com.github.cocosoys.mc.soyshttpovermc.permission.provider.ProviderRegistry;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayFilter;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.CredentialPresentation;
import lombok.CustomLog;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;

/**
 * 组合权限服务：继承 {@link PlayerPermissionService}，在父类（Bukkit 原生权限 + 离线 OP 检查）
 * 判断失败后，继续遍历所有已配置的权限插件提供者（LuckPerms / PermissionsEx / Essentials / EssentialsX），
 * 任一返回 true 则权限认证通过（"或"逻辑）。
 *
 * <p>判断顺序：
 * <ol>
 *   <li>{@code super.hasPermission()} — Bukkit 原生权限（在线）+ 离线 OP 检查；
 *       返回 true 则直接通过，不再向下执行（性能优化，避免不必要的插件 API 调用）。
 *       <b>自 1.5.0 起</b>：主体名先经 {@link PlayerNames#canonical} 归一（{@code Admin}→{@code admin}），
 *       消除大小写变体导致的 403。</li>
 *   <li>遍历 {@link ProviderRegistry#getActiveProviders()} 中的所有权限提供者；
 *       在线玩家调用 {@code hasPermission(player, permission)}，
 *       离线玩家调用 {@code hasOfflinePermission(playerName, permission)}；
 *       任一返回 true 则通过。</li>
 *   <li>全部返回 false → 拒绝（403）。</li>
 * </ol>
 *
 * <p>离线玩家降级策略（config.yml 的 permission.offline-fallback）：
 * <ul>
 *   <li>op-only（默认）：仅 OP 玩家返回 true（从 ops.json 读取）；</li>
 *   <li>local：查插件内置本地权限表（{@link LocalPermissionStore}，配套 /soyshttp perm 管理）；</li>
 *   <li>false：所有离线玩家返回 false（最严格）。</li>
 * </ul>
 *
 * <p>配置示例：
 * <pre>
 * permission:
 *   # 权限判断组合：留空=所有已安装的权限插件自动加入
 *   # 支持：luckperms, essentials, essentialx, permsex
 *   providers: []
 *   # 离线玩家降级策略：op-only / local / false
 *   offline-fallback: op-only
 * </pre>
 */
@CustomLog
public class CombinedPermissionService extends PlayerPermissionService {

    private final JavaPlugin plugin;
    private final ProviderRegistry providerRegistry;
    private final LocalPermissionStore localStore;
    private final ApiKeyStore apiKeyStore;
    private final GatewayFilter gateway;

    public CombinedPermissionService(JavaPlugin plugin, GatewayFilter gateway) {
        super(gateway);
        this.gateway = gateway;
        this.plugin = plugin;
        this.localStore = new LocalPermissionStore(new LocalPermStorageImpl());
        this.apiKeyStore = new ApiKeyStore(new LocalPermStorageImpl());
        this.providerRegistry = new ProviderRegistry(plugin, localStore);
        this.providerRegistry.reload();
    }

    @Override
    public boolean hasPermission(CredentialPresentation credential, String permission) {
        // 0. 本地 API Key 专用分支：与 AuthUtils.resolveCredential 支持的三种传入方式一致，
        //    X-API-Key 头 / Authorization: Bearer / Basic 用户名均可作为 API Key 主体判定。
        //    一旦确认是有效本地 API Key，其权限结果即最终结果（避免有效 key 无权时回退到同请求里的玩家凭证）。
        if (credential != null && gateway.getAuthPolicy() != null) {
            String[] candidates = new String[]{
                    credential.getApiKey(), credential.getBearer(), credential.getBasicUser()
            };
            boolean validApiKey = false;
            for (String candidate : candidates) {
                if (candidate == null || candidate.isEmpty()) continue;
                if (!gateway.getAuthPolicy().isValidKey(candidate)) continue;
                validApiKey = true;
                if (checkApiKeyPermission(candidate, permission)) {
                    return true;
                }
            }
            if (validApiKey) {
                return false;
            }
        }

        // 1. 先调用父类判断（Bukkit 原生 + 离线 OP 检查）
        //    返回 true 则直接通过，不再向下执行（性能优化）
        if (super.hasPermission(credential, permission)) {
            return true;
        }

        // 2. 解析凭证绑定的玩家名
        String playerName = subjectOf(credential);
        if (playerName == null || playerName.isEmpty()) {
            return false; // 无法解析玩家，拒绝
        }

        // 3. 遍历所有活跃的权限提供者，任一返回 true 则通过
        List<PermissionProvider> providers = providerRegistry.getActiveProviders();
        if (providers.isEmpty()) {
            return false; // 无活跃提供者，父类已判断过，直接拒绝
        }

        Player online = PlayerNames.online(playerName);
        if (online != null) {
            // 在线玩家：调用各提供者的 hasPermission
            for (PermissionProvider provider : providers) {
                try {
                    if (provider.hasPermission(online, permission)) {
                        return true;
                    }
                } catch (Throwable t) {
                    // 单个提供者故障不影响整体，继续下一个
                }
            }
        } else {
            // 离线玩家：调用各提供者的 hasOfflinePermission
            for (PermissionProvider provider : providers) {
                try {
                    if (provider.hasOfflinePermission(playerName, permission)) {
                        return true;
                    }
                } catch (Throwable t) {
                    // 单个提供者故障不影响整体
                }
            }
            // 离线降级策略（父类已做过 OP 检查，这里按配置再确认一次）
            // 注意：父类的离线 OP 检查已经在 super.hasPermission() 中执行过了，
            // 这里不需要重复，直接返回 false 即可
        }

        return false;
    }

    /**
     * 离线玩家权限判断（供外部直接调用，如操作队列、API 访问事件等）。
     * 不依赖凭证，直接按玩家名判断。
     *
     * @param playerName 玩家名
     * @param permission 权限节点
     * @return true=拥有该权限
     */
    public boolean hasOfflinePermission(String playerName, String permission) {
        if (playerName == null || playerName.isEmpty()) return false;

        // 1. 离线 OP 降级检查
        String fallback = ((com.github.cocosoys.mc.soyshttpovermc.HttpOverMcPlugin) plugin).getDelegate().coreConfig().getString("permission.offline-fallback", "op-only");
        if ("op-only".equalsIgnoreCase(fallback)) {
            try {
                // 大小写不敏感（1.6.4 按名字、1.7.10+ 按 UUID 名单，统一由 PlayerNames 处理）
                if (PlayerNames.isOp(playerName)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        } else if ("local".equalsIgnoreCase(fallback)) {
            // 内置本地权限表兜底：查 data/soys_perm_*.yml（或 SQL 表），配套 /soyshttp perm 管理
            try {
                if (localStore.check(playerName, permission)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }

        // 2. 遍历所有活跃提供者的离线权限判断
        List<PermissionProvider> providers = providerRegistry.getActiveProviders();
        for (PermissionProvider provider : providers) {
            try {
                if (provider.hasOfflinePermission(playerName, permission)) {
                    return true;
                }
            } catch (Throwable t) {
                // 单个提供者故障不影响整体
            }
        }
        return false;
    }

    /**
     * 重新加载权限提供者组合（/soyshttp reload 时调用）。
     */
    public void reloadProviders() {
        providerRegistry.reload();
    }

    /**
     * 获取提供者注册表（供调试命令展示用）。
     */
    public ProviderRegistry getProviderRegistry() {
        return providerRegistry;
    }

    /**
     * 获取本地内置权限表门面（供 /soyshttp perm 子指令管理本地权限；服务内唯一实例）。
     */
    public LocalPermissionStore getLocalStore() {
        return localStore;
    }

    /**
     * X-API-Key 专用权限判定：按请求明文 SHA-256 哈希查本地表 soys_api_key（{@link ApiKeyStore}），
     * key 有效则查其权限节点（ownerType=APIKEY，ownerId=key 主键，见 /soyshttp apikey 管理）。
     * 命中 → true；查无 → false（上层继续原链）；存储不可用（异常）→
     * 按 auth.yml {@code api-key.local-fallback-all} 开关：true=全权限放行（fail-open），false=拒绝。
     */
    private boolean checkApiKeyPermission(String apiKey, String permission) {
        try {
            return apiKeyStore.checkPermission(apiKey, permission);
        } catch (Throwable t) {
            boolean fallbackAll = gateway.getAuthPolicy() != null
                    && gateway.getAuthPolicy().isApiKeyLocalFallbackAll();
            if (fallbackAll) {
                log.warnT("log.permission.api-key-fallback-all",
                        "X-API-Key 本地权限表不可用，按配置全权限放行: {0}", apiKey);
                return true;
            }
            log.warnT("log.permission.api-key-rejected",
                    "X-API-Key 本地权限表不可用且未开启 api-key.local-fallback-all，按拒绝处理: {0}", apiKey);
            return false;
        }
    }
}
