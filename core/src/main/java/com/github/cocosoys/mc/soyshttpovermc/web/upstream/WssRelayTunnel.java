package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.util.ReferenceCountUtil;
import lombok.CustomLog;

import java.util.Map;

/**
 * WebSocket 升级隧道（core 内置 SocketSniffer 路径的门面）。
 *
 * <p>实际状态机在共享的 {@link WsTunnel} 中；本类只负责把 core netty 的
 * {@link UpgradeContext}（{@link ChannelHandlerContext} + {@link WsTunnelMeta}）
 * 适配成 {@link WsClientBridge} 客户端桥，使 core 内置路径、adapter 反射路径与
 * standalone-server 复用同一套「转发握手 → 回写 101 → 切裸字节 → 双向泵」逻辑。</p>
 */
@CustomLog
public final class WssRelayTunnel implements UpgradeTunnel {

    /** 隧道 relay handler 在客户端 pipeline 中的注册名。 */
    public static final String CLIENT_RELAY_NAME = WsTunnel.CLIENT_RELAY_NAME;

    @Override
    public boolean matches(String method, String path, Map<String, String> headers) {
        if (method == null || !"GET".equalsIgnoreCase(method.trim())) {
            return false;
        }
        return UpgradeTunnel.isWebSocketUpgrade(headers);
    }

    @Override
    public void start(UpgradeContext ctx) {
        startTunnel(ctx);
    }

    /**
     * 发起隧道并返回 {@link WsTunnel} 句柄（供调用方在握手期持有引用，客户端提前断开时通知隧道）。
     */
    public WsTunnel startTunnel(UpgradeContext ctx) {
        return WsTunnel.start(ctx.getMeta(), new CoreClientBridge(ctx));
    }

    // ================================================================
    // 客户端桥（core io.netty）
    // ================================================================

    /**
     * core 内置路径的客户端桥：所有对客户端 channel 的操作切回客户端 eventLoop；
     * 写回通过「当前有效 ctx」完成（relay 安装前是 snifferCtx，安装后是 relayCtx，
     * 两者位置相同、出站路径一致）。
     */
    private static final class CoreClientBridge implements WsClientBridge {

        private final UpgradeContext ctx;
        private volatile ChannelHandlerContext writeCtx;

        CoreClientBridge(UpgradeContext ctx) {
            this.ctx = ctx;
            this.writeCtx = ctx.getSnifferCtx();
        }

        void rebind(ChannelHandlerContext relayCtx) {
            this.writeCtx = relayCtx;
        }

        @Override
        public boolean isTls() {
            return ctx.isTls();
        }

        @Override
        public void writeToClient(byte[] data) {
            if (data == null || data.length == 0) {
                return;
            }
            final byte[] copy = data;
            clientChannel().eventLoop().execute(() -> {
                ChannelHandlerContext c = writeCtx;
                if (c == null) {
                    return;
                }
                ByteBuf buf = Unpooled.wrappedBuffer(copy);
                if (ctx.isTls()) {
                    c.writeAndFlush(buf);
                } else {
                    c.pipeline().firstContext().writeAndFlush(buf);
                }
            });
        }

        @Override
        public void closeClient() {
            clientChannel().eventLoop().execute(() -> clientChannel().close());
        }

        @Override
        public void setClientAutoRead(boolean autoRead) {
            clientChannel().eventLoop().execute(() -> {
                ChannelConfigOp.setAutoRead(clientChannel(), autoRead);
            });
        }

        @Override
        public boolean isClientWritable() {
            return clientChannel().isWritable();
        }

        @Override
        public boolean isClientActive() {
            return clientChannel().isActive();
        }

        @Override
        public void installClientRelay(WsTunnel tunnel) {
            final Channel ch = clientChannel();
            ch.eventLoop().execute(() -> {
                ChannelPipeline p = ctx.getSnifferCtx().pipeline();
                RelayHandler relay = new RelayHandler(tunnel, this);
                if (p.get(ctx.getHandlerName()) != null) {
                    p.replace(ctx.getHandlerName(), CLIENT_RELAY_NAME, relay);
                } else if (p.get(CLIENT_RELAY_NAME) == null) {
                    p.addLast(CLIENT_RELAY_NAME, relay);
                }
                // 切换完成后再恢复读取，避免窗口期丢字节
                ch.config().setAutoRead(true);
            });
        }

        private Channel clientChannel() {
            return ctx.getSnifferCtx().channel();
        }
    }

    /** 读取/设置 autoRead 的小工具（避免在 lambda 内直接引用 channel.config 造成歧义）。 */
    private static final class ChannelConfigOp {
        static void setAutoRead(Channel ch, boolean autoRead) {
            ch.config().setAutoRead(autoRead);
        }
    }

    /**
     * 客户端侧裸字节 relay：握手完成后 replace 嗅探器，双向搬运。
     */
    private static final class RelayHandler extends ChannelInboundHandlerAdapter {

        private final WsTunnel tunnel;
        private final CoreClientBridge bridge;

        RelayHandler(WsTunnel tunnel, CoreClientBridge bridge) {
            this.tunnel = tunnel;
            this.bridge = bridge;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            bridge.rebind(ctx);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            tunnel.onClientByteBuf((ByteBuf) msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            tunnel.onClientInactive();
            // 保留的 MC packet_handler 依赖 channelInactive 完成连接清理，必须继续透传
            ctx.fireChannelInactive();
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            tunnel.onClientWritabilityChanged(ctx.channel().isWritable());
            ctx.fireChannelWritabilityChanged();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.warnT(cause, "log.upstream.ws-client-error", "客户端隧道异常: {0}", String.valueOf(cause));
            ctx.close();
        }
    }

    // ================================================================
    // 兼容静态入口（转发到共享状态机）
    // ================================================================

    static byte[] buildHandshakeRequest(UpgradeContext ctx) {
        return WsTunnel.buildHandshakeRequest(ctx.getMeta());
    }

    static int indexOfHeaderEnd(byte[] data) {
        return WsTunnel.indexOfHeaderEnd(data);
    }

    static int parseStatusCode(String head) {
        return WsTunnel.parseStatusCode(head);
    }

    /** 当前活跃隧道数（诊断用）。 */
    public static int activeTunnels() {
        return WsTunnel.activeTunnels();
    }
}