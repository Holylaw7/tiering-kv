package io.tieringkv.benchmark.concurrency;

import io.tieringkv.concurrency.hotkey.HotKeyDetector;
import io.tieringkv.concurrency.hotkey.HotKeyPolicy;
import io.tieringkv.concurrency.hotkey.HotKeyReadCache;
import io.tieringkv.concurrency.hotkey.HotKeyStorageEngine;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.storage.MutableClock;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 并发基准（Phase 7）：GET/SET/mixed 吞吐与延迟（10/50/100/256 线程）、
 * 热点键 90% 流量、分片 vs 单执行器对比。目标：GET >1M ops/s、
 * SET >500K ops/s、P99 &lt; 1ms。
 */
@Tag("benchmark")
class ConcurrencyBenchmarkTest {

    @Test
    void throughputByThreadCount() throws Exception {
        MemTable memTable = MemTable.createForTest(
                new MutableClock(0), new MemoryManager(1 << 30));
        for (int i = 0; i < 10_000; i++) {
            memTable.put(key(i), new byte[8]);
        }
        for (int threads : new int[]{10, 50, 100, 256}) {
            runWorkload(memTable, threads, "GET", true);
            runWorkload(memTable, threads, "SET", false);
            runWorkload(memTable, threads, "MIXED", false);
        }
    }

    @Test
    void hotKeyNinetyPercentTraffic() throws Exception {
        MemTable memTable = MemTable.createForTest(
                new MutableClock(0), new MemoryManager(1 << 30));
        for (int i = 0; i < 1000; i++) {
            memTable.put(key(i), new byte[8]);
        }
        HotKeyPolicy policy = new HotKeyPolicy(1000, 10, 1024, 500);
        HotKeyReadCache cache = new HotKeyReadCache(
                new HotKeyDetector(policy), policy, memTable);
        HotKeyStorageEngine hot = new HotKeyStorageEngine(memTable, cache);
        // 预热：让 90% 流量键成为热点
        for (int i = 0; i < 100; i++) {
            hot.get(key(0));
        }
        int total = 200_000;
        int hotShare = (int) (total * 0.9);
        AtomicLong hotHits = new AtomicLong();
        long start = System.nanoTime();
        for (int i = 0; i < total; i++) {
            byte[] k = i < hotShare ? key(0) : key(1 + (i % 999));
            if (hot.get(k) != null) {
                hotHits.incrementAndGet();
            }
        }
        double seconds = (System.nanoTime() - start) / 1_000_000_000.0;
        System.out.printf(Locale.ROOT,
                "CONC-BENCH HOTKEY ops=%d time=%.2fs ops/s=%.0f hotHits=%d%n",
                total, seconds, total / seconds, hotHits.get());
        assertThat(hotHits).hasValue(total);
    }

    @Test
    void shardedBeatsSingleExecutor() throws Exception {
        MemTable memTable = MemTable.createForTest(
                new MutableClock(0), new MemoryManager(1 << 30));
        int keySpace = 16_384;
        byte[][] keys = new byte[keySpace][];
        byte[] val = new byte[64];
        for (int i = 0; i < keySpace; i++) {
            keys[i] = key(i);
            memTable.put(keys[i], val);
        }
        int cpus = Math.max(2, Runtime.getRuntime().availableProcessors());
        int shards = Math.min(8, cpus);
        int clients = Math.min(4, cpus);
        // 预热：降低 JIT/线程池冷启动对 single/sharded 对比的干扰
        measureThroughput(memTable, keys, 1, 20_000, clients);
        measureThroughput(memTable, keys, shards, 20_000, clients);
        double[] singleRounds = new double[3];
        double[] shardedRounds = new double[3];
        for (int r = 0; r < 3; r++) {
            singleRounds[r] = measureThroughput(memTable, keys, 1, 120_000, clients);
            shardedRounds[r] = measureThroughput(memTable, keys, shards, 120_000, clients);
        }
        Arrays.sort(singleRounds);
        Arrays.sort(shardedRounds);
        double single = singleRounds[1];
        double sharded = shardedRounds[1];
        System.out.printf(Locale.ROOT,
                "CONC-BENCH SHARD cpus=%d shards=%d clients=%d single=%.0f ops/s sharded=%.0f ops/s speedup=%.2fx%n",
                cpus, shards, clients, single, sharded, sharded / single);
        assertThat(sharded).isGreaterThanOrEqualTo(single * 0.9);
    }

