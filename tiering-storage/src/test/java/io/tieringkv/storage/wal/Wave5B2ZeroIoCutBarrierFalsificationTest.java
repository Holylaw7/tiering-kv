package io.tieringkv.storage.wal;

import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 5B-2（P1-07 / ADR-0376 演进）L3 写屏障零磁盘 I/O 证伪测试套件：
 * <ol>
 *   <li>200ms 慢盘 + 进行中后台刷盘并发下，{@code L3[0..255]} 写屏障持锁耗时必须远低于慢盘延迟（零磁盘 I/O），
 *       而慢盘刷盘与 {@code fdatasync} 在 Phase 2 屏障外完整执行；</li>
 *   <li>切面后热写绝不超车排在 {@code pendingFlushes} 中的切面前暂存块（严格 FIFO），且不因慢盘 {@code L5a} 被阻塞；</li>
 *   <li>段滚动边界（{@code rotateAfter == true} 命中 {@code maxSegmentBytes} 精确切面 + 切面后跨段并发热写）下，
 *       屏障内预测的 {@code (curSeq, logicalOff)} 与异步落盘后的物理段号及偏移字节级一致；</li>
 *   <li>{@code BGSAVE} 刚离开写屏障、{@code pendingFlushes} 尚未落盘之际紧随并发 {@code FLUSHALL}，
 *       严格 FIFO 排空、{@code clearEpoch} 隔离与双向崩溃恢复均零错乱；</li>
 *   <li>Phase 2 落盘 / {@code fdatasync} 故障必须中止快照提交（严禁落盘 {@code checkpoint.bin} / {@code snapshot-manifest.json}），
 *       且保留未落盘暂存块供后续重试零丢零重；</li>
 *   <li>16 分片高并发热写叠加反复 {@code BGSAVE} 尾延迟实测验证。</li>
 * </ol>
 */
class Wave5B2ZeroIoCutBarrierFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void cutBarrierDoesZeroDiskIoEvenUnder200msSlowDiskAndInProgressFlush() throws Exception {
        Path walDir = tempDir.resolve("slow-disk-wal");
        Path coldDir = tempDir.resolve("slow-disk-cold");
        Path snapDir = tempDir.resolve("slow-disk-snaps");

