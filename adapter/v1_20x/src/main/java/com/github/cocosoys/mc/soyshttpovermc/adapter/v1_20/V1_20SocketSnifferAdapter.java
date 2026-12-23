package com.github.cocosoys.mc.soyshttpovermc.adapter.v1_20;

import com.github.cocosoys.mc.soyshttpovermc.adapter.ServerVersion;
import com.github.cocosoys.mc.soyshttpovermc.adapter.compat.NettyNmsConnectionLocator;
import com.github.cocosoys.mc.soyshttpovermc.adapter.spi.SocketSnifferAdapter;
import lombok.CustomLog;

import java.util.List;

/**
 * 1.20.x 同端口嗅探器版本桥（目标 1.20.1 ~ 1.20.4）。
 *
 * <p>1.20.x 使用标准 {@code io.netty}，NMS 无版本包前缀，连接类型为
 * {@code net.minecraft.server.network.ServerConnection}。Spigot 反混淆服务端的成员名实测会随补丁变化：</p>
 * <ul>
 *   <li>1.20.1：{@code MinecraftServer#ad()} / 字段 {@code G}</li>
 *   <li>1.20.4：{@code MinecraftServer#af()} / 字段 {@code H}</li>
 * </ul>
 *
 * <p>连接对象与监听 {@code ChannelFuture} 列表的定位统一委托
 * {@link NettyNmsConnectionLocator}：按返回类型/字段类型扫描，不依赖候选混淆名。</p>
 *
 * <p>注意：1.20.5 起 {@code ServerConnection} 改名为 {@code ServerConnectionListener}，
 * 本模块不覆盖 1.20.5+（需由 v1_21x 等模块处理）。</p>
 */
@CustomLog
public class V1_20SocketSnifferAdapter implements SocketSnifferAdapter {

    /** 连接对象类型简单名。 */
    private static final String[] CONN_TYPES = {"ServerConnection"};

    @Override
    public String id() {
        return "v1_20x";
    }

    @Override
    public boolean supported() {
        // 1.20.x 使用标准 io.netty → 支持同端口嗅探
        return true;
    }

    @Override
    public List<?> locateListenerChannels() {
        return new NettyNmsConnectionLocator(log, "v1_20", "log.adapter.v120",
                new String[0], CONN_TYPES).locateListenerChannels();
    }

    @Override
    public void onInstall(Object plugin, ServerVersion version) {
        // 预留：可在此探测并缓存反射句柄
    }
}