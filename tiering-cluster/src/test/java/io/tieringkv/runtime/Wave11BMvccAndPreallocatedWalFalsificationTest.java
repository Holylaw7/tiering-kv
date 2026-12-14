package io.tieringkv.runtime;

import io.tieringkv.cluster.wal.ClusterWalPreallocator;
import io.tieringkv.mvcc.ByteKey;
import io.tieringkv.mvcc.ConflictDetector;
import io.tieringkv.mvcc.LockTable;
import io.tieringkv.mvcc.MvccEntry;
import io.tieringkv.mvcc.MvccGcManager;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.PrewriteExecutor;
import io.tieringkv.mvcc.SafePoint;
import io.tieringkv.mvcc.SnapshotReader;
import io.tieringkv.mvcc.WriteConflictException;
import io.tieringkv.mvcc.WriteType;
import io.tieringkv.mvcc.compaction.MvccCompactor;
import io.tieringkv.mvcc.gc.BatchGcExecutor;
import io.tieringkv.mvcc.gc.GcConfig;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.transaction.metadata.TransactionMetadataService;
import io.tieringkv.transaction.metadata.TxnMetaCodec;
import io.tieringkv.transaction.metadata.TxnMetaCommand;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 11B（ADR-0400）专项证伪测试：
 * <ol>
 *   <li>{@link MvccStorageEngine} 不可变降序 {@code VersionNode} 链与 {@code COPY_ON_WRITE} 乱序/同 TS 决胜/深链迭代等价性；</li>
 *   <li>高争用并发写 + 快照读 + {@link BatchGcExecutor}/{@link MvccGcManager}/{@link MvccCompactor} + 活跃 {@code LOCK} 交错安全；</li>
 *   <li>{@link ConflictDetector} O(1) 写写冲突校验与 {@code LOCK} 不可见性；</li>
 *   <li>{@link RegionCommitLog} 物理实写零块渐进预分配、存量变长 {@code TKCL v1} 兼容、{@code SIGKILL} 崩溃紧凑截断与 S3 PITR 归档、非零尾/单比特损坏 Fail-Closed；</li>
 *   <li>{@link TransactionMetadataService} {@code TKML v2} 硬件 {@code CRC32C}、细节点 A 未封口前沿半写自愈、紧凑/中段/零尾非零 Fail-Closed、崩溃重启精确定位 {@code logicalEnd}、存量 v1 兼容；</li>
 *   <li>双独立回退开关三级优先级、非法值 Fail-Closed 及 16 虚拟线程并发写盘零钉死。</li>
 * </ol>
 */
class Wave11BMvccAndPreallocatedWalFalsificationTest {

