package com.github.cocosoys.mc.soyshttpovermc.web;

import com.github.cocosoys.mc.soyshttpovermc.i18n.I18n;
import com.github.cocosoys.mc.soyshttpovermc.api.event.WebResourcesEvent;
import com.github.cocosoys.mc.soyshttpovermc.util.AjaxResult;
import com.github.cocosoys.mc.soyshttpovermc.util.ApiResponse;
import com.github.cocosoys.mc.soyshttpovermc.permission.CombinedPermissionService;
import com.github.cocosoys.mc.soyshttpovermc.util.HttpFrames;
import com.github.cocosoys.mc.soyshttpovermc.web.http.RequestPaths;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.CredentialPresentation;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.util.AuthUtils;
import com.github.cocosoys.mc.soyshttpovermc.web.contract.ContractInjector;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.HttpUpstreamProxy;
import com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpstreamRegistry;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;
import com.google.protobuf.ByteString;
import lombok.CustomLog;
import org.bukkit.Bukkit;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 服务端 HTTP 处理器：把一次经 HTTP 后端送达的 HTTP 请求，路由为注解式 API 或静态资源。
 * <p>
 * 路由优先级：
 * 1) 注解式 API（@GetMapping 注册，如 /api/status、/api/ping、/api/auth/*）→ dispatch；
 * 2) /favicon.ico → 优先本地插件配置目录 web/favicon.ico（磁盘，可热替换），
 * 再 jar 内置 /dist/favicon.ico，仍缺失才 204 无内容；
 * 3) 插件登记网页（WebRegistry：第三方插件注册，默认 /plugins/&lt;插件名&gt; 前缀；
 * 支持强制代理、302/301 跳转与 .html 后缀智能匹配）；
 * 4) 静态资源：web.root 磁盘目录（含 .. 穿越防护）→ jar 内置 /dist/ → 404。
 * 无扩展名路径同时支持带/不带 .html（/login 与 /login.html 等价）。
 *
 * <p>业务端点（票据登录 /api/auth/login|issue|mode、状态 /api/status 等）
 * 一律归属 spring 包（controller/service/impl 分层），经 {@link ApiRegistry} 注册分发；
 * 本类只保留静态资源与框架级钩子（CORS / 拦截器），不再承载业务路由。</p>
 */
@CustomLog
public class WebFrontendHandler {

    private final File webRoot;     // null 表示未配置磁盘 webroot
    private final String webRootCanonical;
    private final ApiRegistry apiRegistry; // 注解式 API 注册表（可为 null）
    private final WebRegistry webRegistry; // 插件登记网页（可为 null）
    /**
     * 首页解析器（web.home；null=未配置/禁用，走默认 index.html）；setHomeSpec 可热替换
     */
    private HomePageResolver homeResolver;
    /**
     * Web 内容存活缓存（常驻 pinned + LRU + 大文件加载器），null=禁用缓存
     */
    private final WebContentCache webContent;
    /**
     * 大文件安全上限（超过直接 413；防单文件把内存打爆，默认 128MB）
     */
    private final long largeFileMaxBytes;
    /**
     * CORS 声明注册中心（null=禁用）
     */
    private final CorsRegistry corsRegistry;
    /**
     * 请求级拦截器注册中心（null=禁用）
     */
    private final WebInterceptorRegistry interceptorRegistry;
    /**
     * 网页访问权限检查器提供者（pages.yml 的 pages.permissions / page 内联；reload 时重建，故用 Supplier 取最新）。
     */
    private final Supplier<PagePermissionChecker> pagePermissionChecker;
    /**
     * 组合权限服务提供者（与 API 权限判定同一实例；reload 重建，故用 Supplier 取最新）。
     */
    private final Supplier<CombinedPermissionService> permissionService;
    /**
     * 契约文件注入器（约定文件名 __SOYS_CONTEXT__.js，响应时替换环境原语；null=禁用）。
     */
    private final ContractInjector contractInjector;
    /**
     * 网络页内容缓存：path -> (bytes, contentType, cachedAt)（按 NetworkPage.cacheTtlSeconds 失效）
     */
    private final java.util.concurrent.ConcurrentHashMap<String, NetworkCacheEntry> networkCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    public WebFrontendHandler(String webRootPath, String homeSpec, ApiRegistry apiRegistry, WebRegistry webRegistry,
                              WebContentCache webContent, long largeFileMaxBytes,
                              CorsRegistry corsRegistry, WebInterceptorRegistry interceptorRegistry,
                              Supplier<PagePermissionChecker> pagePermissionChecker,
                              Supplier<CombinedPermissionService> permissionService,
                              ContractInjector contractInjector) {
        this.apiRegistry = apiRegistry;
        this.webRegistry = webRegistry;
        this.webContent = webContent;
        this.largeFileMaxBytes = Math.max(0, largeFileMaxBytes);
        this.corsRegistry = corsRegistry;
        this.interceptorRegistry = interceptorRegistry;
        this.pagePermissionChecker = pagePermissionChecker;
        this.permissionService = permissionService;
        this.contractInjector = contractInjector;
        File root = null;
        String canonical = null;
        if (webRootPath != null && !webRootPath.trim().isEmpty()) {
            try {
                root = new File(webRootPath).getAbsoluteFile();
                canonical = root.getCanonicalPath();
                if (!root.isDirectory()) {
                    root.mkdirs();
                }
            } catch (Exception e) {
                root = null;
                canonical = null;
            }
        }
        this.webRoot = root;
        this.webRootCanonical = canonical;
        this.homeResolver = (homeSpec == null || homeSpec.trim().isEmpty())
                ? null : new HomePageResolver(homeSpec, root, canonical, this.largeFileMaxBytes);
    }

