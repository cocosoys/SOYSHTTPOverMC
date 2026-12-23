package com.github.cocosoys.mc.soyshttpovermc.adapter.compat;

import com.github.cocosoys.mc.soyshttpovermc.log.LogKit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 高版本（1.16+）NMS 连接对象与监听 ChannelFuture 列表的公共反射定位器。
 *
 * <p>反混淆服务端（Spigot / Paper）的 {@code MinecraftServer} 方法名与字段名会随版本变化：
 * 例如 1.20.1 为 {@code ad() / G}、1.20.4 为 {@code af() / H}、1.21.4 为 {@code ah() / G}。
 * 本类不再维护脆弱的候选名表，而是按类型定位：</p>
 * <ol>
 *   <li>调用 {@code MinecraftServer.getServer()} 取得服务端实例；</li>
 *   <li>扫描公开无参实例方法，返回类型简单名匹配目标类型（{@code ServerConnection} /
 *       {@code ServerConnectionListener}）且返回值非空即命中；</li>
 *   <li>方法未命中时，扫描实例字段（含父类）中字段类型匹配且值非空的字段；</li>
 *   <li>从连接对象中按字段泛型 {@code List<ChannelFuture>} 或运行时元素类型识别监听列表，
 *       记录实际命中的字段名；仅在无法确认类型且只有一个 List 字段时带 WARN 兜底。</li>
 * </ol>
 *
 * <p>本类零 Bukkit / NMS 编译期依赖，全部通过反射字符串访问，兼容 Java 8 字节码基线。</p>
 */
public final class NettyNmsConnectionLocator {

    private static final String MINECRAFT_SERVER_BASE = "net.minecraft.server.MinecraftServer";
    private static final String NETTY_CHANNEL_FUTURE = "io.netty.channel.ChannelFuture";

    private final LogKit log;
    private final String logTag;
    private final String i18nPrefix;
    private final String[] nmsSuffixes;
    private final String[] connectionTypeSimpleNames;

    /**
     * @param log                    适配器自身的日志门面（保留原适配器类名与日志前缀）
     * @param logTag                 日志标签，如 {@code v1_20}
     * @param i18nPrefix             日志 i18n 键前缀，如 {@code log.adapter.v120}
     * @param nmsSuffixes            1.16 的 NMS 包后缀（v1_16_R1/R2/R3）；1.17+ 传空数组
     * @param connectionTypeSimpleNames 连接对象类型的简单名（如 ServerConnection / ServerConnectionListener）
     */
    public NettyNmsConnectionLocator(LogKit log, String logTag, String i18nPrefix,
                                     String[] nmsSuffixes, String[] connectionTypeSimpleNames) {
        this.log = log;
        this.logTag = logTag;
        this.i18nPrefix = i18nPrefix;
        this.nmsSuffixes = nmsSuffixes == null ? new String[0] : nmsSuffixes.clone();
        this.connectionTypeSimpleNames = connectionTypeSimpleNames == null
                ? new String[0] : connectionTypeSimpleNames.clone();
    }

    /**
     * 定位服务端监听 {@code ChannelFuture} 列表；任一环节失败返回空列表并打印原因。
     */
    public List<?> locateListenerChannels() {
        Object serverConnection = findServerConnection();
        if (serverConnection == null) {
            return Collections.emptyList();
        }
        return extractPendingChannelFutureList(serverConnection);
    }

    // ===== 定位 ServerConnection / ServerConnectionListener =====

    private Object findServerConnection() {
        List<String> classNames = candidateServerClassNames();
        boolean anyClassFound = false;
        for (String className : classNames) {
            Class<?> serverClass;
            try {
                serverClass = Class.forName(className);
            } catch (ClassNotFoundException e) {
                continue;
            } catch (Throwable t) {
                log.warnT(i18nPrefix + ".conn-failed", fallbackConnFailed(), describeError(t));
                continue;
            }
            anyClassFound = true;

            Object instance;
            try {
                Method getServer = serverClass.getMethod("getServer");
                getServer.setAccessible(true);
                instance = getServer.invoke(null);
            } catch (Throwable t) {
                log.warnT(i18nPrefix + ".conn-failed", fallbackConnFailed(),
                        "MinecraftServer.getServer() 调用失败: " + describeError(t));
                continue;
            }
            if (instance == null) {
                log.warnT(i18nPrefix + ".conn-failed", fallbackConnFailed(),
                        "MinecraftServer.getServer() 返回 null");
                continue;
            }

            Located located = resolveByType(serverClass, instance);
            if (located != null) {
                log.infoT(i18nPrefix + ".conn-found", fallbackConnFound(),
                        located.value.getClass().getSimpleName(), located.origin);
                return located.value;
            }
            log.warnT(i18nPrefix + ".conn-not-found", fallbackConnNotFound(),
                    className, join(connectionTypeSimpleNames));
            return null;
        }
        if (!anyClassFound) {
            log.warnT(i18nPrefix + ".nms-not-found", fallbackNmsNotFound(),
                    join(classNames));
        }
        return null;
    }