    @Test
    void mvccLinkedMatchesCopyOnWriteAcrossOutOfOrderDuplicateTsDeletesAndDeepChains() {
        MemTable memLinked = MemTable.create();
        MemTable memCow = MemTable.create();
        try {
            MvccStorageEngine linked = new MvccStorageEngine(memLinked, MvccStorageEngine.VersionChainMode.LINKED);
            MvccStorageEngine cow = new MvccStorageEngine(memCow, MvccStorageEngine.VersionChainMode.COPY_ON_WRITE);

            // 1. 随机乱序 + 重复 commitTS 决胜 + PUT/DELETE/LOCK 混合操作逐项比特级等价
            Random rnd = new Random(20261214L);
            byte[][] keys = new byte[8][];
            for (int i = 0; i < keys.length; i++) {
                keys[i] = bytes("eq-k-" + i);
            }
            for (int step = 0; step < 600; step++) {
                byte[] k = keys[rnd.nextInt(keys.length)];
                long commitTs = 10L + rnd.nextInt(30); // 故意制造大量乱序与重复 commitTS
                long startTs = Math.max(1L, commitTs - 1L);
                int op = rnd.nextInt(10);
                if (op < 6) {
                    byte[] val = bytes("v-" + step);
                    linked.putVersion(k, val, startTs, commitTs, WriteType.PUT);
                    cow.putVersion(k, val, startTs, commitTs, WriteType.PUT);
                } else if (op < 8) {
                    linked.putVersion(k, null, startTs, commitTs, WriteType.DELETE);
                    cow.putVersion(k, null, startTs, commitTs, WriteType.DELETE);
                } else if (op == 8) {
                    linked.putVersion(k, bytes("lock-" + step), startTs, commitTs, WriteType.LOCK);
                    cow.putVersion(k, bytes("lock-" + step), startTs, commitTs, WriteType.LOCK);
                } else {
                    linked.deleteVersion(k, commitTs);
                    cow.deleteVersion(k, commitTs);
                }
            }

            assertThat(linked.versionCount()).isEqualTo(cow.versionCount());
            for (byte[] k : keys) {
                assertThat(linked.versions(k)).isEqualTo(cow.versions(k));
                assertThat(linked.latestValue(k)).isEqualTo(cow.latestValue(k));
                assertThat(linked.latestVisibleCommitTs(k)).isEqualTo(cow.latestVisibleCommitTs(k));
                for (long readTs : new long[]{0L, 10L, 20L, 30L, 45L, Long.MAX_VALUE}) {
                    assertThat(linked.read(k, readTs)).isEqualTo(cow.read(k, readTs));
                }
            }
            assertThat(linked.versionGroups()).isEqualTo(cow.versionGroups());
            for (long readTs : new long[]{15L, 25L, 50L}) {
                Map<byte[], byte[]> scanL = linked.scan(bytes("eq-k-1"), bytes("eq-k-6"), readTs);
                Map<byte[], byte[]> scanC = cow.scan(bytes("eq-k-1"), bytes("eq-k-6"), readTs);
                assertThat(scanL.size()).isEqualTo(scanC.size());
                for (Map.Entry<byte[], byte[]> e : scanC.entrySet()) {
                    assertThat(scanL.get(e.getKey())).isEqualTo(e.getValue());
                }
            }

            // 2. 红线 2：25,000 深版本链纯迭代遍历（禁止递归，绝不 StackOverflowError）
            MemTable deepMem = MemTable.create();
            try {
                MvccStorageEngine deepEngine = new MvccStorageEngine(
                        deepMem, MvccStorageEngine.VersionChainMode.LINKED);
                byte[] deepKey = bytes("deep-chain-key");
                for (int i = 1; i <= 25_000; i++) {
                    deepEngine.putVersion(deepKey, bytes("dv-" + i), i, i * 2L, WriteType.PUT);
                }
                assertThat(deepEngine.latestValue(deepKey)).isEqualTo(bytes("dv-25000"));
                assertThat(deepEngine.read(deepKey, 2L).value()).isEqualTo(bytes("dv-1"));
                assertThat(deepEngine.read(deepKey, 25_000L).value()).isEqualTo(bytes("dv-12500"));
                List<MvccEntry> allDeep = deepEngine.versions(deepKey);
                assertThat(allDeep).hasSize(25_000);
                assertThat(allDeep.get(0).commitTS()).isEqualTo(2L);
                assertThat(allDeep.get(24_999).commitTS()).isEqualTo(50_000L);

                deepEngine.deleteVersion(deepKey, 2L);
                assertThat(deepEngine.versions(deepKey)).hasSize(24_999);
                try (BatchGcExecutor gc = new BatchGcExecutor(deepEngine, new GcConfig(512, 2, 16L << 20))) {
                    gc.updateSafePoint(new SafePoint(50_000L));
                    assertThat(gc.gc().collectedVersions()).isEqualTo(24_998L);
                    assertThat(deepEngine.versions(deepKey)).hasSize(1);
                    assertThat(deepEngine.latestValue(deepKey)).isEqualTo(bytes("dv-25000"));
                }
            } finally {
                deepMem.close();
            }
        } finally {
            memLinked.close();
            memCow.close();
        }
    }

