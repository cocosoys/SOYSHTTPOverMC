package com.github.cocosoys.mc.soyshttpovermc.web;

import com.github.cocosoys.mc.soyshttpovermc.i18n.I18n;
import com.github.cocosoys.mc.soyshttpovermc.enums.RequestMethod;
import com.github.cocosoys.mc.soyshttpovermc.api.event.WebResourcesEvent;
import com.github.cocosoys.mc.soyshttpovermc.web.contract.ContractInjector;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpstreamRegistry;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpstreamTarget;
import lombok.CustomLog;
import org.bukkit.plugin.Plugin;
import org.bukkit.Bukkit;

import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 插件网页登记处（第三方插件接入点）。
 *
 * <p>其他插件可通过 {@code HttpOverMcPlugin.getInstance().getWebRegistry()} 登记自己的网页/静态资源，
 * 网关会把这些页面纳入 HTTP 路由（与内置前端、注解式 API 并列）。</p>
 *
 * <h3>命名空间约定</h3>
 * <ul>
 *   <li><b>默认前缀</b>：登记时自动补充 {@code /web/plugins/<插件名>}，例如插件 Foo 登记 {@code /dashboard}
 *       → 实际访问地址 {@code /web/plugins/Foo/dashboard}；</li>
 *   <li><b>强制代理（无前缀）</b>：调用 {@code registerProxyPage} / {@code registerProxyResource}，
 *       以主插件 SOYSHTTPOverMC 名义代理登记，不加 {@code /web/plugins/<插件名>} 前缀
 *       （例如 {@code /dashboard}）；ownerPlugin 仍标记为真实插件，故插件卸载时仍会一并清理；</li>
 *   <li><b>跳转</b>：{@code registerRedirect} / {@code registerProxyRedirect} 登记 302/301 跳转，
 *       访问 A 网址时浏览器自动跳转到 B 网址（可跳转站内路径或站外 URL）；</li>
 *   <li><b>内容来源</b>：{@code registerPage} 直接提供字节内容；{@code registerResource} 提供插件自有
 *       jar 内的资源路径（按需读取，省内存）；二者均按原始路径扩展名推断 Content-Type（可显式覆盖）；
 *       <b>.html 后缀智能匹配</b>：注册 {@code /login} 后，{@code /login} 与 {@code /login.html} 均可访问；</li>
 *   <li><b>生命周期</b>：插件被禁用时（{@code PluginDisableEvent}）网关自动卸载其名下全部网页，
 *       亦可调用 {@link #unregisterPlugin(String)} 显式卸载。</li>
 * </ul>
 */
@CustomLog
public class WebRegistry {

    /**
     * 路由表：key = "&lt;METHOD&gt; &lt;路径&gt;"（如 "GET /api/users"），value = 登记项
     */
    private Map<String, Entry> pages = new ConcurrentHashMap<>();
    /**
     * 参数化路由表：key = "&lt;METHOD&gt; &lt;模板&gt;"（如 "GET /api/users/{id}"），value = 登记项。
     * 模板路径含 {name} 占位符段；匹配时按段比对并提取 path variables。
     * 仅在精确匹配未命中时启用，避免影响默认 GET 路由性能。
     */
    private Map<String, Entry> parameterizedPages = new ConcurrentHashMap<>();
    /**
     * 网络文件/网络网页页面：key = "&lt;METHOD&gt; &lt;路径&gt;"（NetworkPage 抽象，按需 load）
     */
    private Map<String, RegisteredNetworkPage> networkPages = new ConcurrentHashMap<>();
    /**
     * 昵称路由索引：key = 昵称路径（规范化后），value = 登记项。注册时构建，O(1) 匹配，避免遍历全部页面。
     */
    private Map<String, Entry> nicknameIndex = new ConcurrentHashMap<>();

    /**
     * 目录索引兜底规则（owner 插件名 → 开关/兜底文件名）：供 SoysExpansion 等登记方注册。
     * 未命中规则或路径不属于 /web/plugins/&lt;插件名&gt; 时按全局默认兜底（启用，indexFile="index"）。
     * {@link #resolveDirectoryIndex} 读取；{@link #unregisterPlugin} 一并清理。
     */
    private final Map<String, IndexRule> indexRules = new ConcurrentHashMap<>();
    /**
     * SPA 回退（history 模式）声明表：owner 插件名集合。插件经
     * {@link #setSpaFallback(String, boolean)} 声明后，其命名空间
     * {@code /web/plugins/<插件名>/<无扩展名路径>} 常规解析未命中时回退该插件根下的
     * index.html（200，交由前端 vue-router 判定）；未声明插件保持原 404 语义。
     * {@link #resolveSpaFallback} 读取；{@link #unregisterPlugin} 一并清理。
     */
    private final Set<String> spaFallbacks = ConcurrentHashMap.newKeySet();
    /**
     * 扩展声明页（SPA 路由等非物理文件页面）：key = 规范化后的完整 URL path，value = DeclaredPage。
     * 与 {@link #pages} 隔离：不参与内容伺服/缓存/权限判定，仅供 /soyshttp pages 检索展示；
     * {@link #unregisterPlugin} 与 {@link #unregisterByTag} 一并清理。
     */
    private final Map<String, DeclaredPage> declaredPages = new ConcurrentHashMap<>();
    /**
     * 别名路由（pages.alias 等）：key = 别名路径（规范化），value = 真实目标路径。
     * 按 owner 分桶（{@link #ownerAliases}），全局合并视图 {@link #aliasRoutes} 供解析 O(1) 查询。
     * 解析语义（已与产品确认）：内部映射——别名命中后 URL 不变，按真实路径走完整解析
     * （精确/.html 智能/参数化/昵称/index 兜底均生效）；精确单路径，不前缀映射；继承请求 method；
     * 仅跳转一层（真实路径不再查别名，防成环）。{@link #unregisterPlugin} 一并清理。
     */
    private final Map<String, Map<String, String>> ownerAliases = new ConcurrentHashMap<>();
    private final Map<String, String> aliasRoutes = new ConcurrentHashMap<>();
    /**
     * 宿主插件名（SOYSHTTPOverMC 本体）：其登记不加 /plugins 前缀
     */
    private final String hostName;

    /**
     * 上游转播前缀路由表（"本地前缀 → 外部服务"的代理/隧道注册）。
     * <p>与 {@link #pages} / {@link #networkPages} 是并列关系：这里是"按请求转发到别人"，
     * 而那两者是"返回我预先准备的内容"。{@link HttpFrontendRouter} 与嗅探器分别读取它。</p>
     */
    private final UpstreamRegistry upstreamRoutes = new UpstreamRegistry();

    /**
     * 默认 HTTP 方法（保持向后兼容：未显式指定方法时按 GET 登记）。
     */

    /**
     * 契约注入器（__SOYS_CONTEXT__.js 注入 / HTML 资源引用改写）。
     */
    private final ContractInjector contractInjector;

    /**
     * Web 内容缓存（可选注入；装配顺序为先 initWebCache 再构造本类，经 {@link #setContentCache} 绑定）。
     * 仅供登记表发生覆盖/卸载时失效受影响路径的缓存条目；为 null（无缓存运行）时全部失效调用为空操作。
     */
    private volatile WebContentCache contentCache;


    public WebRegistry(String hostName, ContractInjector contractInjector) {
        this.hostName = hostName == null ? "" : hostName;
        this.contractInjector = contractInjector;
    }

    /**
     * 绑定 Web 内容缓存：此后登记表覆盖注册 / 按插件或 tag 卸载时会主动失效受影响路径的缓存
     * （包括常驻 pinned 条目与 LRU 条目），避免重新登记后仍返回旧字节直到重启或 TTL 过期。
     */
    public void setContentCache(WebContentCache contentCache) {
        this.contentCache = contentCache;
    }

    private void evictCache(String path) {
        WebContentCache c = this.contentCache;
        if (c != null && path != null && !path.isEmpty()) {
            c.evict(path);
        }
    }

    private void evictCacheAll(java.util.Collection<String> paths) {
        WebContentCache c = this.contentCache;
        if (c != null && paths != null && !paths.isEmpty()) {
            c.evictAll(paths);
        }
    }

    /**
     * 规范化 HTTP 方法（大写；null/空 → GET）。
     */
    private static String normalizeMethod(String method) {
        String m = method == null ? "" : method.trim().toUpperCase();
        return m.isEmpty() ? RequestMethod.GET.code() : m;
    }

    /**
     * 判定路径是否含 {name} 占位符段（参数化路由）。
     */
    private static boolean isParameterized(String path) {
        return path != null && path.indexOf('{') >= 0 && path.indexOf('}') > path.indexOf('{');
    }

    // ===== 普通登记（自动 /web/plugins/<插件名> 前缀） =====

    /**
     * 登记网页（直接内容；Content-Type 按路径扩展名推断）；重复路径默认阻止（force=true 可强制覆盖）。
     */
    public Entry registerPage(Plugin owner, String path, byte[] content) {
        return registerPage(owner, path, content, null, false);
    }

    /**
     * 登记网页（直接内容；显式 Content-Type）；重复路径默认阻止（force=true 可强制覆盖）。
     */
    public Entry registerPage(Plugin owner, String path, byte[] content, String contentType) {
        return registerPage(owner, path, content, contentType, false);
    }

    /**
     * 登记网页（直接内容；显式 Content-Type；force=true 强制覆盖重复登记并打印强制登记的插件）。
     */
    public Entry registerPage(Plugin owner, String path, byte[] content, String contentType, boolean force) {
        return register(owner, path, content, contentType, false, force);
    }

    /**
     * 登记网页（直接内容；显式 Content-Type；force=true；附带界面说明与昵称路由）。
     */
    public Entry registerPage(Plugin owner, String path, byte[] content, String contentType, boolean force,
                              String description, List<String> nicknames) {
        return register(owner, path, content, contentType, false, force, description, nicknames);
    }

    /**
     * 登记网页（直接内容；显式 Content-Type；force=true；附带界面说明与昵称路由；注册时声明访问权限）。
     * {@code permissions} 为 AND 语义（全部通过才放行）；优先级低于 pages.yml 单页内联、高于 pages.yml 全局。
     */
    public Entry registerPage(Plugin owner, String path, byte[] content, String contentType, boolean force,
                              String description, List<String> nicknames, List<String> permissions) {
        return register(owner, path, content, contentType, false, force, description, nicknames, permissions);
    }

    /**
     * 登记网页（直接内容；显式 HTTP 方法 + Content-Type + force + 界面说明 + 昵称路由）。
     * 用于注册 POST/PUT/DELETE/PATCH 等非 GET 的静态响应（如简单 POST 接收器返回固定 JSON）；
     * {@code httpMethod} 为 null/空 时按 GET 处理（与默认重载等价）。
     * 路径含 {name} 占位符段时自动登记到参数化路由表，匹配时按段比对提取 path variables。
     */
    public Entry registerPage(Plugin owner, String path, String httpMethod, byte[] content, String contentType, boolean force,
                              String description, List<String> nicknames) {
        return register(owner, path, httpMethod, content, contentType, false, force, description, nicknames);
    }

    /**
     * 登记网页（直接内容；显式 HTTP 方法 + Content-Type + force + 界面说明 + 昵称路由；注册时声明访问权限）。
     * 语义同上一重载，另带注册权限（AND 语义；优先级低于 pages.yml 单页内联、高于 pages.yml 全局）。
     */
    public Entry registerPage(Plugin owner, String path, String httpMethod, byte[] content, String contentType, boolean force,
                              String description, List<String> nicknames, List<String> permissions) {
        return register(owner, path, httpMethod, content, contentType, false, force, description, nicknames, permissions);
    }

    /**
     * 登记网页（来自插件自有 jar 的资源；Content-Type 按路径扩展名推断）；重复路径默认阻止。
     */
    public Entry registerResource(Plugin owner, String path, ClassLoader resourceClassLoader, String resourcePath) {
        return registerResource(owner, path, resourceClassLoader, resourcePath, null, false);
    }

    /**
     * 登记网页（来自插件自有 jar 的资源；显式 Content-Type）；重复路径默认阻止。
     */
    public Entry registerResource(Plugin owner, String path, ClassLoader resourceClassLoader, String resourcePath, String contentType) {
        return registerResource(owner, path, resourceClassLoader, resourcePath, contentType, false);
    }

    /**
     * 登记网页（来自插件自有 jar 的资源；显式 Content-Type；force=true 强制覆盖重复登记并打印强制登记的插件）。
     */
    public Entry registerResource(Plugin owner, String path, ClassLoader resourceClassLoader, String resourcePath, String contentType, boolean force) {
        return registerRes(owner, path, resourceClassLoader, resourcePath, contentType, false, force);
    }

    /**
     * 登记网页（来自插件自有 jar 的资源；显式 HTTP 方法 + Content-Type + force + 界面说明 + 昵称路由）。
     * 用于注册 POST/PUT/DELETE/PATCH 等非 GET 的 jar 资源响应；路径含 {name} 时自动登记到参数化路由表。
     */
    public Entry registerResource(Plugin owner, String path, String httpMethod, ClassLoader resourceClassLoader, String resourcePath,
                                  String contentType, boolean force, String description, List<String> nicknames) {
        return registerRes(owner, path, httpMethod, resourceClassLoader, resourcePath, contentType, false, force, description, nicknames);
    }

    public Entry registerResource(Plugin owner, String path, String httpMethod, ClassLoader resourceClassLoader, String resourcePath,
                                  String contentType, boolean force, String description, List<String> nicknames, List<String> permissions) {
        return registerRes(owner, path, httpMethod, resourceClassLoader, resourcePath, contentType, false, force, description, nicknames, permissions);
    }

    // ===== 强制代理登记（无 /web/plugins/<插件名> 前缀） =====

    /**
     * 强制以主插件代理登记网页（直接内容；Content-Type 按路径扩展名推断）；重复路径默认阻止。
     */
    public Entry registerProxyPage(Plugin owner, String path, byte[] content) {
        return registerProxyPage(owner, path, content, null);
    }

    /**
     * 强制以主插件代理登记网页（直接内容；显式 Content-Type）；重复路径默认阻止（force=true 可强制覆盖）。
     */
    public Entry registerProxyPage(Plugin owner, String path, byte[] content, String contentType) {
        return register(owner, path, content, contentType, true, false);
    }

    /**
     * 强制以主插件代理登记网页（直接内容；显式 Content-Type；force=true 强制覆盖重复登记）。
     */
    public Entry registerProxyPage(Plugin owner, String path, byte[] content, String contentType, boolean force) {
        return register(owner, path, content, contentType, true, force);
    }

    /**
     * 强制以主插件代理登记网页（直接内容；显式 Content-Type；force=true；附带界面说明与昵称路由）。
     */
    public Entry registerProxyPage(Plugin owner, String path, byte[] content, String contentType, boolean force,
                                   String description, List<String> nicknames) {
        return register(owner, path, content, contentType, true, force, description, nicknames);
    }

    /**
     * 强制以主插件代理登记网页（直接内容；显式 Content-Type；force=true；附带界面说明与昵称路由；注册时声明访问权限）。
     */
    public Entry registerProxyPage(Plugin owner, String path, byte[] content, String contentType, boolean force,
                                   String description, List<String> nicknames, List<String> permissions) {
        return register(owner, path, content, contentType, true, force, description, nicknames, permissions);
    }

    /**
     * 强制代理登记网页（直接内容；显式 HTTP 方法 + Content-Type + force + 界面说明 + 昵称路由）。
     * 用于注册 POST/PUT/DELETE/PATCH 等非 GET 的静态响应（无 /plugins 前缀）；语义同
     * {@link #registerPage(Plugin, String, String, byte[], String, boolean, String, List)} 但走代理路径。
     */
    public Entry registerProxyPage(Plugin owner, String path, String httpMethod, byte[] content, String contentType, boolean force,
                                   String description, List<String> nicknames) {
        return register(owner, path, httpMethod, content, contentType, true, force, description, nicknames);
    }

    /**
     * 强制代理登记网页（直接内容；显式 HTTP 方法 + Content-Type + force + 界面说明 + 昵称路由；注册时声明访问权限）。
     */
    public Entry registerProxyPage(Plugin owner, String path, String httpMethod, byte[] content, String contentType, boolean force,
                                   String description, List<String> nicknames, List<String> permissions) {
        return register(owner, path, httpMethod, content, contentType, true, force, description, nicknames, permissions);
    }

    /**
     * 强制代理登记网页（直接内容；desc + 昵称 + 权限 + 来源 tags）。tags 用于 reload 时按来源卸载
     * （如 pages.yml 注册的页面标记 "pages.yml"）。
     */
    public Entry registerProxyPage(Plugin owner, String path, byte[] content, String contentType, boolean force,
                                   String description, List<String> nicknames, List<String> permissions, List<String> tags) {
        return register(owner, path, content, contentType, true, force, description, nicknames, permissions, tags);
    }

    /**
     * 强制代理登记网页（直接内容；force + 来源 tags）。tags 用于 reload 时按来源卸载。
     */
    public Entry registerProxyPage(Plugin owner, String path, byte[] content, String contentType, boolean force,
                                   List<String> tags) {
        return register(owner, path, RequestMethod.GET.code(), content, contentType, true, force, null, null, null, tags);
    }

    /**
     * 强制以主插件代理登记网页（来自插件自有 jar 的资源）；重复路径默认阻止。
     */
    public Entry registerProxyResource(Plugin owner, String path, ClassLoader resourceClassLoader, String resourcePath) {
        return registerProxyResource(owner, path, resourceClassLoader, resourcePath, null);
    }

    /**
     * 强制以主插件代理登记网页（来自插件自有 jar 的资源；显式 Content-Type）；重复路径默认阻止。
     */
    public Entry registerProxyResource(Plugin owner, String path, ClassLoader resourceClassLoader, String resourcePath, String contentType) {
        return registerRes(owner, path, resourceClassLoader, resourcePath, contentType, true, false);
    }

    /**
     * 强制代理登记网页（来自插件自有 jar 的资源；显式 HTTP 方法 + Content-Type + force + 界面说明 + 昵称路由）。
     * 语义同 {@link #registerResource(Plugin, String, String, ClassLoader, String, String, boolean, String, List)}
     * 但走代理路径（无 /plugins 前缀）。
     */
    public Entry registerProxyResource(Plugin owner, String path, String httpMethod, ClassLoader resourceClassLoader, String resourcePath,
                                       String contentType, boolean force, String description, List<String> nicknames) {
        return registerRes(owner, path, httpMethod, resourceClassLoader, resourcePath, contentType, true, force, description, nicknames);
    }

    public Entry registerProxyResource(Plugin owner, String path, String httpMethod, ClassLoader resourceClassLoader, String resourcePath,
                                       String contentType, boolean force, String description, List<String> nicknames, List<String> permissions) {
        return registerRes(owner, path, httpMethod, resourceClassLoader, resourcePath, contentType, true, force, description, nicknames, permissions);
    }

    // ===== 跳转登记（A 网址 → B 网址，302/301） =====

    /**
     * 登记跳转（默认 302，路径自动补 /web/plugins/&lt;插件名&gt; 前缀）。访问 A 时浏览器自动跳转到 B。
     */
    public Entry registerRedirect(Plugin owner, String fromPath, String toPath) {
        return registerRedirect(owner, fromPath, toPath, false, 302);
    }

    /**
     * 登记跳转（显式状态码 301/302 等）。
     */
    public Entry registerRedirect(Plugin owner, String fromPath, String toPath, int statusCode) {
        return registerRedirect(owner, fromPath, toPath, false, statusCode);
    }

    /**
     * 强制代理跳转（无 /web/plugins/&lt;插件名&gt; 前缀；默认 302）。
     */
    public Entry registerProxyRedirect(Plugin owner, String fromPath, String toPath) {
        return registerRedirect(owner, fromPath, toPath, true, 302);
    }

    /**
     * 强制代理跳转（显式状态码）。
     */
    public Entry registerProxyRedirect(Plugin owner, String fromPath, String toPath, int statusCode) {
        return registerRedirect(owner, fromPath, toPath, true, statusCode);
    }

    /**
     * 强制代理跳转（显式状态码 + 来源 tags）。tags 用于 reload 时按来源卸载。
     */
    public Entry registerProxyRedirect(Plugin owner, String fromPath, String toPath, int statusCode, List<String> tags) {
        return registerRedirect(owner, fromPath, toPath, true, statusCode, false, tags);
    }

    /**
     * 登记核心：重复路径<b>默认阻止</b>（打印拒绝日志，返回 false）；{@code force=true} 时
     * 强制覆盖并打印<b>强制登记的插件</b>与原登记插件。
     *
     * <p>路由 key 形如 {@code "<METHOD> <路径>"}。若路径含 {name} 占位符段 → 登记到参数化路由表
     * （{@link #parameterizedPages}），匹配时按段比对并提取 path variables；否则登记到精确路由表
     * （{@link #pages}）。</p>
     */
    private Entry putEntry(String key, Entry e, boolean force) {
        // 路径含 {name} 占位符 → 走参数化路由表；key 形如 "GET /api/users/{id}"
        Map<String, Entry> table = isParameterized(e.path) ? parameterizedPages : pages;
        Entry old = table.get(key);
        if (old != null && !force) {
            log.warnT("log.web.register-duplicate-denied", "拒绝重复登记: {0}（已由插件 {1} 登记；如需覆盖请用强制登记 force=true）",
                    key, old.ownerPlugin);
            return null;
        }
        table.put(key, e);
        // 登记表变更 → 失效该路径的 Web 内容缓存（含常驻 pinned 与 LRU）；被覆盖的旧条目路径若不同也一并失效
        if (old != null) {
            evictCache(old.path);
        }
        evictCache(e.path);
        // 契约文件登记时解析 exclude 声明并缓存（jar/内存内容登记时读；
        // 磁盘惰性资源内容登记时不可用，由响应时 ContractInjector.maybeInject 兜底）
        if (contractInjector != null && ContractInjector.CONTRACT_FILE_NAME.equals(fileNameOf(e.path))) {
            byte[] contractContent = e.content;
            if (contractContent == null && e.resCl != null && e.resource != null) {
                try (InputStream in = e.resCl.getResourceAsStream(e.resource)) {
                    if (in != null) {
                        contractContent = toBytes(in);
                    }
                } catch (Exception ignored) {
                    contractContent = null;
                }
            }
            if (contractContent != null) {
                contractInjector.registerExcludes(e.ownerPlugin, contractContent);
            }
        }
        // 构建昵称路由索引（O(1) 匹配，避免 resolveFull 时遍历全部页面）
        if (e.nicknames != null && !e.nicknames.isEmpty()) {
            for (String nickname : e.nicknames) {
                if (nickname == null || nickname.trim().isEmpty()) continue;
                String a = nickname.startsWith("/") ? nickname : "/" + nickname;
                a = a.replace('\\', '/');
                nicknameIndex.put(a, e);
                // .html 后缀智能匹配：同时索引带 .html 和不带 .html 的形式
                if (a.indexOf('.') < 0) {
                    nicknameIndex.put(a + ".html", e);
                } else if (a.endsWith(".html") && a.length() > 5) {
                    nicknameIndex.put(a.substring(0, a.length() - 5), e);
                }
            }
        }
        if (old != null) {
            log.infoT("log.web.register-force-overwrite", "插件 {0} 强制登记覆盖: {1}（原登记插件 {2}）", e.ownerPlugin, key, old.ownerPlugin);
        }
        return e;
    }

    private static String fileNameOf(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /**
     * 内部：登记跳转项（force=true 强制覆盖重复路径）。
     */
    private Entry registerRedirect(Plugin owner, String fromPath, String toPath, boolean proxy, int statusCode) {
        return registerRedirect(owner, fromPath, toPath, proxy, statusCode, false, null);
    }

    /**
     * 内部：登记跳转项（显式 force）。
     */
    private Entry registerRedirect(Plugin owner, String fromPath, String toPath, boolean proxy, int statusCode, boolean force) {
        return registerRedirect(owner, fromPath, toPath, proxy, statusCode, force, null);
    }

    /**
     * 内部：登记跳转项（显式 force + 来源 tags）。
     *
     * @return 登记成功的 Entry；注册失败（重复路径且非 force）返回 null
     */
    private Entry registerRedirect(Plugin owner, String fromPath, String toPath, boolean proxy, int statusCode, boolean force, List<String> tags) {
        if (fromPath == null || toPath == null) return null;
        String ownerName = owner == null ? null : owner.getName();
        String full = resolvePath(ownerName, fromPath, proxy);
        Entry entry = putEntry("GET " + full,
                new Entry(ownerName, full, null, null, null, null, toPath, statusCode, null, null, null, null, tags), force);
        if (entry == null) return null;
        log.infoT("log.web.register-redirect", "登记跳转: GET {0} → {1} ({2}) 插件={3}{4}", full, toPath, statusCode,
                ownerName, proxy ? " (代理无前缀)" : "");
        return entry;
    }

    // ===== 目录批量登记（一行托管整个前端文件夹） =====

    /**
     * 批量登记磁盘目录（如插件自带的前端 dist/ 文件夹）：递归扫描 {@code dir} 下全部文件，
     * 按相对路径挂到 {@code basePath} 下（非主插件自动补 /web/plugins/&lt;插件名&gt; 前缀）。
     * 每个文件以磁盘 File 形式惰性登记（请求时再读，支持磁盘热替换），不入内存。
     *
     * <p>示例：{@code registerDirectory(owner, "/", distDir)} → 访问 /web/plugins/Foo/index.html 等；
     * 配合 {@code registerProxyDirectory(owner, "/app", distDir)} 可挂到无前缀的 /app。</p>
     */
    public Set<Entry> registerDirectory(Plugin owner, String basePath, File dir) {
        return registerDirectory(owner, basePath, dir, false);
    }

    /**
     * 目录批量登记（显式是否强制代理无前缀）。
     *
     * @return 实际登记成功的 {@link Entry} 集合（去重后，LinkedHashSet 保持扫描顺序）；参数非法/目录无效返回 null，合法但空目录返回空集合
     */
    public Set<Entry> registerDirectory(Plugin owner, String basePath, File dir, boolean proxy) {
        if (owner == null || basePath == null || dir == null || !dir.isDirectory()) return null;
        return walkDirectory(owner.getName(), basePath, dir, proxy);
    }

    /**
     * 强制代理目录批量登记（无 /web/plugins/&lt;插件名&gt; 前缀）。
     *
     * @return 实际登记成功的 {@link Entry} 集合；参数非法/目录无效返回 null
     */
    public Set<Entry> registerProxyDirectory(Plugin owner, String basePath, File dir) {
        return registerDirectory(owner, basePath, dir, true);
    }

    /**
     * 强制代理登记单个磁盘页（无 /web/plugins/&lt;插件名&gt; 前缀）。
     * 以<b>惰性磁盘文件</b>形式登记：请求时才读盘，支持磁盘热替换（与目录批量登记一致）；
     * 文件缺失时仍登记（由磁盘来源为空处理），但不会抛错。重复路径默认阻止，{@code force=true} 强制覆盖。
     * 用于把核心内置页（/login、/status 等）纳入注册通道，同时保留 webroot 磁盘覆盖能力。
     */
    public Entry registerProxyFile(Plugin owner, String path, File diskFile, String contentType, boolean force) {
        return registerProxyFile(owner, path, diskFile, contentType, force, null);
    }

    /**
     * 强制代理登记单个磁盘页（带 jar 资源兜底）：磁盘文件缺失/读取失败时，
     * 回退读取插件自身 jar 内 {@code jarFallbackResource}（如 {@code /dist/login.html}）。
     * 保留磁盘热替换优先，兼顾自定义 web.root 缺失内置文件时不至于返回空壳。
     */
    public Entry registerProxyFile(Plugin owner, String path, File diskFile, String contentType, boolean force,
                                   String jarFallbackResource) {
        return registerProxyFile(owner, path, diskFile, contentType, force, jarFallbackResource, null, null);
    }

    /**
     * 强制代理登记单个磁盘页（带 jar 资源兜底 + 界面说明与昵称路由）：磁盘文件缺失/读取失败时，
     * 回退读取插件自身 jar 内 {@code jarFallbackResource}（如 {@code /dist/login.html}）。
     * 保留磁盘热替换优先，兼顾自定义 web.root 缺失内置文件时不至于返回空壳。
     */
    public Entry registerProxyFile(Plugin owner, String path, File diskFile, String contentType, boolean force,
                                   String jarFallbackResource, String description, List<String> nicknames) {
        return registerProxyFile(owner, path, diskFile, contentType, force, jarFallbackResource, description, nicknames, null);
    }

    public Entry registerProxyFile(Plugin owner, String path, File diskFile, String contentType, boolean force,
                                   String jarFallbackResource, String description, List<String> nicknames, List<String> permissions) {
        return registerProxyFile(owner, path, diskFile, contentType, force, jarFallbackResource, description, nicknames, permissions, null);
    }

    public Entry registerProxyFile(Plugin owner, String path, File diskFile, String contentType, boolean force,
                                   String jarFallbackResource, String description, List<String> nicknames, List<String> permissions,
                                   List<String> tags) {
        if (owner == null || path == null || diskFile == null) return null;
        String ownerName = owner.getName();
        String full = resolvePath(ownerName, path, true);
        String ct = (contentType == null || contentType.isEmpty()) ? null : contentType;
        ClassLoader fbCl = (jarFallbackResource == null || jarFallbackResource.isEmpty())
                ? null : owner.getClass().getClassLoader();
        Entry entry = putEntry("GET " + full,
                new Entry(ownerName, full, ct, null, fbCl, jarFallbackResource, null, 0, diskFile, description, nicknames, permissions, tags), force);
        if (entry == null) return null;
        log.infoT("log.web.register-proxy-file",
                "登记网页(磁盘惰性): GET {0} 插件={1}{2}{3}", full, ownerName,
                fbCl == null ? "" : " 兜底=" + jarFallbackResource,
                permissions == null || permissions.isEmpty() ? "" : " 权限=" + permissions);
        return entry;
    }

    /**
     * 批量登记插件 jar 内资源目录（如 resources/dist/ 下的前端产物）：扫描插件 jar 中
     * {@code resourceRoot} 前缀下的全部条目，挂到 {@code basePath} 下。
     */
    public Set<Entry> registerResourceDirectory(Plugin owner, String basePath, ClassLoader resourceClassLoader, String resourceRoot) {
        return registerResourceDirectory(owner, basePath, resourceClassLoader, resourceRoot, false);
    }

    /**
     * jar 资源目录批量登记（显式是否强制代理无前缀）。
     *
     * @return 实际登记成功的 {@link Entry} 集合（去重后，LinkedHashSet 保持扫描顺序）；参数非法/无插件 jar 返回 null，合法但无条目返回空集合
     */
    public Set<Entry> registerResourceDirectory(Plugin owner, String basePath, ClassLoader resourceClassLoader, String resourceRoot, boolean proxy) {
        if (owner == null || basePath == null || resourceClassLoader == null || resourceRoot == null) return null;
        File jar = pluginJar(owner);
        if (jar == null) return null;
        String root = resourceRoot.startsWith("/") ? resourceRoot.substring(1) : resourceRoot;
        if (!root.isEmpty() && !root.endsWith("/")) root += "/";
        Set<Entry> out = new LinkedHashSet<>();
        try (JarFile jf = new JarFile(jar)) {
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry je = en.nextElement();
                if (je.isDirectory()) continue;
                String name = je.getName();
                String rel = root.isEmpty() ? name : (name.startsWith(root) ? name.substring(root.length()) : null);
                if (rel == null || rel.isEmpty()) continue;
                String full = resolvePath(owner.getName(), joinWeb(basePath, rel), proxy);
                // contentType 置 null → 服务端按扩展名实时推断（配合 registerMimeType）
                // 重复路径默认阻止（批量覆盖同一路径时打印拒绝日志）
                Entry e = putEntry("GET " + full, new Entry(owner.getName(), full, null,
                        null, resourceClassLoader, "/" + name, null, 0, null), false);
                if (e != null) out.add(e);
            }
            log.infoT("log.web.register-jar-dir", "批量登记 jar 目录: {0} root={1} base={2}", owner.getName(), resourceRoot, basePath);
        } catch (Exception ex) {
            log.warnT("log.web.register-jar-dir-fail", "批量登记 jar 目录失败: {0} -> {1}", owner.getName(), ex.getMessage());
        }
        return out;
    }

    /**
     * 强制代理 jar 资源目录批量登记（无 /web/plugins/&lt;插件名&gt; 前缀）。
     *
     * @return 实际登记成功的 {@link Entry} 集合；参数非法/无插件 jar 返回 null
     */
    public Set<Entry> registerProxyResourceDirectory(Plugin owner, String basePath, ClassLoader resourceClassLoader, String resourceRoot) {
        return registerResourceDirectory(owner, basePath, resourceClassLoader, resourceRoot, true);
    }

    // ===== 网络文件/网络网页页面（NetworkPage 抽象：开发者自定义传输，如加密） =====

    /**
     * 登记网络文件/网络网页页面：访问 {@code page.path()} 时网关调用 {@code page.load()} 获取内容
     * （自动补 /web/plugins/&lt;插件名&gt; 前缀，与普通登记页一致；支持 .html 后缀智能匹配）。
     * 重复路径默认阻止（force=true 强制覆盖并打印强制登记的插件）。
     */
    public Entry registerNetworkPage(String ownerPlugin, NetworkPage page) {
        return registerNetworkPage(ownerPlugin, page, false);
    }

    /**
     * 登记网络页（显式 force；重复路径默认阻止，force=true 强制覆盖并打印强制登记的插件）。
     */
    public Entry registerNetworkPage(String ownerPlugin, NetworkPage page, boolean force) {
        return registerNetworkPage(ownerPlugin, page, force, null);
    }

    public Entry registerNetworkPage(String ownerPlugin, NetworkPage page, boolean force, List<String> permissions) {
        return registerNetworkPage(ownerPlugin, page, force, permissions, null);
    }

    public Entry registerNetworkPage(String ownerPlugin, NetworkPage page, boolean force, List<String> permissions, List<String> tags) {
        if (page == null || page.path() == null) return null;
        String full = resolvePath(ownerPlugin, page.path(), false);
        String key = "GET " + full;
        RegisteredNetworkPage old = networkPages.get(key);
        if (old != null && !force) {
            log.warnT("log.web.register-netpage-duplicate-denied", "拒绝重复登记(网络页): {0}（已由插件 {1} 登记；如需覆盖请用强制登记 force=true）",
                    key, old.ownerPlugin);
            return null;
        }
        RegisteredNetworkPage ne = new RegisteredNetworkPage(ownerPlugin, full, page, permissions, tags);
        networkPages.put(key, ne);
        if (old != null) {
            log.infoT("log.web.register-netpage-force-overwrite", "插件 {0} 强制登记覆盖(网络页): {1}（原登记插件 {2}）", ownerPlugin, key, old.ownerPlugin);
        }
        log.infoT("log.web.register-netpage", "登记网络页: {0} name={1} 插件={2} cacheTtl={3}s{4}", key, page.name(),
                ownerPlugin, page.cacheTtlSeconds(),
                permissions == null || permissions.isEmpty() ? "" : " 权限=" + permissions);
        return ne;
    }

    // ================================================================
    // 上游转播（前缀 → 外部服务）
    // ================================================================

    /** 上游前缀路由表本体（供 WebFrontendHandler / SocketSniffer 只读匹配）。 */
    public UpstreamRegistry upstreamRegistry() {
        return upstreamRoutes;
    }

    /**
     * 登记一个上游转播前缀（同前缀覆盖）。
     *
     * @param prefix 本地路径前缀（如 {@code /web/plugins/WebGame/cloud/1/live}）
     * @param target 上游目标
     * @param tag    反注册标签（插件侧按 tag 批量清理）
     * @param owner  归属插件名（插件禁用时随 {@link #unregisterPlugin(String)} 清理）
     * @return 登记记录；参数非法返回 null
     */
    public UpstreamRegistry.Route registerUpstream(String prefix, UpstreamTarget target, String tag, String owner) {
        UpstreamRegistry.Route route = upstreamRoutes.register(prefix, target, tag, owner);
        if (route != null) {
            log.infoT("log.web.register-upstream",
                    "登记上游转播: {0} -> {1} tag={2} owner={3} insecureTls={4} websocket={5}",
                    route.getPrefix(), target.getBaseUrl(), tag, owner,
                    target.isInsecureTls(), target.isWebsocket());
        }
        return route;
    }

    /** 按请求路径匹配上游前缀（最长前缀优先）；无命中返回 null。 */
    public UpstreamTarget matchUpstream(String cleanPath) {
        return upstreamRoutes.matchTarget(cleanPath);
    }

    /** 按 tag 批量反注册上游前缀，返回移除条数。 */
    public int unregisterUpstreamByTag(String tag) {
        int n = upstreamRoutes.unregisterByTag(tag);
        if (n > 0) {
            log.infoT("log.web.unregister-upstream-tag", "按 tag 反注册上游转播: {0} 条 (tag={1})", n, tag);
        }
        return n;
    }

    public List<String> networkPagePermissions(String httpMethod, String cleanPath) {
        String method = httpMethod == null ? "GET" : httpMethod.toUpperCase();
        if (cleanPath == null) return null;
        RegisteredNetworkPage e = networkPages.get(method + " " + cleanPath);
        if (e == null && cleanPath.indexOf('.') < 0) {
            e = networkPages.get(method + " " + cleanPath + ".html");
        }
        if (e == null && cleanPath.endsWith(".html") && cleanPath.length() > 5) {
            e = networkPages.get(method + " " + cleanPath.substring(0, cleanPath.length() - 5));
        }
        return e == null ? null : e.permissions;
    }

    /**
     * 按方法 + 路径匹配网络页（精确 + .html 智能匹配）；未命中返回 null。
     */
    public NetworkPage resolveNetworkPage(String httpMethod, String cleanPath) {
        String method = httpMethod == null ? "GET" : httpMethod.toUpperCase();
        if (cleanPath == null) return null;
        RegisteredNetworkPage e = networkPages.get(method + " " + cleanPath);
        if (e == null && cleanPath.indexOf('.') < 0) {
            e = networkPages.get(method + " " + cleanPath + ".html");
        }
        if (e == null && cleanPath.endsWith(".html") && cleanPath.length() > 5) {
            e = networkPages.get(method + " " + cleanPath.substring(0, cleanPath.length() - 5));
        }
        return e == null ? null : e.page;
    }

    /**
     * 网络页登记项：继承 Entry（复用 ownerPlugin / path / permissions / tags 等公共字段），
     * NetworkPage 作为子类专属来源（按需 load + 可选缓存）。需要识别网络页时用 instanceof 判断。
     */
    private static final class RegisteredNetworkPage extends Entry {
        final NetworkPage page;

        RegisteredNetworkPage(String ownerPlugin, String path, NetworkPage page) {
            this(ownerPlugin, path, page, null, null);
        }

        RegisteredNetworkPage(String ownerPlugin, String path, NetworkPage page, List<String> permissions) {
            this(ownerPlugin, path, page, permissions, null);
        }

        RegisteredNetworkPage(String ownerPlugin, String path, NetworkPage page, List<String> permissions, List<String> tags) {
            super(ownerPlugin, path, null, null, null, null, null, 0, null, null, permissions, tags);
            this.page = page;
        }
    }

    // ===== 解析 / 卸载 =====

    /**
     * 按方法 + 路径解析已登记网页；未命中返回 null。
     * 解析顺序：
     * <ol>
     *   <li>精确匹配（含 .html 后缀智能匹配）；</li>
     *   <li>参数化路由匹配（含 {name} 占位符段，如 {@code /api/users/{id}} 命中 {@code /api/users/123}）；
     *       <b>不</b>返回 path variables —— 若需提取路径参数请用 {@link #resolveFull}；</li>
     *   <li>昵称路由（扫描全部登记项，避免别名表与主表不一致）。</li>
     * </ol>
     */
    public Entry resolve(String httpMethod, String cleanPath) {
        ResolveResult rr = resolveFull(httpMethod, cleanPath);
        return rr == null ? null : rr.entry;
    }

    /**
     * 按方法 + 路径解析已登记网页，<b>带 path variables</b>；未命中返回 null。
     * 参数化路由命中时，pathVariables 含 {name} → 实际值 映射（如 {@code {id=123}}）。
     * 精确匹配与昵称路由命中时，pathVariables 为空 Map。
     * <p>解析顺序：<b>别名路由（pages.alias，仅一层跳转）</b> → 精确匹配 → 参数化路由 → 昵称路由。</p>
     */
    public ResolveResult resolveFull(String httpMethod, String cleanPath) {
        String method = httpMethod == null ? RequestMethod.GET.code() : httpMethod.toUpperCase();
        if (cleanPath == null) return null;
        // 0) 别名路由：精确单路径匹配（不前缀映射、不做 .html 智能）；命中后按真实路径走完整解析
        //    （继承原请求 method；仅跳转一层，真实路径不再查别名——防成环）
        String real = aliasRoutes.get(cleanPath);
        if (real != null && !real.equals(cleanPath)) {
            return resolveFullInternal(method, real, true);
        }
        return resolveFullInternal(method, cleanPath, false);
    }

    /**
     * 别名跳转内部实现：{@code skipAlias=true} 时不再查别名表（防别名链/成环）。
     */
    private ResolveResult resolveFullInternal(String method, String cleanPath, boolean skipAlias) {
        // 1) 精确匹配（含 .html 后缀智能匹配）
        Entry e = lookup(pages, method, cleanPath);
        if (e != null) return new ResolveResult(e, java.util.Collections.emptyMap());
        // 2) 参数化路由匹配（{name} 占位符段，按段比对）
        ResolveResult pr = matchParameterized(parameterizedPages, method, cleanPath);
        if (pr != null) return pr;
        // 3) 昵称路由（O(1) 索引查找，注册时已构建 nicknameIndex）
        Entry ne = nicknameIndex.get(cleanPath);
        if (ne != null) return new ResolveResult(ne, java.util.Collections.emptyMap());
        // .html 后缀智能匹配（路径无扩展名时尝试 +.html，带 .html 时尝试去后缀）
        if (cleanPath.indexOf('.') < 0) {
            ne = nicknameIndex.get(cleanPath + ".html");
            if (ne != null) return new ResolveResult(ne, java.util.Collections.emptyMap());
        } else if (cleanPath.endsWith(".html") && cleanPath.length() > 5) {
            ne = nicknameIndex.get(cleanPath.substring(0, cleanPath.length() - 5));
            if (ne != null) return new ResolveResult(ne, java.util.Collections.emptyMap());
        }
        return null;
    }

    /**
     * 在一个表中做主键命中 + .html 后缀智能匹配。
     */
    private static Entry lookup(Map<String, Entry> table, String method, String cleanPath) {
        Entry e = table.get(method + " " + cleanPath);
        if (e != null) return e;
        if (cleanPath.indexOf('.') < 0) {
            return table.get(method + " " + cleanPath + ".html");
        }
        if (cleanPath.endsWith(".html") && cleanPath.length() > 5) {
            return table.get(method + " " + cleanPath.substring(0, cleanPath.length() - 5));
        }
        return null;
    }

    // ===== 目录索引兜底（静态站惯例：目录请求 → 该目录 index） =====

    /**
     * 注册某插件的目录索引兜底规则（SoysExpansion 页面托管时调用；重复注册以最后一次为准）。
     *
     * @param ownerName 插件名（URL 前缀 /web/plugins/&lt;插件名&gt; 的归属方）
     * @param enabled   false=该插件的目录请求不做兜底（默认 true）
     * @param indexFile 兜底目标文件名（不含扩展名与斜杠；默认 "index"，即访问
     *                  {@code /web/plugins/&lt;插件名&gt;} 自动导航到 {@code …/index}，经 .html 智能匹配命中 index.html）
     */
    public void setIndexRule(String ownerName, boolean enabled, String indexFile) {
        if (ownerName == null || ownerName.isEmpty()) return;
        indexRules.put(ownerName, new IndexRule(enabled,
                (indexFile == null || indexFile.trim().isEmpty()) ? "index" : indexFile.trim()));
    }

    /**
     * 移除某插件的目录索引兜底规则（页面反注册时调用；移除后该插件目录请求回落全局默认兜底）。
     */
    public void removeIndexRule(String ownerName) {
        if (ownerName == null) return;
        indexRules.remove(ownerName);
    }

    /**
     * 目录索引兜底探测：仅当 {@code cleanPath} 为<b>无扩展名</b>路径且常规解析全部未命中时调用。
     * 命中返回 302 导航目标（如 {@code /web/plugins/Foo/index}），未命中返回 null。
     * <p>语义：目录请求自动导航到该目录下的 index（默认文件名 "index"，经 .html 智能匹配命中
     * {@code index.html}）；规则按插件可配（{@link #setIndexRule}），未注册规则/非 /web/plugins
     * 前缀路径按全局默认（index）兜底。仅查精确登记表（pages），不改变任何已登记键。</p>
     */
    public String resolveDirectoryIndex(String httpMethod, String cleanPath) {
        // 仅 GET 语义（目录导航是浏览器行为）；根路径/空路径归静态首页解析（web.home/index.html），不参与兜底
        if (cleanPath == null || cleanPath.isEmpty() || "/".equals(cleanPath)) return null;
        String method = httpMethod == null ? RequestMethod.GET.code() : httpMethod.toUpperCase();
        if (!RequestMethod.GET.code().equals(method)) return null;
        if (cleanPath.indexOf('.') >= 0) return null;
        String owner = ownerOf(cleanPath);
        IndexRule rule = owner == null ? null : indexRules.get(owner);
        if (rule != null && !rule.enabled) return null;
        String indexFile = rule != null ? rule.indexFile : "index";
        if (indexFile.isEmpty()) return null;
        String base = cleanPath.endsWith("/") ? cleanPath : cleanPath + "/";
        String target = base + indexFile;
        if (lookup(pages, method, target) != null) return target;
        return null;
    }

    /** 从请求路径提取归属插件名（/web/plugins/&lt;插件名&gt;/...）；非该前缀返回 null。 */
    private static String ownerOf(String cleanPath) {
        String p = cleanPath.startsWith("/") ? cleanPath.substring(1) : cleanPath;
        if (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        String[] seg = p.split("/", -1);
        if (seg.length >= 3 && "web".equals(seg[0]) && "plugins".equals(seg[1]) && !seg[2].isEmpty()) {
            return seg[2];
        }
        return null;
    }

    // ===== SPA 回退（history 模式：无扩展名未命中 → 回退插件根 index.html，两层 404） =====

    /**
     * 声明/撤销某插件的 SPA 回退（history 模式）能力（SoysExpansion 页面托管时调用）。
     * <p>声明后：该插件命名空间 {@code /web/plugins/<插件名>/<无扩展名路径>} 常规解析全部未命中时，
     * 回退该插件根下 index.html（HTTP 200，交由前端 vue-router 判定路由有效性）；
     * <b>带扩展名</b>路径（疑似静态资源，如旧版 chunk .js）未命中仍返回 HTTP 404、绝不回退
     * （避免 MIME 错误与静默失败）。未声明插件保持原 404 语义。</p>
     *
     * @param ownerName 插件名（URL 前缀 /web/plugins/&lt;插件名&gt; 的归属方；null/空忽略）
     * @param enabled   true=声明（无扩展名未命中回退 index.html）；false=撤销
     */
    public void setSpaFallback(String ownerName, boolean enabled) {
        if (ownerName == null || ownerName.isEmpty()) return;
        if (enabled) {
            spaFallbacks.add(ownerName);
        } else {
            spaFallbacks.remove(ownerName);
        }
    }

    /**
     * 移除某插件的 SPA 回退声明（页面反注册时调用；移除后该插件未命中一律 404）。
     */
    public void removeSpaFallback(String ownerName) {
        if (ownerName == null) return;
        spaFallbacks.remove(ownerName);
    }

    /**
     * 查询某插件是否已声明 SPA 回退（契约注入 {@code spaFallback} 字段取值）。
     */
    public boolean isSpaFallbackEnabled(String ownerName) {
        return ownerName != null && spaFallbacks.contains(ownerName);
    }

    /**
     * SPA 回退探测：仅当 {@code cleanPath} 为<b>无扩展名</b>路径、归属插件已声明
     * {@link #setSpaFallback(String, boolean)} 且常规解析全部未命中时调用。
     * 命中返回回退目标路径（{@code /web/plugins/<插件名>/index}，外层再经 resolve 智能匹配
     * 命中 index.html 后按正常页面服务），未命中返回 null。
     * <p>两层 404 语义：带扩展名路径（.js/.css/…）未命中一律不回退（静态资源缺失由 HTTP 404
     * 暴露，避免旧 chunk 残留被 HTML 吞掉）；仅无扩展名的 SPA 路由形态回退 index.html，
     * 路径有效性由前端 catch-all 404 路由判定。</p>
     */
    public String resolveSpaFallback(String httpMethod, String cleanPath) {
        if (cleanPath == null || cleanPath.isEmpty() || "/".equals(cleanPath)) return null;
        String method = httpMethod == null ? RequestMethod.GET.code() : httpMethod.toUpperCase();
        if (!RequestMethod.GET.code().equals(method)) return null;
        if (cleanPath.indexOf('.') >= 0) return null;   // 带扩展名：两层 404，绝不回退
        String owner = ownerOf(cleanPath);
        if (owner == null || !spaFallbacks.contains(owner)) return null;
        String base = "/web/plugins/" + owner + "/";
        String target = base + "index";
        // 仅当该插件根下确有 index.html（经 .html 智能匹配）才回退，否则保持 404
        if (lookup(pages, method, target) != null) return target;
        return null;
    }

    // ===== 别名路由（pages.alias：给任意已存在链接新增别名，内部映射，URL 不变） =====

    /**
     * 全量替换某来源（owner，如 "pages.yml"）的别名路由表。
     * <p>幂等语义：reload 时重新调用即可覆盖旧值（即使别名段被删空也会清除旧别名，不会残留内存）；
     * 解析时继承请求 method，真实目标走完整解析（精确/.html 智能/参数化/昵称/index 兜底均生效）。</p>
     *
     * @param owner  来源标记（如 "pages.yml"；null/空忽略）
     * @param aliases 别名路径 → 真实目标路径（键/值均自动规范化：补前导斜杠、\ → /）
     */
    public void setAliases(String owner, Map<String, String> aliases) {
        if (owner == null || owner.isEmpty()) return;
        Map<String, String> old = ownerAliases.get(owner);
        if (old != null) {
            for (String k : old.keySet()) aliasRoutes.remove(k);
        }
        Map<String, String> fresh = new LinkedHashMap<>();
        if (aliases != null) {
            for (Map.Entry<String, String> kv : aliases.entrySet()) {
                String alias = normalizeAliasPath(kv.getKey());
                String real = normalizeAliasPath(kv.getValue());
                if (alias == null || real == null || alias.isEmpty() || real.isEmpty()) continue;
                fresh.put(alias, real);
                aliasRoutes.put(alias, real);
            }
        }
        if (fresh.isEmpty()) {
            ownerAliases.remove(owner);
        } else {
            ownerAliases.put(owner, fresh);
        }
    }

    /**
     * 移除某来源（owner）的全部别名路由（如 reload 前清理）。
     */
    public void removeAliases(String owner) {
        if (owner == null || owner.isEmpty()) return;
        Map<String, String> old = ownerAliases.remove(owner);
        if (old != null) {
            for (String k : old.keySet()) aliasRoutes.remove(k);
        }
    }

    /**
     * 列出全部已登记别名路由（按别名路径排序）；供 /soyshttp pages 展示。
     */
    public List<AliasEntry> listAliases() {
        List<AliasEntry> out = new ArrayList<>();
        for (Map.Entry<String, String> kv : aliasRoutes.entrySet()) {
            out.add(new AliasEntry(kv.getKey(), kv.getValue()));
        }
        out.sort((a, b) -> a.alias.compareTo(b.alias));
        return out;
    }

    /**
     * 别名目标可解析性探测（/soyshttp pages 的 [✓]/[⚠] 标注）：
     * 任一常见 HTTP 方法能按真实路径解析命中（精确/.html 智能/参数化/昵称），
     * 或能命中目录索引兜底（如 /web/plugins/&lt;插件名&gt; → index）与 SPA 回退。
     */
    public boolean isResolvable(String realPath) {
        if (realPath == null || realPath.isEmpty()) return false;
        String[] methods = {RequestMethod.GET.code(), "POST", "PUT", "DELETE", "PATCH"};
        for (String m : methods) {
            if (resolveFullInternal(m, realPath, true) != null) return true;
        }
        return resolveDirectoryIndex(RequestMethod.GET.code(), realPath) != null
                || resolveSpaFallback(RequestMethod.GET.code(), realPath) != null;
    }

    /**
     * 规范化别名/真实路径：trim、补前导斜杠、\ → /；空返回 null。
     */
    private static String normalizeAliasPath(String path) {
        if (path == null) return null;
        String p = path.trim().replace('\\', '/');
        if (p.isEmpty()) return null;
        return p.startsWith("/") ? p : "/" + p;
    }

    /** 别名路由条目（不可变值对象，供 /soyshttp pages 展示）。 */
    public static final class AliasEntry {
        public final String alias;
        public final String real;

        AliasEntry(String alias, String real) {
            this.alias = alias;
            this.real = real;
        }
    }

    /** 目录索引兜底规则（不可变值对象）。 */
    private static final class IndexRule {
        final boolean enabled;
        final String indexFile;

        IndexRule(boolean enabled, String indexFile) {
            this.enabled = enabled;
            this.indexFile = indexFile;
        }
    }

    /**
     * 在参数化路由表中按段匹配：模板段为 {name} 时匹配任意非空段并提取 path variable；
     * 普通段必须严格相等。模板与路径段数必须相同（不支持 {var} 之外的通配）。
     * 仅支持 .html 后缀智能匹配（路径无扩展名时同时尝试 {@code path + ".html"}）。
     */
    private static ResolveResult matchParameterized(Map<String, Entry> table, String method, String cleanPath) {
        if (table.isEmpty()) return null;
        String[] reqSegments = splitSegments(cleanPath);
        for (Map.Entry<String, Entry> kv : table.entrySet()) {
            String key = kv.getKey();
            // key 形如 "GET /api/users/{id}" —— 取空格之后的部分作为模板
            int sp = key.indexOf(' ');
            if (sp < 0) continue;
            String keyMethod = key.substring(0, sp);
            if (!keyMethod.equals(method)) continue;
            String pattern = key.substring(sp + 1);
            ResolveResult rr = matchPattern(pattern, reqSegments, kv.getValue());
            if (rr != null) return rr;
        }
        // .html 后缀智能匹配（无扩展名路径试 .html）
        if (cleanPath.indexOf('.') < 0) {
            String[] reqSegmentsHtml = splitSegments(cleanPath + ".html");
            for (Map.Entry<String, Entry> kv : table.entrySet()) {
                String key = kv.getKey();
                int sp = key.indexOf(' ');
                if (sp < 0) continue;
                String keyMethod = key.substring(0, sp);
                if (!keyMethod.equals(method)) continue;
                String pattern = key.substring(sp + 1);
                ResolveResult rr = matchPattern(pattern, reqSegmentsHtml, kv.getValue());
                if (rr != null) return rr;
            }
        }
        return null;
    }

    /**
     * 按段比对模板与请求路径；模板段 {name} 提取为 path variable，普通段严格相等。
     */
    private static ResolveResult matchPattern(String pattern, String[] reqSegments, Entry entry) {
        String[] patSegments = splitSegments(pattern);
        if (patSegments.length != reqSegments.length) return null;
        Map<String, String> vars = null;
        for (int i = 0; i < patSegments.length; i++) {
            String p = patSegments[i];
            String r = reqSegments[i];
            if (p.startsWith("{") && p.endsWith("}") && p.length() > 2) {
                String name = p.substring(1, p.length() - 1).trim();
                if (name.isEmpty()) return null;
                if (r.isEmpty()) return null;
                if (vars == null) vars = new LinkedHashMap<>();
                vars.put(name, r);
            } else if (!p.equals(r)) {
                return null;
            }
        }
        return new ResolveResult(entry, vars == null ? java.util.Collections.emptyMap() : vars);
    }

    /**
     * 按 "/" 切分路径段（去除前导斜杠与空段，保留中间空段表示 //）。
     */
    private static String[] splitSegments(String path) {
        if (path == null || path.isEmpty()) return new String[0];
        String p = path.startsWith("/") ? path.substring(1) : path;
        // 末尾斜杠视为一段空字符串已无意义（去除），中间斜杠严格切分
        if (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty()) return new String[0];
        return p.split("/", -1);
    }

    /**
     * 解析结果：命中的登记项 + 路径变量（参数化路由时填充，否则为空 Map）。
     */
    public static final class ResolveResult {
        public final Entry entry;
        public final Map<String, String> pathVariables;

        ResolveResult(Entry entry, Map<String, String> pathVariables) {
            this.entry = entry;
            this.pathVariables = pathVariables == null
                    ? java.util.Collections.emptyMap()
                    : java.util.Collections.unmodifiableMap(pathVariables);
        }
    }

    /**
     * 卸载指定插件名登记的全部网页（监听 PluginDisableEvent 时调用）
     */
    public void unregisterPlugin(String pluginName) {
        if (pluginName == null || pluginName.isEmpty()) return;
        // 先收集被移除条目的路径，移除后统一失效 Web 内容缓存（含 pinned 常驻条目）
        List<String> evictPaths = new ArrayList<>();
        int n = pages.size();
        pages.entrySet().removeIf(e -> {
            if (pluginName.equals(e.getValue().ownerPlugin)) {
                evictPaths.add(e.getValue().path);
                return true;
            }
            return false;
        });
        int removed = n - pages.size();
        // 一并清理该插件的参数化路由（{name} 模板路由）
        int pn = parameterizedPages.size();
        parameterizedPages.entrySet().removeIf(e -> {
            if (pluginName.equals(e.getValue().ownerPlugin)) {
                evictPaths.add(e.getValue().path);
                return true;
            }
            return false;
        });
        int pRemoved = pn - parameterizedPages.size();
        evictCacheAll(evictPaths);
        // 一并清理该插件的网络页
        int netRemoved = (int) networkPages.entrySet().stream()
                .filter(e -> pluginName.equals(e.getValue().ownerPlugin)).count();
        networkPages.entrySet().removeIf(e -> pluginName.equals(e.getValue().ownerPlugin));
        // 一并清理该插件的昵称路由索引（旧版遗漏：否则已卸载页面的昵称仍可命中）
        int nickRemoved = (int) nicknameIndex.entrySet().stream()
                .filter(e -> pluginName.equals(e.getValue().ownerPlugin)).count();
        nicknameIndex.entrySet().removeIf(e -> pluginName.equals(e.getValue().ownerPlugin));
        if (removed > 0 || pRemoved > 0 || netRemoved > 0 || nickRemoved > 0) {
            log.infoT("log.web.unregister", "卸载网页（插件 {0}）：共 {1} 个{2}{3}{4}", pluginName, removed + pRemoved,
                    pRemoved > 0 ? "，参数化 " + pRemoved + " 个" : "",
                    netRemoved > 0 ? "，网络页 " + netRemoved + " 个" : "",
                    nickRemoved > 0 ? "，昵称 " + nickRemoved + " 个" : "");
        }
        // 一并清理该插件的自定义错误页
        errorPages.entrySet().removeIf(e -> pluginName.equals(e.getValue().ownerPlugin));
        // 一并清理该插件的目录索引兜底规则（页面已卸载，规则随插件移除）
        indexRules.remove(pluginName);
        // 一并清理该插件的 SPA 回退声明（页面已卸载，声明随插件移除）
        spaFallbacks.remove(pluginName);
        // 一并清理该插件的别名路由（owner 分桶；防插件禁用后别名残留）
        removeAliases(pluginName);
        // 一并清理该插件的扩展声明页（SPA 路由等虚拟页）
        declaredPages.entrySet().removeIf(e -> pluginName.equals(e.getValue().ownerPlugin));
        // 一并清理该插件登记的上游转播前缀（避免插件禁用/卸载后仍转发到旧上游）
        int upRemoved = upstreamRoutes.unregisterByOwner(pluginName);
        if (upRemoved > 0) {
            log.infoT("log.web.unregister-upstream-owner", "卸载上游转播（插件 {0}）：{1} 条", pluginName, upRemoved);
        }
    }

    /**
     * 按来源 tag 卸载全部登记项（如 pages.yml 注册的页面标记 tag="pages.yml"，reload 时先卸载再重新注册，
     * 避免已删除路径/昵称残留内存）。清理范围：精确路由（pages）+ 参数化路由（parameterizedPages）
     * + 昵称索引（nicknameIndex）+ 网络页（networkPages，若网络页也带 tag）。
     *
     * @return 卸载数量（0=无匹配）
     */
    public int unregisterByTag(String tag) {
        if (tag == null || tag.isEmpty()) return 0;
        int total = 0;
        // 先收集被移除条目的路径，移除后统一失效 Web 内容缓存（含 pinned 常驻条目）
        List<String> evictPaths = new ArrayList<>();
        int n = pages.size();
        pages.entrySet().removeIf(e -> {
            if (hasTag(e.getValue().tags, tag)) {
                evictPaths.add(e.getValue().path);
                return true;
            }
            return false;
        });
        total += n - pages.size();
        int pn = parameterizedPages.size();
        parameterizedPages.entrySet().removeIf(e -> {
            if (hasTag(e.getValue().tags, tag)) {
                evictPaths.add(e.getValue().path);
                return true;
            }
            return false;
        });
        total += pn - parameterizedPages.size();
        evictCacheAll(evictPaths);
        int nn = nicknameIndex.size();
        nicknameIndex.entrySet().removeIf(e -> hasTag(e.getValue().tags, tag));
        total += nn - nicknameIndex.size();
        int netN = networkPages.size();
        networkPages.entrySet().removeIf(e -> hasTag(e.getValue().tags, tag));
        total += netN - networkPages.size();
        int dpN = declaredPages.size();
        declaredPages.entrySet().removeIf(e -> hasTag(e.getValue().tags, tag));
        total += dpN - declaredPages.size();
        // 一并清理该 tag 登记的上游转播前缀（返回值仍按“网页数量”口径，不把上游条数计入 total）
        int upRemoved = upstreamRoutes.unregisterByTag(tag);
        if (upRemoved > 0) {
            log.infoT("log.web.unregister-upstream-tag", "按 tag 反注册上游转播: {0} 条 (tag={1})", upRemoved, tag);
        }
        if (total > 0) {
            log.infoT("log.web.unregister-tag", "按 tag 卸载网页: tag={0} 共 {1} 个", tag, total);
        }
        return total;
    }

    private static boolean hasTag(List<String> tags, String tag) {
        return tags != null && tags.contains(tag);
    }

    // ===== 自定义错误页（registerErrorPage） =====

    /**
     * 自定义错误页：status -> Entry（path 为虚拟的 /error/&lt;status&gt;，仅作返回值标识，不参与 URL 路由）。
     */
    private final Map<Integer, Entry> errorPages = new ConcurrentHashMap<>();

    /**
     * 注册自定义错误页（替换通用 404/500 等错误响应；content 为完整 HTML/文本字节）。
     *
     * @return 登记成功的错误页句柄 {@link Entry}（path = /error/&lt;status&gt;，仅作返回值标识）；content 为空或 status 非法时返回 null
     */
    public Entry registerErrorPage(String ownerPlugin, int status, byte[] content) {
        if (content == null || content.length == 0 || status <= 0) return null;
        Entry entry = new Entry(ownerPlugin, "/error/" + status, null, content, null, null, null, 0, null);
        errorPages.put(status, entry);
        log.infoT("log.web.register-error-page", "已登记自定义错误页 status={0} owner={1}", status, ownerPlugin);
        return entry;
    }

    /**
     * 查询自定义错误页（未注册返回 null）。
     */
    public byte[] errorPage(int status) {
        Entry e = errorPages.get(status);
        return e == null ? null : e.content;
    }

    /**
     * 列出全部已登记网页路径（含归属插件），按路径排序；供 /soyshttp pages 查看。
     */
    public List<String> listPaths() {
        List<String> out = new ArrayList<>();
        for (Entry e : pages.values()) {
            out.add(e.path + " (owner=" + (e.ownerPlugin == null ? "?" : e.ownerPlugin) + ")");
        }
        for (Entry e : parameterizedPages.values()) {
            out.add(e.path + " (owner=" + (e.ownerPlugin == null ? "?" : e.ownerPlugin) + ", param)");
        }
        Collections.sort(out);
        return out;
    }

    // ==================== 伺服层公共入口：安装站点首页（GET /） ====================
    // 首页的多实例注册/切换/持久化属于上层业务（由 ihomepages 的 HomepageRegistry 负责），
    // base 仅保留把指定内容安装到 GET / 路由的伺服能力；第三方可经此方法覆盖默认首页。

    /**
     * 直接设置站点首页 {@code GET /} 路由（content 为空则忽略）。
     */
    public void setHomePage(String ownerPlugin, byte[] content, String contentType) {
        if (content == null || content.length == 0) return;
        String key = "GET /";
        String ct = (contentType == null || contentType.isEmpty()) ? MimeTypes.forExt("html") : contentType;
        putEntry(key, new Entry(ownerPlugin, "/", ct, content, null, null, null, 0, null), true);
        log.infoT("log.web.switch-home", "切换首页: GET / current={0}", ownerPlugin == null ? "?" : ownerPlugin);
    }

    /**
     * 列出全部已登记项（Entry 原对象），按路径排序；供 /soyshttp pages 分类展示（区分页/资源/跳转）。
     */
    public List<Entry> listEntries() {
        List<Entry> out = new ArrayList<>(pages.values());
        out.addAll(parameterizedPages.values());
        out.sort((a, b) -> a.path.compareTo(b.path));
        return out;
    }

    // ===== 扩展声明页（DeclaredPage：SPA 路由等非物理文件页面） =====

    /**
     * 声明一个扩展页面（SPA 路由等非物理文件页面；无 tag）。
     * 语义见 {@link #declarePage(Plugin, String, String, String)}。
     */
    public DeclaredPage declarePage(Plugin owner, String route, String description) {
        return declarePage(owner, route, description, null);
    }

    /**
     * 声明一个扩展页面（SPA 路由等由前端路由承接、不是物理文件的页面）。
     *
     * <p><b>路径规范</b>：{@code route} 先补前导斜杠；</p>
     * <ul>
     *   <li>不以 {@code /web/plugins/} 开头：最终 {@code path} = {@code /web/plugins/<owner>/<route>}
     *       （与普通登记同一 {@link #resolvePath} 口径；主插件不加前缀）；</li>
     *   <li>已以 {@code /web/plugins/} 开头：必须落在本 owner 命名空间（{@code /web/plugins/<owner>}）
     *       或主插件名下，否则拒绝（返回 null）；合法时原样作为最终 {@code path}；</li>
     *   <li>不允许站外 URL（http:// / https:// / //）。</li>
     * </ul>
     *
     * <p><b>冲突规则</b>：同一 owner 重复声明同一 path → 幂等覆盖；与其它 owner 的声明页或物理登记项
     * 同 path → 拒绝（返回 null 并 warn）。本表不参与内容伺服/缓存/权限，仅用于 /soyshttp pages 展示；
     * {@link #unregisterPlugin(String)} 与 {@link #unregisterByTag(String)} 一并清理。</p>
     *
     * @param owner       所属插件（不能为空）
     * @param route       路由路径（如 {@code /gift-shop}；可为空？否，空返回 null）
     * @param description 页面说明（可为 null）
     * @param tag         来源 tag（可为 null；供 {@link #unregisterByTag(String)} 精确卸载）
     * @return 登记成功的 {@link DeclaredPage}；参数非法/命名空间不符/路径被其它 owner 占用返回 null
     */
    public DeclaredPage declarePage(Plugin owner, String route, String description, String tag) {
        String ownerName = owner == null ? null : owner.getName();
        if (ownerName == null || ownerName.isEmpty()) return null;
        String r = route == null ? "" : route.trim();
        if (r.isEmpty()) return null;
        if (r.startsWith("http://") || r.startsWith("https://") || r.startsWith("//")) return null;
        if (!r.startsWith("/")) r = "/" + r;
        String full;
        if (r.startsWith("/web/plugins/")) {
            String base = "/web/plugins/" + ownerName;
            boolean own = r.equals(base) || r.startsWith(base + "/");
            if (!own && !ownerName.equals(hostName)) {
                log.warnT("log.web.declare-page-foreign",
                        "扩展声明页路径不属于当前插件命名空间，已拒绝: owner={0} route={1}", ownerName, r);
                return null;
            }
            full = r;
        } else {
            full = resolvePath(ownerName, r, false);
        }
        Entry physical = pages.get("GET " + full);
        if (physical != null && !ownerName.equals(physical.ownerPlugin)) {
            log.warnT("log.web.declare-page-conflict",
                    "扩展声明页路径冲突，已拒绝: {0} 已被 {1} 占用（当前声明者 {2}）",
                    full, physical.ownerPlugin, ownerName);
            return null;
        }
        DeclaredPage old = declaredPages.get(full);
        if (old != null && !ownerName.equals(old.ownerPlugin)) {
            log.warnT("log.web.declare-page-conflict",
                    "扩展声明页路径冲突，已拒绝: {0} 已被 {1} 占用（当前声明者 {2}）",
                    full, old.ownerPlugin, ownerName);
            return null;
        }
        List<String> tags = (tag == null || tag.isEmpty())
                ? Collections.<String>emptyList()
                : Collections.singletonList(tag);
        DeclaredPage dp = new DeclaredPage(ownerName, full, r, description, tags);
        declaredPages.put(full, dp);
        log.infoT("log.web.declare-page", "声明扩展页: {0} (owner={1}){2}", full, ownerName,
                (description == null || description.isEmpty()) ? "" : " —— " + description);
        return dp;
    }

    /**
     * 列出全部扩展声明页，按 path 排序。
     */
    public List<DeclaredPage> listDeclaredPages() {
        List<DeclaredPage> out = new ArrayList<>(declaredPages.values());
        out.sort((a, b) -> a.path.compareTo(b.path));
        return out;
    }

    /**
     * 列出指定 owner 的扩展声明页，按 path 排序；ownerName 为 null/空返回空列表。
     */
    public List<DeclaredPage> listDeclaredPages(String ownerName) {
        List<DeclaredPage> out = new ArrayList<>();
        if (ownerName == null || ownerName.isEmpty()) return out;
        for (DeclaredPage p : declaredPages.values()) {
            if (ownerName.equals(p.ownerPlugin)) out.add(p);
        }
        out.sort((a, b) -> a.path.compareTo(b.path));
        return out;
    }

    /**
     * 按来源 tag 卸载扩展声明页，返回卸载数量。
     */
    public int unregisterDeclaredPagesByTag(String tag) {
        if (tag == null || tag.isEmpty()) return 0;
        int n = declaredPages.size();
        declaredPages.entrySet().removeIf(e -> hasTag(e.getValue().tags, tag));
        int removed = n - declaredPages.size();
        if (removed > 0) {
            log.infoT("log.web.declare-page-unregister-tag", "按 tag 卸载扩展声明页: tag={0} 共 {1} 个", tag, removed);
        }
        return removed;
    }

    // ===== 内部 =====

    private Entry register(Plugin owner, String path, byte[] content, String contentType, boolean proxy) {
        return register(owner, path, content, contentType, proxy, false);
    }

    /**
     * 内部：登记直接内容（显式 force；force=true 强制覆盖重复路径并打印强制登记插件）。
     */
    private Entry register(Plugin owner, String path, byte[] content, String contentType, boolean proxy, boolean force) {
        return register(owner, path, RequestMethod.GET.code(), content, contentType, proxy, force, null, null);
    }

    /**
     * 内部：登记直接内容（显式 force + 界面说明 + 昵称路由）。
     */
    private Entry register(Plugin owner, String path, byte[] content, String contentType, boolean proxy, boolean force,
                           String description, List<String> nicknames) {
        return register(owner, path, RequestMethod.GET.code(), content, contentType, proxy, force, description, nicknames);
    }

    private Entry register(Plugin owner, String path, byte[] content, String contentType, boolean proxy, boolean force,
                           String description, List<String> nicknames, List<String> permissions) {
        return register(owner, path, RequestMethod.GET.code(), content, contentType, proxy, force, description, nicknames, permissions);
    }

    private Entry register(Plugin owner, String path, byte[] content, String contentType, boolean proxy, boolean force,
                           String description, List<String> nicknames, List<String> permissions, List<String> tags) {
        return register(owner, path, RequestMethod.GET.code(), content, contentType, proxy, force, description, nicknames, permissions, tags);
    }

    /**
     * 内部：登记直接内容（显式 HTTP 方法 + force + 界面说明 + 昵称路由；无注册权限）。
     * 当 {@code httpMethod} 非默认 GET 或路径含 {name} 占位符时，日志显式标注方法与是否参数化路由。
     */
    private Entry register(Plugin owner, String path, String httpMethod, byte[] content, String contentType,
                           boolean proxy, boolean force, String description, List<String> nicknames) {
        return register(owner, path, httpMethod, content, contentType, proxy, force, description, nicknames, null);
    }

    /**
     * 内部：登记直接内容（显式 HTTP 方法 + force + 界面说明 + 昵称路由 + 注册权限；无 tags）。
     */
    private Entry register(Plugin owner, String path, String httpMethod, byte[] content, String contentType,
                           boolean proxy, boolean force, String description, List<String> nicknames,
                           List<String> permissions) {
        return register(owner, path, httpMethod, content, contentType, proxy, force, description, nicknames, permissions, null);
    }

    /**
     * 内部：登记直接内容（显式 HTTP 方法 + force + 界面说明 + 昵称路由 + 注册权限 + 来源 tags）。
     * 当 {@code httpMethod} 非默认 GET 或路径含 {name} 占位符时，日志显式标注方法与是否参数化路由。
     *
     * @return 登记成功的 Entry；注册失败（重复路径且非 force）返回 null
     */
    private Entry register(Plugin owner, String path, String httpMethod, byte[] content, String contentType,
                           boolean proxy, boolean force, String description, List<String> nicknames,
                           List<String> permissions, List<String> tags) {
        if (path == null || content == null) return null;
        String method = normalizeMethod(httpMethod);
        String ownerName = owner == null ? null : owner.getName();
        String full = resolvePath(ownerName, path, proxy);
        // contentType 为空 → 置 null，服务端按 MimeTypes 请求时实时推断（支持后续 registerMimeType）
        String ct = (contentType == null || contentType.isEmpty()) ? null : contentType;
        boolean param = isParameterized(full);
        Entry entry = putEntry(method + " " + full,
                new Entry(ownerName, method, full, ct, content, null, null, null, 0, null, description, nicknames, permissions, tags), force);
        if (entry == null) return null;
        log.infoT("log.web.register-page", "登记网页: {0} {1} 插件={2}{3}{4}{5}", method, full, ownerName,
                proxy ? I18n.t("log.registry.label.proxy-no-prefix", " (代理无前缀)") : "",
                param ? I18n.t("log.web.label.parameterized", " (参数化)") : "",
                permissions == null || permissions.isEmpty() ? "" : " 权限=" + permissions);
        return entry;
    }

    private Entry registerRes(Plugin owner, String path, ClassLoader cl, String resource, String contentType, boolean proxy) {
        return registerRes(owner, path, RequestMethod.GET.code(), cl, resource, contentType, proxy, false, null, null);
    }

    /**
     * 内部：登记 jar 资源（显式 force；force=true 强制覆盖重复路径并打印强制登记插件）。
     */
    private Entry registerRes(Plugin owner, String path, ClassLoader cl, String resource, String contentType, boolean proxy, boolean force) {
        return registerRes(owner, path, RequestMethod.GET.code(), cl, resource, contentType, proxy, force, null, null);
    }

    /**
     * 内部：登记 jar 资源（显式 force + 界面说明 + 昵称路由）。
     */
    private Entry registerRes(Plugin owner, String path, ClassLoader cl, String resource, String contentType, boolean proxy, boolean force,
                              String description, List<String> nicknames) {
        return registerRes(owner, path, RequestMethod.GET.code(), cl, resource, contentType, proxy, force, description, nicknames, null);
    }

    /**
     * 内部：登记 jar 资源（显式 HTTP 方法 + force + 界面说明 + 昵称路由；无注册权限）。
     */
    private Entry registerRes(Plugin owner, String path, String httpMethod, ClassLoader cl, String resource,
                              String contentType, boolean proxy, boolean force,
                              String description, List<String> nicknames) {
        return registerRes(owner, path, httpMethod, cl, resource, contentType, proxy, force, description, nicknames, null);
    }

    /**
     * 内部：登记 jar 资源（显式 HTTP 方法 + force + 界面说明 + 昵称路由 + 注册权限；无 tags）。
     */
    private Entry registerRes(Plugin owner, String path, String httpMethod, ClassLoader cl, String resource,
                              String contentType, boolean proxy, boolean force,
                              String description, List<String> nicknames, List<String> permissions) {
        return registerRes(owner, path, httpMethod, cl, resource, contentType, proxy, force, description, nicknames, permissions, null);
    }

    /**
     * 内部：登记 jar 资源（显式 HTTP 方法 + force + 界面说明 + 昵称路由 + 注册权限 + 来源 tags）。
     *
     * @return 登记成功的 Entry；注册失败（重复路径且非 force）返回 null
     */
    private Entry registerRes(Plugin owner, String path, String httpMethod, ClassLoader cl, String resource,
                              String contentType, boolean proxy, boolean force,
                              String description, List<String> nicknames, List<String> permissions, List<String> tags) {
        if (path == null || cl == null || resource == null) return null;
        String method = normalizeMethod(httpMethod);
        String ownerName = owner == null ? null : owner.getName();
        String full = resolvePath(ownerName, path, proxy);
        String ct = (contentType == null || contentType.isEmpty()) ? null : contentType;
        boolean param = isParameterized(full);
        Entry entry = putEntry(method + " " + full,
                new Entry(ownerName, method, full, ct, null, cl, resource, null, 0, null, description, nicknames, permissions, tags), force);
        if (entry == null) return null;
        log.infoT("log.web.register-resource", "登记网页(资源): {0} {1} 插件={2}{3}{4}{5}", method, full, ownerName,
                proxy ? " (代理无前缀)" : "",
                param ? I18n.t("log.web.label.parameterized", " (参数化)") : "",
                permissions == null || permissions.isEmpty() ? "" : " 权限=" + permissions);
        return entry;
    }

    /**
     * 计算最终路径：非主插件且非代理 → 前置 /web/plugins/&lt;插件名&gt;
     */
    private String resolvePath(String ownerName, String path, boolean proxy) {
        String p = path.startsWith("/") ? path : "/" + path;
        if (!proxy && ownerName != null && !ownerName.equals(hostName)) {
            p = "/web/plugins/" + ownerName + p;
        }
        return p;
    }

    /**
     * 递归扫描磁盘目录并逐项登记为磁盘惰性资源（请求时再读文件，支持热替换）。
     */
    private Set<Entry> walkDirectory(String ownerName, String basePath, File dir, boolean proxy) {
        File[] files = dir.listFiles();
        if (files == null) return new LinkedHashSet<>();
        Set<Entry> out = new LinkedHashSet<>();
        for (File f : files) {
            if (f.isDirectory()) {
                out.addAll(walkDirectory(ownerName, joinWeb(basePath, f.getName()), f, proxy));
            } else if (f.isFile()) {
                String full = resolvePath(ownerName, joinWeb(basePath, f.getName()), proxy);
                // contentType 置 null → 服务端按扩展名实时推断（支持热替换 MimeTypes）
                // 重复路径默认阻止
                Entry e = putEntry("GET " + full, new Entry(ownerName, full, null, null, null, null, null, 0, f), false);
                if (e != null) out.add(e);
            }
        }
        log.infoT("log.web.register-disk-dir", "批量登记磁盘目录: {0} base={1} dir={2}", ownerName, basePath, dir.getAbsolutePath());
        return out;
    }

    /**
     * 拼接 web 路径片段（保证单层斜杠，根前缀 / 不产生双斜杠）。
     */
    private static String joinWeb(String a, String b) {
        String x = a.endsWith("/") ? a.substring(0, a.length() - 1) : a;
        String y = b.startsWith("/") ? b : "/" + b;
        return x + y;
    }

    /**
     * 取插件 jar 文件（用于扫描 jar 内资源目录）；取不到返回 null。
     */
    private static File pluginJar(Plugin p) {
        try {
            java.security.CodeSource cs = p.getClass().getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                java.net.URL loc = cs.getLocation();
                if ("file".equals(loc.getProtocol())) {
                    return new File(loc.toURI());
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * 读取磁盘文件为字节（登记目录用的惰性资源）。
     */
    private static byte[] readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    /**
     * 扩展声明页（SPA 路由等非物理文件页面）：由插件/扩展自行申报“可打开”的页面地址，
     * 仅用于 /soyshttp pages 等检索展示，不参与内容伺服/缓存/权限判定。
     */
    public static final class DeclaredPage {
        public final String ownerPlugin;
        /** 最终可打开的完整 URL 路径（规范化，如 /web/plugins/SOYSGiftLoft/gift-shop）。 */
        public final String path;
        /** 声明时的路由原文（如 /gift-shop）。 */
        public final String route;
        public final String description;
        /** 来源标记（如 expansion:SOYSGiftLoft）：按 tag 卸载时使用。 */
        public final List<String> tags;

        DeclaredPage(String ownerPlugin, String path, String route, String description, List<String> tags) {
            this.ownerPlugin = ownerPlugin;
            this.path = path;
            this.route = route;
            this.description = description;
            this.tags = tags == null ? Collections.<String>emptyList() : tags;
        }

        /** 种类标签（i18n）：声明页 */
        public String kindLabel() {
            return I18n.t("web.entry.kind-declared", "声明页");
        }
    }

    /**
     * 登记项：保存来源与元数据，按需解析字节内容；redirectTo 非空时表示跳转。
     */
    public static class Entry {
        public final String ownerPlugin;
        /**
         * HTTP 方法（大写：GET/POST/PUT/DELETE/PATCH 等；默认 GET）。
         */
        public final String httpMethod;
        public final String path;
        public final String contentType;
        public final String redirectTo;    // 非空 = 跳转目标（Location）
        public final int redirectCode;     // 302 / 301 ...
        private final byte[] content;       // 直接内容（优先）
        private final ClassLoader resCl;     // 资源类加载器（按需读 jar 内资源）
        private final String resource;
        private final File diskFile;         // 磁盘文件（登记目录用，惰性读取，支持热替换）
        /**
         * 界面说明：/soyshttp pages 展示时若存在自动拼接 “ —— ”+description。
         */
        public final String description;
        /**
         * 昵称路由（别名 URL 路径，如 "/主页"）：访问昵称同样命中本登记项内容。
         */
        public final List<String> nicknames;
        /**
         * 访问所需权限（注册时声明，AND 语义；null=未声明）。
         * 判定优先级：pages.yml 单页内联 &gt; 本注册权限 &gt; pages.yml 全局。
         */
        public final List<String> permissions;
        /**
         * 来源标记（如 pages.yml 注册的页面标记 &quot;pages.yml&quot;）：用于 reload 时按 tag 定向卸载
         * （{@link #unregisterByTag(String)}）。null=未标记。
         */
        public final List<String> tags;

        /**
         * 磁盘文件（null=非磁盘来源）；供内容缓存做热替换失效（lastModified）与大文件加载器判定。
         */
        public File getDiskFile() {
            return diskFile;
        }

        Entry(String ownerPlugin, String path, String contentType, byte[] content,
              ClassLoader resCl, String resource, String redirectTo, int redirectCode, File diskFile) {
            this(ownerPlugin, RequestMethod.GET.code(), path, contentType, content, resCl, resource, redirectTo, redirectCode, diskFile, null, null);
        }

        Entry(String ownerPlugin, String path, String contentType, byte[] content,
              ClassLoader resCl, String resource, String redirectTo, int redirectCode, File diskFile,
              String description, List<String> nicknames) {
            this(ownerPlugin, RequestMethod.GET.code(), path, contentType, content, resCl, resource, redirectTo, redirectCode, diskFile, description, nicknames, null);
        }

        Entry(String ownerPlugin, String path, String contentType, byte[] content,
              ClassLoader resCl, String resource, String redirectTo, int redirectCode, File diskFile,
              String description, List<String> nicknames, List<String> permissions) {
            this(ownerPlugin, RequestMethod.GET.code(), path, contentType, content, resCl, resource, redirectTo, redirectCode,
                    diskFile, description, nicknames, permissions, null);
        }

        Entry(String ownerPlugin, String path, String contentType, byte[] content,
              ClassLoader resCl, String resource, String redirectTo, int redirectCode, File diskFile,
              String description, List<String> nicknames, List<String> permissions, List<String> tags) {
            this(ownerPlugin, RequestMethod.GET.code(), path, contentType, content, resCl, resource, redirectTo, redirectCode,
                    diskFile, description, nicknames, permissions, tags);
        }

        /**
         * 全参数构造器（带显式 HTTP 方法；无注册权限）。
         */
        Entry(String ownerPlugin, String httpMethod, String path, String contentType, byte[] content,
              ClassLoader resCl, String resource, String redirectTo, int redirectCode, File diskFile,
              String description, List<String> nicknames) {
            this(ownerPlugin, httpMethod, path, contentType, content, resCl, resource, redirectTo, redirectCode,
                    diskFile, description, nicknames, null);
        }

        /**
         * 全参数构造器（带显式 HTTP 方法 + 注册权限）。
         *
         * @param httpMethod HTTP 方法（GET/POST/PUT/DELETE/PATCH 等；null/空 → GET）
         * @param permissions 访问所需权限（null/空=未声明）
         */
        Entry(String ownerPlugin, String httpMethod, String path, String contentType, byte[] content,
              ClassLoader resCl, String resource, String redirectTo, int redirectCode, File diskFile,
              String description, List<String> nicknames, List<String> permissions) {
            this(ownerPlugin, httpMethod, path, contentType, content, resCl, resource, redirectTo, redirectCode,
                    diskFile, description, nicknames, permissions, null);
        }

        Entry(String ownerPlugin, String httpMethod, String path, String contentType, byte[] content,
              ClassLoader resCl, String resource, String redirectTo, int redirectCode, File diskFile,
              String description, List<String> nicknames, List<String> permissions, List<String> tags) {
            this.ownerPlugin = ownerPlugin;
            this.httpMethod = (httpMethod == null || httpMethod.trim().isEmpty())
                    ? RequestMethod.GET.code() : httpMethod.trim().toUpperCase();
            this.path = path;
            this.contentType = contentType;
            this.content = content;
            this.resCl = resCl;
            this.resource = resource;
            this.redirectTo = redirectTo;
            this.redirectCode = redirectCode;
            this.diskFile = diskFile;
            this.description = description;
            this.nicknames = (nicknames == null || nicknames.isEmpty()) ? null : new ArrayList<>(nicknames);
            this.permissions = (permissions == null || permissions.isEmpty()) ? null : new ArrayList<>(permissions);
            this.tags = (tags == null || tags.isEmpty()) ? new ArrayList<>() : new ArrayList<>(tags);
        }

        /**
         * 是否为“内存直存内容”登记项（content 非空）：
         * 内容本就驻留内存，且可在运行期被重新登记整体替换；服务端据此绕过 Web 内容缓存直接取字节。
         */
        public boolean hasInlineContent() {
            return content != null;
        }

        public byte[] resolveBytes() {
            if (content != null) return content;
            if (diskFile != null) {
                try {
                    return readFile(diskFile);
                } catch (Exception ignored) {
                }
            }
            if (resCl != null && resource != null) {
                // ClassLoader.getResourceAsStream 不接受前导 '/'（Spigot PluginClassLoader 会解析失败），须剥掉
                String res = resource.startsWith("/") ? resource.substring(1) : resource;
                try (InputStream in = resCl.getResourceAsStream(res)) {
                    if (in != null) return toBytes(in);
                } catch (Exception ignored) {
                }
            }
            return new byte[0];
        }

        /**
         * 生效的 Content-Type：显式指定则原样返回；否则<b>请求时</b>按当前 {@link MimeTypes} 实时推断
         * （这样第三方插件先 registerDirectory 再 registerMimeType 也能让新扩展名立即生效）。
         */
        public String effectiveContentType() {
            if (contentType != null && !contentType.isEmpty()) return contentType;
            return MimeTypes.forPath(path);
        }

        /**
         * 是否为跳转入口（302/301 等）。
         */
        public boolean isRedirect() {
            return redirectTo != null;
        }

        /**
         * 是否为可在浏览器直接打开的 HTML 页（.html 后缀或 text/html 类型或站点首页 /）。
         */
        public boolean isHtmlPage() {
            if (path.equals("/") || MimeTypes.isHtmlPath(path)) return true;
            return MimeTypes.isHtmlType(effectiveContentType());
        }

        /**
         * 是否归类为“可打开界面”：HTML 页或跳转入口（点击即可到达某 UI）。脚本/图片/字体等纯资源返回 false。
         */
        public boolean isNavigable() {
            return isRedirect() || isHtmlPage();
        }

        /**
         * 简要种类标签：用于 /soyshttp pages 展示（页 / 资源 / 跳转→目标，i18n）。
         */
        public String kindLabel() {
            if (isRedirect()) return I18n.t("web.entry.kind-redirect", "跳转→") + redirectTo;
            if (isHtmlPage()) return I18n.t("web.entry.kind-page", "页");
            return I18n.t("web.entry.kind-resource", "资源");
        }
    }

    /**
     * 触发 web 资源访问监听（资源解析命中后、响应构造前调用；copy 快照，监听器修改不影响注册内容）。
     * <p>细分：onResource 恒触发；.html 命中追加 onHtml；.js 命中追加 onJs；
     * 任一监听器置 result.handled 后短路，不再触发后续监听器。</p>
     *
     * @param method    HTTP 方法（大写）
     * @param cleanPath 去 query 的请求路径
     * @param query     原始 query 串（无 ?；可为 null）
     * @param headers   请求头
     * @param accessed  本次请求已访问的资源快照列表（请求级累积；正常 1 项）
     * @return 触发后的访问上下文（含可写 result）；无监听器返回 null
     */
    public WebResourceAccess fireResourceAccess(String method, String cleanPath, String query,
                                                Map<String, String> headers, List<ResourceAccess> accessed) {
        ResourceAccess current = accessed == null || accessed.isEmpty() ? null : accessed.get(accessed.size() - 1);
        WebResourceAccess acc = new WebResourceAccess(method, headers, cleanPath, query,
                accessed == null ? Collections.<ResourceAccess>emptyList()
                        : Collections.unmodifiableList(new ArrayList<>(accessed)),
                current, new ResourceAccessResult());
        // web 资源访问事件（加载前）：每资源仅发射一次（不拆 Html/Js 子事件，降低事件分发开销）；
        // 细分判断由监听器通过事件 isHtml()/isJs() 自行过滤
        Bukkit.getPluginManager().callEvent(new WebResourcesEvent.WebResourcesAccessEvent(acc));
        return acc;
    }
    private static byte[] toBytes(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        return out.toByteArray();
    }
}
