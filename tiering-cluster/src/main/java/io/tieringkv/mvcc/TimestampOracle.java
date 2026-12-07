package io.tieringkv.mvcc;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 单调时间戳 Oracle（ADR-0072 + Wave 7A ADR-0386）：
 * 支持进程内单调分配与远端 Metadata 权威 TSO（严格 {@code batch=1} 零客户端预取，
 * 保障 Safe-TS 屏障外部一致性不变量不被多 Gateway 本地缓存迟到事务击穿）。
 */
public final class TimestampOracle {

    private final AtomicLong next;
    private final LongSupplier remoteAllocator;
    private final AtomicLong lastRemote = new AtomicLong();

    public TimestampOracle() {
        this.next = new AtomicLong(new HybridLogicalClock().now());
        this.remoteAllocator = null;
    }

    private TimestampOracle(LongSupplier remoteAllocator) {
        this.next = null;
        this.remoteAllocator = Objects.requireNonNull(remoteAllocator, "remoteAllocator");
    }

    /** 创建远端权威 TSO 客户端：每次按需申请 1 个时间戳，严禁本地预取缓存（ADR-0386）。 */
    public static TimestampOracle remote(LongSupplier allocator) {
        return new TimestampOracle(allocator);
    }

    public boolean isRemote() {
        return remoteAllocator != null;
    }

    public long nextTimestamp() {
        if (remoteAllocator != null) {
            long ts = remoteAllocator.getAsLong();
            lastRemote.accumulateAndGet(ts, Math::max);
            return ts;
        }
        return next.getAndIncrement();
    }

    /** 分配 n 个连续时间戳，返回首个（[base, base+n)）；远端模式严禁 n > 1 批量预取。 */
    public long nextBatch(int n) {
        if (n <= 0) {
            throw new IllegalArgumentException("batch size must be positive");
        }
        if (remoteAllocator != null) {
            if (n > 1) {
                throw new UnsupportedOperationException(
                        "remote TSO forbids client batch prefetch (n=" + n + ") to preserve Safe-TS external consistency");
            }
            return nextTimestamp();
        }
        long base = next.getAndAdd(n);
        if (base > Long.MAX_VALUE - n) {
            throw new IllegalStateException("timestamp overflow");
        }
        return base;
    }

    public long peek() {
        if (remoteAllocator != null) {
            return lastRemote.get();
        }
        return next.get();
    }

    /** 恢复：从持久化时间戳继续（不回退）。 */
    public void recover(long lastTimestamp) {
        if (remoteAllocator != null) {
            lastRemote.accumulateAndGet(lastTimestamp, Math::max);
            return;
        }
        next.accumulateAndGet(lastTimestamp + 1, Math::max);
    }
}
