package io.tieringkv.concurrency.hotkey;

import io.tieringkv.storage.MutableClock;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 10C（ADR-0396）热键与无锁缓存证伪测试：
 * <ol>
 *   <li>100 万高基数随机扫描 + 100 个热键混合：HeavyKeeper 召回率 >= 95%、堆占用 <= 256 KiB；</li>
 *   <li>热键集有界最小淘汰：超 maxHotKeys 绝不清空 Top 热键（消除 hotKeys.clear() 悬崖）；</li>
 *   <li>AccessCounter.reset 按 32 位指纹精确清槽，不误伤其他热键；</li>
 *   <li>HotKeyReadCache 无锁写 Epoch：多线程并发写-读 0 过期/倒退读，直写 MemTable 与短 TTL 立即感知。</li>
 * </ol>
 */
class Wave10CHotKeyFalsificationTest {

    @Test
    void heavyKeeper1MillionScanPlus100HotKeysRecallAbove95PercentAndMemoryUnder256KiB() {
        HotKeyPolicy policy = new HotKeyPolicy(60_000L, 100L, 128, 5_000L);
        HotKeyDetector detector = new HotKeyDetector(policy);

        byte[][] hotKeys = new byte[100][];
        for (int i = 0; i < hotKeys.length; i++) {
            hotKeys[i] = ("hot-key-" + i).getBytes(StandardCharsets.UTF_8);
        }

        // 100 万高基数一次性扫描键 + 100 个热键（每个热键穿插访问 200 次，共 20,000 次热点访问）
        long now = 10_000L;
        int hotCursor = 0;
        for (int i = 0; i < 1_000_000; i++) {
            detector.recordAndCheck(("scan-key-" + i).getBytes(StandardCharsets.UTF_8), now);
            if ((i % 50) == 0) {
                detector.recordAndCheck(hotKeys[hotCursor % hotKeys.length], now);
                hotCursor++;
            }
        }

        int recalled = 0;
        for (byte[] hk : hotKeys) {
            if (detector.isHot(hk)) {
                recalled++;
            }
        }
        assertThat(detector.counter().estimatedMemoryBytes())
                .as("HeavyKeeper 固定堆占用必须 <= 256 KiB")
                .isLessThanOrEqualTo(256L * 1024L);
        assertThat(detector.counter().trackedSize())
                .isLessThanOrEqualTo(AccessCounter.DEFAULT_MAX_ENTRIES);
        assertThat(recalled)
                .as("100 万扫描干扰下 100 个热键召回率必须 >= 95%")
                .isGreaterThanOrEqualTo(95);
    }

    @Test
    void hotKeyDetectorBoundedMinEvictionPreservesTopHotKeysAndPreciseReset() {
        HotKeyPolicy policy = new HotKeyPolicy(60_000L, 5L, 20, 5_000L);
        HotKeyDetector detector = new HotKeyDetector(policy);

        // 先构造 10 个超高频 Top 热键（各 200 次）
        for (int i = 0; i < 10; i++) {
            byte[] k = ("top-" + i).getBytes(StandardCharsets.UTF_8);
            for (int c = 0; c < 200; c++) {
                detector.recordAndCheck(k, 1_000L);
            }
        }
        // 再涌入 50 个刚达阈值的温热键（各 10 次），超过 maxHotKeys=20
        for (int i = 0; i < 50; i++) {
            byte[] k = ("warm-" + i).getBytes(StandardCharsets.UTF_8);
            for (int c = 0; c < 10; c++) {
                detector.recordAndCheck(k, 1_000L);
            }
        }

        assertThat(detector.hotKeyCount()).isEqualTo(20);
        // 所有 10 个 Top 热键必须 100% 存活，绝不被 hotKeys.clear() 误清
        for (int i = 0; i < 10; i++) {
            assertThat(detector.isHot(("top-" + i).getBytes(StandardCharsets.UTF_8))).isTrue();
        }

        // 按 32 位指纹精确 reset 单个热键，其他 Top 热键计数不受影响
        byte[] top0 = "top-0".getBytes(StandardCharsets.UTF_8);
        byte[] top1 = "top-1".getBytes(StandardCharsets.UTF_8);
        detector.invalidate(top0);
        assertThat(detector.isHot(top0)).isFalse();
        assertThat(detector.counter().count(top0)).isZero();
        assertThat(detector.isHot(top1)).isTrue();
        assertThat(detector.counter().count(top1)).isGreaterThanOrEqualTo(190L);
    }

