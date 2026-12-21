package io.tieringkv.storage.wal;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 零锁零分配滑动窗口 WAL {@code fsync} 延迟统计器（Stage 3 / ADR-0405）：
 * <ul>
 *   <li>固定 128 槽位环形数组（总内存 2 KiB），写路径（{@link #record(long)}）仅 1 次原子自增与 2 次 release 写（~5 ns），
 *       绝不加锁、绝不分配堆对象、绝不钉死虚拟线程；</li>
 *   <li>读路径（{@link #p99Nanos(long)}）仅在 Compaction 调速（每 500 ms）或 {@code /metrics} 抓取时运行，
 *       采集最近窗口内的样本并返回精确 P99，供 {@code AdaptiveCompactionRateLimiter} 执行前台主动刹车。</li>
 * </ul>
 */
public final class WalFsyncLatencyWindow {

    private static final int CAPACITY = 128;
    private static final int MASK = CAPACITY - 1;
    /** 默认滑动统计窗口：5 秒（覆盖 EVERY_SEC 与 ALWAYS 两种 fsync 策略）。 */
    public static final long DEFAULT_WINDOW_NANOS = 5_000_000_000L;

    private static final VarHandle LONG_ARRAY = MethodHandles.arrayElementVarHandle(long[].class);

    private final long[] timestamps = new long[CAPACITY];
    private final long[] durations = new long[CAPACITY];
    private final AtomicInteger writeCursor = new AtomicInteger();

    /** 记录一次 WAL fsync/fdatasync 真实耗时（纳秒）。 */
    public void record(long durationNanos) {
        recordAt(System.nanoTime(), durationNanos);
    }

    /** 带显式单调时间戳的记录入口（供确定性单测验证滑窗过期逻辑）。 */
    public void recordAt(long nowNanos, long durationNanos) {
        int idx = writeCursor.getAndIncrement() & MASK;
        long clamped = Math.max(0L, durationNanos);
        // 避免使用 0 作为有效时间戳（0 表示空槽）
        long ts = nowNanos == 0L ? 1L : nowNanos;
        LONG_ARRAY.setRelease(durations, idx, clamped);
        LONG_ARRAY.setRelease(timestamps, idx, ts);
    }

    /** 返回最近 {@value #DEFAULT_WINDOW_NANOS} 窗口内的 P99 耗时（纳秒）；无近期样本返回 0。 */
    public long p99Nanos() {
        return p99Nanos(DEFAULT_WINDOW_NANOS, System.nanoTime());
    }

    /** 返回最近 {@code windowNanos} 窗口内的 P99 耗时（纳秒）；无近期样本返回 0。 */
    public long p99Nanos(long windowNanos) {
        return p99Nanos(windowNanos, System.nanoTime());
    }

    /** 带显式当前单调时钟的窗口 P99 计算（供确定性单测）。 */
    public long p99Nanos(long windowNanos, long nowNanos) {
        long effectiveWindow = Math.max(1L, windowNanos);
        long[] samples = new long[CAPACITY];
        int count = 0;
        for (int i = 0; i < CAPACITY; i++) {
            long ts = (long) LONG_ARRAY.getAcquire(timestamps, i);
            if (ts == 0L) {
                continue;
            }
            long age = nowNanos - ts;
            if (age >= 0L && age <= effectiveWindow) {
                long dur = (long) LONG_ARRAY.getAcquire(durations, i);
                samples[count++] = Math.max(0L, dur);
            }
        }
        if (count == 0) {
            return 0L;
        }
        Arrays.sort(samples, 0, count);
        int idx = Math.min(count - 1, Math.max(0, (int) Math.ceil(count * 0.99) - 1));
        return samples[idx];
    }
}
