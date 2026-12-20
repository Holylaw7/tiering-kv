package io.tieringkv.storage;

import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALEntry;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALReader;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0403 Step 3 证伪测试：
 * <ul>
 *   <li>B1-P1-7：冷层 RMW（INCR/APPEND/GETSET/SETNX/UPDATE/PERSIST/EXPIRE）在单次 L3 锁内原子完成，
 *       无中间态 copyUp 双写 WAL，且在并发写与后台 Flush 交错下零丢更新、零复活；</li>
 *   <li>B1-P0-4（存储层）：历史遗留损坏 {@code TK\x08} 在 {@link VectorIndexSyncStorageEngine}
 *       重建/写入路径中的容错隔离。</li>
 * </ul>
 */
class Batch1CopyUpAndTkNamespaceFalsificationTest {

    @Test
    void b1_p1_7_coldIncrementWritesSingleWalRecordAndFailedIncrementDoesNotCopyUp(@TempDir Path dir)
            throws Exception {
        Path walDir = dir.resolve("wal");
        Path coldDir = dir.resolve("cold");
        WALConfig walCfg = new WALConfig(walDir, 4 * 1024 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        try (MemTable mem = MemTable.create();
             WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine walEngine = new WALStorageEngine(wal, mem);
            TieringReadStorageEngine tiering = new TieringReadStorageEngine(walEngine, cold);

            byte[] counterKey = "cold-ctr".getBytes(StandardCharsets.UTF_8);
            byte[] badIntKey = "cold-not-int".getBytes(StandardCharsets.UTF_8);
            tiering.put(counterKey, "10".getBytes(StandardCharsets.UTF_8), 60_000L);
            tiering.put(badIntKey, "hello".getBytes(StandardCharsets.UTF_8));
            FlushManager.flush(mem, wal, cold);

            assertThat(mem.get(counterKey)).isNull();
            assertThat(mem.get(badIntKey)).isNull();

            // 失败的冷层 INCR 不应留下 copy-up 副产品到热层，也不应删除冷层原值
            assertThatThrownBy(() -> tiering.increment(badIntKey, 1L))
                    .isInstanceOf(NumberFormatException.class);
            assertThat(mem.get(badIntKey)).isNull();
            assertThat(cold.get(badIntKey)).isEqualTo("hello".getBytes(StandardCharsets.UTF_8));

            wal.flushAndForce();
            long beforeWalEntries = countWalPutsForKey(walDir, counterKey);

            // 成功冷层 INCR 仅写 1 条新值 "15" 的 WAL 记录（绝不先写一条旧值 "10" 的 copyUp 记录）
            long next = tiering.increment(counterKey, 5L);
            assertThat(next).isEqualTo(15L);
            assertThat(tiering.get(counterKey)).isEqualTo("15".getBytes(StandardCharsets.UTF_8));
            assertThat(tiering.ttlMillis(counterKey)).isGreaterThan(10_000L);
            assertThat(cold.entry(counterKey)).isNull();

            wal.flushAndForce();
            long afterWalEntries = countWalPutsForKey(walDir, counterKey);
            assertThat(afterWalEntries - beforeWalEntries)
                    .as("atomic cold INCR must emit exactly 1 WAL PUT (no intermediate copyUp PUT)")
                    .isEqualTo(1L);
        }
    }

    @Test
    void b1_p1_7_concurrentColdIncrementAndFlushNeverLoseUpdates(@TempDir Path dir) throws Exception {
        Path walDir = dir.resolve("wal");
        Path coldDir = dir.resolve("cold");
        WALConfig walCfg = new WALConfig(walDir, 8 * 1024 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        try (MemTable mem = MemTable.create();
             WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine walEngine = new WALStorageEngine(wal, mem);
            TieringReadStorageEngine tiering = new TieringReadStorageEngine(walEngine, cold);

            int keyCount = 4;
            byte[][] keys = new byte[keyCount][];
            for (int i = 0; i < keyCount; i++) {
                keys[i] = ("race-ctr-" + i).getBytes(StandardCharsets.UTF_8);
                tiering.put(keys[i], "0".getBytes(StandardCharsets.UTF_8), i % 2 == 0 ? 120_000L : StorageEngine.NO_TTL);
            }
            FlushManager.flush(mem, wal, cold);

            int threads = 8;
            int perThreadIncrements = 40;
            ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean stopFlush = new AtomicBoolean(false);
            List<Future<?>> futures = new ArrayList<>();

            Future<?> flusher = pool.submit(() -> {
                start.await();
                while (!stopFlush.get()) {
                    FlushManager.flush(mem, wal, cold);
                    Thread.sleep(2);
                }
                return null;
            });

            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int round = 0; round < perThreadIncrements; round++) {
                        for (byte[] key : keys) {
                            tiering.increment(key, 1L);
                        }
                    }
                    return null;
                }));
            }

            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
            stopFlush.set(true);
            flusher.get();
            pool.shutdownNow();

            long expected = (long) threads * perThreadIncrements;
            for (int i = 0; i < keyCount; i++) {
                byte[] val = tiering.get(keys[i]);
                assertThat(val).isNotNull();
                assertThat(Long.parseLong(new String(val, StandardCharsets.UTF_8)))
                        .as("key %d must not lose any concurrent cold/hot increment", i)
                        .isEqualTo(expected);
                if (i % 2 == 0) {
                    assertThat(tiering.ttlMillis(keys[i])).isGreaterThan(10_000L);
                } else {
                    assertThat(tiering.ttlMillis(keys[i])).isEqualTo(-1L);
                }
            }
        }
    }

    @Test
    void b1_p1_7_coldPutIfAbsentGetSetPersistAndDeleteUpdateAreAtomic(@TempDir Path dir) throws Exception {
        Path walDir = dir.resolve("wal");
        Path coldDir = dir.resolve("cold");
        WALConfig walCfg = new WALConfig(walDir, 4 * 1024 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        try (MemTable mem = MemTable.create();
             WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            WALStorageEngine walEngine = new WALStorageEngine(wal, mem);
            TieringReadStorageEngine tiering = new TieringReadStorageEngine(walEngine, cold);

            byte[] kNx = "cold-nx".getBytes(StandardCharsets.UTF_8);
            byte[] kGs = "cold-gs".getBytes(StandardCharsets.UTF_8);
            byte[] kUpdDel = "cold-upd-del".getBytes(StandardCharsets.UTF_8);
            byte[] kPersist = "cold-persist".getBytes(StandardCharsets.UTF_8);
            tiering.put(kNx, "orig".getBytes(StandardCharsets.UTF_8));
            tiering.put(kGs, "old-gs".getBytes(StandardCharsets.UTF_8), 60_000L);
            tiering.put(kUpdDel, "to-remove".getBytes(StandardCharsets.UTF_8));
            tiering.put(kPersist, "stay".getBytes(StandardCharsets.UTF_8), 60_000L);
            FlushManager.flush(mem, wal, cold);

            // 1. 并发 SETNX 绝不能覆盖冷键
            AtomicInteger wins = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            CountDownLatch latch = new CountDownLatch(1);
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int id = i;
                fs.add(pool.submit(() -> {
                    latch.await();
                    if (tiering.putIfAbsent(kNx, ("v" + id).getBytes(StandardCharsets.UTF_8))) {
                        wins.incrementAndGet();
                    }
                    return null;
                }));
            }
            latch.countDown();
            for (Future<?> f : fs) {
                f.get();
            }
            pool.shutdownNow();
            assertThat(wins.get()).isZero();
            assertThat(tiering.get(kNx)).isEqualTo("orig".getBytes(StandardCharsets.UTF_8));

            // 2. 冷键 GETSET 单 WAL 返回旧值并清 TTL
            wal.flushAndForce();
            long gsWalBefore = countWalPutsForKey(walDir, kGs);
            byte[] oldGs = tiering.getSet(kGs, "new-gs".getBytes(StandardCharsets.UTF_8));
            assertThat(oldGs).isEqualTo("old-gs".getBytes(StandardCharsets.UTF_8));
            assertThat(tiering.get(kGs)).isEqualTo("new-gs".getBytes(StandardCharsets.UTF_8));
            assertThat(tiering.ttlMillis(kGs)).isEqualTo(-1L);
            assertThat(cold.entry(kGs)).isNull();
            wal.flushAndForce();
            assertThat(countWalPutsForKey(walDir, kGs) - gsWalBefore).isEqualTo(1L);

            // 3. 冷键 update 返回 null 时彻底删除热+冷，绝不复活
            assertThat(tiering.update(kUpdDel, cur -> {
                assertThat(cur).isEqualTo("to-remove".getBytes(StandardCharsets.UTF_8));
                return null;
            })).isNull();
            assertThat(tiering.get(kUpdDel)).isNull();
            assertThat(cold.entry(kUpdDel)).isNull();

            // 4. 冷键 PERSIST 原子移除 TTL 且只写 1 条 WAL
            wal.flushAndForce();
            long pWalBefore = countWalPutsForKey(walDir, kPersist);
            assertThat(tiering.persist(kPersist)).isTrue();
            assertThat(tiering.ttlMillis(kPersist)).isEqualTo(-1L);
            assertThat(tiering.persist(kPersist)).isFalse();
            wal.flushAndForce();
            assertThat(countWalPutsForKey(walDir, kPersist) - pWalBefore).isEqualTo(1L);
        }
    }

    @Test
    void b1_p0_4_vectorRehydrateAndPutSurviveLegacyCorruptTk08() {
        try (MemTable mem = MemTable.create()) {
            VectorIndexStore store = new VectorIndexStore(2);
            VectorIndexSyncStorageEngine sync = new VectorIndexSyncStorageEngine(mem, store);

            byte[] corruptKey = "legacy-bad-tk08".getBytes(StandardCharsets.UTF_8);
            byte[] corruptVal = new byte[]{'T', 'K', 8, 'b', 'a', 'd'};
            byte[] validKey = "valid-vec".getBytes(StandardCharsets.UTF_8);
            byte[] validVal = MultiModelCodec.encodeVector(new float[]{1.0f, 2.0f});

            // 直接灌入底层 MemTable 模拟升级前遗留的原始 TK\x08 字符串
            mem.put(corruptKey, corruptVal);
            mem.put(validKey, validVal);

            int rehydrated = sync.rehydrateFromStorage();
            assertThat(rehydrated).isEqualTo(1);
            assertThat(store.size()).isEqualTo(1);

            // 写路径遇到非法 TK\x08 也应防御跳过而非抛未捕获异常打崩服务
            byte[] corruptKey2 = "legacy-bad-tk08-2".getBytes(StandardCharsets.UTF_8);
            sync.put(corruptKey2, corruptVal);
            assertThat(store.size()).isEqualTo(1);
        }
    }

    private static long countWalPutsForKey(Path walDir, byte[] key) throws Exception {
        long count = 0;
        try (var files = Files.list(walDir)) {
            for (Path p : files.toList()) {
                String name = p.getFileName().toString();
                if (!name.endsWith(".log")) {
                    continue;
                }
                try (WALReader reader = new WALReader(p)) {
                    WALEntry e;
                    while ((e = reader.next()) != null) {
                        if (e.operation() == WALEntry.Operation.PUT
                                && Arrays.equals(e.key(), key)) {
                            count++;
                        }
                    }
                }
            }
        }
        return count;
    }
}
