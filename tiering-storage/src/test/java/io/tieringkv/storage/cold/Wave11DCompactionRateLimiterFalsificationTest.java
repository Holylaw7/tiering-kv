package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.MigrationLog;
import io.tieringkv.storage.tiering.MigrationScheduler;
import io.tieringkv.storage.tiering.MigrationTask;
import io.tieringkv.storage.tiering.StorageMetrics;
import io.tieringkv.storage.tiering.TierWorkerPool;
import io.tieringkv.storage.tiering.TieringController;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 11D（ADR-0402）专项对抗证伪测试：
 * <ol>
 *   <li>多 MB 高熵不可压缩合并的令牌桶限速精度与 {@code compaction_throttled_ms_total} 指标；</li>
 *   <li>慢速限速合并期间 8 条虚拟线程前台冷读/写表/快照 Pin 零阻塞（红线 1）；</li>
 *   <li>Phase 2 期间并发 {@code clear()} / {@code clearToEpoch()} 准确放弃安装并零孤儿 {@code .sst} 残留（红线 1）；</li>
 *   <li>{@code close()} / {@code TieringController.close()} / {@code Thread.interrupt()} &lt; 200 ms 毫秒级唤醒清残表（红线 2）；</li>
 *   <li>默认 {@code 0} 零限速开销、5 级配置优先级、Fail-Closed 校验与 {@code DirectBufferPool.pooledBytes()}。</li>
 * </ol>
 */