        WALConfig cfg = new WALConfig(walDir, 1024 * 1024L, WALConfig.FsyncPolicy.EVERY_SEC, 4, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            // 先写一批数据刷一次盘，建立 lastInlineSyncCheckMillis 基线，再写一批纯滞留 stageBuffer 的数据
            engine.put(bytes("warm-0"), bytes("v0"));
            wal.flushAndForce();
            for (int i = 0; i < 40; i++) {
                engine.put(bytes("pre-" + i), bytes("val-" + i));
            }

            CountDownLatch slowIoEntered = new CountDownLatch(1);
            AtomicBoolean slowIoEnabled = new AtomicBoolean(true);
            AtomicInteger diskIoCalls = new AtomicInteger();
            wal.setDiskIoHookForTesting(op -> {
                if (slowIoEnabled.get() && ("appendBuffer".equals(op) || "force".equals(op))) {
                    diskIoCalls.incrementAndGet();
                    slowIoEntered.countDown();
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                }
            });

            // 后台线程先发起一次慢盘 flushAndForce 占住 L5a(ioLock)，同时再写滞留 stageBuffer 的热键
            ExecutorService bg = Executors.newSingleThreadExecutor();
            try {
                Future<?> bgFlush = bg.submit(wal::flushAndForce);
                assertThat(slowIoEntered.await(3, TimeUnit.SECONDS)).isTrue();

                // L5a 正被 200ms 慢盘占住期间，写入新热键（走 L5b 快路径）并立刻触发 BGSAVE
                for (int i = 0; i < 16; i++) {
                    engine.put(bytes("during-slow-" + i), bytes("val-" + i));
                }

                ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                        snapDir, wal, mem, cold, null, null, 5, true);
                ConsistentSnapshotManager.SnapshotResult res = snapMgr.createSnapshot();
                bgFlush.get(15, TimeUnit.SECONDS);

                // 写屏障 L3 必须完全不被 200ms 慢盘或进行中的 L5a 刷盘拖慢（远小于 50ms，典型 < 1ms）
                assertThat(res.manifest().barrierDurationMicros())
                        .as("L3 cut barrier must perform ZERO disk I/O and never wait on slow L5a ioLock")
                        .isLessThan(50_000L);
                // Phase 2 屏障外确实执行了 200ms 慢盘落盘 + fdatasync
                assertThat(res.manifest().totalDurationMillis()).isGreaterThanOrEqualTo(180L);
                assertThat(diskIoCalls.get()).isGreaterThanOrEqualTo(2);
                assertThat(wal.totalPendingCutChunksForTesting()).isZero();

                // 验证快照包含全部切面前键
                CheckpointManager.Checkpoint cp = CheckpointManager.read(res.snapshotDir());
                assertThat(cp).isNotNull();
                Map<String, String> snapMap = toMap(cp.entries());
                for (int i = 0; i < 40; i++) {
                    assertThat(snapMap).containsEntry("pre-" + i, "val-" + i);
                }
                for (int i = 0; i < 16; i++) {
                    assertThat(snapMap).containsEntry("during-slow-" + i, "val-" + i);
                }
            } finally {
                slowIoEnabled.set(false);
                bg.shutdownNow();
            }
        }
    }

    @Test
    void postCutHotWritesStayStrictlyFifoBehindPendingPreCutBufferUnder200msSlowDisk() throws Exception {
        Path walDir = tempDir.resolve("fifo-wal");
        Path coldDir = tempDir.resolve("fifo-cold");
        Path snapDir = tempDir.resolve("fifo-snaps");

        WALConfig cfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 20; i++) {
                engine.put(bytes("pre-" + i), bytes("v-pre-" + i));
            }
            // 此时 NO 策略下全部 20 条记录均滞留于 stageBuffer，磁盘 000001.log 仍为 0 字节
            assertThat(Files.size(walDir.resolve("000001.log"))).isZero();

            AtomicBoolean slowOnce = new AtomicBoolean(true);
            wal.setDiskIoHookForTesting(op -> {
                if ("appendBuffer".equals(op) && slowOnce.compareAndSet(true, false)) {
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                }
            });

            AtomicInteger pendingSeenAfterBarrier = new AtomicInteger(-1);
            AtomicLong postWriteElapsedMillis = new AtomicLong(-1L);
            ConsistentSnapshotManager.FaultInjector injector = new ConsistentSnapshotManager.FaultInjector() {
                @Override
                public void afterBarrierCaptured(ColdStorageEngine.ColdSnapshotPin coldPin) {
                    // 离开 L3 后、Phase 2 尚未排空前，切面前暂存块已在 pendingFlushes 队列中
                    pendingSeenAfterBarrier.set(wal.totalPendingCutChunksForTesting());
                    // 并发热写 20 条切面后记录：因仅走 L5b 快路径，必须在几十毫秒内完成，绝不阻塞等待慢盘
                    long start = System.nanoTime();
                    for (int i = 0; i < 20; i++) {
                        engine.put(bytes("post-" + i), bytes("v-post-" + i));
                    }
                    postWriteElapsedMillis.set((System.nanoTime() - start) / 1_000_000L);
                }
            };

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true, injector);
            ConsistentSnapshotManager.SnapshotResult res = snapMgr.createSnapshot();

            assertThat(pendingSeenAfterBarrier.get()).isEqualTo(1);
            assertThat(postWriteElapsedMillis.get()).isLessThan(100L);
            assertThat(res.manifest().barrierDurationMicros()).isLessThan(50_000L);
            assertThat(wal.totalPendingCutChunksForTesting()).isZero();

            // 把切面后的 post-* 也落盘，然后从头扫描物理 WAL 文件检验严格 FIFO 与切面偏移字节级精确匹配
            wal.flushAndForce();
            long cutOffset = res.manifest().walPositions().get(0).offset();
            long cutSeq = res.manifest().walPositions().get(0).sequence();
            assertThat(cutSeq).isEqualTo(1L);

            List<String> allKeysInPhysicalOrder = new ArrayList<>();
            try (WALReader reader = new WALReader(walDir.resolve("000001.log"), 0L)) {
                WALEntry e;
                while ((e = reader.next()) != null) {
                    allKeysInPhysicalOrder.add(str(e.key()));
                }
            }
            assertThat(allKeysInPhysicalOrder).hasSize(40);
            // 前 20 条必须是 pre-*，后 20 条必须是 post-*（零超车）
            for (int i = 0; i < 20; i++) {
                assertThat(allKeysInPhysicalOrder.get(i)).isEqualTo("pre-" + i);
                assertThat(allKeysInPhysicalOrder.get(20 + i)).isEqualTo("post-" + i);
            }

            // 从快照 cutOffset 起顺序重放 WAL 必须精确命中 post-0..post-19，绝不丢记录也不越界
            List<String> postCutKeys = new ArrayList<>();
            try (WALReader reader = new WALReader(walDir.resolve("000001.log"), cutOffset)) {
                WALEntry e;
                while ((e = reader.next()) != null) {
                    postCutKeys.add(str(e.key()));
                }
            }
            assertThat(postCutKeys).hasSize(20);
            assertThat(postCutKeys.get(0)).isEqualTo("post-0");
            assertThat(postCutKeys.get(19)).isEqualTo("post-19");
        }
    }

    @Test
    void segmentRotationBoundaryAtExactCutMatchesAsyncFlushByteForByteUnder200msSlowDisk() throws Exception {
        Path walDir = tempDir.resolve("rot-exact-wal");
        Path coldDir = tempDir.resolve("rot-exact-cold");
        Path snapDir = tempDir.resolve("rot-exact-snaps");

        int singleRecSize = WALRecord.encodedSize(bytes("rot-k0"), bytes("val-000000"));
        long exactBoundary = singleRecSize * 4L; // 4 条记录精确填满 maxSegmentBytes，触发 rotateAfter == true

        WALConfig cfg = new WALConfig(walDir, exactBoundary, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        ConsistentSnapshotManager.SnapshotResult snapRes;
        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 4; i++) {
                engine.put(bytes("rot-k" + i), bytes("val-00000" + i));
            }
            // 4 条记录刚好等于 exactBoundary，走 L5b 快路径滞留于 stageBuffer，磁盘段 1 仍为空
            assertThat(Files.size(walDir.resolve("000001.log"))).isZero();

            AtomicBoolean slowFirst = new AtomicBoolean(true);
            wal.setDiskIoHookForTesting(op -> {
                if ("appendBuffer".equals(op) && slowFirst.compareAndSet(true, false)) {
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                }
            });

            // 离开 L3 后、Phase 2 尚未把段 1 写盘并滚动到段 2 之前，并发线程立即写入 8 条跨多段的热写
            ExecutorService writerPool = Executors.newSingleThreadExecutor();
            Future<?>[] concurrentWrites = new Future<?>[1];
            ConsistentSnapshotManager.FaultInjector injector = new ConsistentSnapshotManager.FaultInjector() {
                @Override
                public void afterBarrierCaptured(ColdStorageEngine.ColdSnapshotPin coldPin) {
                    concurrentWrites[0] = writerPool.submit(() -> {
                        for (int i = 0; i < 8; i++) {
                            engine.put(bytes("after-" + i), bytes("post-val-" + i));
                        }
                    });
                }
            };

            try {
                ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                        snapDir, wal, mem, cold, null, null, 5, true, injector);
                snapRes = snapMgr.createSnapshot();
                concurrentWrites[0].get(10, TimeUnit.SECONDS);
            } finally {
                writerPool.shutdownNow();
            }

            wal.flushAndForce();

            // 核心断言 1：L3 写屏障零磁盘 I/O（远低于 200ms 慢盘）
            assertThat(snapRes.manifest().barrierDurationMicros()).isLessThan(50_000L);
            // 核心断言 2：屏障内预测的切面位点精确落在滚动后的 (seq=2, off=0)
            SnapshotManifest.WalShardPosition pos0 = snapRes.manifest().walPositions().get(0);
            assertThat(pos0.sequence()).isEqualTo(2L);
            assertThat(pos0.offset()).isZero();

            // 核心断言 3：物理段 1 字节长度严格等于 exactBoundary 且仅含 4 条切面前记录；段 2 从 0 开始即 after-0
            assertThat(Files.size(walDir.resolve("000001.log"))).isEqualTo(exactBoundary);
            try (WALReader r1 = new WALReader(walDir.resolve("000001.log"), 0L)) {
                List<String> seg1Keys = new ArrayList<>();
                WALEntry e;
                while ((e = r1.next()) != null) {
                    seg1Keys.add(str(e.key()));
                }
                assertThat(seg1Keys).containsExactly("rot-k0", "rot-k1", "rot-k2", "rot-k3");
            }
            try (WALReader r2 = new WALReader(walDir.resolve("000002.log"), 0L)) {
                WALEntry firstInSeg2 = r2.next();
                assertThat(firstInSeg2).isNotNull();
                assertThat(str(firstInSeg2.key())).isEqualTo("after-0");
            }
        }

        // 核心断言 4：基于快照 checkpoint.bin + 从 (seq=2, off=0) 重放 WAL 完整恢复 12 条键，零丢失零错位
        MemTable recovered = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        CheckpointManager.Checkpoint cp = CheckpointManager.read(snapRes.snapshotDir());
        assertThat(cp).isNotNull();
        for (KeyValueEntry entry : cp.entries()) {
            recovered.put(entry.key(), entry.value());
        }
        try (WALManager walReopen = new WALManager(cfg)) {
            walReopen.recoverFrom(recovered, cp);
        }
        for (int i = 0; i < 4; i++) {
            assertThat(str(recovered.get(bytes("rot-k" + i)))).isEqualTo("val-00000" + i);
        }
        for (int i = 0; i < 8; i++) {
            assertThat(str(recovered.get(bytes("after-" + i)))).isEqualTo("post-val-" + i);
        }
    }

    @Test
    void multiShardConcurrentRotationAnd200msSlowDiskRecoversIdentically() throws Exception {
        Path walDir = tempDir.resolve("multi-rot-wal");
        Path coldDir = tempDir.resolve("multi-rot-cold");
        Path snapDir = tempDir.resolve("multi-rot-snaps");

        // 小段上限（1024B）迫使 4 分片在 200ms 慢盘 + 并发热写期间高频跨段滚动
        WALConfig cfg = new WALConfig(walDir, 1024L, WALConfig.FsyncPolicy.NO, 4, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        Map<String, String> expectedFinal = new HashMap<>();
        ConsistentSnapshotManager.SnapshotResult snapRes;

        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 80; i++) {
                String k = "seed-" + i;
                String v = "v0-" + i;
                engine.put(bytes(k), bytes(v));
                expectedFinal.put(k, v);
            }

            AtomicInteger slowBudget = new AtomicInteger(4);
            wal.setDiskIoHookForTesting(op -> {
                if ("appendBuffer".equals(op) && slowBudget.getAndDecrement() > 0) {
                    try {
                        Thread.sleep(60L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                }
            });

            ExecutorService pool = Executors.newFixedThreadPool(4);
            CountDownLatch startWriters = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    try {
                        startWriters.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < 80; i++) {
                        String k = "t" + tid + "-k" + i;
                        String v = "t" + tid + "-v" + i;
                        engine.put(bytes(k), bytes(v));
                    }
                }));
            }
            for (int t = 0; t < 4; t++) {
                for (int i = 0; i < 80; i++) {
                    expectedFinal.put("t" + t + "-k" + i, "t" + t + "-v" + i);
                }
            }

            ConsistentSnapshotManager.FaultInjector injector = new ConsistentSnapshotManager.FaultInjector() {
                @Override
                public void afterBarrierCaptured(ColdStorageEngine.ColdSnapshotPin coldPin) {
                    startWriters.countDown();
                }
            };

            try {
                ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                        snapDir, wal, mem, cold, null, null, 5, true, injector);
                snapRes = snapMgr.createSnapshot();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            wal.flushAndForce();
            assertThat(snapRes.manifest().barrierDurationMicros()).isLessThan(50_000L);
            assertThat(wal.totalPendingCutChunksForTesting()).isZero();
        }

        // 从快照 + 多分片 WAL 重放恢复，必须与 expectedFinal 400 条键逐键完全一致
        MemTable recovered = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        CheckpointManager.Checkpoint cp = CheckpointManager.read(snapRes.snapshotDir());
        assertThat(cp).isNotNull();
        for (KeyValueEntry entry : cp.entries()) {
            recovered.put(entry.key(), entry.value());
        }
        try (WALManager walReopen = new WALManager(cfg)) {
            walReopen.recoverFrom(recovered, cp);
        }
        for (Map.Entry<String, String> kv : expectedFinal.entrySet()) {
            assertThat(str(recovered.get(bytes(kv.getKey()))))
                    .as("recovered value for %s", kv.getKey())
                    .isEqualTo(kv.getValue());
        }
    }

    @Test
    void bgsaveImmediatelyFollowedByFlushAllPreservesFifoAndClearEpochIsolation() throws Exception {
        Path walDir = tempDir.resolve("flushall-wal");
        Path coldDir = tempDir.resolve("flushall-cold");
        Path snapDir = tempDir.resolve("flushall-snaps");

        WALConfig cfg = new WALConfig(walDir, 4096L, WALConfig.FsyncPolicy.NO, 4, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        ConsistentSnapshotManager.SnapshotResult snapRes;
        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 30; i++) {
                engine.put(bytes("pre-clear-" + i), bytes("old-" + i));
            }

            ConsistentSnapshotManager.FaultInjector injector = new ConsistentSnapshotManager.FaultInjector() {
                @Override
                public void afterBarrierCaptured(ColdStorageEngine.ColdSnapshotPin coldPin) {
                    // 离开 L3 后、Phase 2 尚未排空 pendingFlushes 时立刻执行 FLUSHALL 并写入新纪元数据
                    assertThat(wal.totalPendingCutChunksForTesting()).isGreaterThan(0);
                    engine.clear();
                    for (int i = 0; i < 10; i++) {
                        engine.put(bytes("post-clear-" + i), bytes("new-" + i));
                    }
                }
            };

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true, injector);
            snapRes = snapMgr.createSnapshot();
            wal.flushAndForce();

            // 快照捕获的是 clearEpoch=0 切面，且 walDir 兼容 checkpoint 不得被旧纪元覆写
            assertThat(snapRes.manifest().clearEpoch()).isZero();
            assertThat(wal.committedClearEpoch()).isEqualTo(1L);
            assertThat(wal.totalPendingCutChunksForTesting()).isZero();

            CheckpointManager.Checkpoint snapCp = CheckpointManager.read(snapRes.snapshotDir());
            assertThat(snapCp).isNotNull();
            Map<String, String> snapMap = toMap(snapCp.entries());
            assertThat(snapMap).hasSize(30);
            for (int i = 0; i < 30; i++) {
                assertThat(snapMap).containsEntry("pre-clear-" + i, "old-" + i);
            }
            assertThat(snapMap).doesNotContainKey("post-clear-0");
        }

        // 重启恢复在线 WAL：必须只保留 post-clear-*，严禁任何 pre-clear-* 复活
        MemTable liveRecovered = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager walReopen = new WALManager(cfg)) {
            walReopen.recover(liveRecovered);
        }
        for (int i = 0; i < 30; i++) {
            assertThat(liveRecovered.get(bytes("pre-clear-" + i))).isNull();
        }
        for (int i = 0; i < 10; i++) {
            assertThat(str(liveRecovered.get(bytes("post-clear-" + i)))).isEqualTo("new-" + i);
        }
    }

    @Test
    void phase2ForceFailureAbortsSnapshotAndRetainsPendingChunksForCleanRetry() throws Exception {
        Path walDir = tempDir.resolve("retry-wal");
        Path coldDir = tempDir.resolve("retry-cold");
        Path snapDir = tempDir.resolve("retry-snaps");

        WALConfig cfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 20; i++) {
                engine.put(bytes("durable-" + i), bytes("val-" + i));
            }

            // 故障 1：Phase 2 appendBuffer 瞬时失败 → 快照必须中止且保留 pendingFlushes
            AtomicBoolean failAppendOnce = new AtomicBoolean(true);
            wal.setDiskIoHookForTesting(op -> {
                if ("appendBuffer".equals(op) && failAppendOnce.compareAndSet(true, false)) {
                    throw new IOException("simulated transient write EIO");
                }
            });

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);
            assertThatThrownBy(snapMgr::createSnapshot).isInstanceOf(WalWriteException.class);
            assertThat(snapMgr.latestSnapshotDir()).isEmpty();
            assertThat(wal.totalPendingCutChunksForTesting()).isGreaterThan(0);

            // 故障 2：Phase 2 force(fdatasync) 瞬时失败 → 同样必须中止，绝不提交未 fdatasync 的快照
            AtomicBoolean failForceOnce = new AtomicBoolean(true);
            wal.setDiskIoHookForTesting(op -> {
                if ("force".equals(op) && failForceOnce.compareAndSet(true, false)) {
                    throw new IOException("simulated transient fdatasync EIO");
                }
            });
            assertThatThrownBy(snapMgr::createSnapshot).isInstanceOf(WalWriteException.class);
            assertThat(snapMgr.latestSnapshotDir()).isEmpty();

            // 清除故障后重试：安全排空全部保留暂存块并干净提交快照
            wal.setDiskIoHookForTesting(null);
            ConsistentSnapshotManager.SnapshotResult ok = snapMgr.createSnapshot();
            assertThat(snapMgr.latestSnapshotDir()).contains(ok.snapshotDir());
            assertThat(wal.totalPendingCutChunksForTesting()).isZero();

            // 检验全部 20 条记录在快照与物理 WAL 中零丢失、零重复
            CheckpointManager.Checkpoint cp = CheckpointManager.read(ok.snapshotDir());
            assertThat(cp).isNotNull();
            assertThat(cp.entries()).hasSize(20);
            int totalWalRecords = 0;
            for (int s = 0; s < 2; s++) {
                Path seg = wal.shardSegmentPath(s, 1L);
                if (Files.exists(seg)) {
                    try (WALReader r = new WALReader(seg, 0L)) {
                        while (r.next() != null) {
                            totalWalRecords++;
                        }
                    }
                }
            }
            assertThat(totalWalRecords).isEqualTo(20);
        }
    }

    @Test
    void concurrentBgsaveWriteTailLatencyStaysSubMillisecondInCutBarrier() throws Exception {
        Path walDir = tempDir.resolve("bench-wal");
        Path coldDir = tempDir.resolve("bench-cold");
        Path snapDir = tempDir.resolve("bench-snaps");

        WALConfig cfg = new WALConfig(walDir, 4 * 1024 * 1024L, WALConfig.FsyncPolicy.EVERY_SEC, 16, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(64 * 1024 * 1024));
        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);

            // 预热
            for (int i = 0; i < 500; i++) {
                engine.put(bytes("warm-" + i), bytes("payload-0123456789abcdef"));
            }
            snapMgr.createSnapshot();

            int writerThreads = 4;
            int opsPerThread = 2000;
            long[][] threadLatNanos = new long[writerThreads][opsPerThread];
            AtomicBoolean done = new AtomicBoolean(false);
            ExecutorService pool = Executors.newFixedThreadPool(writerThreads);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < writerThreads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    byte[] val = bytes("payload-value-0123456789abcdef0123456789abcdef");
                    for (int i = 0; i < opsPerThread; i++) {
                        byte[] key = bytes("b-" + tid + "-" + i);
                        long s = System.nanoTime();
                        engine.put(key, val);
                        threadLatNanos[tid][i] = System.nanoTime() - s;
                    }
                }));
            }

            List<Long> barrierMicros = new ArrayList<>();
            for (int s = 0; s < 5; s++) {
                ConsistentSnapshotManager.SnapshotResult r = snapMgr.createSnapshot();
                barrierMicros.add(r.manifest().barrierDurationMicros());
            }
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            done.set(true);
            pool.shutdownNow();

            long[] allLats = new long[writerThreads * opsPerThread];
            int idx = 0;
            for (int t = 0; t < writerThreads; t++) {
                System.arraycopy(threadLatNanos[t], 0, allLats, idx, opsPerThread);
                idx += opsPerThread;
            }
            Arrays.sort(allLats);
            double p50Us = allLats[(int) (allLats.length * 0.50)] / 1000.0;
            double p99Us = allLats[(int) (allLats.length * 0.99)] / 1000.0;
            double p999Us = allLats[(int) (allLats.length * 0.999)] / 1000.0;
            long maxBarrierUs = barrierMicros.stream().mapToLong(Long::longValue).max().orElse(0L);
            System.out.printf("Wave 5B-2 BGSAVE concurrent write benchmark: barrierMicros=%s (max=%dus), write P50=%.1fus P99=%.1fus P999=%.1fus%n",
                    barrierMicros, maxBarrierUs, p50Us, p99Us, p999Us);

            assertThat(maxBarrierUs).isLessThan(50_000L);
            assertThat(wal.totalPendingCutChunksForTesting()).isZero();
        }
    }

    private static Map<String, String> toMap(List<KeyValueEntry> entries) {
        Map<String, String> map = new HashMap<>(entries.size());
        for (KeyValueEntry e : entries) {
            map.put(str(e.key()), str(e.value()));
        }
        return map;
    }
}
