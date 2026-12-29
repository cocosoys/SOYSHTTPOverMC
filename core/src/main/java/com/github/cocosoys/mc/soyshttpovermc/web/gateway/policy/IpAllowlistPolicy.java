package com.github.cocosoys.mc.soyshttpovermc.web.gateway.policy;

import com.github.cocosoys.mc.soyshttpovermc.web.gateway.GatewayContext;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.PolicyResult;
import com.github.cocosoys.mc.soyshttpovermc.web.gateway.SecurityPolicy;
import lombok.CustomLog;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.List;

/**
 * IP 白/黑名单策略：支持精确 IP 与 CIDR 段（IPv4）。
 * <ul>
 *   <li>default: allow → 列表即黑名单（命中拒绝），其余放行；</li>
 *   <li>default: deny  → 列表即白名单（仅命中放行），其余拒绝。</li>
 * </ul>
 * trust-proxy=true 时优先取 X-Forwarded-For 首个 IP（用于前置可信代理场景）。
 */
@CustomLog
public class IpAllowlistPolicy extends SecurityPolicy {

    private boolean defaultAllow = true;
    private boolean trustProxy = false;
    private final List<Cidr> rules = new ArrayList<>();

    @Override
    public String name() {
        return "ip-allowlist";
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public void reload(ConfigurationSection cfg) {
        super.reload(cfg);
        if (cfg == null) return;
        defaultAllow = cfg.getString("default", "allow").equalsIgnoreCase("allow");
        trustProxy = cfg.getBoolean("trust-proxy", false);
        rules.clear();
        for (String s : cfg.getStringList("list")) {
            if (s == null) continue;
            Cidr c = Cidr.parse(s.trim());
            if (c != null) {
                rules.add(c);
            } else {
                log.warn("忽略无效的 IP/CIDR 规则: %s", s);
            }
        }
    }

    @Override
    public PolicyResult check(GatewayContext ctx) {
        String ip = effectiveIp(ctx);
        boolean inList = false;
        for (Cidr c : rules) {
            if (c.matches(ip)) {
                inList = true;
                break;
            }
        }
        boolean allowed = defaultAllow ? !inList : inList;
        if (allowed) return PolicyResult.ALLOW;
        return PolicyResult.deny(403, "Forbidden: ip " + ip + " is not allowed");
    }

    private String effectiveIp(GatewayContext ctx) {
        // XFF 已在嗅探器/独立服务器入口按 mc.trust-proxy + mc.trusted-proxies 统一解析，
        // 此处只使用已解析的客户端 IP，禁止二次直读可伪造的 X-Forwarded-For 头。
        return ctx.getSocketIp();
    }

    /**
     * IPv4 精确地址或 CIDR 段（a.b.c.d/n，n=0..32）
     */
    private static final class Cidr {
        final long base;
        final int mask;

        Cidr(long base, int mask) {
            this.base = base;
            this.mask = mask;
        }

        static Cidr parse(String s) {
            try {
                String ipPart;
                int bits = 32;
                int slash = s.indexOf('/');
                if (slash >= 0) {
                    ipPart = s.substring(0, slash);
                    bits = Integer.parseInt(s.substring(slash + 1));
                    if (bits < 0 || bits > 32) return null;
                } else {
                    ipPart = s;
                }
                long ip = ipv4(ipPart);
                if (ip < 0) return null;
                return new Cidr(ip, bits);
            } catch (Exception e) {
                return null;
            }
        }

        boolean matches(String ipStr) {
            long ip = ipv4(ipStr);
            if (ip < 0) return false;
            if (mask == 32) return base == ip;
            long m = mask == 0 ? 0L : (0xFFFFFFFFL << (32 - mask)) & 0xFFFFFFFFL;
            return (base & m) == (ip & m);
        }

        private static long ipv4(String s) {
            try {
                String[] p = s.split("\\.");
                if (p.length != 4) return -1L;
                long v = 0L;
                for (String part : p) {
                    int x = Integer.parseInt(part);
                    if (x < 0 || x > 255) return -1L;
                    v = (v << 8) | x;
                }
                return v;
            } catch (Exception e) {
                return -1L;
            }
        }
    }
}