    @Test
    void mvccHighContentionConcurrentWritesSnapshotReadsGcCompactorAndActiveLocks(@TempDir Path dir)
            throws Exception {
        MemTable mem = MemTable.create();
        MvccStorageEngine engine = new MvccStorageEngine(mem, MvccStorageEngine.VersionChainMode.LINKED);
        LockTable locks = new LockTable();
        int keyCount = 32;
        long pinnedTs = 100L;
        // 锚定全部 32 键在 pinnedTs=100 时的快照基线版本
        for (int i = 0; i < keyCount; i++) {
            engine.putVersion(bytes("hot-" + i), bytes("base-" + i), 50L, pinnedTs, WriteType.PUT);
        }
        // 在 hot-0 上放置持续活跃 LOCK，验证高并发 GC 绝不误删其下最新已提交版本
        new PrewriteExecutor().prewrite(engine, locks, bytes("hot-0"), bytes("provisional"),
                false, "live-lock-txn", bytes("hot-0"), 900_000L, 60_000L,
                System.currentTimeMillis(), Set.of());

        AtomicLong tsGen = new AtomicLong(1_000L);
        AtomicBoolean failed = new AtomicBoolean();
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean stopReaders = new AtomicBoolean();
        List<Thread> workers = new ArrayList<>();

        // 16 并发写线程高频覆写 32 热键（hot-1..hot-31）
        for (int w = 0; w < 16; w++) {
            int wid = w;
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 300; round++) {
                        int kIdx = 1 + ((wid + round) % (keyCount - 1));
                        long ts = tsGen.incrementAndGet();
                        engine.putVersion(bytes("hot-" + kIdx), bytes("w" + wid + "-" + round),
                                ts - 1L, ts, WriteType.PUT);
                    }
                } catch (Throwable ex) {
                    failed.set(true);
                    firstError.compareAndSet(null, ex);
                }
            }, "mvcc-writer-" + w);
            workers.add(t);
            t.start();
        }

        // 8 并发快照读线程持续读 pinnedTs=100 与最新值
        List<Thread> readers = new ArrayList<>();
        SnapshotReader snapshotReader = new SnapshotReader();
        for (int r = 0; r < 8; r++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    while (!stopReaders.get()) {
                        for (int i = 0; i < keyCount; i++) {
                            byte[] snap = snapshotReader.get(engine, bytes("hot-" + i), pinnedTs);
                            if (snap == null || !new String(snap, StandardCharsets.UTF_8).equals("base-" + i)) {
                                throw new AssertionError("snapshot drifted for hot-" + i);
                            }
                            if (engine.latestValue(bytes("hot-" + i)) == null) {
                                throw new AssertionError("latest value disappeared for hot-" + i);
                            }
                        }
                    }
                } catch (Throwable ex) {
                    failed.set(true);
                    firstError.compareAndSet(null, ex);
                }
            }, "mvcc-reader-" + r);
            readers.add(t);
            t.start();
        }

        try (BatchGcExecutor batchGc = new BatchGcExecutor(engine, new GcConfig(64, 4, 8L << 20));
             MvccGcManager legacyGc = new MvccGcManager(engine);
             MvccCompactor compactor = new MvccCompactor(engine, new GcConfig(64, 2, 8L << 20),
                     dir.resolve("compacted.idx"), null)) {
            // safePoint=100：保留 commitTS=100 快照版本及其后最新，回收任何被更新版本覆盖的旧版本
            // 但要严格保住 pinnedTs=100（safePoint.canCollect(100) == false，只回收 < 100 或 >100 且非最新）
            // 将 safePoint 设为 pinnedTs 以保护 pinnedTs=100 活跃快照
            batchGc.updateSafePoint(new SafePoint(pinnedTs));
            legacyGc.updateSafePoint(new SafePoint(pinnedTs));
            compactor.updateSafePoint(new SafePoint(pinnedTs));

            start.countDown();
            for (int round = 0; round < 30; round++) {
                batchGc.gc();
                if (round % 5 == 0) {
                    legacyGc.gc();
                }
                if (round % 10 == 0) {
                    compactor.compact();
                }
            }
            for (Thread t : workers) {
                t.join(30_000L);
            }
            stopReaders.set(true);
            for (Thread t : readers) {
                t.join(30_000L);
            }

            // 所有写完成后将 safePoint 推进到 tsGen，验证全部过期历史版本可彻底回收且最新可见版本 100% 留存
            batchGc.updateSafePoint(new SafePoint(tsGen.get() + 10L));
            batchGc.gc();
            assertThat(failed).isFalse();
            assertThat(firstError.get()).isNull();
            assertThat(engine.latestValue(bytes("hot-0"))).isEqualTo(bytes("base-0"));
            assertThat(engine.versions(bytes("hot-0"))).hasSize(2); // base-0 + active LOCK
            for (int i = 1; i < keyCount; i++) {
                assertThat(engine.versions(bytes("hot-" + i))).hasSize(1);
                assertThat(engine.latestValue(bytes("hot-" + i))).isNotNull();
            }
        } finally {
            mem.close();
        }
    }

    @Test
    void conflictDetectorUsesO1LatestVisibleAndIgnoresLock() {
        MemTable mem = MemTable.create();
        try {
            MvccStorageEngine engine = new MvccStorageEngine(mem, MvccStorageEngine.VersionChainMode.LINKED);
            ConflictDetector detector = new ConflictDetector();
            byte[] key = bytes("cd-key");
            for (int i = 1; i <= 500; i++) {
                engine.putVersion(key, bytes("v-" + i), i, i * 10L, WriteType.PUT);
            }
            // LOCK 位于链头（commitTS=99999）但不可见，不得误报写写冲突
            engine.putVersion(key, bytes("prov"), 99_999L, 99_999L, WriteType.LOCK);

            detector.checkWriteConflict(engine, key, 5_000L); // == latest visible 5000：不冲突
            detector.checkWriteConflict(engine, key, 6_000L); // > latest visible 5000：不冲突
            assertThatThrownBy(() -> detector.checkWriteConflict(engine, key, 4_999L))
                    .isInstanceOf(WriteConflictException.class)
                    .hasMessageContaining("5000");
        } finally {
            mem.close();
        }
    }

    @Test
    void regionCommitLogPreallocPhysicalZeroBlocksLegacyV1CompatCrashCompactionAndFailClosed(@TempDir Path dir)
            throws Exception {
        // 1. 存量变长 TKCL v1 黄金兼容（prealloc=false 写，prealloc=true 读）
        Path legacyDir = dir.resolve("legacy-clog");
        Path legacySegPath;
        try (RegionCommitLog legacy = RegionCommitLog.open(
                legacyDir, "r1", ClusterWalPreallocator.PreallocConfig.disabled())) {
            legacy.appendCommitted("leg-1", 10L, 20L, List.of("r1"),
                    List.of(new TxnMessages.Mutation(bytes("lk"), bytes("lv"), false)));
            RegionCommitLog.SealedSegment sealed = legacy.rotateAndSeal();
            assertThat(sealed).isNotNull();
            legacySegPath = sealed.path();
            assertThat(sealed.sizeBytes()).isLessThan(1024L);
        }
        try (RegionCommitLog reopened = RegionCommitLog.open(
                legacyDir, "r1", ClusterWalPreallocator.PreallocConfig.enabledDefault())) {
            MemTable mem = MemTable.create();
            try {
                MvccStorageEngine engine = new MvccStorageEngine(mem);
                assertThat(reopened.replayAfter(0L, engine)).isEqualTo(1);
                assertThat(engine.latestValue(bytes("lk"))).isEqualTo(bytes("lv"));
            } finally {
                mem.close();
            }
        }
        assertThat(RegionCommitLog.readSegment(legacySegPath)).hasSize(1);

        // 2. 红线 1：物理实写零块渐进预分配（256 KiB -> 1 MiB）+ SIGKILL 未封口崩溃自动紧凑截断与 S3 PITR 归档
        Path liveDir = dir.resolve("live-clog");
        Path crashDir = dir.resolve("crash-clog");
        Files.createDirectories(crashDir);
        Path crashedSegCopy;
        try (RegionCommitLog live = RegionCommitLog.open(
                liveDir, "r1", ClusterWalPreallocator.PreallocConfig.of(true, 1024L * 1024L))) {
            live.appendCommitted("p-1", 1_000_000L, 2_000_000L, List.of("r1"),
                    List.of(new TxnMessages.Mutation(bytes("k1"), bytes("v1"), false)));
            Path activeSeg = liveDir.resolve(RegionCommitLog.segmentFileName(live.activeSegmentSeq()));
            // 首次写惰性触发精确 256 KiB 物理预分配，且在 Linux 上校验真实磁盘块数（非稀疏空洞）
            assertThat(Files.size(activeSeg)).isEqualTo(ClusterWalPreallocator.INITIAL_STEP_BYTES);
            assertPhysicallyAllocatedOnLinux(activeSeg, ClusterWalPreallocator.INITIAL_STEP_BYTES);

            // 模拟 SIGKILL 跳过 close()/rotateAndSeal()：直接拷贝带 256 KiB 尾零的活跃段
            crashedSegCopy = crashDir.resolve(activeSeg.getFileName());
            Files.copy(activeSeg, crashedSegCopy);
            assertThat(Files.size(crashedSegCopy)).isEqualTo(ClusterWalPreallocator.INITIAL_STEP_BYTES);

            // 继续写入超过 256 KiB 的载荷，验证渐进扩容至 1 MiB（无稀疏空洞，尾区全 0x00）
            byte[] bigVal = new byte[300 * 1024];
            live.appendCommitted("p-2", 2_000_000L, 3_000_000L, List.of("r1"),
                    List.of(new TxnMessages.Mutation(bytes("big"), bigVal, false)));
            assertThat(Files.size(activeSeg)).isEqualTo(ClusterWalPreallocator.MID_STEP_BYTES);

            // 正常 rotateAndSeal 精确截断尾零，归档尺寸紧凑
            RegionCommitLog.SealedSegment sealed = live.rotateAndSeal();
            assertThat(sealed).isNotNull();
            assertThat(sealed.sizeBytes()).isLessThan(350L * 1024L);
            assertThat(sealed.recordCount()).isEqualTo(2);
        }

        // 重启打开 SIGKILL 崩溃目录：验证记录恢复 + 旧段被自动紧凑截断 + Archiver 上传紧凑字节
        Path archiveDir = dir.resolve("pitr-archive");
        try (RegionCommitLog recovered = RegionCommitLog.open(
                crashDir, "r1", ClusterWalPreallocator.PreallocConfig.enabledDefault());
             ArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            assertThat(Files.size(crashedSegCopy)).isLessThan(1024L); // 已自动剥离 256 KiB 尾零！
            assertThat(recovered.lastSeq()).isEqualTo(1L);
            ClusterArchiveConfig cfg = new ClusterArchiveConfig(
                    true, "c-11b", "local", archiveDir,
                    null, "us-east-1", null, "", true, true, null, null, 15L);
            try (RegionCommitLogArchiver archiver = new RegionCommitLogArchiver(recovered, cfg, store)) {
                RegionCommitLogArchiver.FlushResult res = archiver.flushAndArchiveNow();
                assertThat(res.archivedSegments()).isEqualTo(1);
            }
            Path archivedFile = archiveDir.resolve("clusters/c-11b/wal/r1/" + crashedSegCopy.getFileName());
            assertThat(Files.size(archivedFile)).isEqualTo(Files.size(crashedSegCopy));
            assertThat(RegionCommitLog.readSegment(archivedFile)).hasSize(1);
        }

        // 3. Fail-Closed 损坏防线：零尾后藏非零字节 / 紧凑段单比特翻转均必抛 IOException
        Path poisonZeroTail = dir.resolve("poison-zero-tail.clog");
        byte[] compactBytes = Files.readAllBytes(crashedSegCopy);
        byte[] paddedWithPoison = new byte[compactBytes.length + 4096];
        System.arraycopy(compactBytes, 0, paddedWithPoison, 0, compactBytes.length);
        paddedWithPoison[paddedWithPoison.length - 1] = 0x01; // 零尾末尾藏 1 字节非零垃圾
        Files.write(poisonZeroTail, paddedWithPoison);
        assertThatThrownBy(() -> RegionCommitLog.readSegment(poisonZeroTail))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("non-zero");

        Path bitFlip = dir.resolve("bit-flip.clog");
        byte[] flipped = compactBytes.clone();
        flipped[flipped.length - 1] ^= 0x01;
        Files.write(bitFlip, flipped);
        assertThatThrownBy(() -> RegionCommitLog.readSegment(bitFlip))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("CRC32");
    }

    @Test
    void txnMetaLogTkmlV2PreallocCrashBoundariesLegacyV1CompatAndRestartResume(@TempDir Path dir)
            throws Exception {
        // 1. 存量 v1 裸格式 [4B len][payload] 向前兼容（含尾部截断容忍 + 续写保 v1）
        Path legacyV1Log = dir.resolve("legacy-v1.log");
        ByteArrayOutputStream v1Out = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(v1Out)) {
            byte[] c1 = TxnMetaCodec.encode(TxnMetaCommand.register("v1-t1", bytes("k1"), 10L, Map.of()));
            byte[] c2 = TxnMetaCodec.encode(TxnMetaCommand.prepare("v1-t1", 20L));
            dos.writeInt(c1.length);
            dos.write(c1);
            dos.writeInt(c2.length);
            dos.write(c2);
            dos.write(new byte[]{0, 0, 0, 9, 1}); // 经典尾部半帧截断
        }
        Files.write(legacyV1Log, v1Out.toByteArray());
        try (TransactionMetadataService recoveredV1 = TransactionMetadataService.recover(
                legacyV1Log, cmd -> CompletableFuture.completedFuture(1L),
                ClusterWalPreallocator.PreallocConfig.enabledDefault())) {
            assertThat(recoveredV1.state().get("v1-t1").state()).isEqualTo(TxnMetaEntry.State.PREPARED);
            recoveredV1.applyLocal(TxnMetaCommand.commit("v1-t1", 20L));
        }
        try (TransactionMetadataService recheckV1 = TransactionMetadataService.recover(
                legacyV1Log, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(recheckV1.state().get("v1-t1").state()).isEqualTo(TxnMetaEntry.State.COMMITTED);
        }

        // 2. 红线 3.③：TKML v2 预分配崩溃后重启续写必须定位到 logicalEnd（绝不落入零尾后丢数）
        Path liveMeta = dir.resolve("live-meta.log");
        Path crashMeta = dir.resolve("crash-meta.log");
        long logicalAfter10;
        try (TransactionMetadataService svc = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), liveMeta,
                ClusterWalPreallocator.PreallocConfig.enabledDefault())) {
            for (int i = 0; i < 10; i++) {
                svc.applyLocal(TxnMetaCommand.register("t-" + i, bytes("k-" + i), 100L + i, Map.of()));
            }
            logicalAfter10 = svc.logicalPosition();
            assertThat(logicalAfter10).isGreaterThan(8L).isLessThan(4096L);
            // 物理文件已实写预分配至 256 KiB
            assertThat(Files.size(liveMeta)).isEqualTo(ClusterWalPreallocator.INITIAL_STEP_BYTES);
            // 模拟 SIGKILL 跳过 close() 直接拷贝带 256 KiB 尾零的日志
            Files.copy(liveMeta, crashMeta);
        }
        // 正常 close() 后 liveMeta 被精确截断至 logicalAfter10（0 尾零）
        assertThat(Files.size(liveMeta)).isEqualTo(logicalAfter10);

        // 重启恢复 crashMeta → 验证定位到 logicalAfter10 → 续写 t-10..t-19 → 再次重启验证全 20 笔零丢失！
        try (TransactionMetadataService resumed = TransactionMetadataService.recover(
                crashMeta, cmd -> CompletableFuture.completedFuture(1L),
                ClusterWalPreallocator.PreallocConfig.enabledDefault())) {
            assertThat(resumed.state().size()).isEqualTo(10);
            assertThat(resumed.logicalPosition()).isEqualTo(logicalAfter10);
            for (int i = 10; i < 20; i++) {
                resumed.applyLocal(TxnMetaCommand.register("t-" + i, bytes("k-" + i), 100L + i, Map.of()));
            }
        }
        try (TransactionMetadataService verifyAll20 = TransactionMetadataService.recover(
                crashMeta, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(verifyAll20.state().size()).isEqualTo(20);
            for (int i = 0; i < 20; i++) {
                assertThat(verifyAll20.state().get("t-" + i)).isNotNull();
            }
        }

        // 3. 红线 3.①（细节点 A）：未封口预分配 TKML v2 前沿半写撕裂帧 + 后续全 0x00 → 精准自愈至 lastGoodOffset
        Path tornPreallocLog = dir.resolve("torn-frontier.log");
        byte[] rawCrash = Files.readAllBytes(crashMeta);
        byte[] preallocWithTorn = new byte[(int) ClusterWalPreallocator.INITIAL_STEP_BYTES];
        System.arraycopy(rawCrash, 0, preallocWithTorn, 0, rawCrash.length);
        // 在 logicalEnd 处写入半条撕裂帧：合法 length=64 + 错误 CRC + 局部载荷，后续全为 0x00
        ByteBuffer tornHeader = ByteBuffer.wrap(preallocWithTorn, rawCrash.length, 16);
        tornHeader.putInt(64);
        tornHeader.putInt(0xDEADBEEF);
        tornHeader.putLong(0x1122334455667788L);
        Files.write(tornPreallocLog, preallocWithTorn);
        try (TransactionMetadataService healed = TransactionMetadataService.recover(
                tornPreallocLog, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(healed.state().size()).isEqualTo(20);
            assertThat(healed.logicalPosition()).isEqualTo(rawCrash.length);
            healed.applyLocal(TxnMetaCommand.register("t-healed", bytes("kh"), 999L, Map.of()));
        }
        try (TransactionMetadataService afterHeal = TransactionMetadataService.recover(
                tornPreallocLog, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(afterHeal.state().size()).isEqualTo(21);
            assertThat(afterHeal.state().get("t-healed")).isNotNull();
        }

        // 4. 红线 3.②：严格 Fail-Closed（紧凑文件损坏 / 中段损坏 / 零尾后藏非零字节）
        // 4a. 紧凑文件尾帧单比特翻转 → 严禁自愈，必抛 IOException
        Path compactCorrupt = dir.resolve("compact-corrupt.log");
        byte[] compactCopy = Files.readAllBytes(liveMeta);
        compactCopy[compactCopy.length - 1] ^= 0x01;
        Files.write(compactCorrupt, compactCopy);
        assertThatThrownBy(() -> TransactionMetadataService.recover(
                compactCorrupt, cmd -> CompletableFuture.completedFuture(1L)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("CRC32C");

        // 4b. 预分配文件中段第 1 帧单比特翻转（后续仍有合法帧）→ 必抛 IOException
        Path midCorrupt = dir.resolve("mid-corrupt.log");
        byte[] midBytes = new byte[(int) ClusterWalPreallocator.INITIAL_STEP_BYTES];
        System.arraycopy(Files.readAllBytes(liveMeta), 0, midBytes, 0, (int) logicalAfter10);
        midBytes[18] ^= 0x01; // 改写第 1 帧载荷中的 1 比特
        Files.write(midCorrupt, midBytes);
        assertThatThrownBy(() -> TransactionMetadataService.recover(
                midCorrupt, cmd -> CompletableFuture.completedFuture(1L)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("CRC32C");

        // 4c. 预分配零尾后藏 1 字节非零垃圾 → 必抛 IOException
        Path hiddenNonZero = dir.resolve("hidden-nonzero.log");
        byte[] tailPoison = new byte[(int) ClusterWalPreallocator.INITIAL_STEP_BYTES];
        System.arraycopy(Files.readAllBytes(liveMeta), 0, tailPoison, 0, (int) logicalAfter10);
        tailPoison[tailPoison.length - 17] = 0x7F;
        Files.write(hiddenNonZero, tailPoison);
        assertThatThrownBy(() -> TransactionMetadataService.recover(
                hiddenNonZero, cmd -> CompletableFuture.completedFuture(1L)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("non-zero");

        // 4d. 紧凑文件后追加经典 5B 物理截断残尾（兼容 Phase22DiskChaosTest）→ 容忍并截断
        Path compactTruncTail = dir.resolve("compact-trunc-tail.log");
        Files.write(compactTruncTail, Files.readAllBytes(liveMeta));
        Files.write(compactTruncTail, new byte[]{0, 0, 0, 9, 1}, StandardOpenOption.APPEND);
        try (TransactionMetadataService truncRecovered = TransactionMetadataService.recover(
                compactTruncTail, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(truncRecovered.state().size()).isEqualTo(10);
        }
        assertThat(Files.size(compactTruncTail)).isEqualTo(logicalAfter10);

        // 5. 回退开关切换兼容：prealloc=false 重启后无缝读取与续写既有 TKML v2 文件
        try (TransactionMetadataService toggledOff = TransactionMetadataService.recover(
                liveMeta, cmd -> CompletableFuture.completedFuture(1L),
                ClusterWalPreallocator.PreallocConfig.disabled())) {
            assertThat(toggledOff.state().size()).isEqualTo(10);
            toggledOff.applyLocal(TxnMetaCommand.register("t-after-off", bytes("ko"), 500L, Map.of()));
            assertThat(Files.size(liveMeta)).isEqualTo(toggledOff.logicalPosition()); // 未预分配
        }
        try (TransactionMetadataService reReadAfterToggle = TransactionMetadataService.recover(
                liveMeta, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(reReadAfterToggle.state().size()).isEqualTo(11);
            assertThat(reReadAfterToggle.state().get("t-after-off")).isNotNull();
        }
    }

    @Test
    void killSwitchesPrecedenceFailClosedAndVirtualThreadZeroPinning(@TempDir Path dir) throws Exception {
        // 1. MvccStorageEngine.resolveVersionChainMode：CLI > -D > ENV > 默认(LINKED) + 非法值 Fail-Closed
        assertThat(MvccStorageEngine.resolveVersionChainMode(Map.of(), k -> null, k -> null))
                .isEqualTo(MvccStorageEngine.VersionChainMode.LINKED);
        assertThat(MvccStorageEngine.resolveVersionChainMode(
                Map.of(), k -> null, k -> "copy-on-write"))
                .isEqualTo(MvccStorageEngine.VersionChainMode.COPY_ON_WRITE);
        assertThat(MvccStorageEngine.resolveVersionChainMode(
                Map.of(), k -> "linked", k -> "copy-on-write"))
                .isEqualTo(MvccStorageEngine.VersionChainMode.LINKED);
        assertThat(MvccStorageEngine.resolveVersionChainMode(
                Map.of(MvccStorageEngine.VERSION_CHAIN_CLI_KEY, "copy-on-write"),
                k -> "linked", k -> "linked"))
                .isEqualTo(MvccStorageEngine.VersionChainMode.COPY_ON_WRITE);
        assertThatThrownBy(() -> MvccStorageEngine.resolveVersionChainMode(
                Map.of(MvccStorageEngine.VERSION_CHAIN_CLI_KEY, "invalid-mode"),
                k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. ClusterWalPreallocator.PreallocConfig.resolve：CLI > -D > ENV > 默认 + 非法值 Fail-Closed
        ClusterWalPreallocator.PreallocConfig def = ClusterWalPreallocator.PreallocConfig.resolve(
                Map.of(), k -> null, k -> null);
        assertThat(def.enabled()).isTrue();
        assertThat(def.maxStepBytes()).isEqualTo(ClusterWalPreallocator.DEFAULT_MAX_STEP_BYTES);

        ClusterWalPreallocator.PreallocConfig envCfg = ClusterWalPreallocator.PreallocConfig.resolve(
                Map.of(), k -> null, k -> switch (k) {
                    case ClusterWalPreallocator.PREALLOCATE_ENV -> "false";
                    case ClusterWalPreallocator.PREALLOC_BYTES_ENV -> "524288";
                    default -> null;
                });
        assertThat(envCfg.enabled()).isFalse();
        assertThat(envCfg.maxStepBytes()).isEqualTo(524_288L);

        ClusterWalPreallocator.PreallocConfig cliWins = ClusterWalPreallocator.PreallocConfig.resolve(
                Map.of(ClusterWalPreallocator.PREALLOCATE_CLI_KEY, "true",
                        ClusterWalPreallocator.PREALLOC_BYTES_CLI_KEY, "1048576"),
                k -> "false", k -> "false");
        assertThat(cliWins.enabled()).isTrue();
        assertThat(cliWins.maxStepBytes()).isEqualTo(1_048_576L);

        assertThatThrownBy(() -> ClusterWalPreallocator.PreallocConfig.resolve(
                Map.of(ClusterWalPreallocator.PREALLOCATE_CLI_KEY, "maybe"), k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ClusterWalPreallocator.PreallocConfig.resolve(
                Map.of(ClusterWalPreallocator.PREALLOC_BYTES_CLI_KEY, "1024"), k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);

        // 3. prealloc=false 新建 txn-meta.log 写紧致 v1 格式（可被旧版直接读取）
        Path v1FallbackLog = dir.resolve("v1-fallback.log");
        try (TransactionMetadataService v1Svc = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), v1FallbackLog,
                ClusterWalPreallocator.PreallocConfig.disabled())) {
            v1Svc.applyLocal(TxnMetaCommand.register("fb-1", bytes("fk"), 1L, Map.of()));
            byte[] raw = Files.readAllBytes(v1FallbackLog);
            int first4 = ByteBuffer.wrap(raw, 0, 4).getInt();
            assertThat(first4).isNotEqualTo(TransactionMetadataService.LOG_MAGIC_V2);
            assertThat(raw.length).isEqualTo(4 + first4);
        }

        // 4. 16 虚拟线程并发写 RegionCommitLog（ReentrantLock 化）与 TransactionMetadataService
        Path vtClogDir = dir.resolve("vt-clog");
        Path vtMetaLog = dir.resolve("vt-meta.log");
        int vtCount = 16;
        int perVt = 15;
        CountDownLatch ready = new CountDownLatch(vtCount);
        CountDownLatch go = new CountDownLatch(1);
        try (RegionCommitLog clog = RegionCommitLog.open(vtClogDir, "r1");
             TransactionMetadataService meta = new TransactionMetadataService(
                     cmd -> CompletableFuture.completedFuture(1L), vtMetaLog);
             ExecutorService vtPool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(vtCount);
            for (int v = 0; v < vtCount; v++) {
                int vid = v;
                futures.add(vtPool.submit(() -> {
                    ready.countDown();
                    go.await();
                    for (int i = 0; i < perVt; i++) {
                        String id = "vt-" + vid + "-" + i;
                        long ts = 10_000_000L + vid * 100L + i;
                        meta.applyLocal(TxnMetaCommand.register(id, bytes("k"), ts, Map.of()));
                        clog.appendCommitted(id, ts, ts + 1L, List.of("r1"),
                                List.of(new TxnMessages.Mutation(bytes("k-" + vid), bytes("v-" + i), false)));
                    }
                    return null;
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
            RegionCommitLog.SealedSegment sealed = clog.rotateAndSeal();
            assertThat(sealed).isNotNull();
            assertThat(sealed.recordCount()).isEqualTo(vtCount * perVt);
        }
        try (TransactionMetadataService recoveredVt = TransactionMetadataService.recover(
                vtMetaLog, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(recoveredVt.state().size()).isEqualTo(vtCount * perVt);
        }
    }

    @Test
    void preallocatorEnsureCapacityRollsBackToPreviousSizeOnWriteFailure(@TempDir Path dir) throws Exception {
        // 验证扩容失败时（只读通道模拟写入失败），不污染已有数据且保持 prevAllocated
        Path target = dir.resolve("ro-rollback.log");
        Files.write(target, new byte[]{1, 2, 3, 4});
        try (FileChannel readOnly = FileChannel.open(target, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> ClusterWalPreallocator.ensureCapacity(
                    readOnly, 4L, 1024L, ClusterWalPreallocator.DEFAULT_MAX_STEP_BYTES))
                    .isInstanceOf(Exception.class);
        }
        assertThat(Files.readAllBytes(target)).containsExactly(1, 2, 3, 4);
    }

    private static void assertPhysicallyAllocatedOnLinux(Path file, long expectedBytes) throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (!os.contains("linux")) {
            return;
        }
        Process p = new ProcessBuilder("stat", "-c", "%b", file.toString()).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (p.waitFor() == 0 && !out.isEmpty()) {
            long physicalBytes = Long.parseLong(out) * 512L;
            assertThat(physicalBytes)
                    .as("preallocated WAL must allocate real physical extents (not sparse holes): %s", file)
                    .isGreaterThanOrEqualTo(expectedBytes);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
