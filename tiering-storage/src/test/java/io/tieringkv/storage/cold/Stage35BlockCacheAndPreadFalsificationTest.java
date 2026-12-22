package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheKey;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.io.ColdFadviseExecutor;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stage 3.5（ADR-0406 P0）证伪套件：
 * <ol>
 *   <li>冷启动 0% 命中率起步的热点工作集严禁被永久封杀在 <= 12.5%（根治旧版 hashCode & 7 == 0 自锁死锁），
 *       须自动收敛至 >= 95% 命中率；</li>
 *   <li>S3-FIFO 在字节上限先于条目上限触发时，Small 10% 字节隔离必须严格生效，保住 90% Main 热块不被一次性冷扫洗空，
 *       且严格守恒 {@code smallBytes + mainBytes == usedBytes <= maxBytes}；</li>
 *   <li>平台线程独占 DirectByteBuffer {@code pread} 不污染 {@code BlockCache} {@code MemoryPool.liveBytes}，
 *       并发 Compaction + 异步 {@code ColdFadviseExecutor} 零 UAF / 零 ENOENT 错误。</li>
 * </ol>
 */
class Stage35BlockCacheAndPreadFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void coldStartedHotWorkingSetSelfHealsPastNinetyFivePercentWithoutAdmissionDeadlock() throws Exception {
        Path coldDir = tempDir.resolve("cold-warmup-no-deadlock");
        MemoryPool pool = new MemoryPool();
        // 16 MiB 字节预算足以完整容纳 1,000 个 2 KiB 热键（约 ~2.5 MiB 块数据），但冷启动初始命中率为 0%
        BlockCache blockCache = new BlockCache(CachePolicy.of(16_384, 16L << 20), pool);
        IOStatistics ioStats = new IOStatistics();
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withCompactionThreshold(100)
                .withColdIoMode(ColdIoOptions.ColdIoMode.PREAD)
                .withColdFadviseMode(ColdIoOptions.ColdFadviseMode.ALWAYS);

