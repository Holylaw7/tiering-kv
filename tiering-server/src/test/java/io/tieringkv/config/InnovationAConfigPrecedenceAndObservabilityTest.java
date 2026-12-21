package io.tieringkv.config;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.CgroupMemoryAutopilot;
import io.tieringkv.memory.CgroupMemorySnapshot;
import io.tieringkv.memory.MemoryAutopilotMode;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.observability.ManagementHttpServer;
import io.tieringkv.observability.ServerInfoProvider;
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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Innovation A（ADR-0407）7 级配置优先级（CLI > -D > ENV > YAML 显式 > Autopilot > Profile > 内置）、
 * Fail-Closed 校验与 INFO memory / Prometheus /metrics 可观测性验收测试。
 */
class InnovationAConfigPrecedenceAndObservabilityTest {

    @TempDir
    Path tempDir;

    private static CgroupMemorySnapshot cgroupLimit(long limitBytes, long workingSetBytes, long fileBytes) {
        long current = Math.max(workingSetBytes, workingSetBytes + fileBytes / 2L);
        return new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V2,
                limitBytes, -1L, current, workingSetBytes,
                workingSetBytes, fileBytes, Math.max(0L, current - workingSetBytes),
                1L, 2L, "/tiering.scope", null);
    }

    @Test
    void enforcesStrictSevenLevelPrecedenceAcrossCliPropEnvYamlAutopilotAndProfile() throws Exception {
        long mib = 1L << 20;
        CgroupMemorySnapshot cg512 = cgroupLimit(512L * mib, 200L * mib, 16L * mib);
        CgroupMemorySnapshot cg1g = cgroupLimit(1024L * mib, 300L * mib, 20L * mib);

        // 1) 无 YAML 文件 + STANDARD profile + 512 MiB cgroup -> Autopilot 压过 Profile 默认值！
        TieringConfig.LoadedConfig noYaml = TieringConfig.loadOptionalWithMetadata(
                tempDir.resolve("absent.yaml"), RuntimeProfile.STANDARD, k -> null, k -> null);
        TieringConfig auto512 = TieringConfig.applyAutopilot(
                noYaml, cg512, MemoryAutopilotMode.AUTO, 216L * mib, Map.of());
        auto512.validate();
        assertThat(auto512.memory().maxBytes()).isEqualTo(48L * mib);
        assertThat(auto512.cache().blockCacheMaxBytes()).isEqualTo(24L * mib);
        assertThat(auto512.cache().blockCacheCapacity()).isGreaterThanOrEqualTo(12_288); // 24 MiB / 2048 B
        assertThat(auto512.wal().shardCount()).isEqualTo(2);
        assertThat(auto512.wal().maxSegmentBytes()).isEqualTo(8L * mib);
        assertThat(auto512.workers().migrationWorkers()).isEqualTo(1);
        assertThat(auto512.storage().coldFadvise()).isEqualTo("always");

        // 2) --memory-autopilot=off 时完全保留 Profile 预设（不被 cgroup 覆盖）
        TieringConfig autoOff = TieringConfig.applyAutopilot(
                noYaml, cg512, MemoryAutopilotMode.OFF, 216L * mib, Map.of());
        assertThat(autoOff.memory().maxBytes()).isEqualTo(RuntimeProfile.STANDARD.memoryLimitBytes());
        assertThat(autoOff.cache().blockCacheMaxBytes()).isEqualTo(RuntimeProfile.STANDARD.blockCacheMaxBytes());
        assertThat(autoOff.memory().autopilotMode()).isEqualTo("off");

        // 3) YAML 显式 memory.limit 压过 Autopilot，但 YAML 未写的 block-cache-max-bytes 仍由 Autopilot 自动配额
        Path partialYaml = tempDir.resolve("partial.yaml");
        Files.writeString(partialYaml, """
                memory:
                  limit: 209715200
                  autopilot: auto
                wal:
                  shards: 8
                """);
        TieringConfig.LoadedConfig loadedPartial = TieringConfig.loadWithMetadata(
                partialYaml, RuntimeProfile.STANDARD, k -> null, k -> null);
        TieringConfig yamlBeatsAuto = TieringConfig.applyAutopilot(
                loadedPartial, cg1g, MemoryAutopilotMode.AUTO, 432L * mib, Map.of());
        yamlBeatsAuto.validate();
        assertThat(yamlBeatsAuto.memory().maxBytes()).isEqualTo(200L * mib); // YAML 显式胜出
        assertThat(yamlBeatsAuto.wal().shardCount()).isEqualTo(8);            // YAML 显式胜出
        assertThat(yamlBeatsAuto.cache().blockCacheMaxBytes()).isEqualTo(64L * mib); // Autopilot 1Gi 自动配额生效
        assertThat(yamlBeatsAuto.storage().coldFadvise()).isEqualTo("write_scan");   // >= 1Gi 保留 Profile 默认 fadvise 交由运行期 Autopilot 按需触发

        // 4) ENV > YAML 显式，-D > ENV，CLI --memory-limit-mb > -D
        Map<String, String> env = Map.of(
                TieringConfig.ENV_MEMORY_LIMIT, String.valueOf(180L * mib),
                TieringConfig.ENV_BLOCK_CACHE_MAX_BYTES, String.valueOf(40L * mib));
        TieringConfig.LoadedConfig envLoaded = TieringConfig.loadWithMetadata(
                partialYaml, RuntimeProfile.STANDARD, k -> null, env::get);
        TieringConfig envWins = TieringConfig.applyAutopilot(
                envLoaded, cg1g, MemoryAutopilotMode.AUTO, 432L * mib, Map.of());
        assertThat(envWins.memory().maxBytes()).isEqualTo(180L * mib);
        assertThat(envWins.cache().blockCacheMaxBytes()).isEqualTo(40L * mib);

        Map<String, String> props = Map.of(
                TieringConfig.SYSPROP_MEMORY_LIMIT, String.valueOf(160L * mib));
        TieringConfig.LoadedConfig propLoaded = TieringConfig.loadWithMetadata(
                partialYaml, RuntimeProfile.STANDARD, props::get, env::get);
        TieringConfig propWins = TieringConfig.applyAutopilot(
                propLoaded, cg1g, MemoryAutopilotMode.AUTO, 432L * mib, Map.of());
        assertThat(propWins.memory().maxBytes()).isEqualTo(160L * mib);

        TieringConfig cliWins = TieringConfig.applyAutopilot(
                propLoaded, cg1g, MemoryAutopilotMode.AUTO, 432L * mib, Map.of("memory-limit-mb", "96"));
        assertThat(cliWins.memory().maxBytes()).isEqualTo(96L * mib);

        // 5) 非法 --memory-limit-mb 与非法 memory.autopilot 严格 Fail-Closed
        assertThatThrownBy(() -> TieringConfig.applyAutopilot(
                noYaml, cg1g, MemoryAutopilotMode.AUTO, 432L * mib, Map.of("memory-limit-mb", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        Path badAp = tempDir.resolve("bad-ap.yaml");
        Files.writeString(badAp, "memory:\n  autopilot: bogus\n");
        assertThatThrownBy(() -> TieringConfig.load(badAp))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void infoMemoryAndPrometheusMetricsExposeCgroupAutopilotAndBlockCacheFragmentation() throws Exception {
        long mib = 1L << 20;
        MemoryPool pool = new MemoryPool();
        BlockCache blockCache = new BlockCache(CachePolicy.ofBytes(16L * mib), pool);
        // 写入 10 个 4,158 B 块（命中 4,608 B 桶，真实碎片率 ~9.77%）
        byte[] payload = new byte[4158];
        for (int i = 0; i < 10; i++) {
            blockCache.put(1L, i * 4608L, ByteBuffer.wrap(payload));
        }

        MemoryManager mm = new MemoryManager(64L * mib, -1L);
        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(
                cgroupLimit(512L * mib, 420L * mib, 80L * mib)); // ~82% ws + 40M inactive_file -> ELEVATED (shrink + fadvise)

        try (CgroupMemoryAutopilot autopilot = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO, probe.get(), probe::get,
                blockCache, pool, mm::usedBytes, mm::maxBytes,
                () -> { }, () -> { }, ignored -> { })) {
            autopilot.evaluateOnce();

            MetricsRegistry metrics = new MetricsRegistry();
            StorageMetrics storageMetrics = new StorageMetrics();
            ServerInfoProvider info = new ServerInfoProvider(
                    metrics, mm, () -> 10L, 6379, "7.3.2",
                    storageMetrics, blockCache.statistics()::snapshot,
                    null, null, null, null, blockCache, null, autopilot);

            String memInfo = info.sections().get("memory").get();
            assertThat(memInfo)
                    .contains("block_cache_used_bytes:46080\r\n")
                    .contains("block_cache_payload_bytes:41580\r\n")
                    .contains("block_cache_effective_max_bytes:" + (12L * mib) + "\r\n")
                    .contains("block_cache_fragmentation_ratio:0.0977\r\n")
                    .contains("cgroup_version:v2\r\n")
                    .contains("cgroup_memory_limit_bytes:" + (512L * mib) + "\r\n")
                    .contains("cgroup_memory_working_set_bytes:" + (420L * mib) + "\r\n")
                    .contains("memory_autopilot_mode:auto\r\n")
                    .contains("memory_autopilot_active:1\r\n")
                    .contains("memory_autopilot_level:elevated\r\n")
                    .contains("memory_autopilot_cache_shrinks:1\r\n")
                    .contains("memory_autopilot_fadvise_triggers:1\r\n");

            String tieringInfo = info.sections().get("tiering").get();
            assertThat(tieringInfo)
                    .contains("tiering_block_cache_payload_bytes:41580\r\n")
                    .contains("tiering_block_cache_effective_max_bytes:" + (12L * mib) + "\r\n")
                    .contains("tiering_block_cache_fragmentation_ratio:0.0977\r\n");

            try (ManagementHttpServer mgmt = new ManagementHttpServer(
                    "127.0.0.1", 0, metrics, storageMetrics, blockCache.statistics()::snapshot,
                    null, null, null, pool, blockCache, null, autopilot)) {
                mgmt.start();
                HttpResponse<String> resp = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mgmt.boundPort() + "/metrics"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(resp.statusCode()).isEqualTo(200);
                assertThat(resp.body())
                        .contains("tieringkv_block_cache_used_bytes 46080\n")
                        .contains("tieringkv_block_cache_payload_bytes 41580\n")
                        .contains("tieringkv_block_cache_effective_max_bytes " + (12L * mib) + "\n")
                        .contains("tieringkv_block_cache_fragmentation_ratio 0.098\n")
                        .contains("tieringkv_cgroup_memory_limit_bytes " + (512L * mib) + "\n")
                        .contains("tieringkv_cgroup_memory_working_set_bytes " + (420L * mib) + "\n")
                        .contains("tieringkv_cgroup_oom_events_total 1\n")
                        .contains("tieringkv_memory_autopilot_active 1\n")
                        .contains("tieringkv_memory_autopilot_level 1\n")
                        .contains("tieringkv_memory_autopilot_actions_total{action=\"shrink\"} 1\n")
                        .contains("tieringkv_memory_autopilot_actions_total{action=\"fadvise\"} 1\n");
            }
        }
    }
}