    private Located resolveByType(Class<?> serverClass, Object instance) {
        Throwable lastError = null;

        // 1) 公开无参实例方法：按返回类型匹配，不依赖混淆后的方法名
        for (Method method : serverClass.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            if (method.getParameterTypes().length != 0) {
                continue;
            }
            if (!matchesConnectionType(method.getReturnType())) {
                continue;
            }
            try {
                method.setAccessible(true);
                Object value = method.invoke(instance);
                if (value != null) {
                    return new Located(value, "方法 " + method.getName() + "()");
                }
            } catch (Throwable t) {
                lastError = t;
            }
        }

        // 2) 字段回退：按字段声明类型匹配（含父类），不依赖混淆后的字段名
        for (Class<?> type = serverClass; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (!matchesConnectionType(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(instance);
                    if (value != null) {
                        return new Located(value, "字段 " + field.getName());
                    }
                } catch (Throwable t) {
                    lastError = t;
                }
            }
        }

        if (lastError != null) {
            log.debugT(i18nPrefix + ".conn-failed", fallbackConnFailed(),
                    "匹配到候选成员但反射取值失败: " + describeError(lastError));
        }
        return null;
    }

    private boolean matchesConnectionType(Class<?> type) {
        if (type == null) {
            return false;
        }
        String simpleName = type.getSimpleName();
        for (String allowed : connectionTypeSimpleNames) {
            if (allowed != null && allowed.equals(simpleName)) {
                return true;
            }
        }
        return false;
    }

    private List<String> candidateServerClassNames() {
        List<String> classNames = new ArrayList<>();
        if (nmsSuffixes.length == 0) {
            classNames.add(MINECRAFT_SERVER_BASE);
        } else {
            for (String suffix : nmsSuffixes) {
                classNames.add("net.minecraft.server." + suffix + ".MinecraftServer");
            }
        }
        return classNames;
    }

    // ===== 提取监听 ChannelFuture 列表 =====

    private List<?> extractPendingChannelFutureList(Object serverConnection) {
        Class<?> channelFutureClass = null;
        try {
            channelFutureClass = Class.forName(NETTY_CHANNEL_FUTURE);
        } catch (Throwable ignored) {
            // 无法加载接口类时退化为按接口全限定名递归判断
        }

        Map<String, List<?>> listFields = new LinkedHashMap<>();
        try {
            for (Class<?> type = serverConnection.getClass(); type != null && type != Object.class;
                 type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    if (!List.class.isAssignableFrom(field.getType())) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object raw = field.get(serverConnection);
                    if (!(raw instanceof List)) {
                        continue;
                    }
                    List<?> list = (List<?>) raw;
                    String fieldName = field.getName();
                    listFields.put(fieldName, list);
                    if (isChannelFutureListField(field, list, channelFutureClass)) {
                        log.infoT(i18nPrefix + ".channelfuture-found", fallbackChannelFutureFound(),
                                fieldName, list.size());
                        return list;
                    }
                }
            }
        } catch (Throwable t) {
            log.warnT(i18nPrefix + ".channelfuture-failed", fallbackChannelFutureFailed(),
                    describeError(t));
            return Collections.emptyList();
        }

        if (listFields.size() == 1) {
            Map.Entry<String, List<?>> only = listFields.entrySet().iterator().next();
            log.warnT(i18nPrefix + ".channelfuture-fallback", fallbackChannelFutureFallback(),
                    only.getKey(), only.getValue().size());
            return only.getValue();
        }

