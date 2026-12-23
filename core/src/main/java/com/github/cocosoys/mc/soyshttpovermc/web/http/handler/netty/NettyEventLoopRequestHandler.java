package com.github.cocosoys.mc.soyshttpovermc.web.http.handler.netty;

import com.github.cocosoys.mc.soyshttpovermc.util.HttpFrames;
import com.github.cocosoys.mc.soyshttpovermc.web.WebFrontendHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.AbstractHttpRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

/**
 * Netty EventLoop 模式（可选）：将请求提交到独立的 Netty EventLoop 线程处理。
 *
 * <p>请求被提交到独立的 NioEventLoopGroup（默认 2 线程），在 EventLoop 线程中调用
 * WebFrontendHandler.handle()，通过 CompletableFuture 同步等待结果。
 *
 * <p>延迟低（~1-3ms），不阻塞网关的 Netty IO 线程；但在同端口嗅探模式下调用方本身已有
 * worker 线程池，会再嵌套一层线程池，默认模式已改为 {@code direct}。</p>
 */
public class NettyEventLoopRequestHandler extends AbstractHttpRequestHandler {

    private final EventLoopGroup eventLoop;

    public NettyEventLoopRequestHandler(WebFrontendHandler web) {
        this(web, 2);
    }

    public NettyEventLoopRequestHandler(WebFrontendHandler web, int threads) {
        super(web);
        this.eventLoop = new NioEventLoopGroup(Math.max(1, threads));
    }

    @Override
    protected FrameProto.HttpResponseFrame handleLocal(String method, String path,
                                                       Map<String, String> headers, byte[] body)
            throws Exception {
        if (eventLoop.isShuttingDown() || eventLoop.isShutdown()) {
            return HttpFrames.jsonError(503, "Service Unavailable (shutting down)");
        }
        CompletableFuture<FrameProto.HttpResponseFrame> future = new CompletableFuture<>();
        try {
            eventLoop.execute(() -> {
                try {
                    FrameProto.HttpResponseFrame resp = web.handle(method, path, headers, body);
                    future.complete(resp);
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            return HttpFrames.jsonError(503, "Service Unavailable (shutting down)");
        }
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            throw unwrapExecutionException(e);
        }
    }

    @Override
    public void shutdown() {
        eventLoop.shutdownGracefully();
    }

    @Override
    public String name() {
        return "netty-eventloop";
    }
}
