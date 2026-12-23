package com.github.cocosoys.mc.soyshttpovermc.web.http;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 可信代理（X-Forwarded-For）解析策略。
 *
 * <p>默认不信任 XFF；仅当 {@code mc.trust-proxy=true} 且直连对端地址命中
 * {@code mc.trusted-proxies} 中的 CIDR 网段时，才从 XFF 右侧向左跳过可信代理，
 * 取第一个非可信地址作为客户端 IP。配置为空或地址不合法时按不信任处理（fail-closed）。</p>
 */
public final class TrustedProxyPolicy {

    private final boolean configEnabled;
    private final List<Cidr> networks;
    private final List<String> invalidEntries;

    private TrustedProxyPolicy(boolean configEnabled, List<Cidr> networks, List<String> invalidEntries) {
        this.configEnabled = configEnabled;
        this.networks = networks;
        this.invalidEntries = invalidEntries;
    }

    public static TrustedProxyPolicy disabled() {
        return new TrustedProxyPolicy(false, Collections.<Cidr>emptyList(), Collections.<String>emptyList());
    }

    /**
     * 按配置构造：trustProxy=false 时禁用；true 但 CIDR 列表为空/全部无效时同样禁用。
     */
    public static TrustedProxyPolicy of(boolean trustProxy, List<String> cidrs) {
        List<Cidr> parsed = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        if (cidrs != null) {
            for (String raw : cidrs) {
                if (raw == null || raw.trim().isEmpty()) {
                    continue;
                }
                Cidr c = Cidr.parse(raw.trim());
                if (c == null) {
                    invalid.add(raw.trim());
                } else {
                    parsed.add(c);
                }
            }
        }
        return new TrustedProxyPolicy(trustProxy, parsed, invalid);
    }

    /** 配置里的 trust-proxy 开关本身。 */
    public boolean isConfigEnabled() {
        return configEnabled;
    }

    /** 实际是否允许解析 XFF（开关开启且至少有一个有效 CIDR）。 */
    public boolean isEnabled() {
        return configEnabled && !networks.isEmpty();
    }

    public int networkCount() {
        return networks.size();
    }

    public List<String> invalidEntries() {
        return Collections.unmodifiableList(invalidEntries);
    }

    public String describe() {
        if (!configEnabled) {
            return "disabled (mc.trust-proxy=false)";
        }
        if (networks.isEmpty()) {
            return "disabled (mc.trusted-proxies 为空或全部无效)";
        }
        return "enabled (trusted-proxies=" + networks.size() + ")";
    }

    public boolean isTrusted(String ip) {
        byte[] addr = parseIpLiteral(ip);
        if (addr == null) {
            return false;
        }
        for (Cidr c : networks) {
            if (c.matches(addr)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析客户端 IP：remoteIp 不受信任或未启用时原样返回。
     */
    public String resolveClientIp(String remoteIp, Map<String, String> headers) {
        if (!isEnabled() || headers == null || headers.isEmpty()) {
            return remoteIp;
        }
        String xff = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("X-Forwarded-For")) {
                xff = e.getValue();
                if (xff != null && !xff.trim().isEmpty()) {
                    break;
                }
            }
        }
        return resolveClientIp(remoteIp, xff);
    }

    /**
     * 解析客户端 IP：仅当直连对端属于可信代理 CIDR 时，从 XFF 右侧回溯到第一个非可信地址。
     * XFF 中任一跳不是合法 IP 时 fail-closed，回退直连地址。
     */
    public String resolveClientIp(String remoteIp, String forwardedFor) {
        if (!isEnabled() || remoteIp == null || !isTrusted(remoteIp)) {
            return remoteIp;
        }
        if (forwardedFor == null || forwardedFor.trim().isEmpty()) {
            return remoteIp;
        }
        String[] parts = forwardedFor.split(",");
        String leftmost = null;
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = parts[i] == null ? "" : parts[i].trim();
            byte[] addr = parseIpLiteral(candidate);
            if (addr == null) {
                return remoteIp; // malformed XFF：不信任任何伪造内容
            }
            leftmost = candidate;
            if (!matchesAny(addr)) {
                return candidate;
            }
        }
        return leftmost == null || leftmost.isEmpty() ? remoteIp : leftmost;
    }

    private boolean matchesAny(byte[] addr) {
        for (Cidr c : networks) {
            if (c.matches(addr)) {
                return true;
            }
        }
        return false;
    }

    private static final class Cidr {
        final byte[] network;
        final int bits;

        Cidr(byte[] network, int bits) {
            this.network = network;
            this.bits = bits;
        }

        static Cidr parse(String s) {
            try {
                String ipPart = s;
                int prefix = -1;
                int slash = s.indexOf('/');
                if (slash >= 0) {
                    ipPart = s.substring(0, slash).trim();
                    String p = s.substring(slash + 1).trim();
                    if (p.isEmpty()) {
                        return null;
                    }
                    prefix = Integer.parseInt(p);
                }
                byte[] addr = parseIpLiteral(ipPart);
                if (addr == null) {
                    return null;
                }
                int maxBits = addr.length * 8;
                int bits = prefix < 0 ? maxBits : prefix;
                if (bits < 0 || bits > maxBits) {
                    return null;
                }
                return new Cidr(addr, bits);
            } catch (Exception e) {
                return null;
            }
        }

        boolean matches(byte[] addr) {
            if (addr == null || addr.length != network.length) {
                return false;
            }
            int fullBytes = bits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (network[i] != addr[i]) {
                    return false;
                }
            }
            int remBits = bits % 8;
            if (remBits == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remBits)) & 0xFF;
            return (network[fullBytes] & mask) == (addr[fullBytes] & mask);
        }
    }

    /**
     * 解析 IP 字面量（拒绝域名/主机名，避免触发 DNS 解析）；支持 IPv4 与 IPv6，忽略 [] 与 %zone。
     */
    static byte[] parseIpLiteral(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        int pct = s.indexOf('%');
        if (pct >= 0) {
            s = s.substring(0, pct);
        }
        if (s.isEmpty()) {
            return null;
        }
        if (s.indexOf(':') < 0) {
            return parseIpv4(s);
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
            if (!ok) {
                return null;
            }
        }
        try {
            InetAddress addr = InetAddress.getByName(s);
            return addr.getAddress();
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] parseIpv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            int v = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                v = v * 10 + (c - '0');
            }
            if (v > 255) {
                return null;
            }
            out[i] = (byte) v;
        }
        return out;
    }
}