package io.tieringkv.storage.cold;

import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.storage.wal.WalFsyncLatencyWindow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Stage 3（ADR-0405）早期 L0 Compaction、墓碑占比回收、滑窗 WAL fsync P99 与自适应限速器证伪套件。
 */
class Stage3AdaptiveCompactionFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void ninetyPercentDeleteOnSingleLargeTableReclaimsDiskSpaceAutomatically() throws Exception {
        Path coldDir = tempDir.resolve("tombstone-reclaim-90pct");
        // 复刻 Report 10：5,000 × 2 KiB (~10 MiB) 高熵不可压缩数据合并成单表（sst=1），随后删 90%
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withCompactionThreshold(8)
                .withTombstoneCompaction(0.25, 1_000L)
                .withCompactionRateMode(CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE);
        ExecutorService compactPool = Executors.newSingleThreadExecutor();
        Map<String, byte[]> surviving = new HashMap<>();
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            cold.setCompactionTrigger(() -> compactPool.execute(cold::compactIfNeeded));
            SplittableRandom rng = new SplittableRandom(10_090L);
            long now = System.currentTimeMillis();
            List<KeyValueEntry> all = new ArrayList<>(5_000);
            for (int i = 0; i < 5_000; i++) {
                byte[] k = String.format("r10:k%05d", i).getBytes(StandardCharsets.UTF_8);
                byte[] v = new byte[2048];
                rng.nextBytes(v);
                all.add(KeyValueEntry.live(k, v, now, StorageEngine.NO_TTL, i + 1L));
                if (i >= 4_500) {
                    surviving.put(new String(k, StandardCharsets.UTF_8), v);
                }
            }
            cold.writeTable(all);
            assertThat(cold.tablesSnapshot()).hasSize(1);
            long beforeBytes = cold.totalDiskBytes();
            assertThat(beforeBytes).isGreaterThan(9_000_000L);

            // 删除前 4,500 条（90%），无需再写入 7 张新表即应自动触发单表墓碑回收
            for (int i = 0; i < 4_500; i++) {
                cold.delete(String.format("r10:k%05d", i).getBytes(StandardCharsets.UTF_8));
            }

            long deadline = System.currentTimeMillis() + 10_000L;
            while (System.currentTimeMillis() < deadline) {
                if (!cold.isCompacting() && cold.totalDiskBytes() < 2_500_000L && cold.pendingCount() == 0) {
                    break;
                }
                Thread.sleep(25L);
            }
            assertThat(cold.totalDiskBytes())
                    .as("90%% delete must reclaim single 10 MiB table down to < 2.5 MiB (before=%d, after=%d)",
                            beforeBytes, cold.totalDiskBytes())
                    .isLessThan(2_500_000L);
            assertThat(cold.tablesSnapshot()).hasSize(1);