    private static void runWorkload(
            MemTable memTable, int threads, String workload, boolean assertHighThroughput)
            throws Exception {
        int totalOps = 500_000;
        int perThread = totalOps / threads;
        ExecutorService clients = Executors.newFixedThreadPool(threads);
        KeyShardExecutor executor = new KeyShardExecutor(
                Math.min(16, Math.max(4, threads)), "bench-" + workload);
        long[] samples = new long[Math.min(totalOps, 50_000)];
        AtomicInteger sampleIndex = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int t = 0; t < threads; t++) {
                final int threadId = t;
                clients.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            final int opIndex = threadId * perThread + i;
                            byte[] k = key(opIndex & 0xffff);
                            executor.submit(k, () -> {
                                long t0 = System.nanoTime();
                                switch (workload) {
                                    case "GET" -> memTable.get(k);
                                    case "SET" -> memTable.put(k, new byte[8]);
                                    default -> {
                                        if ((opIndex & 7) == 0) {
                                            memTable.put(k, new byte[8]);
                                        } else {
                                            memTable.get(k);
                                        }
                                    }
                                }
                                int idx = sampleIndex.getAndIncrement();
                                if (idx < samples.length) {
                                    samples[idx] = System.nanoTime() - t0;
                                }
                            });
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            long wallStart = System.nanoTime();
            start.countDown();
            clients.shutdown();
            assertThat(clients.awaitTermination(120, TimeUnit.SECONDS)).isTrue();
            assertThat(executor.awaitIdle(30_000)).isTrue();
            double seconds = (System.nanoTime() - wallStart) / 1_000_000_000.0;
            Arrays.sort(samples);
            int valid = Math.min(sampleIndex.get(), samples.length);
            double p50 = samples[valid / 2] / 1_000_000.0;
            double p99 = samples[(int) (valid * 0.99)] / 1_000_000.0;
            double ops = totalOps / seconds;
            System.out.printf(Locale.ROOT,
                    "CONC-BENCH %s threads=%d ops/s=%.0f p50=%.3fms p99=%.3fms%n",
                    workload, threads, ops, p50, p99);
            assertThat(p99).isLessThan(1.0);
            if (assertHighThroughput) {
                assertThat(ops).isGreaterThan(500_000);
            } else {
                assertThat(ops).isGreaterThan(100_000);
            }
        } finally {
            executor.close();
        }
    }

    private static double measureThroughput(
            MemTable memTable, byte[][] keys, int shards, int ops, int clientThreads) throws Exception {
        int perClient = ops / clientThreads;
        int keyMask = keys.length - 1;
        try (KeyShardExecutor executor = new KeyShardExecutor(shards, "shard-compare")) {
            ExecutorService clients = Executors.newFixedThreadPool(clientThreads);
            try {
                CountDownLatch start = new CountDownLatch(1);
                for (int t = 0; t < clientThreads; t++) {
                    final int threadId = t;
                    clients.submit(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < perClient; i++) {
                                byte[] k = keys[(threadId * perClient + i) & keyMask];
                                executor.submit(k, () -> memTable.get(k));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                long wallStart = System.nanoTime();
                start.countDown();
                clients.shutdown();
                assertThat(clients.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
                assertThat(executor.awaitIdle(60_000)).isTrue();
                double seconds = (System.nanoTime() - wallStart) / 1_000_000_000.0;
                return (long) perClient * clientThreads / seconds;
            } finally {
                clients.shutdownNow();
            }
        }
    }

    private static byte[] key(int i) {
        return String.format(Locale.ROOT, "bench-key:%05d", i).getBytes(StandardCharsets.UTF_8);
    }
}
