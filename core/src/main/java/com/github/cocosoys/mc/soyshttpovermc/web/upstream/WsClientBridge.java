package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

/**
 * WebSocket 隧道引擎（{@link WsTunnel}）到客户端连接的桥接接口。
 *
 * <p>引擎本身只依赖 core io.netty 与纯字节数组，不接触各版本服务端（可能 relocate 过的）
 * netty 类型；客户端写入、pipeline 切换、autoRead/关闭等由具体实现桥接：</p>
 * <ul>
 *   <li>{@link WssRelayTunnel}：core 内置 SocketSniffer（原生 core io.netty）；</li>
 *   <li>{@code AbstractNettyHttpSniffer} 内部桥：适配层（JDK 反射改写 relocated netty pipeline）；</li>
 *   <li>{@code StandaloneHttpServer} 内部桥：独立 HTTP 服务器（core io.netty）。</li>
 * </ul>
 *
 * <p>实现必须线程安全：引擎回调可能发生在引擎自己的 eventLoop 线程，方法实现内部应把
 * 对客户端 channel/pipeline 的操作切回客户端 eventLoop。</p>
 */
public interface WsClientBridge {

    /** 客户端侧是否 TLS（写回需经过 SslHandler 加密）。 */
    boolean isTls();

    /**
     * 写原始字节给客户端（101 响应头、上游数据帧或错误响应）。
     * 调用顺序即字节顺序；实现需保证顺序投递。
     */
    void writeToClient(byte[] data);

    /** 关闭客户端连接（幂等）。 */
    void closeClient();

    /** 设置客户端 autoRead（背压：上游写不动时暂停读客户端）。 */
    void setClientAutoRead(boolean autoRead);

    /** 客户端当前是否可写（背压：客户端写不动时暂停读上游）。 */
    boolean isClientWritable();

    /** 客户端连接是否仍然活跃。 */
    boolean isClientActive();

    /**
     * 握手完成：把客户端 pipeline 切为裸字节转发。
     *
     * <p>实现方在客户端 eventLoop 上完成：把嗅探器 handler（或独立服务器 HTTP handler）
     * 替换/新增为 relay handler，此后客户端入站字节通过 {@link WsTunnel#onClientByteBuf(io.netty.buffer.ByteBuf)}
     * 或 {@link WsTunnel#onClientBytes(byte[])} 喂给隧道，并恢复客户端 autoRead。</p>
     */
    void installClientRelay(WsTunnel tunnel);
}