    /**
     * 热替换首页来源（web.home）：reload 或 ihomepage 切换主页时调用，重建内部解析器使新来源即时生效，
     * 无需重建整个前端处理器。
     */
    public void setHomeSpec(String homeSpec) {
        this.homeResolver = (homeSpec == null || homeSpec.trim().isEmpty())
                ? null : new HomePageResolver(homeSpec, this.webRoot, this.webRootCanonical, this.largeFileMaxBytes);
    }

    /**
     * 处理一次请求，返回完整（单分片）HttpResponseFrame。
     * 调用方负责按 32000 字节上限分片发回客户端。
     * <p>外层包装：CORS 预检/附加 + 请求级拦截器（可改写 path/headers 或短路）；
     * 实际路由在 {@link #handleInner}。</p>
     */
    public FrameProto.HttpResponseFrame handle(String method, String path, Map<String, String> headers, byte[] body) {
        String m = method == null ? "" : method.toUpperCase();
        String rawPath = RequestPaths.normalize(path);
        if (rawPath == null) {
            return HttpFrames.jsonError(400, "Bad Request: invalid path");
        }

        // CORS：预检请求短路（204 + CORS 头），普通命中请求响应附加 CORS 头
        CorsRegistry.CorsEntry cors = corsRegistry == null ? null : corsRegistry.match(stripQuery(rawPath));
        if (cors != null && "OPTIONS".equals(m)) {
            return corsRegistry.preflight(cors);
        }

        // 请求级拦截器（网关之后、业务之前）：可改写 path/headers，或按自定义规则短路返回
        if (interceptorRegistry != null && !interceptorRegistry.isEmpty()) {
            WebInterceptor.WebInterceptContext ctx =
                    new WebInterceptor.WebInterceptContext(m, rawPath, headers, body, null, false);
            for (WebInterceptor in : interceptorRegistry.all()) {
                try {
                    WebInterceptor.Outcome oc = in.intercept(ctx);
                    if (oc != null && oc.isStop()) {
                        FrameProto.HttpResponseFrame stop = FrameProto.HttpResponseFrame.newBuilder()
                                .setStatusCode(oc.status())
                                .putHeaders("Content-Type",
                                        oc.contentType() == null ? MimeTypes.forExt("txt") : oc.contentType())
                                .putAllHeaders(oc.headers())
                                .setBody(ByteString.copyFrom(oc.body() == null ? new byte[0] : oc.body()))
                                .setFragmentIndex(0)
                                .setTotalFragments(1)
                                .build();
                        return cors == null ? stop : corsRegistry.attach(cors, stop);
                    }
                } catch (Throwable t) {
                    log.warnT(t, "log.web.interceptor-error", "拦截器 {0} 异常，放行继续: {1}", in.name(), t);
                }
            }
            m = ctx.method();
            rawPath = ctx.path();
            headers = ctx.headers();
        }

        java.util.List<WebResourceAccess> loadedResources = new java.util.ArrayList<>();
        FrameProto.HttpResponseFrame resp;
        try {
            resp = handleInner(m, rawPath, headers, body, loadedResources);
        } finally {
            // web 资源全部加载完毕事件（每请求一次；纯通知，不可干预响应）
            if (!loadedResources.isEmpty()) {
                Bukkit.getPluginManager().callEvent(new WebResourcesEvent.WebResourcesLoadedEvent(
                        java.util.Collections.unmodifiableList(new java.util.ArrayList<>(loadedResources))));
            }
        }
        return cors == null ? resp : corsRegistry.attach(cors, resp);
    }

