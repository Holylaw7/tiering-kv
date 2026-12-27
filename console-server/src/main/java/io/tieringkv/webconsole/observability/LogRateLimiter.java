package io.tieringkv.webconsole.observability;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 控制台高频重复 WARN 日志 1 秒 CAS 限频器（v7.3.4 Hotfix F-03）：
 * 防止限流命中或高频 4xx 请求持续刷写 WARN JSONL 日志并触发磁盘滚动风暴。
 */
public final class LogRateLimiter {

    public static final long DEFAULT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);

    private final long intervalNanos;
    private final LongSupplier clockNanos;
    private final AtomicLong lastEmitNanos = new AtomicLong(0L);
    private final AtomicLong suppressed = new AtomicLong(0L);

    public LogRateLimiter() {
        this(DEFAULT_INTERVAL_NANOS, System::nanoTime);
    }

    public LogRateLimiter(long intervalNanos, LongSupplier clockNanos) {
        this.intervalNanos = Math.max(1L, intervalNanos);
        this.clockNanos = clockNanos == null ? System::nanoTime : clockNanos;
    }

    /**
     * 尝试获取当前窗口的 WARN 日志许可。
     *
     * @return 允许输出时返回上一窗口内被抑制的条数（{@code >= 0}）；被节流时返回 {@code -1}
     */
    public long tryAcquire() {
        long now = clockNanos.getAsLong();
        long token = now == 0L ? 1L : now;
        long prev = lastEmitNanos.get();
        if (prev != 0L && (token - prev) < intervalNanos) {
            suppressed.incrementAndGet();
            return -1L;
        }
        if (lastEmitNanos.compareAndSet(prev, token)) {
            return suppressed.getAndSet(0L);
        }
        suppressed.incrementAndGet();
        return -1L;
    }

    public long suppressedCount() {
        return suppressed.get();
    }
}