class Wave11DCompactionRateLimiterFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void rateLimiterEnforcesTargetThroughputWithHighEntropyData() throws Exception {
        Path coldDir = tempDir.resolve("rate-accuracy");
        double targetMbps = 2.0;
        ColdStorageEngine.Config cfg = new ColdStorageEngine.Config(
                coldDir, 4096, 10.5, 16L << 20, 100,
                SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_LZ4, 8),
                targetMbps);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            writeRandomTables(cold, 4, 240, 2048, 101L);

            long t0 = System.nanoTime();
            SSTableMeta merged = cold.compactAll();
            long elapsedNanos = System.nanoTime() - t0;

            assertThat(merged).isNotNull();
            // 4 * 240 * 2 KiB ≈ 1.92 MiB 高熵随机数据，LZ4 不可压缩，确保真实输出 > 1.5 MiB
            assertThat(merged.fileSize()).isGreaterThan(1_500_000L);
            double elapsedSec = elapsedNanos / 1_000_000_000.0;
            double actualMbps = (merged.fileSize() / (1024.0 * 1024.0)) / elapsedSec;
            // 计入 64 KiB 初始令牌与 fsync，实际写入速率应紧密贴近 2.0 MB/s 上限
            assertThat(actualMbps)
                    .as("actual compaction rate %.2f MB/s (size=%d B, elapsed=%.3fs) should track target %.2f MB/s",
                            actualMbps, merged.fileSize(), elapsedSec, targetMbps)
                    .isBetween(targetMbps * 0.55, targetMbps * 1.25);
            assertThat(cold.compactionThrottledNanos())
                    .as("throttled nanos must be positive under 2 MB/s cap")
                    .isGreaterThan(250_000_000L);
            assertThat(cold.tablesSnapshot()).hasSize(1);
            assertThat(cold.get(keyBytes(0, 0))).isNotNull();
            assertThat(cold.get(keyBytes(3, 239))).isNotNull();
        }
    }

    @Test
    void foregroundVirtualThreadReadsAndWritesNeverBlockDuringThrottledCompaction() throws Exception {
        Path coldDir = tempDir.resolve("zero-block");
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(new CachePolicy(512), pool);
        // 0.8 MB/s 对 ~1.2 MiB 不可压缩数据约耗时 1.4s，足以在 Phase 2 期间做充分并发前台读/写/Pin 探针
        ColdStorageEngine.Config cfg = new ColdStorageEngine.Config(
                coldDir, 4096, 10.5, 16L << 20, 100,
                SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_LZ4, 8),
                0.8);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg, cache, new IOStatistics(), false)) {
            writeRandomTables(cold, 3, 200, 2048, 202L);
            // 预热少量热键到 BlockCache
            byte[] probeKey = keyBytes(0, 10);
            byte[] expectedProbe = cold.get(probeKey);
            assertThat(expectedProbe).isNotNull();

            ExecutorService compactExec = Executors.newSingleThreadExecutor();
            try {
                Future<SSTableMeta> compactFuture = compactExec.submit(cold::compactAll);
                waitUntilCompactingAndThrottled(cold, 3000L);

                // Phase 2 限速休眠进行中：8 条虚拟线程并发读冷层 + 快照 Pin + 并发写新表
                AtomicLong maxReadLatencyNanos = new AtomicLong();
                AtomicLong completedReads = new AtomicLong();
                AtomicReference<Throwable> readErr = new AtomicReference<>();
                CountDownLatch done = new CountDownLatch(8);
                for (int t = 0; t < 8; t++) {
                    final int tid = t;
                    Thread.ofVirtual().start(() -> {
                        try {
                            for (int i = 0; i < 80; i++) {
                                byte[] k = keyBytes(tid % 3, (i * 3) % 200);
                                long r0 = System.nanoTime();
                                byte[] val = cold.get(k);
                                long lat = System.nanoTime() - r0;
                                maxReadLatencyNanos.accumulateAndGet(lat, Math::max);
                                if (val == null || val.length != 2048) {
                                    throw new AssertionError("unexpected value during compaction");
                                }
                                completedReads.incrementAndGet();
                            }
                            try (ColdStorageEngine.ColdSnapshotPin pin = cold.acquireSnapshotPin()) {
                                assertThat(pin.pinnedTables()).isNotEmpty();
                            }
                        } catch (Throwable ex) {
                            readErr.compareAndSet(null, ex);
                        } finally {
                            done.countDown();
                        }
                    });
                }

                // 同时在 Phase 2 期间写入一张更新的新表，验证 Phase 3 原子安装保序不丢失新表
                byte[] concurrentKey = "zzz-concurrent-newer".getBytes(StandardCharsets.UTF_8);
                byte[] concurrentVal = "newer-value-wave11d".getBytes(StandardCharsets.UTF_8);
                cold.writeTable(List.of(KeyValueEntry.live(
                        concurrentKey, concurrentVal, System.currentTimeMillis(), StorageEngine.NO_TTL, 99999L)));

                assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(readErr.get()).isNull();
                assertThat(completedReads.get()).isEqualTo(640L);
                // 关键红线断言：前台冷读绝不被 1.4s 的 Compaction 阻塞（放宽至 250ms 兼容 CI 抖动，远小于 1.4s）
                assertThat(maxReadLatencyNanos.get() / 1_000_000L)
                        .as("foreground read must not stall behind 1.4s throttled compaction")
                        .isLessThan(250L);

                SSTableMeta merged = compactFuture.get(10, TimeUnit.SECONDS);
                assertThat(merged).isNotNull();
                // 应保留合并后的旧表 + Phase 2 期间写入的新表共 2 张表，全部数据完整可读
                assertThat(cold.tablesSnapshot()).hasSize(2);
                assertThat(cold.get(probeKey)).isEqualTo(expectedProbe);
                assertThat(cold.get(concurrentKey)).isEqualTo(concurrentVal);
                assertThat(cold.activePinCount()).isZero();
                assertThat(cold.retiredReaderCount()).isZero();
            } finally {
                compactExec.shutdownNow();
            }
        }
    }

    @Test
    void concurrentClearDuringPhase2DiscardsOutputAndLeavesZeroOrphanSstFiles() throws Exception {
        // 覆盖 clearToEpoch 与 plain clear 两种并发失效路径（红线 1）
        verifyClearInvalidatesInflightCompaction(tempDir.resolve("clear-epoch"), true);
        verifyClearInvalidatesInflightCompaction(tempDir.resolve("clear-plain"), false);
    }

    private void verifyClearInvalidatesInflightCompaction(Path coldDir, boolean useClearEpoch) throws Exception {
        ColdStorageEngine.Config cfg = new ColdStorageEngine.Config(
                coldDir, 4096, 10.5, 16L << 20, 100,
                SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_LZ4, 8),
                1.0);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            writeRandomTables(cold, 3, 180, 2048, 303L);
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<SSTableMeta> future = exec.submit(cold::compactAll);
                waitUntilCompactingAndThrottled(cold, 3000L);

                if (useClearEpoch) {
                    cold.clearToEpoch(77L);
                } else {
                    cold.clear();
                }

                // Compaction 完成 Phase 2 后进入 Phase 3 必须检测到失效、放弃安装并立刻物理删除新 .sst
                SSTableMeta result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isNull();
                assertThat(cold.tablesSnapshot()).isEmpty();
                assertThat(cold.get(keyBytes(0, 0))).isNull();
                assertThat(cold.activePinCount()).isZero();
                assertThat(cold.retiredReaderCount()).isZero();
                assertThat(countSstFiles(coldDir))
                        .as("Phase 3 must delete newly produced orphan .sst after concurrent clear")
                        .isZero();
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void closeInterruptAndTieringShutdownWakeThrottledCompactionWithin200ms() throws Exception {
        // 场景 A：直调 cold.close() 在 0.2 MB/s 超慢限速下 < 200ms 毫秒级退出并清理半成品 .sst
        Path dirA = tempDir.resolve("shutdown-cold-close");
        ColdStorageEngine.Config cfgA = new ColdStorageEngine.Config(
                dirA, 4096, 10.5, 16L << 20, 100,
                SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_LZ4, 8),
                0.2);
        ColdStorageEngine coldA = new ColdStorageEngine(cfgA);
        ExecutorService execA = Executors.newSingleThreadExecutor();
        try {
            writeRandomTables(coldA, 3, 200, 2048, 404L);
            long beforeFiles = countSstFiles(dirA);
            Future<SSTableMeta> f = execA.submit(coldA::compactAll);
            waitUntilCompactingAndThrottled(coldA, 3000L);

            long t0 = System.nanoTime();
            coldA.close();
            SSTableMeta res = f.get(1, TimeUnit.SECONDS);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertThat(res).isNull();
            assertThat(elapsedMs)
                    .as("cold.close() must wake 0.2 MB/s throttled compaction within 200ms")
                    .isLessThan(200L);
            assertThat(countSstFiles(dirA))
                    .as("partial .sst must be deleted upon cancellation")
                    .isEqualTo(beforeFiles);
        } finally {
            execA.shutdownNow();
        }

        // 场景 B：TieringController.close() 先停 compactionPool 并 cancel 限速器，整体优雅停机 < 200ms（红线 2）
        Path dirB = tempDir.resolve("shutdown-tiering");
        ColdStorageEngine.Config cfgB = new ColdStorageEngine.Config(
                dirB.resolve("cold"), 4096, 10.5, 16L << 20, 3,
                SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_LZ4, 8),
                0.2);
        MemoryManager mm = new MemoryManager(16L << 20);
        MemTable mem = MemTable.create(mm);
        try (WALManager wal = new WALManager(new WALConfig(
                dirB.resolve("wal"), 1L << 20, WALConfig.FsyncPolicy.NO));
             ColdStorageEngine coldB = new ColdStorageEngine(cfgB);
             TieringController tiering = new TieringController(
                     TieringController.Config.defaults(dirB.resolve("mig")), mm, mem, wal, coldB)) {
            assertThat(tiering.compactionPool()).isNotNull();
            assertThat(tiering.metrics().snapshot().compactionRateLimitMbps()).isEqualTo(0.2);
            // 第 3 张表达阈值自动通过 compactionPool 异步触发限速合并
            writeRandomTables(coldB, 3, 200, 2048, 505L);
            waitUntilCompactingAndThrottled(coldB, 3000L);
            assertThat(tiering.metrics().snapshot().compactionThrottledNanos()).isGreaterThan(0L);

            long t0 = System.nanoTime();
            tiering.close();
            coldB.close();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertThat(elapsedMs)
                    .as("TieringController.close() + cold.close() must finish within 200ms")
                    .isLessThan(200L);
            assertThat(countSstFiles(dirB.resolve("cold"))).isEqualTo(3L);
        }

        // 场景 C：直接 interrupt 合并线程 < 200ms 退出，旧表数据 100% 完好
        Path dirC = tempDir.resolve("shutdown-interrupt");
        ColdStorageEngine.Config cfgC = new ColdStorageEngine.Config(
                dirC, 4096, 10.5, 16L << 20, 100,
                SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_LZ4, 8),
                0.2);
        try (ColdStorageEngine coldC = new ColdStorageEngine(cfgC)) {
            writeRandomTables(coldC, 3, 200, 2048, 606L);
            AtomicReference<SSTableMeta> outRef = new AtomicReference<>(
                    new SSTableMeta(0, "sentinel", 0, 0, new byte[0], new byte[0]));
            AtomicBoolean failed = new AtomicBoolean(false);
            Thread t = new Thread(() -> {
                try {
                    outRef.set(coldC.compactAll());
                } catch (Throwable ex) {
                    failed.set(true);
                }
            }, "compact-interrupt-test");
            t.start();
            waitUntilCompactingAndThrottled(coldC, 3000L);

            long t0 = System.nanoTime();
            t.interrupt();
            t.join(1000L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertThat(t.isAlive()).isFalse();
            assertThat(failed.get()).isFalse();
            assertThat(outRef.get()).isNull();
            assertThat(elapsedMs).isLessThan(200L);
            assertThat(countSstFiles(dirC)).isEqualTo(3L);
            assertThat(coldC.get(keyBytes(0, 0))).isNotNull();
        }
    }

    @Test
    void zeroRateLimitHasZeroThrottlingOverheadAndConfigPrecedenceIsFailClosed() throws Exception {
        // 1) 默认 0 MB/s 零限速包装与零休眠耗时
        assertThat(CompactionRateLimiter.ofMbps(0.0, null)).isNull();
        Path dir0 = tempDir.resolve("zero-limit");
        try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(dir0))) {
            assertThat(cold.compactionRateLimitMbps()).isEqualTo(0.0);
            writeRandomTables(cold, 3, 100, 1024, 707L);
            SSTableMeta out = cold.compactAll();
            assertThat(out).isNotNull();
            assertThat(cold.compactionThrottledNanos()).isZero();
        }

        // 2) 5 级配置覆写优先级：CLI > JVM -D > ENV > YAML > 默认 0
        Map<String, String> props = Map.of(CompactionRateLimitOptions.SYSPROP_COMPACTION_RATE_LIMIT_MBPS, "15");
        Map<String, String> envs = Map.of(CompactionRateLimitOptions.ENV_COMPACTION_RATE_LIMIT_MBPS, "25");
        assertThat(CompactionRateLimitOptions.resolveMbps("10", 30.0, props::get, envs::get)).isEqualTo(10.0);
        assertThat(CompactionRateLimitOptions.resolveMbps(null, 30.0, props::get, envs::get)).isEqualTo(15.0);
        assertThat(CompactionRateLimitOptions.resolveMbps(null, 30.0, k -> null, envs::get)).isEqualTo(25.0);
        assertThat(CompactionRateLimitOptions.resolveMbps(null, 30.0, k -> null, k -> null)).isEqualTo(30.0);
        assertThat(CompactionRateLimitOptions.resolveMbps(null, null, k -> null, k -> null)).isEqualTo(0.0);

        // 3) 非法值严格 Fail-Closed
        assertThatThrownBy(() -> CompactionRateLimitOptions.parseMbps("-1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompactionRateLimitOptions.parseMbps("NaN"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompactionRateLimitOptions.parseMbps("Infinity"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompactionRateLimitOptions.parseMbps("not-a-number"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompactionRateLimitOptions.parseMbps("   "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompactionRateLimitOptions.validateMbps(CompactionRateLimitOptions.MAX_RATE_LIMIT_MBPS + 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompactionRateLimiter(0L))
                .isInstanceOf(IllegalArgumentException.class);

        // 4) DirectBufferPool / MemoryPool pooledBytes() 非负精确观测
        MemoryPool pool = new MemoryPool();
        assertThat(pool.pooledBytes()).isZero();
        ByteBuffer b1 = pool.allocateRaw(4096);
        ByteBuffer b2 = pool.allocateRaw(8192);
        assertThat(pool.pooledBytes()).isZero();
        pool.release(b1);
        pool.release(b2);
        assertThat(pool.pooledBytes()).isEqualTo(4096L + 8192L);
        ByteBuffer reused = pool.allocateRaw(4096);
        assertThat(pool.pooledBytes()).isEqualTo(8192L);
        pool.release(reused);
        assertThat(pool.pooledBytes()).isEqualTo(4096L + 8192L);
    }

    @Test
    void writeTableFlushesOlderPendingTombstoneFirstPreventingTimeTravelDataLoss() throws Exception {
        Path coldDir = tempDir.resolve("pending-order-fix");
        try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            byte[] k = "soak:k:0001075".getBytes(StandardCharsets.UTF_8);
            byte[] v1 = "seq-1".getBytes(StandardCharsets.UTF_8);
            byte[] v4 = "seq-4".getBytes(StandardCharsets.UTF_8);
            long now = System.currentTimeMillis();

            // 1) 旧值落冷表
            cold.writeTable(List.of(KeyValueEntry.live(k, v1, now, StorageEngine.NO_TTL, 1L)));
            assertThat(cold.get(k)).isEqualTo(v1);

            // 2) DEL 写入冷层 pending 墓碑
            cold.delete(k);
            assertThat(cold.get(k)).isNull();
            assertThat(cold.pendingCount()).isEqualTo(1);

            // 3) 键重新 SET 后经 writeTable 落盘，随后 flushPending：旧 pending 墓碑绝不得反过来遮蔽/抹除 v4
            cold.writeTable(List.of(KeyValueEntry.live(k, v4, now + 10, StorageEngine.NO_TTL, 4L)));
            assertThat(cold.pendingCount()).isZero();
            assertThat(cold.get(k)).isEqualTo(v4);

            cold.flushPending();
            assertThat(cold.get(k)).isEqualTo(v4);

            cold.compactAll();
            assertThat(cold.get(k)).isEqualTo(v4);
        }
    }

    @Test
    void concurrentFlushAndMigrationNeverEraseLiveKeyOrRegressVersion() throws Exception {
        Path dir = tempDir.resolve("demotion-lock-race");
        MemoryManager mm = new MemoryManager(16L << 20);
        MemTable mem = MemTable.create(mm);
        try (WALManager wal = new WALManager(new WALConfig(
                dir.resolve("wal"), 1L << 20, WALConfig.FsyncPolicy.NO));
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(dir.resolve("cold")));
             TierWorkerPool migPool = new TierWorkerPool(2, "test-mig");
             MigrationScheduler mig = new MigrationScheduler(
                     migPool, new MigrationLog(dir.resolve("mig")), cold, wal, mem, new StorageMetrics(), 3, 0L)) {
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            int keyCount = 120;
            for (int i = 0; i < keyCount; i++) {
                tiered.put(keyBytes(0, i), ("v1-" + i).getBytes(StandardCharsets.UTF_8));
            }
            // 并发触发 FlushManager.flush() 与双 worker MigrationScheduler 对同一批键降级
            for (int i = 0; i < keyCount; i++) {
                KeyValueEntry e = mem.getEntry(keyBytes(0, i));
                if (e != null) {
                    mig.submit(MigrationTask.pending(e, "memory", "cold"));
                }
            }
            FlushManager.flush(mem, wal, cold);
            assertThat(migPool.awaitIdle(5000L)).isTrue();

            for (int i = 0; i < keyCount; i++) {
                assertThat(tiered.get(keyBytes(0, i)))
                        .as("live key %d must never be erased by concurrent Flush + Migration", i)
                        .isEqualTo(("v1-" + i).getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static void writeRandomTables(
            ColdStorageEngine cold, int tableCount, int keysPerTable, int valBytes, long seed) throws IOException {
        SplittableRandom rng = new SplittableRandom(seed);
        long now = System.currentTimeMillis();
        long ver = 1L;
        for (int t = 0; t < tableCount; t++) {
            List<KeyValueEntry> batch = new ArrayList<>(keysPerTable);
            for (int i = 0; i < keysPerTable; i++) {
                byte[] val = new byte[valBytes];
                rng.nextBytes(val);
                batch.add(KeyValueEntry.live(keyBytes(t, i), val, now, StorageEngine.NO_TTL, ver++));
            }
            cold.writeTable(batch);
        }
    }

    private static byte[] keyBytes(int table, int idx) {
        return String.format("t%02d:k%05d", table, idx).getBytes(StandardCharsets.UTF_8);
    }

    private static void waitUntilCompactingAndThrottled(ColdStorageEngine cold, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cold.isCompacting() && cold.compactionThrottledNanos() > 0L) {
                return;
            }
            Thread.sleep(5L);
        }
        assertThat(cold.isCompacting())
                .as("compaction did not enter throttled Phase 2 within %d ms", timeoutMs)
                .isTrue();
    }

    private static long countSstFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return 0L;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".sst")).count();
        }
    }
}