    /**
     * 实际路由：注解式 API → favicon → 插件登记网页 → 静态资源。
     */
    private FrameProto.HttpResponseFrame handleInner(String m, String rawPath, Map<String, String> headers, byte[] body,
                                                     List<WebResourceAccess> loadedResources) {

        // 1) 注解式 API 优先（@GetMapping 等注册的路由；业务端点一律归属 spring 包）
        if (apiRegistry != null) {
            Object apiResult = apiRegistry.dispatch(m, rawPath, headers, body);
            if (apiResult != null) {
                // 离线 cookie 自动升级：响应附加 Set-Cookie(新在线令牌) + X-Soys-New-Token
                Map<String, String> extra = apiRegistry.drainResponseHeaders();
                if (apiResult instanceof ApiResponse) {
                    // 响应控制：自定义状态码 + 响应头（302 跳转 / Set-Cookie / 错误状态码）
                    ApiResponse ar = (ApiResponse) apiResult;
                    return HttpFrames.json(ar.statusCode(), ar.body(),
                            mergeHeaders(ar.headers(), extra));
                }
                AjaxResult ar = apiResult instanceof AjaxResult
                        ? (AjaxResult) apiResult : AjaxResult.success(apiResult);
                return jsonResponse(200, ar.toJson(), extra);
            }
        }

        String cleanPath = stripQuery(rawPath);
        String query = null;
        int qi = rawPath.indexOf('?');
        if (qi >= 0) query = rawPath.substring(qi + 1);
        if (cleanPath.isEmpty() || cleanPath.equals("/")) cleanPath = "/";

        // favicon：优先本地插件配置目录 web/favicon.ico（磁盘，可热替换），再 jar 内置 /dist/favicon.ico，仍缺失才 204 无内容
        if (cleanPath.equals("/favicon.ico")) {
            byte[] ico = resolveFavicon();
            if (ico != null) {
                return FrameProto.HttpResponseFrame.newBuilder()
                        .setStatusCode(200)
                        .putHeaders("Content-Type", MimeTypes.forExt("ico"))
                        .setBody(ByteString.copyFrom(ico))
                        .setFragmentIndex(0)
                        .setTotalFragments(1)
                        .build();
            }
            return FrameProto.HttpResponseFrame.newBuilder()
                    .setStatusCode(204)
                    .putHeaders("Content-Type", MimeTypes.forExt("ico"))
                    .setBody(ByteString.EMPTY)
                    .setFragmentIndex(0)
                    .setTotalFragments(1)
                    .build();
        }

        // 上游转播前缀（"本地前缀 → 外部服务"）：显式注册的代理路由必须优先于本地所有路由，
        // 否则会被目录索引 / SPA 回退 / 静态资源解析抢走 —— 尤其无扩展名的 /api/* 会被
        // SPA 回退成 index.html（200 HTML），导致 JSON 解析失败而难以定位。
        if (webRegistry != null) {
            UpstreamRegistry.Route upstream = webRegistry.upstreamRegistry().match(cleanPath);
            if (upstream != null) {
                return HttpUpstreamProxy.forward(upstream.getTarget(), upstream.getPrefix(),
                        m, cleanPath, query, headers, body);
            }
        }

        // 插件登记网页（第三方插件注册；默认前缀 /plugins/<插件名>，强制代理无前缀；
        // 支持跳转（302 Location）与 .html 后缀智能匹配：/login ↔ /login.html 均可命中）
        if (webRegistry != null) {
            WebRegistry.Entry page = webRegistry.resolve(m, cleanPath);
            if (page != null) {
                return serveEntry(m, cleanPath, query, headers, page, loadedResources);
            }
            // 网络文件/网络网页页面（NetworkPage 抽象：开发者自定义传输，如加密；按需 load + 可选缓存）
            NetworkPage np = webRegistry.resolveNetworkPage(m, cleanPath);
            if (np != null) {
                // web 资源访问监听（网络页命中）
                WebResourceAccess acc = webRegistry.fireResourceAccess(m, cleanPath, query, headers,
                        java.util.Collections.singletonList(ResourceAccess.of(cleanPath, np.contentType(), null)));
                if (acc != null) loadedResources.add(acc);
                if (acc != null && acc.result().isHandled()) return fromResourceResult(acc.result());
                // 网页访问权限守卫：网络页按 HTML 路径判定
                if (MimeTypes.isHtmlPath(cleanPath)) {
                    FrameProto.HttpResponseFrame guard = checkPageGuard(headers, cleanPath,
                            webRegistry.networkPagePermissions(m, cleanPath));
                    if (guard != null) return guard;
                }
                return serveNetworkPage(np);
            }
            // 目录索引兜底（静态站惯例）：目录请求自动导航到该目录下的 index
            // （默认 /web/plugins/<插件名> → /web/plugins/<插件名>/index → .html 智能匹配命中 index.html；
            //  规则按插件可配，SoysExpansion 提供 indexFallbackEnabled/indexFile 覆写；不影响任何已登记键）
            String indexRedirect = webRegistry.resolveDirectoryIndex(m, cleanPath);
            if (indexRedirect != null) {
                return HttpFrames.redirect(302, indexRedirect);
            }
            // SPA 回退（history 模式，两层 404）：仅<b>无扩展名</b>路径、且该插件已声明
            // spaFallback 时，常规解析未命中回退其根下 index.html（HTTP 200，前端 vue-router
            // 判定路由有效性）；<b>带扩展名</b>路径（.js/.css/… 疑似静态资源）未命中保持 HTTP 404
            // 绝不回退（避免旧 chunk 残留被 HTML 吞掉 → MIME 错误/静默失败）。权限守卫与
            // 资源访问监听仍按用户实际请求路径（SPA 路由路径）判定，pages.yml 规则语义不变；
            // 契约注入/内容加载按回退目标（index.html）执行。
            String spaTarget = webRegistry.resolveSpaFallback(m, cleanPath);
            if (spaTarget != null) {
                WebRegistry.Entry spaEntry = webRegistry.resolve(m, spaTarget);
                if (spaEntry != null) {
                    return serveEntry(m, cleanPath, query, headers, spaEntry, loadedResources);
                }
            }
        }

        // 静态资源
        // 根/目录回退 index.html；无扩展名路径同时支持 "/login" 与 "/login.html" 两种访问形式
        // （先试 login.html，再试 login/index.html 目录语义）；Content-Type 按实际命中文件名判定，
        // 否则浏览器会下载而非渲染
        Hit hit = resolveResource(cleanPath);
        if (hit == null) {
            return notFound(cleanPath);
        }
        // web 资源访问监听（静态资源命中；copy 快照）
        WebResourceAccess acc = webRegistry.fireResourceAccess(m, cleanPath, query, headers,
                java.util.Collections.singletonList(ResourceAccess.of(hit.name, hit.contentType, null)));
        if (acc != null) loadedResources.add(acc);
        if (acc != null && acc.result().isHandled()) return fromResourceResult(acc.result());
        if (MimeTypes.isHtmlPath(hit.name)) {
            FrameProto.HttpResponseFrame guard = checkPageGuard(headers, cleanPath, null);
            if (guard != null) return guard;
        }
        byte[] hitBody = hit.bytes;
        if (contractInjector != null) {
            hitBody = contractInjector.maybeInject(hit.name, null, hitBody);
            String hitContentType = hit.contentType != null ? hit.contentType : MimeTypes.forPath(hit.name);
            if (hitBody != null && isHtmlContentType(hitContentType)) {
                hitBody = contractInjector.maybeRewriteHtml(hit.name, null, hitBody);
            }
        }
        return FrameProto.HttpResponseFrame.newBuilder()
                .setStatusCode(200)
                .putHeaders("Content-Type", hit.contentType != null
                        ? hit.contentType : MimeTypes.forPath(hit.name))
                .setBody(ByteString.copyFrom(hitBody))
                .setFragmentIndex(0)
                .setTotalFragments(1)
                .build();
    }

