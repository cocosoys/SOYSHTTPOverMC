package com.github.cocosoys.mc.soyshttpovermc.adapter.v1_26;

import com.github.cocosoys.mc.soyshttpovermc.adapter.ServerVersion;
import com.github.cocosoys.mc.soyshttpovermc.adapter.compat.NettyNmsConnectionLocator;
import com.github.cocosoys.mc.soyshttpovermc.adapter.spi.SocketSnifferAdapter;
import lombok.CustomLog;

import java.util.List;

/**
 * 26.x 同端口嗅探器版本桥（目标 Minecraft 26.2）。
 *
 * <p>26.x 使用标准 {@code io.netty}，NMS 无版本包前缀，连接类型为
 * {@code ServerConnectionListener}。26.2 实测成员为
 * {@code MinecraftServer#getConnection()} / 字段 {@code connection}，
 * 其监听列表字段为 {@code channels}（{@code List<ChannelFuture>}）。</p>
 *
 * <p>连接对象与监听列表定位已统一收敛到 {@link NettyNmsConnectionLocator}，
 * 按成员类型/泛型识别，不依赖固定方法名与字段名。</p>
 */
@CustomLog
public class V1_26SocketSnifferAdapter implements SocketSnifferAdapter {

    /** 兼容 1.20.5+ 新类名与旧类名。 */
    private static final String[] CONN_TYPES = {"ServerConnectionListener", "ServerConnection"};

    @Override
    public String id() {
        return "v1_26x";
    }

    @Override
    public boolean supported() {
        return true;
    }

    @Override
    public List<?> locateListenerChannels() {
        return new NettyNmsConnectionLocator(log, "v1_26", "log.adapter.v126",
                new String[0], CONN_TYPES).locateListenerChannels();
    }

    @Override
    public void onInstall(Object plugin, ServerVersion version) {
        // 预留
    }
}