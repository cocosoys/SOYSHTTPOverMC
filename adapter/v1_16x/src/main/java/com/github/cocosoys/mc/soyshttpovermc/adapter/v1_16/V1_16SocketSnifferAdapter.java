package com.github.cocosoys.mc.soyshttpovermc.adapter.v1_16;

import com.github.cocosoys.mc.soyshttpovermc.adapter.ServerVersion;
import com.github.cocosoys.mc.soyshttpovermc.adapter.compat.NettyNmsConnectionLocator;
import com.github.cocosoys.mc.soyshttpovermc.adapter.spi.SocketSnifferAdapter;
import lombok.CustomLog;

import java.util.List;

/**
 * 1.16.x 同端口嗅探器版本桥（目标 1.16.5）。
 *
 * <p>1.16.x 使用标准 {@code io.netty}（非 relocate），可挂接服务端 pipeline。
 * NMS 包带版本后缀（{@code v1_16_R1/R2/R3}）。1.16.5 结构示例：</p>
 * <pre>
 *   MinecraftServer:
 *     public static MinecraftServer getServer()
 *     public ServerConnection getServerConnection()
 *   ServerConnection:
 *     private final List&lt;ChannelFuture&gt; listeningChannels
 *     private final List&lt;NetworkManager&gt; connectedChannels
 * </pre>
 *
 * <p>连接对象与监听 ChannelFuture 列表的定位已统一收敛到
 * {@link NettyNmsConnectionLocator}：按成员类型识别，不依赖混淆后的方法名/字段名。</p>
 */
@CustomLog
public class V1_16SocketSnifferAdapter implements SocketSnifferAdapter {

    /** 1.16 各补丁的 NMS 包后缀（1.16=R1, 1.16.1=R1, 1.16.2-3=R2, 1.16.4-5=R3）。 */
    private static final String[] NMS_SUFFIXES = {"v1_16_R1", "v1_16_R2", "v1_16_R3"};

    /** 连接对象类型简单名。 */
    private static final String[] CONN_TYPES = {"ServerConnection"};

    @Override
    public String id() {
        return "v1_16x";
    }

    @Override
    public boolean supported() {
        // 1.16.x 使用标准 io.netty → 支持同端口嗅探
        return true;
    }

    @Override
    public List<?> locateListenerChannels() {
        return new NettyNmsConnectionLocator(log, "v1_16", "log.adapter.v116",
                NMS_SUFFIXES, CONN_TYPES).locateListenerChannels();
    }

    @Override
    public void onInstall(Object plugin, ServerVersion version) {
        // 预留：可在此探测并缓存反射句柄
    }
}