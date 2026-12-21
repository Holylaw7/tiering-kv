package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.concurrency.hotkey.HotKeyDetector;
import io.tieringkv.concurrency.hotkey.HotKeyPolicy;
import io.tieringkv.concurrency.hotkey.HotKeyReadCache;
import io.tieringkv.concurrency.hotkey.HotKeyStorageEngine;
import io.tieringkv.memory.AllocationTracker;
import io.tieringkv.memory.DirectBufferPool;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.WriteOp;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.tiering.TieringController;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.tiering.TieringStorageEngine;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 10C（ADR-0396）堆外池 4× 降本、putOwned 零拷贝与冷层范围围栏剪枝证伪测试。
 */
class Wave10CStoragePoolAndFenceTest {

    @Test
    void sstable4KiBBlocksHit4KiBBucketSaving75PercentOffHeapAndRejectNonStandardRelease(@TempDir Path dir)
            throws Exception {
        AllocationTracker tracker = new AllocationTracker();
        MemoryPool pool = new MemoryPool(tracker);
        BlockCache blockCache = new BlockCache(new CachePolicy(512), pool);
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(dir);

        try (ColdStorageEngine cold = new ColdStorageEngine(cfg, blockCache, new IOStatistics(), false)) {
            List<KeyValueEntry> entries = new ArrayList<>(2000);
            byte[] val = "v".repeat(64).getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 2000; i++) {
                byte[] k = String.format("blk:%06d", i).getBytes(StandardCharsets.UTF_8);
                entries.add(KeyValueEntry.live(k, val, 1000L, StorageEngine.NO_TTL, i + 1L));
            }
            cold.writeTable(entries);

            for (int i = 0; i < 2000; i += 20) {
                byte[] k = String.format("blk:%06d", i).getBytes(StandardCharsets.UTF_8);
                assertThat(cold.get(k)).isEqualTo(val);
            }
            int cachedBlocks = blockCache.size();
            assertThat(cachedBlocks).isGreaterThan(20);
            // 关键红线断言：满 4 KiB 块命中 4,096 B 桶，更小的尾块命中更紧凑细粒度桶（ADR-0407），总堆外严守 <= cachedBlocks * 4096 B
            assertThat(tracker.snapshot().liveBytes())
                    .isPositive()
                    .isLessThanOrEqualTo(cachedBlocks * 4096L);
        }

        // 存量 4,113 B 旧块经 ADR-0407 16 档细粒度对齐命中 4,608 B 桶（较旧 8,192 B 再省 43.7%），且非标准小缓冲绝不污染池桶
        DirectBufferPool rawPool = new DirectBufferPool(new AllocationTracker());
        ByteBuffer legacy = rawPool.allocate(4113);
        assertThat(legacy.capacity()).isEqualTo(4608);
        rawPool.release(legacy);

