package io.tieringkv.storage;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheKey;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.concurrency.RequestCoalescer;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.BackPressureController;
import io.tieringkv.storage.tiering.TierState;
import io.tieringkv.storage.tiering.TieringController;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.tiering.TieringStorageEngine;
import io.tieringkv.storage.tiering.WatermarkManager;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v6.5.1 Fix Wave B 存储内核证伪测试：
 * <ul>
 *   <li>P0-10：{@link BlockCache} 命中返回独立堆内拷贝，淘汰/失效/池复用零 UAF 与零数据损坏；</li>
 *   <li>P0-11：CRITICAL 背压等待绝不持有 L3(keyLock)，且水位回落时 {@link TieringController} 即时唤醒写线程；</li>
 *   <li>P0-13：{@link VectorCollectionRegistry} 白名单拦截路径穿越，{@link VectorIndexStore} 强校验维度一致性；</li>
 *   <li>P1-08：{@link RequestCoalescer} 捕获 {@link Error} 唤醒全部跟随线程不挂死。</li>
 * </ul>
 */
class WaveBConcurrencyAndSecurityFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void p0_10_blockCacheGetReturnsIsolatedHeapCopyImmuneToPoolReuseAndConcurrentEviction() throws Exception {
        MemoryPool pool = new MemoryPool();
        // 容量 1：下一次 put 立即淘汰旧块并将原 DirectByteBuffer 归还 MemoryPool 复用
        BlockCache cache = new BlockCache(new CachePolicy(1), pool);
        byte[] payloadA = new byte[4096];
        Arrays.fill(payloadA, (byte) 0x5A);
        byte[] payloadB = new byte[4096];
        Arrays.fill(payloadB, (byte) 0xA5);

        CacheKey keyA = new CacheKey(1L, 0L);
        CacheKey keyB = new CacheKey(1L, 4096L);
        cache.put(keyA, ByteBuffer.wrap(payloadA));
        ByteBuffer hitA = cache.get(keyA);
        assertThat(hitA).isNotNull();
        assertThat(hitA.isDirect()).isFalse();

        // 触发淘汰 + 同尺寸池复用覆写 + 表失效 + 清空
        cache.put(keyB, ByteBuffer.wrap(payloadB));
        cache.invalidate(1L);
        cache.put(new CacheKey(2L, 0L), ByteBuffer.wrap(payloadB));
        cache.clear();

        byte[] readBack = new byte[hitA.remaining()];
        hitA.get(readBack);
        assertThat(readBack).isEqualTo(payloadA);

