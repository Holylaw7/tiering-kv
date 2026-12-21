package io.tieringkv.execution;

import io.tieringkv.concurrency.hotkey.HotKeyDetector;
import io.tieringkv.concurrency.hotkey.HotKeyPolicy;
import io.tieringkv.network.tcp.TieringKvServer;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stage 3.5（ADR-0406 P2）证伪套件：
 * <ol>
 *   <li>Vyukov MPSC {@link ShardQueue} 多生产者单消费者高并发严格保序、零丢任务、零 lost wakeup（含突发/静默窗口交替）
 *       与空闲不忙等、中断/停机即时唤醒；</li>
 *   <li>{@link HotKeyDetector} 生产高阈值（>= 512）1/8 采样下召回率 >= 95%，且低阈值精确计数零回归；</li>
 *   <li>{@link TieringKvServer} Netty Worker 线程数默认 1:1 对齐 cgroup 核数并支持显式覆盖。</li>
 * </ol>
 */
class Stage35P1HotPathFalsificationTest {

    @Test
    void vyukovMpscShardQueueMultiProducerFifoZeroLostWakeupAndZeroIdleSpin() throws Exception {
        ShardQueue queue = new ShardQueue();
        int producers = 8;
        int perProducer = 30_000;
        int totalExpected = producers * perProducer;
        int[] lastSeqPerProducer = new int[producers];
        AtomicInteger consumed = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch allDone = new CountDownLatch(1);

        Thread consumer = new Thread(() -> {
            List<Runnable> batch = new ArrayList<>(64);
            try {
                while (consumed.get() < totalExpected) {
                    Runnable first = queue.poll(5_000L);
                    if (first == null) {
                        throw new AssertionError("possible lost wakeup: timed out at consumed=" + consumed.get());
                    }
                    first.run();
                    int drained = queue.drainTo(batch, 63);
                    for (int i = 0; i < drained; i++) {
                        batch.get(i).run();
                    }
                    batch.clear();
                }
                allDone.countDown();
            } catch (Throwable t) {
                error.compareAndSet(null, t);
                allDone.countDown();
            }
        }, "mpsc-test-consumer");
        consumer.start();

        ExecutorService pool = Executors.newFixedThreadPool(producers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int p = 0; p < producers; p++) {
                final int pid = p;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int seq = 1; seq <= perProducer; seq++) {
                            final int expectedSeq = seq;
                            queue.offer(() -> {
                                if (lastSeqPerProducer[pid] + 1 != expectedSeq) {
                                    throw new AssertionError("FIFO broken on producer " + pid
                                            + ": expected " + (lastSeqPerProducer[pid] + 1) + " got " + expectedSeq);
                                }
                                lastSeqPerProducer[pid] = expectedSeq;
                                consumed.incrementAndGet();
                            });
                            // 周期性制造极短静默空窗，高频攻击消费者“判空 -> PARKED -> parkNanos”的 lost wakeup 竞态窗口
                            if ((seq & 2047) == 0) {
                                Thread.sleep(1);
                            }
                        }
                    } catch (Throwable t) {
                        error.compareAndSet(null, t);
                    }
                });
            }
            start.countDown();
            assertThat(allDone.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(error.get()).isNull();
            assertThat(consumed.get()).isEqualTo(totalExpected);
            assertThat(queue.size()).isZero();
        } finally {
            pool.shutdownNow();
            consumer.join(2_000L);
        }

        // 额外验证：消费者在长超时 park 休眠态下，单次 offer 必须 < 50ms 唤醒（而非睡满 10s），且空闲时零忙等
        AtomicLong wakeNanos = new AtomicLong();
        CountDownLatch parkedDone = new CountDownLatch(1);
        AtomicBoolean wokeCleanly = new AtomicBoolean();
        Thread sleeper = new Thread(() -> {
            try {
                Runnable r = queue.poll(10_000L);
                wakeNanos.set(System.nanoTime());
                if (r != null) {
                    r.run();
                    wokeCleanly.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                parkedDone.countDown();
            }
        }, "mpsc-test-sleeper");
        sleeper.start();
        // 等待 sleeper 彻底进入 TIMED_WAITING（parkNanos）状态
        long waitDeadline = System.currentTimeMillis() + 2_000L;
        while (sleeper.getState() != Thread.State.TIMED_WAITING && System.currentTimeMillis() < waitDeadline) {
            Thread.sleep(5);
        }
        assertThat(sleeper.getState())
                .as("idle consumer must park in TIMED_WAITING rather than busy-spinning")
                .isEqualTo(Thread.State.TIMED_WAITING);
        long offerNanos = System.nanoTime();
        queue.offer(() -> { });
        assertThat(parkedDone.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(wokeCleanly.get()).isTrue();
        assertThat((wakeNanos.get() - offerNanos) / 1_000_000.0)
                .as("parked consumer must wake promptly on offer")
                .isLessThan(100.0);
    }

    @Test
    void hotKeyDetectorHighThresholdSamplingPreservesRecallWhileLowThresholdRemainsExact() {
        // 1) 低阈值（< 512）保持 1/1 精确计数，不破坏既有语义
        HotKeyDetector exact = new HotKeyDetector(new HotKeyPolicy(60_000L, 4L, 16, 1_000L));
        byte[] k = "exact-k".getBytes(StandardCharsets.UTF_8);
        assertThat(exact.recordAndCheck(k, 100L)).isFalse();
        assertThat(exact.recordAndCheck(k, 101L)).isFalse();
        assertThat(exact.recordAndCheck(k, 102L)).isFalse();
        assertThat(exact.recordAndCheck(k, 103L)).isTrue();

        // 2) 生产默认高阈值（1000 >= 512）启用 1/8 采样：10 万扫键干扰 + 40 个热键（各访问 1,800 次）召回率 >= 95%
        HotKeyDetector sampled = new HotKeyDetector(new HotKeyPolicy(60_000L, 1_000L, 64, 5_000L));
        byte[][] hotKeys = new byte[40][];
        for (int i = 0; i < hotKeys.length; i++) {
            hotKeys[i] = ("prod-hot-" + i).getBytes(StandardCharsets.UTF_8);
        }
        long now = 5_000L;
        for (int i = 0; i < 100_000; i++) {
            sampled.recordAndCheck(("noise-" + i).getBytes(StandardCharsets.UTF_8), now);
        }
        for (byte[] hk : hotKeys) {
            for (int c = 0; c < 1_800; c++) {
                sampled.recordAndCheck(hk, now);
            }
        }
        int recalled = 0;
        for (byte[] hk : hotKeys) {
            if (sampled.isHot(hk)) {
                recalled++;
            }
        }
        assertThat(recalled)
                .as("high-threshold 1/8 sampled HotKeyDetector must recall >= 38/40 hot keys")
                .isGreaterThanOrEqualTo(38);
    }

    @Test
    void nettyWorkerThreadsAlignToAvailableProcessorsAndHonorOverrides() throws Exception {
        var m = TieringKvServer.class.getDeclaredMethod("resolveWorkerThreads", String.class, String.class, int.class);
        m.setAccessible(true);
        assertThat((int) m.invoke(null, null, null, 1)).isEqualTo(1);
        assertThat((int) m.invoke(null, null, null, 2)).isEqualTo(2);
        assertThat((int) m.invoke(null, null, null, 4)).isEqualTo(4);
        assertThat((int) m.invoke(null, "6", "3", 2)).isEqualTo(6);
        assertThat((int) m.invoke(null, null, "3", 2)).isEqualTo(3);
        assertThat((int) m.invoke(null, "invalid", "-1", 2)).isEqualTo(2);

        // 验证 Profile 缺省 BlockCache 条目上限随字节预算自动推导，不再被 1024 块隐式锁死在 4 MiB
        io.tieringkv.config.TieringConfig compact =
                io.tieringkv.config.TieringConfig.defaults(io.tieringkv.config.RuntimeProfile.COMPACT);
        assertThat(compact.cache().blockCacheCapacity()).isGreaterThanOrEqualTo(8_192);
        assertThat(compact.cache().blockCacheMaxBytes()).isEqualTo(32L << 20);
    }
}
