package io.tieringkv.storage.wal;

import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.ExpirationMath;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.WriteOp;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * WAL 写路径装饰器（ADR-0016 + v6.5.0 Sharded WAL 零分配直写与同分片批量路径 + Wave 3C K1 O(1) CLEAR_ALL 屏障）：
 * 先 append WAL，后应用 MemTable；命令层无感知。TTL 过期不落盘（可由 PUT 记录推导）。
 */
public final class WALStorageEngine
        implements StorageEngine, AtomicStringOps {

    private final WALManager wal;
    private final StorageEngine delegate;
    private final ThreadLocal<LongConsumer> pendingColdClear = new ThreadLocal<>();
    /** 仅在冷层需要与 WAL 在途令牌原子对齐时挂载：确保 cold.delete() 在 WAL+MemTable 成功后、wal.completeApply() 前完成（v7.2.1 + ADR-0403 B1-P1-1）。 */
    private final ThreadLocal<Runnable> pendingPostApply = new ThreadLocal<>();

    public WALStorageEngine(WALManager wal, StorageEngine delegate) {
        this.wal = wal;
        this.delegate = delegate;
    }

    /** 供外层分层装饰器（如 TieringReadStorageEngine）共享同一 WAL 键锁与清空屏障。 */
    public WALManager walManager() {
        return wal;
    }

    /** 供外层装饰器穿透定位底层 MemTable，不改变写入委托语义。 */
    public StorageEngine unwrapDelegate() {
        return delegate;
    }

    @Override
    public void put(byte[] key, byte[] value) {
        put(key, value, NO_TTL);
    }

    @Override
    public void put(byte[] key, byte[] value, long ttlMillis) {
        putInternal(key, value, ttlMillis, false);
    }

    @Override
    public void putOwned(byte[] key, byte[] value, long ttlMillis) {
        putInternal(key, value, ttlMillis, true);
    }

    private void putInternal(byte[] key, byte[] value, long ttlMillis, boolean owned) {
        if (ttlMillis != NO_TTL && ttlMillis <= 0L) {
            // v6.5.1 P0-08：ttl <= 0 立即过期语义必须记为 WAL DELETE，严禁写 PUT(ttl<=0) 致恢复后永久复活
            delete(key);
            return;
        }
        int shardId = wal.routeShard(key);
        wal.withKeyLock(key, () -> {
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, value, ttlMillis);
            try {
                if (owned) {
                    delegate.putOwned(key, value, ttlMillis);
                } else {
                    delegate.put(key, value, ttlMillis);
                }
                runPendingPostApplyOnce();
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    @Override
    public byte[] get(byte[] key) {
        return delegate.get(key);
    }

    /**
     * 供外层分层装饰器在 {@code L3(keyLock)} 内把冷层墓碑写入纳入同一 WAL 在途低水位令牌边界，
     * 保证并发 {@code checkpoint()} 在 {@code cold.delete()} 完成前绝不推进安全低水位（v7.2.1）。
     */
    public boolean deleteWithPostApplyHook(Runnable postDeleteAction, BooleanSupplier fullDecoratorDelete) {
        return runWithPostApplyHook(postDeleteAction, fullDecoratorDelete::getAsBoolean);
    }

    /**
     * 通用 WAL 在途令牌后置钩子（ADR-0403 B1-P1-1）：确保 {@code postApplyAction} 仅在 WAL 追加与热层应用
     * 全部成功后执行，且严格早于 {@code wal.completeApply(shardId, token)}，同时严守 ENOSPC Fail-Closed。
     */
    public <T> T runWithPostApplyHook(Runnable postApplyAction, Supplier<T> action) {
        Runnable previous = pendingPostApply.get();
        pendingPostApply.set(postApplyAction);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                pendingPostApply.remove();
            } else {
                pendingPostApply.set(previous);
            }
        }
    }

    public void runWithPostApplyHook(Runnable postApplyAction, Runnable action) {
        runWithPostApplyHook(postApplyAction, () -> {
            action.run();
            return null;
        });
    }

    private void runPendingPostApplyOnce() {
        Runnable hook = pendingPostApply.get();
        if (hook != null) {
            pendingPostApply.remove();
            hook.run();
        }
    }

    @Override
    public boolean delete(byte[] key) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.DELETE, System.currentTimeMillis(), key, null, NO_TTL);
            try {
                boolean removed = delegate.delete(key);
                runPendingPostApplyOnce();
                return removed;
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    /**
     * 同分片零拷贝批量写（v6.5.0 Phase 2）：
     * 1) 升序批量锁住涉及的 keyLock 条带（最多 16 个且与其他分片严格互斥）；
     * 2) 整批一次性编码直写 WAL 分片（1 次 write + 至多 1 次 fdatasync）；
     * 3) WAL 成功后批量应用 MemTable 并释放低水位令牌；WAL 失败则零条进入 MemTable。
     */
    @Override
    public long applyWriteBatch(int shardHint, List<WriteOp> ops) {
        int count = ops.size();
        if (count == 0) {
            return 0L;
        }
        if (count == 1) {
            WriteOp op = ops.get(0);
            if (op.delete()) {
                return delete(op.key()) ? 1L : 0L;
            }
            if (op.owned()) {
                putOwned(op.key(), op.value(), op.ttlMillis());
            } else {
                put(op.key(), op.value(), op.ttlMillis());
            }
            return 0L;
        }
        int targetShard = wal.routeShard(ops.get(0).key());
        boolean singleShard = true;
        if (wal.shardCount() > 1) {
            for (int i = 1; i < count; i++) {
                if (wal.routeShard(ops.get(i).key()) != targetShard) {
                    singleShard = false;
                    break;
                }
            }
        }
        if (!singleShard) {
            long mask = 0L;
            for (int i = 0; i < count; i++) {
                WriteOp op = ops.get(i);
                if (op.delete()) {
                    if (delete(op.key()) && i < 64) {
                        mask |= (1L << i);
                    }
                } else if (op.owned()) {
                    putOwned(op.key(), op.value(), op.ttlMillis());
                } else {
                    put(op.key(), op.value(), op.ttlMillis());
                }
            }
            return mask;
        }

        final int shardId = targetShard;
        long now = System.currentTimeMillis();
        // v6.5.1 P0-08：将批内 ttl <= 0（且非 NO_TTL）的写入归一化为 DELETE，杜绝 WAL 落盘 PUT(ttl<=0)
        List<WriteOp> normalizedOps = ops;
        for (int i = 0; i < count; i++) {
            WriteOp op = ops.get(i);
            if (!op.delete() && op.ttlMillis() != NO_TTL && op.ttlMillis() <= 0L) {
                if (normalizedOps == ops) {
                    normalizedOps = new java.util.ArrayList<>(ops);
                }
                normalizedOps.set(i, WriteOp.delete(op.key()));
            }
        }
        final List<WriteOp> batchOps = normalizedOps;
        return wal.withBatchKeyLocks(batchOps, () -> {
            long token = wal.appendBatchAndTrack(shardId, batchOps, now);
            try {
                long deletedMask = 0L;
                for (int i = 0; i < count; i++) {
                    WriteOp op = batchOps.get(i);
                    if (op.delete()) {
                        if (delegate.delete(op.key()) && i < 64) {
                            deletedMask |= (1L << i);
                        }
                    } else if (op.owned()) {
                        delegate.putOwned(op.key(), op.value(), op.ttlMillis());
                    } else {
                        delegate.put(op.key(), op.value(), op.ttlMillis());
                    }
                }
                return deletedMask;
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    @Override
    public boolean hasTombstone(byte[] key) {
        return delegate.hasTombstone(key);
    }

    /**
     * 供外层分层装饰器在单一独占屏障（L1 -> L2 -> L3）内完成
     * 「全分片 WAL CLEAR_ALL + fdatasync -> 冷层 clearToEpoch -> 热层与外层缓存清空 -> 收尾」全流程。
     */
    public void clearWithColdHook(LongConsumer coldClearAction, Runnable fullDecoratorClear) {
        wal.runUnderClearBarrier(() -> {
            pendingColdClear.set(coldClearAction);
            try {
                fullDecoratorClear.run();
            } finally {
                pendingColdClear.remove();
            }
        });
    }

    @Override
    public void clear() {
        wal.runUnderClearBarrier(() -> {
            long now = System.currentTimeMillis();
            WALManager.ClearBarrierCommit commit = wal.appendClearBarrierAllShards(now);
            LongConsumer coldClear = pendingColdClear.get();
            if (coldClear != null) {
                coldClear.accept(commit.epoch());
            }
            delegate.clear();
            wal.finalizeClearPostStorage(commit);
        });
    }

    @Override
    public boolean exists(byte[] key) {
        return delegate.exists(key);
    }

    @Override
    public StorageIterator iterator() {
        return delegate.iterator();
    }

    @Override
    public long size() {
        return delegate.size();
    }

    // ---------- 原子字符串操作（WAL-first 委托，ADR-0269；按 key 分片互斥） ----------

    @Override
    public long increment(byte[] key, long delta) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] current = delegate.get(key);
            long base = current == null ? 0
                    : Long.parseLong(new String(current,
                    StandardCharsets.UTF_8));
            long next = Math.addExact(base, delta);
            byte[] nextBytes = Long.toString(next)
                    .getBytes(StandardCharsets.UTF_8);
            long ttl = remainingTtlForWal(key);
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, nextBytes, ttl);
            try {
                applyPreservingTtl(key, nextBytes);
                runPendingPostApplyOnce();
            } finally {
                wal.completeApply(shardId, token);
            }
            return next;
        });
    }

    @Override
    public int append(byte[] key, byte[] value) {
        if (value == null) {
            throw new IllegalArgumentException("null value");
        }
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] current = delegate.get(key);
            byte[] base = current == null ? new byte[0] : current;
            byte[] merged = Arrays.copyOf(base,
                    base.length + value.length);
            System.arraycopy(value, 0, merged, base.length,
                    value.length);
            long ttl = remainingTtlForWal(key);
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, merged, ttl);
            try {
                applyPreservingTtl(key, merged);
                runPendingPostApplyOnce();
            } finally {
                wal.completeApply(shardId, token);
            }
            return merged.length;
        });
    }

    @Override
    public byte[] getSet(byte[] key, byte[] value) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] old = delegate.get(key);
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, value, NO_TTL);
            try {
                byte[] res;
                if (delegate instanceof AtomicStringOps atomic) {
                    res = atomic.getSet(key, value);
                } else {
                    delegate.put(key, value);
                    res = old;
                }
                runPendingPostApplyOnce();
                return res;
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    @Override
    public byte[] getAndSetPreservingTtl(
            byte[] key, byte[] value) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] old = delegate.get(key);
            long ttl = remainingTtlForWal(key);
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, value, ttl);
            try {
                applyPreservingTtl(key, value);
                runPendingPostApplyOnce();
            } finally {
                wal.completeApply(shardId, token);
            }
            return old;
        });
    }

    @Override
    public byte[] getDelete(byte[] key) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] old = delegate.get(key);
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.DELETE, System.currentTimeMillis(), key, null, NO_TTL);
            try {
                byte[] res;
                if (delegate instanceof AtomicStringOps atomic) {
                    res = atomic.getDelete(key);
                } else {
                    delegate.delete(key);
                    res = old;
                }
                runPendingPostApplyOnce();
                return res;
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    @Override
    public boolean putIfAbsent(byte[] key,
                               byte[] value) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            if (delegate.exists(key)) {
                return false;
            }
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, value, NO_TTL);
            try {
                if (delegate instanceof AtomicStringOps atomic) {
                    return atomic.putIfAbsent(key, value);
                }
                delegate.put(key, value);
                return true;
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    @Override
    public long ttlMillis(byte[] key) {
        return delegate instanceof AtomicStringOps atomic
                ? atomic.ttlMillis(key) : -1;
    }

    @Override
    public boolean persist(byte[] key) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            long ttl = remainingTtlForWal(key);
            if (ttl == NO_TTL) {
                return false;
            }
            byte[] value = delegate.get(key);
            if (value == null) {
                return false;
            }
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, value, NO_TTL);
            try {
                boolean res;
                if (delegate instanceof AtomicStringOps atomic) {
                    res = atomic.persist(key);
                } else {
                    delegate.put(key, value);
                    res = true;
                }
                runPendingPostApplyOnce();
                return res;
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    @Override
    public boolean expireAt(byte[] key,
                            long expireAtMillis) {
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] value = delegate.get(key);
            if (value == null) {
                return false;
            }
            long now = System.currentTimeMillis();
            long ttl = ExpirationMath.remainingMillis(expireAtMillis, now);
            if (ttl <= 0L) {
                // v6.5.1 P0-08 + v7.3.3 M2-P0-04：EXPIRE 0 / 过去或负时间戳 EXPIREAT 必须记为 WAL DELETE，防止崩溃或 PITR 重放复活
                long token = wal.appendSingleAndTrack(
                        shardId, WALEntry.Operation.DELETE, now, key, null, NO_TTL);
                try {
                    boolean res;
                    if (delegate instanceof AtomicStringOps atomic) {
                        res = atomic.expireAt(key, expireAtMillis);
                    } else {
                        res = delegate.delete(key);
                    }
                    runPendingPostApplyOnce();
                    return res;
                } finally {
                    wal.completeApply(shardId, token);
                }
            }
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, now, key, value, ttl);
            try {
                boolean res;
                if (delegate instanceof AtomicStringOps atomic) {
                    res = atomic.expireAt(key, expireAtMillis);
                } else {
                    delegate.put(key, value, ttl);
                    res = true;
                }
                runPendingPostApplyOnce();
                return res;
            } finally {
                wal.completeApply(shardId, token);
            }
        });
    }

    @Override
    public byte[] update(
            byte[] key, UnaryOperator<byte[]> transform) {
        if (transform == null) {
            throw new IllegalArgumentException(
                    "transform required");
        }
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] current = delegate.get(key);
            byte[] next = transform.apply(current);
            if (next == null) {
                long token = wal.appendSingleAndTrack(
                        shardId, WALEntry.Operation.DELETE, System.currentTimeMillis(), key, null, NO_TTL);
                try {
                    delegate.delete(key);
                    runPendingPostApplyOnce();
                } finally {
                    wal.completeApply(shardId, token);
                }
                return null;
            }
            long ttl = remainingTtlForWal(key);
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, next, ttl);
            try {
                applyPreservingTtl(key, next);
                runPendingPostApplyOnce();
            } finally {
                wal.completeApply(shardId, token);
            }
            return next;
        });
    }

    @Override
    public SetResult setConditional(byte[] key,
                                    byte[] value,
                                    long ttlMillis,
                                    SetCondition condition,
                                    boolean requireStringPrevious) {
        if (condition == null) {
            throw new IllegalArgumentException("condition required");
        }
        int shardId = wal.routeShard(key);
        return wal.withKeyLock(key, () -> {
            byte[] old = delegate.get(key);
            if (requireStringPrevious && old != null
                    && TypedValueCodec.typeOf(old) != ValueType.STRING) {
                throw new WrongValueTypeException();
            }
            if (condition == SetCondition.IF_ABSENT && old != null) {
                return new SetResult(false, old);
            }
            if (condition == SetCondition.IF_PRESENT && old == null) {
                return new SetResult(false, null);
            }
            long effectiveTtl = ttlMillis == KEEP_TTL ? remainingTtlForWal(key) : ttlMillis;
            if (effectiveTtl != NO_TTL && effectiveTtl <= 0L) {
                if (old != null) {
                    long token = wal.appendSingleAndTrack(
                            shardId, WALEntry.Operation.DELETE, System.currentTimeMillis(), key, null, NO_TTL);
                    try {
                        delegate.delete(key);
                        runPendingPostApplyOnce();
                    } finally {
                        wal.completeApply(shardId, token);
                    }
                } else {
                    runPendingPostApplyOnce();
                }
                return new SetResult(true, old);
            }
            long token = wal.appendSingleAndTrack(
                    shardId, WALEntry.Operation.PUT, System.currentTimeMillis(), key, value, effectiveTtl);
            try {
                if (delegate instanceof AtomicStringOps atomic) {
                    atomic.setConditional(key, value, ttlMillis, SetCondition.ALWAYS, false);
                } else {
                    delegate.put(key, value, effectiveTtl);
                }
                runPendingPostApplyOnce();
            } finally {
                wal.completeApply(shardId, token);
            }
            return new SetResult(true, old);
        });
    }

    @Override
    public boolean rename(byte[] oldKey, byte[] newKey) {
        if (Arrays.equals(oldKey, newKey)) {
            return delegate.exists(oldKey);
        }
        return wal.withDualKeyLock(oldKey, newKey, () -> {
            byte[] raw = delegate.get(oldKey);
            if (raw == null) {
                return false;
            }
            long ttl = remainingTtlForWal(oldKey);
            int dstShard = wal.routeShard(newKey);
            int srcShard = wal.routeShard(oldKey);
            long now = System.currentTimeMillis();
            long putToken = wal.appendSingleAndTrack(
                    dstShard, WALEntry.Operation.PUT, now, newKey, raw, ttl);
            long delToken = 0L;
            boolean delTracked = false;
            try {
                delToken = wal.appendSingleAndTrack(
                        srcShard, WALEntry.Operation.DELETE, now, oldKey, null, NO_TTL);
                delTracked = true;
                if (delegate instanceof AtomicStringOps atomic) {
                    atomic.rename(oldKey, newKey);
                } else {
                    delegate.put(newKey, raw, ttl);
                    delegate.delete(oldKey);
                }
                runPendingPostApplyOnce();
                return true;
            } finally {
                if (delTracked) {
                    wal.completeApply(srcShard, delToken);
                }
                wal.completeApply(dstShard, putToken);
            }
        });
    }

    @Override
    public long versionOf(byte[] key) {
        return delegate instanceof AtomicStringOps atomic
                ? atomic.versionOf(key) : 0;
    }

    @Override
    public long watchTokenOf(byte[] key) {
        return delegate.watchTokenOf(key);
    }

    @Override
    public long writeEpochOf(byte[] key) {
        return delegate.writeEpochOf(key);
    }

    private void applyPreservingTtl(byte[] key, byte[] value) {
        if (delegate instanceof AtomicStringOps atomic) {
            atomic.getAndSetPreservingTtl(key, value);
        } else {
            delegate.put(key, value,
                    remainingTtlForWal(key));
        }
    }

    private long remainingTtlForWal(byte[] key) {
        if (delegate instanceof AtomicStringOps atomic) {
            long ttl = atomic.ttlMillis(key);
            return ttl == -2 ? NO_TTL : ttl;
        }
        return NO_TTL;
    }
}
