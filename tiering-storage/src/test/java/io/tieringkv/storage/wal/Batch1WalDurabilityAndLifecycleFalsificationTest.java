package io.tieringkv.storage.wal;

import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Batch 1 (ADR-0403) Step 2 证伪单测：覆盖 B1-P1-2、B1-P1-3、B1-P1-4、B1-P1-5、B1-P1-6。
 */
class Batch1WalDurabilityAndLifecycleFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * B1-P1-2: NO / EVERY_SEC 策略下 WALManager.checkpoint() 必须在写 checkpoint.bin 前对脏 WAL 段执行 force()，
     * 防止掉电后 WAL 物理尾回退至 D < O 导致重启 EOF 或静默跳写。
     */
    @Test
    void b1_p1_2_checkpointForcesWalSegmentsToDiskBeforeWritingCheckpoint() throws Exception {
        Path walDir = tempDir.resolve("p12-wal");
        WALConfig cfg = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create()) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 20; i++) {
                engine.put(bytes("k-" + i), bytes("v-" + i));
            }
            long fsyncBefore = wal.totalFsyncCount();
            assertThat(fsyncBefore).isZero();

            wal.checkpoint(mem);

            assertThat(wal.totalFsyncCount())
                    .as("B1-P1-2: WALManager.checkpoint() must force dirty WAL shards before committing checkpoint.bin")
                    .isGreaterThan(fsyncBefore);
        }
    }

    /**
     * B1-P1-3: 旧版单 WAL 升级或 wal.shards 重分片时，若 checkpoint 写盘失败，旧 WAL 目录/段必须原样保留、
     * 绝不提前搬移或覆写 META，下次重启能够无损恢复全部记录。
     */
    @Test
    void b1_p1_3_reshardPreservesOldWalWhenCheckpointFailsAndRecoversIdempotently() throws Exception {
        Path walDir = tempDir.resolve("p13-reshard");
        // 1) 以 2 分片写入 20 条记录并关闭（无 checkpoint.bin）
        WALConfig cfg2 = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 2, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(cfg2);
             MemTable mem = MemTable.create()) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 20; i++) {
                engine.put(bytes("reshard-k-" + i), bytes("val-" + i));
            }
            wal.flushAndForce();
        }

        // 2) 以 4 分片启动，但注入 checkpoint 前置钩子抛 IOException 模拟磁盘故障/崩溃
        WALConfig cfg4 = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 4, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(cfg4);
             MemTable mem = MemTable.create()) {
            wal.setBeforeCheckpointHook(() -> {
                throw new IOException("simulated ENOSPC before reshard checkpoint");
            });
            assertThatThrownBy(() -> wal.recover(mem))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("simulated ENOSPC");
        }

        // 3) 故障解除后再次以 4 分片重启恢复：旧 2 分片 WAL 必须仍存在且 20/20 键完整无损恢复！
        try (WALManager wal = new WALManager(cfg4);
             MemTable mem = MemTable.create()) {
            CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
            if (cp != null) {
                CheckpointManager.restore(mem, cp);
                wal.recoverFrom(mem, cp);
            } else {
                wal.recover(mem);
            }
            for (int i = 0; i < 20; i++) {
                assertThat(mem.get(bytes("reshard-k-" + i)))
                        .as("B1-P1-3: reshard key %d must survive failed checkpoint retry", i)
                        .isEqualTo(bytes("val-" + i));
            }
            assertThat(ShardedRecoveryManager.readMetaShardCount(walDir)).isEqualTo(4);
        }
    }

    /**
     * B1-P1-4: 多分片 FLUSHALL 后若部分分片已裁剪含 CLEAR_ALL(E) 的旧段，且 checkpoint.bin 缺失/损坏，
     * 恢复必须结合持久化 clear.epoch 阻止未裁剪分片的清空前数据复活；且正常 post-FLUSHALL 有效 checkpoint 绝不被误清。
     */
    @Test
    void b1_p1_4_missingCheckpointAfterMultiShardFlushAllRespectsPersistedClearEpoch() throws Exception {
        Path walDir = tempDir.resolve("p14-wal");
        WALConfig cfg = new WALConfig(walDir, 2048L, WALConfig.FsyncPolicy.ALWAYS, 2, WALConfig.IoMode.NIO, false);

        byte[] preKeyShard0 = null;
        byte[] preKeyShard1 = null;
        byte[] postKeyShard0 = null;
        byte[] postKeyShard1 = null;

        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create()) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 50 && (preKeyShard0 == null || preKeyShard1 == null); i++) {
                byte[] k = bytes("pre-" + i);
                if (wal.routeShard(k) == 0 && preKeyShard0 == null) {
                    preKeyShard0 = k;
                } else if (wal.routeShard(k) == 1 && preKeyShard1 == null) {
                    preKeyShard1 = k;
                }
            }
            for (int i = 0; i < 50 && (postKeyShard0 == null || postKeyShard1 == null); i++) {
                byte[] k = bytes("post-" + i);
                if (wal.routeShard(k) == 0 && postKeyShard0 == null) {
                    postKeyShard0 = k;
                } else if (wal.routeShard(k) == 1 && postKeyShard1 == null) {
                    postKeyShard1 = k;
                }
            }
            assertThat(preKeyShard0).isNotNull();
            assertThat(preKeyShard1).isNotNull();
            assertThat(postKeyShard0).isNotNull();
            assertThat(postKeyShard1).isNotNull();

            // 1) 清空前在两个分片写入数据
            engine.put(preKeyShard0, bytes("old-0"));
            engine.put(preKeyShard1, bytes("old-1"));

            // 2) 全局 FLUSHALL（写入 CLEAR_ALL(1) 至两分片 + 持久化 clear.epoch=1）
            engine.clear();

            // 3) 清空后先向 shard 0 写入足够填充推动滚段并经 checkpoint 裁剪含 CLEAR_ALL(1) 的 000001.log；
            //    再向两分片写入位于活跃段中的 postKeyShard0/1（shard 1 仍停留在含 preKeyShard1 与 CLEAR_ALL(1) 的 000001.log）
            for (int i = 0; i < 60; i++) {
                byte[] pad = bytes("s0-pad-" + i);
                if (wal.routeShard(pad) == 0) {
                    engine.put(pad, new byte[256]);
                }
            }
            wal.flushAndForce();
            wal.checkpoint(mem);
            engine.put(postKeyShard0, bytes("new-0"));
            engine.put(postKeyShard1, bytes("new-1"));
            wal.flushAndForce();

            // 4) 确认正常有效 checkpoint 重启保留 postKeyShard0/1
            assertThat(Files.exists(walDir.resolve("checkpoint.bin"))).isTrue();
        }

        // 先验证有效 checkpoint.bin 重启绝不误清清空后数据
        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create()) {
            CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
            assertThat(cp).isNotNull();
            CheckpointManager.restore(mem, cp);
            wal.recoverFrom(mem, cp);
            assertThat(mem.get(preKeyShard0)).isNull();
            assertThat(mem.get(preKeyShard1)).isNull();
            assertThat(mem.get(postKeyShard0)).isEqualTo(bytes("new-0"));
            assertThat(mem.get(postKeyShard1)).isEqualTo(bytes("new-1"));
        }

        // 删除 checkpoint.bin 模拟丢失/损坏触发全量重放 -> shard 1 的 preKeyShard1 绝不可复活，postKeyShard0/1 仍存活！
        Files.delete(walDir.resolve("checkpoint.bin"));
        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create()) {
            wal.recover(mem);
            assertThat(mem.get(preKeyShard1))
                    .as("B1-P1-4: pre-FLUSHALL key on shard 1 must NOT resurrect when shard 0 pruned CLEAR_ALL(1)")
                    .isNull();
            assertThat(mem.get(preKeyShard0)).isNull();
            assertThat(mem.get(postKeyShard0)).isEqualTo(bytes("new-0"));
            assertThat(mem.get(postKeyShard1)).isEqualTo(bytes("new-1"));
        }
    }

    /**
     * B1-P1-5: 存量 WAL 旧段 1..4 已被 checkpoint 裁剪、本地首段为 5 时首次启用 WalArchiver，
     * 必须从现存最小段号 5 起步归档并解锁旧段裁剪，重启后继续推进且仍能检测后续缺口。
     */
    @Test
    void b1_p1_5_walArchiverStartsCleanlyWhenExistingWalStartsAboveSeq1() throws Exception {
        Path walDir = tempDir.resolve("p15-wal");
        Path archiveDir = tempDir.resolve("p15-archive");
        WALConfig cfg = new WALConfig(walDir, 2048L, WALConfig.FsyncPolicy.ALWAYS, 1, WALConfig.IoMode.NIO, false);

        // 1) 在未开启归档时运行并多次滚段 + checkpoint 裁剪，使本地仅保留 seq >= 4 的段
        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create()) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 0; i < 80; i++) {
                engine.put(bytes("k-" + i), new byte[256]);
            }
            wal.flushAndForce();
            wal.checkpoint(mem);
        }
        List<Long> remainingBeforeArchive = RecoveryManager.listSegments(walDir);
        long minSeq = remainingBeforeArchive.get(0);
        assertThat(minSeq).isGreaterThan(1L);

        // 2) 首次开启 WalArchiver（归档库完全为空）：再写一批滚段，验证归档正常推进且解锁裁剪
        long archivedAfterFirstRun;
        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create();
             LocalFilesystemArchiveStore store = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, store, 60_000L, 0L)) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            for (int i = 80; i < 120; i++) {
                engine.put(bytes("k-" + i), new byte[256]);
            }
            wal.flushAndForce();
            WalArchiver.ArchiveRunStats run = archiver.archiveNow(true, false);
            assertThat(run.segmentsArchived())
                    .as("B1-P1-5: WalArchiver must archive sealed segments starting from minSeq=%d", minSeq)
                    .isGreaterThanOrEqualTo(1);
            archivedAfterFirstRun = wal.archivedSequence(0);
            assertThat(archivedAfterFirstRun).isGreaterThanOrEqualTo(minSeq);
            assertThat(store.exists(WalArchiveSegmentMeta.metaObjectKey(0, minSeq))).isTrue();

            // 归档推进后 checkpoint 必须能够正常裁剪已归档旧段，不被 archiveGuard 永久卡死
            wal.checkpoint(mem);
            assertThat(wal.prunedSegmentsTotal()).isGreaterThanOrEqualTo(1L);
        }

        // 3) 重启后继续开启 WalArchiver：水位必须继承 archivedAfterFirstRun（不回退为 0）并继续归档后续段
        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create();
             LocalFilesystemArchiveStore store = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, store, 60_000L, 0L)) {
            assertThat(wal.archivedSequence(0)).isEqualTo(archivedAfterFirstRun);
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            engine.put(bytes("post-restart"), bytes("ok"));
            wal.flushAndForce();
            WalArchiver.ArchiveRunStats run2 = archiver.archiveNow(true, false);
            assertThat(run2.segmentsArchived()).isGreaterThanOrEqualTo(1);
            assertThat(wal.archivedSequence(0)).isGreaterThan(archivedAfterFirstRun);
        }
    }

    /**
     * B1-P1-6: syncCompatCheckpointIfNotOlder 必须按 (sequence, offset) 二元组比较，
     * 绝不允许同段内较旧 offset 的快照回退覆盖较新 Flush checkpoint。
     */
    @Test
    void b1_p1_6_syncCompatCheckpointRejectsOlderOffsetWithinSameSegment() throws Exception {
        Path walDir = tempDir.resolve("p16-wal");
        WALConfig cfg = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 1, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create()) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            engine.put(bytes("k1"), bytes("v1"));
            WALManager.WALPosition olderPos = wal.shardPositions().get(0);

            for (int i = 2; i <= 20; i++) {
                engine.put(bytes("k" + i), new byte[128]);
            }
            wal.flushAndForce();
            wal.checkpoint(mem);

            WALManager.WALPosition newerPos = wal.shardPositions().get(0);
            assertThat(newerPos.sequence()).isEqualTo(olderPos.sequence());
            assertThat(newerPos.offset()).isGreaterThan(olderPos.offset());

            AtomicBoolean overwrote = new AtomicBoolean(false);
            boolean synced = wal.syncCompatCheckpointIfNotOlder(
                    wal.committedClearEpoch(),
                    List.of(olderPos),
                    () -> overwrote.set(true));

            assertThat(synced)
                    .as("B1-P1-6: older offset (%d < %d) in same segment must be rejected",
                            olderPos.offset(), newerPos.offset())
                    .isFalse();
            assertThat(overwrote.get()).isFalse();
        }
    }
}
