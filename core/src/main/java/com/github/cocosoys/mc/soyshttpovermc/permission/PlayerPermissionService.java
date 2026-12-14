package com.github.cocosoys.mc.soyshttpovermc.permission;

import com.github.cocosoys.mc.soyshttpovermc.annotations.PermissionService;
import com.github.cocosoys.mc.soyshttpovermc.identity.PlayerNames;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayFilter;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.CredentialIssuer;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.CredentialPresentation;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.SessionTokenIssuer;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * 玩家权限映射服务（{@link PermissionService} 实现）：把会话令牌（session-token 颁发器签发）
 * 映射为玩家，再判定该玩家在游戏内是否拥有 {@code @ApiPermission} 声明的 Bukkit 权限。
 *
 * <p>设计要点：
 * <ul>
 *   <li>令牌与玩家绑定（AuthMe 登录成功时为玩家名签发），玩家拥有的权限令牌也拥有
 *       （如玩家拥有 {@code soyshttp:api:status}，则其令牌拥有）；</li>
 *   <li>非会话令牌（如 /soyshttp key 下发的静态 X-API-Key）视为完全信任（返回 true）；</li>
 *   <li>无启用的会话颁发器时回退开放（兼容未启用 session-token 的旧部署）；</li>
 *   <li>玩家在线查实时权限；离线时仅 op 经离线权限放行（Spigot 1.12.2 的 OfflinePlayer 无 hasPermission API）。</li>
 * </ul>
 */
public class PlayerPermissionService implements PermissionService {

    private final GatewayFilter gateway;

    public PlayerPermissionService(GatewayFilter gateway) {
        this.gateway = gateway;
    }

    @Override
    public boolean hasPermission(CredentialPresentation credential, String permission) {
        if (credential == null) return false;
        SessionTokenIssuer issuer = findSessionIssuer();
        if (issuer == null) return true; // 无启用的会话颁发器 → 回退开放
        // 服主手动颁发的最高权限 key（/soyshttp key，adm 标记 ak_ 令牌）→ 免权限访问全部 API
        if (issuer.isAdmin(credential)) return true;
        String player = issuer.subjectOf(credential);
        // 非会话令牌（其它颁发器凭证/无法解析）→ 拒绝：最高权限只授予服主手动颁发的 key，
        // 不允许第三方随意注册颁发器即获得全权限
        if (player == null) return false;
        // 大小写精确：令牌 sub 保持登录时的原始拼写，canonical 仅 trim 不改大小写。
        // Admin 与 admin 在离线服是两个玩家，必须各自判定，不能折叠（否则跨玩家越权）。
        String name = PlayerNames.canonical(player);
        if (name == null) return false;
        Player online = PlayerNames.online(name);
        if (online != null) return online.hasPermission(permission);
        // 玩家离线：Spigot 1.12.2 的 OfflinePlayer 无 hasPermission API，仅 op 可经离线权限放行（保守默认）
        return PlayerNames.isOp(name);
    }

    /**
     * 解析凭证绑定的玩家名（token/cookie → 玩家；无会话颁发器/非玩家令牌返回 null）。供 API 访问事件用。
     *
     * <p><b>这是全插件读取令牌主体的唯一出口</b>：仅 trim，<b>保留原始大小写</b>。
     * 离线服中 {@code Admin} 与 {@code admin} 是两个玩家，令牌 sub 各指其人，互不继承权限。</p>
     */
    public String subjectOf(CredentialPresentation credential) {
        if (credential == null) return null;
        SessionTokenIssuer issuer = findSessionIssuer();
        if (issuer == null) return null;
        String subject = issuer.subjectOf(credential);
        return subject == null ? null : PlayerNames.canonical(subject);
    }

    /**
     * 从网关已启用的颁发器中找到会话令牌颁发器（用于解析令牌→玩家）。
     */
    private SessionTokenIssuer findSessionIssuer() {
        if (gateway == null) return null;
        for (CredentialIssuer i : gateway.getIssuers()) {
            if (i instanceof SessionTokenIssuer) return (SessionTokenIssuer) i;
        }
        return null;
    }

    /**
     * 是否存在可用的会话令牌颁发器（登录体系是否启用）。
     * 网页权限守卫据此决定跟随「开放」语义（无登录体系）还是进行登录判定。
     */
    public boolean isSessionAuthEnabled() {
        return findSessionIssuer() != null;
    }
}
