package io.tieringkv.storage.wal;

import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v7.2.1 P0 补丁专项证伪测试：验证 {@link WALManager#checkpoint(MemTable)} 写盘后安全裁剪旧封闭 WAL 段，
 * 严守三条红线：
 * <ol>
 *   <li>Checkpoint-Before-Prune 与冷层 {@code flushPending()} 持久边界（热键、冷键、冷墓碑零丢失零复活）；</li>
 *   <li>{@code ADR-0377} WAL 连续归档安全水位守卫（未归档段绝不误删，归档推进后自动补清）；</li>
 *   <li>并发 {@link ConsistentSnapshotManager} WAL 段 Pin 守卫与 {@code checkpoint.bin} 单调不回退。</li>
 * </ol>
 */
class WalCheckpointPruneFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void multiRoundCheckpointsKeepShardedWalBoundedAndRecoverHotColdAndTombstones() throws Exception {
        Path walDir = tempDir.resolve("bounded-wal");
        Path coldDir = tempDir.resolve("bounded-cold");
        int shards = 4;
        // 8 KiB 小段强制高频滚动，模拟长稳态写入
        WALConfig walCfg = new WALConfig(walDir, 8 * 1024L, WALConfig.FsyncPolicy.NO,
                shards, WALConfig.IoMode.NIO, false);
        byte[] payload = "P".repeat(256).getBytes(StandardCharsets.UTF_8);

        Map<String, String> expectedLive = new HashMap<>();
        Set<String> expectedDeleted = new HashSet<>();

        MemTable mem = MemTable.create(new MemoryManager(64L << 20));
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            wal.setBeforeCheckpointHook(cold::flushPending);
            TieringReadStorageEngine engine = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);

            // 连续 8 轮写入 + Flush + Checkpoint：每轮制造多段滚动，验证 WAL 段数与磁盘体积有界
            long peakWalBytes = 0L;
            for (int round = 0; round < 8; round++) {
                for (int i = 0; i < 120; i++) {
                    String k = "cold-" + round + "-" + i;
                    String v = "v-" + round + "-" + i + "-" + new String(payload, StandardCharsets.UTF_8);
                    engine.put(bytes(k), bytes(v));
                    expectedLive.put(k, v);
                }
                FlushManager.flush(mem, wal, cold);

                // 删除本轮部分冷键，验证冷墓碑随 checkpoint 的 cold.flushPending() 落盘且不被旧 WAL 裁剪影响
                for (int i = 0; i < 30; i++) {
                    String delKey = "cold-" + round + "-" + i;
                    assertThat(engine.delete(bytes(delKey))).isTrue();
                    expectedLive.remove(delKey);
                    expectedDeleted.add(delKey);
                }
                // 直接走 WALManager.checkpoint(mem)（依赖注册的 beforeCheckpointHook 刷盘冷墓碑）
                wal.checkpoint(mem);

                for (int s = 0; s < shards; s++) {
                    List<Long> segs = RecoveryManager.listSegments(wal.shardDirectory(s));
                    // 裁剪后每分片仅保留安全低水位所在段（通常 1 段，至多 2 段），绝不线性膨胀
                    assertThat(segs.size())
                            .as("shard %d segment count after round %d checkpoint must stay bounded", s, round)
                            .isLessThanOrEqualTo(2);
                }
                peakWalBytes = Math.max(peakWalBytes, totalLogBytes(walDir));
            }

            assertThat(wal.prunedSegmentsTotal())
                    .as("multi-round checkpoints must physically prune old sealed WAL segments")
                    .isGreaterThanOrEqualTo(20L);
            // 8 轮写入总量 > 2.5 MiB，裁剪后目录峰值应远小于总量
            assertThat(peakWalBytes).isLessThan(512L * 1024L);

            // 追加一批 checkpoint 之后的热写与冷删（仅在 WAL 活跃段 + 内存），并模拟 crash（不调 graceful checkpoint）
            for (int i = 0; i < 40; i++) {
                String hk = "hot-post-cp-" + i;
                String hv = "hot-val-" + i;
                engine.put(bytes(hk), bytes(hv));
                expectedLive.put(hk, hv);
            }
            for (int i = 30; i < 45; i++) {
                String delKey = "cold-7-" + i;
                assertThat(engine.delete(bytes(delKey))).isTrue();
                expectedLive.remove(delKey);
                expectedDeleted.add(delKey);
            }
            wal.flushAndForce();
            // 故意不调用 cold.flushPending() 与 wal.checkpoint()，模拟 SIGKILL 丢弃冷层未刷 pending
            // （注意：Close 会调 cold.close()，这里先在 close 前把目录拷贝为 crash 现场副本）
            copyDirectory(walDir, tempDir.resolve("crash-wal"));
            copyDirectory(coldDir, tempDir.resolve("crash-cold"));
        } finally {
            mem.close();
        }

        // 从 crash 现场目录冷重启，验证热键、冷键、checkpoint 前冷墓碑与 checkpoint 后 WAL 墓碑 100% 精确一致
        Path crashWal = tempDir.resolve("crash-wal");
        Path crashCold = tempDir.resolve("crash-cold");
        WALConfig crashWalCfg = new WALConfig(crashWal, 8 * 1024L, WALConfig.FsyncPolicy.NO,
                shards, WALConfig.IoMode.NIO, false);
        MemTable restoredMem = MemTable.create(new MemoryManager(64L << 20));
        try (WALManager wal2 = new WALManager(crashWalCfg);
             ColdStorageEngine cold2 = new ColdStorageEngine(ColdStorageEngine.Config.defaults(crashCold))) {
            CheckpointManager.Checkpoint cp = wal2.loadCheckpoint();
            assertThat(cp).isNotNull();
            CheckpointManager.restore(restoredMem, cp);
            RecoveryManager.RecoveryStats stats = wal2.recoverFrom(restoredMem, cp);
            assertThat(stats.corruptedRecordsDiscarded()).isZero();

            TieringReadStorageEngine restored = new TieringReadStorageEngine(
                    new WALStorageEngine(wal2, restoredMem), cold2);
            for (Map.Entry<String, String> entry : expectedLive.entrySet()) {
                assertThat(str(restored.get(bytes(entry.getKey()))))
                        .as("live key %s must survive crash after WAL pruning", entry.getKey())
                        .isEqualTo(entry.getValue());
            }
            for (String delKey : expectedDeleted) {
                assertThat(restored.get(bytes(delKey)))
                        .as("deleted cold key %s must not resurrect after WAL pruning", delKey)
                        .isNull();
            }
        } finally {
            restoredMem.close();
        }
    }

    @Test
    void checkpointFailureBeforePersistDoesNotPruneAnyWalSegments() throws Exception {
        Path walDir = tempDir.resolve("fail-before-prune");
        WALConfig cfg = new WALConfig(walDir, 4 * 1024L, WALConfig.FsyncPolicy.NO,
                2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        try (WALManager wal = new WALManager(cfg)) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            byte[] val = "V".repeat(512).getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 80; i++) {
                engine.put(bytes("k-" + i), val);
            }
            wal.flushAndForce();
            wal.rotate();

            List<Long> s0Before = RecoveryManager.listSegments(wal.shardDirectory(0));
            List<Long> s1Before = RecoveryManager.listSegments(wal.shardDirectory(1));
            assertThat(s0Before.size()).isGreaterThanOrEqualTo(3);
            assertThat(s1Before.size()).isGreaterThanOrEqualTo(3);

            assertThatThrownBy(() -> wal.checkpoint(mem, () -> {
                throw new IOException("simulated cold flush ENOSPC");
            })).isInstanceOf(IOException.class).hasMessageContaining("ENOSPC");

            assertThat(wal.loadCheckpoint()).isNull();
            assertThat(wal.prunedSegmentsTotal()).isZero();
            assertThat(RecoveryManager.listSegments(wal.shardDirectory(0))).isEqualTo(s0Before);
            assertThat(RecoveryManager.listSegments(wal.shardDirectory(1))).isEqualTo(s1Before);
        } finally {
            mem.close();
        }
    }

    @Test
    void archiveGuardPreventsCheckpointFromPruningUnarchivedSegmentsAndReclaimsAfterArchive() throws Exception {
        Path walDir = tempDir.resolve("archive-guard-wal");
        Path archiveDir = tempDir.resolve("archive-store");
        WALConfig cfg = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.NO,
                2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));

        try (WALManager wal = new WALManager(cfg);
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);

            // 制造 3 个已封口未归档段（seq 1, 2, 3），当前活跃段为 seq 4
            for (int round = 1; round <= 3; round++) {
                for (int k = 0; k < 12; k++) {
                    engine.put(bytes("ag-" + round + "-" + k), bytes("val-" + round));
                }
                wal.flushAndForce();
                wal.rotate();
            }
            assertThat(wal.listSealedSegments(0)).containsExactly(1L, 2L, 3L);
            assertThat(wal.listSealedSegments(1)).containsExactly(1L, 2L, 3L);

            // 归档水位为 0 时触发 checkpoint：严禁误删任何未归档段（seq 1, 2, 3 全留）
            wal.checkpoint(mem);
            for (int s = 0; s < 2; s++) {
                for (long seq = 1L; seq <= 3L; seq++) {
                    assertThat(Files.exists(wal.shardSegmentPath(s, seq)))
                            .as("unarchived segment shard=%d seq=%d must survive checkpoint", s, seq)
                            .isTrue();
                }
            }
            assertThat(wal.prunedSegmentsTotal()).isZero();

            // 仅将 shard 0 的 seq=1 标记归档：仅删 shard 0 的 seq=1，seq=2,3 与 shard 1 全留
            wal.markShardArchived(0, 1L);
            assertThat(Files.exists(wal.shardSegmentPath(0, 1L))).isFalse();
            assertThat(Files.exists(wal.shardSegmentPath(0, 2L))).isTrue();
            assertThat(Files.exists(wal.shardSegmentPath(0, 3L))).isTrue();
            assertThat(Files.exists(wal.shardSegmentPath(1, 1L))).isTrue();

            // 执行完整归档：归档全部剩余封口段并自动补清 seq 1..3，活跃段 seq 4+ 保留
            archiver.archiveNow(false, false);
            for (int s = 0; s < 2; s++) {
                assertThat(archiveStore.exists(WalArchiveSegmentMeta.metaObjectKey(s, 2L))).isTrue();
                assertThat(archiveStore.exists(WalArchiveSegmentMeta.metaObjectKey(s, 3L))).isTrue();
                assertThat(Files.exists(wal.shardSegmentPath(s, 1L))).isFalse();
                assertThat(Files.exists(wal.shardSegmentPath(s, 2L))).isFalse();
                assertThat(Files.exists(wal.shardSegmentPath(s, 3L))).isFalse();
                assertThat(Files.exists(wal.shardSegmentPath(s, 4L))).isTrue();
            }
        } finally {
            mem.close();
        }
    }

    @Test
    void concurrentSnapshotPinProtectsPinnedSegmentsAndDoesNotRegressNewerCheckpoint() throws Exception {
        Path walDir = tempDir.resolve("snap-pin-wal");
        Path coldDir = tempDir.resolve("snap-pin-cold");
        Path snapDir = tempDir.resolve("snap-pin-snaps");
        int shards = 2;
        WALConfig cfg = new WALConfig(walDir, 8 * 1024L, WALConfig.FsyncPolicy.NO,
                shards, WALConfig.IoMode.NIO, false);
        byte[] val = "S".repeat(512).getBytes(StandardCharsets.UTF_8);

        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        long[] cutSeqs = new long[shards];
        long[] newerFlushSeqs = new long[shards];
        AtomicLongArray observedMinSegDuringPin = new AtomicLongArray(shards);
        AtomicReference<Throwable> injectorErr = new AtomicReference<>();

        try (WALManager wal = new WALManager(cfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            wal.setBeforeCheckpointHook(cold::flushPending);
            TieringReadStorageEngine engine = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);

            // 先滚出若干旧段，让快照切面落在 seq >= 3
            for (int i = 0; i < 60; i++) {
                engine.put(bytes("pre-" + i), val);
            }
            wal.flushAndForce();
            wal.rotate();
            for (int i = 0; i < 20; i++) {
                engine.put(bytes("cut-" + i), val);
            }
            wal.flushAndForce();
            for (int s = 0; s < shards; s++) {
                List<Long> segs = RecoveryManager.listSegments(wal.shardDirectory(s));
                cutSeqs[s] = segs.get(segs.size() - 1);
            }

            // 故障注入：在 Phase 1 切面捕获并持有 WAL Pin 后、快照落盘提交前，并发大量写入并触发 FlushManager checkpoint
            ConsistentSnapshotManager.FaultInjector injector = new ConsistentSnapshotManager.FaultInjector() {
                @Override
                public void afterBarrierCaptured(ColdStorageEngine.ColdSnapshotPin coldPin) throws IOException {
                    try {
                        for (int i = 0; i < 80; i++) {
                            engine.put(bytes("during-snap-" + i), val);
                        }
                        wal.flushAndForce();
                        wal.rotate();
                        FlushManager.flush(mem, wal, cold);

                        CheckpointManager.Checkpoint cpNow = wal.loadCheckpoint();
                        assertThat(cpNow).isNotNull();
                        for (int s = 0; s < shards; s++) {
                            newerFlushSeqs[s] = cpNow.shardPositions().get(s).sequence();
                            assertThat(newerFlushSeqs[s]).isGreaterThan(cutSeqs[s]);
                            List<Long> segs = RecoveryManager.listSegments(wal.shardDirectory(s));
                            observedMinSegDuringPin.set(s, segs.get(0));
                            // 严禁在快照 Pin 持有期间删除 >= cutSeqs[s] 的 WAL 段
                            assertThat(Files.exists(wal.shardSegmentPath(s, cutSeqs[s])))
                                    .as("pinned segment shard=%d seq=%d must remain during snapshot", s, cutSeqs[s])
                                    .isTrue();
                            // 但严格早于 cutSeqs[s] 的更旧段已可安全回收
                            assertThat(segs.get(0)).isEqualTo(cutSeqs[s]);
                        }
                    } catch (Throwable t) {
                        injectorErr.set(t);
                        throw t instanceof IOException io ? io : new IOException(t);
                    }
                }
            };

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true, injector);
            ConsistentSnapshotManager.SnapshotResult result = snapMgr.createSnapshot();
            assertThat(injectorErr.get()).isNull();
            assertThat(SnapshotVerifier.verify(result.snapshotDir()).valid()).isTrue();

            // 快照收尾后（walPin 已释放）：
            // 1) walDir/checkpoint.bin 绝不回退到旧 cutSeqs，必须保持较新的 newerFlushSeqs；
            // 2) 此前因 Pin 延迟的 [cutSeqs, newerFlushSeqs) 段在 unpin 时自动补清
            CheckpointManager.Checkpoint finalCp = wal.loadCheckpoint();
            assertThat(finalCp).isNotNull();
            for (int s = 0; s < shards; s++) {
                assertThat(finalCp.shardPositions().get(s).sequence())
                        .as("walDir/checkpoint.bin must not regress to older snapshot cut on shard %d", s)
                        .isEqualTo(newerFlushSeqs[s]);
                List<Long> segsAfterUnpin = RecoveryManager.listSegments(wal.shardDirectory(s));
                assertThat(segsAfterUnpin.get(0))
                        .as("deferred prune on unpin must reclaim segments before newerFlushSeq on shard %d", s)
                        .isEqualTo(newerFlushSeqs[s]);
            }

            // 再追加 post-snap 键以验证从 newerFlushSeqs 重放无缝衔接
            engine.put(bytes("post-snap-key"), bytes("post-snap-val"));
            wal.flushAndForce();
        } finally {
            mem.close();
        }

        // 冷重启校验：pre-*、cut-*、during-snap-* 与 post-snap-key 全部精确无损
        MemTable restoredMem = MemTable.create(new MemoryManager(32L << 20));
        try (WALManager wal2 = new WALManager(cfg);
             ColdStorageEngine cold2 = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            CheckpointManager.Checkpoint cp = wal2.loadCheckpoint();
            assertThat(cp).isNotNull();
            CheckpointManager.restore(restoredMem, cp);
            assertThat(wal2.recoverFrom(restoredMem, cp).corruptedRecordsDiscarded()).isZero();
            TieringReadStorageEngine restored = new TieringReadStorageEngine(
                    new WALStorageEngine(wal2, restoredMem), cold2);
            for (int i = 0; i < 60; i++) {
                assertThat(restored.get(bytes("pre-" + i))).isEqualTo(val);
            }
            for (int i = 0; i < 20; i++) {
                assertThat(restored.get(bytes("cut-" + i))).isEqualTo(val);
            }
            for (int i = 0; i < 80; i++) {
                assertThat(restored.get(bytes("during-snap-" + i))).isEqualTo(val);
            }
            assertThat(str(restored.get(bytes("post-snap-key")))).isEqualTo("post-snap-val");
        } finally {
            restoredMem.close();
        }
    }

    @Test
    void singleShardWalPrunesSealedSegmentsAndPreservesActiveSegment() throws Exception {
        Path walDir = tempDir.resolve("single-shard-prune");
        WALConfig cfg = new WALConfig(walDir, 4 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        byte[] val = "X".repeat(512).getBytes(StandardCharsets.UTF_8);

        try (WALManager wal = new WALManager(cfg)) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 40; i++) {
                engine.put(bytes("s-" + i), val);
            }
            wal.flushAndForce();
            List<Long> before = RecoveryManager.listSegments(walDir);
            assertThat(before.size()).isGreaterThanOrEqualTo(4);

            wal.checkpoint(mem);
            List<Long> after = RecoveryManager.listSegments(walDir);
            assertThat(after).hasSize(1);
            assertThat(after.get(0)).isEqualTo(before.get(before.size() - 1));
            assertThat(wal.prunedSegmentsTotal()).isEqualTo(before.size() - 1L);

            engine.put(bytes("s-after"), bytes("ok"));
            wal.flushAndForce();
        } finally {
            mem.close();
        }

        MemTable restored = MemTable.create(new MemoryManager(16L << 20));
        try (WALManager wal2 = new WALManager(cfg)) {
            CheckpointManager.Checkpoint cp = wal2.loadCheckpoint();
            assertThat(cp).isNotNull();
            CheckpointManager.restore(restored, cp);
            wal2.recoverFrom(restored, cp);
            assertThat(restored.get(bytes("s-0"))).isEqualTo(val);
            assertThat(restored.get(bytes("s-39"))).isEqualTo(val);
            assertThat(str(restored.get(bytes("s-after")))).isEqualTo("ok");
        } finally {
            restored.close();
        }
    }

    private static long totalLogBytes(Path root) throws IOException {
        try (var stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".log"))
                    .mapToLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .sum();
        }
    }

    private static void copyDirectory(Path src, Path dst) throws IOException {
        try (var stream = Files.walk(src)) {
            for (Path source : stream.toList()) {
                Path target = dst.resolve(src.relativize(source));
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
            }
        }
    }
}
