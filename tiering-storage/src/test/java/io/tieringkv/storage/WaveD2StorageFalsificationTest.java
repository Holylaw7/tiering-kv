package io.tieringkv.storage;

import com.sun.net.httpserver.HttpServer;
import io.tieringkv.concurrency.hotkey.AccessCounter;
import io.tieringkv.storage.archive.S3ArchiveStore;
import io.tieringkv.storage.cold.ColdCorruptionException;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.tiering.MigrationLog;
import io.tieringkv.storage.tiering.MigrationTask;
import io.tieringkv.storage.tiering.TieringController;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALReader;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexFile;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave D2 存储内核证伪测试：覆盖 P1-02 / P1-05 / P1-09 / P1-10 / P1-11。
 */
class WaveD2StorageFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void p1_02_compatVectorFileSyncGuardsAgainstConcurrentFlushAll() throws Exception {
        Path walDir = tempDir.resolve("wal");
        Path snapDir = tempDir.resolve("snapshots");
        Path compatVec = tempDir.resolve("vector").resolve("default.vidx");
        WALManager wal = new WALManager(WALConfig.defaults(walDir));
        MemTable mem = MemTable.create();
        WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
        VectorCollectionRegistry registry = new VectorCollectionRegistry(4);
        registry.collection(VectorCollectionRegistry.DEFAULT_COLLECTION)
                .put(new Embedding("v1", new float[]{1.0f, 0.0f}));
        walStorage.put(utf8("k1"), utf8("v1"));

