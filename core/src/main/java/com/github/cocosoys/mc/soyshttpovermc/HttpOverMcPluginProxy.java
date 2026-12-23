package com.github.cocosoys.mc.soyshttpovermc;

import com.github.cocosoys.mc.soyshttpovermc.util.JsonWriter;
import com.github.cocosoys.mc.soyshttpovermc.api.ReloadHttpConfigHandler;
import com.github.cocosoys.mc.soyshttpovermc.api.event.HttpConfigReloadEvent;
import com.github.cocosoys.mc.soyshttpovermc.api.event.SoysReadyEvent;
import com.github.cocosoys.mc.soyshttpovermc.api.SoysExpansion;
import com.github.cocosoys.mc.soyshttpovermc.api.impl.SoysHttpOverMcApiImpl;
import com.github.cocosoys.mc.soyshttpovermc.command.SoysHttpCommand;
import com.github.cocosoys.mc.soyshttpovermc.config.ConfigManager;
import com.github.cocosoys.mc.soyshttpovermc.config.EulaConfig;
import com.github.cocosoys.mc.soyshttpovermc.config.IdentityConfig;
import com.github.cocosoys.mc.soyshttpovermc.config.LanguageConfig;
import com.github.cocosoys.mc.soyshttpovermc.config.PagesConfig;
import com.github.cocosoys.mc.soyshttpovermc.enums.ProxyPlatform;
import com.github.cocosoys.mc.soyshttpovermc.event.ApiLifecycleListener;
import com.github.cocosoys.mc.soyshttpovermc.event.GatewayEventListener;
import com.github.cocosoys.mc.soyshttpovermc.i18n.I18n;
import com.github.cocosoys.mc.soyshttpovermc.log.LogKit;
import com.github.cocosoys.mc.soyshttpovermc.orm.AutoOps;
import com.github.cocosoys.mc.soyshttpovermc.orm.DATA;
import com.github.cocosoys.mc.soyshttpovermc.orm.DataSpec;
import com.github.cocosoys.mc.soyshttpovermc.orm.YAML;
import com.github.cocosoys.mc.soyshttpovermc.orm.executor.SqlBackendExecutor;
import com.github.cocosoys.mc.soyshttpovermc.platform.PlatformBukkitImpl;
import com.github.cocosoys.mc.soyshttpovermc.permission.CombinedPermissionService;
import com.github.cocosoys.mc.soyshttpovermc.permission.local.ApiKeyStore;
import com.github.cocosoys.mc.soyshttpovermc.proxy.ProxyDetector;
import com.github.cocosoys.mc.soyshttpovermc.spi.Platforms;
import com.github.cocosoys.mc.soyshttpovermc.spring.controller.AuthController;
import com.github.cocosoys.mc.soyshttpovermc.spring.controller.StatusController;
import com.github.cocosoys.mc.soyshttpovermc.spring.controller.SystemController;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysApiKey;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermGroup;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermPermission;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermUser;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysPermUserGroup;
import com.github.cocosoys.mc.soyshttpovermc.spring.entity.SoysSsoTicket;
import com.github.cocosoys.mc.soyshttpovermc.spring.impl.AuthServiceImpl;
import com.github.cocosoys.mc.soyshttpovermc.spring.impl.StatusServiceImpl;
import com.github.cocosoys.mc.soyshttpovermc.spring.impl.SystemServiceImpl;
import com.github.cocosoys.mc.soyshttpovermc.spring.service.IStatusService;
import com.github.cocosoys.mc.soyshttpovermc.spring.service.ISystemService;
import com.github.cocosoys.mc.soyshttpovermc.storage.RecordSyncStorage;
import com.github.cocosoys.mc.soyshttpovermc.storage.SyncStorage;
import com.github.cocosoys.mc.soyshttpovermc.web.*;
import com.github.cocosoys.mc.soyshttpovermc.web.contract.ContractInjector;
import com.github.cocosoys.mc.soyshttpovermc.web.swagger.SwaggerApiDocsPage;
import com.github.cocosoys.mc.soyshttpovermc.web.swagger.SwaggerGuardInterceptor;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayConfig;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayFilter;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.AuthPolicy;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.bridge.AuthLoginBridge;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.bridge.RememberCredential;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.bridge.provider.AuthMeLoginProvider;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.bridge.provider.NLoginLoginProvider;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.bridge.spi.LoginProviderContext;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.bridge.spi.LoginProviderFactory;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.CredentialIssuer;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.issuer.SessionTokenIssuer;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.auth.util.AuthUtils;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy.tls.TlsContextFactory;
import com.github.cocosoys.mc.soyshttpovermc.web.http.HttpBackendMode;
import com.github.cocosoys.mc.soyshttpovermc.web.http.HttpRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.TrustedProxyPolicy;
import com.github.cocosoys.mc.soyshttpovermc.web.http.handler.direct.DirectRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.handler.memory.MemoryQueueRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.handler.netty.NettyEventLoopRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.handler.standalone.StandaloneHttpServer;
import com.github.cocosoys.mc.soyshttpovermc.web.http.sniffer.HttpSnifferDeps;
import com.github.cocosoys.mc.soyshttpovermc.web.http.sniffer.HttpSnifferInstaller;
import com.github.cocosoys.mc.soyshttpovermc.web.http.sniffer.HttpSnifferInstallers;
import com.github.cocosoys.mc.soyshttpovermc.web.http.sniffer.SocketSniffer;
import lombok.CustomLog;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLContext;
import java.io.File;
import java.util.Date;
import java.util.function.Supplier;

/**
 * HTTP-Over-MC 上帝代理类：承载原 {@link HttpOverMcPlugin} 的全部业务逻辑（onEnable/onDisable 流程 +
 * 所有初始化 / 配置 / 状态查询方法）。上帝类仅保留字段属性与生命周期入口，
 * 通过 {@link HttpOverMcPlugin#getDelegate()} 获取本代理类实例后委托调用。
 *
 * <p>字段访问约定：所有原直接字段访问统一改为 {@code plugin.getXxx()} / {@code plugin.setXxx()}，
 * 由 {@link HttpOverMcPlugin} 上的 {@code @Getter} + {@code @Setter(AccessLevel.PACKAGE)} 生成。</p>
 */
@CustomLog
public class HttpOverMcPluginProxy {

    private final HttpOverMcPlugin plugin;
    /**
     * 前端托管自动适配器（契约注入 + HTML 资源引用改写）；initApiFramework 时创建，
     * 供 WebRegistry（exclude 声明登记）与 WebFrontendHandler（响应时处理）共享同一实例。
     */
    private ContractInjector contractInjector;
    /**
     * Swagger 自文档访问守卫（/swagger 命名空间：开关 / 登录 / OP 三态；reload 时经 rebuildGateway 同步开关）。
     */
    private volatile SwaggerGuardInterceptor swaggerGuard;
    /**
     * 实际安装成功的版本兼容嗅探器安装器（onDisable 时必须调用其 uninstall(handle)，
     * 否则 adapter 嗅探器的线程/替换后的 ServerSocket 会继续存活并持有 PluginClassLoader）。
     */
    private volatile HttpSnifferInstaller activeSnifferInstaller;

