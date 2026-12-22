package io.tieringkv.execution;

import io.netty.util.concurrent.FastThreadLocalThread;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Key 分片执行器（ADR-0023 / B1 优化 + v6.5.0 Phase 2 写批聚合透传 + Wave 11C Round 2 JFR 调优）：
 * <ul>
 *   <li>{@code hash(key) % N} 路由，每分片单 {@link FastThreadLocalThread} worker——同键 FIFO 有序、异键并行，
 *       且异步冷读借用 Netty {@code PooledByteBufAllocator} 时全额命中线程本地 {@code PoolThreadCache} 与 {@code Recycler}；</li>
 *   <li>每分片 64B 隔离 {@link PaddedAtomicInt} 跟踪在途任务数，当分片空闲（{@code inFlight == 0}）时开放
 *       {@link #supportsInlineRead(byte[])}，消除热/冷缓存命中读的双向跨线程跳转；</li>
 *   <li>{@link BatchableShardTask} 直接承载提交时间戳，免除每笔批量写任务额外分配 {@code TrackedBatchTask} 包装对象。</li>
 * </ul>
 */
public final class KeyShardExecutor implements CommandExecutor {

    private static final int DEFAULT_MAX_WRITE_BATCH = 64;

    private final int shardCount;
    private final ShardQueue[] queues;
    private final ShardWorker[] workers;
    private final LongAdder[] submittedPerShard;
    private final PaddedAtomicInt[] inFlightPerShard;
    private final Thread[] threads;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ConcurrencyMetrics metrics = new ConcurrencyMetrics();

    public KeyShardExecutor(int shardCount, String name) {
        this(shardCount, name, DEFAULT_MAX_WRITE_BATCH);
    }

    public KeyShardExecutor(int shardCount, String name, int maxWriteBatchEntries) {
        this.shardCount = Math.max(1, shardCount);
        this.queues = new ShardQueue[this.shardCount];
        this.workers = new ShardWorker[this.shardCount];
        this.submittedPerShard = new LongAdder[this.shardCount];
        this.inFlightPerShard = new PaddedAtomicInt[this.shardCount];
        this.threads = new Thread[this.shardCount];
        for (int i = 0; i < this.shardCount; i++) {
            queues[i] = new ShardQueue();
            inFlightPerShard[i] = new PaddedAtomicInt();
            workers[i] = new ShardWorker(i, queues[i], closed, maxWriteBatchEntries,
                    inFlightPerShard[i].value, metrics);
            submittedPerShard[i] = new LongAdder();
            Thread thread = new FastThreadLocalThread(workers[i], name + "-" + i);
            thread.setDaemon(true);
            threads[i] = thread;
            thread.start();
        }
    }

    @Override
    public boolean supportsWriteBatching() {
        return true;
    }

    @Override
    public boolean supportsInlineRead(byte[] key) {
        if (closed.get()) {
            return false;
        }
        return inFlightPerShard[ShardRouter.route(key, shardCount)].value.get() == 0;
    }

    @Override
    public boolean submit(byte[] key, Runnable task) {
        if (closed.get()) {
            return false;
        }
        int shard = ShardRouter.route(key, shardCount);
        long submitted = System.nanoTime();
        inFlightPerShard[shard].value.incrementAndGet();
        submittedPerShard[shard].increment();
        Runnable toEnqueue;
        if (task instanceof BatchableShardTask batchable) {
            batchable.setSubmittedNanos(submitted);
            toEnqueue = batchable;
        } else {
            toEnqueue = new TrackedTask(task, submitted, metrics);
        }
        boolean offered = queues[shard].offer(toEnqueue);
        if (!offered) {
            submittedPerShard[shard].decrement();
            inFlightPerShard[shard].value.decrementAndGet();
            return false;
        }
        metrics.taskSubmitted(queues[shard].size());
        return true;
    }

    public boolean awaitIdle(long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            boolean idle = true;
            for (int i = 0; i < shardCount; i++) {
                long submitted = submittedPerShard[i].sum();
                if (workers[i].completedCount() < submitted
                        || inFlightPerShard[i].value.get() > 0
                        || queues[i].size() > 0) {
                    idle = false;
                    break;
                }
            }
            if (idle) {
                return true;
            }
            Thread.sleep(5);
        }
        return false;
    }

    public int shardCount() {
        return shardCount;
    }

    public ConcurrencyMetrics metrics() {
        return metrics;
    }

    private static final long DEFAULT_CLOSE_JOIN_TIMEOUT_MILLIS = 500L;
    private static final long FALLBACK_INTERRUPT_JOIN_MILLIS = 100L;

    @Override
    public void close() {
        close(DEFAULT_CLOSE_JOIN_TIMEOUT_MILLIS);
    }

    /**
     * 优雅关闭分片执行器并对工作线程执行有界等待（总预算 {@code joinTimeoutMillis}）：
     * 先温和唤醒空闲 worker 并等待在途任务自然收尾（避免提前 {@code interrupt()} 打断在途 {@code FileChannel}），
     * 超时后仅对仍未退出的滞留线程补发 {@code interrupt()} 兜底。
     */
    public void close(long joinTimeoutMillis) {
        closed.set(true);
        for (ShardQueue queue : queues) {
            queue.close();
        }
        long deadlineNanos = System.nanoTime()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L, joinTimeoutMillis));
        boolean interrupted = joinThreadsUntil(deadlineNanos);
        boolean anyAlive = false;
        for (Thread thread : threads) {
            if (thread != Thread.currentThread() && thread.isAlive()) {
                thread.interrupt();
                anyAlive = true;
            }
        }
        if (anyAlive && !interrupted) {
            long fallbackDeadline = System.nanoTime()
                    + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(FALLBACK_INTERRUPT_JOIN_MILLIS);
            interrupted = joinThreadsUntil(fallbackDeadline);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean joinThreadsUntil(long deadlineNanos) {
        for (Thread thread : threads) {
            if (thread == Thread.currentThread() || !thread.isAlive()) {
                continue;
            }
            long remNanos = deadlineNanos - System.nanoTime();
            if (remNanos <= 0L) {
                return false;
            }
            long remMillis = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remNanos));
            try {
                thread.join(remMillis);
            } catch (InterruptedException e) {
                return true;
            }
        }
        return false;
    }

    /** 64B 缓存行隔离的分片在途计数器，消除跨核读/写伪共享。 */
    private static final class PaddedAtomicInt {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6;
        final AtomicInteger value = new AtomicInteger();
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6;
    }

    /** 轻量单层任务对象，替代双层捕获 Lambda。 */
    private static final class TrackedTask implements Runnable {
        private final Runnable delegate;
        private final long submittedNanos;
        private final ConcurrencyMetrics metrics;

        TrackedTask(Runnable delegate, long submittedNanos, ConcurrencyMetrics metrics) {
            this.delegate = delegate;
            this.submittedNanos = submittedNanos;
            this.metrics = metrics;
        }

        @Override
        public void run() {
            long started = System.nanoTime();
            metrics.taskStarted(started - submittedNanos);
            try {
                delegate.run();
            } finally {
                metrics.taskCompleted(System.nanoTime() - submittedNanos);
            }
        }
    }
}
