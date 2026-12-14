package com.github.cocosoys.mc.soyshttpovermc.permission.local;

import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermGroup;

import com.github.cocosoys.mc.soyshttpovermc.enums.SoysPermOwnerType;import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermPermission;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermUser;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermUserGroup;
import com.github.cocosoys.mc.soyshttpovermc.identity.IdentityKeys;
import com.github.cocosoys.mc.soyshttpovermc.spring.service.ILocalPermStorage;
import lombok.CustomLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


/**
 * 本地内置权限表存取门面（配套 {@code permission.offline-fallback: local}）。
 *
 * <p>承载 4 张全关联 ORM 实体（{@link SoysPermGroup} / {@link SoysPermUser} /
 * {@link SoysPermUserGroup} / {@link SoysPermPermission}）的全部 CRUD 与本地判定。
 * 读写复用统一 ORM 门面（{@link com.github.cocosoys.mc.soyshttpovermc.orm.DATA}，SQL 可用走 SQL，
 * 否则 YAML，见 {@code storage.backends.*}），IO 经 {@link ILocalPermStorage} 抽象。</p>
 *
 * <p>用户侧身份键为 {@code soys_perm_user.identity_key}（<b>语义由版本决定</b>，见
 * {@link com.github.cocosoys.mc.soyshttpovermc.identity.IdentityKeys}）：</p>
 * <ul>
 *   <li>1.7.10+：标准小写 UUID（离线服为确定性离线 UUID）；玩家名仅是属性。</li>
 *   <li>1.6.4：玩家名（大小写由 {@code permission.identity.name-key} 决定）；
 *       {@code uuid} 列恒为 null。</li>
 * </ul>
 * <p>所有用户操作方法入参「玩家名或 UUID」均可，统一经 {@link #userKey(String)} 归一到身份键。</p>
 *
 * <p>节点规范化：</p>
 * <ul>
 *   <li>{@code ':' ≡ '.'}：写入与匹配时统一归一，如 {@code test:ping} 等价 {@code test.ping}；</li>
 *   <li>{@code -} 前缀=否定：写入剥离前缀、{@link SoysPermPermission#isNegative()}=true；</li>
 *   <li>通配：全量 {@code *}、段级尾通配 {@code a.*}（匹配 {@code a.x} / {@code a.x.y}）。</li>
 * </ul>
 *
 * <p>判定顺序：用户整体过期 → 聚合（用户直接权限 ∪ 所属组权限）→ 否定优先 → 肯定（精确/通配）。
 * 判定直接走 ORM（无内存缓存，数据量小）。</p>
 */
@CustomLog
public class LocalPermissionStore {

    private final ILocalPermStorage storage;

    public LocalPermissionStore(ILocalPermStorage storage) {
        this.storage = storage;
    }

    // ==================== 规范化 ====================

    /**
     * 节点归一：去空白 + {@code ':' → '.'}（{@code test:ping} ≡ {@code test.ping}）。
     */
    public static String normalize(String node) {
        return node == null ? "" : node.trim().replace(':', '.');
    }

    /**
     * 用户身份主键：归一到 {@code soys_perm_user.identity_key}。
     *
     * <p><b>大小写精确</b>：MC 离线服中 {@code Admin} 与 {@code admin} 是两个不同玩家，
     * 名字<b>原样</b>参与离线 UUID 派生，二者身份键必然不同。此处不再做任何权威名 /
     * 大小写折叠（1.5.0 初版的折叠会造成跨玩家越权，已撤销）。</p>
     *
     * <p>{@code name-key}（exact 默认 / lowercase 显式可选）的大小写规则由
     * {@link IdentityKeys#keyOf(String)} 内部统一处理，本方法只做 trim 后直接委托。</p>
     *
     * @param identity 玩家名或 UUID（带/不带横线）
     * @return 身份键；空白返回空串
     */
    public static String userKey(String identity) {
        if (identity == null) {
            return "";
        }
        String s = identity.trim();
        if (s.isEmpty()) {
            return "";
        }
        // 大小写规则（exact/lowercase）由 IdentityKeys.keyOf 内部按配置处理；此处不折叠
        return IdentityKeys.keyOf(s);
    }

