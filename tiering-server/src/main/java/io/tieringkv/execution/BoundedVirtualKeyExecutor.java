package io.tieringkv.execution;

import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 有界虚拟线程分键执行器（ADR-0394 · Wave 10A）：
 * <ul>
 *   <li><b>同键严格 FIFO</b>：通过高条带数（默认 256）键哈希条带 + 每条带单虚拟线程串行排空，
 *       确保同一连接流水线对同一键的 {@code SET → GET} 绝不乱序；</li>
 *   <li><b>跨键高并发</b>：解除 {@link KeyShardExecutor} 8 阻塞线程上限，充分喂饱下游 Group Commit；</li>
 *   <li><b>双重有界防线</b>：全局 {@link Semaphore} 严格限制最大在途并发 RPC 数（{@code maxInFlight}），
 *       全局队列上限 {@code maxQueued} 在突发连接洪峰下立即返回 {@code false} 背压，杜绝压爆下游内存；</li>
 *   <li><b>零 Carrier Pinning</b>：条带队列仅用 {@link ReentrantLock} 保护，避免 {@code synchronized} 钉死载体线程。</li>
 * </ul>
 */
public final class BoundedVirtualKeyExecutor implements CommandExecutor {

    public static final int DEFAULT_STRIPES = 256;
    public static final int DEFAULT_MAX_INFLIGHT = 256;
    public static final int MIN_INFLIGHT = 1;
    public static final int MAX_INFLIGHT_LIMIT = 4096;

    private final int stripeCount;
    private final int maxInFlight;
    private final int maxQueued;
    private final StripeLane[] lanes;
    private final Semaphore inflightPermits;
    private final ExecutorService virtualExecutor;
    private final AtomicInteger queuedTasks = new AtomicInteger();
    private final AtomicInteger activeTasks = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();

    private static final class StripeLane {
        final ReentrantLock lock = new ReentrantLock();
        final ArrayDeque<Runnable> queue = new ArrayDeque<>(8);
        boolean scheduled;
        int activeAsyncReads;
    }

    public BoundedVirtualKeyExecutor(String name) {
        this(DEFAULT_STRIPES, DEFAULT_MAX_INFLIGHT, DEFAULT_MAX_INFLIGHT * 16, name);
    }

