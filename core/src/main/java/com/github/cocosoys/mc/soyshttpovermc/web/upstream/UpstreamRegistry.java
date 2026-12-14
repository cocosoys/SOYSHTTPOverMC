package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 上游前缀注册表：路径前缀 → {@link UpstreamTarget} 的路由表。
 *
 * <p>匹配规则：<b>最长前缀优先</b>，且按路径段对齐——prefix {@code /a/b} 只匹配
 * {@code /a/b} 本身或 {@code /a/b/...}，不会误命中 {@code /a/bxyz}。</p>
 *
 * <p>读写分离：写操作（注册/反注册）串行并重建一次有序快照；读操作只读 volatile 快照，
 * 不阻塞请求路径。</p>
 */
public final class UpstreamRegistry {

    /** 一条注册记录。 */
    public static final class Route {
        private final String prefix;
        private final UpstreamTarget target;
        private final String owner;
        private final String tag;

        Route(String prefix, UpstreamTarget target, String owner, String tag) {
            this.prefix = prefix;
            this.target = target;
            this.owner = owner;
            this.tag = tag;
        }

        public String getPrefix() {
            return prefix;
        }

        public UpstreamTarget getTarget() {
            return target;
        }

        public String getOwner() {
            return owner;
        }

        public String getTag() {
            return tag;
        }
    }

    private final Map<String, Route> routes = new ConcurrentHashMap<String, Route>();

    /** 按前缀长度降序的只读快照；保证最长前缀优先。 */
    private volatile List<Route> ordered = Collections.emptyList();

    /**
     * 注册（同前缀覆盖）。
     *
     * @return 注册成功后的记录；prefix/target 非法返回 null
     */
    public synchronized Route register(String prefix, UpstreamTarget target, String tag, String owner) {
        String p = normalizePrefix(prefix);
        if (p == null || target == null) {
            return null;
        }
        Route r = new Route(p, target, owner == null ? "" : owner, tag == null ? "" : tag);
        routes.put(p, r);
        rebuild();
        return r;
    }

    /** 精确反注册（按规范化后的前缀）。 */
    public synchronized boolean unregister(String prefix) {
        String p = normalizePrefix(prefix);
        if (p == null) {
            return false;
        }
        boolean removed = routes.remove(p) != null;
        if (removed) {
            rebuild();
        }
        return removed;
    }

    /** 按 tag 批量反注册，返回移除条数。 */
    public synchronized int unregisterByTag(String tag) {
        if (tag == null || tag.isEmpty()) {
            return 0;
        }
        int n = 0;
        Iterator<Map.Entry<String, Route>> it = routes.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Route> e = it.next();
            if (tag.equals(e.getValue().tag)) {
                it.remove();
                n++;
            }
        }
        if (n > 0) {
            rebuild();
        }
        return n;
    }

    /** 按 owner（插件名）批量反注册，供插件禁用时清理。 */
    public synchronized int unregisterByOwner(String owner) {
        if (owner == null || owner.isEmpty()) {
            return 0;
        }
        int n = 0;
        Iterator<Map.Entry<String, Route>> it = routes.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Route> e = it.next();
            if (owner.equals(e.getValue().owner)) {
                it.remove();
                n++;
            }
        }
        if (n > 0) {
            rebuild();
        }
        return n;
    }

    /**
     * 按请求路径匹配最长前缀。
     *
     * @param path 请求路径（可带 query，内部会剥离）
     * @return 命中的记录；无命中返回 null
     */
    public Route match(String path) {
        if (path == null || path.isEmpty() || ordered.isEmpty()) {
            return null;
        }
        String p = stripQuery(path);
        for (Route r : ordered) {
            if (p.equals(r.prefix) || p.startsWith(r.prefix + "/")) {
                return r;
            }
        }
        return null;
    }

    /** 按请求路径返回命中的上游目标；无命中返回 null。 */
    public UpstreamTarget matchTarget(String path) {
        Route r = match(path);
        return r == null ? null : r.target;
    }

    /** 当前已注册的全部前缀（有序，便于诊断输出）。 */
    public Set<String> prefixes() {
        Set<String> set = new LinkedHashSet<String>();
        for (Route r : ordered) {
            set.add(r.prefix);
        }
        return set;
    }

    /** 已注册条数。 */
    public int size() {
        return routes.size();
    }

    public void clear() {
        synchronized (this) {
            routes.clear();
            rebuild();
        }
    }

    /**
     * 规范化前缀：剥 query / 去尾斜杠 / 补前导斜杠；根路径统一为 "/"。
     *
     * @return 规范化结果；空白返回 null
     */
    public static String normalizePrefix(String prefix) {
        if (prefix == null) {
            return null;
        }
        String p = stripQuery(prefix.trim());
        if (p.isEmpty()) {
            return null;
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    /** 剥离 query（不含 ? 及之后）。 */
    public static String stripQuery(String path) {
        if (path == null) {
            return "";
        }
        int q = path.indexOf('?');
        return q >= 0 ? path.substring(0, q) : path;
    }

    /** 取 query（不含 ?）；无 query 返回 null。 */
    public static String queryOf(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        int q = rawPath.indexOf('?');
        return q >= 0 && q + 1 < rawPath.length() ? rawPath.substring(q + 1) : null;
    }

    private void rebuild() {
        List<Route> list = new ArrayList<Route>(routes.values());
        // Java 8：Collections.sort 保证稳定；按前缀长度降序 → 最长前缀优先
        Collections.sort(list, (a, b) -> Integer.compare(b.prefix.length(), a.prefix.length()));
        this.ordered = Collections.unmodifiableList(list);
    }
}
