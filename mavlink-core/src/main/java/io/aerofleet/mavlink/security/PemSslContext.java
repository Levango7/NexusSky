package io.aerofleet.mavlink.security;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * 从 PEM 文件构建 Paho（或任意 JSSE 客户端）可用的 {@link SSLSocketFactory}。
 *
 * <p>用途：机巢 MQTT 走私有 CA 或双向 TLS 时，JVM 默认 truststore 通常没有客户
 * CA；只靠 {@code javax.net.ssl.trustStore} 又要把证书导入 JVM 全局 store（容器里
 * 要改镜像/启动参数）。这里按连接显式加载：
 * <ul>
 *   <li>{@code caCertPath}：私有 CA（PEM，可含多张证书）⇒ 自定义 trust manager；</li>
 *   <li>{@code clientCertPath} + {@code clientKeyPath}：双向 TLS 客户端证书与
 *       <b>未加密 PKCS#8</b> 私钥（PEM）⇒ 自定义 key manager；</li>
 *   <li>三者都可空：空则返回 null 的语义由调用方决定（不设置 socket factory）。</li>
 * </ul>
 *
 * <p><b>边界</b>：不解析带口令的 PKCS#12/传统 PKCS#1 私钥；需要时先转换：
 * {@code openssl pkcs8 -topk8 -nocrypt -in key.pem -out key-pkcs8.pem}。
 * 证书/私钥只从调用方给定路径读取，不记录内容；异常只带路径与原因类别。
 */
public final class PemSslContext {

    private PemSslContext() {
    }

    /**
     * 构建 TLS socket factory；三者全空时返回 {@code null}（调用方保持 JVM 默认 TLS）。
     *
     * @throws IllegalStateException 文件不可读、证书/私钥格式不支持，或只有一半客户端凭据
     */
    public static SSLSocketFactory socketFactory(String caCertPath,
                                                 String clientCertPath,
                                                 String clientKeyPath) {
        boolean ca = hasText(caCertPath);
        boolean cert = hasText(clientCertPath);
        boolean key = hasText(clientKeyPath);
        if (!ca && !cert && !key) return null;
        if (cert != key) {
            throw new IllegalStateException(
                    "MQTT TLS client certificate and key must be configured together"
                            + "（只给其中一个无法建立双向 TLS）");
        }
        try {
            TrustManager[] trustManagers = ca ? trustManagers(Path.of(caCertPath)) : null;
            KeyManager[] keyManagers = cert ? keyManagers(Path.of(clientCertPath), Path.of(clientKeyPath)) : null;
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagers, trustManagers, null);
            // Hostname/IP 校验由调用方通过 Paho 的 setHttpsHostnameVerificationEnabled(true)
            // 打开（Paho 会在 TCP connect 后自行设置 endpoint identification）。
            return context.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("MQTT TLS context 初始化失败：证书/私钥格式或算法不支持", e);
        }
    }

    private static TrustManager[] trustManagers(Path caPath) throws GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        try {
            store.load(null, null);
            List<Certificate> certs = readCertificates(caPath);
            for (int i = 0; i < certs.size(); i++) {
                store.setCertificateEntry("ca-" + i, certs.get(i));
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取 MQTT TLS CA 证书失败：" + caPath, e);
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory.getTrustManagers();
    }

    private static KeyManager[] keyManagers(Path certPath, Path keyPath) throws GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        // 内存 KeyStore 的入口口令只在本方法生命周期内有效；随机生成、用完清零。
        char[] password = UUID.randomUUID().toString().toCharArray();
        try {
            store.load(null, null);
            List<Certificate> chain = readCertificates(certPath);
            PrivateKey privateKey = readPrivateKey(keyPath);
            store.setKeyEntry("mqtt-client", privateKey, password,
                    chain.toArray(new Certificate[0]));
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, password);
            return factory.getKeyManagers();
        } catch (IOException e) {
            throw new IllegalStateException("读取 MQTT TLS 客户端证书/私钥失败：" + certPath + " / " + keyPath, e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private static List<Certificate> readCertificates(Path path) throws GeneralSecurityException, IOException {
        try (InputStream in = Files.newInputStream(path)) {
            Collection<? extends Certificate> certs =
                    CertificateFactory.getInstance("X.509").generateCertificates(in);
            if (certs == null || certs.isEmpty()) {
                throw new GeneralSecurityException("PEM 证书文件为空：" + path);
            }
            return new ArrayList<>(certs);
        }
    }

    private static PrivateKey readPrivateKey(Path path) throws GeneralSecurityException, IOException {
        String pem = Files.readString(path, StandardCharsets.US_ASCII);
        byte[] der = decodePem(pem, "PRIVATE KEY");
        GeneralSecurityException last = null;
        // 只尝试常见的 TLS 客户端密钥算法；不引入 BouncyCastle。
        for (String algorithm : List.of("RSA", "EC", "Ed25519")) {
            try {
                return KeyFactory.getInstance(algorithm)
                        .generatePrivate(new PKCS8EncodedKeySpec(der));
            } catch (GeneralSecurityException e) {
                last = e;
            }
        }
        throw new GeneralSecurityException(
                "私钥不是受支持的未加密 PKCS#8 PEM（RSA/EC/Ed25519）：" + path, last);
    }

    private static byte[] decodePem(String pem, String label) throws GeneralSecurityException {
        String begin = "-----BEGIN " + label + "-----";
        String end = "-----END " + label + "-----";
        int start = pem.indexOf(begin);
        int stop = pem.indexOf(end);
        if (start < 0 || stop < 0 || stop <= start) {
            throw new GeneralSecurityException(
                    "缺少 " + begin + " 块（需要未加密 PKCS#8；PKCS#1 请先 openssl pkcs8 转换）");
        }
        String body = pem.substring(start + begin.length(), stop)
                .replaceAll("\\s+", "");
        try {
            return Base64.getDecoder().decode(body);
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("PEM 私钥 Base64 解码失败", e);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
