package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import com.github.cocosoys.mc.soyshttpovermc.web.MimeTypes;
import com.github.cocosoys.mc.soyshttpovermc.web.proto.FrameProto;
import com.google.protobuf.ByteString;
import lombok.CustomLog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import javax.net.ssl.SSLException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * 普通请求（非 Upgrade）的前缀反向代理：把本地前缀下的请求整包转发到上游，再把上游响应
 * 转成 {@link FrameProto.HttpResponseFrame} 交回现有响应装配链。
 *
 * <p>定位是"中转站"：只修复因为被搬到子路径下而坏掉的语义（{@code Location} 前缀、
 * {@code Set-Cookie} 的 path/domain、压缩编码），<b>不改写响应体</b>。</p>
 *
 * <p>与 {@code NetworkPage} / {@code WebInterceptor} 的区别：这里按<b>每个请求</b>向上游发起
 * 请求，能看到 method / query / headers / body，而不是返回一份预置快照。</p>
 */
@CustomLog
public final class HttpUpstreamProxy {

    private HttpUpstreamProxy() {
    }

    /**
     * 执行一次前缀转发。
     *
     * @param target      上游目标
     * @param localPrefix 本地前缀（用于 {@code Location}/{@code Set-Cookie} 改写）
     * @param method      HTTP 方法
     * @param cleanPath   不含 query 的本地路径
     * @param query       原始 query（可为 null）
     * @param headers     客户端请求头
     * @param body        请求体（可为 null）
     * @return 可直接交给现有响应装配链的响应帧
     */
    public static FrameProto.HttpResponseFrame forward(UpstreamTarget target, String localPrefix,
                                                       String method, String cleanPath, String query,
                                                       Map<String, String> headers, byte[] body) {
        String upstreamPath = stripLocalPrefix(cleanPath, localPrefix);
        // 错误响应里只暴露上游路径，绝不带 query（可能含 token 等凭据）
        String reportPath = stripQuery(upstreamPath);
        String targetUrl = target.resolve(upstreamPath, query);

        HttpURLConnection conn = null;
        // 当前所处阶段，用于失败分类；连接成功后逐段推进
        String stage = STAGE_REQUEST;
        try {
            URL url = new URL(targetUrl);
            conn = (HttpURLConnection) url.openConnection();
            // 必须关闭自动跟随：否则 3xx 被吃掉，Location 头直接丢失
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(target.getConnectTimeoutMs());
            conn.setReadTimeout(target.getReadTimeoutMs());
            conn.setRequestMethod(normalizeMethod(method));
            // 不让上游压缩：避免"已压缩字节 + 本层再压缩"的双重编码
            conn.setRequestProperty("Accept-Encoding", "identity");

            copyRequestHeaders(conn, headers);
            // 仅对 insecureTls=true 的上游、仅在这一条连接上放宽 TLS 校验
            UpstreamTls.apply(conn, target);
            // setDoOutput 必须在 connect() 之前调用（已连接后再调用会抛 IllegalStateException）
            if (body != null && body.length > 0) {
                conn.setDoOutput(true);
            }

            stage = STAGE_CONNECT;
            conn.connect();

            stage = STAGE_REQUEST;
            if (body != null && body.length > 0) {
                OutputStream out = null;
                try {
                    out = conn.getOutputStream();
                    out.write(body);
                    out.flush();
                } finally {
                    closeQuietly(out);
                }
            }

            stage = STAGE_RESPONSE;
            int status = conn.getResponseCode();
            stage = STAGE_BODY;
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] respBody = readAll(in, target.getMaxBodyBytes());

            String encoding = conn.getHeaderField("Content-Encoding");
            if (encoding != null && encoding.toLowerCase().contains("gzip") && respBody.length > 0) {
                respBody = gunzip(respBody, target.getMaxBodyBytes());
            }

            FrameProto.HttpResponseFrame.Builder b = FrameProto.HttpResponseFrame.newBuilder()
                    .setStatusCode(status)
                    .setFragmentIndex(0)
                    .setTotalFragments(1);

            boolean contentTypeSeen = false;
            for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
                String name = e.getKey();
                if (name == null || e.getValue() == null || e.getValue().isEmpty()) {
                    continue; // 状态行没有 header name
                }
                if (isSkipResponseHeader(name)) {
                    continue;
                }
                String value = joinHeaderValues(name, e.getValue());
                if ("Set-Cookie".equalsIgnoreCase(name)) {
                    value = rewriteCookie(value, localPrefix);
                } else if ("Location".equalsIgnoreCase(name)) {
                    value = rewriteLocation(value, target, localPrefix);
                } else if ("Content-Type".equalsIgnoreCase(name)) {
                    contentTypeSeen = true;
                }
                b.putHeaders(name, value);
            }
            if (!contentTypeSeen) {
                b.putHeaders("Content-Type", MimeTypes.OCTET_STREAM);
            }
            b.setBody(ByteString.copyFrom(respBody));
            return b.build();
        } catch (Exception e) {
            String kind = classifyKind(e, stage);
            // TLS 握手可能在 connect/getOutputStream/getResponseCode 任一步被真正触发，
            // 只要有 SSL 异常就归到 handshake 阶段，避免暴露成笼统的 request/response
            String reportStage = "tls".equals(kind) ? STAGE_HANDSHAKE : stage;
            // 详情只进服务端日志；响应体只给 kind/stage/upstream(baseUrl)/path（均不含 query）
            log.warnT(e, "log.upstream.http-fail", "上游转发失败 {0} -> {1} (kind={2}, stage={3}): {4}",
                    reportPath, target.getBaseUrl(), kind, reportStage, String.valueOf(e));
            return upstreamErrorFrame(kind, reportStage, target.getBaseUrl(), reportPath);
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 转发失败阶段：建连（TCP + TLS 握手）。 */
    private static final String STAGE_CONNECT = "connect";
    /** 转发失败阶段：TLS 握手。 */
    private static final String STAGE_HANDSHAKE = "handshake";
    /** 转发失败阶段：构造并发送请求。 */
    private static final String STAGE_REQUEST = "request";
    /** 转发失败阶段：等待/读取响应头与状态码。 */
    private static final String STAGE_RESPONSE = "response";
    /** 转发失败阶段：读取/解压响应体。 */
    private static final String STAGE_BODY = "body";

    /**
     * 构造结构化 502 错误帧：只暴露 kind/stage/upstream/path，不含异常文本、query 或凭据。
     */
    private static FrameProto.HttpResponseFrame upstreamErrorFrame(String kind, String stage,
                                                                  String upstream, String path) {
        String data = "{\"kind\":\"" + escapeJson(kind)
                + "\",\"stage\":\"" + escapeJson(stage)
                + "\",\"upstream\":\"" + escapeJson(upstream)
                + "\",\"path\":\"" + escapeJson(path) + "\"}";
        return errorFrame(502, "upstream forward failed", data);
    }

    /** 按异常类型链 + 所处阶段归类失败原因（不依赖 getResponseCode 前后的粗粒度猜测）。 */
    static String classifyKind(Throwable e, String stage) {
        if (hasCause(e, SSLException.class)) {
            return "tls";
        }
        if (findCause(e, BodyTooLargeException.class) != null) {
            return "body_too_large";
        }
        if (hasCause(e, SocketTimeoutException.class)) {
            return STAGE_CONNECT.equals(stage) || STAGE_HANDSHAKE.equals(stage)
                    ? "connect_timeout" : "read_timeout";
        }
        if (STAGE_REQUEST.equals(stage)) {
            return "request";
        }
        if (STAGE_RESPONSE.equals(stage) || STAGE_BODY.equals(stage)) {
            return "io";
        }
        return "connect";
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        return findCause(e, type) != null;
    }

    private static <T extends Throwable> T findCause(Throwable e, Class<T> type) {
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth++ < 16) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
            Throwable next = cur.getCause();
            if (next == cur) {
                break;
            }
            cur = next;
        }
        return null;
    }

    /** 构造一个 JSON 错误帧（不泄露异常栈给浏览器）。 */
    public static FrameProto.HttpResponseFrame errorFrame(int status, String msg) {
        return errorFrame(status, msg, null);
    }

    private static FrameProto.HttpResponseFrame errorFrame(int status, String msg, String dataJson) {
        String json = "{\"code\":" + status + ",\"msg\":\"" + escapeJson(msg) + "\",\"data\":"
                + (dataJson == null ? "null" : dataJson) + "}";
        return FrameProto.HttpResponseFrame.newBuilder()
                .setStatusCode(status)
                .putHeaders("Content-Type", MimeTypes.forExt("json"))
                .setBody(ByteString.copyFrom(json.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .setFragmentIndex(0)
                .setTotalFragments(1)
                .build();
    }

    // ================================================================
    // 内部工具
    // ================================================================

    private static String stripLocalPrefix(String cleanPath, String localPrefix) {
        String p = cleanPath == null ? "/" : cleanPath;
        String prefix = UpstreamRegistry.normalizePrefix(localPrefix);
        if (prefix == null || prefix.isEmpty()) {
            return p;
        }
        if (p.equals(prefix)) {
            return "/";
        }
        if (p.startsWith(prefix + "/")) {
            return p.substring(prefix.length());
        }
        return p;
    }

    /** 去掉路径里可能混入的 query/fragment，避免把 query 带进错误响应与日志。 */
    private static String stripQuery(String path) {
        String p = UpstreamRegistry.stripQuery(path);
        int h = p.indexOf('#');
        if (h >= 0) {
            p = p.substring(0, h);
        }
        return p.isEmpty() ? "/" : p;
    }

    private static void copyRequestHeaders(HttpURLConnection conn, Map<String, String> headers) {
        if (headers == null) {
            return;
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            if (name == null || value == null) {
                continue;
            }
            // Host 由 URL 自动生成；Accept-Encoding 已显式设为 identity；这些不应透传
            if ("Host".equalsIgnoreCase(name)
                    || "Accept-Encoding".equalsIgnoreCase(name)
                    || "Content-Length".equalsIgnoreCase(name)
                    || isHopByHop(name)) {
                continue;
            }
            try {
                conn.setRequestProperty(name, value);
            } catch (Throwable ignored) {
                // 个别受限头（如 Connection）在 HttpURLConnection 上会抛异常，忽略即可
            }
        }
    }

    private static String normalizeMethod(String method) {
        if (method == null || method.trim().isEmpty()) {
            return "GET";
        }
        return method.trim().toUpperCase();
    }

    private static boolean isHopByHop(String name) {
        String n = name.toLowerCase();
        return "connection".equals(n) || "keep-alive".equals(n)
                || "proxy-authenticate".equals(n) || "proxy-authorization".equals(n)
                || "te".equals(n) || "trailer".equals(n)
                || "transfer-encoding".equals(n) || "upgrade".equals(n);
    }

    /**
     * 响应头过滤：hop-by-hop 头、以及由本层重新计算/已解码的表示头。
     */
    private static boolean isSkipResponseHeader(String name) {
        String n = name.toLowerCase();
        return isHopByHop(n)
                || "content-length".equals(n)     // 按实际字节重算
                || "content-encoding".equals(n);  // 已在上面解压，不能再声称 gzip
    }

    /**
     * 多值头合并：{@code Set-Cookie} 保持原样（FrameProto 的 headers 是单值 map，
     * 多 Set-Cookie 场景会只保留合并后的首个，属已知限制）；其余用 {@code ", "} 合并。
     */
    private static String joinHeaderValues(String name, List<String> values) {
        if (values.size() == 1) {
            return values.get(0);
        }
        StringBuilder sb = new StringBuilder();
        for (String v : values) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(v);
        }
        return sb.toString();
    }

    /**
     * Cookie 改写：删除 {@code Domain}（否则跨源即被浏览器丢弃），把 {@code path} 改为本地前缀。
     */
    static String rewriteCookie(String cookie, String localPrefix) {
        if (cookie == null || cookie.isEmpty()) {
            return cookie;
        }
        String prefix = UpstreamRegistry.normalizePrefix(localPrefix);
        if (prefix == null || prefix.isEmpty()) {
            prefix = "/";
        }
        String s = cookie.replaceAll("(?i);\\s*domain=[^;]*", "");
        if (s.matches("(?is).*;\\s*path=[^;]*.*")) {
            s = s.replaceAll("(?i);\\s*path=[^;]*", "; path=" + prefix);
        } else {
            s = s + "; path=" + prefix;
        }
        return s;
    }

    /**
     * Location 改写：
     * <ul>
     *   <li>以上游 baseUrl 开头 → 换成 {@code localPrefix + 剩余路径}；</li>
     *   <li>上游站内绝对路径 {@code /x} → {@code localPrefix/x}；</li>
     *   <li>站外绝对地址 → 原样（保持"中转站"定位，不劫持第三方跳转）。</li>
     * </ul>
     */
    static String rewriteLocation(String loc, UpstreamTarget target, String localPrefix) {
        if (loc == null || loc.isEmpty()) {
            return loc;
        }
        String prefix = UpstreamRegistry.normalizePrefix(localPrefix);
        if (prefix == null || prefix.isEmpty()) {
            prefix = "";
        }
        String base = target.getBaseUrl();
        if (loc.startsWith(base)) {
            String rest = loc.substring(base.length());
            return rest.isEmpty() ? prefix + "/" : prefix + rest;
        }
        if (loc.startsWith("/") && !loc.startsWith("//")) {
            return prefix + loc;
        }
        return loc;
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) {
                throw new BodyTooLargeException(maxBytes);
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static byte[] gunzip(byte[] data, int maxBytes) throws IOException {
        GZIPInputStream in = null;
        try {
            in = new GZIPInputStream(new ByteArrayInputStream(data));
            return readAll(in, maxBytes);
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 响应体超过上限（单独归类为 body_too_large，而不是普通 io）。 */
    private static final class BodyTooLargeException extends IOException {
        BodyTooLargeException(int maxBytes) {
            super("response body exceeds limit " + maxBytes + " bytes");
        }
    }

    private static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
