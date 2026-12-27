package io.tieringkv.agentmemory.core;

import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * 按 namespace（{@code nsHash}）条带化的读写锁：
 * <ul>
 *   <li>单向锁序铁律：{@code ScopeLocks -> TieringStorageEngine.ensureWritable -> WAL L3 keyLock}；</li>
 *   <li>写/删/touch/分桶追加/索引重建持写锁；语义搜索扫描持读锁，放锁后再执行 KV liveness 回查。</li>
 * </ul>
 */
public final class ScopeLocks {

    private static final int STRIPE_COUNT = 256;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;

    private final ReentrantReadWriteLock[] stripes;

    public ScopeLocks() {
        this.stripes = new ReentrantReadWriteLock[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new ReentrantReadWriteLock();
        }
    }

    private ReentrantReadWriteLock lockFor(String nsHash) {
        int h = nsHash == null ? 0 : nsHash.hashCode();
        h ^= (h >>> 16);
        return stripes[h & STRIPE_MASK];
    }

    public <T> T withWriteLock(String nsHash, Supplier<T> action) {
        ReentrantReadWriteLock.WriteLock lock = lockFor(nsHash).writeLock();
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public void withWriteLockVoid(String nsHash, Runnable action) {
        ReentrantReadWriteLock.WriteLock lock = lockFor(nsHash).writeLock();
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    public <T> T withReadLock(String nsHash, Supplier<T> action) {
        ReentrantReadWriteLock.ReadLock lock = lockFor(nsHash).readLock();
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}