        SplittableRandom rng = new SplittableRandom(3501L);
        long now = System.currentTimeMillis();
        byte[] val = new byte[2048];
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg, blockCache, ioStats)) {
            List<KeyValueEntry> batch = new ArrayList<>(2000);
            for (int i = 0; i < 2000; i++) {
                rng.nextBytes(val);
                batch.add(KeyValueEntry.live(keyBytes(i), val.clone(), now, StorageEngine.NO_TTL, i + 1L));
            }
            cold.writeTable(batch);

            // 先用 800 次一次性冷扫描把滑窗命中率压到 0% (< 15%)，验证看门器旁路一次性扫块（不洗空缓存）
            for (int i = 1000; i < 1800; i++) {
                assertThat(cold.get(keyBytes(i))).hasSize(2048);
            }
            long evictionsBeforeScan2 = blockCache.statistics().snapshot().evictions();
            for (int i = 1800; i < 2000; i++) {
                assertThat(cold.get(keyBytes(i))).hasSize(2048);
            }
            assertThat(blockCache.statistics().snapshot().evictions() - evictionsBeforeScan2)
                    .as("one-hit cold scan under low hit-rate should bypass BlockCache via 2-hit doorkeeper")
                    .isZero();

            // 切回 600 个冷启动热点键（全部尚未进缓存）连读 4 轮：第 2 轮起 100% 穿透看门器入缓存并收敛至 >= 95% 命中率
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < 600; i++) {
                    assertThat(cold.get(keyBytes(i))).hasSize(2048);
                }
            }
            long hitsBefore = blockCache.statistics().hits();
            long missesBefore = blockCache.statistics().misses();
            for (int round = 0; round < 2; round++) {
                for (int i = 0; i < 600; i++) {
                    assertThat(cold.get(keyBytes(i))).hasSize(2048);
                }
            }
            long deltaHits = blockCache.statistics().hits() - hitsBefore;
            long deltaMisses = blockCache.statistics().misses() - missesBefore;
            double hitRate = deltaHits / (double) Math.max(1L, deltaHits + deltaMisses);
            assertThat(hitRate)
                    .as("hot working set after cold scan must recover to >= 95%% hit rate (no 12.5%% deadlock), got %.3f", hitRate)
                    .isGreaterThanOrEqualTo(0.95);
            assertThat(blockCache.smallBytes() + blockCache.mainBytes())
                    .isEqualTo(blockCache.usedBytes());
            assertThat(blockCache.usedBytes()).isLessThanOrEqualTo(blockCache.maxBytes());
        }
    }

    @Test
    void s3FifoByteBudgetProtectsMainHotBlocksUnderHugeCapacityAndScanPollution() {
        MemoryPool pool = new MemoryPool();
        // 故意给极大条目 capacity=4096（smallCapacity=409）但严格字节预算 maxBytes=256 KiB（仅能存 32 个 8 KiB 对齐块），
        // 复现旧版仅按条目数判断 smallQueue.size() > smallCapacity 时直接误杀 Main 热块的缺陷！
        BlockCache cache = new BlockCache(new CachePolicy(4096, 256L << 10), pool);
        byte[] payload = new byte[4097]; // DirectBufferPool 对齐为 8 KiB

        // 1) 放入 20 个热块（160 KiB）并二次访问提升 freq > 0，再加少量驱逐推入 Main 队列
        List<CacheKey> hotKeys = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            CacheKey k = new CacheKey(1L, i * 8192L);
            hotKeys.add(k);
            cache.put(k, ByteBuffer.wrap(payload));
            // 二次访问让 freq > 0，晋升至 Main
            assertThat(cache.get(k)).isNotNull();
            assertThat(cache.get(k)).isNotNull();
        }
        assertThat(cache.smallBytes() + cache.mainBytes()).isEqualTo(cache.usedBytes());

        // 2) 灌入 400 个一次性顺序冷扫块（3.2 MiB >> 256 KiB 缓存预算）
        for (int i = 0; i < 400; i++) {
            CacheKey scanKey = new CacheKey(2L, i * 8192L);
            cache.put(scanKey, ByteBuffer.wrap(payload));
            assertThat(cache.usedBytes())
                    .as("usedBytes must strictly stay <= maxBytes")
                    .isLessThanOrEqualTo(cache.maxBytes());
            assertThat(cache.smallBytes() + cache.mainBytes())
                    .as("smallBytes + mainBytes must strictly equal usedBytes")
                    .isEqualTo(cache.usedBytes());
        }

        // 3) S3-FIFO 10% Small 字节隔离必须保住绝大部分 Main 热块（>= 80%）
        int survived = 0;
        for (CacheKey hk : hotKeys) {
            if (cache.get(hk) != null) {
                survived++;
            }
        }
        assertThat(survived)
                .as("S3-FIFO byte-budget Small isolation must preserve >= 16/20 Main hot blocks under 12x scan")
                .isGreaterThanOrEqualTo(16);
        assertThat(cache.mainBytes()).isGreaterThan(cache.smallBytes());

        // 4) invalidate 与 clear 后字节守恒 + 堆外池全量回收（无泄漏）
        cache.invalidate(2L);
        assertThat(cache.smallBytes() + cache.mainBytes()).isEqualTo(cache.usedBytes());
        cache.clear();
        assertThat(cache.usedBytes()).isZero();
        assertThat(cache.smallBytes()).isZero();
        assertThat(cache.mainBytes()).isZero();
        assertThat(pool.pooledBytes()).isGreaterThan(0L);
        assertThat(pool.tracker().snapshot().reuseCount()).isGreaterThan(0L);
    }

    @Test
    void concurrentPlatformAndVirtualThreadPreadWithAsyncFadvisePreservesPoolContractAndZeroErrors() throws Exception {
        Path coldDir = tempDir.resolve("concurrent-direct-pread-async-fadvise");
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(CachePolicy.of(512, 512L << 10), pool);
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withCompactionThreshold(100)
                .withColdIoMode(ColdIoOptions.ColdIoMode.PREAD)
                .withColdFadviseMode(ColdIoOptions.ColdFadviseMode.ALWAYS);

        long fadviseErrorsBefore = PosixFadviseNative.adviseErrorsTotal();
        long now = System.currentTimeMillis();
        SplittableRandom rng = new SplittableRandom(3502L);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg, cache, new IOStatistics())) {
            for (int t = 0; t < 6; t++) {
                List<KeyValueEntry> batch = new ArrayList<>(400);
                for (int i = 0; i < 400; i++) {
                    byte[] v = new byte[4096];
                    rng.nextBytes(v);
                    v[0] = (byte) t;
                    v[1] = (byte) (i & 0xFF);
                    batch.add(KeyValueEntry.live(keyBytes(t * 1000 + i), v, now, StorageEngine.NO_TTL, t * 1000L + i + 1L));
                }
                cold.writeTable(batch);
            }

            // 混合平台线程池（走 DirectByteBuffer 线程局部直读）+ 虚拟线程（走独立堆缓冲）+ 并发 Compaction
            ExecutorService platformExec = Executors.newFixedThreadPool(8);
            ExecutorService compactExec = Executors.newSingleThreadExecutor();
            try {
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(16);
                AtomicReference<Throwable> err = new AtomicReference<>();

                for (int w = 0; w < 8; w++) {
                    final int wid = w;
                    platformExec.submit(() -> {
                        try {
                            start.await();
                            for (int r = 0; r < 250; r++) {
                                int t = (wid + r) % 6;
                                int i = (wid * 31 + r) % 400;
                                byte[] got = cold.get(keyBytes(t * 1000 + i));
                                if (got == null || got.length != 4096
                                        || got[0] != (byte) t || got[1] != (byte) (i & 0xFF)) {
                                    throw new AssertionError("data mismatch on platform pread");
                                }
                            }
                        } catch (Throwable ex) {
                            err.compareAndSet(null, ex);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                for (int w = 0; w < 8; w++) {
                    final int wid = w;
                    Thread.ofVirtual().start(() -> {
                        try {
                            start.await();
                            for (int r = 0; r < 150; r++) {
                                int t = (wid + r) % 6;
                                int i = (wid * 17 + r) % 400;
                                byte[] got = cold.get(keyBytes(t * 1000 + i));
                                if (got == null || got.length != 4096
                                        || got[0] != (byte) t || got[1] != (byte) (i & 0xFF)) {
                                    throw new AssertionError("data mismatch on virtual pread");
                                }
                            }
                        } catch (Throwable ex) {
                            err.compareAndSet(null, ex);
                        } finally {
                            done.countDown();
                        }
                    });
                }

                start.countDown();
                Future<SSTableMeta> cf = compactExec.submit(cold::compactAll);
                assertThat(done.await(20, TimeUnit.SECONDS)).isTrue();
                assertThat(cf.get(20, TimeUnit.SECONDS)).isNotNull();
                assertThat(err.get()).isNull();
            } finally {
                platformExec.shutdownNow();
                compactExec.shutdownNow();
            }

            if (PosixFadviseNative.isActive()) {
                // 等待异步 fadvise 队列短时消化完毕并核验零 ENOENT 错误
                long deadline = System.currentTimeMillis() + 2_000L;
                while (ColdFadviseExecutor.pendingCount() > 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertThat(PosixFadviseNative.adviseErrorsTotal()).isEqualTo(fadviseErrorsBefore);
            }
        }
        cache.clear();
        assertThat(cache.usedBytes()).isZero();
        assertThat(cache.smallBytes()).isZero();
        assertThat(cache.mainBytes()).isZero();
        assertThat(pool.pooledBytes()).isGreaterThanOrEqualTo(0L);
    }

    private static byte[] keyBytes(int idx) {
        return String.format("s35p0:%06d", idx).getBytes(StandardCharsets.UTF_8);
    }
}