    public HttpOverMcPluginProxy(HttpOverMcPlugin plugin) {
        this.plugin = plugin;
        plugin.setPlatform(new PlatformBukkitImpl(plugin));
    }

    // ===== 主配置 config.yml（UTF-8 兼容读取缓存；经 PlatformYaml → adapter 版本实现） =====

    /**
     * config.yml 的 UTF-8 兼容读取缓存（经 PlatformYaml → 版本模块 Platform.loadYaml）。
     * 避免 Bukkit 1.7.x YamlConfiguration 读 UTF-8 中文报 "special characters are not allowed"。
     */
    private volatile YamlConfiguration coreConfig;

    /**
     * 读取主配置 config.yml（UTF-8 兼容，经 PlatformYaml → adapter 版本实现）。
     */
    public YamlConfiguration coreConfig() {
        YamlConfiguration c = coreConfig;
        if (c == null) {
            synchronized (this) {
                c = coreConfig;
                if (c == null) {
                    c = com.github.cocosoys.mc.soyshttpovermc.platform.PlatformYaml.load(
                            new File(plugin.getDataFolder(), "config.yml"));
                    coreConfig = c;
                }
            }
        }
        return c;
    }

    /**
     * 清空 config.yml 读取缓存（/soyshttp reload 时调用）。
     */
    public void reloadCoreConfig() {
        synchronized (this) {
            coreConfig = null;
        }
    }

    /**
     * 将主配置保存回 config.yml（UTF-8 兼容，经 PlatformYaml → adapter 版本实现）。
     */
    public void saveCoreConfig() {
        try {
            com.github.cocosoys.mc.soyshttpovermc.platform.PlatformYaml.save(coreConfig(),
                    new File(plugin.getDataFolder(), "config.yml"));
        } catch (java.io.IOException e) {
            log.warnT(e, "log.plugin.save-config-fail", "保存 config.yml 失败: {0}", e);
        }
    }

    // ===== 生命周期入口（由上帝类 onEnable/onDisable 委托调用） =====

    /**
     * onEnable 业务流程（不含 instance 赋值，由上帝类处理）。
     */
    public void onEnable() {
        // 0) 注册 Platform 默认实现（必须最先执行：EULA 读取经 PlatformYaml → Platforms.get()）
        //    修复：1.3.0 曾把该绑定放在 EULA 校验之后，导致首次启动 EULA 读取抛
        //    "未找到 Platform 实现" 而误判未同意协议、禁用插件。
        PlatformBukkitImpl.setCurrentPlugin(plugin);
        Platforms.bind(new PlatformBukkitImpl(plugin));

        // 0.5) EULA 使用/开发协议校验
        plugin.setEulaConfig(ConfigManager.initEulaConfig(plugin));
        if (!plugin.getEulaConfig().isAccepted()) {
            EulaConfig.promptDisabled(plugin.getLogger());
            plugin.getServer().getPluginManager().disablePlugin(plugin);
            return;
        }

        plugin.saveDefaultConfig();

        // 0.1) 加载版本适配器
        // 幂等重复绑定（已在 0 步绑定；版本模块可经 ServiceLoader 覆盖）
        PlatformBukkitImpl.setCurrentPlugin(plugin);
        Platforms.bind(new PlatformBukkitImpl(plugin));

        // 0.5) 国际化：尽早加载语言包
        initLanguageConfig();

        // 1) 读取核心运行参数
        loadCoreConfig();
        // 1.25) pages.yml
        loadPagesConfig();
        // 1.5) 数据贡献
        handleUploadContribution();
        // 2) 生成 gateway/ 默认配置 + 解析前端资源目录
        File gatewayDir = ConfigManager.ensureGatewayFiles(plugin);
        plugin.setWebRootDir(ConfigManager.resolveWebRoot(plugin, plugin.getFileProxy(), webConfig("web.root", "")));
        File webRoot = plugin.getWebRootDir();
        // 2.5) 登录插件抽象工厂
        LoginProviderFactory.configure(new LoginProviderContext(plugin));
        if (plugin.getServer().getPluginManager().getPlugin("AuthMe") != null) {
            LoginProviderFactory.register(new AuthMeLoginProvider());
        }
        if (plugin.getServer().getPluginManager().getPlugin("OpeNLogin") != null
                || plugin.getServer().getPluginManager().getPlugin("nLogin") != null) {
            LoginProviderFactory.register(new NLoginLoginProvider());
        }
        // 3) 日志门面 + 级别过滤
        LogKit.init(plugin.getLogger(), coreConfig().getString("log.level", "INFO"));
        // 3.05) 玩家身份模型（1.6.4 兼容）：必须在任何权限/登录逻辑之前装配
        applyIdentityConfig();
        // 3.25) 国际化（日志就绪后再次装配）
        initLanguageConfig();
        // 3.5) Web 内容缓存
        initWebCache();
        // 3.6) 请求级拦截器 / CORS 声明注册中心
        plugin.setWebInterceptorRegistry(new WebInterceptorRegistry());
        plugin.setCorsRegistry(new CorsRegistry());
        // 3.8) ORM（YAML 后端）装配
        File yamlOrmDir = resolveYamlOrmDir();
        YAML.Pojo.init(yamlOrmDir);
        log.infoT("log.plugin.orm-yaml-ready", "ORM(YAML) 已装配: dataDir={0}", yamlOrmDir);
        // 3.9) ORM（SQL 后端）装配
        SqlBackendExecutor.init(plugin.getPlatform());
        // 3.95) 自动运维：meta 版本表 + 全事务（默认文件复制 / init.sql / 迁移 / 种子；受 auto.ops.* 控制）
        DataSpec autoOpsSpec = new DataSpec();
        autoOpsSpec.setPluginName("SOYSHTTPOverMC");
        autoOpsSpec.setSchemaVersion(4); // 主插件 schema 版本（V1 建索引 / V2 加 vip_level / V3 权限表主键自增 / V4 加 soys_sso_ticket）
        autoOpsSpec.setDataRoots(new String[]{"data"});
        autoOpsSpec.setSqlRoots(new String[]{"sql"});
        autoOpsSpec.setTableClasses(new Class<?>[]{
                SoysPermUser.class,
                SoysPermGroup.class,
                SoysPermPermission.class,
                SoysPermUserGroup.class,
                RememberCredential.class,
                SoysApiKey.class,
                SoysSsoTicket.class
        });
        String autoOpsErr = AutoOps.install(
                plugin.getPlatform(), plugin.getClass().getClassLoader(), autoOpsSpec);
        plugin.setMainDataSpec(autoOpsSpec);
        if (autoOpsErr != null) {
            // 失败策略二态（auto.ops.fail）：disable（默认）= 主插件自身失败 → 禁用 SOYS 本体；
            // warn = 跳过并告警继续。
            String failAct = AutoOps.failAction(plugin.getPlatform());
            if ("warn".equalsIgnoreCase(failAct)) {
                log.warnT("log.autoops.fail-warn-skip", "自动运维初始化失败（auto.ops.fail=warn，跳过继续）: {0}", autoOpsErr);
            } else {
                log.errorT("log.autoops.fail-disable", "自动运维初始化失败（auto.ops.fail=disable，禁用 SOYSHTTPOverMC）: {0}", autoOpsErr);
                plugin.getServer().getPluginManager().disablePlugin(plugin);
                return;
            }
        }

        // 3.97) 跨服同步存储（ORM 实体化：DATA 路由 SQL→YAML；须在 AutoOps 之后装配）
        initStorage();

        // 4) 安全网关 + TLS 上下文
        rebuildGateway(gatewayDir);
        // 4.5) AuthMe 网页登录接入
        setupAuthIntegration();
        // 5) 注解式 API 框架 + 网页登记 + 事件监听 + 系统级 API
        initApiFramework(gatewayDir);
        // 5.5) 读取 HTTP 后端模式
        HttpBackendMode backendMode = HttpBackendMode.from(coreConfig().getString("http-backend.mode", "direct"));
        // 6.5) 对外集成门面
        initApiImpl();

        // 6.75) 静态可打开界面纳入【统一注册通道】+ 网页访问权限检查器
        PagesConfig.Manual.register(plugin, plugin.getWebRegistry());
        plugin.setPagePermissionChecker(PagesConfig.Manual.buildPermissionChecker(plugin));

        // 7) 统计 / 状态 API / 前端处理器 / 通道消息处理
        RequestStats stats = initFrontend(webRoot);
        // 8) 三协议嗅探器
        initSniffer(stats);
        // 9) 命令
        initCommand();
        // 10) 就绪事件
        try {
            plugin.getServer().getPluginManager().callEvent(new SoysReadyEvent(plugin.getApi()));
        } catch (Throwable ignored) {
        }

        logStartup(webRoot);
    }

