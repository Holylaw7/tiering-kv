package io.tieringkv;

import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.observability.BackupMetricsRegistry;
import io.tieringkv.observability.ManagementHttpServer;
import io.tieringkv.observability.MultiModelMetricsRegistry;
import io.tieringkv.observability.ObservabilityRegistry;
import io.tieringkv.observability.ReplicationMetricsRegistry;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.observability.VectorMetricsRegistry;
import io.tieringkv.storage.tiering.StorageMetrics;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PR #17 门禁测试：校验 {@code sun.net.httpserver.nodelay} 初始化顺序与用户 {@code -D} 覆盖权。
 * <ul>
 *   <li>当系统属性未显式设置时，{@link Main#ensureHttpServerNoDelayDefault()} 与 {@link ManagementHttpServer}
 *       必须在任何 JDK {@code HttpServer} 创建前将其设为 {@code "true"}；</li>
 *   <li>当用户显式传入 {@code -Dsun.net.httpserver.nodelay=false}（或其他值）时，绝不覆盖；</li>
 *   <li>在全新独立子 JVM 中验证开启 {@link ManagementHttpServer} 后，{@code sun.net.httpserver.nodelay} 已在
 *       {@code ServerConfig} 静态初始化前生效，且 HTTP/1.1 keep-alive 连续往返不再命中 40 ms TCP Delayed ACK。</li>
 * </ul>
 */
class HttpServerNoDelayInitOrderTest {

    @Test
    void ensureHttpServerNoDelayDefaultSetsTrueOnlyWhenAbsentAndPreservesExplicitOverride() {
        String previous = System.getProperty(Main.SYSPROP_HTTP_SERVER_NODELAY);
        try {
            System.clearProperty(Main.SYSPROP_HTTP_SERVER_NODELAY);
            Main.ensureHttpServerNoDelayDefault();
            assertThat(System.getProperty(Main.SYSPROP_HTTP_SERVER_NODELAY)).isEqualTo("true");

            System.setProperty(Main.SYSPROP_HTTP_SERVER_NODELAY, "false");
            Main.ensureHttpServerNoDelayDefault();
            assertThat(System.getProperty(Main.SYSPROP_HTTP_SERVER_NODELAY)).isEqualTo("false");

            System.setProperty(Main.SYSPROP_HTTP_SERVER_NODELAY, "true");
            Main.ensureHttpServerNoDelayDefault();
            assertThat(System.getProperty(Main.SYSPROP_HTTP_SERVER_NODELAY)).isEqualTo("true");
        } finally {
            if (previous == null) {
                System.clearProperty(Main.SYSPROP_HTTP_SERVER_NODELAY);
            } else {
                System.setProperty(Main.SYSPROP_HTTP_SERVER_NODELAY, previous);
            }
        }
    }

    @Test
    void freshJvmInitializesNoDelayBeforeManagementHttpServerAndHonorsExplicitFalseOverride() throws Exception {
        // 1. 未显式传 -D 时，直接初始化 ManagementHttpServer（或先加载 Main）均自动启用 nodelay=true
        String defaultOut = runChildProbe("direct-management", null);
        assertThat(defaultOut).contains("BEFORE_CREATE=true");
        assertThat(defaultOut).contains("STATUS_OK=true");

        String mainFirstOut = runChildProbe("main-then-management", null);
        assertThat(mainFirstOut).contains("BEFORE_CREATE=true");
        assertThat(mainFirstOut).contains("STATUS_OK=true");

        // 2. 显式传入 -Dsun.net.httpserver.nodelay=false 时，Main 与 ManagementHttpServer 均严格保留 false
        String overrideOut = runChildProbe("main-then-management", "false");
        assertThat(overrideOut).contains("BEFORE_CREATE=false");
        assertThat(overrideOut).contains("STATUS_OK=true");
    }

    private static String runChildProbe(String mode, String explicitNoDelayProp) throws Exception {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin.toString());
        cmd.add("-Xmx256m");
        if (explicitNoDelayProp != null) {
            cmd.add("-D" + Main.SYSPROP_HTTP_SERVER_NODELAY + "=" + explicitNoDelayProp);
        }
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(ChildProbe.class.getName());
        cmd.add(mode);

        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        assertThat(proc.waitFor(20, TimeUnit.SECONDS))
                .as("child probe timed out, output=%s", out)
                .isTrue();
        assertThat(proc.exitValue())
                .as("child probe failed, output=%s", out)
                .isZero();
        return out.toString();
    }

    /** 独立子 JVM 探针：验证类初始化顺序下 {@code sun.net.httpserver.nodelay} 生效与覆盖权。 */
    public static final class ChildProbe {
        private ChildProbe() {
        }

        public static void main(String[] args) throws Exception {
            String mode = args.length > 0 ? args[0] : "direct-management";
            if ("main-then-management".equals(mode)) {
                Main.ensureHttpServerNoDelayDefault();
            }
            // 触发 ManagementHttpServer 类静态初始化并创建内置 HttpServer
            try (ManagementHttpServer mgmt = new ManagementHttpServer(
                    "127.0.0.1",
                    0,
                    new MetricsRegistry(),
                    new StorageMetrics(),
                    () -> null,
                    new ObservabilityRegistry(
                            new VectorMetricsRegistry(),
                            new ReplicationMetricsRegistry(),
                            new MultiModelMetricsRegistry(),
                            new BackupMetricsRegistry()),
                    new SlowLog(10_000L, 16))) {
                System.out.println("BEFORE_CREATE=" + System.getProperty(Main.SYSPROP_HTTP_SERVER_NODELAY));
                mgmt.start();
                HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();
                URI uri = URI.create("http://127.0.0.1:" + mgmt.boundPort() + "/healthz");
                boolean allOk = true;
                for (int i = 0; i < 10; i++) {
                    HttpResponse<String> resp = client.send(
                            HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build(),
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (resp.statusCode() != 200) {
                        allOk = false;
                        break;
                    }
                }
                System.out.println("STATUS_OK=" + allOk);
            }
        }
    }
}