    /**
     * 解析用户输入节点：剥离 {@code -} 前缀为否定标记，返回归一化后的纯节点。
     *
     * @param input 原始输入（可为 {@code -node} 或 {@code node}）
     * @return {@link ParsedNode}（node 已归一，negative 标记）
     */
    public static ParsedNode parseNode(String input) {
        String s = input == null ? "" : input.trim();
        boolean neg = s.startsWith("-");
        if (neg) {
            s = s.substring(1).trim();
        }
        return new ParsedNode(normalize(s), neg);
    }

    /**
     * 解析后的权限节点（已归一 + 否定标记）。
     */
    public static final class ParsedNode {
        public final String node;
        public final boolean negative;

        ParsedNode(String node, boolean negative) {
            this.node = node;
            this.negative = negative;
        }
    }

    /**
     * 通配匹配：{@code *} 全量；{@code a.*} 匹配 {@code a.x} / {@code a.x.y}；否则要求精确相等。
     */
    public static boolean match(String pattern, String node) {
        if (pattern == null || node == null) return false;
        if (pattern.isEmpty()) return false;
        if ("*".equals(pattern)) return true;
        if (pattern.equals(node)) return true;
        if (pattern.endsWith(".*")) {
            String prefix = pattern.substring(0, pattern.length() - 2); // 去掉尾段 ".*"
            return node.startsWith(prefix + ".");
        }
        return false;
    }

    // ==================== 组 ====================

    /**
     * 创建/更新权限组（upsert 语义：已存在则更新元数据）。
     */
    public boolean createGroup(String id, int weight, String display, String description) {
        String gid = normalize(id).toLowerCase();
        if (gid.isEmpty()) return false;
        SoysPermGroup g = getGroup(gid);
        if (g == null) {
            g = new SoysPermGroup(gid);
            g.setCreateTime(new java.util.Date());
        }
        g.setWeight(weight);
        g.setDisplay(display == null || display.isEmpty() ? gid : display);
        g.setDescription(description == null ? "" : description);
        g.setUpdateTime(new java.util.Date());
        return storage.save(g);
    }

    /**
     * 删除权限组（连带删除该组全部权限记录与所有用户对该组的引用）。
     */
    public boolean deleteGroup(String id) {
        String gid = normalize(id).toLowerCase();
        if (gid.isEmpty()) return false;
        // 删组权限
        for (SoysPermPermission p : listPermissions(SoysPermOwnerType.GROUP.code(), gid)) {
            storage.delete(SoysPermPermission.class, p.getId());
        }
        // 删用户-组引用
        for (SoysPermUserGroup ug : storage.list(SoysPermUserGroup.class, c -> c.eq(SoysPermUserGroup::getGroup, gid))) {
            storage.delete(SoysPermUserGroup.class, ug.getId());
        }
        return storage.delete(SoysPermGroup.class, gid);
    }

    public SoysPermGroup getGroup(String id) {
        String gid = normalize(id).toLowerCase();
        return gid.isEmpty() ? null : storage.get(SoysPermGroup.class, gid);
    }

    public List<SoysPermGroup> listGroups() {
        List<SoysPermGroup> out = storage.list(SoysPermGroup.class, q -> {
        });
        out.sort((a, b) -> Integer.compare(b.getWeight(), a.getWeight()));
        return out;
    }

