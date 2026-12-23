package com.github.cocosoys.mc.soyshttpovermc.web.http.handler.direct;

import com.github.cocosoys.mc.soyshttpovermc.web.WebFrontendHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.http.AbstractHttpRequestHandler;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;

import java.util.Map;

/**
 * 直接调用模式：在当前业务线程直接调用 WebFrontendHandler.handle()。
 *
 * <p>同端口嗅探模式下运行在 sniffer worker 线程，standalone-server 模式下运行在独立有界工作池；
 * 延迟最低（&lt;1ms），不会阻塞 Netty IO 线程。</p>
 */
public class DirectRequestHandler extends AbstractHttpRequestHandler {

    public DirectRequestHandler(WebFrontendHandler web) {
        super(web);
    }

    @Override
    protected FrameProto.HttpResponseFrame handleLocal(String method, String path,
                                                       Map<String, String> headers, byte[] body) {
        return web.handle(method, path, headers, body);
    }

    @Override
    public String name() {
        return "direct";
    }
}
