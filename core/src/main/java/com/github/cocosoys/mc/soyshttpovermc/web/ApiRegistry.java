package com.github.cocosoys.mc.soyshttpovermc.web;

import com.github.cocosoys.mc.soyshttpovermc.annotations.GetMapping;
import com.github.cocosoys.mc.soyshttpovermc.annotations.PermissionService;
import com.github.cocosoys.mc.soyshttpovermc.api.event.ApiEvent;
import com.github.cocosoys.mc.soyshttpovermc.enums.RequestMethod;
import com.github.cocosoys.mc.soyshttpovermc.i18n.I18n;
import com.github.cocosoys.mc.soyshttpovermc.util.AjaxResult;
import com.github.cocosoys.mc.soyshttpovermc.util.ApiResponse;
import com.github.cocosoys.mc.soyshttpovermc.util.JsonReader;
import com.github.cocosoys.mc.soyshttpovermc.annotations.Deprecated;
import com.github.cocosoys.mc.soyshttpovermc.annotations.Hidden;
import com.github.cocosoys.mc.soyshttpovermc.annotations.RateLimiter;
import com.github.cocosoys.mc.soyshttpovermc.annotations.RepeatSubmit;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.AnonymousProbe;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.CredentialPresentation;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.util.AuthUtils;
import lombok.CustomLog;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.plugin.Plugin;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 注解式 API 注册表与分发器（仿 Spring MVC / RuoYi）：
 * 开发者把带 {@link com.github.cocosoys.mc.soyshttpovermc.annotations.GetMapping} 等映射注解的处理器实例注册进来，网关即按 path+method 反射分发。
 *
 * <pre>
 *   public class MyApi {
 *       &#64;ApiName("打招呼")
 *       &#64;ApiPermission("demo:hello")
 *       &#64;GetMapping("/hello")
 *       public AjaxResult hello(&#64;RequestParam(name = "name", required = false) String name) {
 *           return AjaxResult.success("hello " + name);
 *       }
 *   }
 *   HttpOverMcPlugin.getInstance().getApiRegistry().register(new MyApi());
 * </pre>
 *
 * <h3>插件归属与生命周期（自动）</h3>
 * 注册时网关会<b>自动标记注册该 API 的插件名</b>（按处理器实例的 ClassLoader 归属，无需调用方手动传入）。
 * 监听 {@link ApiEvent.ApiRegisteredEvent} 可获取本批端点清单（方法 / 路径 / 端点名 / 权限 / 处理器类 / 所属插件）。
 * 插件卸载时（{@code PluginDisableEvent}）网关会<b>自动卸载其名下全部 API</b>并触发
 * {@link ApiEvent.ApiUnregisteredEvent}；亦可调用 {@link #unregister(Object)} / {@link #unregisterPlugin(String)} 显式卸载。
 *
 * <h3>路由约定</h3>
 * <ul>
 *   <li>映射注解：{@link com.github.cocosoys.mc.soyshttpovermc.annotations.GetMapping} / {@link com.github.cocosoys.mc.soyshttpovermc.annotations.PostMapping} / {@link com.github.cocosoys.mc.soyshttpovermc.annotations.PutMapping} /
 *       {@link com.github.cocosoys.mc.soyshttpovermc.annotations.DeleteMapping} / {@link com.github.cocosoys.mc.soyshttpovermc.annotations.PatchMapping} / {@link com.github.cocosoys.mc.soyshttpovermc.annotations.RequestMapping}(method 可多值/空=任意方法)；</li>
 *   <li><b>全局前缀</b>：注解式 API 始终挂载在网关配置的 {@code api-prefix}（默认 /api）之下，
 *       注解内无需写前缀、已写前缀不重复；无论 auth 是否启用，地址恒定（如 /api/ping），
 *       避免「未开启 auth 时 API 地址变化」的问题。该前缀由网关自动添加；</li>
 *   <li><b>类级前缀</b>：在控制器类上写 {@code @RequestMapping("/admin")}，其下所有方法自动获得
 *       {@code /admin} 段（位于全局前缀之后），无需每个方法重复写。最终路径 = 全局前缀 + 类前缀 + 方法路径
 *       （如 /api/admin/users）。仅取类级注解的 value/path，不约束 HTTP 方法（方法由方法级注解决定）；</li>
 *   <li><b>插件命名空间</b>：非主插件（SOYSHTTPOverMC 本体以外）注册时自动补充 {@code /plugins/&lt;插件名&gt;}
 *       前缀（位于全局前缀之后、类/方法路径之前），例如插件 Foo 的 {@code /users} 实际地址为
 *       {@code /api/plugins/Foo/users}；主插件自身不加此前缀。调用 {@link #registerProxy(Object)} 可强制以
 *       主插件代理注册（不加 /plugins 前缀，路径同主插件直接注册），ownerPlugin 仍标记为真实插件以便卸载；</li>
 *   <li>方法返回 {@link AjaxResult} 原样序列化；返回其他对象自动包 {@link AjaxResult#success(Object)}；</li>
 *   <li>{@link com.github.cocosoys.mc.soyshttpovermc.annotations.ApiPermission} 由 {@link com.github.cocosoys.mc.soyshttpovermc.annotations.PermissionService} 判定，未注册服务时注解不阻断；</li>
 *   <li>参数支持 {@link com.github.cocosoys.mc.soyshttpovermc.annotations.RequestParam}（query 绑定 + 类型转换）与 {@link com.github.cocosoys.mc.soyshttpovermc.annotations.RequestBody}（String body）。</li>
 *   <li><b>路径参数</b>：路径可含 {@code {name}} 模板段（如 {@code /system/user/{id}}），方法参数用
 *       {@link com.github.cocosoys.mc.soyshttpovermc.annotations.PathVariable}(name = "id") 绑定并自动类型转换；匹配按段比对，多个模板同时命中时静态段多者优先（Spring specificity）。</li>
 * </ul>
 */
@CustomLog
public class ApiRegistry implements AnonymousProbe {


    /**
     * 宿主插件（SOYSHTTPOverMC 本体）：注册时若无法归属到其它插件则归为本插件
     */
    private final Plugin hostPlugin;
    private final Map<String, EndpointMeta> routes = new ConcurrentHashMap<>();
    private final Map<String, EndpointMeta> parameterizedRoutes = new ConcurrentHashMap<>();
    /**
     * 端点级限流状态（@RateLimiter）：key → 窗口（起始毫秒 + 计数）；惰性过期 + 阈值触发清理。
     */
    private final ConcurrentHashMap<String, RateWindow> rateBuckets = new ConcurrentHashMap<>();
    /**
     * 防重复提交状态（@RepeatSubmit）：key → 上次提交时间；惰性过期 + 阈值触发清理。
     */
    private final ConcurrentHashMap<String, Long> repeatMarks = new ConcurrentHashMap<>();
    private volatile PermissionService permissionService;
    /**
     * 凭证 → 玩家名 解析器（由宿主注入 SessionTokenIssuer::subjectOf），供 ApiEvent.ApiAccessEvent 携带玩家信息。
     */
    private volatile Function<CredentialPresentation, String> playerResolver;
    /**
     * 离线 cookie 自动升级器（由宿主注入 AuthLoginBridge::upgradeHeadersIfOnline）：输入请求凭证，
     * 若为离线令牌且玩家已在线则换发在线令牌并返回待附加响应头（Set-Cookie + X-Soys-New-Token），
     * 否则返回 null。升级结果随当前响应下发给浏览器，避免玩家进游戏后回网页还需二次登录。
     */
    private volatile Function<CredentialPresentation, Map<String, String>> tokenUpgrader;
    /**
     * 本次请求待附加响应头（ThreadLocal：worker 线程并发安全；dispatch 后由 WebFrontendHandler drain）。
     */
    private final ThreadLocal<Map<String, String>> pendingHeaders = new ThreadLocal<Map<String, String>>() {
        @Override
        protected Map<String, String> initialValue() {
            return new HashMap<>();
        }
    };
    /**
     * 全局路径前缀（网关配置 api-prefix，默认 /api；始终生效，与 auth 是否启用解耦）
     */
    private volatile String pathPrefix = "/api";

    public ApiRegistry(Plugin hostPlugin) {
        this.hostPlugin = hostPlugin;
    }

    /**
     * 注册 PermissionService（登录插件接入点）：非空后 @ApiPermission 生效。
     */
    public void setPermissionService(com.github.cocosoys.mc.soyshttpovermc.annotations.PermissionService permissionService) {
        this.permissionService = permissionService;
    }

    public com.github.cocosoys.mc.soyshttpovermc.annotations.PermissionService getPermissionService() {
        return permissionService;
    }

    /**
     * 注入凭证 → 玩家名解析器（令牌/凭证 → 玩家），供 {@link ApiEvent.ApiAccessEvent} 事件携带
     * playerName/player（离线 player=null）。宿主注入 {@code PlayerPermissionService::subjectOf}。
     */
    public void setPlayerResolver(Function<CredentialPresentation, String> resolver) {
        this.playerResolver = resolver;
    }

    public Function<CredentialPresentation, String> getPlayerResolver() {
        return playerResolver;
    }

    /**
     * 注入离线 cookie 自动升级器（凭证 → 待附加响应头；宿主注入 {@code AuthLoginBridge::upgradeHeadersIfOnline}）。
     * 玩家先用离线 cookie 登录网页、之后进游戏登录时，任意 API 请求响应会自动附带
     * {@code Set-Cookie}（新在线令牌）+ {@code X-Soys-New-Token}，浏览器无需再输入密码。
     */
    public void setTokenUpgrader(Function<CredentialPresentation, Map<String, String>> upgrader) {
        this.tokenUpgrader = upgrader;
    }

    /**
     * 取出并清空本次请求待附加的响应头（升级 Set-Cookie 等）；无则空 map。
     */
    public Map<String, String> drainResponseHeaders() {
        Map<String, String> m = pendingHeaders.get();
        pendingHeaders.remove();
        return m == null ? java.util.Collections.<String, String>emptyMap() : m;
    }

    /**
     * 设置全局路径前缀（如 "/api"）：后续 register 的 API 自动拼接该前缀。
     * 由插件在启动时从 gateway/config.yml 读取（始终生效，与 auth 启用与否无关）。
     */
    public void setPathPrefix(String prefix) {
        this.pathPrefix = prefix == null ? "" : prefix.trim();
    }

    public String getPathPrefix() {
        return pathPrefix;
    }

    /**
     * 注册一个带映射注解的处理器实例（自动标记其所属插件 = 处理器实例的 ClassLoader 归属插件）。
     * 非主插件注册时自动补充 {@code /plugins/<插件名>} 命名空间前缀（如 /api/plugins/Foo/users）。
     * <b>重复路由默认阻止</b>（force=true 强制覆盖并打印强制注册的插件）。
     */
    public void register(Object instance) {
        register(pluginOfInstance(instance), instance, false, false);
    }

    /**
     * 注册一个带映射注解的处理器实例，并显式指定所属插件（用于跨插件代理注册等场景）。
     * 非主插件且非强制代理时自动补充 {@code /plugins/<插件名>} 前缀。
     */
    public void register(Plugin owner, Object instance) {
        register(owner, instance, false, false);
    }

    /**
     * 注册（force=true 强制覆盖重复路由并打印强制注册的插件与原插件）。
     */
    public void register(Object instance, boolean force) {
        register(pluginOfInstance(instance), instance, false, force);
    }

    /**
     * 注册（显式 owner；force=true 强制覆盖重复路由）。
     */
    public void register(Plugin owner, Object instance, boolean force) {
        register(owner, instance, false, force);
    }

    /**
     * 强制以主插件（SOYSHTTPOverMC）代理注册：不加 {@code /plugins/<插件名>} 前缀，
     * 路由路径同主插件直接注册（如 /api/users）。ownerPlugin 仍标记为真实插件，
     * 故该插件被禁用时其代理注册的 API 仍会被一并卸载。
     */
    public void registerProxy(Object instance) {
        register(pluginOfInstance(instance), instance, true, false);
    }

    /**
     * 强制代理注册并显式指定所属插件（见 {@link #registerProxy(Object)}）。
     */
    public void registerProxy(Plugin owner, Object instance) {
        register(owner, instance, true, false);
    }

    /**
     * 强制代理注册（force=true 强制覆盖重复路由并打印强制注册的插件）。
     */
    public void registerProxy(Object instance, boolean force) {
        register(pluginOfInstance(instance), instance, true, force);
    }

    /**
     * 强制代理注册（显式 owner；force=true 强制覆盖重复路由）。
     */
    public void registerProxy(Plugin owner, Object instance, boolean force) {
        register(owner, instance, true, force);
    }

    /**
     * 注册核心实现。
     *
     * @param proxy true=强制以主插件代理（无 /plugins 前缀）；false=非主插件自动加 /plugins/&lt;插件名&gt;。
     * @param force true=强制覆盖重复路由（打印强制注册的插件与原插件）；false=重复路由默认阻止。
     */
    private void register(Plugin owner, Object instance, boolean proxy, boolean force) {
        if (instance == null) return;
        Class<?> cls = instance.getClass();
        String ownerName = owner == null ? null : owner.getName();
        if (ownerName == null) ownerName = pluginNameOfInstance(instance);
        String clsName = classApiName(cls);
        String clsPermission = classApiPermission(cls);
        // 类级 @RequestMapping 路径前缀（位于全局 api-prefix 之后），为该类下所有方法统一加前缀
        String classPrefix = classMappingPrefix(cls);
        // 插件命名空间前缀：非主插件且非强制代理 → /plugins/<插件名>
        String pluginsPrefix = "";
        if (!proxy && ownerName != null && !ownerName.equals(hostPlugin.getName())) {
            pluginsPrefix = "/plugins/" + ownerName;
        }
        int n = 0;
        List<ApiInfo> registered = new ArrayList<>();
        for (Method m : cls.getDeclaredMethods()) {
            List<String[]> plans = resolveMapping(m); // [method|*, path]
            if (plans.isEmpty()) continue;
            m.setAccessible(true);
            String apiName = firstNonEmpty(m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiName.class) == null ? null : m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiName.class).value(), clsName);
            String permission = firstNonEmpty(m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiPermission.class) == null ? null : m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiPermission.class).value(), clsPermission);
            List<ParamBinding> params = analyzeParams(m);
            for (String[] plan : plans) {
                String method = plan[0];
                // 路径 = 全局前缀 + 插件前缀 + 类级前缀 + 方法路径
                // 例：api-prefix=/api + /plugins/Foo + /admin + /users → /api/plugins/Foo/admin/users
                String subPath = joinPath(classPrefix, plan[1]);
                String path = subPath;
                if (!pluginsPrefix.isEmpty()) path = pluginsPrefix + path;
                path = applyPrefix(path);
                String key = method + " " + path;
                boolean param = isParameterized(path);
                Map<String, EndpointMeta> table = param ? parameterizedRoutes : routes;
                RateLimiter rl = m.getAnnotation(RateLimiter.class);
                if (rl == null) rl = instance.getClass().getAnnotation(RateLimiter.class);
                RepeatSubmit rss = m.getAnnotation(RepeatSubmit.class);
                if (rss == null) rss = instance.getClass().getAnnotation(RepeatSubmit.class);
                boolean hidden = m.getAnnotation(Hidden.class) != null
                        || instance.getClass().getAnnotation(Hidden.class) != null;
                Deprecated dep = m.getAnnotation(Deprecated.class);
                if (dep == null) dep = instance.getClass().getAnnotation(Deprecated.class);
                EndpointMeta meta = new EndpointMeta(instance, m, apiName, permission, params, path, method, ownerName, cls.getName(),
                        rl, rss, hidden, dep);
                EndpointMeta old = table.get(key);
                if (old != null && !force) {
                    log.warnT("log.registry.duplicate-register",
                            "拒绝重复注册 API: {0}（已由插件 {1} 的 {2} 注册；如需覆盖请用强制注册 force=true）",
                            key, old.ownerPlugin, old.handlerClass);
                    continue;
                }
                table.put(key, meta);
                if (old != null) {
                    log.infoT("log.registry.force-override",
                            "插件 {0} 强制注册覆盖 API: {1}（原注册插件 {2}，原处理器 {3}）",
                            ownerName, key, old.ownerPlugin, old.handlerClass);
                }
                n++;
                registered.add(new ApiInfo(method, path, apiName, permission, cls.getName(), ownerName));
                log.infoT("log.registry.register",
                        "注册 API: {0} 名称={1} 插件={2}{3}{4}", key, apiName, ownerName,
                        proxy ? I18n.t("log.registry.label.proxy-no-prefix", " (代理无前缀)") : "",
                        permission.isEmpty() ? "" : I18n.t("log.registry.label.permission", " 权限={0}", permission));
            }
        }
        if (n == 0) {
            log.warnT("log.registry.no-mapping", "register({0}) 未发现映射注解方法（@GetMapping 等）", cls.getName());
            return;
        }
        // 发射注册事件（同步事件，确保在主线程触发；监听器异常不影响注册）
        fireApiEvent(new ApiEvent.ApiRegisteredEvent(ownerName, registered));
    }

    /**
     * 卸载某处理器实例注册的全部端点（插件可显式调用；亦会在 PluginDisable 时自动调用）。
     */
    public List<ApiInfo> unregister(Object instance) {
        List<ApiInfo> removed = new ArrayList<>();
        if (instance == null) return removed;
        Iterator<Map.Entry<String, EndpointMeta>> it = routes.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, EndpointMeta> en = it.next();
            EndpointMeta m = en.getValue();
            if (m.instance == instance) {
                removed.add(toInfo(m));
                it.remove();
            }
        }
        Iterator<Map.Entry<String, EndpointMeta>> pit = parameterizedRoutes.entrySet().iterator();
        while (pit.hasNext()) {
            Map.Entry<String, EndpointMeta> en = pit.next();
            EndpointMeta m = en.getValue();
            if (m.instance == instance) {
                removed.add(toInfo(m));
                pit.remove();
            }
        }
        if (!removed.isEmpty()) {
            log.infoT("log.registry.unregister-instance", "卸载 API（实例 {0}）：共 {1} 个", instance.getClass().getName(), removed.size());
            fireApiEvent(new ApiEvent.ApiUnregisteredEvent(removed.get(0).getOwnerPlugin(), removed));
        }
        return removed;
    }

    /**
     * 卸载指定插件名注册的全部 API（监听 PluginDisableEvent 时调用）。
     */
    public List<ApiInfo> unregisterPlugin(String pluginName) {
        List<ApiInfo> removed = new ArrayList<>();
        if (pluginName == null || pluginName.isEmpty()) return removed;
        Iterator<Map.Entry<String, EndpointMeta>> it = routes.entrySet().iterator();
        while (it.hasNext()) {
            EndpointMeta m = it.next().getValue();
            if (pluginName.equals(m.ownerPlugin)) {
                removed.add(toInfo(m));
                it.remove();
            }
        }
        Iterator<Map.Entry<String, EndpointMeta>> pit = parameterizedRoutes.entrySet().iterator();
        while (pit.hasNext()) {
            EndpointMeta m = pit.next().getValue();
            if (pluginName.equals(m.ownerPlugin)) {
                removed.add(toInfo(m));
                pit.remove();
            }
        }
        if (!removed.isEmpty()) {
            log.infoT("log.registry.unregister-plugin", "卸载 API（插件 {0}）：共 {1} 个", pluginName, removed.size());
            fireApiEvent(new ApiEvent.ApiUnregisteredEvent(pluginName, removed));
        }
        return removed;
    }

    /**
     * 分发一次请求。命中路由则执行处理器并返回结果对象（通常为 AjaxResult）；
     * 未命中返回 null（调用方继续走内置/静态资源路由）。
     */
    public Object dispatch(String httpMethod, String rawPath, Map<String, String> headers, byte[] body) {
        String path = stripQuery(rawPath);
        String method = httpMethod == null ? "" : httpMethod.toUpperCase();
        pendingHeaders.get().clear(); // 每次请求清空待附加响应头（防跨请求残留）
        EndpointMeta meta = routes.get(method + " " + path);
        if (meta == null) meta = routes.get(RequestMethod.ANY.code() + " " + path); // @RequestMapping 不限定方法
        Map<String, String> pathVariables = null;
        if (meta == null) {
            ResolvedMatch pm = matchParameterized(method, path);
            if (pm == null) pm = matchParameterized(RequestMethod.ANY.code(), path);
            if (pm != null) {
                meta = pm.meta;
                pathVariables = pm.vars;
            }
        }
        if (meta == null) return null;

        // 统一解析请求凭证（权限判定 / 参数注入 / 访问事件 / 完成事件共用，避免重复解析）
        CredentialPresentation credential = AuthUtils.extractPresentation(headers, "X-API-Key",
                true, true, true, true);
        // 请求上下文（IP/玩家/凭证）：供参数注入（ApiRequestContext）与访问事件共用
        Function<CredentialPresentation, String> resolver = playerResolver;
        String playerName = resolver == null ? null : resolver.apply(credential);
        Player player = playerName == null ? null : Bukkit.getPlayerExact(playerName);
        String clientIp = headers == null ? null : headers.get(ApiRequestContext.HEADER_REMOTE_IP);
        boolean authenticated = credential != null && credential.hasAnyCredential();
        // 群组服跨服关联：从内部头取来源服名与链路追踪 ID（独立服请求无此头则 null）
        String sourceServer = headers == null ? null : headers.get("X-Soys-Source-Server");
        String traceId = headers == null ? null : headers.get("X-Soys-Trace-Id");
        ApiRequestContext requestContext = new ApiRequestContext(hostPlugin, method, meta.path, clientIp,
                headers, credential, playerName, player, authenticated, sourceServer, traceId);
        // 绑定当前请求上下文到本线程：同线程 handler/service（如附属插件的操作日志）经
        // ApiRequestContext.current() 免签名改动读取请求原信息（方法/路径/IP）；同线程下一请求派发自然覆盖。
        ApiRequestContext.bind(requestContext);

        // 请求参数（query 解析：@RequestParam 来源；访问/完成事件共用）
        Map<String, String> query = parseQuery(rawPath);

        // API 请求处理完成事件统一出口：所有命中路由的返回均经此触发（含被拒/异常/成功）
        final EndpointMeta fmeta = meta;
        final Map<String, String> fquery = query;
        java.util.function.Function<Object, Object> finish = result -> {
            int status = 200;
            String reason = "OK";
            Object responseBody = result;
            if (result instanceof ApiResponse) {
                ApiResponse ar = (ApiResponse) result;
                status = ar.statusCode();
                if (ar.body() != null) {
                    responseBody = ar.body();
                    reason = ar.body().getMsg();
                }
            } else if (result instanceof AjaxResult) {
                AjaxResult aj = (AjaxResult) result;
                status = aj.getCode();
                reason = aj.getMsg();
            }
            try {
                fireApiEvent(ApiEvent.ApiAccessCompletedEvent.forMethod(method, rawPath, fmeta.apiName, fmeta.permission,
                        fmeta.ownerPlugin, authenticated, playerName,
                        playerName != null && player == null, credential,
                        status, reason, fquery, responseBody, body, headers));
            } catch (Throwable ignored) {
            }
            return result;
        };

        // 默认拒绝：auth 框架已启用（PermissionService 注册）时，既无 @ApiPermission 又无 @ApiPublic 的端点
        // 默认拒绝（安全优先）；未注册 PermissionService 时不强制（兼容关闭注解鉴权的旧部署）。
        if (permissionService != null && meta.permission.isEmpty() && !isPublicEndpoint(meta)) {
            return finish.apply(AjaxResult.errorT(403, "ajax.registry.default-denied", "默认拒绝：端点未声明公开(@ApiPublic)或权限(@ApiPermission)"));
        }


        // 权限判定（未注册 PermissionService 时注解不阻断；@Anonymous 端点跳过权限，匿名优先）
        PermissionService ps = permissionService;
        if (ps != null && !meta.permission.isEmpty() && !isAnonymousEndpoint(meta)) {
            try {
                if (!ps.hasPermission(credential, meta.permission)) {
                    return finish.apply(AjaxResult.forbiddenT("ajax.registry.no-permission", "无权限访问: {0}（需要 {1}）", meta.apiName, meta.permission));
                }
            } catch (Exception e) {
                log.warnT(e, "log.registry.permission-service-error", "PermissionService 异常，按拒绝处理: {0}", e);
                return finish.apply(AjaxResult.forbiddenT("ajax.registry.permission-service-error", "权限服务异常"));
            }
        }


        // 端点级限流（@RateLimiter）：按 IP/玩家在时间窗口内计数，超限 429；本地回环（无 IP 无玩家）不限制
        if (meta.rateLimit != null) {
            String rk = limitKey(meta.rateLimit, clientIp, playerName);
            if (rk != null && !allowRateLimit(meta.rateLimit, rk)) {
                return finish.apply(AjaxResult.errorT(429, "ajax.registry.rate-limited", "请求过于频繁，请稍后再试"));
            }
        }

        // 防重复提交（@RepeatSubmit）：写方法同一请求键（IP+玩家+body 哈希）在间隔内重复 → 409
        if (meta.repeatSubmit != null) {
            String bk = method + " " + meta.path + "|" + (clientIp == null ? "?" : clientIp)
                    + "|" + (playerName == null ? "?" : playerName)
                    + "|" + (body == null ? 0 : java.util.Arrays.hashCode(body));
            if (!allowRepeatSubmit(meta.repeatSubmit, method, bk)) {
                return finish.apply(AjaxResult.errorT(409, "ajax.registry.repeat-submit", "请勿重复提交，请稍后再试"));
            }
        }

        // 参数绑定 + 调用
        Object[] args = new Object[meta.params.size()];
        for (int i = 0; i < meta.params.size(); i++) {
            ParamBinding pb = meta.params.get(i);
            if (pb.injectContext) {
                // 请求上下文注入：handler 参数类型 = ApiRequestContext 时自动注入
                // （含客户端 IP / 玩家名 / 玩家实体 / 凭证 / 请求头等，无需自行解析）
                args[i] = requestContext;
                continue;
            }
            if (pb.injectCredential) {
                // 凭证注入：解析当前请求携带的凭证（X-API-Key / Bearer / Basic / Cookie），
                // 供 /api/auth/me、/api/auth/logout 等"当前登录者"端点直接使用
                args[i] = credential;
                continue;
            }
            if (pb.requestBody) {
                String text = body == null ? "" : new String(body, java.nio.charset.StandardCharsets.UTF_8);
                if (pb.type == String.class) {
                    args[i] = text;
                } else {
                    // 实体参数：JSON -> POJO 绑定（JsonReader 零依赖反序列化），失败返回 400
                    try {
                        args[i] = JsonReader.fromJson(text, pb.type);
                    } catch (Exception e) {
                        return finish.apply(AjaxResult.errorT(400, "ajax.registry.invalid-body", "请求体 JSON 解析失败: {0}", e.getMessage()));
                    }
                }
                continue;
            }
            String value;
            if (pb.pathVariable) {
                value = pathVariables == null ? null : pathVariables.get(pb.name);
                if (value == null && pb.required) {
                    return finish.apply(AjaxResult.errorT(400, "ajax.registry.missing-path-variable", "缺少路径参数: {0}", pb.name));
                }
                if (value == null) value = pb.defaultValue;
            } else {
                value = query.get(pb.name);
                if (value == null) {
                    if (pb.required) {
                        return finish.apply(AjaxResult.errorT(400, "ajax.registry.missing-required-param", "缺少必填参数: {0}", pb.name));
                    }
                    if (pb.defaultSet) {
                        value = pb.defaultValue;
                    } else {
                        // 未显式提供默认值：引用类型传 null，基本类型传类型默认值（convert 内兜底）
                        args[i] = convert(pb.type, null);
                        continue;
                    }
                }
            }
            try {
                args[i] = convert(pb.type, value);
            } catch (Exception e) {
                return finish.apply(AjaxResult.errorT(400, "ajax.registry.invalid-param-type", "参数 {0} 类型不合法: {1}", pb.name, value));
            }
        }

        // API 访问监听事件（按请求类型细分 GET/POST/...）：命中路由且通过权限判定后、处理器调用前触发。
        // 事件直接携带 token/cookie 解析出的玩家名与玩家实体（离线 player=null），
        // 监听 ApiEvent.ApiAccessEvent 收全部 / 监听 ApiGetEvent 等只收对应方法。
        try {
            fireApiEvent(ApiEvent.ApiAccessEvent.forMethod(hostPlugin, meta.httpMethod, meta.path, meta.apiName,
                    meta.permission, meta.ownerPlugin, authenticated, playerName, player, credential, query, body));
        } catch (Throwable ignored) {
        }

        try {
            Object ret = meta.method.invoke(meta.instance, args);
            // 离线 cookie 自动升级：玩家已在线时把离线令牌换发为在线令牌，
            // 并把 Set-Cookie + X-Soys-New-Token 附加到本次响应（WebFrontendHandler 组装帧时 drain）
            Function<CredentialPresentation, Map<String, String>> upgrader = tokenUpgrader;
            if (upgrader != null) {
                try {
                    Map<String, String> upgradeHeaders = upgrader.apply(credential);
                    if (upgradeHeaders != null && !upgradeHeaders.isEmpty()) {
                        pendingHeaders.get().putAll(upgradeHeaders);
                        log.infoT("log.registry.token-upgraded", "离线令牌已自动升级为在线令牌（响应附带 Set-Cookie + X-Soys-New-Token）");
                    }
                } catch (Throwable t) {
                    log.warnT(t, "log.registry.token-upgrade-error", "离线令牌自动升级异常: {0}", t);
                }
            }
            // 响应控制：ApiResponse 携带自定义状态码/响应头（302 跳转、Set-Cookie、错误状态码等），
            // 由 WebFrontendHandler 组装帧时使用；普通 AjaxResult / 任意对象按 200 + JSON 信封处理。
            if (ret instanceof ApiResponse) return finish.apply(ret);
            if (ret instanceof AjaxResult) return finish.apply(ret);
            return finish.apply(AjaxResult.success(ret));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            String ref = AuthUtils.generateToken("err_", 6);
            log.warnT(cause, "log.registry.api-handle-error", "API 处理异常 {0} (ref={1}): {2}", meta.method.getName(), ref, cause);
            // 脱敏：不向外暴露内部异常信息，仅返回关联 ref 便于服务端定位
            return finish.apply(AjaxResult.errorT(500, "ajax.registry.internal-error", "服务器内部错误 (ref={0})", ref));
        } catch (Exception e) {
            String ref = AuthUtils.generateToken("err_", 6);
            log.warnT(e, "log.registry.api-invoke-error", "API 调用异常 {0} (ref={1}): {2}", meta.method.getName(), ref, e);
            return finish.apply(AjaxResult.errorT(500, "ajax.registry.internal-error", "服务器内部错误 (ref={0})", ref));
        }
    }

    public Map<String, EndpointMeta> getRoutes() {
        if (parameterizedRoutes.isEmpty()) return routes;
        Map<String, EndpointMeta> all = new HashMap<>(routes.size() + parameterizedRoutes.size());
        all.putAll(routes);
        all.putAll(parameterizedRoutes);
        return all;
    }

    /**
     * 当前已注册的全部端点快照（路径/方法/端点名/权限/处理器类/所属插件），供门面 getRegisteredApis 复用。
     */
    public List<ApiInfo> listEndpoints() {
        List<ApiInfo> list = new ArrayList<>();
        for (EndpointMeta m : routes.values()) {
            list.add(toInfo(m));
        }
        for (EndpointMeta m : parameterizedRoutes.values()) {
            list.add(toInfo(m));
        }
        return list;
    }

    // ===== 插件归属推断 =====

    /**
     * 按处理器实例的 ClassLoader 归属插件；找不到（如宿主自身）则归为宿主插件。
     */
    private Plugin pluginOfInstance(Object instance) {
        String name = pluginNameOfInstance(instance);
        if (name != null) {
            Plugin p = Bukkit.getPluginManager().getPlugin(name);
            if (p != null) return p;
        }
        return hostPlugin;
    }

    private String pluginNameOfInstance(Object instance) {
        if (instance == null) return null;
        ClassLoader cl = instance.getClass().getClassLoader();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            if (p.getClass().getClassLoader() == cl) return p.getName();
        }
        return null;
    }

    /**
     * 主线程安全触发 API 注册/卸载事件（同步事件，必在主线程触发，规避 1.12.2 异步事件限制）。
     */
    private void fireApiEvent(Event e) {
        try {
            if (Bukkit.isPrimaryThread()) {
                Bukkit.getPluginManager().callEvent(e);
            } else {
                final Plugin host = hostPlugin;
                Bukkit.getScheduler().runTask(host, () -> {
                    try {
                        Bukkit.getPluginManager().callEvent(e);
                    } catch (Throwable ignored) {
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private static ApiInfo toInfo(EndpointMeta m) {
        return new ApiInfo(m.httpMethod, m.path, m.apiName, m.permission, m.handlerClass, m.ownerPlugin,
                m.hidden, m.deprecated);
    }

    /**
     * 端点是否免权限（方法级或类级 @ApiPublic / @Anonymous 任一存在即可）：
     * 授权层默认拒绝（403）跳过；@Anonymous 同时放行认证门（见 {@link #isAnonymous}）。
     */
    private boolean isPublicEndpoint(EndpointMeta meta) {
        if (meta.method.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiPublic.class) != null)
            return true;
        if (meta.instance.getClass().getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiPublic.class) != null)
            return true;
        return isAnonymousEndpoint(meta);
    }

    /**
     * 端点是否匿名（方法级或类级 @Anonymous 任一存在即可）：认证门放行 + 免权限。
     */
    private boolean isAnonymousEndpoint(EndpointMeta meta) {
        if (meta.method.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.Anonymous.class) != null)
            return true;
        if (meta.instance.getClass().getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.Anonymous.class) != null)
            return true;
        return false;
    }

    @Override
    public boolean isAnonymous(String httpMethod, String path) {
        String method = httpMethod == null ? "" : httpMethod.toUpperCase();
        String p = stripQuery(path);
        EndpointMeta meta = routes.get(method + " " + p);
        if (meta == null) meta = routes.get(RequestMethod.ANY.code() + " " + p);
        if (meta == null) {
            ResolvedMatch pm = matchParameterized(method, p);
            if (pm == null) pm = matchParameterized(RequestMethod.ANY.code(), p);
            if (pm != null) meta = pm.meta;
        }
        return meta != null && isAnonymousEndpoint(meta);
    }

    // ===== 端点级限流（@RateLimiter）与防重复提交（@RepeatSubmit）=====

    private static final class RateWindow {
        long start;
        int count;
    }

    /**
     * 限流计数键：按注解维度（IP / 玩家 / 双键）拼接；客户端 IP 与玩家均不可得（本地回环）返回 null → 不限流。
     */
    private static String limitKey(RateLimiter rl, String clientIp, String playerName) {
        switch (rl.by()) {
            case PLAYER:
                return playerName != null ? "p:" + playerName
                        : (clientIp == null ? null : "ip:" + clientIp);
            case BOTH:
                if (playerName != null) {
                    return "ip:" + (clientIp == null ? "?" : clientIp) + "|p:" + playerName;
                }
                return clientIp == null ? null : "ip:" + clientIp;
            default: // IP
                return clientIp == null ? null : "ip:" + clientIp;
        }
    }

    /**
     * 端点限流判定：窗口内计数 +1，超过 {@link RateLimiter#count()} 返回 false（→ 429）；
     * 窗口过期自动重置；状态表超过阈值时顺带清理过期项（容量保护）。
     */
    private boolean allowRateLimit(RateLimiter rl, String key) {
        long now = System.currentTimeMillis();
        long windowMs = Math.max(1, rl.time()) * 1000L;
        RateWindow w = rateBuckets.compute(key, (k, old) -> {
            if (old == null || now - old.start >= windowMs) {
                RateWindow n = new RateWindow();
                n.start = now;
                n.count = 1;
                return n;
            }
            old.count++;
            return old;
        });
        if (rateBuckets.size() > 4096) {
            rateBuckets.entrySet().removeIf(e -> now - e.getValue().start >= windowMs);
        }
        return w.count <= Math.max(1, rl.count());
    }

    /**
     * 防重复提交判定：interval 内同一键重复返回 false（→ 409）。
     * 默认仅写方法（POST/PUT/DELETE/PATCH）生效；{@link RepeatSubmit#force()} 可对 GET 生效。
     */
    private boolean allowRepeatSubmit(RepeatSubmit rs, String httpMethod, String key) {
        String m = httpMethod == null ? "" : httpMethod.toUpperCase();
        boolean write = m.equals("POST") || m.equals("PUT") || m.equals("DELETE") || m.equals("PATCH");
        if (!write && !rs.force()) return true;
        long now = System.currentTimeMillis();
        long intervalMs = Math.max(1, rs.interval()) * 1000L;
        Long prev = repeatMarks.put(key, now);
        if (prev != null && now - prev < intervalMs) return false;
        if (repeatMarks.size() > 8192) {
            repeatMarks.entrySet().removeIf(e -> now - e.getValue() >= intervalMs);
        }
        return true;
    }

    // ===== 元数据 =====

    public static final class EndpointMeta {
        public final Object instance;
        public final Method method;
        public final String apiName;
        public final String permission;
        public final List<ParamBinding> params;
        /**
         * 实际挂载路径（含前缀，如 /api/ping）
         */
        public final String path;
        /**
         * HTTP 方法（GET/POST/... 或 *）
         */
        public final String httpMethod;
        /**
         * 注册该 API 的插件名（网关自动标记）
         */
        public final String ownerPlugin;
        /**
         * 处理器类全限定名
         */
        public final String handlerClass;
        /**
         * 端点级限流注解（@RateLimiter；方法级缺失回退类级，均无则 null）
         */
        public final RateLimiter rateLimit;
        /**
         * 防重复提交注解（@RepeatSubmit；方法级缺失回退类级，均无则 null）
         */
        public final RepeatSubmit repeatSubmit;
        /**
         * 是否从 API 清单隐藏（@Hidden 方法级或类级）
         */
        public final boolean hidden;
        /**
         * 废弃标记（SOYS 自定义 @Deprecated，与 java.lang.Deprecated 无关；方法级缺失回退类级）
         */
        public final Deprecated deprecated;

        EndpointMeta(Object instance, Method method, String apiName, String permission,
                     List<ParamBinding> params, String path, String httpMethod, String ownerPlugin, String handlerClass,
                     RateLimiter rateLimit, RepeatSubmit repeatSubmit, boolean hidden, Deprecated deprecated) {
            this.instance = instance;
            this.method = method;
            this.apiName = apiName;
            this.permission = permission;
            this.params = params;
            this.path = path;
            this.httpMethod = httpMethod;
            this.ownerPlugin = ownerPlugin == null ? "" : ownerPlugin;
            this.handlerClass = handlerClass;
            this.rateLimit = rateLimit;
            this.repeatSubmit = repeatSubmit;
            this.hidden = hidden;
            this.deprecated = deprecated;
        }
    }

    public static final class ParamBinding {
        public final String name;
        public final boolean required;
        public final String defaultValue;
        /**
         * true=注解显式指定了默认值（@RequestParam(defaultValue=...)）；false=未指定，
         * 参数缺失时绑定 null（引用类型）或类型默认值（基本类型），避免空串类型转换 400。
         */
        public final boolean defaultSet;
        public final Class<?> type;
        public final boolean requestBody;
        /**
         * true=参数由网关注入当前请求解析出的凭证（参数类型为 CredentialPresentation）
         */
        public final boolean injectCredential;
        /**
         * true=参数由网关注入当前请求上下文（参数类型为 ApiRequestContext：IP/玩家/凭证等）
         */
        public final boolean injectContext;
        /**
         * true=参数从路径模板 {name} 段提取（@PathVariable 绑定）
         */
        public final boolean pathVariable;

        ParamBinding(String name, boolean required, String defaultValue, Class<?> type,
                     boolean requestBody, boolean injectCredential, boolean injectContext, boolean pathVariable,
                     boolean defaultSet) {
            this.name = name;
            this.required = required;
            this.defaultValue = defaultValue;
            this.defaultSet = defaultSet;
            this.type = type;
            this.requestBody = requestBody;
            this.injectCredential = injectCredential;
            this.injectContext = injectContext;
            this.pathVariable = pathVariable;
        }
    }

    private static List<ParamBinding> analyzeParams(Method m) {
        List<ParamBinding> list = new ArrayList<>();
        Annotation[][] anns = m.getParameterAnnotations();
        Class<?>[] types = m.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            // 请求上下文注入：参数类型为 ApiRequestContext 时自动注入
            // （含客户端 IP / 玩家名 / 玩家实体 / 凭证 / 请求头等，供开发者获取"当前请求者"）
            if (types[i] == ApiRequestContext.class) {
                list.add(new ParamBinding(null, false, null, types[i], false, false, true, false, false));
                continue;
            }
            // 凭证注入：参数类型为 CredentialPresentation 时，网关自动注入当前请求解析出的凭证
            // （供 /api/auth/me、/api/auth/logout 等需要"当前登录者"的端点使用，无需手动解析请求头）
            if (types[i] == CredentialPresentation.class) {
                list.add(new ParamBinding(null, false, null, types[i], false, true, false, false, false));
                continue;
            }
            com.github.cocosoys.mc.soyshttpovermc.annotations.RequestBody rb = find(anns[i], com.github.cocosoys.mc.soyshttpovermc.annotations.RequestBody.class);
            if (rb != null) {
                list.add(new ParamBinding(null, false, null, types[i], true, false, false, false, false));
                continue;
            }
            com.github.cocosoys.mc.soyshttpovermc.annotations.PathVariable pv = find(anns[i], com.github.cocosoys.mc.soyshttpovermc.annotations.PathVariable.class);
            if (pv != null) {
                list.add(new ParamBinding(pv.name(), pv.required(), null, types[i], false, false, false, true, false));
                continue;
            }
            com.github.cocosoys.mc.soyshttpovermc.annotations.RequestParam rp = find(anns[i], com.github.cocosoys.mc.soyshttpovermc.annotations.RequestParam.class);
            if (rp != null) {
                list.add(new ParamBinding(rp.name(), rp.required(), rp.defaultValue(), types[i], false, false, false, false, !"".equals(rp.defaultValue())));
            } else {
                list.add(new ParamBinding("arg" + i, false, "", types[i], false, false, false, false, false));
            }
        }
        return list;
    }

    private static <T extends Annotation> T find(Annotation[] anns, Class<T> type) {
        if (anns == null) return null;
        for (Annotation a : anns) {
            if (a.annotationType() == type) return type.cast(a);
        }
        return null;
    }

    private static Object convert(Class<?> type, String value) {
        if (value == null) {
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == double.class) return 0d;
            if (type == boolean.class) return false;
            return null;
        }
        if (type == String.class) return value;
        if (type == int.class || type == Integer.class) return Integer.parseInt(value.trim());
        if (type == long.class || type == Long.class) return Long.parseLong(value.trim());
        if (type == double.class || type == Double.class) return Double.parseDouble(value.trim());
        if (type == boolean.class || type == Boolean.class) return Boolean.parseBoolean(value.trim());
        return value; // 其他类型按字符串
    }

    private static Map<String, String> parseQuery(String rawPath) {
        Map<String, String> map = new HashMap<>();
        int q = rawPath == null ? -1 : rawPath.indexOf('?');
        if (q < 0 || q + 1 >= rawPath.length()) return map;
        for (String pair : rawPath.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            map.put(decode(k), decode(v));
        }
        return map;
    }

    private static String stripQuery(String rawPath) {
        if (rawPath == null) return "/";
        int q = rawPath.indexOf('?');
        return q >= 0 ? rawPath.substring(0, q) : rawPath;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private String applyPrefix(String path) {
        String prefix = pathPrefix;
        if (prefix.isEmpty() || prefix.equals("/")) return path;
        if (path.startsWith(prefix)) return path; // 已写前缀不重复
        return prefix + path;
    }

    private static String normalizePath(String p) {
        if (p == null || p.isEmpty()) return "/";
        return p.startsWith("/") ? p : "/" + p;
    }

    private static boolean isParameterized(String path) {
        return path != null && path.contains("{") && path.contains("}");
    }

    /**
     * 在参数化路由表中按段匹配（{@code {name}} 段匹配任意非空段并提取 path variable）；
     * 多个模板同时命中时取「静态段更多」者优先（Spring specificity 规则）。
     *
     * @return 命中结果（端点 + 路径变量）；未命中返回 null
     */
    private ResolvedMatch matchParameterized(String method, String path) {
        if (parameterizedRoutes.isEmpty() || path == null) return null;
        String[] reqSegs = splitSegments(path);
        ResolvedMatch best = null;
        for (Map.Entry<String, EndpointMeta> en : parameterizedRoutes.entrySet()) {
            String key = en.getKey();
            int sp = key.indexOf(' ');
            if (sp < 0 || !method.equals(key.substring(0, sp))) continue;
            Map<String, String> vars = matchSegments(key.substring(sp + 1), reqSegs);
            if (vars == null) continue;
            int staticSegs = countStaticSegments(key.substring(sp + 1));
            if (best == null || staticSegs > best.staticSegs) {
                best = new ResolvedMatch(en.getValue(), vars, staticSegs);
            }
        }
        return best;
    }

    private static String[] splitSegments(String path) {
        String p = path == null ? "" : path;
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty()) return new String[0];
        return p.split("/");
    }

    /**
     * 按段比对模板与请求路径：模板段 {name} 提取为 path variable（匹配任意非空段），普通段严格相等。
     *
     * @return 提取的路径变量（无变量时为空 Map）；不匹配返回 null
     */
    private static Map<String, String> matchSegments(String tmpl, String[] reqSegs) {
        String[] tSegs = splitSegments(tmpl);
        if (tSegs.length != reqSegs.length) return null;
        Map<String, String> vars = null;
        for (int i = 0; i < tSegs.length; i++) {
            String ts = tSegs[i];
            if (ts.startsWith("{") && ts.endsWith("}") && ts.length() > 2) {
                String name = ts.substring(1, ts.length() - 1);
                if (reqSegs[i] == null || reqSegs[i].isEmpty()) return null;
                if (vars == null) vars = new HashMap<>();
                vars.put(name, decode(reqSegs[i]));
            } else if (!ts.equals(reqSegs[i])) {
                return null;
            }
        }
        return vars == null ? new HashMap<String, String>() : vars;
    }

    private static int countStaticSegments(String tmpl) {
        int n = 0;
        for (String s : splitSegments(tmpl)) {
            if (!(s.startsWith("{") && s.endsWith("}") && s.length() > 2)) n++;
        }
        return n;
    }

    private static final class ResolvedMatch {
        final EndpointMeta meta;
        final Map<String, String> vars;
        final int staticSegs;

        ResolvedMatch(EndpointMeta meta, Map<String, String> vars, int staticSegs) {
            this.meta = meta;
            this.vars = vars;
            this.staticSegs = staticSegs;
        }
    }

    private static String classApiName(Class<?> cls) {
        com.github.cocosoys.mc.soyshttpovermc.annotations.ApiName an = cls.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiName.class);
        return an == null ? cls.getSimpleName() : an.value();
    }

    private static String classApiPermission(Class<?> cls) {
        com.github.cocosoys.mc.soyshttpovermc.annotations.ApiPermission ap = cls.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.ApiPermission.class);
        return ap == null ? "" : ap.value();
    }

    /**
     * 类级 @RequestMapping 路径前缀（为空字符串表示无前缀）。仅取 value/path，不约束方法。
     */
    private static String classMappingPrefix(Class<?> cls) {
        com.github.cocosoys.mc.soyshttpovermc.annotations.RequestMapping rm = cls.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.RequestMapping.class);
        if (rm == null) return "";
        String p = firstNonEmpty(rm.path(), rm.value());
        return p == null ? "" : p.trim();
    }

    /**
     * 拼接类级前缀与方法路径（均先归一化为 / 开头，两者直接拼接即可得到 /admin/users）
     */
    private static String joinPath(String prefix, String sub) {
        if (prefix.isEmpty()) return normalizePath(sub);
        if (sub == null || sub.isEmpty()) return normalizePath(prefix);
        String p = normalizePath(prefix);                  // 例如 /admin（以 / 开头）
        String s = normalizePath(sub);                     // 例如 /users（以 / 开头）
        return p + s;                                      // → /admin/users
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    /**
     * 解析方法上的映射注解 → [method|*, path] 列表（一个方法可注册多个方法路由）
     */
    private static List<String[]> resolveMapping(Method m) {
        List<String[]> list = new ArrayList<>();
        com.github.cocosoys.mc.soyshttpovermc.annotations.GetMapping g = m.getAnnotation(GetMapping.class);
        if (g != null) list.add(new String[]{"GET", firstNonEmpty(g.path(), g.value())});
        com.github.cocosoys.mc.soyshttpovermc.annotations.PostMapping po = m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.PostMapping.class);
        if (po != null) list.add(new String[]{"POST", firstNonEmpty(po.path(), po.value())});
        com.github.cocosoys.mc.soyshttpovermc.annotations.PutMapping pu = m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.PutMapping.class);
        if (pu != null) list.add(new String[]{"PUT", firstNonEmpty(pu.path(), pu.value())});
        com.github.cocosoys.mc.soyshttpovermc.annotations.DeleteMapping d = m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.DeleteMapping.class);
        if (d != null) list.add(new String[]{"DELETE", firstNonEmpty(d.path(), d.value())});
        com.github.cocosoys.mc.soyshttpovermc.annotations.PatchMapping pa = m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.PatchMapping.class);
        if (pa != null) list.add(new String[]{"PATCH", firstNonEmpty(pa.path(), pa.value())});
        com.github.cocosoys.mc.soyshttpovermc.annotations.RequestMapping rm = m.getAnnotation(com.github.cocosoys.mc.soyshttpovermc.annotations.RequestMapping.class);
        if (rm != null) {
            String p = firstNonEmpty(rm.path(), rm.value());
            RequestMethod[] methods = rm.method();
            if (methods.length == 0) {
                list.add(new String[]{RequestMethod.ANY.code(), p});
            } else {
                for (RequestMethod rmethod : methods) {
                    list.add(new String[]{rmethod.code(), p});
                }
            }
        }
        return list;
    }
}
