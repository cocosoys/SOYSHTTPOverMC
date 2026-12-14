package com.github.cocosoys.mc.soyshttpovermc.spring.entity;

import com.dlz.db.annotation.IdType;
import com.dlz.db.annotation.TableId;
import com.dlz.db.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.github.cocosoys.mc.soyshttpovermc.identity.IdentityKeys;
import com.github.cocosoys.mc.soyshttpovermc.orm.convertor.BeanCodec;
import com.github.cocosoys.mc.soyshttpovermc.permission.local.LocalPermissionStore;
import lombok.Data;

import java.util.Date;

/**
 * 本地内置权限表 · 用户实体（ORM，落 {@code data/soys_perm_user.yml} 或 SQL 表 {@code soys_perm_user}）。
 *
 * <p>用户整体过期字段 {@link #expiry}（yyyy-MM-dd HH:mm:ss；null=永久）。用户直接权限存于
 * {@link SoysPermPermission}（ownerType=USER、ownerId=identityKey），用户归属组存于
 * {@link SoysPermUserGroup}。</p>
 *
 * <p><b>主键 {@link #identityKey} 的语义不是恒为 UUID</b>（自 1.5.0 起，详见 {@link IdentityKeys}）：</p>
 * <ul>
 *   <li><b>1.7.10+</b>：标准小写 UUID（36 位，含 {@code -}）；{@link #uuid} 同值；</li>
 *   <li><b>1.6.4</b>：玩家名（{@code [a-zA-Z0-9_]{1,16}}，不含 {@code -}）；{@link #uuid} 恒为 {@code null}。</li>
 * </ul>
 *
 * <p><b>为什么拆成两列</b>：1.6.4 的 Bukkit 没有 {@code OfflinePlayer#getUniqueId()}，
 * 若把玩家名塞进 {@code uuid} 列，日志 / 审计 / 前端都会把它当 UUID 展示，运维会误判数据损坏。
 * 拆分后 {@code uuid} 列在 1.6.4 上就是 {@code null}（展示为 {@code -}），语义清晰。</p>
 *
 * <p><b>升级注意</b>：1.4.1 及更早版本以 {@code uuid} 为主键，升级到 1.5.0 前必须
 * 执行 {@code DROP TABLE soys_perm_user}（详见 {@code docs/zh_CN/附录-玩家身份模型与版本兼容.md}）。</p>
 *
 * <p>所有用户操作经 {@link LocalPermissionStore#userKey(String)} 归一到 {@code identityKey}。</p>
 */
@TableName("soys_perm_user")
@Data
public class SoysPermUser extends BaseEntity {

    /**
     * 身份键（主键）。
     *
     * <p><b>INVARIANT</b>：1.7.10+ 为标准小写 UUID；1.6.4 为玩家名（大小写由
     * {@code permission.identity.name-key} 决定）。<b>禁止</b>对其调用 {@code UUID.fromString}，
     * 也禁止假设长度恒为 36。</p>
     */
    @TableId(type = IdType.INPUT)
    private String identityKey;

    /**
     * 玩家 UUID（属性列，<b>1.6.4 恒为 null</b>）。
     *
     * <p>仅 1.7.10+ 有值，与 {@link #identityKey} 相同；保留该列用于跨版本迁移识别
     * （“uuid 非空 = 该行来自 UUID 模式”）与外部系统对接。</p>
     */
    private String uuid;

    /**
     * 玩家名（权威真名；展示 / 反查属性，可随改名更新）。
     */
    private String player;

    /**
     * 用户整体过期时刻（yyyy-MM-dd HH:mm:ss；null=永久）。
     */
    @JsonFormat(pattern = BeanCodec.DATE_TIME_PATTERN)
    private Date expiry;

    public SoysPermUser() {
    }

    /**
     * 以身份键构造（{@code identityKey} 主键）。
     *
     * @param identityKey 身份键（UUID 或玩家名，见类注释）
     */
    public SoysPermUser(String identityKey) {
        this.identityKey = identityKey;
    }
}