        log.warnT(i18nPrefix + ".channelfuture-not-found", fallbackChannelFutureNotFound(),
                serverConnection.getClass().getName(), listFields.keySet().toString());
        return Collections.emptyList();
    }

    private boolean isChannelFutureListField(Field field, List<?> list, Class<?> channelFutureClass) {
        if (isChannelFutureGenericType(field.getGenericType(), channelFutureClass)) {
            return true;
        }
        for (Object element : list) {
            if (element == null) {
                continue;
            }
            return isChannelFutureInstance(element, channelFutureClass);
        }
        return false;
    }

    private static boolean isChannelFutureGenericType(Type genericType, Class<?> channelFutureClass) {
        if (!(genericType instanceof ParameterizedType)) {
            return false;
        }
        ParameterizedType parameterized = (ParameterizedType) genericType;
        Type rawType = parameterized.getRawType();
        if (!(rawType instanceof Class) || !List.class.isAssignableFrom((Class<?>) rawType)) {
            return false;
        }
        Type[] args = parameterized.getActualTypeArguments();
        if (args.length != 1) {
            return false;
        }
        Class<?> argClass = rawClass(args[0]);
        if (argClass == null) {
            return false;
        }
        if (channelFutureClass != null) {
            return channelFutureClass.isAssignableFrom(argClass);
        }
        return NETTY_CHANNEL_FUTURE.equals(argClass.getName());
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class) {
            return (Class<?>) type;
        }
        if (type instanceof ParameterizedType) {
            Type raw = ((ParameterizedType) type).getRawType();
            return raw instanceof Class ? (Class<?>) raw : null;
        }
        if (type instanceof WildcardType) {
            Type[] upper = ((WildcardType) type).getUpperBounds();
            return upper.length > 0 ? rawClass(upper[0]) : null;
        }
        return null;
    }

    private static boolean isChannelFutureInstance(Object element, Class<?> channelFutureClass) {
        if (element == null) {
            return false;
        }
        if (channelFutureClass != null) {
            return channelFutureClass.isInstance(element);
        }
        return implementsInterfaceNamed(element.getClass(), NETTY_CHANNEL_FUTURE);
    }

    private static boolean implementsInterfaceNamed(Class<?> type, String interfaceName) {
        if (type == null) {
            return false;
        }
        if (interfaceName.equals(type.getName())) {
            return true;
        }
        for (Class<?> itf : type.getInterfaces()) {
            if (implementsInterfaceNamed(itf, interfaceName)) {
                return true;
            }
        }
        return implementsInterfaceNamed(type.getSuperclass(), interfaceName);
    }

    // ===== 日志默认文案（语言包缺失时的中文回退） =====

    private String prefix() {
        return "[adapter/" + logTag + "] ";
    }

    private String fallbackConnFound() {
        return prefix() + "定位 ServerConnection 成功: {0}（{1}）";
    }

    private String fallbackConnNotFound() {
        return prefix() + "未定位到 ServerConnection: {0} 中没有类型为 {1} 的无参 getter 或实例字段";
    }

    private String fallbackConnFailed() {
        return prefix() + "定位 ServerConnection 异常: {0}";
    }

    private String fallbackNmsNotFound() {
        return prefix() + "未找到 NMS MinecraftServer 类: {0}";
    }

    private String fallbackChannelFutureFound() {
        return prefix() + "监听 ChannelFuture 列表定位成功: 字段 {0}（{1} 个元素）";
    }

    private String fallbackChannelFutureNotFound() {
        return prefix() + "未找到 List<ChannelFuture> 字段: {0}（已检查 List 字段: {1}）";
    }

    private String fallbackChannelFutureFallback() {
        return prefix() + "未确认 ChannelFuture 类型，使用唯一 List 字段兜底: {0}（{1} 个元素）";
    }

    private String fallbackChannelFutureFailed() {
        return prefix() + "提取监听 ChannelFuture 列表失败: {0}";
    }

    private static String join(String[] values) {
        if (values == null || values.length == 0) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(values[i]);
        }
        return sb.append(']').toString();
    }

    private static String join(List<String> values) {
        return values == null ? "[]" : values.toString();
    }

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

    private static final class Located {
        private final Object value;
        private final String origin;

        private Located(Object value, String origin) {
            this.value = value;
            this.origin = origin;
        }
    }
}