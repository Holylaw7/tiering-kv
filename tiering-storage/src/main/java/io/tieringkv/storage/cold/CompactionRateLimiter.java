package io.tieringkv.storage.cold;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

/**
 * 纯 JDK 令牌桶 Compaction 写入限速器（Wave 11D / ADR-0402）：
 * <ul>
 *   <li>以 {@value #DEFAULT_CHUNK_BYTES}（64 KiB）为步长平滑节流，避免大块突发刷盘打满 HDD 队列；</li>
 *   <li>仅在纯内存令牌算术区间（&lt; 100 ns）持有 {@link ReentrantLock}，休眠完全在锁外以
 *       {@link LockSupport#parkNanos(long)} 执行，零 {@code synchronized}，严守
 *       {@code jdk.VirtualThreadPinned = 0}；</li>
 *   <li>停机/取消调用 {@link #cancel()} 时通过 {@link LockSupport#unpark(Thread)} 毫秒级唤醒全部等待线程，
 *       绝不拖慢优雅停机。</li>
 * </ul>
 */
public final class CompactionRateLimiter {

    /** 默认限速切片步长：64 KiB（对齐 SSTableWriter BufferedOutputStream 缓冲尺寸）。 */
    public static final int DEFAULT_CHUNK_BYTES = 64 * 1024;
    /** 令牌桶突发上限：256 KiB（兼顾小步长平滑性与多 MB 合并精确限速收敛）。 */
    private static final long MAX_BURST_BYTES = 256L * 1024L;
    /** 单次 parkNanos 安全上限（50 ms），作为 cancel/interrupt 之外的二次兜底。 */
    private static final long MAX_PARK_SLICE_NANOS = 50_000_000L;

    private final long rateBytesPerSec;
    private final double burstBytes;
    private final ReentrantLock lock = new ReentrantLock();
    private final Set<Thread> waiters = ConcurrentHashMap.newKeySet();
    private final LongAdder throttledNanos = new LongAdder();
    private final LongAdder acquiredBytes = new LongAdder();
    private volatile LongConsumer throttledListener;
    private volatile boolean cancelled;

    private double storedPermits;
    private long nextFreeNanos;

    public CompactionRateLimiter(long rateBytesPerSec) {
        this(rateBytesPerSec, null);
    }

    public CompactionRateLimiter(long rateBytesPerSec, LongConsumer throttledListener) {
        if (rateBytesPerSec <= 0L) {
            throw new IllegalArgumentException("rateBytesPerSec must be positive, got: " + rateBytesPerSec);
        }
        this.rateBytesPerSec = rateBytesPerSec;
        long rawBurst = Math.max(DEFAULT_CHUNK_BYTES, rateBytesPerSec / 8L);
        this.burstBytes = Math.min(rawBurst, MAX_BURST_BYTES);
        // 初始预置 1 个 64 KiB 步长令牌：首块即刻写出，随后按精确速率平滑节流
        this.storedPermits = Math.min(DEFAULT_CHUNK_BYTES, this.burstBytes);
        this.nextFreeNanos = System.nanoTime();
        this.throttledListener = throttledListener;
    }

    public static CompactionRateLimiter ofMbps(double mbps, LongConsumer throttledListener) {
        long bytesPerSec = CompactionRateLimitOptions.mbpsToBytesPerSec(mbps);
        if (bytesPerSec <= 0L) {
            return null;
        }
        return new CompactionRateLimiter(bytesPerSec, throttledListener);
    }

    public void setThrottledListener(LongConsumer throttledListener) {
        this.throttledListener = throttledListener;
    }

    public long rateBytesPerSec() {
        return rateBytesPerSec;
    }

    public long throttledNanos() {
        return throttledNanos.sum();
    }

    public long acquiredBytes() {
        return acquiredBytes.sum();
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /** 取消限速器并毫秒级唤醒所有处于 {@link LockSupport#parkNanos} 等待中的线程（幂等）。 */
    public void cancel() {
        cancelled = true;
        for (Thread waiter : waiters) {
            LockSupport.unpark(waiter);
        }
    }

    /**
     * 申请 {@code bytes} 字节的写入配额；若超步长自动按 64 KiB 切片平滑等待。
     *
     * @return 本次调用实际限速休眠耗时（纳秒）
     * @throws CompactionCancelledException 限速器已取消或当前线程被中断时立即抛出
     */
    public long acquire(int bytes) throws CompactionCancelledException {
        checkNotCancelled();
        if (bytes <= 0) {
            return 0L;
        }
        long totalSleptNanos = 0L;
        int remaining = bytes;
        while (remaining > 0) {
            int chunk = Math.min(remaining, DEFAULT_CHUNK_BYTES);
            totalSleptNanos += acquireChunk(chunk);
            remaining -= chunk;
        }
        return totalSleptNanos;
    }

    private long acquireChunk(int chunkBytes) throws CompactionCancelledException {
        checkNotCancelled();
        final long targetNanos;
        final long waitNanos;
        lock.lock();
        try {
            long now = System.nanoTime();
            if (now > nextFreeNanos) {
                double replenished = (now - nextFreeNanos) * (rateBytesPerSec / 1_000_000_000.0);
                storedPermits = Math.min(burstBytes, storedPermits + replenished);
                nextFreeNanos = now;
            }
            double fromStored = Math.min(chunkBytes, storedPermits);
            double freshNeeded = chunkBytes - fromStored;
            storedPermits -= fromStored;
            long freshWait = freshNeeded <= 0.0
                    ? 0L
                    : (long) Math.ceil(freshNeeded * 1_000_000_000.0 / rateBytesPerSec);
            targetNanos = nextFreeNanos + freshWait;
            nextFreeNanos = targetNanos;
            waitNanos = targetNanos - now;
        } finally {
            lock.unlock();
        }

        long sleptNanos = 0L;
        if (waitNanos > 0L) {
            Thread current = Thread.currentThread();
            long sleepStart = System.nanoTime();
            try {
                while (true) {
                    checkNotCancelled();
                    long rem = targetNanos - System.nanoTime();
                    if (rem <= 0L) {
                        break;
                    }
                    waiters.add(current);
                    try {
                        if (cancelled || current.isInterrupted()) {
                            throw new CompactionCancelledException("compaction cancelled while throttled");
                        }
                        LockSupport.parkNanos(Math.min(rem, MAX_PARK_SLICE_NANOS));
                    } finally {
                        waiters.remove(current);
                    }
                }
            } finally {
                sleptNanos = Math.max(0L, System.nanoTime() - sleepStart);
                if (sleptNanos > 0L) {
                    throttledNanos.add(sleptNanos);
                    LongConsumer listener = this.throttledListener;
                    if (listener != null) {
                        listener.accept(sleptNanos);
                    }
                }
            }
        }
        acquiredBytes.add(chunkBytes);
        return sleptNanos;
    }

    private void checkNotCancelled() throws CompactionCancelledException {
        if (cancelled) {
            throw new CompactionCancelledException("compaction rate limiter cancelled");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new CompactionCancelledException("compaction thread interrupted");
        }
    }
}
