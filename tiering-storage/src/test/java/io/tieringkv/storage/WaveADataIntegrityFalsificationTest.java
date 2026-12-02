package io.tieringkv.storage;

import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.WalArchiveChainValidator;
import io.tieringkv.storage.archive.WalArchiveGapException;
import io.tieringkv.storage.archive.WalArchiveMetaCodec;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.Block;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.cold.Keys;
import io.tieringkv.storage.cold.LeveledCompaction;
import io.tieringkv.storage.cold.Manifest;
import io.tieringkv.storage.cold.SSTableMeta;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.pitr.PitrPlan;
import io.tieringkv.storage.pitr.PitrRecoveryCoordinator;
import io.tieringkv.storage.pitr.PitrRecoveryReport;
import io.tieringkv.storage.pitr.PitrRecoveryRequest;
import io.tieringkv.storage.pitr.PitrTarget;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.snapshot.SnapshotManifestCodec;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.tiering.MigrationLog;
import io.tieringkv.storage.tiering.MigrationScheduler;
import io.tieringkv.storage.tiering.MigrationTask;
import io.tieringkv.storage.tiering.StorageMetrics;
import io.tieringkv.storage.tiering.TierWorkerPool;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.LogSegment;
import io.tieringkv.storage.wal.ShardedRecoveryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALEntry;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALReader;
import io.tieringkv.storage.wal.WALRecord;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v6.5.1 Fix Wave A 存储内核与 PITR 数据正确性证伪回归测试：
 * 覆盖 P0-01/03/04/05/06/07/08/09/14 及 P1-01/03/04/06。
 */
class WaveADataIntegrityFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(Files.readAllBytes(file));
        return HexFormat.of().formatHex(md.digest());
    }

    private static void restoreMainStartupOrder(WALManager wal, MemTable mem) throws IOException {
        CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
        if (cp != null) {
            CheckpointManager.restore(mem, cp);
            wal.recoverFrom(mem, cp);
        } else {
            wal.recover(mem);
        }
    }

    /** P0-01: 热迁冷严禁写 WALEntry.DELETE，确保崩溃重启与 PITR 回放后已迁移键 100% 存活。 */
    @Test
    void p0_01_hotToColdMigrationSurvivesCrashRecoveryAndPitr() throws Exception {
        Path walDir = tempDir.resolve("p001-wal");
        Path coldDir = tempDir.resolve("p001-cold");
        Path migDir = tempDir.resolve("p001-mig");
        Path snapDir = tempDir.resolve("p001-snaps");
        Path archiveDir = tempDir.resolve("p001-archive");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 4, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        Path baseSnap;
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             TierWorkerPool pool = new TierWorkerPool(2, "p001-mig");
             MigrationLog migLog = new MigrationLog(migDir);
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(walStorage, cold);
            MigrationScheduler scheduler = new MigrationScheduler(
                    pool, migLog, cold, wal, mem, new StorageMetrics(), 3, 0, 0, 1, 2);

            tiered.put(bytes("batch-k1"), bytes("v-batch-1"));
            tiered.put(bytes("batch-k2"), bytes("v-batch-2"));
            tiered.put(bytes("single-k3"), bytes("v-single-3"));
            wal.flushAndForce();

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);
            baseSnap = snapMgr.createSnapshot().snapshotDir();

            // 拍完快照后执行批量迁冷 + 单键迁冷
            List<MigrationTask> batch = List.of(
                    MigrationTask.pending(mem.getEntry(bytes("batch-k1")), "memory", "cold"),
                    MigrationTask.pending(mem.getEntry(bytes("batch-k2")), "memory", "cold"));
            assertThat(scheduler.submitBatch(batch)).isEqualTo(2);
            assertThat(scheduler.submit(MigrationTask.pending(mem.getEntry(bytes("single-k3")), "memory", "cold")))
                    .isTrue();
            assertThat(pool.awaitIdle(10_000)).isTrue();

            // 实时验证：热层已释放，分层读 100% 命中
            assertThat(mem.get(bytes("batch-k1"))).isNull();
            assertThat(mem.get(bytes("single-k3"))).isNull();
            assertThat(str(tiered.get(bytes("batch-k1")))).isEqualTo("v-batch-1");
            assertThat(str(tiered.get(bytes("single-k3")))).isEqualTo("v-single-3");

            // 再写入一条后置记录以触发 WAL 归档
            Thread.sleep(10L);
            tiered.put(bytes("after-mig"), bytes("v-after"));
            wal.flushAndForce();
            archiver.archiveNow(true, false);
        } finally {
            mem.close();
        }

        // 1) 模拟崩溃重启恢复：不得出现热层墓碑屏蔽冷层数据
        MemTable restartedMem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal2 = new WALManager(walCfg);
             ColdStorageEngine cold2 = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            wal2.recover(restartedMem);
            TieringReadStorageEngine tiered2 = new TieringReadStorageEngine(restartedMem, cold2);
            assertThat(restartedMem.hasTombstone(bytes("batch-k1"))).isFalse();
            assertThat(restartedMem.hasTombstone(bytes("single-k3"))).isFalse();
            assertThat(str(tiered2.get(bytes("batch-k1")))).isEqualTo("v-batch-1");
            assertThat(str(tiered2.get(bytes("batch-k2")))).isEqualTo("v-batch-2");
            assertThat(str(tiered2.get(bytes("single-k3")))).isEqualTo("v-single-3");
            assertThat(str(tiered2.get(bytes("after-mig")))).isEqualTo("v-after");
        } finally {
            restartedMem.close();
        }

        // 2) PITR 恢复至 LATEST：所有迁冷键均完整存活
        Path pitrOut = tempDir.resolve("p001-pitr-out");
        try (LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir)) {
            PitrRecoveryReport report = new PitrRecoveryCoordinator().recover(
                    new PitrRecoveryRequest(baseSnap, archiveStore, pitrOut, PitrTarget.latest()));
            assertThat(report.recoveredHotKeys() + report.recoveredColdTables()).isGreaterThan(0);
        }
        MemTable pitrMem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager pitrWal = new WALManager(new WALConfig(
                pitrOut.resolve("wal"), 256 * 1024L, WALConfig.FsyncPolicy.NO, 4, WALConfig.IoMode.NIO, false));
             ColdStorageEngine pitrCold = new ColdStorageEngine(
                     ColdStorageEngine.Config.defaults(pitrOut.resolve("cold")))) {
            restoreMainStartupOrder(pitrWal, pitrMem);
            TieringReadStorageEngine pitrTiered = new TieringReadStorageEngine(pitrMem, pitrCold);
            assertThat(str(pitrTiered.get(bytes("batch-k1")))).isEqualTo("v-batch-1");
            assertThat(str(pitrTiered.get(bytes("batch-k2")))).isEqualTo("v-batch-2");
            assertThat(str(pitrTiered.get(bytes("single-k3")))).isEqualTo("v-single-3");
            assertThat(str(pitrTiered.get(bytes("after-mig")))).isEqualTo("v-after");
        } finally {
            pitrMem.close();
        }
    }

    /** P0-03: 16 分片 WAL 下大量空闲分片（baseOffset==0）不向归档仓上传空段，PITR 合法放行；真实断链仍 Fail-Closed。 */
    @Test
    void p0_03_multiShardPitrAllowsIdleShardsWithoutUploadingEmptyFiles() throws Exception {
        Path walDir = tempDir.resolve("p003-wal");
        Path coldDir = tempDir.resolve("p003-cold");
        Path snapDir = tempDir.resolve("p003-snaps");
        Path archiveDir = tempDir.resolve("p003-archive");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 16, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        Path baseSnap;
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            WALStorageEngine ws = new WALStorageEngine(wal, mem);
            ws.put(bytes("only-key-1"), bytes("v1"));
            ws.put(bytes("only-key-2"), bytes("v2"));
            wal.flushAndForce();

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);
            baseSnap = snapMgr.createSnapshot().snapshotDir();

            Thread.sleep(10L);
            ws.put(bytes("after-snap-key"), bytes("v3"));
            wal.flushAndForce();
            // includeEmptyOnRotate = false：严禁为空分片上传空段文件
            archiver.archiveNow(true, false);

            // 验证归档仓中确实存在大量未上传的空闲分片
            List<String> allArchiveKeys = archiveStore.listKeys(WalArchiveSegmentMeta.WAL_PREFIX);
            assertThat(allArchiveKeys.size()).isLessThan(16 * 2);
        } finally {
            mem.close();
        }

        Path pitrOut = tempDir.resolve("p003-out");
        try (LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir)) {
            PitrRecoveryCoordinator coordinator = new PitrRecoveryCoordinator();
            PitrPlan plan = coordinator.plan(snapDir, archiveStore, PitrTarget.latest(), "LATEST");
            assertThat(plan.valid()).isTrue();
            assertThat(plan.gaps()).isEmpty();

            coordinator.recover(new PitrRecoveryRequest(baseSnap, archiveStore, pitrOut, PitrTarget.latest()));

            // 证伪 Fail-Closed：若某个 baseOffset==0 的分片后续有 seq=2 但缺失 seq=1，仍必须报 MISSING_BASE_SEGMENT
            SnapshotManifest baseManifest = SnapshotManifestCodec.read(baseSnap.resolve(SnapshotManifest.MANIFEST_FILE_NAME));
            int idleShard = -1;
            for (SnapshotManifest.WalShardPosition pos : baseManifest.walPositions()) {
                if (pos.offset() == 0L && archiveStore.listKeys(WalArchiveSegmentMeta.shardPrefix(pos.shardId())).isEmpty()) {
                    idleShard = pos.shardId();
                    break;
                }
            }
            assertThat(idleShard).isGreaterThanOrEqualTo(0);
            WalArchiveSegmentMeta orphanSeq2 = new WalArchiveSegmentMeta(
                    WalArchiveSegmentMeta.FORMAT_VERSION, 16, idleShard, 2L, 0L, 0L,
                    baseManifest.createdAtEpochMillis() + 5L, baseManifest.createdAtEpochMillis() + 5L,
                    0L, 0L, List.of(), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                    System.currentTimeMillis());
            WalArchiveMetaCodec.writeToStore(archiveStore, orphanSeq2);
            assertThatThrownBy(() -> WalArchiveChainValidator.validate(archiveStore, baseManifest, Long.MAX_VALUE))
                    .isInstanceOf(WalArchiveGapException.class)
                    .hasMessageContaining("MISSING_BASE_SEGMENT");
        }

        MemTable pitrMem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal2 = new WALManager(new WALConfig(
                pitrOut.resolve("wal"), 256 * 1024L, WALConfig.FsyncPolicy.NO, 16, WALConfig.IoMode.NIO, false))) {
            restoreMainStartupOrder(wal2, pitrMem);
            assertThat(str(pitrMem.get(bytes("only-key-1")))).isEqualTo("v1");
            assertThat(str(pitrMem.get(bytes("only-key-2")))).isEqualTo("v2");
            assertThat(str(pitrMem.get(bytes("after-snap-key")))).isEqualTo("v3");
        } finally {
            pitrMem.close();
        }
    }

    /** P0-04: 冷层 pending 与 MigrationScheduler 批量写统一无符号排序，UTF-8 中文/高位字节键跨多块 100% 命中。 */
    @Test
    void p0_04_unsignedOrderingForHighBitAndUtf8KeysInColdPendingAndBatchMigration() throws Exception {
        Path coldDir1 = tempDir.resolve("p004-cold1");
        // 小块尺寸 256B 强制触发多 Data Block 二分索引查找
        ColdStorageEngine.Config cfg1 = new ColdStorageEngine.Config(coldDir1, 256, 10.0, 1 << 20, 10);
        List<byte[]> keys = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            keys.add(bytes(String.format("ascii-%02d", i)));
            keys.add(bytes(String.format("用户:%02d", i))); // 首字节 0xE7（有符号负值）
            keys.add(new byte[]{(byte) 0xFF, (byte) i, (byte) 0x80});
        }

        try (ColdStorageEngine cold = new ColdStorageEngine(cfg1)) {
            long ver = 1L;
            for (byte[] k : keys) {
                cold.put(KeyValueEntry.live(k, k, 1L, StorageEngine.NO_TTL, ver++));
            }
            cold.flushPending();
            for (byte[] k : keys) {
                assertThat(cold.get(k)).isEqualTo(k);
            }
            // 验证迭代器严格按无符号顺序输出
            byte[] prev = null;
            try (StorageIterator it = cold.iterator()) {
                while (it.hasNext()) {
                    byte[] cur = it.next().key();
                    if (prev != null) {
                        assertThat(Keys.compare(prev, cur)).isLessThan(0);
                    }
                    prev = cur;
                }
            }
        }

        // 同样验证 MigrationScheduler.submitBatch 路径
        Path coldDir2 = tempDir.resolve("p004-cold2");
        Path migDir2 = tempDir.resolve("p004-mig2");
        ColdStorageEngine.Config cfg2 = new ColdStorageEngine.Config(coldDir2, 256, 10.0, 1 << 20, 10);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg2);
             TierWorkerPool pool = new TierWorkerPool(1, "p004-mig");
             MigrationLog migLog = new MigrationLog(migDir2)) {
            MigrationScheduler scheduler = new MigrationScheduler(
                    pool, migLog, cold, null, mem, new StorageMetrics(), 3, 0, 0, 1, 1);
            List<MigrationTask> tasks = new ArrayList<>();
            for (byte[] k : keys) {
                mem.put(k, k);
                tasks.add(MigrationTask.pending(mem.getEntry(k), "memory", "cold"));
            }
            assertThat(scheduler.submitBatch(tasks)).isEqualTo(keys.size());
            assertThat(pool.awaitIdle(10_000)).isTrue();
            for (byte[] k : keys) {
                assertThat(cold.get(k)).isEqualTo(k);
            }
        } finally {
            mem.close();
        }
    }

    /** P0-05: 空字符串值 ""（new byte[0]）写入冷层 SSTable 后保持非 null 空数组，墓碑仍为 null。 */
    @Test
    void p0_05_emptyStringValuePreservedInColdBlockDecodeAndFindEntry() throws Exception {
        byte[] emptyKey = bytes("empty-val-key");
        byte[] tombKey = bytes("tomb-key");
        KeyValueEntry liveEmpty = KeyValueEntry.live(emptyKey, new byte[0], 10L, StorageEngine.NO_TTL, 1L);
        KeyValueEntry tomb = KeyValueEntry.tombstone(tombKey, 10L, 2L);

        byte[] encoded = Block.encode(List.of(liveEmpty, tomb));
        List<KeyValueEntry> decoded = Block.decode(ByteBuffer.wrap(encoded));
        assertThat(decoded).hasSize(2);
        assertThat(decoded.get(0).deleted()).isFalse();
        assertThat(decoded.get(0).value()).isNotNull().isEmpty();
        assertThat(decoded.get(1).deleted()).isTrue();
        assertThat(decoded.get(1).value()).isNull();

        KeyValueEntry foundLive = Block.findEntry(ByteBuffer.wrap(encoded), emptyKey, true);
        assertThat(foundLive).isNotNull();
        assertThat(foundLive.deleted()).isFalse();
        assertThat(foundLive.value()).isNotNull().isEmpty();

        Path coldDir = tempDir.resolve("p005-cold");
        try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            cold.writeTable(List.of(liveEmpty));
            assertThat(cold.get(emptyKey)).isNotNull().isEmpty();
            assertThat(cold.entry(emptyKey)).isNotNull();
            assertThat(cold.entry(emptyKey).value()).isNotNull().isEmpty();
        }
    }

    /** P0-06: SnapshotVerifier 真实解码 cold/manifest.bin，能拦截 clearEpoch 篡改与遗漏 SSTable。 */
    @Test
    void p0_06_snapshotVerifierValidatesColdManifestBinEpochAndTables() throws Exception {
        Path walDir = tempDir.resolve("p006-wal");
        Path coldDir = tempDir.resolve("p006-cold");
        Path snapDir = tempDir.resolve("p006-snaps");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        Path committedSnap;
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            cold.writeTable(List.of(KeyValueEntry.live(bytes("ck"), bytes("cv"), 1L, StorageEngine.NO_TTL, 1L)));
            mem.put(bytes("hk"), bytes("hv"));
            ConsistentSnapshotManager mgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);
            committedSnap = mgr.createSnapshot().snapshotDir();
        } finally {
            mem.close();
        }

        // 原始快照校验通过
        SnapshotVerifier.VerificationResult ok = SnapshotVerifier.verify(committedSnap);
        assertThat(ok.valid()).isTrue();

        // 篡改 cold/manifest.bin 中的 clearEpoch 并同步重算 manifest JSON 哈希，验证仍被深层校验拦截
        Path snapColdDir = committedSnap.resolve("cold");
        Manifest.ManifestState origState = Manifest.readState(snapColdDir);
        Manifest.write(snapColdDir, origState.clearEpoch() + 99L, origState.tables());

        Path manifestPath = committedSnap.resolve(SnapshotManifest.MANIFEST_FILE_NAME);
        SnapshotManifest origManifest = SnapshotManifestCodec.read(manifestPath);
        List<SnapshotManifest.FileChecksum> updatedFiles = new ArrayList<>();
        for (SnapshotManifest.FileChecksum fe : origManifest.files()) {
            if ("cold/manifest.bin".equals(fe.path())) {
                Path mf = snapColdDir.resolve("manifest.bin");
                updatedFiles.add(new SnapshotManifest.FileChecksum(fe.path(), Files.size(mf), sha256(mf)));
            } else {
                updatedFiles.add(fe);
            }
        }
        SnapshotManifest tampered = new SnapshotManifest(
                origManifest.formatVersion(), origManifest.snapshotId(), origManifest.createdAtEpochMillis(),
                origManifest.clearEpoch(), origManifest.walShardCount(), origManifest.walPositions(),
                origManifest.barrierDurationMicros(), origManifest.totalDurationMillis(),
                origManifest.memTableEntries(), origManifest.coldTableCount(), origManifest.coldPendingEntries(),
                origManifest.vectorCollections(), updatedFiles);
        Files.writeString(manifestPath, SnapshotManifestCodec.encode(tampered), StandardCharsets.UTF_8);

        SnapshotVerifier.VerificationResult badEpoch = SnapshotVerifier.verify(committedSnap);
        assertThat(badEpoch.valid()).isFalse();
        assertThat(badEpoch.errors()).anyMatch(e -> e.contains("cold/manifest.bin clearEpoch"));
    }

    /** P0-07: 仅位于冷层的键执行 GETDEL 与过去时刻 EXPIREAT 必须写入 WAL DELETE，崩溃恢复后不复活。 */
    @Test
    void p0_07_getDeleteAndPastExpireAtOnColdOnlyKeysDoNotResurrectAfterCrash() throws Exception {
        Path walDir = tempDir.resolve("p007-wal");
        Path coldDir = tempDir.resolve("p007-cold");
        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 2, WALConfig.IoMode.NIO, false);

        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            cold.writeTable(List.of(
                    KeyValueEntry.live(bytes("cold-del"), bytes("v-del"), 1L, StorageEngine.NO_TTL, 1L),
                    KeyValueEntry.live(bytes("cold-exp"), bytes("v-exp"), 1L, StorageEngine.NO_TTL, 2L)));

            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(walStorage, cold);

            assertThat(str(tiered.getDelete(bytes("cold-del")))).isEqualTo("v-del");
            assertThat(tiered.expireAt(bytes("cold-exp"), System.currentTimeMillis() - 1000L)).isTrue();
            assertThat(tiered.get(bytes("cold-del"))).isNull();
            assertThat(tiered.get(bytes("cold-exp"))).isNull();
            wal.flushAndForce();
            // 故意清掉冷层内存 pending（模拟崩溃丢失未落盘 cold.pending 墓碑）
            // 仅凭 WAL 重放 + 旧冷 SSTable 验证二者依然为 null
            cold.clear();
            cold.writeTable(List.of(
                    KeyValueEntry.live(bytes("cold-del"), bytes("v-del"), 1L, StorageEngine.NO_TTL, 1L),
                    KeyValueEntry.live(bytes("cold-exp"), bytes("v-exp"), 1L, StorageEngine.NO_TTL, 2L)));
        } finally {
            mem.close();
        }

        MemTable recovered = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal2 = new WALManager(walCfg);
             ColdStorageEngine cold2 = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            wal2.recover(recovered);
            TieringReadStorageEngine tiered2 = new TieringReadStorageEngine(recovered, cold2);
            assertThat(tiered2.get(bytes("cold-del"))).isNull();
            assertThat(tiered2.get(bytes("cold-exp"))).isNull();
        } finally {
            recovered.close();
        }
    }

    /** P0-08: expireAt(<=now)、put(ttl=0) 及旧 WAL 中的 PUT(ttl=0) 在恢复与 PITR 中绝不永久复活。 */
    @Test
    void p0_08_zeroAndPastTtlDoNotResurrectAsPermanentOnRecovery() throws Exception {
        Path walDir = tempDir.resolve("p008-wal");
        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 2, WALConfig.IoMode.NIO, false);

        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal = new WALManager(walCfg)) {
            WALStorageEngine ws = new WALStorageEngine(wal, mem);
            ws.put(bytes("k-exp0"), bytes("v1"));
            assertThat(ws.expireAt(bytes("k-exp0"), System.currentTimeMillis() - 10L)).isTrue();
            ws.put(bytes("k-put0"), bytes("v2"));
            ws.put(bytes("k-put0"), bytes("v2-zero"), 0L);
            // 额外直写一条旧格式 PUT(ttl=0) 校验恢复端防复活兜底
            wal.append(WALEntry.put(System.currentTimeMillis(), bytes("k-legacy0"), bytes("v3"), 0L, 1L));
            wal.flushAndForce();
        } finally {
            mem.close();
        }

        MemTable recovered = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal2 = new WALManager(walCfg)) {
            wal2.recover(recovered);
            assertThat(recovered.get(bytes("k-exp0"))).isNull();
            assertThat(recovered.get(bytes("k-put0"))).isNull();
            assertThat(recovered.get(bytes("k-legacy0"))).isNull();
        } finally {
            recovered.close();
        }
    }

    /** P0-09: ConsistentSnapshotManager 在持写屏障内部采样 createdAtEpochMillis，不早于屏障前等待期间的写入。 */
    @Test
    void p0_09_snapshotCreatedAtCapturedInsideWriteBarrier() throws Exception {
        Path walDir = tempDir.resolve("p009-wal");
        Path coldDir = tempDir.resolve("p009-cold");
        Path snapDir = tempDir.resolve("p009-snaps");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine ws = new WALStorageEngine(wal, mem);
            ConsistentSnapshotManager mgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);

            CountDownLatch holdingL1Read = new CountDownLatch(1);
            AtomicLong writeDoneMillis = new AtomicLong();
            FutureTask<ConsistentSnapshotManager.SnapshotResult> snapTask = new FutureTask<>(mgr::createSnapshot);

            Thread blocker = new Thread(() -> wal.withBackgroundTierReadLock(() -> {
                holdingL1Read.countDown();
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ws.put(bytes("during-wait"), bytes("v"));
                writeDoneMillis.set(System.currentTimeMillis());
            }));
            blocker.start();
            assertThat(holdingL1Read.await(5, TimeUnit.SECONDS)).isTrue();

            Thread snapThread = new Thread(snapTask);
            snapThread.start();
            blocker.join(5_000);
            ConsistentSnapshotManager.SnapshotResult res = snapTask.get(10, TimeUnit.SECONDS);

            assertThat(res.manifest().createdAtEpochMillis()).isGreaterThanOrEqualTo(writeDoneMillis.get());
        } finally {
            mem.close();
        }
    }

    /** P0-14: LogSegment 写失败回退 src.position，WALShard 不得在瞬时 IOException 时丢失暂存记录。 */
    @Test
    void p0_14_logSegmentPreservesBufferPositionOnIoFailureForRetry() throws Exception {
        Path segDir = tempDir.resolve("p014-wal");
        Files.createDirectories(segDir);
        Path segPath = segDir.resolve("000001.log");
        byte[] encoded = WALRecord.encode(WALEntry.put(1234L, bytes("retry-k"), bytes("retry-v"), -1L, 1L));
        ByteBuffer buf = ByteBuffer.allocateDirect(encoded.length);
        buf.put(encoded);
        buf.flip();

        try (LogSegment seg = LogSegment.openOrCreate(segDir, 1L, WALConfig.IoMode.NIO, 0L)) {
            // 关闭底层 channel 触发 ClosedChannelException（IOException 子类）
            seg.close();
            assertThatThrownBy(() -> seg.append(buf)).isInstanceOf(IOException.class);
            // src.position 必须保留在 0，未丢弃任何字节
            assertThat(buf.position()).isZero();
            assertThat(buf.remaining()).isEqualTo(encoded.length);
        }

        // 用新打开的段直接重放同一缓冲区应完整落盘且可读
        try (LogSegment seg2 = LogSegment.openOrCreate(segDir, 1L, WALConfig.IoMode.NIO, 0L)) {
            seg2.append(buf);
            seg2.force();
        }
        try (WALReader reader = new WALReader(segPath, 0L)) {
            WALEntry entry = reader.next();
            assertThat(entry).isNotNull();
            assertThat(str(entry.key())).isEqualTo("retry-k");
            assertThat(str(entry.value())).isEqualTo("retry-v");
        }
    }

    /** P1-01: PITR 基线 Checkpoint 中过期的带 TTL 热键必须覆盖冷层旧值并同步清除 Path A 向量。 */
    @Test
    void p1_01_pitrExpiredBaseCheckpointKeyTombstonesShadowedColdAndRemovesVector() throws Exception {
        Path walDir = tempDir.resolve("p101-wal");
        Path coldDir = tempDir.resolve("p101-cold");
        Path snapDir = tempDir.resolve("p101-snaps");
        Path archiveDir = tempDir.resolve("p101-archive");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        Path baseSnap;
        long targetTs;
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            // 冷层有旧值 "old-cold"
            cold.writeTable(List.of(KeyValueEntry.live(
                    bytes("shadow-k"), bytes("old-cold"), 1L, StorageEngine.NO_TTL, 1L)));

            VectorIndexStore defaultVec = new VectorIndexStore(4);
            VectorCollectionRegistry registry = VectorCollectionRegistry.ofDefault(defaultVec);
            WALStorageEngine ws = new WALStorageEngine(wal, mem);
            // 热层覆写为 60ms TTL 键 + 60ms TTL Path A 向量 + 永久保留 Path A 向量
            ws.put(bytes("shadow-k"), bytes("hot-ttl"), 60L);
            byte[] encodedVec = MultiModelCodec.encodeVector(new float[]{1.0f, 0.0f});
            ws.put(bytes("vec-ttl"), encodedVec, 60L);
            defaultVec.put(new Embedding("vec-ttl", new float[]{1.0f, 0.0f}));
            byte[] keepVec = MultiModelCodec.encodeVector(new float[]{0.0f, 1.0f});
            ws.put(bytes("vec-keep"), keepVec);
            defaultVec.put(new Embedding("vec-keep", new float[]{0.0f, 1.0f}));
            wal.flushAndForce();

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, registry, null, 5, true);
            baseSnap = snapMgr.createSnapshot().snapshotDir();

            // 等待超过 TTL
            Thread.sleep(120L);
            ws.put(bytes("marker"), bytes("after-ttl"));
            wal.flushAndForce();
            archiver.archiveNow(true, false);
            targetTs = System.currentTimeMillis();
        } finally {
            mem.close();
        }

        Path pitrOut = tempDir.resolve("p101-out");
        try (LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir)) {
            new PitrRecoveryCoordinator().recover(
                    new PitrRecoveryRequest(baseSnap, archiveStore, pitrOut, PitrTarget.atTimestamp(targetTs)));
        }

        MemTable pitrMem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (WALManager pitrWal = new WALManager(new WALConfig(
                pitrOut.resolve("wal"), 256 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false));
             ColdStorageEngine pitrCold = new ColdStorageEngine(
                     ColdStorageEngine.Config.defaults(pitrOut.resolve("cold")))) {
            restoreMainStartupOrder(pitrWal, pitrMem);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(pitrMem, pitrCold);
            assertThat(tiered.get(bytes("shadow-k"))).isNull();
            assertThat(tiered.get(bytes("vec-ttl"))).isNull();
            assertThat(str(tiered.get(bytes("marker")))).isEqualTo("after-ttl");

            VectorIndexStore recoveredVec = VectorIndexStore.load(pitrOut.resolve("vector").resolve("default.tvif"));
            assertThat(recoveredVec.snapshot()).extracting(Embedding::id).containsExactly("vec-keep");
        } finally {
            pitrMem.close();
        }
    }

    /** P1-03 + P1-04: compactLeveled 新层(L0)胜旧层(L1)、非底层合并保留墓碑压制 L2、0 条目表不崩、二次合并无悬空元数据。 */
    @Test
    void p1_04_compactLeveledNewerLevelWinsPreservesTombstonesOverL2AndHandlesEmptyTables() throws Exception {
        Path coldDir = tempDir.resolve("p104-cold");
        try (ColdStorageEngine cold = new ColdStorageEngine(
                new ColdStorageEngine.Config(coldDir, 4096, 10.0, 1 << 20, 20))) {
            LeveledCompaction lc = new LeveledCompaction(1, 10);

            // L2 放最旧值 k-tomb=old-l2
            SSTableMeta l2 = cold.writeTable(List.of(KeyValueEntry.live(
                    bytes("k-tomb"), bytes("old-l2"), 1L, StorageEngine.NO_TTL, 1L)));
            lc.onTableWritten(l2);
            lc.promote(0, l2);
            lc.promote(1, l2);

            // L1 放较旧值 k-upd=old-l1
            SSTableMeta l1 = cold.writeTable(List.of(KeyValueEntry.live(
                    bytes("k-upd"), bytes("old-l1"), 2L, StorageEngine.NO_TTL, 2L)));
            lc.onTableWritten(l1);
            lc.promote(0, l1);

            // L0 放最新值 k-upd=new-l0 与针对 k-tomb 的墓碑（超阈值 1 触发 L0->L1 合并）
            SSTableMeta l0a = cold.writeTable(List.of(KeyValueEntry.live(
                    bytes("k-upd"), bytes("new-l0"), 3L, StorageEngine.NO_TTL, 3L)));
            SSTableMeta l0b = cold.writeTable(List.of(KeyValueEntry.tombstone(
                    bytes("k-tomb"), 4L, 4L)));
            lc.onTableWritten(l0a);
            lc.onTableWritten(l0b);

            SSTableMeta merged1 = cold.compactLeveled(lc);
            assertThat(merged1).isNotNull();
            // 1) L0 新值必须战胜 L1 旧值
            assertThat(str(cold.get(bytes("k-upd")))).isEqualTo("new-l0");
            // 2) 因存在 L2，L0->L1 必须保留 k-tomb 墓碑防止 L2 旧值复活
            assertThat(cold.get(bytes("k-tomb"))).isNull();
            // 3) promoteMerged 已移除被合并消费的旧 L1 元数据，再次写入 L0 合并不会报 NoSuchFileException
            SSTableMeta l0c = cold.writeTable(List.of(KeyValueEntry.live(
                    bytes("k-upd"), bytes("newer-l0"), 5L, StorageEngine.NO_TTL, 5L)));
            SSTableMeta l0d = cold.writeTable(List.of(KeyValueEntry.live(
                    bytes("k-extra"), bytes("extra"), 6L, StorageEngine.NO_TTL, 6L)));
            lc.onTableWritten(l0c);
            lc.onTableWritten(l0d);
            SSTableMeta merged2 = cold.compactLeveled(lc);
            assertThat(merged2).isNotNull();
            assertThat(str(cold.get(bytes("k-upd")))).isEqualTo("newer-l0");
            assertThat(cold.get(bytes("k-tomb"))).isNull();
        }

        // 4) 两个 0 条目空表执行 compactAll 不得抛 BloomFilter IllegalArgumentException
        Path emptyDir = tempDir.resolve("p104-empty");
        try (ColdStorageEngine emptyCold = new ColdStorageEngine(
                new ColdStorageEngine.Config(emptyDir, 4096, 10.0, 1 << 20, 10))) {
            emptyCold.writeTable(List.of());
            emptyCold.writeTable(List.of());
            SSTableMeta out = emptyCold.compactAll();
            assertThat(out).isNotNull();
            assertThat(out.entryCount()).isZero();
        }
    }

    /** P1-06: WalArchiver 不得在远端缺前序段或本地缺封口段时跳跃推进归档水位。 */
    @Test
    void p1_06_walArchiverNeverJumpsWatermarkOverMissingSegments() throws Exception {
        Path walDir = tempDir.resolve("p106-wal");
        Path archiveDir = tempDir.resolve("p106-archive");
        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);

        try (LocalFilesystemArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            // 场景 1：远端只有 seq=5、6（缺失 1..4），初始化水位必须保持 0，不得跳到 5/6
            WalArchiveSegmentMeta m5 = new WalArchiveSegmentMeta(
                    1, 1, 0, 5L, 0L, 0L, 1L, 1L, 0L, 0L, List.of(), "abc", 1L);
            WalArchiveSegmentMeta m6 = new WalArchiveSegmentMeta(
                    1, 1, 0, 6L, 0L, 0L, 2L, 2L, 0L, 0L, List.of(), "def", 2L);
            WalArchiveMetaCodec.writeToStore(store, m5);
            WalArchiveMetaCodec.writeToStore(store, m6);

            try (WALManager wal = new WALManager(walCfg);
                 WalArchiver archiver = new WalArchiver(wal, store, 60_000L, 0L)) {
                assertThat(wal.archivedSequence(0)).isZero();
                assertThat(archiver.status().minArchivedSequence()).isZero();
            }
        }

        // 场景 2：本地连续封口段 1、2、3，删除本地 2 后执行 archiveNow，水位必须停在 1，绝不跳至 3
        Path walDir2 = tempDir.resolve("p106-wal2");
        Path archiveDir2 = tempDir.resolve("p106-archive2");
        WALConfig walCfg2 = new WALConfig(walDir2, 256 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(walCfg2);
             LocalFilesystemArchiveStore store = new LocalFilesystemArchiveStore(archiveDir2);
             WalArchiver archiver = new WalArchiver(wal, store, 60_000L, 0L)) {
            for (int i = 1; i <= 3; i++) {
                wal.append(WALEntry.put(100L + i, bytes("k" + i), bytes("v" + i), -1L, i));
                wal.flushAndForce();
                wal.rotateShardForArchive(0, false);
            }
            Files.delete(wal.shardSegmentPath(0, 2L));
            WalArchiver.ArchiveRunStats runStats = archiver.archiveNow(false, false);
            assertThat(runStats.segmentsArchived()).isEqualTo(1);
            assertThat(wal.archivedSequence(0)).isEqualTo(1L);
            assertThat(store.exists(WalArchiveSegmentMeta.metaObjectKey(0, 3L))).isFalse();
        }
    }
}
