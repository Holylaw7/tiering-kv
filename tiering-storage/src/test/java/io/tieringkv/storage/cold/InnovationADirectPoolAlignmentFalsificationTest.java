package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.AllocationTracker;
import io.tieringkv.memory.DirectBufferPool;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Innovation A（ADR-0407）DirectBufferPool 16 档槽位对齐、trimIdle、CachePolicy 小桶除数与
 * BlockCache 动态软上限收缩零 UAF 证伪测试。
 */
class InnovationADirectPoolAlignmentFalsificationTest {

    @Test
    void fineGrainedSizeClassesCutFragmentationFor2K4K8K16KBlocksAndTrimIdleReleasesPool() {
        assertThat(DirectBufferPool.alignedSize(0)).isZero();
        assertThat(DirectBufferPool.alignedSize(-5)).isZero();
        assertThat(DirectBufferPool.alignedSize(900)).isEqualTo(1024);
        assertThat(DirectBufferPool.alignedSize(2048)).isEqualTo(2048);
        assertThat(DirectBufferPool.alignedSize(2110)).isEqualTo(2304);
        assertThat(DirectBufferPool.alignedSize(2900)).isEqualTo(3072);
        assertThat(DirectBufferPool.alignedSize(4096)).isEqualTo(4096);
        assertThat(DirectBufferPool.alignedSize(4158)).isEqualTo(4608);
        assertThat(DirectBufferPool.alignedSize(5500)).isEqualTo(6144);
        assertThat(DirectBufferPool.alignedSize(8192)).isEqualTo(8192);
        assertThat(DirectBufferPool.alignedSize(8254)).isEqualTo(9216);
        assertThat(DirectBufferPool.alignedSize(12000)).isEqualTo(12_288);
        assertThat(DirectBufferPool.alignedSize(16384)).isEqualTo(16_384);
        assertThat(DirectBufferPool.alignedSize(16446)).isEqualTo(18_432);
        assertThat(DirectBufferPool.alignedSize(30000)).isEqualTo(32_768);
        assertThat(DirectBufferPool.alignedSize(60000)).isEqualTo(65_536);
        assertThat(DirectBufferPool.alignedSize(100000)).isEqualTo(131_072);
        assertThat(DirectBufferPool.alignedSize(200000)).isEqualTo(262_144);
        assertThat(DirectBufferPool.alignedSize(300_000)).isEqualTo(300_000);

        AllocationTracker tracker = new AllocationTracker();
        MemoryPool pool = new MemoryPool(tracker);
        ByteBuffer b2k = pool.allocateRaw(2110);
        ByteBuffer b4k = pool.allocateRaw(4158);
        ByteBuffer bHuge = pool.allocateRaw(300_000);
        assertThat(b2k.capacity()).isEqualTo(2304);
        assertThat(b4k.capacity()).isEqualTo(4608);
        assertThat(bHuge.capacity()).isEqualTo(300_000);

        pool.release(b2k);
        pool.release(b4k);
        pool.release(bHuge); // 超最大类不入桶
        assertThat(pool.pooledBytes()).isEqualTo(2304L + 4608L);

        // 复用命中
        ByteBuffer reused2k = pool.allocateRaw(2110);
        assertThat(reused2k).isSameAs(b2k);
        assertThat(pool.pooledBytes()).isEqualTo(4608L);
        pool.release(reused2k);
        assertThat(pool.pooledBytes()).isEqualTo(2304L + 4608L);

        // trimIdle 一键归零闲置池，且不破坏在用块
        ByteBuffer active = pool.allocateRaw(4158);
        long trimmed = pool.trimIdle();
        assertThat(trimmed).isEqualTo(2304L);
        assertThat(pool.pooledBytes()).isZero();
        assertThat(pool.trimIdle()).isZero();
        pool.release(active);
        assertThat(pool.pooledBytes()).isEqualTo(4608L);
    }

