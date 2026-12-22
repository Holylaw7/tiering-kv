package io.tieringkv.storage.tiering;

import io.tieringkv.storage.AbstractStorageDecorator;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.wal.WALStorageEngine;

/**
 * 分层写路径装饰器（ADR-0020）：写前背压检查，写后水位检查（触发异步 Flush）。
 * 命令层无感知。原子写（INCR/APPEND/EXPIRE 等）同样走背压（ADR-0351）。
 *
 * <p>v6.5.1 P0-11：绝不允许在已持有 L3(keyLock) 期间阻塞等待背压；外层装饰器在获取 L3 前
 * 须先调用 {@link #ensureWritable()}（或将本装饰器置于 L3 装饰器外侧）。
 */
public final class TieringStorageEngine extends AbstractStorageDecorator {

    private final TieringController controller;
    private final WALStorageEngine walStorage;

    public TieringStorageEngine(StorageEngine delegate, TieringController controller) {
        super(delegate);
        this.controller = controller;
        this.walStorage = locateWalStorage(delegate);
    }

    private static WALStorageEngine locateWalStorage(StorageEngine engine) {
        StorageEngine cursor = engine;
        while (cursor != null) {
            if (cursor instanceof WALStorageEngine wal) {
                return wal;
            }
            if (cursor instanceof AbstractStorageDecorator decorator) {
                cursor = decorator.unwrapDelegate();
            } else {
                return null;
            }
        }
        return null;
    }

    /** 在获取 L3(keyLock) 之前执行背压等待，避免 CRITICAL 持锁死锁（v6.5.1 P0-11）。 */
    public void ensureWritable() {
        if (!controller.awaitWritable()) {
            throw new BackpressureException("memory critical: writes limited");
        }
    }

    private void awaitWritableForKey(byte[] key) {
        if (walStorage != null && key != null && walStorage.walManager().isKeyLockHeldByCurrentThread(key)) {
            // 严禁持 L3 锁期间阻塞等待；若仍处于 CRITICAL 直接快速失败，消除三向死锁
            if (controller.currentState() == TierState.CRITICAL) {
                throw new BackpressureException("memory critical: writes limited");
            }
            return;
        }
        ensureWritable();
    }

    @Override
    public void put(byte[] key, byte[] value, long ttlMillis) {
        awaitWritableForKey(key);
        delegate.put(key, value, ttlMillis);
        controller.onWriteCompleted();
    }

    @Override
    public void putOwned(byte[] key, byte[] value, long ttlMillis) {
        awaitWritableForKey(key);
        delegate.putOwned(key, value, ttlMillis);
        controller.onWriteCompleted();
    }

    @Override
    public long applyWriteBatch(int shardHint, java.util.List<io.tieringkv.storage.WriteOp> ops) {
        boolean hasPut = false;
        for (int i = 0; i < ops.size(); i++) {
            if (!ops.get(i).delete()) {
                hasPut = true;
                break;
            }
        }
        if (hasPut) {
            ensureWritable();
        }
        long deletedMask = delegate.applyWriteBatch(shardHint, ops);
        controller.onWriteCompleted();
        return deletedMask;
    }

    @Override
    public boolean delete(byte[] key) {
        boolean removed = delegate.delete(key);
        controller.onWriteCompleted();
        return removed;
    }

    @Override
    public void clear() {
        delegate.clear();
        controller.onWriteCompleted();
    }

    @Override
    public long increment(byte[] key, long delta) {
        awaitWritableForKey(key);
        long result = atomic().increment(key, delta);
        controller.onWriteCompleted();
        return result;
    }

    @Override
    public int append(byte[] key, byte[] value) {
        awaitWritableForKey(key);
        int result = atomic().append(key, value);
        controller.onWriteCompleted();
        return result;
    }

    @Override
    public byte[] getSet(byte[] key, byte[] value) {
        awaitWritableForKey(key);
        byte[] old = atomic().getSet(key, value);
        controller.onWriteCompleted();
        return old;
    }

    @Override
    public byte[] getAndSetPreservingTtl(byte[] key, byte[] value) {
        awaitWritableForKey(key);
        byte[] old = atomic().getAndSetPreservingTtl(key, value);
        controller.onWriteCompleted();
        return old;
    }

    @Override
    public byte[] getDelete(byte[] key) {
        awaitWritableForKey(key);
        byte[] old = atomic().getDelete(key);
        controller.onWriteCompleted();
        return old;
    }

    @Override
    public boolean putIfAbsent(byte[] key, byte[] value) {
        awaitWritableForKey(key);
        boolean wrote = atomic().putIfAbsent(key, value);
        controller.onWriteCompleted();
        return wrote;
    }

    @Override
    public boolean persist(byte[] key) {
        awaitWritableForKey(key);
        boolean ok = atomic().persist(key);
        controller.onWriteCompleted();
        return ok;
    }

    @Override
    public boolean expireAt(byte[] key, long expireAtMillis) {
        awaitWritableForKey(key);
        boolean ok = atomic().expireAt(key, expireAtMillis);
        controller.onWriteCompleted();
        return ok;
    }

    @Override
    public byte[] update(byte[] key, java.util.function.UnaryOperator<byte[]> transform) {
        awaitWritableForKey(key);
        byte[] updated = atomic().update(key, transform);
        controller.onWriteCompleted();
        return updated;
    }

    @Override
    public SetResult setConditional(byte[] key,
                                    byte[] value,
                                    long ttlMillis,
                                    SetCondition condition,
                                    boolean requireStringPrevious) {
        awaitWritableForKey(key);
        SetResult result = atomic().setConditional(key, value, ttlMillis, condition, requireStringPrevious);
        if (result.applied()) {
            controller.onWriteCompleted();
        }
        return result;
    }

    @Override
    public boolean rename(byte[] oldKey, byte[] newKey) {
        if (walStorage != null
                && (walStorage.walManager().isKeyLockHeldByCurrentThread(oldKey)
                || walStorage.walManager().isKeyLockHeldByCurrentThread(newKey))) {
            if (controller.currentState() == TierState.CRITICAL) {
                throw new BackpressureException("memory critical: writes limited");
            }
        } else {
            ensureWritable();
        }
        boolean renamed = atomic().rename(oldKey, newKey);
        if (renamed) {
            controller.onWriteCompleted();
        }
        return renamed;
    }
}
