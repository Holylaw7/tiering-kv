package io.tieringkv.observability;

import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0404 Batch 2 Step 4 指标暴露测试（B2-P1-12）：
 * 验证 ManagementHttpServer /metrics 暴露 {@code tieringkv_wal_write_errors_total} 计数器。
 */
class Batch2WalMetricsExposureTest {

    @TempDir
    Path tempDir;

    @Test
    void prometheusMetricsExposeWalWriteErrorsCounter() throws Exception {
        try (WALManager wal = new WALManager(new WALConfig(
                tempDir.resolve("wal"), 4L << 20, WALConfig.FsyncPolicy.NO, 2,
                WALConfig.IoMode.NIO, false));
             ManagementHttpServer mgmt = new ManagementHttpServer(
                     "127.0.0.1", 0, new MetricsRegistry(), null, null, null, null, wal)) {
            String body = mgmt.renderPrometheus();
            assertThat(body).contains("# TYPE tieringkv_wal_write_errors_total counter");
            assertThat(body).contains("tieringkv_wal_write_errors_total 0");
        }
    }
}
