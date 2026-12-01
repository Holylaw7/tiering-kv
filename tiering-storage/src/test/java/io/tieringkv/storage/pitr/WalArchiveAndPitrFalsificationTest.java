package io.tieringkv.storage.pitr;

import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.archive.ArchiveConflictException;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.WalArchiveMetaCodec;
import io.tieringkv.storage.archive.WalArchiveGapException;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 4 K3-2（ADR-0377）WAL 连续归档与内核 PITR 证伪测试矩阵：
 * 覆盖多分片完整 PITR 时间线（热/冷/TTL/Typed 向量/多集合向量/FLUSHALL）、
 * 断链与篡改 Fail-Closed、隔离目录校验、归档水位防 FLUSHALL 抢删及预分配零尾剥离。
 */
class WalArchiveAndPitrFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void fullPitrTimelineRecoversExactStatesAcrossT1T2FlushAllAndLatest() throws Exception {
        Path walDir = tempDir.resolve("live-wal");
        Path coldDir = tempDir.resolve("live-cold");
        Path snapDir = tempDir.resolve("live-snaps");
        Path archiveDir = tempDir.resolve("archive");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO,
                4, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));

        Path baseSnapDir;
        long t1;
        long t2;
        long t3;
        long t4;

        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {

            VectorIndexStore defaultVec = new VectorIndexStore(4);
            VectorCollectionRegistry vecRegistry = VectorCollectionRegistry.ofDefault(defaultVec);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            VectorIndexSyncStorageEngine engine = new VectorIndexSyncStorageEngine(tiered, defaultVec);

            // 初始基线数据：冷层 3 键 + 热层 1 键 + 路径 A Typed 向量 + 路径 B 多集合向量
            engine.put(bytes("cold-keep"), bytes("c0"));
            engine.put(bytes("cold-to-del"), bytes("c-del"));
            engine.put(bytes("cold-to-overwrite"), bytes("c-old"));
            FlushManager.flush(mem, wal, cold);
            assertThat(cold.tablesSnapshot()).isNotEmpty();

            engine.put(bytes("hot-base"), bytes("v0"));
            engine.put(bytes("vec-base"), MultiModelCodec.encodeVector(new float[]{1.0f, 0.0f}));
            vecRegistry.put("catalog", new Embedding("cat-base", new float[]{0.0f, 1.0f}));

            // 拍基线一致快照
            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, vecRegistry, null, 5, true);
            ConsistentSnapshotManager.SnapshotResult baseSnap = snapMgr.createSnapshot();
            baseSnapDir = baseSnap.snapshotDir();
            assertThat(SnapshotVerifier.verify(baseSnapDir).valid()).isTrue();

            Thread.sleep(30L);

            // 批次 A (T1): 新增热键 + 短 TTL 键 (120ms) + Typed KV 向量 + 路径 B 非 WAL 向量
            engine.put(bytes("k-t1"), bytes("a1"));
            engine.put(bytes("ttl-key"), bytes("short-lived"), 120L);
            engine.put(bytes("vec-t1"), MultiModelCodec.encodeVector(new float[]{2.0f, 0.0f}));
            vecRegistry.put("catalog", new Embedding("cat-post-snap", new float[]{9.0f, 9.0f}));
            wal.flushAndForce();
            t1 = System.currentTimeMillis();
            archiver.archiveNow(true, true);

            // 等待 ttl-key 过期后写入批次 B (T2): 删除冷键、覆盖冷键、覆盖热键、删除基线向量
            Thread.sleep(160L);
            engine.delete(bytes("cold-to-del"));
            engine.put(bytes("cold-to-overwrite"), bytes("c-new"));
            engine.put(bytes("k-t1"), bytes("a2"));
            engine.delete(bytes("vec-base"));
            wal.flushAndForce();
            t2 = System.currentTimeMillis();
            archiver.archiveNow(true, true);

            Thread.sleep(30L);

            // T3: 触发全局 FLUSHALL (CLEAR_ALL epoch=1)
            engine.clear();
            t3 = System.currentTimeMillis();
            archiver.archiveNow(true, true);

            Thread.sleep(30L);

            // 批次 C (T4): FLUSHALL 之后的新写入
            engine.put(bytes("post-clear-key"), bytes("pc1"));
            engine.put(bytes("vec-post"), MultiModelCodec.encodeVector(new float[]{3.0f, 0.0f}));
            wal.flushAndForce();
            t4 = System.currentTimeMillis();
            archiver.archiveNow(true, true);
        } finally {
            mem.close();
        }

        PitrRecoveryCoordinator pitr = new PitrRecoveryCoordinator();
        try (LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir)) {
            // 1) 恢复至 T1（含未过期 ttl-key、原始冷键、vec-base + vec-t1、catalog 停留基线切面）
            Path targetT1 = tempDir.resolve("recover-t1");
            PitrRecoveryReport r1 = pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, targetT1, PitrTarget.atTimestamp(t1)));
            assertThat(r1.effectiveClearEpoch()).isZero();
            assertThat(r1.clearBarriersCrossed()).isZero();
            assertThat(r1.vectorScope()).isEqualTo(PitrRecoveryReport.VECTOR_SCOPE);
            assertThat(Files.isRegularFile(targetT1.resolve(PitrRecoveryReport.REPORT_FILE_NAME))).isTrue();
            verifyRecoveredEngineAtClock(targetT1, t1, (engine, defaultVec, registry) -> {
                assertThat(str(engine.get(bytes("hot-base")))).isEqualTo("v0");
                assertThat(str(engine.get(bytes("cold-keep")))).isEqualTo("c0");
                assertThat(str(engine.get(bytes("cold-to-del")))).isEqualTo("c-del");
                assertThat(str(engine.get(bytes("cold-to-overwrite")))).isEqualTo("c-old");
                assertThat(str(engine.get(bytes("k-t1")))).isEqualTo("a1");
                assertThat(str(engine.get(bytes("ttl-key")))).isEqualTo("short-lived");
                assertThat(engine.get(bytes("post-clear-key"))).isNull();
                assertThat(defaultVec.snapshot()).extracting(Embedding::id)
                        .containsExactlyInAnyOrder("vec-base", "vec-t1");
                assertThat(registry.collection("catalog").snapshot()).extracting(Embedding::id)
                        .containsExactly("cat-base");
            });

            // 2) 恢复至 T2（cold-to-del 不复活、cold-to-overwrite=c-new、ttl-key 已过期、vec-base 已删）
            Path targetT2 = tempDir.resolve("recover-t2");
            PitrRecoveryReport r2 = pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, targetT2, PitrTarget.atTimestamp(t2)));
            assertThat(r2.effectiveClearEpoch()).isZero();
            verifyRecoveredEngineAtClock(targetT2, t2, (engine, defaultVec, registry) -> {
                assertThat(str(engine.get(bytes("hot-base")))).isEqualTo("v0");
                assertThat(str(engine.get(bytes("cold-keep")))).isEqualTo("c0");
                assertThat(engine.get(bytes("cold-to-del"))).isNull();
                assertThat(str(engine.get(bytes("cold-to-overwrite")))).isEqualTo("c-new");
                assertThat(str(engine.get(bytes("k-t1")))).isEqualTo("a2");
                assertThat(engine.get(bytes("ttl-key"))).isNull();
                assertThat(engine.get(bytes("post-clear-key"))).isNull();
                assertThat(defaultVec.snapshot()).extracting(Embedding::id)
                        .containsExactly("vec-t1");
            });

            // 3) 恢复至 T3（跨越 FLUSHALL：全部热/冷 KV 与 Typed 向量清零，路径 B catalog 保留基线）
            Path targetT3 = tempDir.resolve("recover-t3");
            PitrRecoveryReport r3 = pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, targetT3, PitrTarget.atTimestamp(t3)));
            assertThat(r3.effectiveClearEpoch()).isEqualTo(1L);
            assertThat(r3.clearBarriersCrossed()).isEqualTo(1);
            assertThat(r3.recoveredHotKeys()).isZero();
            verifyRecoveredEngineAtClock(targetT3, t3, (engine, defaultVec, registry) -> {
                assertThat(engine.get(bytes("hot-base"))).isNull();
                assertThat(engine.get(bytes("cold-keep"))).isNull();
                assertThat(engine.get(bytes("k-t1"))).isNull();
                assertThat(engine.get(bytes("post-clear-key"))).isNull();
                assertThat(defaultVec.size()).isZero();
                assertThat(registry.collection("catalog").snapshot()).extracting(Embedding::id)
                        .containsExactly("cat-base");
            });

            // 4) 恢复至 T4 / LATEST（仅包含 FLUSHALL 后新写键值与向量）
            Path targetLatest = tempDir.resolve("recover-latest");
            PitrRecoveryReport rLatest = pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, targetLatest, PitrTarget.latest()));
            assertThat(rLatest.effectiveClearEpoch()).isEqualTo(1L);
            assertThat(rLatest.targetTimestampMillis()).isGreaterThanOrEqualTo(t4);
            verifyRecoveredEngineAtClock(targetLatest, Math.max(System.currentTimeMillis(), t4),
                    (engine, defaultVec, registry) -> {
                        assertThat(engine.get(bytes("hot-base"))).isNull();
                        assertThat(engine.get(bytes("cold-keep"))).isNull();
                        assertThat(str(engine.get(bytes("post-clear-key")))).isEqualTo("pc1");
                        assertThat(defaultVec.snapshot()).extracting(Embedding::id)
                                .containsExactly("vec-post");
                        assertThat(registry.collection("catalog").snapshot()).extracting(Embedding::id)
                                .containsExactly("cat-base");
                    });
        }
    }

    @Test
    void failClosedOnSegmentGapChecksumTamperTargetBeforeBaseAndUnsafeTargetDir() throws Exception {
        Path walDir = tempDir.resolve("gap-wal");
        Path coldDir = tempDir.resolve("gap-cold");
        Path snapDir = tempDir.resolve("gap-snaps");
        Path archiveDir = tempDir.resolve("gap-archive");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO,
                4, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(16 * 1024 * 1024));
        Path baseSnapDir;
        long baseCreatedAt;

        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            walStorage.put(bytes("k0"), bytes("v0"));

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);
            ConsistentSnapshotManager.SnapshotResult base = snapMgr.createSnapshot();
            baseSnapDir = base.snapshotDir();
            baseCreatedAt = base.manifest().createdAtEpochMillis();

            // 连续产出 3 轮归档段（seq 1, 2, 3）
            for (int round = 1; round <= 3; round++) {
                Thread.sleep(10L);
                for (int k = 0; k < 16; k++) {
                    walStorage.put(bytes("key-" + round + "-" + k), bytes("val-" + round));
                }
                wal.flushAndForce();
                archiver.archiveNow(true, true);
            }
        } finally {
            mem.close();
        }

        PitrRecoveryCoordinator pitr = new PitrRecoveryCoordinator();
        try (LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir)) {
            // 1) 删除 shard-02 中间段 000002.meta.json → 必抛 WalArchiveGapException 且精确报告 shard=2 seq=2
            String gapMetaKey = WalArchiveSegmentMeta.metaObjectKey(2, 2L);
            byte[] savedMeta = Files.readAllBytes(archiveDir.resolve(gapMetaKey));
            archiveStore.deleteObject(gapMetaKey);

            Path gapTarget = tempDir.resolve("out-gap");
            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, gapTarget, PitrTarget.latest())))
                    .isInstanceOf(WalArchiveGapException.class)
                    .satisfies(ex -> {
                        WalArchiveGapException gapEx = (WalArchiveGapException) ex;
                        assertThat(gapEx.gaps()).anyMatch(g ->
                                g.shardId() == 2 && g.fromSequence() == 2L && g.toSequence() == 2L);
                    });
            assertThat(Files.exists(gapTarget)).isFalse();
            Files.write(archiveDir.resolve(gapMetaKey), savedMeta);

            // 2) 删除 shard-01 000002.log 但保留 meta → 必抛 MISSING_LOG_OBJECT
            String missingLogKey = WalArchiveSegmentMeta.logObjectKey(1, 2L);
            byte[] savedLog = Files.readAllBytes(archiveDir.resolve(missingLogKey));
            archiveStore.deleteObject(missingLogKey);

            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, tempDir.resolve("out-missing-log"), PitrTarget.latest())))
                    .isInstanceOf(WalArchiveGapException.class)
                    .hasMessageContaining("MISSING_LOG_OBJECT");
            Files.write(archiveDir.resolve(missingLogKey), savedLog);

            // 3) 篡改 shard-00 000002.log 1 字节 → 必抛 SEGMENT_CHECKSUM_MISMATCH
            String tamperLogKey = WalArchiveSegmentMeta.logObjectKey(0, 2L);
            Path tamperPath = archiveDir.resolve(tamperLogKey);
            byte[] originalBytes = Files.readAllBytes(tamperPath);
            byte[] tamperedBytes = originalBytes.clone();
            tamperedBytes[0] ^= 0x01;
            Files.write(tamperPath, tamperedBytes);

            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, tempDir.resolve("out-tamper"), PitrTarget.latest())))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("SEGMENT_CHECKSUM_MISMATCH");
            Files.write(tamperPath, originalBytes);

            // 4) 目标时刻早于基线快照 → 明确拒绝 TARGET_BEFORE_BASE_SNAPSHOT
            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, tempDir.resolve("out-before"),
                    PitrTarget.atTimestamp(baseCreatedAt - 1000L))))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("TARGET_BEFORE_BASE_SNAPSHOT");

            // 5) 非空目标目录 → 明确拒绝 TARGET_DIR_NOT_EMPTY
            Path nonEmptyTarget = tempDir.resolve("out-non-empty");
            Files.createDirectories(nonEmptyTarget);
            Files.writeString(nonEmptyTarget.resolve("existing.txt"), "keep", StandardCharsets.UTF_8);
            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, nonEmptyTarget, PitrTarget.latest())))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("TARGET_DIR_NOT_EMPTY");

            // 6) 与基线/归档/活跃目录重叠 → 明确拒绝 TARGET_DIR_OVERLAPS_SOURCE
            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, baseSnapDir.resolve("nested"), PitrTarget.latest())))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("TARGET_DIR_OVERLAPS_SOURCE");
            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, archiveDir.resolve("nested"), PitrTarget.latest())))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("TARGET_DIR_OVERLAPS_SOURCE");
            assertThatThrownBy(() -> pitr.recover(new PitrRecoveryRequest(
                    baseSnapDir, archiveStore, walDir, PitrTarget.latest(), Set.of(walDir))))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("TARGET_DIR_OVERLAPS_SOURCE");
        }
    }

    @Test
    void archiveWatermarkPreventsFlushAllFromPruningUnarchivedSegments() throws Exception {
        Path walDir = tempDir.resolve("guard-wal");
        Path archiveDir = tempDir.resolve("guard-archive");
        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO,
                2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(16 * 1024 * 1024));

        try (WALManager wal = new WALManager(walCfg);
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);

            // 写入并滚动生成 2 个尚未归档的封闭段（seq=1, seq=2），当前活跃段为 seq=3
            for (int r = 1; r <= 2; r++) {
                for (int k = 0; k < 10; k++) {
                    walStorage.put(bytes("g-" + r + "-" + k), bytes("v-" + r));
                }
                wal.flushAndForce();
                wal.rotate();
            }
            assertThat(wal.listSealedSegments(0)).containsExactly(1L, 2L);
            assertThat(wal.listSealedSegments(1)).containsExactly(1L, 2L);

            // 在归档尚未执行期间触发 FLUSHALL：归档水位守卫必须阻止 pruneSegmentsBefore 误删 seq=1,2
            walStorage.clear();
            assertThat(Files.exists(wal.shardSegmentPath(0, 1L))).isTrue();
            assertThat(Files.exists(wal.shardSegmentPath(0, 2L))).isTrue();
            assertThat(Files.exists(wal.shardSegmentPath(1, 1L))).isTrue();
            assertThat(Files.exists(wal.shardSegmentPath(1, 2L))).isTrue();

            // 补跑归档：所有封闭段安全进入 ArchiveStore，且水位推进后自动补清旧段
            WalArchiver.ArchiveRunStats stats = archiver.archiveNow(true, true);
            assertThat(stats.segmentsArchived()).isEqualTo(6);
            assertThat(wal.archivedSequence(0)).isGreaterThanOrEqualTo(3L);
            assertThat(wal.archivedSequence(1)).isGreaterThanOrEqualTo(3L);
            assertThat(archiveStore.exists(WalArchiveSegmentMeta.metaObjectKey(0, 1L))).isTrue();
            assertThat(archiveStore.exists(WalArchiveSegmentMeta.metaObjectKey(0, 2L))).isTrue();
            assertThat(archiveStore.exists(WalArchiveSegmentMeta.metaObjectKey(1, 1L))).isTrue();
            assertThat(archiveStore.exists(WalArchiveSegmentMeta.metaObjectKey(1, 2L))).isTrue();
            // 归档完成后，先前因守卫暂留的 pre-FLUSHALL 旧段（seq 1,2）已被安全补清
            assertThat(Files.exists(wal.shardSegmentPath(0, 1L))).isFalse();
            assertThat(Files.exists(wal.shardSegmentPath(0, 2L))).isFalse();
        } finally {
            mem.close();
        }
    }

    @Test
    void preallocateZeroTailIsStrippedAndArchiveStoreEnforcesImmutability() throws Exception {
        Path walDir = tempDir.resolve("prealloc-wal");
        Path archiveDir = tempDir.resolve("prealloc-archive");
        // 开启预分配 4 MB 段
        WALConfig walCfg = new WALConfig(walDir, 4L << 20, WALConfig.FsyncPolicy.NO,
                1, WALConfig.IoMode.NIO, true);
        MemTable mem = MemTable.create(new MemoryManager(8 * 1024 * 1024));

        try (WALManager wal = new WALManager(walCfg);
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            walStorage.put(bytes("small-1"), bytes("v1"));
            walStorage.put(bytes("small-2"), bytes("v2"));
            wal.flushAndForce();

            Path liveSeg1 = wal.shardSegmentPath(0, 1L);
            assertThat(Files.size(liveSeg1)).isGreaterThanOrEqualTo(4L << 20);

            WalArchiver.ArchiveRunStats stats = archiver.archiveNow(true, false);
            assertThat(stats.segmentsArchived()).isEqualTo(1);
            assertThat(stats.bytesArchived()).isLessThan(1024L);

            WalArchiveSegmentMeta meta = WalArchiveMetaCodec.readFromStore(
                    archiveStore, WalArchiveSegmentMeta.metaObjectKey(0, 1L));
            assertThat(meta.recordCount()).isEqualTo(2L);
            assertThat(meta.logicalBytes()).isEqualTo(stats.bytesArchived());
            assertThat(Files.size(archiveDir.resolve(meta.logObjectKey()))).isEqualTo(meta.logicalBytes());

            // 不可变对象语义校验：相同 SHA-256 重复写入幂等成功，不同内容抛 ArchiveConflictException
            byte[] payload = bytes("immutable-payload");
            String sha = sha256(payload);
            archiveStore.putObject("wal/custom/test.bin", new ByteArrayInputStream(payload), payload.length, sha);
            archiveStore.putObject("wal/custom/test.bin", new ByteArrayInputStream(payload), payload.length, sha);

            byte[] conflicting = bytes("conflicting-payload");
            assertThatThrownBy(() -> archiveStore.putObject(
                    "wal/custom/test.bin", new ByteArrayInputStream(conflicting),
                    conflicting.length, sha256(conflicting)))
                    .isInstanceOf(ArchiveConflictException.class);

            // 路径穿越拒绝
            assertThatThrownBy(() -> archiveStore.exists("../escape.log")).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> archiveStore.exists("/abs/path.log")).isInstanceOf(IOException.class);
        } finally {
            mem.close();
        }
    }

    @FunctionalInterface
    private interface RecoveredEngineVerifier {
        void verify(TieringReadStorageEngine engine, VectorIndexStore defaultVec, VectorCollectionRegistry registry)
                throws Exception;
    }

    private static void verifyRecoveredEngineAtClock(
            Path recoveredDataDir, long clockMillis, RecoveredEngineVerifier verifier) throws Exception {
        Path walDir = recoveredDataDir.resolve("wal");
        Path coldDir = recoveredDataDir.resolve("cold");
        Path vecDir = recoveredDataDir.resolve("vector");

        MemTable mem = MemTable.createForTest(() -> clockMillis, new MemoryManager(32 * 1024 * 1024));
        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO,
                4, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
            assertThat(cp).isNotNull();
            // 按恢复目标时刻校验恢复出的 checkpoint 存活条目
            for (var entry : cp.entries()) {
                if (entry.expireTimestamp() >= 0L) {
                    long remaining = entry.expireTimestamp() - clockMillis;
                    if (remaining > 0L) {
                        mem.put(entry.key(), entry.value(), remaining);
                    }
                } else {
                    mem.put(entry.key(), entry.value());
                }
            }
            assertThat(cold.clearEpoch()).isEqualTo(wal.committedClearEpoch());

            TieringReadStorageEngine engine = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            VectorIndexStore defaultVec = Files.isRegularFile(vecDir.resolve("default.vidx"))
                    ? VectorIndexStore.load(vecDir.resolve("default.vidx"))
                    : new VectorIndexStore(6);
            VectorCollectionRegistry registry = VectorCollectionRegistry.loadAll(vecDir);
            verifier.verify(engine, defaultVec, registry);
        } finally {
            mem.close();
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    private static String sha256(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(bytes);
        return HexFormat.of().formatHex(md.digest());
    }
}