        ConsistentSnapshotManager mgr = new ConsistentSnapshotManager(
                snapDir, wal, mem, null, registry, compatVec, 5, true,
                new ConsistentSnapshotManager.FaultInjector() {
                    @Override
                    public void beforeAtomicCommit(Path tmpDir) {
                        // 在快照切面已捕获、提交兼容文件之前模拟并发 FLUSHALL 推进 clearEpoch
                        walStorage.clear();
                        registry.drop(VectorCollectionRegistry.DEFAULT_COLLECTION);
                    }
                });
        try {
            mgr.createSnapshot();
            // 由于 clearEpoch 已推进，兼容 default.vidx 绝不可被清空前的旧向量覆写落盘
            assertThat(Files.exists(compatVec)).isFalse();
        } finally {
            wal.close();
        }
    }

    @Test
    void p1_05_unionIteratorFiltersHotTombstonesAndSizeDeduplicatesOverlap() throws Exception {
        MemTable hot = MemTable.createForTest(new MutableClock(1000L), new MemoryManager(1 << 20));
        ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(tempDir.resolve("cold")));
        TieringReadStorageEngine engine = new TieringReadStorageEngine(hot, cold);
        try {
            long now = System.currentTimeMillis();
            cold.put(new KeyValueEntry(utf8("k-cold-del"), utf8("stale-cold"), now, now, -1, 1L, false,
                    KeyValueEntry.sizeOf(utf8("k-cold-del"), utf8("stale-cold"))));
            cold.put(new KeyValueEntry(utf8("k-overlap"), utf8("old-cold"), now, now, -1, 1L, false,
                    KeyValueEntry.sizeOf(utf8("k-overlap"), utf8("old-cold"))));
            cold.put(new KeyValueEntry(utf8("k-cold-only"), utf8("live-cold"), now, now, -1, 1L, false,
                    KeyValueEntry.sizeOf(utf8("k-cold-only"), utf8("live-cold"))));
            cold.refreshLiveCount();

            // 模拟崩溃恢复后热层仅存在墓碑（冷层未写入墓碑）+ 热层覆盖写同名键
            hot.putTombstone(utf8("k-cold-del"));
            hot.put(utf8("k-overlap"), utf8("new-hot"));
            hot.put(utf8("k-hot-only"), utf8("live-hot"));

            List<String> keys = new ArrayList<>();
            List<String> vals = new ArrayList<>();
            try (StorageIterator it = engine.iterator()) {
                while (it.hasNext()) {
                    KeyValueEntry e = it.next();
                    keys.add(new String(e.key(), StandardCharsets.UTF_8));
                    vals.add(new String(e.value(), StandardCharsets.UTF_8));
                }
            }
            assertThat(keys).containsExactly("k-cold-only", "k-hot-only", "k-overlap");
            assertThat(vals).containsExactly("live-cold", "live-hot", "new-hot");
            // 精确去重计数应为 3（不含被热墓碑遮蔽的 k-cold-del，也不双算 k-overlap）
            assertThat(engine.size()).isEqualTo(3L);
        } finally {
            cold.close();
        }
    }

    @Test
    void p1_09_walReaderClosesStreamOnEofAndAccessCounterIsBounded() throws Exception {
        Path small = tempDir.resolve("000001.log");
        Files.write(small, new byte[]{1, 2, 3});
        assertThatThrownBy(() -> new WALReader(small, 1024L))
                .isInstanceOf(EOFException.class);
        // 若句柄已关闭，Windows 上可立即删除该文件
        Files.delete(small);
        assertThat(Files.exists(small)).isFalse();

        AccessCounter counter = new AccessCounter(64);
        for (int i = 0; i < 500; i++) {
            counter.record(utf8("rand-key-" + i), 10_000L, 1_000L);
        }
        assertThat(counter.trackedSize()).isLessThanOrEqualTo(64);
    }

    @Test
    void p1_09_s3ArchiveStoreSendsLocationConstraintForNonUsEast1AndClosesOnBucketFailure() throws Exception {
        AtomicReference<String> receivedPutBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok-bucket", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(404, -1);
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                receivedPutBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });
        server.createContext("/fail-bucket", exchange -> {
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            S3ArchiveStore.Config okCfg = new S3ArchiveStore.Config(
                    endpoint, "ap-southeast-1", "ok-bucket", "pitr/",
                    "ak", "sk", true, true,
                    Duration.ofSeconds(2), Duration.ofSeconds(2), 0, 10L);
            try (S3ArchiveStore store = new S3ArchiveStore(okCfg)) {
                assertThat(store).isNotNull();
            }
            assertThat(receivedPutBody.get())
                    .contains("<LocationConstraint>ap-southeast-1</LocationConstraint>");

            S3ArchiveStore.Config failCfg = new S3ArchiveStore.Config(
                    endpoint, "ap-southeast-1", "fail-bucket", "pitr/",
                    "ak", "sk", true, true,
                    Duration.ofSeconds(2), Duration.ofSeconds(2), 0, 10L);
            assertThatThrownBy(() -> new S3ArchiveStore(failCfg))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("status=403");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void p1_09_coldStorageEngineReleasesPinsWhenLaterTableCorruptedAndTieringControllerClosesAll() throws Exception {
        Path coldDir = tempDir.resolve("cold-corrupt");
        ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
        try {
            long now = System.currentTimeMillis();
            var t1 = cold.writeTable(List.of(new KeyValueEntry(utf8("a1"), utf8("v1"), now, now, -1, 1L, false, 16)));
            var t2 = cold.writeTable(List.of(new KeyValueEntry(utf8("b1"), utf8("v2"), now, now, -1, 2L, false, 16)));
            // 破坏先遍历到的较新表 t2 或后遍历到的较旧表 t1（这里破坏 t1，使 t2 已 pin 后迭代 t1 抛异常）
            Files.write(coldDir.resolve(t1.fileName()), new byte[]{0, 1, 2, 3});
            cold.close();
            // 重开 cold，t2 正常，t1 损坏（按逆序遍历：先 pin t2，再开 t1 抛 ColdCorruptionException）
            cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
            ColdStorageEngine finalCold = cold;
            assertThatThrownBy(finalCold::iterator).isInstanceOf(ColdCorruptionException.class);
            // 若 t2 的 pin 正确回滚，retired/close 不泄漏且可再次安全关闭
            assertThat(cold.tablesSnapshot()).hasSize(2);
        } finally {
            cold.close();
        }

        // TieringController 构造失败（migrationDir 指向普通文件）不泄漏已建线程池；正常关闭也关闭 flushScheduler
        Path notADir = tempDir.resolve("not-a-dir");
        Files.writeString(notADir, "file");
        MemTable mem = MemTable.create();
        ColdStorageEngine cold2 = new ColdStorageEngine(ColdStorageEngine.Config.defaults(tempDir.resolve("cold2")));
        WALManager wal2 = new WALManager(WALConfig.defaults(tempDir.resolve("wal2")));
        try {
            assertThatThrownBy(() -> new TieringController(
                    TieringController.Config.defaults(notADir),
                    mem.memoryManager(), mem, wal2, cold2))
                    .isInstanceOf(IOException.class);

            TieringController ok = new TieringController(
                    TieringController.Config.defaults(tempDir.resolve("mig-ok")),
                    mem.memoryManager(), mem, wal2, cold2);
            ok.close();
        } finally {
            wal2.close();
            cold2.close();
        }
    }

    @Test
    void p1_10_keyValueEntryTtlSaturatesAndCheckpointGuardsCorruptLengths() throws Exception {
        long now = System.currentTimeMillis();
        KeyValueEntry e1 = KeyValueEntry.live(utf8("k"), utf8("v"), now, Long.MAX_VALUE, 1L);
        KeyValueEntry e2 = KeyValueEntry.liveOwned(utf8("k"), utf8("v"), now, Long.MAX_VALUE - 10L, 1L);
        assertThat(e1.expireTimestamp()).isEqualTo(Long.MAX_VALUE);
        assertThat(e2.expireTimestamp()).isEqualTo(Long.MAX_VALUE);
        assertThat(e1.isExpired(now)).isFalse();

        // Checkpoint v1 携带超大伪造 keyLength 必须安全返回 null 而非 OOM/NegativeArraySizeException
        Path badDir = tempDir.resolve("bad-ckpt");
        Files.createDirectories(badDir);
        ByteBuffer buf = ByteBuffer.allocate(4 + 1 + 8 + 8 + 4 + 4).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(CheckpointManager.MAGIC);
        buf.put(CheckpointManager.VERSION_V1);
        buf.putLong(1L);
        buf.putLong(0L);
        buf.putInt(1); // count = 1
        buf.putInt(Integer.MAX_VALUE); // corrupt huge keyLength
        Files.write(badDir.resolve("checkpoint.bin"), buf.array());
        assertThat(CheckpointManager.read(badDir)).isNull();
    }

    @Test
    void p1_11_migrationLogCompactAndVectorIndexWriteAndMonotonicSnapshotPruning() throws Exception {
        // MigrationLog compact 后流保持可继续追加，且可再次恢复
        Path migDir = tempDir.resolve("mig-compact");
        long now = System.currentTimeMillis();
        try (MigrationLog log = new MigrationLog(migDir)) {
            MigrationTask pending = MigrationTask.pending(
                    KeyValueEntry.live(utf8("k1"), utf8("v1"), now, -1, 1L), "HOT", "COLD");
            MigrationTask done = new MigrationTask(
                    KeyValueEntry.live(utf8("k2"), utf8("v2"), now, -1, 2L), "HOT", "COLD", 0, MigrationTask.Status.SUCCESS);
            log.append(pending);
            log.append(done);
            log.compact(List.of(pending));
            // compact 后继续 append 不得抛 Stream closed
            log.append(MigrationTask.pending(
                    KeyValueEntry.live(utf8("k3"), utf8("v3"), now, -1, 3L), "HOT", "COLD"));
            assertThat(log.recover()).hasSize(2);
        }

        // VectorIndexFile 正常原子写 + 读回
        Path vidx = tempDir.resolve("vec").resolve("test.vidx");
        VectorIndexStore store = new VectorIndexStore(4);
        store.put(new Embedding("v1", new float[]{1.0f, 2.0f}));
        store.checkpoint(vidx);
        assertThat(VectorIndexFile.read(vidx).embeddings()).hasSize(1);

        // 快照留存按单调 seq 淘汰，模拟系统时钟回拨（seq=2 时间戳小于 seq=1）时必须保留 seq=2 淘汰 seq=1
        Path snapRoot = tempDir.resolve("snaps-clock-rollback");
        Files.createDirectories(snapRoot.resolve("snap-9000000000000-1"));
        Files.writeString(snapRoot.resolve("snap-9000000000000-1").resolve("snapshot-manifest.json"), "{}");
        Files.createDirectories(snapRoot.resolve("snap-1000000000000-2"));
        Files.writeString(snapRoot.resolve("snap-1000000000000-2").resolve("snapshot-manifest.json"), "{}");

        MemTable mem = MemTable.create();
        mem.put(utf8("k"), utf8("v"));
        ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                snapRoot, null, mem, null, null, null, 2, false);
        ConsistentSnapshotManager.SnapshotResult r3 = snapMgr.createSnapshot();
        // 保留 2 份：新拍的 seq=3 与 seq=2（尽管时间戳更小），必须淘汰最老的 seq=1！
        assertThat(Files.exists(snapRoot.resolve("snap-9000000000000-1"))).isFalse();
        assertThat(Files.exists(snapRoot.resolve("snap-1000000000000-2"))).isTrue();
        assertThat(Files.exists(r3.snapshotDir())).isTrue();
    }
}
