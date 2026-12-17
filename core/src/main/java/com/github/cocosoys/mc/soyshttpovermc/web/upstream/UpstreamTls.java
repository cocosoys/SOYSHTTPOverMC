package com.github.cocosoys.mc.soyshttpovermc.web.upstream;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.HttpURLConnection;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

/**
 * 上游 TLS 策略：<b>insecureTls 只在单条连接上生效</b>，不修改 JVM 级默认
 * SSLContext / HttpsURLConnection 工厂（那是全局污染，还会影响同进程其他插件）。
 *
 * <p>普通 HTTP 转发（{@link HttpsURLConnection}）与 WebSocket 隧道（Netty
 * {@link SSLEngine}）共用同一份 trust-all 上下文，保证两条路径对同一
 * {@link UpstreamTarget} 的信任语义一致。</p>
 */
public final class UpstreamTls {

    /** 不校验证书链的信任实现（仅 insecureTls=true 时使用）。 */
    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    /** 不校验主机名的校验器（仅 insecureTls=true 时与 TRUST_ALL 配套使用）。 */
    private static final HostnameVerifier ALLOW_ALL = (hostname, session) -> true;

    private static volatile SSLContext insecureContext;

    private UpstreamTls() {
    }

    private static SSLContext insecureContext() {
        SSLContext sc = insecureContext;
        if (sc == null) {
            synchronized (UpstreamTls.class) {
                sc = insecureContext;
                if (sc == null) {
                    try {
                        sc = SSLContext.getInstance("TLS");
                        sc.init(null, new TrustManager[]{TRUST_ALL}, new SecureRandom());
                    } catch (Exception e) {
                        throw new IllegalStateException("初始化 trust-all SSLContext 失败", e);
                    }
                    insecureContext = sc;
                }
            }
        }
        return sc;
    }

    /**
     * 在 {@code connect()} 之前按连接应用 TLS 策略。
     *
     * <p>仅当连接是 HTTPS 且目标声明 insecureTls=true 时才放宽证书与主机名校验；
     * 其余情况不做任何设置，沿用 JVM 默认验证。</p>
     */
    public static void apply(HttpURLConnection conn, UpstreamTarget target) {
        if (!(conn instanceof HttpsURLConnection) || target == null || !target.isInsecureTls()) {
            return;
        }
        HttpsURLConnection https = (HttpsURLConnection) conn;
        https.setSSLSocketFactory(insecureContext().getSocketFactory());
        https.setHostnameVerifier(ALLOW_ALL);
    }

    /**
     * 为 Netty 隧道创建上游 TLS 引擎：insecure 用共享 trust-all 上下文，
     * strict 用 JVM 默认上下文（不改全局设置）。
     */
    public static SSLEngine createClientSSLEngine(UpstreamTarget target) throws Exception {
        SSLContext sc = target.isInsecureTls() ? insecureContext() : SSLContext.getDefault();
        SSLEngine engine = sc.createSSLEngine(target.getHost(), target.getPort());
        engine.setUseClientMode(true);
        return engine;
    }
}
