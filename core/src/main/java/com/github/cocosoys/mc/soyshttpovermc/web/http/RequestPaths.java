package com.github.cocosoys.mc.soyshttpovermc.web.http;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * HTTP 请求路径统一规范化工具：网关策略匹配、API 分发、静态资源解析共用同一份结果，
 * 避免「网关看原始路径、业务看解码路径」造成的鉴权/守卫绕过。
 *
 * <p>规则：仅解码路径部分（query 保持原样）；'+' 保持字面量（不按表单语义转空格）；
 * 拒绝非法百分号转义、NUL/CR/LF 控制字符；反斜杠统一按 '/' 处理；折叠重复斜杠、
 * 解析 '.'/'..'（越过根目录视为非法路径返回 null）。</p>
 */
public final class RequestPaths {

    private RequestPaths() {
    }

    public static String stripQuery(String path) {
        if (path == null) {
            return "";
        }
        int q = path.indexOf('?');
        return q >= 0 ? path.substring(0, q) : path;
    }

    /**
     * 规范化请求目标（path[?query]）；非法路径返回 null（调用方应返回 400）。
     */
    public static String normalize(String rawTarget) {
        if (rawTarget == null || rawTarget.isEmpty()) {
            return "/";
        }
        String rawPath;
        String query = null;
        int q = rawTarget.indexOf('?');
        if (q >= 0) {
            rawPath = rawTarget.substring(0, q);
            query = rawTarget.substring(q + 1);
        } else {
            rawPath = rawTarget;
        }
        String decoded = decodePath(rawPath);
        if (decoded == null) {
            return null;
        }
        String normalized = normalizeDecoded(decoded);
        if (normalized == null) {
            return null;
        }
        return query == null ? normalized : normalized + "?" + query;
    }

    /**
     * 仅规范化路径（无 query）；非法路径返回 null。
     */
    public static String normalizePath(String path) {
        return normalize(stripQuery(path));
    }

    private static String decodePath(String raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); ) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= raw.length()) {
                    return null;
                }
                int hi = hex(raw.charAt(i + 1));
                int lo = hex(raw.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out.write((hi << 4) | lo);
                i += 3;
            } else if (c == '+') {
                out.write('+');
                i++;
            } else {
                int cp = raw.codePointAt(i);
                byte[] bytes = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
                out.write(bytes, 0, bytes.length);
                i += Character.charCount(cp);
            }
        }
        String decoded = new String(out.toByteArray(), StandardCharsets.UTF_8);
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n') {
                return null;
            }
        }
        return decoded;
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static String normalizeDecoded(String decoded) {
        String s = decoded.replace('\\', '/');
        if (s.isEmpty()) {
            return "/";
        }
        if (s.charAt(0) != '/') {
            s = "/" + s;
        }
        boolean trailingSlash = s.length() > 1 && s.endsWith("/");
        String[] parts = s.split("/", -1);
        String[] stack = new String[parts.length];
        int size = 0;
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (size == 0) {
                    return null; // 越过站点根目录
                }
                size--;
                continue;
            }
            stack[size++] = part;
        }
        if (size == 0) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < size; i++) {
            sb.append('/').append(stack[i]);
        }
        if (trailingSlash) {
            sb.append('/');
        }
        return sb.toString();
    }
}