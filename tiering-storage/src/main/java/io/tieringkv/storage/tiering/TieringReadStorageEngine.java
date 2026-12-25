package io.tieringkv.storage.tiering;

import io.tieringkv.storage.AbstractStorageDecorator;
import io.tieringkv.storage.ColdReadOptions;
import io.tieringkv.storage.ColdValueCopier;
import io.tieringkv.storage.ExpirationMath;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.ColdTombstoneReconciler;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import io.tieringkv.storage.wal.WALStorageEngine;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * 分层读路径装饰器（TD-086）：补齐"迁移后可读"。
 *
 * <p>背景：迁移只把数据写进冷层（`cold.put`），主读链从不查询冷层，
 * 导致超水位后 `GET` 返回 nil、`DBSIZE` 只统计热层——表现为"超配即丢数据"。
 *
 * <p>本装饰器置于读链最外层，提供：
 * <ul>
 *   <li>{@code get/exists}：热层未命中时回查冷层；</li>
 *   <li>{@code delete}：热层删除的同时给冷层写墓碑，避免旧值复活；</li>
 *   <li>{@code size}：热层存活数 + 冷层存活数（DBSIZE 语义修正）；</li>
 *   <li>{@code iterator}：两层归并去重，热层优先（SCAN / FLUSHDB 语义修正）。</li>
 * </ul>
 *
 * <p>写路径与原子写仍由下层装饰器负责；冷层回填（copy-up）见
 * {@code TieringAtomicCopyUp}（TD-086 S3）。
 */
public final class TieringReadStorageEngine extends AbstractStorageDecorator {

    private final ColdStorageEngine cold;
    private final WALStorageEngine walStorage;
    private final TieringStorageEngine tieringStorage;
    private final boolean coldZeroCopyEnabled;

    public TieringReadStorageEngine(StorageEngine delegate, ColdStorageEngine cold) {
        this(delegate, cold, ColdReadOptions.resolveColdZeroCopyEnabled());
    }

    public TieringReadStorageEngine(StorageEngine delegate, ColdStorageEngine cold, boolean coldZeroCopyEnabled) {
        super(delegate);
        if (cold == null) {
            throw new IllegalArgumentException("cold storage required");
        }
        this.cold = cold;
        this.walStorage = locateWalStorage(delegate);
        this.tieringStorage = locateTieringStorage(delegate);
        this.coldZeroCopyEnabled = coldZeroCopyEnabled;
        MemTable memTable = locateMemTable(delegate);
        if (memTable != null) {
            ColdTombstoneReconciler.installColdExpiryReconciler(
                    memTable, this.walStorage != null ? this.walStorage.walManager() : null, cold);
        }
    }

    private static MemTable locateMemTable(StorageEngine engine) {
        StorageEngine cursor = engine;
        while (cursor != null) {
            if (cursor instanceof MemTable mem) {
                return mem;
            }
            if (cursor instanceof WALStorageEngine wal) {
                cursor = wal.unwrapDelegate();
            } else if (cursor instanceof AbstractStorageDecorator decorator) {
                cursor = decorator.unwrapDelegate();
            } else {
                return null;
            }
        }
        return null;
    }

