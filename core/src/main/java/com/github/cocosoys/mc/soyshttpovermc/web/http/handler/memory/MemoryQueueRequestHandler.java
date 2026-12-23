package com.github.cocosoys.mc.soyshttpovermc.web.http.handler.memory;

import com.github.cocosoys.mc.soyshttpovermc.util.HttpFrames;
import com.github.cocosoys.mc.soyshttpovermc.web.WebFrontendHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.AbstractHttpRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/**
 * 内存队列模式：请求提交到有界 ArrayBlockingQueue，worker 线程从队列取任务处理。
 *
 * <p>请求被封装为 Task 提交到队列，
 * worker 线程（默认 4 个）从队列取任务，调用 WebFrontendHandler.handle()，通过 CompletableFuture 返回结果。
 *
 * <p>延迟略高于 Netty EventLoop 模式（~2-5ms），但支持背压（队列满时返回 503），适用于高并发场景。</p>
 */
public class MemoryQueueRequestHandler extends AbstractHttpRequestHandler {

    private final ArrayBlockingQueue<Task> queue;
    private final ExecutorService workers;
    private final Object lifecycleLock = new Object();
    private volatile boolean running = true;

    private static class Task {
        final String method;
        final String path;
        final Map<String, String> headers;
        final byte[] body;
        final CompletableFuture<FrameProto.HttpResponseFrame> future;

        Task(String method, String path, Map<String, String> headers, byte[] body,
             CompletableFuture<FrameProto.HttpResponseFrame> future) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
            this.future = future;
        }
    }

    public MemoryQueueRequestHandler(WebFrontendHandler web) {
        this(web, 1024, 4);
    }

    public MemoryQueueRequestHandler(WebFrontendHandler web, int queueCapacity, int workerThreads) {
        super(web);
        this.queue = new ArrayBlockingQueue<>(Math.max(1, queueCapacity));
        this.workers = Executors.newFixedThreadPool(Math.max(1, workerThreads), r -> {
            Thread t = new Thread(r, "HTTP-Over-MC-Queue-Worker");
            t.setDaemon(true);
            return t;
        });
        for (int i = 0; i < Math.max(1, workerThreads); i++) {
            workers.execute(this::workerLoop);
        }
    }

    private void workerLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                Task task = queue.take();
                if (!running) {
                    task.future.completeExceptionally(new RejectedExecutionException("HTTP memory queue shutdown"));
                    break;
                }
                try {
                    FrameProto.HttpResponseFrame resp = web.handle(task.method, task.path, task.headers, task.body);
                    task.future.complete(resp);
                } catch (Throwable t) {
                    task.future.completeExceptionally(t);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    @Override
    protected FrameProto.HttpResponseFrame handleLocal(String method, String path,
                                                       Map<String, String> headers, byte[] body)
            throws Exception {
        CompletableFuture<FrameProto.HttpResponseFrame> future = new CompletableFuture<>();
        Task task = new Task(method, path, headers, body, future);
        synchronized (lifecycleLock) {
            if (!running) {
                return HttpFrames.jsonError(503, "Service Unavailable (shutting down)");
            }
            if (!queue.offer(task)) {
                return HttpFrames.jsonError(503, "Service Unavailable (queue full)");
            }
        }
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RejectedExecutionException) {
                return HttpFrames.jsonError(503, "Service Unavailable (shutting down)");
            }
            throw unwrapExecutionException(e);
        }
    }

    @Override
    public void shutdown() {
        List<Task> pending;
        synchronized (lifecycleLock) {
            if (!running) {
                return;
            }
            running = false;
            pending = new ArrayList<>(queue.size());
            queue.drainTo(pending);
        }
        workers.shutdownNow();
        if (!pending.isEmpty()) {
            RejectedExecutionException rejected =
                    new RejectedExecutionException("HTTP memory queue shutdown");
            for (Task task : pending) {
                task.future.completeExceptionally(rejected);
            }
        }
    }

    @Override
    public String name() {
        return "memory-queue";
    }
}