        // 并发压测：4 读线程校验块内容，2 写/失效线程持续驱逐复用 DirectBufferPool
        BlockCache stressCache = new BlockCache(new CachePolicy(8), new MemoryPool());
        byte[][] payloads = new byte[16][512];
        for (int i = 0; i < payloads.length; i++) {
            Arrays.fill(payloads[i], (byte) (i + 1));
            stressCache.put(new CacheKey(10L, i * 512L), ByteBuffer.wrap(payloads[i]));
        }
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ExecutorService exec = Executors.newFixedThreadPool(6);
        try {
            for (int r = 0; r < 4; r++) {
                exec.submit(() -> {
                    try {
                        while (!stop.get() && failure.get() == null) {
                            for (int i = 0; i < payloads.length; i++) {
                                ByteBuffer buf = stressCache.get(new CacheKey(10L, i * 512L));
                                if (buf != null) {
                                    byte expected = (byte) (i + 1);
                                    for (int j = 0; j < buf.remaining(); j++) {
                                        if (buf.get(buf.position() + j) != expected) {
                                            failure.compareAndSet(null,
                                                    new AssertionError("UAF corruption on block " + i));
                                            return;
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
            }
            for (int w = 0; w < 2; w++) {
                final int seed = w;
                exec.submit(() -> {
                    try {
                        for (int iter = 0; iter < 500 && failure.get() == null; iter++) {
                            int idx = (iter + seed * 7) % payloads.length;
                            stressCache.put(new CacheKey(10L, idx * 512L), ByteBuffer.wrap(payloads[idx]));
                            if (iter % 25 == 0) {
                                stressCache.invalidate(10L);
                            }
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
            }
            Thread.sleep(300L);
            stop.set(true);
            exec.shutdown();
            assertThat(exec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).isNull();
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void p0_11_criticalBackpressureNeverHoldsKeyLockAndWakesPromptlyWhenMemoryDrops() throws Exception {
        // 1. 验证 BackPressureController + notifyStateChanged 无丢唤醒与即时唤醒
        MemoryManager bpMem = new MemoryManager(1000L);
        bpMem.add(980L); // 98% >= 95% CRITICAL
        AtomicLong entries = new AtomicLong(1);
        AtomicLong pending = new AtomicLong(0);
        BackPressureController bp = new BackPressureController(
                new WatermarkManager(WatermarkManager.Config.defaults()), bpMem, entries::get, pending::get);
        assertThat(bp.currentState()).isEqualTo(TierState.CRITICAL);

        ExecutorService exec = Executors.newFixedThreadPool(3);
        try {
            long t0 = System.nanoTime();
            Future<Boolean> waitFuture = exec.submit(() -> bp.awaitWritable(5_000L));
            Thread.sleep(40L);
            bpMem.remove(500L); // 跌至 48% NORMAL
            bp.notifyStateChanged();
            assertThat(waitFuture.get(1, TimeUnit.SECONDS)).isTrue();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(elapsedMs).isLessThan(500L);

            // 2. 验证即使在旧外层装饰器叠法（VectorIndexSync -> TieringRead -> TieringStorage -> WAL）下，
            //    CRITICAL 背压阻塞期间也绝不持有 L3(keyLock)，从而避免与 BGSAVE/Flush 产生三向死锁
            WALConfig walCfg = new WALConfig(tempDir.resolve("wal"), 1 << 20, WALConfig.FsyncPolicy.NO);
            MemoryManager mem = new MemoryManager(1000L);
            MemTable memTable = MemTable.create(mem);
            try (WALManager wal = new WALManager(walCfg);
                 ColdStorageEngine cold = new ColdStorageEngine(
                         ColdStorageEngine.Config.defaults(tempDir.resolve("cold")));
                 TieringController controller = new TieringController(
                         new TieringController.Config(
                                 WatermarkManager.Config.defaults(),
                                 1, 1, 1, 0, 5_000L, tempDir.resolve("mig")),
                         mem, memTable, wal, cold)) {
                WALStorageEngine walStorage = new WALStorageEngine(wal, memTable);
                TieringStorageEngine tieringStorage = new TieringStorageEngine(walStorage, controller);
                TieringReadStorageEngine readStorage = new TieringReadStorageEngine(tieringStorage, cold);
                VectorIndexStore vecStore = new VectorIndexStore(4);
                VectorIndexSyncStorageEngine syncStorage = new VectorIndexSyncStorageEngine(readStorage, vecStore);

                // 先把内存压到 CRITICAL，并让 memTable 里没有可刷数据，确保写入方阻塞在 awaitWritable
                mem.add(980L);
                assertThat(controller.currentState()).isEqualTo(TierState.CRITICAL);

                byte[] ttlKey = "k-ttl".getBytes(StandardCharsets.UTF_8);
                byte[] vecKey = "k-vec".getBytes(StandardCharsets.UTF_8);
                byte[] vecVal = MultiModelCodec.encodeVector(new float[]{1.0f, 0.0f});

                Future<?> ttlWriter = exec.submit(() ->
                        syncStorage.put(ttlKey, "v1".getBytes(StandardCharsets.UTF_8), 60_000L));
                Future<?> vecWriter = exec.submit(() -> syncStorage.put(vecKey, vecVal));

                // 等待两个写线程进入 CRITICAL 背压等待
                Thread.sleep(80L);
                assertThat(ttlWriter.isDone()).isFalse();
                assertThat(vecWriter.isDone()).isFalse();

                // 关键证伪点：另一线程立即抢占两把 L3(keyLock)，必须在 200ms 内成功（证明写线程未持 L3 阻塞！）
                Future<Boolean> lockProbe = exec.submit(() -> {
                    wal.withKeyLock(ttlKey, () -> {});
                    wal.withKeyLock(vecKey, () -> {});
                    return true;
                });
                assertThat(lockProbe.get(300, TimeUnit.MILLISECONDS)).isTrue();

                // 释放内存并经由 TieringStorageEngine.clear() / onWriteCompleted() 触发唤醒，写线程迅速完成
                long wakeStart = System.nanoTime();
                mem.remove(800L);
                controller.onWriteCompleted();
                ttlWriter.get(1, TimeUnit.SECONDS);
                vecWriter.get(1, TimeUnit.SECONDS);
                long wakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wakeStart);
                assertThat(wakeMs).isLessThan(500L);
                assertThat(syncStorage.get(ttlKey)).isEqualTo("v1".getBytes(StandardCharsets.UTF_8));
                assertThat(vecStore.size()).isEqualTo(1);
            }
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void p0_13_vectorRegistryRejectsPathTraversalAndStoreEnforcesDimensionConsistency() throws Exception {
        VectorCollectionRegistry registry = new VectorCollectionRegistry(4);
        Embedding e2 = new Embedding("id1", new float[]{1.0f, 0.0f});

        List<String> badNames = List.of(
                "../../evil", "../escape", "a/b", "a\\b", ".", "..", "a..b",
                "bad name", "bad:name", "x".repeat(65));
        for (String bad : badNames) {
            assertThatThrownBy(() -> registry.put(bad, e2))
                    .as("collection name '%s' must be rejected", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(registry.names()).isEmpty();

        // 合法集合名放行
        registry.put("products_v1.0-prod", e2);
        assertThat(registry.names()).containsExactly("products_v1.0-prod");

        // 同集合写入不同维度必须直接拒绝，不破坏已有集合状态
        assertThatThrownBy(() -> registry.put("products_v1.0-prod",
                new Embedding("id2", new float[]{1.0f, 0.0f, 0.0f})))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dimension mismatch");
        assertThat(registry.size("products_v1.0-prod")).isEqualTo(1);
        assertThat(registry.collection("products_v1.0-prod").dim()).isEqualTo(2);

        // 落盘与重加载均正常无损
        Path vecDir = tempDir.resolve("vec");
        registry.checkpoint("products_v1.0-prod", vecDir);
        VectorCollectionRegistry loaded = VectorCollectionRegistry.loadAll(vecDir);
        assertThat(loaded.size("products_v1.0-prod")).isEqualTo(1);

        // 清空全部向量后维度归零，允许按新维度重新写入
        assertThat(registry.delete("products_v1.0-prod", "id1")).isTrue();
        registry.put("products_v1.0-prod", new Embedding("id3", new float[]{1.0f, 2.0f, 3.0f}));
        assertThat(registry.collection("products_v1.0-prod").dim()).isEqualTo(3);
    }

    @Test
    void p1_08_requestCoalescerPropagatesErrorToWaitingFollowersWithoutHanging() throws Exception {
        RequestCoalescer coalescer = new RequestCoalescer();
        ByteBuffer key = ByteBuffer.wrap("hot-key".getBytes(StandardCharsets.UTF_8));
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch allowThrow = new CountDownLatch(1);
        AtomicInteger loaderCalls = new AtomicInteger();

        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Future<byte[]> leader = exec.submit((Callable<byte[]>) () -> coalescer.coalesce(key, () -> {
                loaderCalls.incrementAndGet();
                leaderEntered.countDown();
                try {
                    allowThrow.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new AssertionError("simulated fatal error");
            }));
            assertThat(leaderEntered.await(2, TimeUnit.SECONDS)).isTrue();

            Future<byte[]> follower = exec.submit((Callable<byte[]>) () ->
                    coalescer.coalesce(key, () -> new byte[]{1}));
            Thread.sleep(50L);
            allowThrow.countDown();

            assertThatThrownBy(() -> leader.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(AssertionError.class);
            assertThatThrownBy(() -> follower.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(CompletionException.class)
                    .hasRootCauseInstanceOf(AssertionError.class);
            assertThat(loaderCalls.get()).isEqualTo(1);
        } finally {
            exec.shutdownNow();
        }
    }
}