    @Test
    void lockFreeWriteEpochCachePreventsStaleReadsUnderConcurrentWritesAndShortTtl() throws Exception {
        // 1. 短 TTL 边界校验（cacheTtl=500ms，keyTtl=40ms → 50ms 后必须返回 null，0 过期读）
        MutableClock clock = new MutableClock(1_000L);
        MemTable ttlMem = MemTable.createForTest(clock, new MemoryManager(1 << 28));
        try {
            HotKeyPolicy ttlPolicy = new HotKeyPolicy(10_000L, 2L, 64, 500L);
            HotKeyReadCache ttlCache = new HotKeyReadCache(new HotKeyDetector(ttlPolicy), ttlPolicy, ttlMem);
            byte[] key = "short-ttl".getBytes(StandardCharsets.UTF_8);
            ttlMem.put(key, "alive".getBytes(StandardCharsets.UTF_8), 40L);
            for (int i = 0; i < 4; i++) {
                assertThat(ttlCache.get(key, clock.nowMillis()))
                        .isEqualTo("alive".getBytes(StandardCharsets.UTF_8));
            }
            clock.advance(50L);
            assertThat(ttlCache.get(key, clock.nowMillis())).isNull();
        } finally {
            ttlMem.close();
        }

        // 2. 多线程写-读竞争：4 读线程校验单调递增，写完后立即可见最新值，0 倒退读
        MemTable mem = MemTable.create();
        HotKeyPolicy policy = new HotKeyPolicy(10_000L, 2L, 64, 5_000L);
        HotKeyReadCache cache = new HotKeyReadCache(new HotKeyDetector(policy), policy, mem);
        HotKeyStorageEngine storage = new HotKeyStorageEngine(mem, cache);
        byte[][] keys = new byte[8][];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = ("race-k-" + i).getBytes(StandardCharsets.UTF_8);
            storage.put(keys[i], "0".getBytes(StandardCharsets.UTF_8));
        }

        ExecutorService pool = Executors.newFixedThreadPool(5);
        AtomicBoolean writerDone = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        int rounds = 1_500;
        try {
            Future<?> writer = pool.submit(() -> {
                try {
                    start.await();
                    for (int seq = 1; seq <= rounds; seq++) {
                        byte[] val = Integer.toString(seq).getBytes(StandardCharsets.UTF_8);
                        for (byte[] k : keys) {
                            storage.put(k, val);
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    writerDone.set(true);
                }
            });

            List<Future<?>> readers = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                readers.add(pool.submit(() -> {
                    int[] lastSeen = new int[keys.length];
                    try {
                        start.await();
                        while (!writerDone.get()) {
                            for (int i = 0; i < keys.length; i++) {
                                byte[] got = storage.get(keys[i]);
                                assertThat(got).isNotNull();
                                int parsed = Integer.parseInt(new String(got, StandardCharsets.UTF_8));
                                if (parsed < lastSeen[i]) {
                                    throw new AssertionError("stale rollback read on key " + i
                                            + ": saw " + parsed + " after " + lastSeen[i]);
                                }
                                lastSeen[i] = parsed;
                            }
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                }));
            }

            start.countDown();
            writer.get(30, TimeUnit.SECONDS);
            for (Future<?> f : readers) {
                f.get(30, TimeUnit.SECONDS);
            }
            assertThat(failure.get()).isNull();
            String expectedFinal = Integer.toString(rounds);
            for (byte[] k : keys) {
                assertThat(new String(storage.get(k), StandardCharsets.UTF_8))
                        .isEqualTo(expectedFinal);
            }
        } finally {
            pool.shutdownNow();
            mem.close();
        }
    }
}