    /**
     * 保存权限（业务键 upsert）：同 {@code (ownerType, ownerId, permission)} 已存在时更新 negative，否则新增。
     * 自增主键下业务键唯一性由本方法在逻辑层保证（SQL/YAML 双端一致）。
     */
    private boolean savePermissionUpsert(String ownerType, String ownerId, String node, boolean negative) {
        for (SoysPermPermission rec : listPermissions(ownerType, ownerId)) {
            if (rec.getPermission().equals(node)) {
                rec.setNegative(negative);
                rec.setUpdateTime(new java.util.Date());
                return storage.save(rec);
            }
        }
        return storage.save(new SoysPermPermission(ownerType, ownerId, node, negative));
    }

    /**
     * 按业务键 {@code (ownerType, ownerId, permission)} 删除权限（自增主键下合成键不再是 id）。
     */
    private boolean deletePermissionByBusinessKey(String ownerType, String ownerId, String node) {
        for (SoysPermPermission rec : listPermissions(ownerType, ownerId)) {
            if (rec.getPermission().equals(node)) {
                return storage.delete(SoysPermPermission.class, rec.getId());
            }
        }
        return false;
    }

    /**
     * 组加权限（{@code -} 前缀=否定；{@code :≡.} 归一）。
     */
    public boolean addGroupPermission(String id, String nodeInput) {
        String gid = normalize(id).toLowerCase();
        if (gid.isEmpty()) return false;
        ParsedNode p = parseNode(nodeInput);
        if (p.node.isEmpty()) return false;
        return savePermissionUpsert(SoysPermOwnerType.GROUP.code(), gid, p.node, p.negative);
    }

    public boolean removeGroupPermission(String id, String nodeInput) {
        String gid = normalize(id).toLowerCase();
        if (gid.isEmpty()) return false;
        ParsedNode p = parseNode(nodeInput);
        if (p.node.isEmpty()) return false;
        return deletePermissionByBusinessKey(SoysPermOwnerType.GROUP.code(), gid, p.node);
    }

    public List<SoysPermPermission> listGroupPermissions(String id) {
        String gid = normalize(id).toLowerCase();
        return gid.isEmpty() ? Collections.emptyList()
                : listPermissions(SoysPermOwnerType.GROUP.code(), gid);
    }

    // ==================== 用户 ====================

    /**
     * 取用户记录（不存在返回 null）。
     */
    public SoysPermUser getUser(String player) {
        String pk = userKey(player);
        return pk.isEmpty() ? null : storage.get(SoysPermUser.class, pk);
    }

    /**
     * 用户是否存在（含已过期）。
     */
    public boolean hasUser(String player) {
        return getUser(player) != null;
    }

    /**
     * 创建/更新用户（upsert；{@code identity_key} 主键，名字 / uuid 仅作属性同步）。
     *
     * <p>属性写入规则：{@code player} = 玩家名原样（大小写不纠正），
     * {@code uuid} = {@link IdentityKeys#uuidColumnOf}（1.6.4 恒为 null）。</p>
     */
    public boolean createUser(String player) {
        String pk = userKey(player);
        if (pk.isEmpty()) return false;
        String display = IdentityKeys.playerNameOf(player); // 原样名字或 UUID 反查名，不做大小写纠正
        SoysPermUser u = getUser(pk);
        if (u == null) {
            u = new SoysPermUser(pk);
            u.setCreateTime(new java.util.Date());
        }
        String uuidColumn = IdentityKeys.uuidColumnOf(player);
        if (uuidColumn != null) {
            u.setUuid(uuidColumn);
        }
        if (display != null && !display.equals(u.getPlayer())) {
            u.setPlayer(display); // 同步最新玩家名属性
        }
        u.setUpdateTime(new java.util.Date());
        return storage.save(u);
    }

    /**
     * 删除用户（连带删除用户直接权限与用户-组引用）。
     */
    public boolean deleteUser(String player) {
        String pk = userKey(player);
        if (pk.isEmpty()) return false;
        for (SoysPermPermission p : listPermissions(SoysPermOwnerType.USER.code(), pk)) {
            storage.delete(SoysPermPermission.class, p.getId());
        }
        for (SoysPermUserGroup ug : storage.list(SoysPermUserGroup.class, c -> c.eq(SoysPermUserGroup::getUuid, pk))) {
            storage.delete(SoysPermUserGroup.class, ug.getId());
        }
        return storage.delete(SoysPermUser.class, pk);
    }

