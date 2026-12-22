package io.tieringkv.storage.cold;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;

/**
 * 纯 JDK 无锁 GCRA Compaction 写入限速器（Wave 11D ADR-0402 + Stage 3 ADR-0405 无锁升级）：
 * <ul>
 *   <li>以 {@value #DEFAULT_CHUNK_BYTES}（64 KiB）为步长平滑节流，通过单 {@link AtomicLong} CAS（GCRA 算法）完成
 *       零锁配额记账，休眠全程以 {@link LockSupport#parkNanos(long)} 执行，零锁零 {@code synchronized}，
 *       严守 {@code jdk.VirtualThreadPinned = 0}；</li>
 *   <li>每经历单个 {@value #MAX_PARK_SLICE_NANOS}（50 ms）休眠切片即增量汇报 {@code throttledNanos} 并维护
 *       {@link #hasActiveWaiters()}，彻底消除长休眠期间外部取消/测试探针的观测滞后；</li>
 *   <li>支持运行期无锁动态调速（{@link #updateRateBytesPerSec(long)}），供 {@link AdaptiveCompactionRateLimiter} 复用；</li>
 *   <li>停机/取消调用 {@link #cancel()} 时通过 {@link LockSupport#unpark(Thread)} 毫秒级唤醒全部等待线程。</li>
 * </ul>
 */
public class CompactionRateLimiter {

    /** 默认限速切片步长：64 KiB（对齐 SSTableWriter BufferedOutputStream 缓冲尺寸）。 */
    public static final int DEFAULT_CHUNK_BYTES = 64 * 1024;
    /** 令牌桶突发上限：256 KiB（兼顾小步长平滑性与多 MB 合并精确限速收敛）。 */
    private static final long MAX_BURST_BYTES = 256L * 1024L;
    /** 单次 parkNanos 安全上限（50 ms），兼顾 cancel/interrupt 兜底与增量限速统计刷新。 */
    private static final long MAX_PARK_SLICE_NANOS = 50_000_000L;

    private final AtomicLong rateBytesPerSec;
    private final AtomicLong nextFreeNanos;
    private final Set<Thread> waiters = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeWaiters = new AtomicInteger();
    private final LongAdder throttledNanos = new LongAdder();
    private final LongAdder acquiredBytes = new LongAdder();
    private volatile LongConsumer throttledListener;
    private volatile boolean cancelled;

    public CompactionRateLimiter(long rateBytesPerSec) {
        this(rateBytesPerSec, null);
    }

    public CompactionRateLimiter(long rateBytesPerSec, LongConsumer throttledListener) {
        if (rateBytesPerSec <= 0L) {
            throw new IllegalArgumentException("rateBytesPerSec must be positive, got: " + rateBytesPerSec);
        }
        this.rateBytesPerSec = new AtomicLong(rateBytesPerSec);
        long initialBurst = Math.min(DEFAULT_CHUNK_BYTES, burstBytesFor(rateBytesPerSec));
        long initialCreditNanos = Math.max(1L, Math.round(initialBurst * 1_000_000_000.0 / rateBytesPerSec));
        // 初始预置 1 个 64 KiB 步长额度：首块即刻写出，随后按精确速率平滑节流
        this.nextFreeNanos = new AtomicLong(System.nanoTime() - initialCreditNanos);
        this.throttledListener = throttledListener;
    }

    private static long burstBytesFor(long rateBps) {
        long rawBurst = Math.max(DEFAULT_CHUNK_BYTES, rateBps / 8L);
        return Math.min(rawBurst, MAX_BURST_BYTES);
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
        return rateBytesPerSec.get();
    }

    public double rateMbps() {
        return rateBytesPerSec.get() / (1024.0 * 1024.0);
    }

    /** 运行期无锁动态更新限速上限（字节/秒），供自适应限速器调用。 */
    protected final void updateRateBytesPerSec(long newRateBytesPerSec) {
        if (newRateBytesPerSec <= 0L) {
            throw new IllegalArgumentException("rateBytesPerSec must be positive, got: " + newRateBytesPerSec);
        }
        long previous = rateBytesPerSec.getAndSet(newRateBytesPerSec);
        if (newRateBytesPerSec > previous) {
            for (Thread waiter : waiters) {
                LockSupport.unpark(waiter);
            }
        }
    }

    /** 每次切片记账前的扩展钩子（默认无操作；自适应子类在此执行周期 AIMD 评估）。 */
    protected void beforeAcquireChunk() {
    }

    public long throttledNanos() {
        return throttledNanos.sum();
    }

    public long acquiredBytes() {
        return acquiredBytes.sum();
    }

    public boolean hasActiveWaiters() {
        return activeWaiters.get() > 0;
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
        beforeAcquireChunk();

        long rateBps = rateBytesPerSec.get();
        long burstBytes = burstBytesFor(rateBps);
        long maxCreditNanos = Math.max(1L, Math.round(burstBytes * 1_000_000_000.0 / rateBps));
        long costNanos = Math.max(1L, (long) Math.ceil(chunkBytes * 1_000_000_000.0 / rateBps));
        long now = System.nanoTime();
        long targetNanos;
        while (true) {
            long prev = nextFreeNanos.get();
            long minStart = now - maxCreditNanos;
            long start = Math.max(prev, minStart);
            long next = start + costNanos;
            if (nextFreeNanos.compareAndSet(prev, next)) {
                targetNanos = next;
                break;
            }
            now = System.nanoTime();
        }

        long sleptNanos = 0L;
        if (targetNanos > now) {
            Thread current = Thread.currentThread();
            while (true) {
                checkNotCancelled();
                long rem = targetNanos - System.nanoTime();
                if (rem <= 0L) {
                    break;
                }
                long sliceStart = System.nanoTime();
                activeWaiters.incrementAndGet();
                waiters.add(current);
                try {
                    if (cancelled || current.isInterrupted()) {
                        throw new CompactionCancelledException("compaction cancelled while throttled");
                    }
                    LockSupport.parkNanos(Math.min(rem, MAX_PARK_SLICE_NANOS));
                } finally {
                    waiters.remove(current);
                    activeWaiters.decrementAndGet();
                    long sliceNanos = Math.max(0L, System.nanoTime() - sliceStart);
                    if (sliceNanos > 0L) {
                        sleptNanos += sliceNanos;
                        throttledNanos.add(sliceNanos);
                        LongConsumer listener = this.throttledListener;
                        if (listener != null) {
                            listener.accept(sliceNanos);
                        }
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
