package io.tieringkv.storage.tiering;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后台工作线程池（ADR-0020）：daemon 线程，worker 异常被包装捕获，
 * 不会导致 server 退出。
 */
public final class TierWorkerPool implements AutoCloseable {

    private final ThreadPoolExecutor executor;
    private final AtomicInteger peakWorkers;
    /** 精确在途任务计数（提交前递增、finally 递减），消除 ThreadPoolExecutor.getActiveCount()/getQueue() 瞬态空窗。 */
    private final AtomicInteger inFlightTasks = new AtomicInteger();

    public TierWorkerPool(int workers, String poolName) {
        if (workers <= 0) {
            throw new IllegalArgumentException("workers must be positive");
        }
        this.peakWorkers = new AtomicInteger(workers);
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger sequence = new AtomicInteger();

            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, poolName + "-" + sequence.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        };
        this.executor = new ThreadPoolExecutor(
                workers, workers, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), factory);
    }

    /** 提交任务；异常被包装捕获（不传播到调用方线程之外的线程）。 */
    public void execute(Runnable task) {
        inFlightTasks.incrementAndGet();
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    // 隔离 worker 异常：记录并继续，不导致 server 退出
                } finally {
                    inFlightTasks.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            inFlightTasks.decrementAndGet();
            // 池已关闭：静默丢弃（控制器关闭阶段）
        }
    }

    /** 动态调整 worker 数（ADR-0325 / B2 同步加固）：core/max 联动，立即生效。 */
    public synchronized void adjust(int workers) {
        if (workers <= 0) {
            throw new IllegalArgumentException(
                    "workers must be positive");
        }
        // setCorePoolSize 要求 core <= max：扩大时先扩 max，缩小时先缩 core
        if (workers > executor.getMaximumPoolSize()) {
            executor.setMaximumPoolSize(workers);
        }
        executor.setCorePoolSize(workers);
        executor.setMaximumPoolSize(workers);
        peakWorkers.accumulateAndGet(workers, Math::max);
    }

    public int workers() {
        return executor.getMaximumPoolSize();
    }

    public int peakWorkers() {
        return peakWorkers.get();
    }

    public int activeCount() {
        return executor.getActiveCount();
    }

    public long queueSize() {
        return executor.getQueue().size();
    }

    /** 测试/关闭辅助：等待队列与活动任务清空。 */
    public boolean awaitIdle(long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while ((inFlightTasks.get() > 0 || executor.getActiveCount() > 0 || !executor.getQueue().isEmpty())
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        return inFlightTasks.get() == 0 && executor.getActiveCount() == 0 && executor.getQueue().isEmpty();
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