    /**
     * 服务已解析的登记页（普通页面与 SPA 回退共用）：
     * web 资源访问监听（按用户实际请求路径）→ 权限守卫（pages.yml 按请求 URL 判定）→
     * 跳转 → 内容加载（缓存）→ 契约注入/HTML 改写（按登记项来源执行）→ 200 响应。
     * <p>SPA 回退场景（{@code resolveSpaFallback} → resolve 命中 index.html）传入的
     * {@code cleanPath} 仍是用户原始请求的 SPA 路由路径（事件与权限语义不变），
     * 内容来源 {@code page} 为回退目标 index.html 的登记项。</p>
     */
    private FrameProto.HttpResponseFrame serveEntry(String m, String cleanPath, String query,
                                                    Map<String, String> headers, WebRegistry.Entry page,
                                                    List<WebResourceAccess> loadedResources) {
        // web 资源访问监听（copy 快照；监听器可跳转拦截 / 拒绝 / 替换本次响应）
        WebResourceAccess acc = webRegistry.fireResourceAccess(m, cleanPath, query, headers,
                java.util.Collections.singletonList(ResourceAccess.of(page)));
        if (acc != null) loadedResources.add(acc);
        if (acc != null && acc.result().isHandled()) return fromResourceResult(acc.result());
        // 网页访问权限守卫：仅对可导航（HTML 页 / 跳转）生效，资源不拦
        if (page.isNavigable()) {
            FrameProto.HttpResponseFrame guard = checkPageGuard(headers, cleanPath, page.permissions);
            if (guard != null) return guard;
        }
        if (page.redirectTo != null) {
            return HttpFrames.redirect(page.redirectCode > 0 ? page.redirectCode : 302, page.redirectTo);
        }
        // 内存直存内容（registerPage 直接给字节）本身就在内存中，且可在运行期被重新登记整体替换：
        // 不经过 Web 内容缓存，避免 pinned 常驻缓存（无 TTL/无淘汰）或 60s LRU 在重新登记后仍返回旧字节。
        // 磁盘文件 / jar 资源（按需读取）仍走缓存（磁盘支持 lastModified 热替换判定）。
        byte[] pageBody = page.hasInlineContent()
                ? page.resolveBytes()
                : loadBytes(page.path, page.getDiskFile(), page::resolveBytes);
        if (contractInjector != null) {
            pageBody = contractInjector.maybeInject(page.path, page.ownerPlugin, pageBody);
            if (pageBody != null && isHtmlContentType(page.effectiveContentType())) {
                pageBody = contractInjector.maybeRewriteHtml(page.path, page.ownerPlugin, pageBody);
            }
        }
        return FrameProto.HttpResponseFrame.newBuilder()
                .setStatusCode(200)
                .putHeaders("Content-Type", page.effectiveContentType())
                .setBody(ByteString.copyFrom(pageBody))
                .setFragmentIndex(0)
                .setTotalFragments(1)
                .build();
    }

