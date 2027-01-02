package io.tieringkv.storage.wal;

import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.observability.ManagementHttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P1-12 门禁测试：WAL 锁存写故障（如 ENOSPC）后 {@code /readyz} 必须返回 503，
 * {@code /healthz} 保持进程存活 200；故障恢复自愈后 {@code /readyz} 恢复 200。
 */
class ManagementReadyzWalLatchTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void readyzReturns503WhenWalLatchesWriteErrorAndRecoversAfterHeal(@TempDir Path dir) throws Exception {
        WALConfig walConfig = new WALConfig(
                dir.resolve("wal"), 1 << 20, WALConfig.FsyncPolicy.ALWAYS, 1,
                WALConfig.IoMode.NIO, false);
        AtomicBoolean failDisk = new AtomicBoolean(false);
        MetricsRegistry metrics = new MetricsRegistry();

        try (WALManager wal = new WALManager(walConfig);
             ManagementHttpServer mgmt = new ManagementHttpServer(
                     "127.0.0.1", 0, metrics, null, null, null, null, wal)) {
            mgmt.start();
            String base = "http://127.0.0.1:" + mgmt.boundPort();

            // 1. 正常状态：/healthz 与 /readyz 均 200
            assertThat(get(base + "/healthz").statusCode()).isEqualTo(200);
            assertThat(get(base + "/readyz").statusCode()).isEqualTo(200);
            assertThat(wal.hasLatchedWriteError()).isFalse();

            // 2. 注入模拟 ENOSPC 磁盘写故障 -> WAL 锁存 latchedBgError
            wal.setDiskIoHookForTesting(op -> {
                if (failDisk.get()) {
                    throw new IOException("No space left on device (simulated ENOSPC on " + op + ")");
                }
            });
            failDisk.set(true);
            byte[] k = "k-enospc".getBytes(StandardCharsets.UTF_8);
            byte[] v = "v-enospc".getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> wal.appendSingleAndTrack(
                    wal.routeShard(k), WALEntry.Operation.PUT, System.currentTimeMillis(), k, v, -1L))
                    .isInstanceOf(RuntimeException.class);

            assertThat(wal.hasLatchedWriteError()).isTrue();
            assertThat(get(base + "/healthz").statusCode()).isEqualTo(200);
            HttpResponse<String> notReady = get(base + "/readyz");
            assertThat(notReady.statusCode()).isEqualTo(503);
            assertThat(notReady.body()).contains("wal_write_failed");

            // 3. 磁盘故障解除后真实写成功 -> 锁存清零，/readyz 自愈恢复 200
            failDisk.set(false);
            long tok = wal.appendSingleAndTrack(
                    wal.routeShard(k), WALEntry.Operation.PUT, System.currentTimeMillis(), k, v, -1L);
            wal.completeApply(wal.routeShard(k), tok);
            assertThat(wal.hasLatchedWriteError()).isFalse();
            assertThat(get(base + "/readyz").statusCode()).isEqualTo(200);

            // 4. 停接状态下 /healthz 与 /readyz 均 503
            metrics.stopAccepting();
            assertThat(get(base + "/healthz").statusCode()).isEqualTo(503);
            assertThat(get(base + "/readyz").statusCode()).isEqualTo(503);
        }
    }

    private static HttpResponse<String> get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