    /**
     * onDisable 业务流程（不含 instance 清空，由上帝类处理）。
     */
    public void onDisable() {
        LoginProviderFactory.shutdownAll();
        plugin.setLoginProvider(null);
        // 清空自定义网络传输全局注册表（避免旧实例 / 附属插件卸载后传输器泄漏）
        com.github.cocosoys.mc.soyshttpovermc.web.NetworkTransports.clear();
        // 先卸载 adapter 嗅探器（v1_6x / v1_7x / v1_16x ...）：停止 accept/HTTP 线程并恢复被替换的监听 ServerSocket
        HttpSnifferInstaller installer = activeSnifferInstaller;
        activeSnifferInstaller = null;
        if (installer != null) {
            Object handle = plugin.getSnifferHandle();
            try {
                installer.uninstall(handle);
            } catch (Throwable t) {
                log.warnT(t, "log.sniffer.adapter-uninstall-fail",
                        "卸载版本兼容嗅探器({0})失败: {1}", installer.id(), describeError(t), t);
            }
            plugin.setSnifferHandle(null);
        }
        if (plugin.getSniffer() != null) {
            plugin.getSniffer().uninstall();
            plugin.setSniffer(null);
        }
        // 关停 WebSocket 隧道共享上游 eventLoop（daemon 线程，弃用后再次使用会按需重建）
        try {
            com.github.cocosoys.mc.soyshttpovermc.web.upstream.WsTunnel.shutdown();
        } catch (Throwable ignored) {
        }
        if (plugin.getStandaloneServer() != null) {
            try {
                plugin.getStandaloneServer().shutdown();
            } catch (Throwable ignored) {
            }
        }
        if (plugin.getHttpBackend() != null) {
            try {
                plugin.getHttpBackend().shutdown();
            } catch (Throwable ignored) {
            }
        }
        if (plugin.getSyncStorage() != null) {
            try {
                plugin.getSyncStorage().shutdown();
            } catch (Throwable ignored) {
            }
            plugin.setSyncStorage(null);
        }
        log.infoT("log.plugin.disabled", "HTTP-Over-MC 已关闭");
    }

    // ===== 配置 / 状态查询（public，外部经 getDelegate() 调用） =====

    /**
     * language.yml 配置对象（国际化：current/rule/sources）；reload 时由 ConfigManager 重新装配。
     */
    public YamlConfiguration getLanguageConfig() {
        LanguageConfig cfg = plugin.getLanguageConfig();
        return cfg == null ? null : cfg.raw();
    }

    /**
     * 持久化 language.yml（切换语言 / 修改语言源后调用）。
     */
    public void saveLanguageConfig() {
        LanguageConfig cfg = plugin.getLanguageConfig();
        if (cfg != null) cfg.save(plugin);
    }

    /**
     * 重新装配 pages.yml（web.* 前端资源 + pages.page/auto 手动登记）。缺失时落内置默认。
     */
    public void loadPagesConfig() {
        plugin.setPagesConfig(ConfigManager.initPagesConfig(plugin));
    }

    /**
     * 装配玩家身份模型（config.yml → permission.identity）。
     *
     * <p>必须在任何权限判定 / 登录签发之前调用；幂等，/soyshttp reload 会再次调用。
     * 内部同时清空 {@code PlayerNames} 的权威名缓存。</p>
     */
    public void applyIdentityConfig() {
        IdentityConfig cfg = IdentityConfig.load(coreConfig());
        cfg.apply();
    }

    /**
     * pages.yml 配置对象（web.* 段 / pages 段统一在此；可能为 null=文件落盘失败）。
     */
    public YamlConfiguration getPagesConfig() {
        PagesConfig cfg = plugin.getPagesConfig();
        return cfg == null ? null : cfg.raw();
    }

    /**
     * 读取 pages.yml web.* 配置项（如 web.home / web.root / web.cache.max-bytes）。缺省返回默认值。
     */
    public String webConfig(String path, String def) {
        PagesConfig cfg = plugin.getPagesConfig();
        return cfg == null ? def : cfg.web(path, def);
    }

    /**
     * 写入 pages.yml 的 {@code web.home} 并持久化。
     */
    public void setWebHome(String value) {
        if (plugin.getPagesConfig() == null) loadPagesConfig();
        PagesConfig cfg = plugin.getPagesConfig();
        if (cfg != null) cfg.setWebHome(plugin, value);
    }

    /**
     * 注册热重载钩子。
     */
    public void registerReloadHook(ReloadHttpConfigHandler handler) {
        if (handler != null) plugin.getReloadHooks().add(handler);
    }

    /**
     * HTTPS（TLS 引擎）是否可用
     */
    public boolean isTlsEnabled() {
        return plugin.getTlsFactory() != null;
    }

    /**
     * 本服存储标识（群组服=server-name；独立服=standalone-&lt;host&gt;:&lt;port&gt;）。
     */
    public String storageServerId() {
        if (plugin.getProxyPlatform() != ProxyPlatform.STANDALONE
                && plugin.getServerName() != null && !plugin.getServerName().isEmpty()) {
            return plugin.getServerName();
        }
        return "standalone-" + getMcHost() + ":" + getMcPort();
    }

    /**
     * 手动上报入口（/soyshttp report）。
     */
    public void reportContribution() {
        uploadContribution();
    }

