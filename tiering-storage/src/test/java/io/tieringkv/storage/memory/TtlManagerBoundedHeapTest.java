package io.tieringkv.storage.memory;

import io.tieringkv.storage.StorageEngine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P0-01 + P2-16(4) + 锁序防死锁 Red-Green 门禁测试：
 * <ul>
 *   <li>高频覆盖/续期/删除/PERSIST/物理移除/clear 后 {@link TTLManager} 堆大小严格有界（{@code <= liveTtlKeys}）；</li>
 *   <li>并发写入/覆盖/删除/clear 与 {@link TTLManager#expireOnce()} 交叉执行零死锁；</li>
 *   <li>周期调度任务遭遇单次非致命异常后继续执行，不永久停摆。</li>
 * </ul>
 */
class TtlManagerBoundedHeapTest {

    @Test
    void repeatedOverwriteRenewDeletePersistAndClearKeepHeapStrictlyBounded() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        try (MemTable mem = MemTable.createForTest(clock::get, new MemoryManager(Long.MAX_VALUE))) {
            byte[] hotKey = "am:v1:ep:hot-session:0".getBytes(StandardCharsets.UTF_8);
            long sevenDaysMs = TimeUnit.DAYS.toMillis(7);

            // 模拟 Episodic/Working 100,000 次 7 天 TTL 覆盖与续期
            for (int i = 0; i < 100_000; i++) {
                clock.addAndGet(10L);
                mem.put(hotKey, ("val-" + i).getBytes(StandardCharsets.UTF_8), sevenDaysMs);
            }
            assertThat(mem.scheduledTtlCount()).isEqualTo(1);
            assertThat(mem.size()).isEqualTo(1L);

            // PERSIST 移除 TTL -> 堆归零
            assertThat(mem.persist(hotKey)).isTrue();
            assertThat(mem.scheduledTtlCount()).isZero();

            // 重新设置 TTL 并通过 expireAt 提前到期 -> 精确按最新 deadline 过期
            assertThat(mem.expireAt(hotKey, clock.get() + 5_000L)).isTrue();
            assertThat(mem.scheduledTtlCount()).isEqualTo(1);
            assertThat(mem.expireAt(hotKey, clock.get() + 1_000L)).isTrue();
            assertThat(mem.scheduledTtlCount()).isEqualTo(1);

            clock.addAndGet(1_001L);
            assertThat(mem.activeExpire()).isEqualTo(1L);
            assertThat(mem.scheduledTtlCount()).isZero();
            assertThat(mem.get(hotKey)).isNull();

            // 写入多键 -> 覆盖为无 TTL / 删除 / 批量物理移除 / clear() 均精确收缩堆
            byte[] k1 = "k1".getBytes(StandardCharsets.UTF_8);
            byte[] k2 = "k2".getBytes(StandardCharsets.UTF_8);
            byte[] k3 = "k3".getBytes(StandardCharsets.UTF_8);
            byte[] k4 = "k4".getBytes(StandardCharsets.UTF_8);
            mem.put(k1, "v1".getBytes(StandardCharsets.UTF_8), 60_000L);
            mem.put(k2, "v2".getBytes(StandardCharsets.UTF_8), 60_000L);
            mem.put(k3, "v3".getBytes(StandardCharsets.UTF_8), 60_000L);
            mem.put(k4, "v4".getBytes(StandardCharsets.UTF_8), 60_000L);
            assertThat(mem.scheduledTtlCount()).isEqualTo(4);

            // 无 TTL 覆盖取消旧节点
            mem.put(k1, "v1-no-ttl".getBytes(StandardCharsets.UTF_8), StorageEngine.NO_TTL);
            assertThat(mem.scheduledTtlCount()).isEqualTo(3);

            // DEL 取消旧节点
            assertThat(mem.delete(k2)).isTrue();
            assertThat(mem.scheduledTtlCount()).isEqualTo(2);

            // removeAll 取消旧节点
            assertThat(mem.removeAll(List.of(k3))).isEqualTo(1L);
            assertThat(mem.scheduledTtlCount()).isEqualTo(1);

            // clear()（FLUSHDB）全量清空堆
            mem.clear();
            assertThat(mem.scheduledTtlCount()).isZero();
            assertThat(mem.size()).isZero();

            // EX 0 立即过期也会撤销旧 TTL 节点
            mem.put(k4, "v4".getBytes(StandardCharsets.UTF_8), 60_000L);
            assertThat(mem.scheduledTtlCount()).isEqualTo(1);
            mem.put(k4, "v4-zero".getBytes(StandardCharsets.UTF_8), 0L);
            assertThat(mem.scheduledTtlCount()).isZero();
            assertThat(mem.get(k4)).isNull();
        }
    }

    @Test
    void concurrentMutationsAndActiveExpireNeverDeadlock() throws Exception {
        AtomicLong clock = new AtomicLong(10_000L);
        try (MemTable mem = MemTable.createForTest(clock::get, new MemoryManager(Long.MAX_VALUE))) {
            int workers = 4;
            ExecutorService pool = Executors.newFixedThreadPool(workers + 1);
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch started = new CountDownLatch(workers + 1);
            CountDownLatch writersDone = new CountDownLatch(workers);

            for (int w = 0; w < workers; w++) {
                final int workerId = w;
                pool.submit(() -> {
                    started.countDown();
                    try {
                        for (int i = 0; i < 4_000 && !stop.get(); i++) {
                            byte[] key = ("k-" + (i % 64)).getBytes(StandardCharsets.UTF_8);
                            int op = (i + workerId) % 5;
                            if (op == 0 || op == 1) {
                                mem.put(key, "v".getBytes(StandardCharsets.UTF_8), 5L + (i % 20));
                            } else if (op == 2) {
                                mem.persist(key);
                            } else if (op == 3) {
                                mem.delete(key);
                            } else if (i % 500 == 0) {
                                mem.clear();
                            }
                            clock.addAndGet(1L);
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                        stop.set(true);
                    } finally {
                        writersDone.countDown();
                    }
                });
            }

            pool.submit(() -> {
                started.countDown();
                try {
                    while (writersDone.getCount() > 0 && !stop.get()) {
                        mem.activeExpire();
                        Thread.onSpinWait();
                    }
                    mem.activeExpire();
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });

            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            pool.shutdown();
            // 若存在双向锁序死锁，将在短时间内卡死无法完成
            boolean finished = pool.awaitTermination(15, TimeUnit.SECONDS);
            stop.set(true);
            if (!finished) {
                pool.shutdownNow();
            }
            assertThat(finished).as("并发写/删/clear 与 activeExpire 严禁死锁").isTrue();
            assertThat(failure.get()).isNull();
            assertThat(mem.scheduledTtlCount()).isLessThanOrEqualTo(64);
        }
    }

    @Test
    void scheduledTaskSurvivesTransientRuntimeException() throws Exception {
        AtomicBoolean failFirst = new AtomicBoolean(true);
        AtomicLong clock = new AtomicLong(1_000L);
        TimeSource flakyClock = () -> {
            if (failFirst.compareAndSet(true, false)) {
                throw new IllegalStateException("simulated transient clock error");
            }
            return clock.get();
        };
        ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor();
        try (MemTable mem = MemTable.createForTest(flakyClock, new MemoryManager(Long.MAX_VALUE))) {
            // 首次写入使用第二次调用后的正常时钟
            failFirst.set(false);
            byte[] key = "survive-key".getBytes(StandardCharsets.UTF_8);
            mem.put(key, "v".getBytes(StandardCharsets.UTF_8), 50L);
            clock.set(2_000L);
            failFirst.set(true);

            TTLManager manager = new TTLManager(mem, sched, 15L);
            manager.schedule(1_050L, mem.getEntry(key).version(), 0, key);
            manager.start();

            long deadline = System.currentTimeMillis() + 3_000L;
            while ((failFirst.get() || manager.size() > 0) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(failFirst.get()).as("首轮后台周期任务必须触发模拟异常").isFalse();
            assertThat(manager.size()).as("异常后周期调度不得停摆，后续轮次必须清扫到期节点").isZero();
        } finally {
            sched.shutdownNow();
        }
    }
}