    public BoundedVirtualKeyExecutor(int stripes,
                                     int maxInFlight,
                                     int maxQueued,
                                     String name) {
        this.stripeCount = Math.max(1, stripes);
        this.maxInFlight = Math.max(MIN_INFLIGHT, Math.min(MAX_INFLIGHT_LIMIT, maxInFlight));
        this.maxQueued = Math.max(this.maxInFlight, maxQueued);
        this.lanes = new StripeLane[this.stripeCount];
        for (int i = 0; i < this.stripeCount; i++) {
            lanes[i] = new StripeLane();
        }
        this.inflightPermits = new Semaphore(this.maxInFlight);
        String prefix = (name == null || name.isBlank()) ? "gateway-vt-" : name + "-vt-";
        this.virtualExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name(prefix, 0).factory());
    }

    @Override
    public int tryAcquireAsyncRead(byte[] key) {
        if (closed.get()) {
            return -1;
        }
        if (queuedTasks.incrementAndGet() > maxQueued) {
            queuedTasks.decrementAndGet();
            return -1;
        }
        if (closed.get() || !inflightPermits.tryAcquire()) {
            queuedTasks.decrementAndGet();
            return -1;
        }
        int stripe = ShardRouter.route(key, stripeCount);
        StripeLane lane = lanes[stripe];
        lane.lock.lock();
        try {
            if (closed.get() || lane.scheduled || !lane.queue.isEmpty()) {
                inflightPermits.release();
                queuedTasks.decrementAndGet();
                return -1;
            }
            lane.activeAsyncReads++;
            activeTasks.incrementAndGet();
            return stripe;
        } finally {
            lane.lock.unlock();
        }
    }

    @Override
    public void releaseAsyncRead(int stripe) {
        if (stripe < 0 || stripe >= stripeCount) {
            return;
        }
        StripeLane lane = lanes[stripe];
        boolean needSchedule = false;
        lane.lock.lock();
        try {
            if (lane.activeAsyncReads > 0) {
                lane.activeAsyncReads--;
            }
            if (lane.activeAsyncReads == 0
                    && !lane.scheduled
                    && !lane.queue.isEmpty()
                    && !closed.get()) {
                lane.scheduled = true;
                needSchedule = true;
            }
        } finally {
            lane.lock.unlock();
            activeTasks.decrementAndGet();
            inflightPermits.release();
            queuedTasks.decrementAndGet();
        }
        if (needSchedule) {
            try {
                virtualExecutor.execute(() -> drainStripe(lane));
            } catch (RejectedExecutionException rejected) {
                clearStripeOnClose(lane);
            }
        }
    }

    @Override
    public boolean submit(byte[] key, Runnable task) {
        if (task == null || closed.get()) {
            return false;
        }
        if (queuedTasks.incrementAndGet() > maxQueued) {
            queuedTasks.decrementAndGet();
            return false;
        }
        if (closed.get()) {
            queuedTasks.decrementAndGet();
            return false;
        }
        int stripe = ShardRouter.route(key, stripeCount);
        StripeLane lane = lanes[stripe];
        boolean needSchedule = false;
        lane.lock.lock();
        try {
            if (closed.get()) {
                queuedTasks.decrementAndGet();
                return false;
            }
            lane.queue.addLast(task);
            // 若当前有在途异步读（activeAsyncReads > 0），写任务入队等待最后一个异步读释放时立即唤醒；
            // 且因 queue 非空，后续新异步读自动退回队列尾部，杜绝写饥饿。
            if (!lane.scheduled && lane.activeAsyncReads == 0) {
                lane.scheduled = true;
                needSchedule = true;
            }
        } finally {
            lane.lock.unlock();
        }
        if (needSchedule) {
            try {
                virtualExecutor.execute(() -> drainStripe(lane));
            } catch (RejectedExecutionException rejected) {
                clearStripeOnClose(lane);
                return false;
            }
        }
        return true;
    }

    private void drainStripe(StripeLane lane) {
        boolean handedOff = false;
        try {
            while (true) {
                Runnable next;
                lane.lock.lock();
                try {
                    if (closed.get()) {
                        clearQueueLocked(lane);
                        lane.scheduled = false;
                        handedOff = true;
                        return;
                    }
                    next = lane.queue.pollFirst();
                    if (next == null) {
                        lane.scheduled = false;
                        handedOff = true;
                        return;
                    }
                } finally {
                    lane.lock.unlock();
                }
                executeWithPermit(next);
            }
        } finally {
            // 仅在异常退出未归还 scheduled 权柄时兜底清理/重调度；
            // 严禁在正常退出已解锁后二次改写 lane.scheduled=false，防止覆盖新进写任务的 scheduled 标志（ABA 竞态）。
            if (!handedOff) {
                boolean reschedule = false;
                lane.lock.lock();
                try {
                    if (closed.get()) {
                        clearQueueLocked(lane);
                        lane.scheduled = false;
                    } else if (!lane.queue.isEmpty()) {
                        reschedule = true;
                    } else {
                        lane.scheduled = false;
                    }
                } finally {
                    lane.lock.unlock();
                }
                if (reschedule) {
                    try {
                        virtualExecutor.execute(() -> drainStripe(lane));
                    } catch (RejectedExecutionException ignored) {
                        clearStripeOnClose(lane);
                    }
                }
            }
        }
    }

    private void clearQueueLocked(StripeLane lane) {
        int dropped = lane.queue.size();
        lane.queue.clear();
        if (dropped > 0) {
            queuedTasks.addAndGet(-dropped);
        }
    }

    private void executeWithPermit(Runnable task) {
        boolean acquired = false;
        try {
            inflightPermits.acquire();
            acquired = true;
            if (!closed.get()) {
                activeTasks.incrementAndGet();
                try {
                    task.run();
                } catch (RuntimeException ignored) {
                    // CommandEngine 已捕获并经 callback 传递异常；兜底避免打断同条带后续任务
                } finally {
                    activeTasks.decrementAndGet();
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            if (acquired) {
                inflightPermits.release();
            }
            queuedTasks.decrementAndGet();
        }
    }

    private void clearStripeOnClose(StripeLane lane) {
        lane.lock.lock();
        try {
            int dropped = lane.queue.size();
            lane.queue.clear();
            lane.scheduled = false;
            if (dropped > 0) {
                queuedTasks.addAndGet(-dropped);
            }
        } finally {
            lane.lock.unlock();
        }
    }

    public int stripeCount() {
        return stripeCount;
    }

    public int maxInFlight() {
        return maxInFlight;
    }

    public int maxQueued() {
        return maxQueued;
    }

    public int activeCount() {
        return activeTasks.get();
    }

    public int queuedCount() {
        return Math.max(0, queuedTasks.get());
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            virtualExecutor.shutdownNow();
            for (StripeLane lane : lanes) {
                clearStripeOnClose(lane);
            }
        }
    }
}