    /**
     * /soyshttp reload：热重载日志级别 + 网关策略与 TLS 配置 + 存储后端。
     */
    public void reloadHttpConfig() {
        reloadCoreConfig();
        initLanguageConfig();
        loadPagesConfig();
        // 重建网页访问权限检查器（pages.yml 权限配置可能已修改）
        plugin.setPagePermissionChecker(PagesConfig.Manual.buildPermissionChecker(plugin));
        String levelRaw = coreConfig().getString("log.level", "INFO");
        LogKit.setLevel(levelRaw);
        // 身份模型（permission.identity 可能已修改；同时清空权威名缓存）
        applyIdentityConfig();
        initStorage();
        File gatewayDir = ConfigManager.ensureGatewayFiles(plugin);
        rebuildGateway(gatewayDir);
        if (plugin.getApiRegistry() != null) {
            CombinedPermissionService cps = new CombinedPermissionService(plugin, plugin.getGateway());
            plugin.setCombinedPermissionService(cps);
            plugin.getApiRegistry().setPermissionService(cps);
            plugin.getApiRegistry().setPlayerResolver(cps::subjectOf);
        }
        setupAuthIntegration();
        if (plugin.getAuthService() != null) {
            plugin.getAuthService().setBridge(plugin.getAuthLoginBridge());
        }
        if (plugin.getWebRegistry() != null) {
            // 先卸载上次 pages.yml 注册的页面（tag 标记），再重新注册，避免已删除路径/昵称残留内存
            plugin.getWebRegistry().unregisterByTag(PagesConfig.NAME);
            PagesConfig.Manual.register(plugin, plugin.getWebRegistry());
        }
        if (plugin.getWebFrontend() != null) {
            plugin.getWebFrontend().setHomeSpec(webConfig("web.home", ""));
        }
        for (ReloadHttpConfigHandler h : new java.util.ArrayList<>(plugin.getReloadHooks())) {
            try {
                h.onReload();
            } catch (Throwable t) {
                log.warnT("log.plugin.reload-hook-fail", "热重载钩子执行失败，已跳过: {0}", t.getMessage());
            }
        }
        try {
            plugin.getServer().getPluginManager().callEvent(new HttpConfigReloadEvent());
        } catch (Throwable ignored) {
        }
    }

    // ===== 本服地址 / 拓扑查询（原 public，有逻辑，移至代理类） =====

    /**
     * 本服对外 host：优先 config.yml 的 {@code mc.public-host}，
     * 否则 {@code mc.host}，再回退 server.properties 的 server-ip → 127.0.0.1。
     */
    public String getMcHost() {
        return ConfigManager.resolveMcPublicHost(plugin,
                coreConfig().getString("mc.host", ""), coreConfig().getString("mc.public-host", ""));
    }

    /**
     * 本服对外 port：优先 config.yml 的 {@code mc.public-port}，
     * 否则 {@code mc.port}，再回退 server.properties 的 server-port → 运行期端口。
     */
    public int getMcPort() {
        return ConfigManager.resolveMcPublicPort(plugin,
                coreConfig().getInt("mc.port", 0), coreConfig().getInt("mc.public-port", 0));
    }

    // ===== private 初始化方法 =====

    /**
     * 解析 ORM（YAML 后端）实体数据存放目录。
     */
    private File resolveYamlOrmDir() {
        String fileCfg = coreConfig().getString("storage.backends.yaml.file", "data");
        File dataFolder = plugin.getDataFolder();
        String p = fileCfg == null ? "" : fileCfg.trim();
        File target = p.isEmpty() ? dataFolder : new File(dataFolder, p);
        if (!target.exists()) {
            target.mkdirs();
        }
        return target;
    }

    /**
     * 装配 Web 内容缓存（pages.yml web.cache.* / web.large-file-*）。
     */
    private void initWebCache() {
        try {
            long cacheMaxBytes = Long.parseLong(webConfig("web.cache.max-bytes", null));
            int cacheMaxEntries = webConfig("web.cache.max-entries", null) == null
                    ? 1024 : Math.max(1, Integer.parseInt(webConfig("web.cache.max-entries", null)));
            long cacheTtlSeconds = Long.parseLong(webConfig("web.cache.ttl-seconds", null));
            java.util.Set<String> pinned = new java.util.LinkedHashSet<>(
                    plugin.getPagesConfig() == null ? java.util.Collections.emptyList()
                            : plugin.getPagesConfig().getStringList("web.cache.pinned"));
            long largeThreshold = webConfig("web.large-file-threshold", null) == null
                    ? cacheMaxBytes : Long.parseLong(webConfig("web.large-file-threshold", null));
            plugin.setLargeFileMaxBytes(webConfig("web.large-file-max-bytes", null) == null
                    ? 128L * 1024 * 1024 : Long.parseLong(webConfig("web.large-file-max-bytes", null)));
            plugin.setLargeFileLoaderRegistry(new LargeFileLoaderRegistry(largeThreshold));
            plugin.setWebContentCache(new WebContentCache(
                    cacheMaxEntries, cacheMaxBytes, cacheTtlSeconds, pinned, plugin.getLargeFileLoaderRegistry()));
            log.infoT("log.plugin.web-cache-ready",
                    "Web 内容缓存已装配: maxBytes={0} maxEntries={1} ttl={2}s pinned={3} largeThreshold={4} largeMax={5}",
                    cacheMaxBytes, cacheMaxEntries, cacheTtlSeconds, pinned, largeThreshold, plugin.getLargeFileMaxBytes());
        } catch (Throwable t) {
            log.warnT(t, "log.plugin.web-cache-fail", "Web 内容缓存装配失败（将按无缓存运行）: {0}", t);
            plugin.setWebContentCache(null);
            plugin.setLargeFileLoaderRegistry(null);
        }
    }