    /**
     * 设置用户整体过期时刻。
     *
     * @param expiryInput yyyy-MM-dd HH:mm:ss（兼容 epoch 毫秒数字）；"clear" / "0" / 空 = 清除（永久）。
     */
    public boolean setUserExpiry(String player, String expiryInput) {
        String pk = userKey(player);
        if (pk.isEmpty()) return false;
        SoysPermUser u = getUser(pk);
        if (u == null) u = new SoysPermUser(pk);
        String exp = expiryInput == null ? "" : expiryInput.trim();
        if (exp.isEmpty() || "0".equals(exp) || "clear".equalsIgnoreCase(exp)) {
            u.setExpiry(null);
        } else {
            try {
                u.setExpiry(com.github.cocosoys.mc.soyshttpovermc.orm.convertor.BeanCodec.parseDate(exp));
            } catch (java.text.ParseException e) {
                return false;
            }
        }
        u.setUpdateTime(new java.util.Date());
        return storage.save(u);
    }

    /**
     * 用户是否已过期（无记录视为不过期——调用方需先判存在）。
     */
    public boolean isExpired(String player) {
        SoysPermUser u = getUser(player);
        if (u == null) return false;
        java.util.Date e = u.getExpiry();
        return e != null && e.before(new java.util.Date());
    }

    // ==================== 用户-组 ====================

    /**
     * 用户加组（幂等：已存在则 no-op 返回 true）。
     */
    public boolean addUserGroup(String player, String group) {
        String pk = userKey(player);
        String gid = normalize(group).toLowerCase();
        if (pk.isEmpty() || gid.isEmpty()) return false;
        if (getUser(pk) == null) createUser(pk);
        if (getGroup(gid) == null) createGroup(gid, 0, gid, "");
        List<SoysPermUserGroup> exist = storage.list(SoysPermUserGroup.class,
                c -> c.eq(SoysPermUserGroup::getUuid, pk).eq(SoysPermUserGroup::getGroup, gid));
        if (!exist.isEmpty()) return true; // 已存在
        return storage.save(new SoysPermUserGroup(pk, gid));
    }

    public boolean removeUserGroup(String player, String group) {
        String pk = userKey(player);
        String gid = normalize(group).toLowerCase();
        if (pk.isEmpty() || gid.isEmpty()) return false;
        for (SoysPermUserGroup ug : storage.list(SoysPermUserGroup.class,
                c -> c.eq(SoysPermUserGroup::getUuid, pk).eq(SoysPermUserGroup::getGroup, gid))) {
            return storage.delete(SoysPermUserGroup.class, ug.getId());
        }
        return false;
    }