            // 全部 500 活键完好，4,500 已删键绝不复活
            for (int i = 0; i < 4_500; i++) {
                assertThat(cold.get(String.format("r10:k%05d", i).getBytes(StandardCharsets.UTF_8))).isNull();
            }
            for (Map.Entry<String, byte[]> e : surviving.entrySet()) {
                assertThat(cold.get(e.getKey().getBytes(StandardCharsets.UTF_8))).isEqualTo(e.getValue());
            }
        } finally {
            compactPool.shutdownNow();
        }

        // 重启后再次核验零复活、零丢数
        try (ColdStorageEngine reopened = new ColdStorageEngine(cfg)) {
            assertThat(reopened.totalDiskBytes()).isLessThan(2_500_000L);
            for (int i = 0; i < 4_500; i += 25) {
                assertThat(reopened.get(String.format("r10:k%05d", i).getBytes(StandardCharsets.UTF_8))).isNull();
            }
            for (Map.Entry<String, byte[]> e : surviving.entrySet()) {
                assertThat(reopened.get(e.getKey().getBytes(StandardCharsets.UTF_8))).isEqualTo(e.getValue());
            }
        }
    }

    @Test
    void earlyL0CompactionTriggersAtDefaultThresholdFour() throws Exception {
        Path coldDir = tempDir.resolve("early-l0-4");
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir);
        assertThat(cfg.compactionThreshold()).isEqualTo(4);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            cold.setCompactionTrigger(() -> pool.execute(cold::compactIfNeeded));
            long now = System.currentTimeMillis();
            for (int t = 0; t < 4; t++) {
                List<KeyValueEntry> batch = new ArrayList<>(50);
                for (int i = 0; i < 50; i++) {
                    batch.add(KeyValueEntry.live(
                            ("early:" + t + ":" + i).getBytes(StandardCharsets.UTF_8),
                            ("val-" + t + "-" + i).getBytes(StandardCharsets.UTF_8),
                            now, StorageEngine.NO_TTL, t * 100L + i + 1L));
                }
                cold.writeTable(batch);
            }
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline && cold.tablesSnapshot().size() >= 4) {
                Thread.sleep(20L);
            }
            assertThat(cold.tablesSnapshot().size())
                    .as("4th SSTable must trigger early L0 compaction under default threshold=4")
                    .isLessThan(4);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void walFsyncLatencyWindowTracksSlidingP99AndExpiresOldSamples() throws Exception {
        WalFsyncLatencyWindow window = new WalFsyncLatencyWindow();
        long base = 10_000_000_000L;
        assertThat(window.p99Nanos(5_000_000_000L, base)).isZero();

        // 写入 98 个 1ms 样本与 2 个 42ms 尖刺（100 样本的最近秩 P99 落在索引 98，即 42ms）
        for (int i = 0; i < 98; i++) {
            window.recordAt(base + i * 1_000_000L, 1_000_000L);
        }
        window.recordAt(base + 98_000_000L, 42_000_000L);
        window.recordAt(base + 100_000_000L, 42_000_000L);
        assertThat(window.p99Nanos(5_000_000_000L, base + 200_000_000L)).isEqualTo(42_000_000L);

        // 推进 6 秒后旧 42ms 尖刺过期，新增 2ms 样本成为新 P99
        long later = base + 6_000_000_000L;
        window.recordAt(later, 2_000_000L);
        assertThat(window.p99Nanos(5_000_000_000L, later + 1_000_000L)).isEqualTo(2_000_000L);

        // 真实 WALManager ALWAYS fsync 写入验证 recentFsyncP99Nanos() > 0
        try (WALManager wal = new WALManager(new WALConfig(
                tempDir.resolve("wal-p99"), 1L << 20, WALConfig.FsyncPolicy.ALWAYS, 2))) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, MemTable.create());
            walStorage.put("k1".getBytes(StandardCharsets.UTF_8), "v1".getBytes(StandardCharsets.UTF_8));
            assertThat(wal.totalFsyncCount()).isGreaterThan(0L);
            assertThat(wal.recentFsyncP99Nanos()).isGreaterThan(0L);
        }
    }

    @Test
    void adaptiveRateLimiterAimdRampHysteresisWalFsyncBrakeAndLockFree64VirtualThreads() throws Exception {
        AtomicInteger sstCount = new AtomicInteger(4);
        AtomicLong walP99Nanos = new AtomicLong(2_000_000L); // 2ms 健康盘
        AdaptiveCompactionRateLimiter.Policy policy = AdaptiveCompactionRateLimiter.Policy.defaults();
        AdaptiveCompactionRateLimiter limiter = new AdaptiveCompactionRateLimiter(
                policy, sstCount::get, walP99Nanos::get, null);

        // 1) sst=4 (> LOW=3): 每次 +4 MB/s 温和爬坡 (20 -> 24)
        assertThat(limiter.evaluateNow()).isEqualTo(24.0);
        // sst=6 (>= HIGH=6): 每次 +8 MB/s (24 -> 32)
        sstCount.set(6);
        assertThat(limiter.evaluateNow()).isEqualTo(32.0);
        // sst=10 (>= CRITICAL=10): 应急爬坡 max(cur*1.5, cur+16) -> 48 -> 72 -> 108 -> 128(封顶)
        sstCount.set(10);
        assertThat(limiter.evaluateNow()).isEqualTo(48.0);
        assertThat(limiter.evaluateNow()).isEqualTo(72.0);
        assertThat(limiter.evaluateNow()).isEqualTo(108.0);
        assertThat(limiter.evaluateNow()).isEqualTo(128.0);
        assertThat(limiter.evaluateNow()).isEqualTo(128.0);
        assertThat(limiter.brakeCount()).isZero();

        // 2) 迟滞防震荡：水位从 10 降到 4（仍 > LOW=3）绝不骤降，保持高位继续消化；降至 3（<= LOW）才 ×0.90 缓降
        sstCount.set(4);
        assertThat(limiter.evaluateNow()).isEqualTo(128.0);
        sstCount.set(3);
        double decayed = limiter.evaluateNow();
        assertThat(decayed).isCloseTo(128.0 * 0.90, org.assertj.core.data.Offset.offset(0.01));

        // 3) 前台 WAL fsync P99 主动刹车：35ms 触发 ×0.75 温和刹车，60ms 触发 ×0.50 强刹车直至 minMbps(8.0)
        sstCount.set(10); // 即使冷表积压临界，前台写延迟优先级仍压过后台合并
        walP99Nanos.set(35_000_000L);
        double afterSoftBrake = limiter.evaluateNow();
        assertThat(afterSoftBrake).isCloseTo(decayed * 0.75, org.assertj.core.data.Offset.offset(0.01));
        assertThat(limiter.brakeCount()).isEqualTo(1L);

        walP99Nanos.set(60_000_000L);
        double afterHardBrake = limiter.evaluateNow();
        assertThat(afterHardBrake).isCloseTo(afterSoftBrake * 0.50, org.assertj.core.data.Offset.offset(0.01));
        assertThat(limiter.brakeCount()).isEqualTo(2L);
        for (int i = 0; i < 10; i++) {
            limiter.evaluateNow();
        }
        assertThat(limiter.currentRateMbps()).isEqualTo(policy.minMbps());

        // 4) Policy 非法参数 Fail-Closed
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(5, 4, 10, 8, 20, 128, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(3, 6, 10, 30, 20, 128, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);

        // 5) 64 虚拟线程并发无锁 GCRA acquire + cancel 毫秒级安全退出
        AdaptiveCompactionRateLimiter slowLimiter = new AdaptiveCompactionRateLimiter(
                new AdaptiveCompactionRateLimiter.Policy(3, 6, 10, 0.2, 0.2, 1.0, 25.0, 500L),
                () -> 1, () -> 0L, null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(64);
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        for (int i = 0; i < 64; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    entered.countDown();
                    slowLimiter.acquire(64 * 1024);
                } catch (CompactionCancelledException expected) {
                    // expected on cancel
                } catch (Throwable ex) {
                    unexpected.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            });
        }
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(30L);
        long t0 = System.nanoTime();
        slowLimiter.cancel();
        assertThat(done.await(1, TimeUnit.SECONDS)).isTrue();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertThat(elapsedMs).isLessThan(200L);
        assertThat(unexpected.get()).isNull();
    }

    @Test
    void sizeTieredPartialCompactionSkipsLargerBaseTableAndPreservesTombstonesAgainstResurrection() throws Exception {
        Path dir = tempDir.resolve("stcs-tombstone-safe");
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(dir)
                .withCompactionThreshold(4)
                .withTombstoneCompaction(0.80, 10_000L) // 高阈值确保走常规 Size-Tiered 部分合并而非墓碑全合并
                .withCompactionRateMode(CompactionRateLimitOptions.CompactionRateMode.OFF);

        long baseTableId;
        long now = System.currentTimeMillis();
        byte[] payload = new byte[512];
        java.util.Arrays.fill(payload, (byte) 'B');
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            // 暂挂自动触发，写满 1 张 L1 大底表 + 4 张 L0 小表后再显式调用 compactIfNeeded()
            cold.setCompactionTrigger(() -> { });
            // 1) 写入 1 张较大的 L1 底表（400 键 × 512B）
            List<KeyValueEntry> baseEntries = new ArrayList<>(400);
            for (int i = 0; i < 400; i++) {
                baseEntries.add(KeyValueEntry.live(
                        String.format("stcs:%04d", i).getBytes(StandardCharsets.UTF_8),
                        payload, now, StorageEngine.NO_TTL, i + 1L));
            }
            SSTableMeta baseMeta = cold.writeTable(baseEntries);
            baseTableId = baseMeta.id();

            // 2) 连续写入 4 张小 L0 表（每张约 10 KiB），并在新表中写入 stcs:0000..0019 的墓碑
            for (int t = 0; t < 4; t++) {
                List<KeyValueEntry> small = new ArrayList<>(25);
                for (int j = 0; j < 20; j++) {
                    byte[] k = String.format("l0:%d:%03d", t, j).getBytes(StandardCharsets.UTF_8);
                    small.add(KeyValueEntry.live(k, new byte[128], now, StorageEngine.NO_TTL, 1000L + t * 100L + j));
                }
                for (int d = 0; d < 5; d++) {
                    int idx = t * 5 + d;
                    byte[] dk = String.format("stcs:%04d", idx).getBytes(StandardCharsets.UTF_8);
                    small.add(KeyValueEntry.tombstone(dk, now + 10L, 5000L + idx));
                }
                cold.writeTable(small);
            }
            assertThat(cold.tablesSnapshot()).hasSize(5);

            // 触发 IF_NEEDED：应仅合并 4 张小 L0 表（dropTombstones=false），保留大底表原封不动
            boolean merged = cold.compactIfNeeded();
            assertThat(merged).isTrue();
            List<SSTableMeta> after = cold.tablesSnapshot();
            assertThat(after).hasSize(2);
            assertThat(after.get(0).id())
                    .as("large L1 base table must not be rewritten during L0 size-tiered minor compaction")
                    .isEqualTo(baseTableId);

            // 严禁旧值复活：stcs:0000..0019 必须仍为 null，其余存活键完整可读
            for (int d = 0; d < 20; d++) {
                byte[] dk = String.format("stcs:%04d", d).getBytes(StandardCharsets.UTF_8);
                assertThat(cold.get(dk)).as("deleted key stcs:%04d must not resurrect", d).isNull();
            }
            for (int alive = 20; alive < 40; alive++) {
                byte[] ak = String.format("stcs:%04d", alive).getBytes(StandardCharsets.UTF_8);
                assertThat(cold.get(ak)).isEqualTo(payload);
            }
        }

        // 重启后再验证无复活、数据完整
        try (ColdStorageEngine reopened = new ColdStorageEngine(cfg)) {
            assertThat(reopened.tablesSnapshot()).hasSize(2);
            for (int d = 0; d < 20; d++) {
                byte[] dk = String.format("stcs:%04d", d).getBytes(StandardCharsets.UTF_8);
                assertThat(reopened.get(dk)).isNull();
            }
            assertThat(reopened.get("stcs:0025".getBytes(StandardCharsets.UTF_8))).isEqualTo(payload);
        }
    }

    @Test
    void adaptiveRateLimiterYieldsOnForegroundReadBusyAndOverridesAtCriticalWatermark() {
        AtomicInteger sstCount = new AtomicInteger(6);
        AtomicLong fsyncP99Nanos = new AtomicLong(1_000_000L);
        java.util.concurrent.atomic.AtomicBoolean readBusy = new java.util.concurrent.atomic.AtomicBoolean(true);

        AdaptiveCompactionRateLimiter.Policy policy = new AdaptiveCompactionRateLimiter.Policy(
                3, 6, 10, 2.0, 24.0, 48.0, 25.0, 200L);
        AdaptiveCompactionRateLimiter limiter = new AdaptiveCompactionRateLimiter(
                policy, sstCount::get, fsyncP99Nanos::get, null);
        limiter.setForegroundReadBusySupplier(readBusy::get);

        // 1) 前台冷读繁忙且未触及 critical 水位 -> 立即退让至 minMbps (2.0 MB/s)
        assertThat(limiter.evaluateNow()).isEqualTo(2.0);
        // 2) 触及 critical 水位（>= 10）-> 强制覆盖读避让并快速爬坡清理积压
        sstCount.set(10);
        assertThat(limiter.evaluateNow()).isGreaterThan(10.0);
        // 3) 水位回落且前台冷读空闲 -> 恢复常规 AIMD 爬坡
        sstCount.set(6);
        readBusy.set(false);
        double beforeIdle = limiter.currentRateMbps();
        assertThat(limiter.evaluateNow()).isGreaterThan(beforeIdle);
    }
}
