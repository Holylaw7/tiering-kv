package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PR #15（D1-A 缩锁手术）专项并发证伪测试：
 * <ol>
 *   <li>双代 {@code pending + flushingPending} 刷盘 Phase 2 期间：并发读零 false miss、零旧墓碑复活、零阻塞；
 *       并发新写/删优胜保留不被 Phase 3 旧表反覆盖；{@code iterator()} 与 {@code acquireSnapshotPin()} 严格保序去重；</li>
 *   <li>{@code flushPending} Phase 2 发生 {@code Manifest.write} 失败且期间存在并发覆写/删除时：无损回滚合并，
 *       精确同步复原 {@code pendingCount()}、{@code pendingByteSize()} 与 {@code trackedTombstoneCount()}，零孤儿 {@code .sst}；</li>
 *   <li>{@code writeTable} 锁外写盘期间不阻塞并发前台读写，且保序不丢失较早 pending 墓碑与期间新写入；</li>
 *   <li>{@code V-1} 纵深防御：{@code ColdStorageEngine.tryReadCachedLiveValue()} 与 {@code BlockCache.tryQueryReadOnly()}
 *       遇写锁立即非阻塞返回 {@link ColdStorageEngine#NEEDS_ASYNC_IO}；</li>
 *   <li>墓碑触发前置刷盘移出 Phase 1 {@code L4.W} 及多路径并发交错（put/writeTable/flushPending/compaction/get/iterator/snapshotPin）零死锁。</li>
 * </ol>
 */
@Timeout(30)
class ColdFlushLockScopeFalsificationTest {

    private static final Object NOT_FOUND = new Object();

    @Test
    void readYourOwnWritesAndZeroFalseMissDuringPausedFlushPending(@TempDir Path dir) throws Exception {
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(dir)
                .withPendingThresholdBytes(16L << 20)
                .withCompactionThreshold(16);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            long now = System.currentTimeMillis();
            // 1) 写入基础 SSTable #1
            cold.writeTable(List.of(
                    live("k1", "old1", now, 1L),
                    live("k2", "old2", now, 2L),
                    live("k3", "old3", now, 3L),
                    live("k4", "old4", now, 4L)));

            // 2) 暂存 4 条待刷条目至 pending（含覆盖、墓碑、新键）
            cold.put(live("k1", "v1-batch", now + 1, 11L));
            cold.put(tomb("k2", now + 1, 12L));
            cold.put(live("k3", "v3-batch", now + 1, 13L));
            cold.put(live("k5", "v5-batch", now + 1, 15L));
            long batchPendingBytes = cold.pendingByteSize();
            assertThat(cold.pendingCount()).isEqualTo(4);
            assertThat(cold.trackedTombstoneCount()).isEqualTo(1L);

            CountDownLatch enteredPhase2 = new CountDownLatch(1);
            CountDownLatch releasePhase2 = new CountDownLatch(1);
            cold.setBeforeFlushManifestHookForTest(() -> {
                enteredPhase2.countDown();
                awaitQuietly(releasePhase2);
            });

            ExecutorService flushExec = Executors.newSingleThreadExecutor();
            try {
                Future<?> flushFuture = flushExec.submit(cold::flushPending);
                assertThat(enteredPhase2.await(5, TimeUnit.SECONDS))
                        .as("flushPending must reach Phase 2 with L4 unlocked")
                        .isTrue();

                // 3) Phase 2 停顿期间（flushingPending != null，L4 已释放）：前台读绝不阻塞且零 false miss / 零旧值复活
                long readStartNanos = System.nanoTime();
                assertThat(cold.get(b("k1"))).isEqualTo(b("v1-batch"));
                assertThat(cold.get(b("k2"))).isNull();
                assertThat(cold.get(b("k3"))).isEqualTo(b("v3-batch"));
                assertThat(cold.get(b("k4"))).isEqualTo(b("old4"));
                assertThat(cold.get(b("k5"))).isEqualTo(b("v5-batch"));
                assertThat(cold.entry(b("k5"))).isNotNull();
                assertThat(cold.tryReadCachedLiveValue(b("k5"), v -> v, (src, off, len) -> copy(src, off, len), NOT_FOUND))
                        .isEqualTo(b("v5-batch"));
                long readElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readStartNanos);
                assertThat(readElapsedMs).as("reads during Phase 2 must not block").isLessThan(200L);

                assertThat(cold.hasColdData()).isTrue();
                assertThat(cold.pendingCount()).isEqualTo(4);
                assertThat(cold.pendingByteSize()).isEqualTo(batchPendingBytes);
                assertThat(cold.trackedTombstoneCount()).isEqualTo(1L);

                // 4) Phase 2 停顿期间并发写入新版本（覆盖 live、覆盖 tomb、新删 live、新增键）
                cold.put(live("k1", "v1-newer", now + 2, 21L));
                cold.put(live("k2", "v2-resurrected", now + 2, 22L));
                cold.put(tomb("k3", now + 2, 23L));
                cold.put(live("k6", "v6-concurrent", now + 2, 26L));

                // 立即验证 Read-Your-Own-Writes（pending 严格优先于 flushingPending）
                assertThat(cold.get(b("k1"))).isEqualTo(b("v1-newer"));
                assertThat(cold.get(b("k2"))).isEqualTo(b("v2-resurrected"));
                assertThat(cold.get(b("k3"))).isNull();
                assertThat(cold.get(b("k4"))).isEqualTo(b("old4"));
                assertThat(cold.get(b("k5"))).isEqualTo(b("v5-batch"));
                assertThat(cold.get(b("k6"))).isEqualTo(b("v6-concurrent"));
                assertThat(cold.pendingCount()).isEqualTo(8);
                assertThat(cold.trackedTombstoneCount()).isEqualTo(2L);

                // 验证 iterator() 三级合并（pending -> flushingPending -> tables）无重键、最新胜出
                Map<String, String> iterSnapshot = drainIterator(cold);
                assertThat(iterSnapshot).containsExactly(
                        Map.entry("k1", "v1-newer"),
                        Map.entry("k2", "v2-resurrected"),
                        Map.entry("k4", "old4"),
                        Map.entry("k5", "v5-batch"),
                        Map.entry("k6", "v6-concurrent"));

                // 验证 acquireSnapshotPin() 合并去重且严格升序（5 个唯一键，绝非 8 条重复键）
                try (ColdStorageEngine.ColdSnapshotPin pin = cold.acquireSnapshotPin()) {
                    List<KeyValueEntry> snapped = pin.pendingSnapshot();
                    assertThat(snapped).hasSize(5);
                    assertThat(snapped).extracting(e -> s(e.key()))
                            .containsExactly("k1", "k2", "k3", "k5", "k6");
                    assertThat(snapped.get(0).value()).isEqualTo(b("v1-newer"));
                    assertThat(snapped.get(1).value()).isEqualTo(b("v2-resurrected"));
                    assertThat(snapped.get(2).deleted()).isTrue();
                    assertThat(snapped.get(3).value()).isEqualTo(b("v5-batch"));
                    assertThat(snapped.get(4).value()).isEqualTo(b("v6-concurrent"));
                }

                // 5) 放行 Phase 2 -> Phase 3 提交新表并清 flushingPending：期间新写入绝不被旧表反覆盖
                releasePhase2.countDown();
                flushFuture.get(5, TimeUnit.SECONDS);
                cold.setBeforeFlushManifestHookForTest(null);

                assertThat(cold.tablesSnapshot()).hasSize(2);
                assertThat(cold.pendingCount()).isEqualTo(4);
                assertThat(cold.trackedTombstoneCount()).isEqualTo(2L); // table #2 中 k2 tomb + pending 中 k3 tomb
                assertThat(cold.get(b("k1"))).isEqualTo(b("v1-newer"));
                assertThat(cold.get(b("k2"))).isEqualTo(b("v2-resurrected"));
                assertThat(cold.get(b("k3"))).isNull();
                assertThat(cold.get(b("k4"))).isEqualTo(b("old4"));
                assertThat(cold.get(b("k5"))).isEqualTo(b("v5-batch"));
                assertThat(cold.get(b("k6"))).isEqualTo(b("v6-concurrent"));
            } finally {
                releasePhase2.countDown();
                flushExec.shutdownNow();
            }
            // 将期间新写入也刷盘并重启校验持久化一致
            cold.flushPending();
            assertThat(cold.pendingCount()).isZero();
            assertThat(cold.pendingByteSize()).isZero();
        }

        try (ColdStorageEngine reopened = new ColdStorageEngine(cfg)) {
            assertThat(reopened.get(b("k1"))).isEqualTo(b("v1-newer"));
            assertThat(reopened.get(b("k2"))).isEqualTo(b("v2-resurrected"));
            assertThat(reopened.get(b("k3"))).isNull();
            assertThat(reopened.get(b("k4"))).isEqualTo(b("old4"));
            assertThat(reopened.get(b("k5"))).isEqualTo(b("v5-batch"));
            assertThat(reopened.get(b("k6"))).isEqualTo(b("v6-concurrent"));
        }
    }

    @Test
    void manifestFailureDuringConcurrentWritesRollsBackExactPendingBytesAndTombstones(@TempDir Path dir) throws Exception {
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(dir)
                .withPendingThresholdBytes(16L << 20)
                .withCompactionThreshold(16);
        ColdStorageEngine cold = new ColdStorageEngine(cfg);
        boolean manifestInjected = false;
        ExecutorService flushExec = Executors.newSingleThreadExecutor();
        CountDownLatch enteredPhase2 = new CountDownLatch(1);
        CountDownLatch releasePhase2 = new CountDownLatch(1);
        try {
            long now = System.currentTimeMillis();
            KeyValueEntry k1Old = live("k1", "short", now, 1L);
            KeyValueEntry k2Old = tomb("k2", now, 2L);
            KeyValueEntry k3Old = live("k3", "will-be-deleted", now, 3L);
            KeyValueEntry k4Old = tomb("k4", now, 4L);
            cold.put(k1Old);
            cold.put(k2Old);
            cold.put(k3Old);
            cold.put(k4Old);

            cold.setBeforeFlushManifestHookForTest(() -> {
                enteredPhase2.countDown();
                awaitQuietly(releasePhase2);
            });

            Future<?> flushFuture = flushExec.submit(cold::flushPending);
            assertThat(enteredPhase2.await(5, TimeUnit.SECONDS)).isTrue();

            // Phase 2 期间并发修改：覆盖 live、live 覆盖 tomb、tomb 覆盖 live、新增 live 与 tomb
            KeyValueEntry k1New = live("k1", "much-longer-concurrent-value-v2", now + 5, 11L);
            KeyValueEntry k2New = live("k2", "resurrected-over-tomb", now + 5, 12L);
            KeyValueEntry k3New = tomb("k3", now + 5, 13L);
            KeyValueEntry k5New = live("k5", "brand-new", now + 5, 15L);
            KeyValueEntry k6New = tomb("k6", now + 5, 16L);
            cold.put(k1New);
            cold.put(k2New);
            cold.put(k3New);
            cold.put(k5New);
            cold.put(k6New);

            // 注入 Manifest 落盘故障，随后放行 Phase 2 触发失败回滚
            injectManifestFailure(dir);
            manifestInjected = true;
            releasePhase2.countDown();

            assertThatThrownBy(() -> flushFuture.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ColdCorruptionException.class);
            cold.setBeforeFlushManifestHookForTest(null);

            // 精确核验：无未入账表、无孤儿 .sst、新版本优胜保留、pendingBytes 与 pendingTombstoneCount 100% 字节级精确
            assertThat(cold.tablesSnapshot()).isEmpty();
            assertThat(countSstFiles(dir)).isZero();

            long expectedBytes = k1New.size() + k2New.size() + k3New.size()
                    + k4Old.size() + k5New.size() + k6New.size();
            assertThat(cold.pendingCount()).isEqualTo(6);
            assertThat(cold.pendingByteSize()).isEqualTo(expectedBytes);
            assertThat(cold.trackedTombstoneCount()).isEqualTo(3L); // k3New, k4Old, k6New

            assertThat(cold.get(b("k1"))).isEqualTo(b("much-longer-concurrent-value-v2"));
            assertThat(cold.get(b("k2"))).isEqualTo(b("resurrected-over-tomb"));
            assertThat(cold.get(b("k3"))).isNull();
            assertThat(cold.get(b("k4"))).isNull();
            assertThat(cold.get(b("k5"))).isEqualTo(b("brand-new"));
            assertThat(cold.get(b("k6"))).isNull();

            // 恢复 Manifest 故障后二次刷盘必须正常落盘且计数归零
            restoreManifestPath(dir);
            manifestInjected = false;
            cold.flushPending();
            assertThat(cold.pendingCount()).isZero();
            assertThat(cold.pendingByteSize()).isZero();
            assertThat(cold.tablesSnapshot()).hasSize(1);
            assertThat(cold.trackedTombstoneCount()).isEqualTo(3L);
            assertThat(cold.get(b("k1"))).isEqualTo(b("much-longer-concurrent-value-v2"));
            assertThat(cold.get(b("k2"))).isEqualTo(b("resurrected-over-tomb"));
            assertThat(cold.get(b("k3"))).isNull();
            assertThat(cold.get(b("k5"))).isEqualTo(b("brand-new"));
        } finally {
            releasePhase2.countDown();
            flushExec.shutdownNow();
            if (manifestInjected) {
                restoreManifestPath(dir);
            }
            cold.close();
        }
    }

    @Test
    void writeTableUnlocksL4DuringDiskIoAndPreservesPendingOrdering(@TempDir Path dir) throws Exception {
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(dir)
                .withPendingThresholdBytes(16L << 20)
                .withCompactionThreshold(16);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            long now = System.currentTimeMillis();
            cold.writeTable(List.of(
                    live("k-base", "base-v1", now, 1L),
                    live("k-reborn", "old-v1", now, 2L)));
            // 在 pending 放置旧墓碑（必须在 writeTable 新表前先落成更旧表）
            cold.delete(b("k-reborn"));

            // 第 1 次 hook 在 writeTable 内前置 flushPending 时直接放行，第 2 次 hook 在 writeTable 本体写完新表后停顿
            AtomicInteger hookCalls = new AtomicInteger();
            CountDownLatch enteredWriteTablePhase2 = new CountDownLatch(1);
            CountDownLatch releaseWriteTablePhase2 = new CountDownLatch(1);
            cold.setBeforeFlushManifestHookForTest(() -> {
                if (hookCalls.incrementAndGet() == 2) {
                    enteredWriteTablePhase2.countDown();
                    awaitQuietly(releaseWriteTablePhase2);
                }
            });

            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<SSTableMeta> writeFuture = exec.submit(() -> cold.writeTable(List.of(
                        live("k-new", "table-val", now + 10, 10L),
                        live("k-race", "table-old", now + 10, 11L),
                        live("k-reborn", "reborn-v2", now + 10, 12L))));

                assertThat(enteredWriteTablePhase2.await(5, TimeUnit.SECONDS)).isTrue();

                // writeTable 处于锁外 Phase 2：并发读、并发 put、并发快照 Pin 全不阻塞
                long t0 = System.nanoTime();
                assertThat(cold.get(b("k-base"))).isEqualTo(b("base-v1"));
                cold.put(live("k-race", "pending-newer", now + 20, 20L));
                try (ColdStorageEngine.ColdSnapshotPin pin = cold.acquireSnapshotPin()) {
                    assertThat(pin.pendingSnapshot()).hasSize(1);
                }
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isLessThan(200L);

                releaseWriteTablePhase2.countDown();
                SSTableMeta written = writeFuture.get(5, TimeUnit.SECONDS);
                cold.setBeforeFlushManifestHookForTest(null);

                assertThat(written).isNotNull();
                assertThat(cold.get(b("k-base"))).isEqualTo(b("base-v1"));
                assertThat(cold.get(b("k-new"))).isEqualTo(b("table-val"));
                assertThat(cold.get(b("k-reborn"))).isEqualTo(b("reborn-v2"));
                assertThat(cold.get(b("k-race"))).isEqualTo(b("pending-newer"));
            } finally {
                releaseWriteTablePhase2.countDown();
                exec.shutdownNow();
            }
        }
    }

    @Test
    void tryReadCachedLiveValueAndBlockCacheTryQueryAreNonBlockingUnderWriteLock(@TempDir Path dir) throws Exception {
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(new CachePolicy(256, 4L << 20), pool);
        IOStatistics stats = new IOStatistics();
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(dir)
                .withPendingThresholdBytes(16L << 20)
                .withCompactionThreshold(16);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg, cache, stats, false)) {
            long now = System.currentTimeMillis();
            cold.writeTable(List.of(live("hot-key", "hot-value", now, 1L)));
            // 预热 BlockCache 与 Reader
            assertThat(cold.get(b("hot-key"))).isEqualTo(b("hot-value"));
            assertThat(cold.tryReadCachedLiveValue(
                    b("hot-key"), v -> v, (src, off, len) -> copy(src, off, len), NOT_FOUND))
                    .isEqualTo(b("hot-value"));

            // 1) L4 全写条带被占用时，tryReadCachedLiveValue 必须零阻塞立即返回 NEEDS_ASYNC_IO
            CountDownLatch writeLocked = new CountDownLatch(1);
            CountDownLatch releaseLock = new CountDownLatch(1);
            Thread holder = new Thread(() -> {
                long[] stamps = cold.lockAllWriteStripesForTest();
                try {
                    writeLocked.countDown();
                    awaitQuietly(releaseLock);
                } finally {
                    cold.unlockAllWriteStripesForTest(stamps);
                }
            }, "l4-write-holder");
            holder.start();
            try {
                assertThat(writeLocked.await(5, TimeUnit.SECONDS)).isTrue();
                long t0 = System.nanoTime();
                Object probed = cold.tryReadCachedLiveValue(
                        b("hot-key"), v -> v, (src, off, len) -> copy(src, off, len), NOT_FOUND);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertThat(probed).isSameAs(ColdStorageEngine.NEEDS_ASYNC_IO);
                assertThat(elapsedMs).as("tryReadCachedLiveValue must never park on write lock").isLessThan(50L);
            } finally {
                releaseLock.countDown();
                holder.join(5_000L);
            }

            // 写锁释放后立即可命中缓存直出
            assertThat(cold.tryReadCachedLiveValue(
                    b("hot-key"), v -> v, (src, off, len) -> copy(src, off, len), NOT_FOUND))
                    .isEqualTo(b("hot-value"));

            // 2) BlockCache.tryQueryReadOnly 未命中不计 miss，且写竞争期间无阻塞/无异常
            long missesBefore = cache.statistics().misses();
            Object sentinel = new Object();
            Object missResult = cache.tryQueryReadOnly(
                    9999L, 0L, b("absent"), (src, off, len) -> copy(src, off, len), now,
                    Block::findLiveValueCached, sentinel);
            assertThat(missResult).isSameAs(sentinel);
            assertThat(cache.statistics().misses()).isEqualTo(missesBefore);
        }
    }

    @Test
    void tombstonePreFlushOutsideL4AndConcurrentLockOrderStressHaveZeroDeadlocks(@TempDir Path dir) throws Exception {
        // 1a) 墓碑占比在 put() 达到阈值时锁外自动刷盘并触发全量合并回收
        Path tombDir = dir.resolve("tombstone-preflush");
        ColdStorageEngine.Config tombCfg = ColdStorageEngine.Config.defaults(tombDir)
                .withPendingThresholdBytes(16L << 20)
                .withCompactionThreshold(16)
                .withTombstoneCompaction(0.25, 20L);
        try (ColdStorageEngine cold = new ColdStorageEngine(tombCfg)) {
            long now = System.currentTimeMillis();
            List<KeyValueEntry> initial = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                initial.add(live(String.format("tk:%03d", i), "val-" + i, now, i + 1L));
            }
            cold.writeTable(initial);
            for (int i = 0; i < 19; i++) {
                cold.delete(b(String.format("tk:%03d", i)));
            }
            assertThat(cold.pendingCount()).isEqualTo(19);
            // 第 20 条墓碑触达阈值（20 / 60 >= 25%），put() 释放 L4.W 后自动刷盘并合并回收全部 20 条墓碑
            cold.delete(b("tk:019"));
            assertThat(cold.pendingCount()).isZero();
            assertThat(cold.tablesSnapshot()).hasSize(1);
            assertThat(cold.trackedTombstoneCount()).isZero();
            for (int i = 0; i < 20; i++) {
                assertThat(cold.get(b(String.format("tk:%03d", i)))).isNull();
            }
            for (int i = 20; i < 40; i++) {
                assertThat(cold.get(b(String.format("tk:%03d", i)))).isEqualTo(b("val-" + i));
            }
        }

        // 1b) 活跃合并期间积压的 pending 墓碑，随后由 compactIfNeeded() 在进入 Phase 1 L4.W 前预刷盘并合并回收
        Path preFlushDir = dir.resolve("tombstone-preflush-active-compact");
        ColdStorageEngine.Config preFlushCfg = ColdStorageEngine.Config.defaults(preFlushDir)
                .withPendingThresholdBytes(16L << 20)
                .withCompactionThreshold(16)
                .withCompactionRateLimitMbps(0.5)
                .withTombstoneCompaction(0.25, 20L);
        try (ColdStorageEngine cold = new ColdStorageEngine(preFlushCfg)) {
            cold.setCompactionTrigger(() -> { });
            long now = System.currentTimeMillis();
            byte[] payload = new byte[2048];
            java.util.SplittableRandom rnd = new java.util.SplittableRandom(42L);
            for (int t = 0; t < 2; t++) {
                List<KeyValueEntry> batch = new ArrayList<>();
                for (int i = 0; i < 60; i++) {
                    rnd.nextBytes(payload);
                    batch.add(KeyValueEntry.live(
                            b(String.format("pf:%d:%03d", t, i)),
                            payload.clone(),
                            now,
                            StorageEngine.NO_TTL,
                            t * 100L + i + 1L));
                }
                cold.writeTable(batch);
            }
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<SSTableMeta> f = exec.submit(cold::compactAll);
                long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!cold.isCompacting() && System.nanoTime() < waitDeadline) {
                    Thread.sleep(2L);
                }
                assertThat(cold.isCompacting()).isTrue();
                // 活跃合并进行中写入 45 条墓碑（因 compacting == true 留存在 pending 中等待下轮合并）
                for (int i = 0; i < 45; i++) {
                    cold.delete(b(String.format("pf:0:%03d", i)));
                }
                assertThat(f.get(10, TimeUnit.SECONDS)).isNotNull();
            } finally {
                exec.shutdownNow();
            }
            assertThat(cold.pendingCount()).isEqualTo(45);
            assertThat(cold.compactIfNeeded()).isTrue();
            assertThat(cold.pendingCount()).isZero();
            assertThat(cold.tablesSnapshot()).hasSize(1);
            assertThat(cold.trackedTombstoneCount()).isZero();
            for (int i = 0; i < 45; i++) {
                assertThat(cold.get(b(String.format("pf:0:%03d", i)))).isNull();
            }
            assertThat(cold.get(b("pf:0:045"))).isNotNull();
        }

        // 2) 多线程混合交错压力：put 阈值自动刷盘 / writeTable / flushPending / compactAll / get / tryReadCached / iterator / snapshotPin
        Path stressDir = dir.resolve("lock-order-stress");
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(new CachePolicy(512, 8L << 20), pool);
        ColdStorageEngine.Config stressCfg = ColdStorageEngine.Config.defaults(stressDir)
                .withPendingThresholdBytes(2048L)
                .withCompactionThreshold(4);
        try (ColdStorageEngine cold = new ColdStorageEngine(stressCfg, cache, new IOStatistics(), false)) {
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicReference<Throwable> firstError = new AtomicReference<>();
            List<Thread> workers = new ArrayList<>();

            // 2 条高频 put/delete 线程（持续触发 pendingThreshold 锁外刷盘）
            for (int w = 0; w < 2; w++) {
                final int wid = w;
                workers.add(new Thread(() -> {
                    int seq = 0;
                    while (!stop.get() && firstError.get() == null) {
                        try {
                            String k = String.format("p:%d:%03d", wid, seq % 80);
                            long ts = System.currentTimeMillis();
                            if ((seq & 7) == 0) {
                                cold.delete(b(k));
                            } else {
                                cold.put(live(k, "pv-" + seq, ts, seq + 1L));
                            }
                            seq++;
                        } catch (Throwable t) {
                            firstError.compareAndSet(null, t);
                        }
                    }
                }, "stress-put-" + w));
            }

            // 1 条 writeTable + flushPending 线程
            workers.add(new Thread(() -> {
                int batch = 0;
                while (!stop.get() && firstError.get() == null) {
                    try {
                        long ts = System.currentTimeMillis();
                        List<KeyValueEntry> list = new ArrayList<>();
                        for (int i = 0; i < 12; i++) {
                            list.add(live(String.format("w:%02d:%03d", batch % 4, i), "wv-" + batch, ts, batch * 100L + i));
                        }
                        cold.writeTable(list);
                        if ((batch & 3) == 0) {
                            cold.flushPending();
                        }
                        batch++;
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    }
                }
            }, "stress-write-table"));

            // 1 条 Compaction 线程
            workers.add(new Thread(() -> {
                while (!stop.get() && firstError.get() == null) {
                    try {
                        cold.compactIfNeeded();
                        Thread.sleep(2L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    }
                }
            }, "stress-compaction"));

            // 2 条并发前台读 + 内联非阻塞探针线程
            for (int r = 0; r < 2; r++) {
                final int rid = r;
                workers.add(new Thread(() -> {
                    int i = 0;
                    while (!stop.get() && firstError.get() == null) {
                        try {
                            byte[] k = b(String.format("p:%d:%03d", rid % 2, i % 80));
                            cold.tryReadCachedLiveValue(k, v -> v, (src, off, len) -> copy(src, off, len), NOT_FOUND);
                            cold.get(k);
                            cold.pendingCount();
                            cold.pendingByteSize();
                            i++;
                        } catch (Throwable t) {
                            firstError.compareAndSet(null, t);
                        }
                    }
                }, "stress-reader-" + r));
            }

            // 1 条并发 iterator + snapshotPin 线程
            workers.add(new Thread(() -> {
                while (!stop.get() && firstError.get() == null) {
                    try {
                        try (ColdStorageEngine.ColdSnapshotPin pin = cold.acquireSnapshotPin()) {
                            List<KeyValueEntry> pendingSnap = pin.pendingSnapshot();
                            for (int i = 1; i < pendingSnap.size(); i++) {
                                assertThat(Keys.compare(pendingSnap.get(i - 1).key(), pendingSnap.get(i).key()))
                                        .as("snapshot pendingSnapshot must be strictly ascending unique keys")
                                        .isLessThan(0);
                            }
                        }
                        try (StorageIterator it = cold.iterator()) {
                            int seen = 0;
                            while (it.hasNext() && seen < 32) {
                                it.next();
                                seen++;
                            }
                        }
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    }
                }
            }, "stress-snapshot"));

            for (Thread worker : workers) {
                worker.start();
            }
            Thread.sleep(1_500L);
            stop.set(true);
            for (Thread worker : workers) {
                worker.join(10_000L);
                assertThat(worker.isAlive()).as("worker %s must exit without deadlock", worker.getName()).isFalse();
            }
            assertThat(firstError.get()).isNull();
            assertThat(cold.activePinCount()).isZero();
        }
    }

    private static Map<String, String> drainIterator(ColdStorageEngine cold) {
        Map<String, String> out = new LinkedHashMap<>();
        try (StorageIterator it = cold.iterator()) {
            while (it.hasNext()) {
                KeyValueEntry e = it.next();
                String key = s(e.key());
                assertThat(out).doesNotContainKey(key);
                out.put(key, s(e.value()));
            }
        }
        return out;
    }

    private static byte[] copy(java.nio.ByteBuffer src, int offset, int length) {
        byte[] out = new byte[length];
        src.get(offset, out, 0, length);
        return out;
    }

    private static KeyValueEntry live(String key, String value, long now, long version) {
        return KeyValueEntry.live(b(key), b(value), now, StorageEngine.NO_TTL, version);
    }

    private static KeyValueEntry tomb(String key, long now, long version) {
        return KeyValueEntry.tombstone(b(key), now, version);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long countSstFiles(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(".sst")).count();
        }
    }

    private static void injectManifestFailure(Path dir) throws IOException {
        Path manifest = dir.resolve("manifest.bin");
        Path backup = dir.resolve("manifest.bin.bak");
        if (Files.exists(manifest)) {
            Files.move(manifest, backup, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectory(manifest);
    }

    private static void restoreManifestPath(Path dir) throws IOException {
        Path manifest = dir.resolve("manifest.bin");
        Path backup = dir.resolve("manifest.bin.bak");
        if (Files.isDirectory(manifest)) {
            try (Stream<Path> entries = Files.list(manifest)) {
                for (Path entry : (Iterable<Path>) entries::iterator) {
                    Files.deleteIfExists(entry);
                }
            }
            Files.deleteIfExists(manifest);
        }
        Files.deleteIfExists(dir.resolve("manifest.tmp"));
        if (Files.exists(backup)) {
            Files.move(backup, manifest, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
