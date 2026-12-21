package io.tieringkv.config;

import io.tieringkv.Main;
import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.observability.ManagementHttpServer;
import io.tieringkv.observability.ServerInfoProvider;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.cold.ColdIoOptions;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.CompactionRateLimitOptions;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.StorageMetrics;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Stage 3（ADR-0405）CLI 双形态解析、--profile=compact 预设、6 级覆写优先级与新指标验收测试。
 */
class Stage3CompactProfileConfigTest {

    @TempDir
    Path tempDir;

    @SuppressWarnings("unchecked")
    private static Map<String, String> invokeParseArgs(String... args) throws Exception {
        Method m = Main.class.getDeclaredMethod("parseArgs", String[].class);
        m.setAccessible(true);
        try {
            return (Map<String, String>) m.invoke(null, (Object) args);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            if (ex.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw ex;
        }
    }

    @Test
    void parseArgsSupportsBothEqualsAndSpaceFormsAndFailsClosed() throws Exception {
        Map<String, String> parsed = invokeParseArgs(
                "--profile=compact",
                "--config", "/etc/tiering.yaml",
                "--cold-io-mode=pread",
                "--cold-fadvise", "always",
                "--block-cache-mb=32",
                "--compaction-rate-limit-mbps", "-1");
        assertThat(parsed)
                .containsEntry("profile", "compact")
                .containsEntry("config", "/etc/tiering.yaml")
                .containsEntry("cold-io-mode", "pread")
                .containsEntry("cold-fadvise", "always")
                .containsEntry("block-cache-mb", "32")
                .containsEntry("compaction-rate-limit-mbps", "-1");

        assertThatThrownBy(() -> invokeParseArgs("--profile"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeParseArgs("--profile", "--config", "a.yaml"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeParseArgs("--profile="))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeParseArgs("--=compact"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeParseArgs("positional"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void runtimeProfilePrecedenceAndYamlOverrideAndEnvOverride() throws Exception {
        // 1) Profile 优先级：CLI > -D > ENV > STANDARD
        Map<String, String> props = Map.of(RuntimeProfile.SYSPROP_PROFILE, "performance");
        Map<String, String> envs = Map.of(RuntimeProfile.ENV_PROFILE, "compact");
        assertThat(RuntimeProfile.resolve("compact", props::get, envs::get)).isEqualTo(RuntimeProfile.COMPACT);
        assertThat(RuntimeProfile.resolve(null, props::get, envs::get)).isEqualTo(RuntimeProfile.PERFORMANCE);
        assertThat(RuntimeProfile.resolve(null, k -> null, envs::get)).isEqualTo(RuntimeProfile.COMPACT);
        assertThat(RuntimeProfile.resolve(null, k -> null, k -> null)).isEqualTo(RuntimeProfile.STANDARD);
        assertThatThrownBy(() -> RuntimeProfile.parse("turbo"))
                .isInstanceOf(IllegalArgumentException.class);

        // 2) 空/极简 YAML 自动继承 --profile=compact 紧凑预设
        Path minimalYaml = tempDir.resolve("minimal.yaml");
        Files.writeString(minimalYaml, """
                server:
                  port: 6389
                storage:
                  data-dir: ./compact-data
                """);
        TieringConfig compact = TieringConfig.load(minimalYaml, RuntimeProfile.COMPACT, k -> null, k -> null);
        compact.validate();
        assertThat(compact.server().port()).isEqualTo(6389);
        assertThat(compact.memory().maxBytes()).isEqualTo(128L << 20);
        assertThat(compact.wal().shardCount()).isEqualTo(4);
        assertThat(compact.wal().maxSegmentBytes()).isEqualTo(16L << 20);
        assertThat(compact.workers().shardCount()).isEqualTo(4);
        assertThat(compact.cache().blockCacheMaxBytes()).isEqualTo(32L << 20);
        assertThat(compact.storage().coldIoMode()).isEqualTo("pread");
        assertThat(compact.storage().coldFadvise()).isEqualTo("always");
        assertThat(compact.storage().compactionThreshold()).isEqualTo(4);
        assertThat(compact.storage().compactionRateMode()).isEqualTo("adaptive");
        assertThat(compact.storage().tombstoneCompactionRatio()).isEqualTo(0.25);
        assertThat(compact.storage().coldPendingThresholdBytes()).isEqualTo(2L << 20);

        // 3) YAML 显式字段压过 Profile；-D / ENV 压过 YAML
        Path explicitYaml = tempDir.resolve("explicit.yaml");
        Files.writeString(explicitYaml, """
                memory:
                  limit: 268435456
                cache:
                  block-cache-max-bytes: 16777216
                storage:
                  cold-io-mode: mmap
                  cold-fadvise: off
                  compaction-threshold: 6
                  compaction-rate-mode: off
                """);
        TieringConfig yamlWins = TieringConfig.load(explicitYaml, RuntimeProfile.COMPACT, k -> null, k -> null);
        yamlWins.validate();
        assertThat(yamlWins.memory().maxBytes()).isEqualTo(256L << 20);
        assertThat(yamlWins.cache().blockCacheMaxBytes()).isEqualTo(16L << 20);
        assertThat(yamlWins.storage().coldIoMode()).isEqualTo("mmap");
        assertThat(yamlWins.storage().coldFadvise()).isEqualTo("off");
        assertThat(yamlWins.storage().compactionThreshold()).isEqualTo(6);
        assertThat(yamlWins.storage().compactionRateMode()).isEqualTo("off");

        Map<String, String> sysProps = Map.of(
                ColdIoOptions.SYSPROP_COLD_IO_MODE, "pread",
                ColdIoOptions.SYSPROP_COLD_FADVISE, "write_scan",
                TieringConfig.SYSPROP_BLOCK_CACHE_MAX_BYTES, "50331648",
                TieringConfig.SYSPROP_COMPACTION_THRESHOLD, "5",
                CompactionRateLimitOptions.SYSPROP_COMPACTION_RATE_MODE, "adaptive");
        TieringConfig propWins = TieringConfig.load(explicitYaml, RuntimeProfile.COMPACT, sysProps::get, k -> null);
        propWins.validate();
        assertThat(propWins.storage().coldIoMode()).isEqualTo("pread");
        assertThat(propWins.storage().coldFadvise()).isEqualTo("write_scan");
        assertThat(propWins.cache().blockCacheMaxBytes()).isEqualTo(48L << 20);
        assertThat(propWins.storage().compactionThreshold()).isEqualTo(5);
        assertThat(propWins.storage().compactionRateMode()).isEqualTo("adaptive");

        // 4) 非法值严格 Fail-Closed
        Path badIo = tempDir.resolve("bad-io.yaml");
        Files.writeString(badIo, "storage:\n  cold-io-mode: direct_magic\n");
        assertThatThrownBy(() -> TieringConfig.load(badIo, RuntimeProfile.STANDARD, k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);

        Path badThresh = tempDir.resolve("bad-thresh.yaml");
        Files.writeString(badThresh, "storage:\n  compaction-threshold: 1\n");
        TieringConfig badCfg = TieringConfig.load(badThresh, RuntimeProfile.STANDARD, k -> null, k -> null);
        assertThatThrownBy(badCfg::validate).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void metricsAndInfoExposeStage3ColdIoFadviseBoundedCacheWalP99AndAdaptiveBrakes() throws Exception {
        Path walDir = tempDir.resolve("wal");
        Path coldDir = tempDir.resolve("cold");
        Path snapDir = tempDir.resolve("snaps");
        MetricsRegistry metrics = new MetricsRegistry();
        StorageMetrics storageMetrics = new StorageMetrics();
        storageMetrics.setCompactionRateLimitMbps(32.0);
        storageMetrics.recordAdaptiveCompactionBrake();
        storageMetrics.recordAdaptiveCompactionBrake();

        MemoryPool pool = new MemoryPool();
        BlockCache blockCache = new BlockCache(CachePolicy.of(256, 32L << 20), pool);
        MemoryManager mm = new MemoryManager(16L << 20);
        MemTable mem = MemTable.create(mm);

        try (WALManager wal = new WALManager(new WALConfig(walDir, 1L << 20, WALConfig.FsyncPolicy.ALWAYS, 2));
             ColdStorageEngine cold = new ColdStorageEngine(
                     ColdStorageEngine.Config.defaults(coldDir)
                             .withColdIoMode(ColdIoOptions.ColdIoMode.PREAD)
                             .withColdFadviseMode(ColdIoOptions.ColdFadviseMode.ALWAYS)
                             .withCompactionRateMode(CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE),
                     blockCache, null)) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            walStorage.put("k".getBytes(StandardCharsets.UTF_8), "v".getBytes(StandardCharsets.UTF_8));

            PhysicalSnapshotCoordinator snap = new PhysicalSnapshotCoordinator(
                    snapDir, 3, wal, mem, cold, null, null, null, null);
            ServerInfoProvider info = new ServerInfoProvider(
                    metrics, mm, () -> 1L, 6379, "7.3.0",
                    storageMetrics, blockCache.statistics()::snapshot,
                    null, snap, wal, null, blockCache, cold);

            String tieringInfo = info.sections().get("tiering").get();
            assertThat(tieringInfo)
                    .contains("tiering_compaction_adaptive_brakes:2\r\n")
                    .contains("tiering_block_cache_used_bytes:0\r\n")
                    .contains("tiering_block_cache_max_bytes:33554432\r\n")
                    .contains("tiering_cold_io_mode:pread\r\n")
                    .contains("tiering_cold_fadvise_mode:always\r\n")
                    .contains("tiering_compaction_rate_mode:adaptive\r\n");

            String persistInfo = info.sections().get("persistence").get();
            assertThat(persistInfo).contains("wal_fsync_p99_ms:");

            try (ManagementHttpServer mgmt = new ManagementHttpServer(
                    "127.0.0.1", 0, metrics, storageMetrics, blockCache.statistics()::snapshot,
                    null, null, wal, pool, blockCache, cold)) {
                mgmt.start();
                HttpResponse<String> resp = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mgmt.boundPort() + "/metrics"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(resp.statusCode()).isEqualTo(200);
                assertThat(resp.body())
                        .contains("tieringkv_cold_io_mode{mode=\"pread\"} 1\n")
                        .contains("tieringkv_cold_fadvise_active ")
                        .contains("tieringkv_cold_fadvise_calls_total ")
                        .contains("tieringkv_cold_fadvise_bytes_total ")
                        .contains("tieringkv_cold_fadvise_errors_total ")
                        .contains("tieringkv_block_cache_used_bytes 0\n")
                        .contains("tieringkv_block_cache_max_bytes 33554432\n")
                        .contains("tieringkv_wal_fsync_p99_ms ")
                        .contains("tieringkv_compaction_adaptive_brakes_total 2\n");
            }
        }
    }

    @Test
    void vectorRehydrateColdModePrecedenceAndFailClosed() throws Exception {
        Method resolve = Main.class.getDeclaredMethod(
                "resolveVectorRehydrateColdMode",
                String.class, java.util.function.Function.class, java.util.function.Function.class);
        resolve.setAccessible(true);

        java.util.function.Function<String, String> empty = k -> null;
        java.util.function.Function<String, String> propAlways =
                k -> Main.SYSPROP_VECTOR_REHYDRATE_COLD.equals(k) ? "always" : null;
        java.util.function.Function<String, String> envNever =
                k -> Main.ENV_VECTOR_REHYDRATE_COLD.equals(k) ? "never" : null;

        assertThat(resolve.invoke(null, null, empty, empty)).isEqualTo("auto");
        assertThat(resolve.invoke(null, null, empty, envNever)).isEqualTo("never");
        assertThat(resolve.invoke(null, null, propAlways, envNever)).isEqualTo("always");
        assertThat(resolve.invoke(null, "never", propAlways, envNever)).isEqualTo("never");
        assertThatThrownBy(() -> {
            try {
                resolve.invoke(null, "bogus", empty, empty);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        }).isInstanceOf(IllegalArgumentException.class);

        // 验证 never 跳过回填
        Method rehydrate = Main.class.getDeclaredMethod(
                "rehydrateVectorsOnStartup",
                String.class, VectorIndexSyncStorageEngine.class, StorageEngine.class,
                VectorIndexStore.class, Path.class, Path.class, Path.class);
        rehydrate.setAccessible(true);
        MemTable hot = MemTable.create();
        VectorIndexStore store = new VectorIndexStore(6);
        VectorIndexSyncStorageEngine sync = new VectorIndexSyncStorageEngine(hot, store);
        assertThat(rehydrate.invoke(null, "never", sync, hot, store, null, null, null)).isEqualTo(0);

        // 验证 1C 容器下保留最小并发分片下限 4（不突破配置上限），多核按配置上限扩展
        Method shardMethod = Main.class.getDeclaredMethod("resolveShardCount", int.class, int.class);
        shardMethod.setAccessible(true);
        assertThat(shardMethod.invoke(null, 16, 1)).isEqualTo(4);
        assertThat(shardMethod.invoke(null, 4, 1)).isEqualTo(4);
        assertThat(shardMethod.invoke(null, 2, 1)).isEqualTo(2);
        assertThat(shardMethod.invoke(null, 16, 16)).isEqualTo(16);

        // 验证 1C 自适应限速策略与多核策略隔离，以及 buildBlockCachePolicy 严格守容
        Method ratePolicyMethod = Main.class.getDeclaredMethod(
                "resolveAdaptiveCompactionPolicy", RuntimeProfile.class, int.class);
        ratePolicyMethod.setAccessible(true);
        io.tieringkv.storage.cold.AdaptiveCompactionRateLimiter.Policy p1c =
                (io.tieringkv.storage.cold.AdaptiveCompactionRateLimiter.Policy)
                        ratePolicyMethod.invoke(null, RuntimeProfile.STANDARD, 1);
        assertThat(p1c.minMbps()).isEqualTo(2.0);
        assertThat(p1c.maxMbps()).isEqualTo(64.0);
        assertThat(p1c.adjustIntervalMillis()).isEqualTo(200L);
        io.tieringkv.storage.cold.AdaptiveCompactionRateLimiter.Policy p4c =
                (io.tieringkv.storage.cold.AdaptiveCompactionRateLimiter.Policy)
                        ratePolicyMethod.invoke(null, RuntimeProfile.STANDARD, 4);
        assertThat(p4c).isEqualTo(RuntimeProfile.STANDARD.adaptiveRatePolicy());

        Method cachePolicyMethod = Main.class.getDeclaredMethod(
                "buildBlockCachePolicy", int.class, long.class, boolean.class);
        cachePolicyMethod.setAccessible(true);
        CachePolicy implicitPolicy = (CachePolicy) cachePolicyMethod.invoke(null, 2048, 64L << 20, false);
        assertThat(implicitPolicy.capacity()).isEqualTo(2048);
        assertThat(implicitPolicy.maxBytes()).isEqualTo(64L << 20);
        CachePolicy explicitCliPolicy = (CachePolicy) cachePolicyMethod.invoke(null, 2048, 64L << 20, true);
        assertThat(explicitCliPolicy.capacity()).isGreaterThanOrEqualTo(16_384);
        assertThat(explicitCliPolicy.maxBytes()).isEqualTo(64L << 20);
    }
}
