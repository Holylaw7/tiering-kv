package io.tieringkv.runtime;

import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.runtime.CoordinatorRuntime.RuntimeCoordinator;
import io.tieringkv.runtime.GatewayRuntime.RunningGateway;
import io.tieringkv.runtime.MetadataRuntime.RunningMetadata;
import io.tieringkv.runtime.ParticipantRuntime.RunningParticipant;
import io.tieringkv.testkit.TestPorts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 6A（ADR-0383）证伪测试：验证分布式 GatewayRuntime 的
 * {@code --password / TIERING_PASSWORD} 与 {@code --tls-* / TIERING_TLS_*} 解析优先级、
 * Fail-Closed 校验，以及真实 TLS + AUTH 端到端 RESP 握手与读写。
 */
class GatewayRuntimeTlsAndAuthTest {

    @TempDir
    Path tempDir;

    @Test
    void resolvesPasswordAndTlsConfigWithCliOverEnvAndFailClosedValidation() throws Exception {
        Path cert = Files.writeString(tempDir.resolve("tls.crt"), "dummy-cert");
        Path key = Files.writeString(tempDir.resolve("tls.key"), "dummy-key");
        Path ca = Files.writeString(tempDir.resolve("ca.crt"), "dummy-ca");

        // 1. 口令解析：CLI --password > TIERING_PASSWORD > null
        assertThat(GatewayRuntime.resolvePassword(Map.of(), k -> null)).isNull();
        assertThat(GatewayRuntime.resolvePassword(Map.of(), k -> "TIERING_PASSWORD".equals(k) ? "env-pw" : null))
                .isEqualTo("env-pw");
        assertThat(GatewayRuntime.resolvePassword(
                Map.of("password", "cli-pw"),
                k -> "TIERING_PASSWORD".equals(k) ? "env-pw" : null))
                .isEqualTo("cli-pw");

        // 2. TLS 默认关闭
        assertThat(GatewayRuntime.resolveTlsConfig(Map.of(), k -> null).enabled()).isFalse();

        // 3. TLS 从环境变量解析（含可选 CA）
        Map<String, String> env = Map.of(
                "TIERING_TLS_ENABLED", "true",
                "TIERING_TLS_CERT_PATH", cert.toString(),
                "TIERING_TLS_KEY_PATH", key.toString(),
                "TIERING_TLS_CA_PATH", ca.toString(),
                "TIERING_TLS_REQUIRE_CLIENT_AUTH", "true");
        ServerConfig.TlsConfig fromEnv = GatewayRuntime.resolveTlsConfig(Map.of(), env::get);
        assertThat(fromEnv.enabled()).isTrue();
        assertThat(fromEnv.certPath()).isEqualTo(cert);
        assertThat(fromEnv.keyPath()).isEqualTo(key);
        assertThat(fromEnv.caPath()).isEqualTo(ca);
        assertThat(fromEnv.requireClientAuth()).isTrue();

        // 4. Fail-Closed：缺 cert/key、文件不存在、开启 mTLS 但缺 ca-path 必须抛异常
        assertThatThrownBy(() -> GatewayRuntime.resolveTlsConfig(Map.of("tls-enabled", "true"), k -> null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tls-cert-path");

        assertThatThrownBy(() -> GatewayRuntime.resolveTlsConfig(Map.of(
                "tls-enabled", "true",
                "tls-cert-path", tempDir.resolve("missing.crt").toString(),
                "tls-key-path", key.toString()), k -> null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing or unreadable");

        assertThatThrownBy(() -> GatewayRuntime.resolveTlsConfig(Map.of(
                "tls-enabled", "true",
                "tls-cert-path", cert.toString(),
                "tls-key-path", key.toString(),
                "tls-require-client-auth", "true"), k -> null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mTLS");
    }

    @Test
    @SuppressWarnings("deprecation")
    void gatewayEnforcesRealTlsHandshakeAndAuthEndToEnd() throws Exception {
        SelfSignedCertificate ssc = new SelfSignedCertificate("127.0.0.1");
        ServerConfig.TlsConfig tlsConfig = new ServerConfig.TlsConfig(
                true, ssc.certificate().toPath(), ssc.privateKey().toPath(), null, false);

        Path metaDir = Files.createDirectories(tempDir.resolve("meta"));
        Path p1Dir = Files.createDirectories(tempDir.resolve("p1"));
        int metaPort = TestPorts.freePort();
        int p1Port = TestPorts.freePort();
        int coordPort = TestPorts.freePort();
        int gwPort = TestPorts.freePort();

        try (RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-tls",
                "rpc-port", String.valueOf(metaPort),
                "data-dir", metaDir.toString()));
             RunningParticipant p1 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1-tls",
                     "region-id", "r1",
                     "rpc-port", String.valueOf(p1Port),
                     "data-dir", p1Dir.toString()))) {

            RuntimeCoordinator coordinator = RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-tls",
                    "rpc-port", String.valueOf(coordPort),
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", "r1@127.0.0.1:" + p1.boundPort()));

            try (RunningGateway gateway = GatewayRuntime.startServer(
                    coordinator, gwPort, "gw-secret-670", tlsConfig)) {

                // 1. 明文 TCP 访问 TLS 网关必须失败（无法收到 +PONG）
                assertThatThrownBy(() -> {
                    try (Socket plain = new Socket("127.0.0.1", gateway.port())) {
                        plain.setSoTimeout(3_000);
                        plain.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8));
                        plain.getOutputStream().flush();
                        int first = plain.getInputStream().read();
                        if (first == -1) {
                            throw new IOException("TLS server rejected plaintext with EOF");
                        }
                        throw new IOException("unexpected non-TLS byte: " + first);
                    }
                }).isInstanceOf(IOException.class);

                // 2. 使用自签证书构建精确 TrustStore（非 trustAll）发起真 TLS 握手
                SSLContext sslContext = trustCertContext(ssc.certificate().toPath());
                try (SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory()
                        .createSocket("127.0.0.1", gateway.port())) {
                    ssl.setSoTimeout(5_000);
                    ssl.startHandshake();
                    OutputStream out = ssl.getOutputStream();
                    InputStream in = new BufferedInputStream(ssl.getInputStream());

                    // 2a. 未 AUTH 必须返回 -NOAUTH
                    sendCmd(out, "PING");
                    assertThat(readLine(in)).startsWith("-NOAUTH");

                    // 2b. 错误口令被拒绝
                    sendCmd(out, "AUTH", "wrong-pass");
                    assertThat(readLine(in)).startsWith("-WRONGPASS");

                    // 2c. 正确口令认证后可读写分布式 Region
                    sendCmd(out, "AUTH", "gw-secret-670");
                    assertThat(readLine(in)).isEqualTo("+OK");

                    sendCmd(out, "PING");
                    assertThat(readLine(in)).isEqualTo("+PONG");

                    sendCmd(out, "SET", "tls:cluster:k1", "v670");
                    assertThat(readLine(in)).isEqualTo("+OK");

                    sendCmd(out, "GET", "tls:cluster:k1");
                    assertThat(readLine(in)).isEqualTo("$4");
                    assertThat(readLine(in)).isEqualTo("v670");
                }
            }
        }
    }

    private static SSLContext trustCertContext(Path certPem) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Certificate cert;
        try (InputStream in = Files.newInputStream(certPem)) {
            cert = cf.generateCertificate(in);
        }
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setCertificateEntry("gw-ca", cert);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static void sendCmd(OutputStream out, String... parts) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append('*').append(parts.length).append("\r\n");
        for (String part : parts) {
            byte[] b = part.getBytes(StandardCharsets.UTF_8);
            sb.append('$').append(b.length).append("\r\n").append(part).append("\r\n");
        }
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new IOException("unexpected EOF");
            }
            if (b == '\r') {
                int lf = in.read();
                if (lf != '\n') {
                    throw new IOException("expected LF");
                }
                return baos.toString(StandardCharsets.UTF_8);
            }
            baos.write(b);
        }
    }
}
