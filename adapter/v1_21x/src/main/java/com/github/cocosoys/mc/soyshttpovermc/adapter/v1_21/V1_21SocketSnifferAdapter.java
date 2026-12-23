package com.github.cocosoys.mc.soyshttpovermc.adapter.v1_21;

import com.github.cocosoys.mc.soyshttpovermc.adapter.ServerVersion;
import com.github.cocosoys.mc.soyshttpovermc.adapter.compat.NettyNmsConnectionLocator;
import com.github.cocosoys.mc.soyshttpovermc.adapter.spi.SocketSnifferAdapter;
import lombok.CustomLog;

import java.util.List;

/**
 * 1.21.x 同端口嗅探器版本桥（目标 1.21.4）。
 *
 * <p>1.21.x 使用标准 {@code io.netty}，NMS 无版本包前缀。部分构建仍使用
 * {@code ServerConnection}，部分新版本使用 {@code ServerConnectionListener}；
 * 本类同时接受两种连接类型，统一交给 {@link NettyNmsConnectionLocator} 按成员类型扫描。</p>
 *
 * <p>1.21.4 Spigot 实测仍为 {@code ServerConnection}，成员为
 * {@code MinecraftServer#ah()} / 字段 {@code G}，因此不能依赖固定候选名。</p>
 */
@CustomLog
public class V1_21SocketSnifferAdapter implements SocketSnifferAdapter {

    /** 1.20.5+ 新类名与旧类名均纳入类型匹配。 */
    private static final String[] CONN_TYPES = {"ServerConnectionListener", "ServerConnection"};

    @Override
    public String id() {
        return "v1_21x";
    }

    @Override
    public boolean supported() {
        return true;
    }

    @Override
    public List<?> locateListenerChannels() {
        return new NettyNmsConnectionLocator(log, "v1_21", "log.adapter.v121",
                new String[0], CONN_TYPES).locateListenerChannels();
    }

    @Override
    public void onInstall(Object plugin, ServerVersion version) {
        // 预留
    }
}