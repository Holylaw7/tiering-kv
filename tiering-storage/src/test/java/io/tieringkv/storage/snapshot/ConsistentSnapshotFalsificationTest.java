package io.tieringkv.storage.snapshot;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.cold.Manifest;
import io.tieringkv.storage.cold.SSTableMeta;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.ShardedRecoveryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexFile;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 4 K3-1（ADR-0376）存储内核真一致物理快照证伪测试矩阵：
 * 覆盖高并发混合负载 20 轮快照、MemTable COW 预像、向量双路径一致切面、
 * ColdSnapshotPin vs Compaction/FLUSHALL + 启动孤儿清扫、中途崩溃原子性、SHA-256 篡改检测与保留策略。
 */
class ConsistentSnapshotFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void memTableCowPreImagePreservesExactCutUnderConcurrentOverwriteDeleteExpiryAndClear() {
        AtomicLong clock = new AtomicLong(10_000L);
        MemTable mem = MemTable.createForTest(clock::get, new MemoryManager(16 * 1024 * 1024));
        try {
            mem.put(bytes("k-keep"), bytes("v0"));
            mem.put(bytes("k-overwrite"), bytes("v0"));
            mem.put(bytes("k-delete"), bytes("v0"));
            mem.put(bytes("k-expire-later"), bytes("v0"), 500L); // expires at 10_500
            mem.put(bytes("k-already-expired"), bytes("v0"), 50L); // expires at 10_050

            clock.set(10_100L); // k-already-expired 已于切面前过期

            try (MemTable.SnapshotSession session = mem.beginSnapshot()) {
                // 切面后执行高破坏度变更：多次覆盖、删除、过期清理、新增、全表 FLUSHALL
                mem.put(bytes("k-overwrite"), bytes("v1"));
                mem.put(bytes("k-overwrite"), bytes("v2"));
                mem.delete(bytes("k-delete"));
                mem.put(bytes("k-after-cut"), bytes("should-not-appear"));
                clock.set(11_000L);
                mem.activeExpire();
                mem.clear();
                mem.put(bytes("k-post-clear"), bytes("also-not-appear"));

                List<KeyValueEntry> entries = session.materializeEntries();
                Map<String, String> materialized = entries.stream().collect(Collectors.toMap(
                        e -> new String(e.key(), StandardCharsets.UTF_8),
                        e -> new String(e.value(), StandardCharsets.UTF_8)));

                assertThat(materialized).containsExactlyInAnyOrderEntriesOf(Map.of(
                        "k-keep", "v0",
                        "k-overwrite", "v0",
                        "k-delete", "v0",
                        "k-expire-later", "v0"));
            }
        } finally {
            mem.close();
        }
    }

    @Test
    void vectorDualPathCowCutIsExactWithoutBlockingWritesOrDrops() throws Exception {
        Path walDir = tempDir.resolve("vec-wal");
        Path coldDir = tempDir.resolve("vec-cold");
        Path snapDir = tempDir.resolve("vec-snaps");

        MemTable mem = MemTable.create(new MemoryManager(16 * 1024 * 1024));
        try (WALManager wal = new WALManager(new WALConfig(walDir, 1024 * 1024, WALConfig.FsyncPolicy.NO));
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            VectorIndexStore defaultStore = new VectorIndexStore(4);
            VectorCollectionRegistry registry = VectorCollectionRegistry.ofDefault(defaultStore);
            VectorIndexSyncStorageEngine syncStorage = new VectorIndexSyncStorageEngine(
                    new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold),
                    defaultStore);

            // 路径 A：经主存储写入 Typed KV 向量
            syncStorage.put(bytes("kv-vec-1"), MultiModelCodec.encodeVector(new float[]{1.0f, 0.0f}));
            // 路径 B：直接向默认集合与自定义多集合写入向量
            registry.put(VectorCollectionRegistry.DEFAULT_COLLECTION, new Embedding("cmd-vec-1", new float[]{0.0f, 1.0f}));
            registry.put("colA", new Embedding("a1", new float[]{1.0f, 2.0f, 3.0f}));
            registry.put("colB", new Embedding("b1", new float[]{4.0f, 5.0f}));

            // 故障注入：在 Phase 1 屏障释放后、向量物化前，并发疯狂修改/删除/DROP/新建集合 + FLUSHALL
            ConsistentSnapshotManager.FaultInjector mutator = new ConsistentSnapshotManager.FaultInjector() {
                @Override
                public void afterCheckpointWritten(Path tmpDir) {
                    syncStorage.put(bytes("kv-vec-1"), MultiModelCodec.encodeVector(new float[]{9.0f, 9.0f}));
                    syncStorage.put(bytes("kv-vec-post"), MultiModelCodec.encodeVector(new float[]{8.0f, 8.0f}));
                    registry.delete(VectorCollectionRegistry.DEFAULT_COLLECTION, "cmd-vec-1");
                    registry.put("colA", new Embedding("a1", new float[]{9.0f, 9.0f, 9.0f}));
                    registry.put("colA", new Embedding("a-post", new float[]{7.0f, 7.0f, 7.0f}));
                    registry.drop("colB");
                    registry.put("colC", new Embedding("c-post", new float[]{6.0f, 6.0f}));
                    syncStorage.clear();
                }
            };

            ConsistentSnapshotManager manager = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, registry, null, 5, true, mutator);
            ConsistentSnapshotManager.SnapshotResult result = manager.createSnapshot();

            SnapshotVerifier.VerificationResult verified = SnapshotVerifier.verify(result.snapshotDir());
            assertThat(verified.valid()).as("errors=%s", verified.errors()).isTrue();
            assertThat(result.manifest().vectorCollections())
                    .extracting(SnapshotManifest.VectorCollectionEntry::name)
                    .containsExactly("colA", "colB", "default");

            VectorIndexFile.IndexData defaultData = VectorIndexFile.read(
                    result.snapshotDir().resolve("vector/default.tvif"));
            assertThat(defaultData.embeddings())
                    .extracting(Embedding::id)
                    .containsExactly("cmd-vec-1", "kv-vec-1");
            assertThat(defaultData.embeddings().get(1).values()).containsExactly(1.0f, 0.0f);

            VectorIndexFile.IndexData colAData = VectorIndexFile.read(
                    result.snapshotDir().resolve("vector/colA.tvif"));
            assertThat(colAData.embeddings()).hasSize(1);
            assertThat(colAData.embeddings().get(0).id()).isEqualTo("a1");
            assertThat(colAData.embeddings().get(0).values()).containsExactly(1.0f, 2.0f, 3.0f);

            VectorIndexFile.IndexData colBData = VectorIndexFile.read(
                    result.snapshotDir().resolve("vector/colB.tvif"));
            assertThat(colBData.embeddings()).hasSize(1);
            assertThat(colBData.embeddings().get(0).id()).isEqualTo("b1");
            assertThat(Files.exists(result.snapshotDir().resolve("vector/colC.tvif"))).isFalse();
        } finally {
            mem.close();
        }
    }

    @Test
    void coldPinningProtectsTablesDuringConcurrentCompactionAndClearAndStartupSweepsOrphans() throws Exception {
        Path walDir = tempDir.resolve("pin-wal");
        Path coldDir = tempDir.resolve("pin-cold");
        Path snapDir = tempDir.resolve("pin-snaps");

        MemTable mem = MemTable.create(new MemoryManager(16 * 1024 * 1024));
        ColdStorageEngine.Config coldCfg = new ColdStorageEngine.Config(coldDir, 4096, 10, 4L << 20, 10);
        try (WALManager wal = new WALManager(new WALConfig(walDir, 1024 * 1024, WALConfig.FsyncPolicy.NO));
             ColdStorageEngine cold = new ColdStorageEngine(coldCfg)) {

            long now = System.currentTimeMillis();
            for (int t = 0; t < 4; t++) {
                cold.writeTable(List.of(KeyValueEntry.live(
                        bytes("cold-t" + t), bytes("val-" + t), now, -1L, t + 1L)));
            }
            // 再写 1 条存活 + 1 条针对 cold-t0 的墓碑到 pending 缓冲区（不 flushPending）
            cold.put(KeyValueEntry.live(bytes("cold-pending"), bytes("p-val"), now, -1L, 10L));
            cold.delete(bytes("cold-t0"));

            long activeMaxTableIdBefore = cold.tablesSnapshot().stream()
                    .mapToLong(SSTableMeta::id).max().orElse(0L);
            assertThat(activeMaxTableIdBefore).isEqualTo(4L);

            AtomicBoolean verifiedPinUnderCompaction = new AtomicBoolean(false);
            ConsistentSnapshotManager.FaultInjector compactionInjector = new ConsistentSnapshotManager.FaultInjector() {
                @Override
                public void afterBarrierCaptured(ColdStorageEngine.ColdSnapshotPin coldPin) throws IOException {
                    assertThat(cold.activePinCount()).isEqualTo(4);
                    // 在 Pin 持有期间强行触发全量 Compaction + clearToEpoch(7)
                    cold.compactAll();
                    cold.clearToEpoch(7L);
                    // 旧表应进入 retiredReaders 受 Pin 保护而未被物理删除
                    assertThat(cold.retiredReaderCount()).isGreaterThanOrEqualTo(4);
                    for (SSTableMeta pinned : coldPin.pinnedTables()) {
                        assertThat(Files.exists(pinned.path(coldDir)))
                                .as("pinned SSTable %s must survive compaction/clear until pin closes",
                                        pinned.fileName())
                                .isTrue();
                    }
                    verifiedPinUnderCompaction.set(true);
                }
            };

            ConsistentSnapshotManager manager = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true, compactionInjector);
            ConsistentSnapshotManager.SnapshotResult result = manager.createSnapshot();

            assertThat(verifiedPinUnderCompaction).isTrue();
            // Pin 释放后：活跃引用归零，退休旧表被立即回收
            assertThat(cold.activePinCount()).isZero();
            assertThat(cold.retiredReaderCount()).isZero();

            SnapshotVerifier.VerificationResult verified = SnapshotVerifier.verify(result.snapshotDir());
            assertThat(verified.valid()).as("errors=%s", verified.errors()).isTrue();
            // 4 张已 Pin 表 + 1 张快照局部编号 pending 表（00000005.sst）
            assertThat(result.manifest().coldTableCount()).isEqualTo(5);
            assertThat(result.manifest().coldPendingEntries()).isEqualTo(2);

            // 直接在快照冷目录打开只读冷层校验：cold-t1..t3 与 cold-pending 可读，cold-t0 已被 pending 墓碑遮蔽
            Manifest.ManifestState snapColdManifest = Manifest.readState(result.snapshotDir().resolve("cold"));
            assertThat(snapColdManifest.tables()).hasSize(5);
            assertThat(snapColdManifest.tables().get(4).id()).isEqualTo(5L);
            try (ColdStorageEngine snapCold = new ColdStorageEngine(
                    ColdStorageEngine.Config.defaults(result.snapshotDir().resolve("cold")))) {
                assertThat(snapCold.get(bytes("cold-t0"))).isNull();
                assertThat(snapCold.get(bytes("cold-t1"))).isEqualTo(bytes("val-1"));
                assertThat(snapCold.get(bytes("cold-t2"))).isEqualTo(bytes("val-2"));
                assertThat(snapCold.get(bytes("cold-t3"))).isEqualTo(bytes("val-3"));
                assertThat(snapCold.get(bytes("cold-pending"))).isEqualTo(bytes("p-val"));
            }
        } finally {
            mem.close();
        }

        // 模拟 Pin 持有期间 kill -9 遗留的未入 MANIFEST 孤儿 .sst 与 .tmp 文件，验证重启构造期自动清扫
        Path orphanSst = coldDir.resolve("00000099.sst");
        Path orphanTmp = coldDir.resolve("MANIFEST.tmp");
        Files.write(orphanSst, bytes("orphan-sst-payload"));
        Files.write(orphanTmp, bytes("orphan-tmp-payload"));
        try (ColdStorageEngine restartedCold = new ColdStorageEngine(coldCfg)) {
            assertThat(restartedCold.startupOrphansCleaned()).isEqualTo(2);
            assertThat(Files.exists(orphanSst)).isFalse();
            assertThat(Files.exists(orphanTmp)).isFalse();
        }
    }

    @Test
    void midSnapshotCrashAtEveryStagePreservesLatestAndStartupSweepsTmpDirs() throws Exception {
        Path walDir = tempDir.resolve("crash-wal");
        Path coldDir = tempDir.resolve("crash-cold");
        Path snapDir = tempDir.resolve("crash-snaps");

        MemTable mem = MemTable.create(new MemoryManager(16 * 1024 * 1024));
        try (WALManager wal = new WALManager(new WALConfig(walDir, 1024 * 1024, WALConfig.FsyncPolicy.NO));
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            walStorage.put(bytes("stable-k"), bytes("stable-v"));

            ConsistentSnapshotManager baselineMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);
            ConsistentSnapshotManager.SnapshotResult snap1 = baselineMgr.createSnapshot();
            assertThat(baselineMgr.latestSnapshotDir()).contains(snap1.snapshotDir());

            List<ConsistentSnapshotManager.FaultInjector> crashInjectors = List.of(
                    new ConsistentSnapshotManager.FaultInjector() {
                        @Override
                        public void afterCheckpointWritten(Path tmpDir) throws IOException {
                            throw new IOException("simulated crash after checkpoint");
                        }
                    },
                    new ConsistentSnapshotManager.FaultInjector() {
                        @Override
                        public void beforeColdManifestWritten(Path tmpDir) throws IOException {
                            throw new IOException("simulated crash before cold manifest");
                        }
                    },
                    new ConsistentSnapshotManager.FaultInjector() {
                        @Override
                        public void beforeAtomicCommit(Path tmpDir) throws IOException {
                            throw new IOException("simulated crash before atomic move");
                        }
                    }
            );

            for (ConsistentSnapshotManager.FaultInjector injector : crashInjectors) {
                ConsistentSnapshotManager failingMgr = new ConsistentSnapshotManager(
                        snapDir, wal, mem, cold, null, null, 5, true, injector);
                assertThatThrownBy(failingMgr::createSnapshot)
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("simulated crash");
                assertThat(failingMgr.latestSnapshotDir()).contains(snap1.snapshotDir());
                assertThat(failingMgr.listCommittedSnapshots()).containsExactly(snap1.snapshotDir());
                assertThat(cold.activePinCount()).isZero();
            }

            // 模拟硬杀 kill -9 在磁盘遗留未清扫的 .tmp-* 与 LATEST.tmp
            Path crashedTmp = snapDir.resolve(".tmp-snap-killed-999");
            Files.createDirectories(crashedTmp.resolve("cold"));
            Files.write(crashedTmp.resolve("cold/00000001.sst"), bytes("partial"));
            Path crashedLatestTmp = snapDir.resolve("LATEST.tmp");
            Files.writeString(crashedLatestTmp, "snap-partial\n", StandardCharsets.UTF_8);

            ConsistentSnapshotManager recoveredMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 5, true);
            assertThat(recoveredMgr.startupOrphansCleaned()).isEqualTo(2);
            assertThat(Files.exists(crashedTmp)).isFalse();
            assertThat(Files.exists(crashedLatestTmp)).isFalse();
            assertThat(recoveredMgr.latestSnapshotDir()).contains(snap1.snapshotDir());
            assertThat(SnapshotVerifier.verify(snap1.snapshotDir()).valid()).isTrue();
        } finally {
            mem.close();
        }
    }

    @Test
    void concurrentMixedLoadWithCompactionFlushAndFlushAllAcross20ConsecutiveSnapshots() throws Exception {
        Path walDir = tempDir.resolve("stress-wal");
        Path coldDir = tempDir.resolve("stress-cold");
        Path snapDir = tempDir.resolve("stress-snaps");

        MemTable mem = MemTable.create(new MemoryManager(64 * 1024 * 1024));
        WALConfig walCfg = new WALConfig(walDir, 512 * 1024L, WALConfig.FsyncPolicy.EVERY_SEC,
                4, WALConfig.IoMode.NIO, false);
        ColdStorageEngine.Config coldCfg = new ColdStorageEngine.Config(coldDir, 4096, 10, 64 * 1024, 3);

        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(
                     coldCfg,
                     new BlockCache(new CachePolicy(4 * 1024 * 1024), new MemoryPool()),
                     new IOStatistics(),
                     false)) {

            VectorIndexStore defaultVec = new VectorIndexStore(4);
            VectorCollectionRegistry vecRegistry = VectorCollectionRegistry.ofDefault(defaultVec);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            VectorIndexSyncStorageEngine engine = new VectorIndexSyncStorageEngine(tiered, defaultVec);

            ConsistentSnapshotManager manager = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, vecRegistry, null, 5, true);

            AtomicBoolean stop = new AtomicBoolean(false);
            List<Throwable> workerErrors = Collections.synchronizedList(new ArrayList<>());
            ExecutorService pool = Executors.newFixedThreadPool(6);
            CountDownLatch started = new CountDownLatch(6);
            try {
                // 3 个热写/删/TTL + Typed KV 向量线程
                for (int w = 0; w < 3; w++) {
                    final int workerId = w;
                    pool.submit(() -> {
                        started.countDown();
                        int seq = 0;
                        while (!stop.get()) {
                            try {
                                String k = "w" + workerId + "-k" + (seq % 80);
                                if (seq % 9 == 0) {
                                    engine.delete(bytes(k));
                                } else if (seq % 7 == 0) {
                                    engine.put(bytes("v-" + workerId + "-" + (seq % 20)),
                                            MultiModelCodec.encodeVector(new float[]{workerId + 1f, seq % 10 + 1f}));
                                } else if (seq % 5 == 0) {
                                    engine.put(bytes(k), bytes("ttl-v-" + seq), 30_000L);
                                } else {
                                    engine.put(bytes(k), bytes("val-" + seq));
                                }
                                seq++;
                            } catch (Throwable t) {
                                workerErrors.add(t);
                                break;
                            }
                        }
                    });
                }
                // 1 个多集合 VECTOR.ADD / DEL / DROP 线程（路径 B）
                pool.submit(() -> {
                    started.countDown();
                    int seq = 0;
                    while (!stop.get()) {
                        try {
                            String col = (seq % 2 == 0) ? "products" : "ephemeral";
                            vecRegistry.put(col, new Embedding("e-" + (seq % 25), new float[]{1f, (seq % 7) + 1f}));
                            if (seq % 11 == 0) {
                                vecRegistry.delete(col, "e-" + ((seq - 1) % 25));
                            }
                            if (seq % 23 == 0) {
                                vecRegistry.drop("ephemeral");
                            }
                            seq++;
                        } catch (Throwable t) {
                            workerErrors.add(t);
                            break;
                        }
                    }
                });
                // 1 个后台 Flush + Compaction 线程
                pool.submit(() -> {
                    started.countDown();
                    while (!stop.get()) {
                        try {
                            FlushManager.flush(mem, wal, cold);
                            cold.compactIfNeeded();
                            Thread.sleep(5L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        } catch (Throwable t) {
                            workerErrors.add(t);
                            break;
                        }
                    }
                });
                // 1 个周期性 FLUSHALL 线程
                pool.submit(() -> {
                    started.countDown();
                    int clears = 0;
                    while (!stop.get() && clears < 4) {
                        try {
                            Thread.sleep(35L);
                            engine.clear();
                            clears++;
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        } catch (Throwable t) {
                            workerErrors.add(t);
                            break;
                        }
                    }
                });

                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                List<Long> barrierMicros = new ArrayList<>(20);
                ConsistentSnapshotManager.SnapshotResult lastResult = null;
                for (int i = 0; i < 20; i++) {
                    lastResult = manager.createSnapshot();
                    barrierMicros.add(lastResult.manifest().barrierDurationMicros());
                    SnapshotVerifier.VerificationResult vr = SnapshotVerifier.verify(lastResult.snapshotDir());
                    assertThat(vr.valid())
                            .as("snapshot #%d (%s) verification errors: %s", i, lastResult.snapshotId(), vr.errors())
                            .isTrue();
                    assertThat(lastResult.manifest().walShardCount()).isEqualTo(4);
                    assertThat(lastResult.manifest().walPositions()).hasSize(4);
                }
                stop.set(true);
                pool.shutdown();
                assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
                assertThat(workerErrors).isEmpty();

                // 静默后补拍 1 份终态快照，验证单机兼容双写与 LATEST 权威快照字节级完全一致
                lastResult = manager.createSnapshot();
                assertThat(SnapshotVerifier.verify(lastResult.snapshotDir()).valid()).isTrue();

                // 验证保留策略（最多 5 份且 LATEST 指向最后一份）
                List<Path> retained = manager.listCommittedSnapshots();
                assertThat(retained).hasSize(5);
                assertThat(manager.latestSnapshotDir()).contains(lastResult.snapshotDir());

                // 验证单机兼容双写与 LATEST 权威快照字节级一致（且零二次物化）
                assertThat(Files.readAllBytes(walDir.resolve("checkpoint.bin")))
                        .isEqualTo(Files.readAllBytes(lastResult.snapshotDir().resolve("checkpoint.bin")));
                assertThat(Files.readAllBytes(walDir.resolve(ShardedRecoveryManager.META_FILE)))
                        .isEqualTo(Files.readAllBytes(lastResult.snapshotDir().resolve(ShardedRecoveryManager.META_FILE)));

                // 验证 P99 写屏障耗时远低于阈值（放宽到 50ms 适配 Windows CI 抖动，通常 < 1ms）
                Collections.sort(barrierMicros);
                long p99 = barrierMicros.get((int) Math.min(barrierMicros.size() - 1,
                        Math.ceil(barrierMicros.size() * 0.99) - 1));
                assertThat(p99).as("barrier micros samples=%s", barrierMicros).isLessThan(50_000L);
                assertThat(cold.activePinCount()).isZero();
            } finally {
                stop.set(true);
                pool.shutdownNow();
            }
        } finally {
            mem.close();
        }
    }

    @Test
    void verifierDetectsTamperingAndRetentionSupportsDisableFlag() throws Exception {
        Path walDir = tempDir.resolve("verify-wal");
        Path coldDir = tempDir.resolve("verify-cold");
        Path snapDir = tempDir.resolve("verify-snaps");

        MemTable mem = MemTable.create(new MemoryManager(8 * 1024 * 1024));
        try (WALManager wal = new WALManager(new WALConfig(walDir, 1024 * 1024, WALConfig.FsyncPolicy.NO));
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            walStorage.put(bytes("k1"), bytes("value-1"));

            // maxRetainedSnapshots <= 0 不自动清理
            ConsistentSnapshotManager noPruneMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 0, true);
            List<ConsistentSnapshotManager.SnapshotResult> results = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                results.add(noPruneMgr.createSnapshot());
            }
            assertThat(noPruneMgr.listCommittedSnapshots()).hasSize(6);

            // 篡改 checkpoint.bin 1 字节后校验必须失败
            Path tamperedDir = results.get(0).snapshotDir();
            Path cpFile = tamperedDir.resolve("checkpoint.bin");
            byte[] raw = Files.readAllBytes(cpFile);
            raw[raw.length - 1] ^= 0x01;
            Files.write(cpFile, raw);

            SnapshotVerifier.VerificationResult tamperedResult = SnapshotVerifier.verify(tamperedDir);
            assertThat(tamperedResult.valid()).isFalse();
            assertThat(tamperedResult.errors()).anyMatch(err -> err.contains("sha256 mismatch"));

            // 编解码器拒绝非法 JSON
            assertThatThrownBy(() -> SnapshotManifestCodec.decode("{invalid")).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> SnapshotManifestCodec.decode("")).isInstanceOf(IOException.class);
        } finally {
            mem.close();
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
