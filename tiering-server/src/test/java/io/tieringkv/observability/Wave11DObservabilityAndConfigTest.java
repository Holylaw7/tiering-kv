package io.tieringkv.observability;

import io.tieringkv.cache.block.CacheStatistics;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.StorageMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 11D（ADR-0402）服务端配置解析与可观测性门禁测试：
 * 覆盖 YAML {@code storage.compaction-rate-limit-mbps}、Fail-Closed 校验、
 * {@code /metrics} 与 {@code INFO tiering} 限速及堆外 {@code DirectBufferPool} 指标。
 */
class Wave11DObservabilityAndConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void yamlConfigLoadsCompactionRateLimitAndRejectsNegativeValues() throws Exception {
        Path validYaml = tempDir.resolve("valid.yaml");
        Files.writeString(validYaml, """
                storage:
                  data-dir: ./data-soak
                  compaction-rate-limit-mbps: 20
                """);
        TieringConfig cfg = TieringConfig.load(validYaml);
        cfg.validate();
        assertThat(cfg.storage().compactionRateLimitMbps()).isEqualTo(20.0);
        assertThat(cfg.describe()).contains("storage.compaction-rate-limit-mbps=20.00");

        Path invalidYaml = tempDir.resolve("invalid.yaml");
        Files.writeString(invalidYaml, """
                storage:
                  compaction-rate-limit-mbps: -5
                """);
        assertThatThrownBy(() -> TieringConfig.load(invalidYaml))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("compaction-rate-limit-mbps");

        TieringConfig defaults = TieringConfig.load(null);
        defaults.validate();
        assertThat(defaults.storage().compactionRateLimitMbps()).isEqualTo(0.0);
    }

    @Test
    void metricsAndInfoExposeCompactionThrottlingAndDirectBufferPoolStats() throws Exception {
        MetricsRegistry metrics = new MetricsRegistry();
        StorageMetrics storage = new StorageMetrics();
        storage.setCompactionRateLimitMbps(20.0);
        storage.recordCompaction(4_000_000L, 2_000_000L, 120_000_000L);
        storage.recordCompactionThrottled(85_500_000L);

        MemoryPool pool = new MemoryPool();
        ByteBuffer buf = pool.allocateRaw(4096);
        pool.release(buf);
        ByteBuffer reused = pool.allocateRaw(4096);
        pool.release(reused);

        CacheStatistics cacheStats = new CacheStatistics();
        ServerInfoProvider infoProvider = new ServerInfoProvider(
                metrics, new MemoryManager(16L << 20), () -> 42L, 6379, "7.2.0",
                storage, cacheStats::snapshot, null);
        String tieringInfo = infoProvider.sections().get("tiering").get();
        assertThat(tieringInfo)
                .contains("tiering_compaction_throttled_ms_total:85.500\r\n")
                .contains("tiering_compaction_rate_limit_mbps:20.00\r\n");

        try (ManagementHttpServer mgmt = new ManagementHttpServer(
                "127.0.0.1", 0, metrics, storage, cacheStats::snapshot,
                null, null, null, pool)) {
            mgmt.start();
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mgmt.boundPort() + "/metrics"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            String body = resp.body();
            assertThat(body)
                    .contains("tieringkv_compaction_throttled_ms_total 85.500\n")
                    .contains("tieringkv_compaction_rate_limit_mbps 20.000\n")
                    .contains("tieringkv_direct_pool_allocated_bytes_total 4096\n")
                    .contains("tieringkv_direct_pool_pooled_bytes 4096\n")
                    .contains("tieringkv_direct_pool_reuses_total 1\n")
                    .contains("tieringkv_jvm_direct_buffer_used_bytes ");
        }
    }
}