    /**
     * 由 web 资源监听器结果构造响应（跳转拦截 / 拒绝 / 替换内容）。
     */
    private FrameProto.HttpResponseFrame fromResourceResult(ResourceAccessResult r) {
        if (r.location() != null) {
            return HttpFrames.redirect(r.statusCode() > 0 ? r.statusCode() : 302, r.location());
        }
        int status = r.statusCode() > 0 ? r.statusCode() : 200;
        return FrameProto.HttpResponseFrame.newBuilder()
                .setStatusCode(status)
                .putHeaders("Content-Type", r.contentType() == null ? MimeTypes.forExt("txt") : r.contentType())
                .setBody(ByteString.copyFrom(r.body() == null ? new byte[0] : r.body()))
                .setFragmentIndex(0)
                .setTotalFragments(1)
                .build();
    }

    /**
     * 网页访问权限守卫：请求路径命中 pages.yml 权限配置时校验访问者。
     * 仅对 HTML 页/跳转调用（调用方已按 isNavigable / isHtmlPath 过滤）。
     *
     * @return null=放行；否则返回 302 响应（未登录 → 登录页；已登录缺权限 → 权限不足提示页）
     */
    private FrameProto.HttpResponseFrame checkPageGuard(Map<String, String> headers, String cleanPath,
                                                        List<String> registeredPerms) {
        // 登录页 / 权限提示页自身永不拦截（避免 302 死循环，如全局规则 * 命中自身）
        if (cleanPath == null || cleanPath.equals("/perm-denied.html")
                || cleanPath.equals("/login") || cleanPath.equals("/login.html")
                || cleanPath.startsWith("/login/")) {
            return null;
        }
        PagePermissionChecker checker = pagePermissionChecker == null ? null : pagePermissionChecker.get();
        // 三层权限来源，优先级：pages.yml 单页内联 > 注册时声明权限 > pages.yml 全局
        List<String> perms = null;
        if (checker != null) {
            perms = checker.inlinePermissionsFor(cleanPath);
            if (perms == null && registeredPerms != null) { // 空 List = 显式放行（对齐单页内联语义）
                perms = registeredPerms;
            }
            if (perms == null) {
                perms = checker.globalPermissionsFor(cleanPath);
            }
        } else if (registeredPerms != null) {
            perms = registeredPerms;
        }
        if (perms == null || perms.isEmpty()) return null;
        CombinedPermissionService cps = permissionService == null ? null : permissionService.get();
        if (cps == null) return null;
        try {
            // 未启用会话登录体系（无 SessionTokenIssuer）→ 跟随既有开放语义放行（与 API 权限行为一致）
            if (!cps.isSessionAuthEnabled()) return null;
            CredentialPresentation credential = AuthUtils.extractPresentation(headers, "X-API-Key",
                    true, true, true, true);
            // 未登录（无法解析玩家）→ 302 登录页，登录后跳回原页面
            String player = cps.subjectOf(credential);
            if (player == null) {
                return HttpFrames.redirect(302, "/login.html?redirect=" + urlEncode(cleanPath));
            }
            // 已登录：AND 语义逐节点判定，收集缺失权限
            List<String> denied = new ArrayList<>();
            for (String p : perms) {
                if (!cps.hasPermission(credential, p)) denied.add(p);
            }
            if (denied.isEmpty()) return null;
            return HttpFrames.redirect(302, "/perm-denied.html?from=" + urlEncode(cleanPath)
                    + "&missing=" + urlEncode(String.join(",", denied)));
        } catch (Throwable t) {
            log.warnT("log.web.page-guard-error", "网页权限判定异常，按放行处理: {0}", t.toString());
            return null;
        }
    }