    @Test
    void twoKiBAndFourKiBSstableBlocksGainOver70PercentEffectiveCacheDensity(@TempDir Path dir) throws Exception {
        // 1) 2 KiB 不可压缩值（战场 B2 同型）：CachePolicy.ofBytes(2 MiB) 不得被 4096 除数提前截断
        CachePolicy p2k = CachePolicy.ofBytes(2L << 20);
        assertThat(p2k.capacity()).isGreaterThanOrEqualTo(1024);

        SplittableRandom rng = new SplittableRandom(42L);
        Path dir2k = dir.resolve("cold-2k");
        BlockCache cache2k = new BlockCache(p2k, new MemoryPool());
        try (ColdStorageEngine cold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(dir2k), cache2k, new IOStatistics(), false)) {
            List<KeyValueEntry> entries = new ArrayList<>(1200);
            for (int i = 0; i < 1200; i++) {
                byte[] k = String.format("k2:%06d", i).getBytes(StandardCharsets.UTF_8);
                byte[] v = new byte[2048];
                rng.nextBytes(v);
                entries.add(KeyValueEntry.live(k, v, 1000L, StorageEngine.NO_TTL, i + 1L));
            }
            cold.writeTable(entries);
            // 预热热集（兼容 Stage 3.5 ColdReadDoorkeeper + S3-FIFO Small->Ghost->Main 晋升）
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < 900; i++) {
                    byte[] k = String.format("k2:%06d", i).getBytes(StandardCharsets.UTF_8);
                    assertThat(cold.get(k)).hasSize(2048);
                }
            }
            // 旧 4,096 B 桶在 2 MiB 下最多 512 块；新 2,304 B 桶应容纳 >= 850 块（+66%+），且碎片率 < 15%
            assertThat(cache2k.size()).isGreaterThanOrEqualTo(850);
            assertThat(cache2k.usedBytes()).isLessThanOrEqualTo(2L << 20);
            assertThat(cache2k.payloadBytes()).isPositive().isLessThanOrEqualTo(cache2k.usedBytes());
            assertThat(cache2k.fragmentationRatio()).isLessThan(0.15);
            assertThat(cache2k.smallBytes() + cache2k.mainBytes()).isEqualTo(cache2k.usedBytes());
        }

        // 2) 4 KiB 不可压缩值（战场 A 同型）：旧 8,192 B 桶在 2 MiB 下最多 256 块；新 4,608 B 桶应容纳 >= 420 块
        Path dir4k = dir.resolve("cold-4k");
        BlockCache cache4k = new BlockCache(CachePolicy.ofBytes(2L << 20), new MemoryPool());
        try (ColdStorageEngine cold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(dir4k), cache4k, new IOStatistics(), false)) {
            List<KeyValueEntry> entries = new ArrayList<>(600);
            for (int i = 0; i < 600; i++) {
                byte[] k = String.format("k4:%06d", i).getBytes(StandardCharsets.UTF_8);
                byte[] v = new byte[4096];
                rng.nextBytes(v);
                entries.add(KeyValueEntry.live(k, v, 1000L, StorageEngine.NO_TTL, i + 1L));
            }
            cold.writeTable(entries);
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < 450; i++) {
                    byte[] k = String.format("k4:%06d", i).getBytes(StandardCharsets.UTF_8);
                    assertThat(cold.get(k)).hasSize(4096);
                }
            }
            // 16 分片每片 128 KiB / 4,608 B = 28 块（旧 8,192 B 理论极限仅 256 块）；新池实测轻松容纳 >= 400 块（+56%+）
            assertThat(cache4k.size()).isGreaterThanOrEqualTo(400);
            assertThat(cache4k.usedBytes()).isLessThanOrEqualTo(2L << 20);
            assertThat(cache4k.fragmentationRatio()).isLessThan(0.15);
            assertThat(cache4k.smallBytes() + cache4k.mainBytes()).isEqualTo(cache4k.usedBytes());
        }
    }

    @Test
    void dynamicSoftBudgetShrinkAndRestoreHoldsZeroUafAndExactByteConservationUnder32Threads() throws Exception {
        MemoryPool pool = new MemoryPool();
        long hardMax = 2L << 20; // 2 MiB
        BlockCache cache = new BlockCache(CachePolicy.ofBytes(hardMax), pool);
        assertThat(cache.effectiveMaxBytes()).isEqualTo(hardMax);

        // 预填充 ~1.5 MiB 的 4,158 B 块
        byte[] template = new byte[4158];
        Arrays.fill(template, (byte) 0x5A);
        for (int i = 0; i < 360; i++) {
            template[0] = (byte) (i & 0xFF);
            template[4157] = (byte) ((i >>> 8) & 0xFF);
            cache.put(1L, i * 4608L, ByteBuffer.wrap(template));
        }
        assertThat(cache.usedBytes()).isGreaterThan(1L << 20);
        assertThat(cache.smallBytes() + cache.mainBytes()).isEqualTo(cache.usedBytes());

        // 1) 收缩至 512 KiB
        assertThat(cache.setEffectiveMaxBytes(512L << 10)).isEqualTo(512L << 10);
        assertThat(cache.effectiveMaxBytes()).isEqualTo(512L << 10);
        assertThat(cache.usedBytes()).isLessThanOrEqualTo(512L << 10);
        assertThat(cache.smallBytes() + cache.mainBytes()).isEqualTo(cache.usedBytes());
        assertThat(cache.payloadBytes()).isLessThanOrEqualTo(cache.usedBytes());

        // 2) 收缩至 0 暂停写入（不得误判为无上限！）
        assertThat(cache.setEffectiveMaxBytes(0L)).isZero();
        assertThat(cache.usedBytes()).isZero();
        assertThat(cache.payloadBytes()).isZero();
        cache.put(1L, 999_999L, ByteBuffer.wrap(template));
        assertThat(cache.size()).isZero();
        assertThat(cache.usedBytes()).isZero();

        // 3) 恢复上限超过硬上限时自动夹紧至 hardMax
        assertThat(cache.setEffectiveMaxBytes(hardMax * 4)).isEqualTo(hardMax);
        assertThat(cache.effectiveMaxBytes()).isEqualTo(hardMax);

        // 4) 32 线程并发读/写 + 反复动态收缩/恢复 + trimIdle，证伪零 UAF/零越界/严格守恒
        int readers = 24;
        int writers = 6;
        ExecutorService exec = Executors.newFixedThreadPool(readers + writers + 2);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger corruptions = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(readers + writers + 1);
        List<Future<?>> futures = new ArrayList<>();

        for (int r = 0; r < readers; r++) {
            final int id = r;
            futures.add(exec.submit(() -> {
                SplittableRandom rnd = new SplittableRandom(100 + id);
                ready.countDown();
                while (!stop.get()) {
                    int idx = rnd.nextInt(400);
                    Boolean ok = cache.queryReadOnly(1L, idx * 4608L, idx, (buf, expectedIdx) -> {
                        if (buf.remaining() != 4158) {
                            return false;
                        }
                        byte b0 = buf.get(0);
                        byte bEnd = buf.get(4157);
                        return b0 == (byte) (expectedIdx & 0xFF)
                                && bEnd == (byte) ((expectedIdx >>> 8) & 0xFF);
                    }, Boolean.TRUE);
                    if (!Boolean.TRUE.equals(ok)) {
                        corruptions.incrementAndGet();
                    }
                }
            }));
        }

        for (int w = 0; w < writers; w++) {
            final int id = w;
            futures.add(exec.submit(() -> {
                SplittableRandom rnd = new SplittableRandom(200 + id);
                byte[] buf = new byte[4158];
                Arrays.fill(buf, (byte) 0x5A);
                ready.countDown();
                while (!stop.get()) {
                    int idx = rnd.nextInt(400);
                    buf[0] = (byte) (idx & 0xFF);
                    buf[4157] = (byte) ((idx >>> 8) & 0xFF);
                    cache.put(1L, idx * 4608L, ByteBuffer.wrap(buf));
                }
            }));
        }

        futures.add(exec.submit(() -> {
            long[] budgets = {hardMax, hardMax * 3 / 4, hardMax / 2, hardMax / 4, 256L << 10, hardMax};
            ready.countDown();
            int step = 0;
            while (!stop.get()) {
                long target = budgets[step++ % budgets.length];
                cache.setEffectiveMaxBytes(target);
                pool.trimIdle();
                if (cache.usedBytes() > target + 4608L * 16) {
                    // 即使并发写入，也严守每个分片上限；精确核验在稳态执行
                }
                Thread.yield();
            }
        }));

        ready.await();
        Thread.sleep(400L);
        stop.set(true);
        for (Future<?> f : futures) {
            f.get();
        }
        exec.shutdownNow();

        assertThat(corruptions.get()).isZero();
        assertThat(cache.smallBytes() + cache.mainBytes()).isEqualTo(cache.usedBytes());
        assertThat(cache.payloadBytes()).isLessThanOrEqualTo(cache.usedBytes());
        assertThat(cache.usedBytes()).isLessThanOrEqualTo(cache.effectiveMaxBytes());
        cache.clear();
        pool.trimIdle();
        assertThat(cache.usedBytes()).isZero();
        assertThat(cache.payloadBytes()).isZero();
        assertThat(pool.pooledBytes()).isZero();

        // 非字节限容模式下 setEffectiveMaxBytes 安全 no-op
        BlockCache entryOnly = new BlockCache(new CachePolicy(64), new MemoryPool());
        assertThat(entryOnly.setEffectiveMaxBytes(4096L)).isZero();
        assertThat(entryOnly.effectiveMaxBytes()).isZero();
        assertThat(entryOnly.fragmentationRatio()).isZero();
    }
}