    public boolean isColdZeroCopyEnabled() {
        return coldZeroCopyEnabled;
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

    private static TieringStorageEngine locateTieringStorage(StorageEngine engine) {
        StorageEngine cursor = engine;
        while (cursor != null) {
            if (cursor instanceof TieringStorageEngine tiering) {
                return tiering;
            }
            if (cursor instanceof AbstractStorageDecorator decorator) {
                cursor = decorator.unwrapDelegate();
            } else {
                return null;
            }
        }
        return null;
    }

    /** 在获取 L3(keyLock) 之前执行背压等待，杜绝 CRITICAL 持锁死锁（v6.5.1 P0-11）。 */
    private void ensureWritableBeforeLock(byte[] key) {
        if (tieringStorage != null
                && (walStorage == null || !walStorage.walManager().isKeyLockHeldByCurrentThread(key))) {
            tieringStorage.ensureWritable();
        }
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
        // 带 TTL 覆盖写时若冷层存在旧版本，需在 WAL+热写成功后、wal.completeApply 前同步写冷层墓碑，
        // 既防热层过期后旧值复活，又守 ENOSPC Fail-Closed 与 WAL 低水位边界（ADR-0376 + ADR-0403 B1-P1-1）
        if (ttlMillis != NO_TTL) {
            if (walStorage != null) {
                ensureWritableBeforeLock(key);
                walStorage.walManager().withKeyLock(key, () -> {
                    Runnable coldDel = () -> {
                        if (cold.hasColdData() && cold.entry(key) != null) {
                            cold.delete(key);
                        }
                    };
                    walStorage.runWithPostApplyHook(coldDel, () -> {
                        if (owned) {
                            delegate.putOwned(key, value, ttlMillis);
                        } else {
                            delegate.put(key, value, ttlMillis);
                        }
                    });
                });
                return;
            }
            if (owned) {
                delegate.putOwned(key, value, ttlMillis);
            } else {
                delegate.put(key, value, ttlMillis);
            }
            if (cold.entry(key) != null) {
                cold.delete(key);
            }
            return;
        }
        if (owned) {
            delegate.putOwned(key, value, ttlMillis);
        } else {
            delegate.put(key, value, ttlMillis);
        }
    }

    @Override
    public long applyWriteBatch(int shardHint, java.util.List<io.tieringkv.storage.WriteOp> ops) {
        boolean needsColdSync = false;
        if (cold.hasColdData()) {
            for (int i = 0; i < ops.size(); i++) {
                io.tieringkv.storage.WriteOp op = ops.get(i);
                if (op.delete() || op.ttlMillis() != NO_TTL) {
                    needsColdSync = true;
                    break;
                }
            }
        }
        if (needsColdSync && walStorage != null) {
            // 当批量包含删除/TTL 且冷层非空时，逐条走 L3 -> L4 原子路径，消除跨层切面竞态
            long deletedMask = 0L;
            for (int i = 0; i < ops.size(); i++) {
                io.tieringkv.storage.WriteOp op = ops.get(i);
                if (op.delete()) {
                    if (delete(op.key()) && i < 64) {
                        deletedMask |= (1L << i);
                    }
                } else if (op.owned()) {
                    putOwned(op.key(), op.value(), op.ttlMillis());
                } else {
                    put(op.key(), op.value(), op.ttlMillis());
                }
            }
            return deletedMask;
        }
        long coldDeletedMask = 0L;
        for (int i = 0; i < ops.size(); i++) {
            io.tieringkv.storage.WriteOp op = ops.get(i);
            if (!op.delete() && op.ttlMillis() != NO_TTL && cold.entry(op.key()) != null) {
                cold.delete(op.key());
            }
        }
        long hotDeletedMask = delegate.applyWriteBatch(shardHint, ops);
        for (int i = 0; i < ops.size(); i++) {
            io.tieringkv.storage.WriteOp op = ops.get(i);
            if (op.delete() && cold.entry(op.key()) != null) {
                cold.delete(op.key());
                if (i < 64) {
                    coldDeletedMask |= (1L << i);
                }
            }
        }
        return hotDeletedMask | coldDeletedMask;
    }

    @Override
    public byte[] get(byte[] key) {
        byte[] value = delegate.get(key);
        if (value != null) {
            return value;
        }
        if (delegate.hasTombstone(key)) {
            return null;
        }
        return cold.get(key);
    }

    @Override
    public <R> R readColdDirectOrHot(byte[] key,
                                     java.util.function.Function<byte[], R> hotMapper,
                                     ColdValueCopier<R> coldCopier,
                                     R notFound) {
        byte[] value = delegate.get(key);
        if (value != null) {
            return hotMapper.apply(value);
        }
        if (delegate.hasTombstone(key)) {
            return notFound;
        }
        if (!coldZeroCopyEnabled) {
            byte[] coldValue = cold.get(key);
            return coldValue == null ? notFound : hotMapper.apply(coldValue);
        }
        return cold.readLiveValue(key, hotMapper, coldCopier, notFound);
    }

    @Override
    public Object tryReadCachedDirectOrHot(byte[] key,
                                           java.util.function.Function<byte[], ?> hotMapper,
                                           ColdValueCopier<?> coldCopier,
                                           Object notFound) {
        byte[] value = delegate.get(key);
        if (value != null) {
            return hotMapper.apply(value);
        }
        if (delegate.hasTombstone(key)) {
            return notFound;
        }
        if (!coldZeroCopyEnabled) {
            return ColdStorageEngine.NEEDS_ASYNC_IO;
        }
        return cold.tryReadCachedLiveValue(key, hotMapper, coldCopier, notFound);
    }

    @Override
    public boolean exists(byte[] key) {
        if (delegate.exists(key)) {
            return true;
        }
        if (delegate.hasTombstone(key)) {
            return false;
        }
        return cold.entry(key) != null;
    }

    @Override
    public boolean delete(byte[] key) {
        if (walStorage != null) {
            return walStorage.walManager().withKeyLock(key, () -> {
                if (!cold.hasColdData()) {
                    return delegate.delete(key);
                }
                boolean[] removedCold = new boolean[1];
                boolean removedHot = walStorage.deleteWithPostApplyHook(
                        () -> {
                            if (cold.entry(key) != null) {
                                cold.delete(key);
                                removedCold[0] = true;
                            }
                        },
                        () -> delegate.delete(key));
                return removedHot || removedCold[0];
            });
        }
        return deleteInternal(key);
    }

    private boolean deleteInternal(byte[] key) {
        boolean removedHot = delegate.delete(key);
        boolean removedCold = false;
        KeyValueEntry entry = cold.entry(key);
        if (entry != null) {
            cold.delete(key);
            removedCold = true;
        }
        return removedHot || removedCold;
    }

    @Override
    public void clear() {
        if (walStorage != null) {
            walStorage.clearWithColdHook(cold::clearToEpoch, delegate::clear);
        } else {
            delegate.clear();
            cold.clear();
        }
    }

    private static final long EXACT_SIZE_SCAN_THRESHOLD = 100_000L;

    @Override
    public long size() {
        long hotSize = delegate.size();
        if (!cold.hasColdData()) {
            return hotSize;
        }
        long approx = hotSize + cold.liveCount();
        if (approx > EXACT_SIZE_SCAN_THRESHOLD
                || cold.totalDiskBytes() > ColdStorageEngine.EXACT_LIVE_COUNT_MAX_DISK_BYTES) {
            return approx;
        }
        // v6.5.2 P1-05：中小规模热冷并存时按去重归并视图精确计数，消除同键覆盖双算与热层墓碑遮蔽冷键
        long count = 0L;
        try (StorageIterator it = iterator()) {
            while (it.hasNext()) {
                it.next();
                count++;
            }
        }
        return count;
    }

    @Override
    public StorageIterator iterator() {
        return new UnionStorageIterator(delegate.iterator(), cold.iterator(), delegate::hasTombstone);
    }

    // ---------- 原子写：冷层键单 L3 锁内直接计算并单 WAL 落盘（ADR-0403 B1-P1-7） ----------

    private <R> R withKeyLockIfWal(byte[] key, Supplier<R> action) {
        if (walStorage != null) {
            ensureWritableBeforeLock(key);
            return walStorage.walManager().withKeyLock(key, action);
        }
        return action.get();
    }

    private void putWithColdDelete(byte[] key, byte[] value, long ttl, long epochBefore) {
        if (walStorage != null) {
            walStorage.runWithPostApplyHook(
                    () -> {
                        if (cold.clearEpoch() == epochBefore) {
                            cold.delete(key);
                        }
                    },
                    () -> delegate.put(key, value, ttl));
        } else {
            delegate.put(key, value, ttl);
            if (cold.clearEpoch() == epochBefore) {
                cold.delete(key);
            }
        }
    }

    private void deleteWithColdDelete(byte[] key, long epochBefore) {
        if (walStorage != null) {
            walStorage.deleteWithPostApplyHook(
                    () -> {
                        if (cold.clearEpoch() == epochBefore) {
                            cold.delete(key);
                        }
                    },
                    () -> delegate.delete(key));
        } else {
            delegate.delete(key);
            if (cold.clearEpoch() == epochBefore) {
                cold.delete(key);
            }
        }
    }

    private <R> R runHotAtomicWithColdDelete(byte[] key, Supplier<R> action) {
        if (!cold.hasColdData()) {
            return action.get();
        }
        Runnable coldDel = () -> {
            if (cold.hasColdData() && cold.entry(key) != null) {
                cold.delete(key);
            }
        };
        if (walStorage != null) {
            return walStorage.runWithPostApplyHook(coldDel, action);
        }
        R res = action.get();
        coldDel.run();
        return res;
    }

    private static long remainingTtl(KeyValueEntry entry) {
        if (entry.expireTimestamp() < 0) {
            return NO_TTL;
        }
        long remaining = entry.expireTimestamp() - System.currentTimeMillis();
        return remaining > 0 ? remaining : 1;
    }

    @Override
    public long increment(byte[] key, long delta) {
        return withKeyLockIfWal(key, () -> {
            if (delegate.get(key) != null) {
                return runHotAtomicWithColdDelete(key, () -> atomic().increment(key, delta));
            }
            if (delegate.hasTombstone(key)) {
                return atomic().increment(key, delta);
            }
            long epochBefore = cold.clearEpoch();
            KeyValueEntry entry = cold.entry(key);
            if (entry == null || cold.clearEpoch() != epochBefore) {
                return atomic().increment(key, delta);
            }
            long base = Long.parseLong(new String(entry.value(), StandardCharsets.UTF_8));
            long next = Math.addExact(base, delta);
            byte[] nextBytes = Long.toString(next).getBytes(StandardCharsets.UTF_8);
            putWithColdDelete(key, nextBytes, remainingTtl(entry), epochBefore);
            return next;
        });
    }

    @Override
    public int append(byte[] key, byte[] value) {
        if (value == null) {
            throw new IllegalArgumentException("null value");
        }
        return withKeyLockIfWal(key, () -> {
            if (delegate.get(key) != null) {
                return runHotAtomicWithColdDelete(key, () -> atomic().append(key, value));
            }
            if (delegate.hasTombstone(key)) {
                return atomic().append(key, value);
            }
            long epochBefore = cold.clearEpoch();
            KeyValueEntry entry = cold.entry(key);
            if (entry == null || cold.clearEpoch() != epochBefore) {
                return atomic().append(key, value);
            }
            byte[] base = entry.value();
            byte[] merged = Arrays.copyOf(base, base.length + value.length);
            System.arraycopy(value, 0, merged, base.length, value.length);
            putWithColdDelete(key, merged, remainingTtl(entry), epochBefore);
            return merged.length;
        });
    }

    @Override
    public byte[] getSet(byte[] key, byte[] value) {
        return withKeyLockIfWal(key, () -> {
            if (delegate.get(key) != null) {
                return runHotAtomicWithColdDelete(key, () -> atomic().getSet(key, value));
            }
            if (delegate.hasTombstone(key)) {
                return atomic().getSet(key, value);
            }
            long epochBefore = cold.clearEpoch();
            KeyValueEntry entry = cold.entry(key);
            if (entry == null || cold.clearEpoch() != epochBefore) {
                return atomic().getSet(key, value);
            }
            putWithColdDelete(key, value, NO_TTL, epochBefore);
            return entry.value();
        });
    }

    @Override
    public byte[] getAndSetPreservingTtl(byte[] key, byte[] value) {
        return withKeyLockIfWal(key, () -> {
            if (delegate.get(key) != null) {
                return runHotAtomicWithColdDelete(key, () -> atomic().getAndSetPreservingTtl(key, value));
            }
            if (delegate.hasTombstone(key)) {
                return atomic().getAndSetPreservingTtl(key, value);
            }
            long epochBefore = cold.clearEpoch();
            KeyValueEntry entry = cold.entry(key);
            if (entry == null || cold.clearEpoch() != epochBefore) {
                return atomic().getAndSetPreservingTtl(key, value);
            }
            putWithColdDelete(key, value, remainingTtl(entry), epochBefore);
            return entry.value();
        });
    }

    @Override
    public byte[] getDelete(byte[] key) {
        return withKeyLockIfWal(key, () -> getDeleteInternal(key));
    }

    private byte[] getDeleteInternal(byte[] key) {
        if (delegate.get(key) != null) {
            return runHotAtomicWithColdDelete(key, () -> atomic().getDelete(key));
        }
        if (delegate.hasTombstone(key)) {
            return null;
        }
        long epochBefore = cold.clearEpoch();
        KeyValueEntry coldEntry = cold.entry(key);
        if (coldEntry == null || cold.clearEpoch() != epochBefore) {
            return null;
        }
        // v6.5.1 P0-07 + ADR-0403 B1-P1-1：仅在冷层的键被 GETDEL 时须在 WAL 低水位令牌内同步写冷层墓碑
        deleteWithColdDelete(key, epochBefore);
        return coldEntry.value();
    }

    @Override
    public boolean putIfAbsent(byte[] key, byte[] value) {
        return withKeyLockIfWal(key, () -> {
            if (delegate.exists(key)) {
                return false;
            }
            // SETNX 语义：冷层已存在即视为存在，不得覆盖（在 L3 锁内保证与并发删/降级线性一致）
            if (!delegate.hasTombstone(key) && cold.entry(key) != null) {
                return false;
            }
            return atomic().putIfAbsent(key, value);
        });
    }

    @Override
    public byte[] update(byte[] key, UnaryOperator<byte[]> transform) {
        if (transform == null) {
            throw new IllegalArgumentException("transform required");
        }
        return withKeyLockIfWal(key, () -> {
            if (delegate.get(key) != null) {
                return runHotAtomicWithColdDelete(key, () -> atomic().update(key, transform));
            }
            if (delegate.hasTombstone(key)) {
                return atomic().update(key, transform);
            }
            long epochBefore = cold.clearEpoch();
            KeyValueEntry entry = cold.entry(key);
            if (entry == null || cold.clearEpoch() != epochBefore) {
                return atomic().update(key, transform);
            }
            byte[] next = transform.apply(entry.value());
            if (next == null) {
                deleteWithColdDelete(key, epochBefore);
                return null;
            }
            putWithColdDelete(key, next, remainingTtl(entry), epochBefore);
            return next;
        });
    }

    @Override
    public long ttlMillis(byte[] key) {
        long ttl = atomic().ttlMillis(key);
        if (ttl != -2 || delegate.hasTombstone(key)) {
            return ttl;
        }
        KeyValueEntry entry = cold.entry(key);
        if (entry == null) {
            return -2;
        }
        return entry.expireTimestamp() < 0 ? -1 : remainingTtl(entry);
    }

    @Override
    public boolean persist(byte[] key) {
        return withKeyLockIfWal(key, () -> {
            if (delegate.get(key) != null) {
                return runHotAtomicWithColdDelete(key, () -> atomic().persist(key));
            }
            if (delegate.hasTombstone(key)) {
                return false;
            }
            long epochBefore = cold.clearEpoch();
            KeyValueEntry entry = cold.entry(key);
            if (entry == null || cold.clearEpoch() != epochBefore || entry.expireTimestamp() < 0) {
                return false;
            }
            putWithColdDelete(key, entry.value(), NO_TTL, epochBefore);
            return true;
        });
    }

    @Override
    public boolean expireAt(byte[] key, long expireAtMillis) {
        return withKeyLockIfWal(key, () -> expireAtInternal(key, expireAtMillis));
    }

    private boolean expireAtInternal(byte[] key, long expireAtMillis) {
        if (delegate.get(key) != null) {
            return runHotAtomicWithColdDelete(key, () -> atomic().expireAt(key, expireAtMillis));
        }
        if (delegate.hasTombstone(key)) {
            return false;
        }
        long epochBefore = cold.clearEpoch();
        KeyValueEntry entry = cold.entry(key);
        if (entry == null || cold.clearEpoch() != epochBefore) {
            return false;
        }
        long ttl = ExpirationMath.remainingMillis(expireAtMillis, System.currentTimeMillis());
        if (ttl <= 0L) {
            // v6.5.1 P0-07 + ADR-0403 B1-P1-1 + v7.3.3 M2-P0-04：仅冷键 EXPIRE<=0 或过去/负时间戳须在 WAL 在途令牌内同步写冷层墓碑
            deleteWithColdDelete(key, epochBefore);
            return true;
        }
        putWithColdDelete(key, entry.value(), ttl, epochBefore);
        return true;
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
        return withKeyLockIfWal(key, () -> {
            byte[] hotVal = delegate.get(key);
            if (hotVal != null) {
                if (walStorage != null) {
                    return runHotAtomicWithColdDelete(key,
                            () -> atomic().setConditional(key, value, ttlMillis, condition, requireStringPrevious));
                }
                SetResult res = atomic().setConditional(key, value, ttlMillis, condition, requireStringPrevious);
                if (res.applied() && cold.hasColdData() && cold.entry(key) != null) {
                    cold.delete(key);
                }
                return res;
            }
            if (delegate.hasTombstone(key)) {
                return atomic().setConditional(key, value, ttlMillis, condition, requireStringPrevious);
            }
            long epochBefore = cold.clearEpoch();
            KeyValueEntry coldEntry = cold.entry(key);
            if (coldEntry == null || cold.clearEpoch() != epochBefore) {
                return atomic().setConditional(key, value, ttlMillis, condition, requireStringPrevious);
            }
            byte[] coldVal = coldEntry.value();
            if (requireStringPrevious && TypedValueCodec.typeOf(coldVal) != ValueType.STRING) {
                throw new WrongValueTypeException();
            }
            if (condition == SetCondition.IF_ABSENT) {
                return new SetResult(false, coldVal);
            }
            long effectiveTtl = ttlMillis == KEEP_TTL ? remainingTtl(coldEntry) : ttlMillis;
            if (effectiveTtl != NO_TTL && effectiveTtl <= 0L) {
                deleteWithColdDelete(key, epochBefore);
                return new SetResult(true, coldVal);
            }
            putWithColdDelete(key, value, effectiveTtl, epochBefore);
            return new SetResult(true, coldVal);
        });
    }

    @Override
    public boolean rename(byte[] oldKey, byte[] newKey) {
        if (Arrays.equals(oldKey, newKey)) {
            return exists(oldKey);
        }
        if (walStorage != null) {
            if (tieringStorage != null
                    && !walStorage.walManager().isKeyLockHeldByCurrentThread(oldKey)
                    && !walStorage.walManager().isKeyLockHeldByCurrentThread(newKey)) {
                tieringStorage.ensureWritable();
            }
            return walStorage.walManager().withDualKeyLock(oldKey, newKey,
                    () -> renameLocked(oldKey, newKey));
        }
        return renameLocked(oldKey, newKey);
    }

    private boolean renameLocked(byte[] oldKey, byte[] newKey) {
        if (delegate.get(oldKey) != null) {
            if (!cold.hasColdData()) {
                return atomic().rename(oldKey, newKey);
            }
            Runnable coldCleanup = () -> {
                if (cold.hasColdData()) {
                    if (cold.entry(oldKey) != null) {
                        cold.delete(oldKey);
                    }
                    if (cold.entry(newKey) != null) {
                        cold.delete(newKey);
                    }
                }
            };
            if (walStorage != null) {
                return walStorage.runWithPostApplyHook(coldCleanup, () -> atomic().rename(oldKey, newKey));
            }
            boolean ok = atomic().rename(oldKey, newKey);
            if (ok) {
                coldCleanup.run();
            }
            return ok;
        }
        if (delegate.hasTombstone(oldKey)) {
            return false;
        }
        long epochBefore = cold.clearEpoch();
        KeyValueEntry coldEntry = cold.entry(oldKey);
        if (coldEntry == null || cold.clearEpoch() != epochBefore) {
            return false;
        }
        long ttl = remainingTtl(coldEntry);
        putWithColdDelete(newKey, coldEntry.value(), ttl, epochBefore);
        deleteWithColdDelete(oldKey, epochBefore);
        return true;
    }
}