    /**
     * URL 编码（302 Location 参数安全）。
     */
    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8.name());
        } catch (java.io.UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    /**
     * 解析任意首页来源描述（相对路径/绝对路径/网络 URL）为字节与 Content-Type。
     * <p>供上层业务（如 ihomepages 的来源型首页）复用框架的 {@code web.home} 解析语义
     * （相对路径按本服务 web.root → jar /dist/ 顺序、绝对路径读磁盘、URL 拉取并按 TTL 缓存）；
     * 未配置/解析失败返回 null。这是框架对外暴露的「解析 web.home」原语，不含任何注册语义。</p>
     */
    public HomePageResolver.Result resolveHomeSource(String sourceSpec) {
        if (sourceSpec == null || sourceSpec.trim().isEmpty()) return null;
        try {
            HomePageResolver hr = sourceResolvers.computeIfAbsent(sourceSpec.trim(),
                    s -> new HomePageResolver(s, webRoot, webRootCanonical, largeFileMaxBytes));
            return hr.resolve();
        } catch (Throwable t) {
            log.warnT(t, "log.web.source-resolve-error", "来源解析异常({0}): {1}", sourceSpec, t);
            return null;
        }
    }

    /**
     * 来源解析器复用池：key=来源描述（保证 URL 缓存/文件热替换语义跨调用生效）。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, HomePageResolver> sourceResolvers =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 网络页缓存条目。
     */
    private static boolean isHtmlContentType(String contentType) {
        return contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).contains("text/html");
    }

    private static final class NetworkCacheEntry {
        final byte[] bytes;
        final String contentType;
        final long cachedAt;

        NetworkCacheEntry(byte[] bytes, String contentType) {
            this.bytes = bytes;
            this.contentType = contentType;
            this.cachedAt = System.currentTimeMillis();
        }
    }

    /**
     * 伺服网络文件/网络网页页面：按 NetworkPage.load() 获取内容（可缓存），
     * 传输/解密失败 → 502 JSON（保留真实状态码，与全局错误信封一致）。
     */
    private FrameProto.HttpResponseFrame serveNetworkPage(NetworkPage np) {
        String key = np.path();
        long ttl = Math.max(0, np.cacheTtlSeconds()) * 1000L;
        NetworkCacheEntry cached = networkCache.get(key);
        if (cached == null || System.currentTimeMillis() - cached.cachedAt > ttl) {
            byte[] body;
            try {
                body = np.load();
            } catch (Throwable t) {
                log.warnT(t, "log.web.network-page-load-fail", "网络页加载失败({0} {1}): {2}", np.name(), key, t);
                return HttpFrames.jsonError(502, I18n.t("log.web.network-page-load-fail-msg", "网络页加载失败: {0}", np.name()));
            }
            if (body == null || body.length == 0) {
                return HttpFrames.jsonError(502, I18n.t("log.web.network-page-empty", "网络页内容为空: {0}", np.name()));
            }
            String ct = np.contentType();
            if (ct == null || ct.trim().isEmpty()) ct = MimeTypes.forPath(key);
            cached = new NetworkCacheEntry(body, ct);
            if (ttl > 0) networkCache.put(key, cached);
        }
        return FrameProto.HttpResponseFrame.newBuilder()
                .setStatusCode(200)
                .putHeaders("Content-Type", cached.contentType)
                .setBody(ByteString.copyFrom(cached.bytes))
                .setFragmentIndex(0)
                .setTotalFragments(1)
                .build();
    }

    /**
     * 404 响应帧（路径不存在）：优先伺服 dist/404.html 静态页 → webRegistry 自定义错误页（字节，非拼串）→ JSON 错误体。
     */
    private FrameProto.HttpResponseFrame notFound(String cleanPath) {
        byte[] page404 = readResource("/dist/404.html");
        if (page404 != null) {
            return FrameProto.HttpResponseFrame.newBuilder()
                    .setStatusCode(404)
                    .putHeaders("Content-Type", MimeTypes.forExt("html"))
                    .setBody(ByteString.copyFrom(page404))
                    .setFragmentIndex(0)
                    .setTotalFragments(1)
                    .build();
        }
        byte[] custom = webRegistry == null ? null : webRegistry.errorPage(404);
        if (custom != null) {
            return FrameProto.HttpResponseFrame.newBuilder()
                    .setStatusCode(404)
                    .putHeaders("Content-Type", MimeTypes.forExt("html"))
                    .setBody(ByteString.copyFrom(custom))
                    .setFragmentIndex(0)
                    .setTotalFragments(1)
                    .build();
        }
        return HttpFrames.jsonError(404, I18n.t("log.web.not-found", "资源不存在: {0}", cleanPath));
    }

    /**
     * 500 响应帧（支持自定义错误页 registerErrorPage(500)；否则 JSON 错误体，无 text/plain 例外）。
     */
    private FrameProto.HttpResponseFrame internalError(String path) {
        byte[] custom = webRegistry == null ? null : webRegistry.errorPage(500);
        if (custom != null) {
            return FrameProto.HttpResponseFrame.newBuilder()
                    .setStatusCode(500)
                    .putHeaders("Content-Type", MimeTypes.forExt("html"))
                    .setBody(ByteString.copyFrom(custom))
                    .setFragmentIndex(0)
                    .setTotalFragments(1)
                    .build();
        }
        return HttpFrames.jsonError(500, "Internal Server Error");
    }

    // ===== 资源解析 =====

    /**
     * favicon 解析顺序：1) 本地插件配置目录 web/favicon.ico（磁盘，可热替换）→ 2) jar 内置 /dist/favicon.ico
     */
    private byte[] resolveFavicon() {
        if (webRoot != null) {
            File f = new File(webRoot, "favicon.ico");
            try {
                if (isUnderWebRoot(f) && f.isFile() && f.length() <= 16L * 1024 * 1024) {
                    return readFile(f);
                }
            } catch (Exception ignored) {
            }
        }
        return readResource("/dist/favicon.ico");
    }

    /**
     * 静态资源解析（磁盘 webroot 优先，jar 内置 /dist/ 兜底）。
     * 根路径 "/" 优先走自定义首页（web.home；URL/绝对路径/相对路径），未配置或失败回退默认 index.html。
     * 路径无扩展名时支持两种形式：先试 {@code path.html}（/login → login.html），
     * 再试 {@code path/index.html}（目录语义）；返回实际命中文件名（Content-Type 判定用）。
     */
    private Hit resolveResource(String cleanPath) {
        String relative = cleanPath.startsWith("/") ? cleanPath.substring(1) : cleanPath;
        if (relative.isEmpty()) {
            Hit home = resolveHome();
            if (home != null) return home;
            relative = "index.html";
        }
        String[] candidates;
        if (hasExtension(relative) || relative.equals("index.html")) {
            candidates = new String[]{relative};
        } else {
            String base = relative.endsWith("/") ? relative.substring(0, relative.length() - 1) : relative;
            candidates = new String[]{base + ".html", (base.isEmpty() ? "" : base + "/") + "index.html"};
        }
        for (String c : candidates) {
            // 1) 磁盘 webroot（经 Web 内容缓存：pinned 常驻 / LRU 存活 / 大文件走加载器）
            if (webRoot != null) {
                File f = new File(webRoot, c);
                try {
                    if (isUnderWebRoot(f) && f.isFile()) {
                        if (largeFileMaxBytes > 0 && f.length() > largeFileMaxBytes) {
                            log.warnT("log.web.static-oversize", "静态资源超过大文件上限，拒绝加载: /{0} size={1} limit={2}",
                                    c, f.length(), largeFileMaxBytes);
                            continue;
                        }
                        byte[] body = loadBytes("/" + c, f, () -> {
                            try {
                                return readFile(f);
                            } catch (IOException e) {
                                return null;
                            }
                        });
                        if (body != null) {
                            return new Hit(c, body);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            // 2) jar 内置 /dist/（经缓存；null 表示未命中）
            byte[] rb = loadBytes("/dist/" + c, () -> readResource("/dist/" + c));
            if (rb != null) {
                return new Hit(c, rb);
            }
        }
        return null;
    }

    /**
     * 自定义首页（web.home）解析；未配置/失败返回 null（走默认 index.html）。
     */
    private Hit resolveHome() {
        if (homeResolver == null) return null;
        try {
            HomePageResolver.Result r = homeResolver.resolve();
            if (r == null || r.bytes == null || r.bytes.length == 0) return null;
            return new Hit(r.name, r.bytes, r.contentType);
        } catch (Throwable t) {
            log.warnT(t, "log.web.home-resolve-error", "首页解析异常，回退默认: {0}", t);
            return null;
        }
    }

    /**
     * 经 Web 内容缓存取字节（无磁盘文件来源：注册页 / jar 资源）。
     */
    private byte[] loadBytes(String path, java.util.function.Supplier<byte[]> loader) {
        return webContent == null ? safeGet(loader) : webContent.bytes(path, loader);
    }

    /**
     * 经 Web 内容缓存取字节（磁盘静态资源：支持 pinned / 大文件加载器 / LRU / 热替换失效）。
     */
    private byte[] loadBytes(String path, File file, java.util.function.Supplier<byte[]> loader) {
        return webContent == null ? safeGet(loader) : webContent.bytes(path, file, loader);
    }

    private static byte[] safeGet(java.util.function.Supplier<byte[]> loader) {
        try {
            return loader == null ? null : loader.get();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 命中的静态资源（文件名 + 字节内容 + 可选显式 Content-Type；ct=null 按扩展名推断）。
     */
    private static final class Hit {
        final String name;
        final byte[] bytes;
        final String contentType;

        Hit(String name, byte[] bytes) {
            this(name, bytes, null);
        }

        Hit(String name, byte[] bytes, String contentType) {
            this.name = name;
            this.bytes = bytes;
            this.contentType = contentType;
        }
    }

    /**
     * 路径最后一段是否含扩展名（无扩展名视为目录 → 找 index.html）
     */
    private static boolean hasExtension(String p) {
        String last = p;
        int slash = p.lastIndexOf('/');
        if (slash >= 0) last = p.substring(slash + 1);
        return last.indexOf('.') >= 0;
    }

    private byte[] readResource(String resource) {
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            if (in == null) return null;
            return toBytes(in);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            return toBytes(in);
        }
    }

    private static byte[] toBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    // ===== JSON 响应（注解式 API 序列化） =====
    private static FrameProto.HttpResponseFrame jsonResponse(int code, String json) {
        return jsonResponse(code, json, null);
    }

    /**
     * 带附加响应头（如离线 cookie 升级的 Set-Cookie / X-Soys-New-Token）。
     */
    private static FrameProto.HttpResponseFrame jsonResponse(int code, String json, Map<String, String> extra) {
        FrameProto.HttpResponseFrame.Builder b = FrameProto.HttpResponseFrame.newBuilder()
                .setStatusCode(code)
                .putHeaders("Content-Type", MimeTypes.forExt("json"))
                .setBody(ByteString.copyFrom(json.getBytes(StandardCharsets.UTF_8)))
                .setFragmentIndex(0)
                .setTotalFragments(1);
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                b.putHeaders(e.getKey(), e.getValue());
            }
        }
        return b.build();
    }

    /**
     * 合并 ApiResponse 自带响应头与网关附加头（extra 优先，避免 Set-Cookie 冲突）。
     */
    private static Map<String, String> mergeHeaders(Map<String, String> base, Map<String, String> extra) {
        if ((base == null || base.isEmpty()) && (extra == null || extra.isEmpty())) return null;
        Map<String, String> m = new java.util.HashMap<>();
        if (base != null) m.putAll(base);
        if (extra != null) m.putAll(extra);
        return m;
    }

    private static String stripQuery(String p) {
        int q = p.indexOf('?');
        return q >= 0 ? p.substring(0, q) : p;
    }

    /**
     * 文件是否位于 webRoot 内（canonical 路径 + 分隔符边界，防 /webroot2 前缀误判）。
     */
    private boolean isUnderWebRoot(File f) throws IOException {
        if (webRootCanonical == null) return false;
        String canonical = f.getCanonicalPath();
        if (canonical.equals(webRootCanonical)) return true;
        String prefix = webRootCanonical.endsWith(File.separator)
                ? webRootCanonical : webRootCanonical + File.separator;
        return canonical.startsWith(prefix);
    }
}
