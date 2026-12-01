package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按 {@code targetKey} 隔离的纯 JDK 21 {@link HttpClient} + {@link SSLContext} 缓存（Wave 4 U2，ADR-0380）：
 * <ul>
 *   <li>修复存量每次请求新建未关闭 {@link HttpClient} 的线程/连接泄漏隐患；</li>
 *   <li>所有出站客户端强制配置 {@link HttpClient.Redirect#NEVER}，杜绝 3xx 重定向绕过 SSRF 防护；</li>
 *   <li>目标更新、禁用或删除时必须立即调用 {@link #evict(String)} 关闭旧客户端并清理缓存，杜绝旧 CA 或旧会话残留。</li>
 * </ul>
 */
@Component
public class K8sTargetClientCache {

    public static final int MAX_CA_CERT_BYTES = 64 * 1024;

    private final ConcurrentHashMap<String, CachedClient> cache = new ConcurrentHashMap<>();

    /** 校验可选自定义 CA 证书 PEM 合法性与体积上限（最大 64 KB）。 */
    public static void validateCaCertPem(String pem) {
        if (pem == null || pem.isBlank()) {
            return;
        }
        byte[] bytes = pem.trim().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CA_CERT_BYTES) {
            throw BusinessException.badRequest("自定义 CA 证书体积不能超过 64 KB");
        }
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(new ByteArrayInputStream(bytes));
            if (certs == null || certs.isEmpty()) {
                throw BusinessException.badRequest("自定义 CA 证书 PEM 未包含合法的 X.509 证书");
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw BusinessException.badRequest("自定义 CA 证书 PEM 格式非法：" + ex.getMessage());
        }
    }

    /** 按 targetKey 与配置指纹获取或重建隔离的 {@link HttpClient}。 */
    public HttpClient getOrCreate(String targetKey,
                                  String apiServer,
                                  String caCertPem,
                                  Path caCertPath,
                                  int connectTimeoutMs) {
        Objects.requireNonNull(targetKey, "targetKey");
        int safeTimeout = Math.max(1000, connectTimeoutMs);
        byte[] caBytes = resolveCaBytes(apiServer, caCertPem, caCertPath);
        String fingerprint = buildFingerprint(apiServer, safeTimeout, caBytes);

        CachedClient existing = cache.get(targetKey);
        if (existing != null && existing.fingerprint().equals(fingerprint)) {
            return existing.client();
        }

        HttpClient created = buildClient(safeTimeout, caBytes);
        CachedClient next = new CachedClient(fingerprint, created);
        CachedClient previous = cache.put(targetKey, next);
        if (previous != null && previous.client() != created) {
            closeQuietly(previous.client());
        }
        return created;
    }

    /** 立刻驱逐并关闭指定目标的缓存 {@link HttpClient}（目标更新/禁用/删除时调用）。 */
    public void evict(String targetKey) {
        if (targetKey == null) {
            return;
        }
        CachedClient removed = cache.remove(targetKey);
        if (removed != null) {
            closeQuietly(removed.client());
        }
    }

    public boolean contains(String targetKey) {
        return targetKey != null && cache.containsKey(targetKey);
    }

    public int size() {
        return cache.size();
    }

    @PreDestroy
    public void closeAll() {
        for (String key : cache.keySet()) {
            evict(key);
        }
    }

    private static byte[] resolveCaBytes(String apiServer, String caCertPem, Path caCertPath) {
        if (apiServer == null || !apiServer.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
            return null;
        }
        if (caCertPem != null && !caCertPem.isBlank()) {
            return caCertPem.trim().getBytes(StandardCharsets.UTF_8);
        }
        if (caCertPath != null && Files.isRegularFile(caCertPath)) {
            try {
                return Files.readAllBytes(caCertPath);
            } catch (IOException ex) {
                throw BusinessException.upstream("读取 Kubernetes CA 证书文件失败：" + ex.getMessage());
            }
        }
        return null;
    }

    private static HttpClient buildClient(int connectTimeoutMs, byte[] caBytes) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (caBytes != null && caBytes.length > 0) {
            builder.sslContext(buildSslContext(caBytes));
        }
        return builder.build();
    }

    private static SSLContext buildSslContext(byte[] pemBytes) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(new ByteArrayInputStream(pemBytes));
            if (certs == null || certs.isEmpty()) {
                throw BusinessException.upstream("Kubernetes CA 证书为空或格式非法");
            }
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int idx = 0;
            for (Certificate cert : certs) {
                ks.setCertificateEntry("k8s-ca-" + idx++, cert);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, tmf.getTrustManagers(), null);
            return ssl;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw BusinessException.upstream("加载 Kubernetes CA 证书失败：" + ex.getMessage());
        }
    }

    private static String buildFingerprint(String apiServer, int connectTimeoutMs, byte[] caBytes) {
        String caHash = (caBytes == null || caBytes.length == 0) ? "default-truststore" : sha256Hex(caBytes);
        return apiServer + "|" + connectTimeoutMs + "|" + caHash;
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void closeQuietly(HttpClient client) {
        if (client != null) {
            try {
                client.close();
            } catch (Exception ignored) {
            }
        }
    }

    private record CachedClient(String fingerprint, HttpClient client) {
    }
}