    /**
     * 装配跨服同步存储（ORM 实体化：RecordSyncStorage 经 DATA 门面路由 SQL→YAML）。
     * 心跳定时写入 {@code instance:<serverId>}；跨服开启但未启用 SQL 时告警（YAML 单机文件不跨服）。
     */
    private void initStorage() {
        SyncStorage storage = new RecordSyncStorage();
        plugin.setSyncStorage(storage);
        boolean cross = coreConfig().getBoolean("storage.cross-server", false);
        if (cross && !DATA.sqlEnabled()) {
            log.warnT("log.storage.cross-server-not-sql",
                    "storage.cross-server=true 但未启用 SQL 后端（YAML 单机文件不跨服同步）——请启用 mysql 并指向同一数据库");
        }
        final SyncStorage s = storage;
        plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, () -> {
            try {
                s.heartbeat(storageServerId(),
                        plugin.getServerName() == null || plugin.getServerName().isEmpty() ? plugin.getName() : plugin.getServerName(),
                        getMcHost(), getMcPort());
            } catch (Throwable ignored) {
            }
        }, 0L, 30L * 20L);
        log.infoT("log.plugin.sync-storage-ready", "跨服同步存储已装配: serverId={0} 后端={1}", storageServerId(), storage.describe());
    }

    /**
     * 解析 JWT 密钥。
     */
    private byte[] resolveJwtSecret() {
        byte[] local = ConfigManager.loadOrCreateTokenSecret(plugin);
        SyncStorage s = plugin.getSyncStorage();
        if (s != null && s.isAvailable()) {
            byte[] global = s.loadOrCreateJwtSecret(local);
            if (global != null) {
                log.infoT("log.plugin.jwt-secret-mysql", "JWT 密钥来源：MySQL 集中下发（跨服统一，serverId={0}）", storageServerId());
                return global;
            }
            log.warnT("log.plugin.jwt-secret-fallback", "从共享存储读取 JWT 密钥失败，回退本地文件密钥（跨服验签可能不一致）");
        }
        return local;
    }

    /**
     * 数据贡献自动上报（受 upload.enabled 开关控制）。
     */
    private void handleUploadContribution() {
        if (!coreConfig().getBoolean("upload.enabled", false)) {
            return;
        }
        uploadContribution();
    }

    private void uploadContribution() {
        final String serverUrl = coreConfig().getString("upload.server", "https://api.cocosoys.com/report");
        final String address = getMcHost() + ":" + getMcPort();
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            java.net.HttpURLConnection conn = null;
            try {
                java.net.URL url = new java.net.URL(serverUrl);
                conn = (java.net.HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestProperty("Content-Type", MimeTypes.forExt("json"));
                String body = JsonWriter.write(new UploadContributionBody(address));
                conn.getOutputStream().write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                int code = conn.getResponseCode();
                log.infoT("log.plugin.upload-done", "数据贡献已上报: {0} -> HTTP {1}", address, code);
            } catch (Throwable t) {
                log.warnT("log.plugin.upload-fail", "数据贡献上报失败（不影响插件运行）: {0}", t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    /**
     * 数据贡献上报体（当前单字段 {@code server}；后续扩展统计字段时在此追加并补注释）。
     */
    private static final class UploadContributionBody {

        /**
         * 服务器公网地址（IP:端口，如 127.0.0.1:25564），仅用于匿名统计。
         */
        private final String server;

        private UploadContributionBody(String server) {
            this.server = server;
        }

        public String getServer() {
            return server;
        }
    }

    /**
     * 装配国际化环境（language.yml）。
     */
    private void initLanguageConfig() {
        plugin.setLanguageConfig(ConfigManager.initLanguageConfig(plugin));
    }

    /**
     * 从 config.yml 读取核心运行参数。
     */
    private void loadCoreConfig() {
        // 读取 HTTP 后端模式
        HttpBackendMode backendMode = HttpBackendMode.from(coreConfig().getString("http-backend.mode", "direct"));
        plugin.setHttpBackendMode(backendMode);

        plugin.setProxyPlatform(ProxyDetector.detect(plugin.getPlatform()));
        log.infoT("log.plugin.proxy-topology", "运行拓扑探测: {0}", plugin.getProxyPlatform());
        plugin.setServerName(coreConfig().getString("proxy.server-name", ""));
        plugin.setProxyAddress(coreConfig().getString("proxy.proxy-address", ""));
        plugin.setMcHost(getMcHost());
        plugin.setMcPort(getMcPort());
        plugin.setSnifferEnabled(coreConfig().getBoolean("sniffer.enabled", true));
        plugin.setMaxBody(coreConfig().getInt("sniffer.max-body-bytes", 8 * 1024 * 1024));
    }

    /**
     * 初始化注解式 API 框架。
     */
    private void initApiFramework(File gatewayDir) {
        ConfigurationSection gwCfg = GatewayConfig.loadYml(new File(gatewayDir, "config.yml"));
        String apiPrefix = gwCfg == null ? "/api" : gwCfg.getString("api-prefix", "/api");

        plugin.setApiRegistry(new ApiRegistry(plugin));
        plugin.getApiRegistry().setPathPrefix(apiPrefix);
        CombinedPermissionService cps = new CombinedPermissionService(plugin, plugin.getGateway());
        plugin.setCombinedPermissionService(cps);
        plugin.getApiRegistry().setPermissionService(cps);
        plugin.getApiRegistry().setPlayerResolver(cps::subjectOf);
        if (plugin.getAuthLoginBridge() != null) {
            plugin.getApiRegistry().setTokenUpgrader(plugin.getAuthLoginBridge()::upgradeHeadersIfOnline);
        }

        this.contractInjector = new ContractInjector(plugin);
        plugin.setWebRegistry(new WebRegistry(plugin.getName(), contractInjector));
        // 登记表变更（覆盖注册/按 tag 或插件卸载）时主动失效 Web 内容缓存（含 pinned 常驻条目）
        plugin.getWebRegistry().setContentCache(plugin.getWebContentCache());
        // 契约注入器不再需要反向注入注册表：契约原语（spaFallback 等）统一经 ApiToolkitApi 获取

        plugin.setGatewayEventListener(new GatewayEventListener());
        plugin.getGatewayEventListener().setDebugEnabled(plugin.isDebugEventsEnabled());
        plugin.getServer().getPluginManager().registerEvents(plugin.getGatewayEventListener(), plugin);
        plugin.getServer().getPluginManager().registerEvents(
                new ApiLifecycleListener(plugin.getApiRegistry(), plugin.getWebRegistry(), plugin), plugin);

        ISystemService systemService = new SystemServiceImpl(plugin.getMcPort());
        plugin.getApiRegistry().register(new SystemController(systemService));

        plugin.setAuthService(new AuthServiceImpl(plugin.getAuthLoginBridge()));
        plugin.getApiRegistry().register(new AuthController(plugin.getAuthService()));

        // 补注匿名端点探测器（@Anonymous 认证门放行；网关在 apiRegistry 创建前已 rebuild，幂等同步到 AuthPolicy）
        if (plugin.getGateway() != null) {
            plugin.getGateway().setAnonymousProbe(plugin.getApiRegistry());
        }

        // Swagger 自文档访问守卫（/swagger 命名空间；开关随 gateway/config.yml swagger.enabled，reload 时同步）
        // 调试端点（切换玩家 / 粘贴 X-API-Key）：调试凭证只进 Swagger 页面 JS 作用域、不写浏览器 cookie；
        // apiKeyHeader 取 auth.yml header 配置（reload 修改 header 后需重启插件生效，该配置极少变更）。
        AuthPolicy swaggerAuthPolicy = plugin.getGateway() == null ? null : plugin.getGateway().getAuthPolicy();
        swaggerGuard = new SwaggerGuardInterceptor(
                plugin.getApiRegistry().getPlayerResolver(),
                gwCfg == null || gwCfg.getBoolean("swagger.enabled", true),
                plugin.getAuthLoginBridge() == null ? null : plugin.getAuthLoginBridge()::issueToken,
                presented -> verifySwaggerApiKey(swaggerAuthPolicy, presented),
                swaggerAuthPolicy == null ? "X-API-Key" : swaggerAuthPolicy.getHeader());
        plugin.getWebInterceptorRegistry().register(swaggerGuard);
        // 注入游客调试 nonce 校验器：仅经 switch-guest 服务端签发且未过期的 nonce 才能触发身份剥离，
        // 客户端无法自行声明游客身份（无全局鉴权后门）。reload 仅 setEnabled、守卫实例不变，无需重设。
        AuthUtils.setDebugGuestVerifier(swaggerGuard::isValidDebugGuest);
    }

    /**
     * Swagger 调试栏"粘贴 X-API-Key"校验：存在 && 启用 && 未过期 → 返回指纹与绑定玩家；无效返回 null。
     * 绑定玩家名仅作展示（soys_api_key.uuid 可空；一期仅存储，判定仍按 key 自身权限链）。
     */
    private static SwaggerGuardInterceptor.ApiKeyInfo verifySwaggerApiKey(AuthPolicy authPolicy, String presented) {
        if (authPolicy == null || presented == null || presented.isEmpty()) return null;
        ApiKeyStore store = authPolicy.getApiKeyStore();
        SoysApiKey k = store.findByPresented(presented);
        if (k == null || !k.isEnabled()) return null;
        Date expiry = k.getExpiry();
        if (expiry != null && expiry.before(new Date())) return null;
        return new SwaggerGuardInterceptor.ApiKeyInfo(k.getFingerprint(), k.getPlayer());
    }

    /**
     * 装配网页登录接入（登录插件 SPI）。
     */
    private void setupAuthIntegration() {
        plugin.setAuthLoginBridge(null);
        if (plugin.getApiRegistry() != null) {
            plugin.getApiRegistry().setTokenUpgrader(null);
        }
        if (plugin.getGateway() == null) return;
        SessionTokenIssuer issuer = null;
        for (CredentialIssuer i : plugin.getGateway().getIssuers()) {
            if (i instanceof SessionTokenIssuer) {
                issuer = (SessionTokenIssuer) i;
                break;
            }
        }
        if (issuer == null) {
            log.infoT("log.plugin.session-token-disabled",
                    "未启用 session-token 颁发器，网页登录流程未启用（如需启用，请在 gateway/issuers/session-token.yml 设 enabled: true）");
            return;
        }
        issuer.setSecret(resolveJwtSecret());
        issuer.setSyncStorage(plugin.getSyncStorage());
        issuer.setServerId(storageServerId());
        plugin.setAuthLoginBridge(new AuthLoginBridge(issuer));
        // 注入自动登录配置（记住我 / IP 匹配 / 设备指纹双因子 / 票据，gateway/policies/auth.yml auto.login.*）
        AuthPolicy authPolicy = plugin.getGateway() == null ? null : plugin.getGateway().getAuthPolicy();
        boolean ttlEnable = authPolicy == null ? true : authPolicy.isRememberEnabled();
        long ttlDays = Math.max(1, authPolicy == null ? 7 : authPolicy.getRememberTtlDays());
        boolean ipEnabled = authPolicy != null && authPolicy.isIpEnabled();
        boolean fpEnabled = authPolicy != null && authPolicy.isFpEnabled();
        boolean fpStrict = authPolicy == null || authPolicy.isFpStrict();
        int ticketTtl = authPolicy == null ? 60 : authPolicy.getTicketTtlSeconds();
        boolean ticketLink = authPolicy == null || authPolicy.isTicketLinkEnabled();
        plugin.getAuthLoginBridge().setAutoLoginConfig(ttlEnable, ttlDays * 86400_000L, ipEnabled,
                fpEnabled, fpStrict, ticketTtl, ticketLink);
        // 票据签发审计：本服标识（与 JWT 颁发器同一来源）
        plugin.getAuthLoginBridge().setServerId(storageServerId());
        // Cookie 属性（多子域名共享 / HTTPS 加固；auth.yml cookie.*）
        plugin.getAuthLoginBridge().setCookieAttributes(
                authPolicy == null ? "" : authPolicy.getCookieDomain(),
                authPolicy != null && authPolicy.isCookieSecure(),
                authPolicy == null ? "Lax" : authPolicy.getCookieSameSite());
        // SSO 回跳来源白名单（callback 回跳目标 origin 校验复用）
        plugin.getAuthLoginBridge().setSsoAllowedOrigins(
                authPolicy == null ? null : authPolicy.getSsoAllowedOrigins());
        if (plugin.getApiRegistry() != null) {
            plugin.getApiRegistry().setTokenUpgrader(plugin.getAuthLoginBridge()::upgradeHeadersIfOnline);
        }

        String want = plugin.getGateway() == null ? "" : plugin.getGateway().getLoginProviderName();
        plugin.setLoginProvider((want == null || want.trim().isEmpty())
                ? LoginProviderFactory.active()
                : LoginProviderFactory.get(want.trim()));
        if (plugin.getLoginProvider() == null || !plugin.getLoginProvider().isAvailable()) {
            log.warnT("log.plugin.login-provider-unavailable",
                    "登录插件提供者不可用{0}：网页登录将进入【免密码模式】（仅输入用户名即可签发令牌，令牌权限受 PlayerPermissionService 约束；建议接入 AuthMe 等登录插件）",
                    want == null || want.trim().isEmpty() ? "" : "（配置 login-provider=" + want + "）");
            plugin.setLoginProvider(null);
            return;
        }
        LoginProviderContext ctx = LoginProviderFactory.context();
        if (ctx != null) {
            plugin.getLoginProvider().init(ctx);
        }
        plugin.getLoginProvider().bind(plugin.getAuthLoginBridge());
        log.infoT("log.plugin.login-provider-ready", "登录插件已接入: {0}（{1}），网页登录密码校验可用",
                plugin.getLoginProvider().name(), plugin.getLoginProvider().displayName());
    }

    /**
     * 构造对外集成门面。
     */
    private void initApiImpl() {
        plugin.setApi(new SoysHttpOverMcApiImpl(plugin, plugin.getApiRegistry(), plugin.getWebRegistry(),
                plugin.getGateway(), plugin.getLargeFileLoaderRegistry(), plugin.getCorsRegistry()));
        // 模块扩展门面就绪：SoysExpansion.bootstrap 供附属插件零参数 register()
        SoysExpansion.bootstrap(plugin.getApi());
    }

    /**
     * 装配统计 / 状态 API / 前端处理器；返回统计实例供嗅探器复用。
     */
    private RequestStats initFrontend(File webRoot) {
        RequestStats stats = new RequestStats();
        IStatusService statusService = new StatusServiceImpl(stats, plugin.getMcPort());
        plugin.getApiRegistry().register(new StatusController(statusService));

        WebFrontendHandler web = new WebFrontendHandler(
                webRoot == null ? null : webRoot.getAbsolutePath(),
                webConfig("web.home", ""),
                plugin.getApiRegistry(), plugin.getWebRegistry(),
                plugin.getWebContentCache(), plugin.getLargeFileMaxBytes(),
                plugin.getCorsRegistry(), plugin.getWebInterceptorRegistry(),
                () -> plugin.getPagePermissionChecker(),
                () -> plugin.getCombinedPermissionService(),
                contractInjector);
        plugin.setWebFrontend(web);

        // Swagger 自文档登记：UI 静态资源（jar /swagger-ui → /swagger/ui/**）+ OpenAPI JSON（动态）+ 根跳转
        // 访问门径由 SwaggerGuardInterceptor 统一裁决（仅已登录 OP；swagger.enabled=false 时 404）
        plugin.getWebRegistry().registerResourceDirectory(
                plugin, "/swagger/ui", plugin.getClass().getClassLoader(), "swagger-ui");
        plugin.getWebRegistry().registerNetworkPage(plugin.getName(),
                new SwaggerApiDocsPage(plugin.getApiRegistry(),
                        plugin.getDescription() == null ? null : plugin.getDescription().getVersion()),
                true);
        plugin.getWebRegistry().registerRedirect(plugin, "/swagger", "/swagger/ui/index.html");

        return stats;
    }

    /**
     * 启动 HTTP 服务：同端口嗅探模式安装 SocketSniffer，独立服务器模式启动 StandaloneHttpServer。
     */
    private void initSniffer(RequestStats stats) {
        // 读取 HTTP 后端模式（嗅探器 worker 线程已与 Netty IO 线程隔离，默认 direct 避免二次线程池嵌套）
        String modeStr = coreConfig().getString("http-backend.mode", "direct");
        HttpBackendMode mode = HttpBackendMode.from(modeStr);
        plugin.setHttpBackendMode(mode);
        log.infoT("log.sniffer.backend-mode", "HTTP 后端模式: {0}", mode.configName());

        // 根据模式创建对应的 HTTP 后端处理器
        HttpRequestHandler handler = createHttpBackend(mode);
        plugin.setHttpBackend(handler);

        TrustedProxyPolicy trustedProxyPolicy = buildTrustedProxyPolicy();
        log.infoT("log.sniffer.trust-proxy", "X-Forwarded-For 信任策略: {0}", trustedProxyPolicy.describe());

        if (mode == HttpBackendMode.STANDALONE_SERVER) {
            // 独立服务器模式：启动 StandaloneHttpServer，不安装嗅探器
            initStandaloneServer(handler, stats, trustedProxyPolicy);
            return;
        }

        if (!plugin.isSnifferEnabled()) {
            return;
        }

        int httpConcurrency = Math.max(1, coreConfig().getInt("sniffer.http-concurrency", 4));
        int httpQueue = Math.max(1, coreConfig().getInt("sniffer.http-queue-size", 8));
        int keepAliveIdleSeconds = Math.max(1, coreConfig().getInt("sniffer.keep-alive-idle-seconds", 30));

        // 上游转播路由表：adapter 反射嗅探器（v1_7x/v1_16x/...）的 WebSocket 升级隧道按前缀匹配需要它
        com.github.cocosoys.mc.soyshttpovermc.web.upstream.UpstreamRegistry upstreams =
                plugin.getWebRegistry() == null ? null : plugin.getWebRegistry().upstreamRegistry();

        // 1) 优先尝试版本兼容嗅探器（adapter v1_7x / v1_6x 经 SPI 注册；版本判断在 adapter 侧）
        HttpSnifferInstaller installer = HttpSnifferInstallers.find();
        if (installer.supported()) {
            HttpSnifferDeps deps = new HttpSnifferDeps(plugin, handler, () -> true,
                    plugin.getMaxBody(), stats, plugin.getGateway(),
                    getTlsEngineSupplier(), getTlsSslContextSupplier(), trustedProxyPolicy.isEnabled(),
                    httpConcurrency, httpQueue, keepAliveIdleSeconds, upstreams, trustedProxyPolicy);
            try {
                Object handle = installer.install(deps);
                if (handle != null) {
                    plugin.setSnifferHandle(handle);
                    activeSnifferInstaller = installer;
                    log.infoT("log.sniffer.selected", "当前生效的嗅探器实现: {0}", "adapter/" + installer.id());
                    log.infoT("log.sniffer.adapter-installed", "已安装版本兼容嗅探器: {0}", installer.id());
                    log.infoT("log.upstream.ws-scope-extended",
                            "版本兼容嗅探器({0}) 已启用上游 HTTP/WebSocket 转播（前缀匹配 {1}）",
                            installer.id(), upstreams == null ? "未注入" : "已注入");
                    return;
                }
                log.warnT("log.sniffer.adapter-install-empty",
                        "版本兼容嗅探器({0})安装返回空句柄，回退内置嗅探器", installer.id());
            } catch (Throwable e) {
                log.warnT(e, "log.sniffer.adapter-install-fail",
                        "版本兼容嗅探器({0})安装失败，回退内置嗅探器: {1}", installer.id(), describeError(e), e);
            }
        }

        // 2) 回退 core 内置 SocketSniffer
        SocketSniffer builtinSniffer = new SocketSniffer(plugin, handler,
                () -> true, plugin.getMaxBody(), stats, plugin.getGateway(),
                getTlsEngineSupplier(), trustedProxyPolicy, httpConcurrency, httpQueue, keepAliveIdleSeconds);
        // 注入上游转播路由表：WebSocket 隧道需要它做前缀匹配；
        // 普通 HTTP 前缀转播不依赖本注入（WebFrontendHandler 自行读取 WebRegistry）。
        if (plugin.getWebRegistry() != null) {
            builtinSniffer.setUpstreamRegistry(plugin.getWebRegistry().upstreamRegistry());
        }
        plugin.setSniffer(builtinSniffer);
        log.infoT("log.sniffer.selected", "当前生效的嗅探器实现: {0}", "builtin SocketSniffer（core netty，无 adapter）");
        plugin.getSniffer().install();
    }

    /** 打印异常类型/消息及最内层根因，避免泛化日志掩盖 UnsupportedClassVersionError 等真实原因。 */
    private static String describeError(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        String rootDesc = root.getClass().getName() + (msg == null || msg.isEmpty() ? "" : ": " + msg);
        if (root == t) {
            return rootDesc;
        }
        return t.getClass().getName() + " (root cause: " + rootDesc + ")";
    }

    private TrustedProxyPolicy buildTrustedProxyPolicy() {
        boolean trust = coreConfig().getBoolean("mc.trust-proxy", false);
        java.util.List<String> cidrs = coreConfig().getStringList("mc.trusted-proxies");
        TrustedProxyPolicy policy = TrustedProxyPolicy.of(trust, cidrs);
        for (String invalid : policy.invalidEntries()) {
            log.warnT("log.sniffer.trust-proxy-invalid-cidr",
                    "忽略无效的可信代理 CIDR: {0}", invalid);
        }
        if (trust && !policy.isEnabled()) {
            log.warnT("log.sniffer.trust-proxy-no-cidr",
                    "mc.trust-proxy=true 但 mc.trusted-proxies 为空或全部无效，X-Forwarded-For 将被忽略");
        }
        return policy;
    }

    /**
     * 启动独立 HTTP 服务器（standalone-server 模式）。
     */
    private void initStandaloneServer(HttpRequestHandler handler, RequestStats stats,
                                      TrustedProxyPolicy trustedProxyPolicy) {
        String host = getBackendString("standalone-server", "host", "0.0.0.0");
        int port = getBackendInt("standalone-server", "port", 25565);
        int maxBody = Math.max(1024, plugin.getMaxBody());
        int workers = Math.max(1, getBackendInt("standalone-server", "workers", 4));
        int queueCapacity = Math.max(1, getBackendInt("standalone-server", "queue-capacity", 64));

        StandaloneHttpServer server = new StandaloneHttpServer(
                plugin, handler, plugin.getGateway(), stats,
                host, port, getTlsEngineSupplier(), maxBody,
                plugin.getWebRegistry() == null ? null : plugin.getWebRegistry().upstreamRegistry(),
                trustedProxyPolicy, workers, queueCapacity);
        plugin.setStandaloneServer(server);
        try {
            server.start();
        } catch (Exception e) {
            log.errorT(e, "log.standalone.start-fail", "独立 HTTP 服务器启动失败: {0}", String.valueOf(e), e);
        }
    }

    /**
     * 根据模式创建对应的 HTTP 后端处理器。配置结构：http-backend.&lt;mode&gt;.&lt;key&gt;。
     */
    private HttpRequestHandler createHttpBackend(HttpBackendMode mode) {
        switch (mode) {
            case NETTY_EVENTLOOP: {
                int threads = getBackendInt("netty-eventloop", "threads", 2);
                return new NettyEventLoopRequestHandler(plugin.getWebFrontend(), threads);
            }
            case MEMORY_QUEUE: {
                int capacity = getBackendInt("memory-queue", "capacity", 1024);
                int workers = getBackendInt("memory-queue", "workers", 4);
                return new MemoryQueueRequestHandler(plugin.getWebFrontend(), capacity, workers);
            }
            case STANDALONE_SERVER:
            case DIRECT:
            default:
                return new DirectRequestHandler(plugin.getWebFrontend());
        }
    }

    /**
     * 读取 HTTP 后端配置：http-backend.&lt;mode&gt;.&lt;key&gt;，缺省用默认值。
     */
    private int getBackendInt(String mode, String key, int def) {
        return coreConfig().getInt("http-backend." + mode + "." + key, def);
    }

    /**
     * 读取 HTTP 后端字符串配置：http-backend.&lt;mode&gt;.&lt;key&gt;，缺省用默认值。
     */
    private String getBackendString(String mode, String key, String def) {
        return coreConfig().getString("http-backend." + mode + "." + key, def);
    }

    /**
     * TLS 服务端引擎供应器（无 TLS 工厂时返回 null）。
     */
    private Supplier<SSLEngine> getTlsEngineSupplier() {
        return plugin.getTlsFactory() == null ? null : plugin.getTlsFactory()::newServerEngine;
    }

    /**
     * TLS 上下文供应器（无 TLS 工厂时返回 null）：供 1.6.x 嗅探器在原生 Socket 上就地终止 TLS。
     */
    private Supplier<SSLContext> getTlsSslContextSupplier() {
        return plugin.getTlsFactory() == null ? null : plugin.getTlsFactory()::getSSLContext;
    }

    /**
     * 装配 /soyshttp 与简写 /shttp 命令。
     */
    private void initCommand() {
        SoysHttpCommand cmd = new SoysHttpCommand(plugin);
        plugin.setCommand(cmd);
        if (plugin.getCommand("soyshttp") != null) {
            plugin.getCommand("soyshttp").setExecutor(cmd);
            plugin.getCommand("soyshttp").setTabCompleter(cmd);
        }
        if (plugin.getCommand("shttp") != null) {
            plugin.getCommand("shttp").setExecutor(cmd);
            plugin.getCommand("shttp").setTabCompleter(cmd);
        }
    }

    /**
     * 启动 Banner。
     */
    private void printStartupBanner() {
        String[] lines = {
                "█   █ █████ █████ ████       ███  █   █ ████  ████      █   █  ███",
                "█   █   █     █  █   █      █   █ █   █ █     █   █     ██ ██ █",
                "█████   █     █  █████  ─── █   █ █   █ █████ ████  ─── █ █ █ █",
                "█   █   █     █  █          █   █  █ █  █     █ █       █   █ █",
                "█   █   █     █  █           ███    █   █████ █  █      █   █  ███"
        };
        for (String line : lines) {
            log.info(line);
        }
    }

    /**
     * 启动完成日志。
     */
    private void logStartup(File webRoot) {
        printStartupBanner();
        log.infoT("log.plugin.startup",
                "HTTP-Over-MC 已启动（同端口嗅探 + 前端服务 + 安全网关 + 注解式API）: mc={0}:{1} 嗅探器={2} 网关={3} HTTPS={4} API注册数={5} webroot={6} | {7} 三协议端口：MC / 明文 HTTP / HTTPS",
                plugin.getMcHost(), plugin.getMcPort(),
                plugin.isSnifferEnabled() ? I18n.t("log.plugin.on", "开") : I18n.t("log.plugin.off", "关"),
                plugin.getGateway() == null ? I18n.t("log.plugin.off", "关") : I18n.t("log.plugin.on", "开"),
                getTlsEngineSupplier() == null ? I18n.t("log.plugin.off", "关") : I18n.t("log.plugin.on", "开"),
                plugin.getApiRegistry() == null ? 0 : plugin.getApiRegistry().getRoutes().size(),
                webRoot == null ? I18n.t("log.plugin.webroot-builtin", "(jar 内置)") : webRoot.getAbsolutePath(),
                plugin.getMcPort());
    }

    /**
     * 从 gateway/ 目录重建网关（策略链 + TLS + debug-events 开关）。
     */
    private void rebuildGateway(File gatewayDir) {
        plugin.setGateway(null);
        plugin.setTlsFactory(null);
        ConfigurationSection gwCfg = GatewayConfig.loadYml(new File(gatewayDir, "config.yml"));
        plugin.setDebugEventsEnabled(gwCfg != null && gwCfg.getBoolean("debug-events", false));
        if (swaggerGuard != null) {
            swaggerGuard.setEnabled(gwCfg == null || gwCfg.getBoolean("swagger.enabled", true));
        }
        if (plugin.getGatewayEventListener() != null) {
            plugin.getGatewayEventListener().setDebugEnabled(plugin.isDebugEventsEnabled());
        }
        boolean gatewayEnabled = gwCfg != null && gwCfg.getBoolean("enabled", true);
        if (gatewayEnabled) {
            plugin.setGateway(new GatewayFilter());
            plugin.getGateway().setAnonymousProbe(plugin.getApiRegistry()); // 幂等：onEnable 时 apiRegistry 未建(null 无害)；reload 时注入真值
            plugin.getGateway().reload(gatewayDir);
            ConfigurationSection https = GatewayConfig.loadYml(new File(gatewayDir, "https.yml"));
            if (https != null && https.getBoolean("enabled", true)) {
                try {
                    plugin.setTlsFactory(new TlsContextFactory(plugin.getDataFolder(), https));
                    plugin.getTlsFactory().init();
                } catch (Exception e) {
                    log.errorT(e, "log.plugin.tls-init-fail",
                            "TLS 初始化失败，已禁用 HTTPS（客户端经 HTTPS 访问将被当作 MC 流量断开）。原因: {0}，详见堆栈",
                            e.getMessage());
                    plugin.setTlsFactory(null);
                }
            }
        }
        final Supplier<SSLEngine> tlsEngines = plugin.getTlsFactory() == null ? null : plugin.getTlsFactory()::newServerEngine;
        if (plugin.getSniffer() != null) {
            plugin.getSniffer().setGateway(plugin.getGateway());
            plugin.getSniffer().setTlsEngineSupplier(tlsEngines);
        }
    }
}
