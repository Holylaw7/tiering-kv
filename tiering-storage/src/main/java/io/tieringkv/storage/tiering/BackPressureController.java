package io.tieringkv.storage.tiering;

import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.storage.memory.MemoryManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/** 背压控制（ADR-0021）：CRITICAL 时有界等待，超时由写路径拒绝。 */
public final class BackPressureController {

    private static final Logger LOG = LoggerFactory.getLogger(BackPressureController.class);

    private final WatermarkManager watermark;
    private final MemoryManager memory;
    private final LongSupplier entryCount;
    private final LongSupplier pendingTasks;
    private final Object monitor = new Object();
    private final AtomicInteger waiters = new AtomicInteger();
    private volatile boolean externalCritical;

    public BackPressureController(
            WatermarkManager watermark,
            MemoryManager memory,
            LongSupplier entryCount,
            LongSupplier pendingTasks) {
        this.watermark = watermark;
        this.memory = memory;
        this.entryCount = entryCount;
        this.pendingTasks = pendingTasks;
    }

    /** 由 cgroup Autopilot 在容器逼近 OOM 红线时注入外部临界背压；解除时立即唤醒等待写线程。 */
    public void setExternalCritical(boolean critical) {
        boolean prev = this.externalCritical;
        this.externalCritical = critical;
        if (prev != critical) {
            OpsStructuredLog.warn(LOG, OpsEventCode.NET_BACKPRESSURE_STATE_CHANGE,
                    "External memory backpressure state changed",
                    "from", prev ? "CRITICAL" : "NORMAL",
                    "to", critical ? "CRITICAL" : "NORMAL");
        }
        if (prev && !critical) {
            notifyStateChanged();
        }
    }

    public boolean isExternalCritical() {
        return externalCritical;
    }

    public TierState currentState() {
        if (externalCritical) {
            return TierState.CRITICAL;
        }
        return watermark.evaluate(
                memory.usedBytes(), memory.maxBytes(), entryCount.getAsLong(), pendingTasks.getAsLong());
    }

    /** 等待可写；超时返回 false（调用方抛 BackpressureException）。 */
    public boolean awaitWritable(long timeoutMillis) {
        if (currentState() != TierState.CRITICAL) {
            return true;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        waiters.incrementAndGet();
        try {
            while (currentState() == TierState.CRITICAL) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                long remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
                long waitMillis = Math.min(50L, Math.max(1L, remainingMillis));
                synchronized (monitor) {
                    // 锁内双重校验，防止 flush/migration 在 wait 之前完成导致丢唤醒（v6.5.1 P0-11）
                    if (currentState() != TierState.CRITICAL) {
                        return true;
                    }
                    try {
                        monitor.wait(waitMillis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            return true;
        } finally {
            waiters.decrementAndGet();
        }
    }

    public void notifyStateChanged() {
        if (waiters.get() == 0) {
            return;
        }
        synchronized (monitor) {
            monitor.notifyAll();
        }
    }
}