        ByteBuffer nonStandard = ByteBuffer.allocateDirect(100);
        rawPool.release(nonStandard);
        ByteBuffer fresh4k = rawPool.allocate(4096);
        assertThat(fresh4k.capacity()).isEqualTo(4096);
        assertThat(fresh4k).isNotSameAs(nonStandard);
    }

    @Test
    void coldStorageRangeFencePruningSkipsOutOfRangeTables(@TempDir Path dir) throws Exception {
        ColdStorageEngine.Config cfg = new ColdStorageEngine.Config(dir, 4096, 10.0, 4L << 20, 16);
        byte[] val = "payload".getBytes(StandardCharsets.UTF_8);

        try (ColdStorageEngine writer = new ColdStorageEngine(cfg)) {
            for (char prefix : new char[]{'a', 'b', 'c', 'd'}) {
                List<KeyValueEntry> batch = new ArrayList<>(50);
                for (int i = 0; i < 50; i++) {
                    byte[] k = String.format("%c%03d", prefix, i).getBytes(StandardCharsets.UTF_8);
                    batch.add(KeyValueEntry.live(k, val, 1000L, StorageEngine.NO_TTL, i + 1L));
                }
                writer.writeTable(batch);
            }
        }

        // 重新冷启动：越界点查应全部被范围围栏剪枝（跳过全部 4 张表且 0 BlockCache 读）
        BlockCache cache = new BlockCache(new CachePolicy(64), new MemoryPool());
        IOStatistics stats = new IOStatistics();
        try (ColdStorageEngine reader = new ColdStorageEngine(cfg, cache, stats, false)) {
            assertThat(reader.rangePrunedTableCount()).isZero();
            assertThat(reader.get("0000".getBytes(StandardCharsets.UTF_8))).isNull();
            assertThat(reader.get("e000".getBytes(StandardCharsets.UTF_8))).isNull();
            assertThat(reader.rangePrunedTableCount()).isEqualTo(8L);
            assertThat(cache.size()).isZero();

            // 命中表 b（按新→旧遍历 d、c、b、a）：先剪枝 d 和 c，命中 b 立即返回，仅缓存 1 个块
            assertThat(reader.get("b025".getBytes(StandardCharsets.UTF_8))).isEqualTo(val);
            assertThat(reader.rangePrunedTableCount()).isEqualTo(10L);
            assertThat(cache.size()).isEqualTo(1);
        }
    }

    @Test
    void putOwnedTransfersOwnershipWithoutCloneWhilePutKeepsDefensiveCopy(@TempDir Path dir) throws Exception {
        MemTable mem = MemTable.create();
        WALConfig walCfg = new WALConfig(dir.resolve("wal"), 1 << 20, WALConfig.FsyncPolicy.NO);
        ColdStorageEngine.Config coldCfg = ColdStorageEngine.Config.defaults(dir.resolve("cold"));
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(coldCfg);
             TieringController controller = new TieringController(
                     TieringController.Config.defaults(dir.resolve("mig")),
                     mem.memoryManager(), mem, wal, cold)) {
            WALStorageEngine walStorage = new WALStorageEngine(wal, mem);
            HotKeyPolicy hkPolicy = HotKeyPolicy.defaults();
            HotKeyReadCache hkCache = new HotKeyReadCache(new HotKeyDetector(hkPolicy), hkPolicy, walStorage);
            StorageEngine fullChain = new TieringReadStorageEngine(
                    new TieringStorageEngine(new HotKeyStorageEngine(walStorage, hkCache), controller),
                    cold);

            // 1. 标准 put 保持防御性拷贝契约
            byte[] k1 = "k-defensive".getBytes(StandardCharsets.UTF_8);
            byte[] v1 = "orig-val".getBytes(StandardCharsets.UTF_8);
            fullChain.put(k1, v1);
            v1[0] = 'X';
            assertThat(fullChain.get(k1)).isEqualTo("orig-val".getBytes(StandardCharsets.UTF_8));

            // 2. putOwned 与 WriteOp.putOwned 零拷贝直接转交数组所有权入 MemTable
            byte[] k2 = "k-owned-single".getBytes(StandardCharsets.UTF_8);
            byte[] v2 = "owned-val-single".getBytes(StandardCharsets.UTF_8);
            fullChain.putOwned(k2, v2, StorageEngine.NO_TTL);
            assertThat(mem.getEntry(k2).key()).isSameAs(k2);
            assertThat(mem.getEntry(k2).value()).isSameAs(v2);

            byte[] k3 = "k-owned-batch".getBytes(StandardCharsets.UTF_8);
            byte[] v3 = "owned-val-batch".getBytes(StandardCharsets.UTF_8);
            fullChain.applyWriteBatch(0, List.of(WriteOp.putOwned(k3, v3)));
            assertThat(mem.getEntry(k3).key()).isSameAs(k3);
            assertThat(mem.getEntry(k3).value()).isSameAs(v3);
        } finally {
            mem.close();
        }
    }
}