    /**
     * 用户所属组名列表。
     */
    public List<String> listUserGroups(String player) {
        String pk = userKey(player);
        if (pk.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (SoysPermUserGroup ug : storage.list(SoysPermUserGroup.class, c -> c.eq(SoysPermUserGroup::getUuid, pk))) {
            out.add(ug.getGroup());
        }
        return out;
    }

    /**
     * 某组下的全部用户（供组管理展示）。
     */
    public List<SoysPermUserGroup> listGroupMembers(String group) {
        String gid = normalize(group).toLowerCase();
        return gid.isEmpty() ? Collections.emptyList()
                : storage.list(SoysPermUserGroup.class, c -> c.eq(SoysPermUserGroup::getGroup, gid));
    }

    // ==================== 权限 ====================

    private List<SoysPermPermission> listPermissions(String ownerType, String ownerId) {
        return storage.list(SoysPermPermission.class,
                c -> c.eq(SoysPermPermission::getOwnerType, ownerType)
                        .eq(SoysPermPermission::getOwnerId, ownerId));
    }

    /**
     * 用户直接权限（不含组继承）。
     */
    public List<SoysPermPermission> listUserPermissions(String player) {
        String pk = userKey(player);
        return pk.isEmpty() ? Collections.emptyList()
                : listPermissions(SoysPermOwnerType.USER.code(), pk);
    }

    /**
     * 用户加直接权限（{@code -} 前缀=否定；{@code :≡.} 归一）。
     */
    public boolean addUserPermission(String player, String nodeInput) {
        String pk = userKey(player);
        if (pk.isEmpty()) return false;
        if (getUser(pk) == null) createUser(pk);
        ParsedNode p = parseNode(nodeInput);
        if (p.node.isEmpty()) return false;
        return savePermissionUpsert(SoysPermOwnerType.USER.code(), pk, p.node, p.negative);
    }

    public boolean removeUserPermission(String player, String nodeInput) {
        String pk = userKey(player);
        if (pk.isEmpty()) return false;
        ParsedNode p = parseNode(nodeInput);
        if (p.node.isEmpty()) return false;
        return deletePermissionByBusinessKey(SoysPermOwnerType.USER.code(), pk, p.node);
    }

    /**
     * 用户生效权限（用户直接权限 ∪ 所属组权限；组内权限并集，不含优先级折叠，供管理展示与判定）。
     */
    public List<SoysPermPermission> listEffectivePermissions(String player) {
        String pk = userKey(player);
        if (pk.isEmpty()) return Collections.emptyList();
        List<SoysPermPermission> out = new ArrayList<>();
        out.addAll(listPermissions(SoysPermOwnerType.USER.code(), pk));
        for (String g : listUserGroups(pk)) {
            out.addAll(listPermissions(SoysPermOwnerType.GROUP.code(), g));
        }
        return out;
    }

    // ==================== 判定 ====================

    /**
     * 通用主体权限判定（供 X-API-Key 等非玩家主体复用）：{@code checkPermissions(ownerType, ownerId, node)}。
     * 否定（精确/通配）优先拒绝；肯定（精确/通配）命中 → true；否则 false。
     */
    public boolean checkPermissions(String ownerType, String ownerId, String permission) {
        if (ownerType == null || ownerId == null || ownerId.isEmpty()
                || permission == null || permission.trim().isEmpty()) return false;
        String node = normalize(permission);
        if (node.isEmpty()) return false;
        for (SoysPermPermission p : listPermissions(ownerType, ownerId)) {
            if (p.isNegative() && match(p.getPermission(), node)) return false;
        }
        for (SoysPermPermission p : listPermissions(ownerType, ownerId)) {
            if (!p.isNegative() && match(p.getPermission(), node)) return true;
        }
        return false;
    }

    /**
     * 本地权限判定：{@code check(player, node)}。
     *
     * <p>规则：用户不存在/整体过期 → false；聚合（用户直接 ∪ 组）；否定（精确/通配）优先拒绝；
     * 肯定（精确/通配）命中 → true；否则 false。</p>
     */
    public boolean check(String player, String permission) {
        String pk = userKey(player);
        if (pk.isEmpty() || permission == null || permission.trim().isEmpty()) return false;
        SoysPermUser user = storage.get(SoysPermUser.class, pk);
        if (user == null) return false;
        if (isExpired(pk)) return false;
        String node = normalize(permission);
        if (node.isEmpty()) return false;

        // 否定优先（两遍扫描）：先查否定，任一命中即拒绝；再查肯定，任一命中即通过
        for (SoysPermPermission p : listEffectivePermissions(pk)) {
            if (p.isNegative() && match(p.getPermission(), node)) return false;
        }
        for (SoysPermPermission p : listEffectivePermissions(pk)) {
            if (!p.isNegative() && match(p.getPermission(), node)) return true;
        }
        return false;
    }
}
