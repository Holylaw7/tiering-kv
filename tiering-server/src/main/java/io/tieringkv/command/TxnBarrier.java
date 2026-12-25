package io.tieringkv.command;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Supplier;

/**
 * 真正 128 字节缓存行填充的分条带事务排他屏障（v7.3.3 M2-P1-05）：
 * <ul>
 *   <li>直接继承 {@link StampedLock} 并在子类实例内追加 128 字节尾填充，确保 {@code StampedLock.state}
 *       独立占据私有缓存行（消除 {@code ReentrantReadWriteLock.NonfairSync} 内部对象伪共享与
 *       {@code HoldCounter} ThreadLocal 开销）；</li>
 *   <li>批写热路径 {@code executeWriteBatch} 直接按分片 ID 无分配加解锁；通用命令路径经每线程可重入
 *       {@link SharedLease} 兼容 {@code EVAL/EVALSHA} 递归调用且避免读写锁升级死锁；</li>
 *   <li>常规内联读热路径仅做单次 volatile {@link #isExclusiveActive()} 探测，稳态零写开销；</li>
 *   <li>{@code EXEC} 事务按固定升序获取全部 64 条带写锁，确保 {@code versionsMatch()}、
 *       回滚快照、事务内命令执行与失败回滚与跨分片并发写严格原子隔离，杜绝 WATCH 竞态窗口且零死锁。</li>
 * </ul>
 */
final class TxnBarrier {

    private static final int STRIPE_COUNT = 64;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final AtomicInteger NEXT_THREAD_STRIPE = new AtomicInteger();

    private final PaddedStampedLock[] stripes = new PaddedStampedLock[STRIPE_COUNT];
    private final ThreadLocal<SharedLease> threadLease = ThreadLocal.withInitial(
            () -> new SharedLease(NEXT_THREAD_STRIPE.getAndIncrement() & STRIPE_MASK));
    private volatile boolean exclusiveActive;

    TxnBarrier() {
        for (int i = 0; i < STRIPE_COUNT; i++) {
            stripes[i] = new PaddedStampedLock();
        }
    }

    boolean isExclusiveActive() {
        return exclusiveActive;
    }

    /** 非重入热路径直接按分片 ID 加共享读锁（零 ThreadLocal 访问）。 */
    long lockSharedDirect(int shardId) {
        return stripes[shardId & STRIPE_MASK].readLock();
    }

    void unlockSharedDirect(int shardId, long stamp) {
        stripes[shardId & STRIPE_MASK].unlockRead(stamp);
    }

    /** 可重入共享租约（用于通用命令路径，兼容 EVAL/EVALSHA 内部回调 CommandEngine.execute）。 */
    SharedLease acquireSharedReentrant() {
        SharedLease lease = threadLease.get();
        if (lease.depth++ == 0) {
            lease.stamp = stripes[lease.stripe].readLock();
        }
        return lease;
    }

    void releaseSharedReentrant(SharedLease lease) {
        if (--lease.depth == 0) {
            stripes[lease.stripe].unlockRead(lease.stamp);
        }
    }

    /** 事务排他执行：严格升序加全部写锁、逆序释放，且仅在顶层外围持锁。 */
    <T> T runExclusive(Supplier<T> action) {
        long[] stamps = new long[STRIPE_COUNT];
        int acquired = 0;
        try {
            for (int i = 0; i < STRIPE_COUNT; i++) {
                stamps[i] = stripes[i].writeLock();
                acquired++;
            }
            exclusiveActive = true;
            try {
                return action.get();
            } finally {
                exclusiveActive = false;
            }
        } finally {
            for (int i = acquired - 1; i >= 0; i--) {
                stripes[i].unlockWrite(stamps[i]);
            }
        }
    }

    static final class SharedLease {
        final int stripe;
        int depth;
        long stamp;

        SharedLease(int stripe) {
            this.stripe = stripe;
        }
    }

    /** 128 字节尾填充，消除 64B 缓存行与相邻 L2 空间预取行（128B）上的跨核伪共享。 */
    private static final class PaddedStampedLock extends StampedLock {
        private static final long serialVersionUID = 1L;
        @SuppressWarnings("unused")
        private long p0, p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15;
    }
}
