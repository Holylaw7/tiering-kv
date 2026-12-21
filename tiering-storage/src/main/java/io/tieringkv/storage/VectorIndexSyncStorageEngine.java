package io.tieringkv.storage;

import io.tieringkv.storage.tiering.TieringStorageEngine;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

/**
 * 向量索引同步装饰器（ADR-0320 M2 增强 + ADR-0376 L3 原子同步）：在存储层统一维护 VECTOR
 * 类型化值 → M1 VectorIndexStore 的索引生命周期。
 *
 * <p>put 写入 VECTOR 值 → 同步索引；delete 删除 VECTOR 值 → 同步移除；
 * 非 VECTOR 值不触碰索引。批量路径经 put/delete 委托自动同步；
 * 原子写（GETSET/GETDEL/SETNX/UPDATE）同样维护索引（ADR-0351）。
 * 底层存在 WALStorageEngine 时，凡涉及向量写/删/清空均纳入 L3(keyLock) 或全局清空屏障，
 * 保证与真一致快照切面的原子对齐。
 */
public final class VectorIndexSyncStorageEngine extends AbstractStorageDecorator {

    public static final String COLD_VECTOR_MARKER_FILENAME = ".has-vectors";

    private static final Logger log = LoggerFactory.getLogger(VectorIndexSyncStorageEngine.class);
    private static final byte[] EMPTY_MARKER_BYTES = new byte[0];

    private final VectorIndexStore vectorStore;
    private final VectorWriteMetrics metrics;
    private final WALStorageEngine walStorage;
    private final TieringStorageEngine tieringStorage;
    private final Path coldVectorMarker;
    private final AtomicBoolean vectorMarkerPersisted = new AtomicBoolean();

    public VectorIndexSyncStorageEngine(StorageEngine delegate,
                                        VectorIndexStore vectorStore) {
        this(delegate, vectorStore, null, null);
    }

    /** 可观测性收口（ADR-0344）：可选向量指标注册表（additive）。 */
    public VectorIndexSyncStorageEngine(StorageEngine delegate,
                                        VectorIndexStore vectorStore,
                                        VectorWriteMetrics metrics) {
        this(delegate, vectorStore, metrics, null);
    }

    /** Stage 3 / ADR-0405：支持持久化冷层向量存在标记，零向量实例冷启动跳过全冷盘扫描。 */
    public VectorIndexSyncStorageEngine(StorageEngine delegate,
                                        VectorIndexStore vectorStore,
                                        VectorWriteMetrics metrics,
                                        Path coldVectorMarker) {
        super(delegate);
        if (vectorStore == null) {
            throw new IllegalArgumentException(
                    "vectorStore required");
        }
        this.vectorStore = vectorStore;
        this.metrics = metrics;
        this.walStorage = locateWalStorage(delegate);
        this.tieringStorage = locateTieringStorage(delegate);
        this.coldVectorMarker = coldVectorMarker;
    }

    public static Path coldVectorMarkerPath(Path coldDirectory) {
        return coldDirectory == null ? null : coldDirectory.resolve(COLD_VECTOR_MARKER_FILENAME);
    }

    public static boolean hasColdVectorMarker(Path markerPath) {
        return markerPath != null && Files.exists(markerPath);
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
    public void put(byte[] key, byte[] value) {
        if (walStorage != null && (vectorStore.size() > 0 || isVector(value))) {
            ensureWritableBeforeLock(key);
            walStorage.walManager().withKeyLock(key, () -> {
                byte[] old = vectorStore.size() > 0 ? delegate.get(key) : null;
                delegate.put(key, value);
                syncValueChange(key, old, value);
            });
            return;
        }
        byte[] old = vectorStore.size() > 0 ? delegate.get(key) : null;
        delegate.put(key, value);
        syncValueChange(key, old, value);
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
        if (walStorage != null && (vectorStore.size() > 0 || isVector(value))) {
            ensureWritableBeforeLock(key);
            walStorage.walManager().withKeyLock(key, () -> {
                byte[] old = vectorStore.size() > 0 ? delegate.get(key) : null;
                if (owned) {
                    delegate.putOwned(key, value, ttlMillis);
                } else {
                    delegate.put(key, value, ttlMillis);
                }
                syncValueChange(key, old, value);
            });
            return;
        }
        byte[] old = vectorStore.size() > 0 ? delegate.get(key) : null;
        if (owned) {
            delegate.putOwned(key, value, ttlMillis);
        } else {
            delegate.put(key, value, ttlMillis);
        }
        syncValueChange(key, old, value);
    }

    @Override
    public long applyWriteBatch(int shardHint, java.util.List<WriteOp> ops) {
        if (vectorStore.size() == 0) {
            boolean hasVector = false;
            for (int i = 0; i < ops.size(); i++) {
                WriteOp op = ops.get(i);
                if (!op.delete() && isVector(op.value())) {
                    hasVector = true;
                    break;
                }
            }
            if (!hasVector) {
                return delegate.applyWriteBatch(shardHint, ops);
            }
        }
        long deletedMask = 0L;
        for (int i = 0; i < ops.size(); i++) {
            WriteOp op = ops.get(i);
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

    @Override
    public void clear() {
        if (walStorage != null) {
            walStorage.walManager().runUnderClearBarrier(this::clearInternal);
            return;
        }
        clearInternal();
    }

    private void clearInternal() {
        if (vectorStore.size() == 0) {
            delegate.clear();
            return;
        }
        java.util.List<String> vectorKeys = new java.util.ArrayList<>();
        try (StorageIterator iterator = delegate.iterator()) {
            while (iterator.hasNext()) {
                io.tieringkv.storage.memory.KeyValueEntry entry = iterator.next();
                if (isVector(entry.value())) {
                    vectorKeys.add(new String(entry.key(), StandardCharsets.UTF_8));
                }
            }
        }
        delegate.clear();
        for (String vectorKey : vectorKeys) {
            vectorStore.delete(vectorKey);
        }
    }

    @Override
    public byte[] get(byte[] key) {
        return delegate.get(key);
    }

    @Override
    public boolean delete(byte[] key) {
        if (walStorage != null && vectorStore.size() > 0) {
            return walStorage.walManager().withKeyLock(key, () -> deleteInternal(key));
        }
        return deleteInternal(key);
    }

    private boolean deleteInternal(byte[] key) {
        byte[] value = vectorStore.size() > 0 ? delegate.get(key) : null;
        boolean removed = delegate.delete(key);
        if (removed && value != null
                && TypedValueCodec.typeOf(value) == ValueType.VECTOR) {
            vectorStore.delete(new String(key,
                    StandardCharsets.UTF_8));
            if (metrics != null) {
                metrics.recordVectorDelete();
            }
        }
        return removed;
    }

    @Override
    public byte[] getSet(byte[] key, byte[] value) {
        if (walStorage != null && (vectorStore.size() > 0 || isVector(value))) {
            ensureWritableBeforeLock(key);
            return walStorage.walManager().withKeyLock(key, () -> {
                byte[] old = atomic().getSet(key, value);
                syncValueChange(key, old, value);
                return old;
            });
        }
        byte[] old = atomic().getSet(key, value);
        syncValueChange(key, old, value);
        return old;
    }

    @Override
    public byte[] getAndSetPreservingTtl(byte[] key, byte[] value) {
        if (walStorage != null && (vectorStore.size() > 0 || isVector(value))) {
            ensureWritableBeforeLock(key);
            return walStorage.walManager().withKeyLock(key, () -> {
                byte[] old = atomic().getAndSetPreservingTtl(key, value);
                syncValueChange(key, old, value);
                return old;
            });
        }
        byte[] old = atomic().getAndSetPreservingTtl(key, value);
        syncValueChange(key, old, value);
        return old;
    }

    @Override
    public byte[] getDelete(byte[] key) {
        if (walStorage != null && vectorStore.size() > 0) {
            ensureWritableBeforeLock(key);
            return walStorage.walManager().withKeyLock(key, () -> getDeleteInternal(key));
        }
        return getDeleteInternal(key);
    }

    private byte[] getDeleteInternal(byte[] key) {
        byte[] old = atomic().getDelete(key);
        if (isVector(old)) {
            vectorStore.delete(new String(key, StandardCharsets.UTF_8));
            if (metrics != null) {
                metrics.recordVectorDelete();
            }
        }
        return old;
    }

    @Override
    public boolean putIfAbsent(byte[] key, byte[] value) {
        if (walStorage != null && isVector(value)) {
            ensureWritableBeforeLock(key);
            return walStorage.walManager().withKeyLock(key, () -> {
                boolean wrote = atomic().putIfAbsent(key, value);
                if (wrote) {
                    indexIfVector(key, value);
                }
                return wrote;
            });
        }
        boolean wrote = atomic().putIfAbsent(key, value);
        if (wrote) {
            indexIfVector(key, value);
        }
        return wrote;
    }

    @Override
    public byte[] update(byte[] key, UnaryOperator<byte[]> transform) {
        if (walStorage != null && vectorStore.size() > 0) {
            ensureWritableBeforeLock(key);
            return walStorage.walManager().withKeyLock(key, () -> {
                byte[] old = delegate.get(key);
                byte[] updated = atomic().update(key, transform);
                syncValueChange(key, old, updated);
                return updated;
            });
        }
        byte[] old = delegate.get(key);
        byte[] updated = atomic().update(key, transform);
        syncValueChange(key, old, updated);
        return updated;
    }

    @Override
    public SetResult setConditional(byte[] key,
                                    byte[] value,
                                    long ttlMillis,
                                    SetCondition condition,
                                    boolean requireStringPrevious) {
        boolean expiresImmediately = ttlMillis != NO_TTL && ttlMillis != KEEP_TTL && ttlMillis <= 0L;
        byte[] effectiveNew = expiresImmediately ? null : value;
        if (walStorage != null && (vectorStore.size() > 0 || isVector(effectiveNew))) {
            ensureWritableBeforeLock(key);
            return walStorage.walManager().withKeyLock(key, () -> {
                SetResult res = atomic().setConditional(key, value, ttlMillis, condition, requireStringPrevious);
                if (res.applied()) {
                    syncValueChange(key, res.previousValue(), effectiveNew);
                }
                return res;
            });
        }
        SetResult res = atomic().setConditional(key, value, ttlMillis, condition, requireStringPrevious);
        if (res.applied()) {
            syncValueChange(key, res.previousValue(), effectiveNew);
        }
        return res;
    }

    @Override
    public boolean rename(byte[] oldKey, byte[] newKey) {
        if (walStorage != null && vectorStore.size() > 0) {
            if (tieringStorage != null
                    && !walStorage.walManager().isKeyLockHeldByCurrentThread(oldKey)
                    && !walStorage.walManager().isKeyLockHeldByCurrentThread(newKey)) {
                tieringStorage.ensureWritable();
            }
            return walStorage.walManager().withDualKeyLock(oldKey, newKey, () -> renameInternal(oldKey, newKey));
        }
        return renameInternal(oldKey, newKey);
    }

    private boolean renameInternal(byte[] oldKey, byte[] newKey) {
        byte[] oldSrc = vectorStore.size() > 0 ? delegate.get(oldKey) : null;
        byte[] oldDst = vectorStore.size() > 0 ? delegate.get(newKey) : null;
        boolean renamed = atomic().rename(oldKey, newKey);
        if (renamed && vectorStore.size() > 0) {
            syncValueChange(oldKey, oldSrc, null);
            syncValueChange(newKey, oldDst, oldSrc);
        }
        return renamed;
    }

    private void indexIfVector(byte[] key, byte[] value) {
        if (isVector(value)) {
            float[] decoded;
            try {
                decoded = MultiModelCodec.decodeVector(value);
            } catch (IllegalArgumentException e) {
                log.warn("Skipping invalid VECTOR payload during index sync: key={} reason={}",
                        new String(key, StandardCharsets.UTF_8), e.getMessage());
                return;
            }
            vectorStore.put(new Embedding(
                    new String(key, StandardCharsets.UTF_8),
                    decoded));
            persistColdVectorMarkerIfNeeded();
            if (metrics != null) {
                metrics.recordVectorWrite();
            }
        }
    }

    private void persistColdVectorMarkerIfNeeded() {
        Path marker = this.coldVectorMarker;
        if (marker == null || !vectorMarkerPersisted.compareAndSet(false, true)) {
            return;
        }
        try {
            Path parent = marker.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if (!Files.exists(marker)) {
                Files.write(marker, EMPTY_MARKER_BYTES);
            }
        } catch (IOException ex) {
            vectorMarkerPersisted.set(false);
            log.warn("Failed to persist cold vector marker {}: {}", marker, ex.getMessage());
        }
    }

    /** 值变更后的索引同步：旧向量移除、新向量写入。 */
    private void syncValueChange(byte[] key, byte[] oldValue,
                                 byte[] newValue) {
        if (isVector(oldValue)) {
            vectorStore.delete(new String(key, StandardCharsets.UTF_8));
            if (metrics != null) {
                metrics.recordVectorDelete();
            }
        }
        if (isVector(newValue)) {
            indexIfVector(key, newValue);
        }
    }

    /**
     * 启动恢复后增量补全向量索引：将底层已恢复（WAL/冷存）但尚未落入向量 checkpoint 的
     * VECTOR 类型化键重新灌入 {@link VectorIndexStore}。
     */
    public int rehydrateFromStorage() {
        return rehydrateFrom(delegate);
    }

    /**
     * Stage 3 / ADR-0405 热层快扫回填：仅遍历内存热层（如 WAL 恢复出的 MemTable），
     * 避免零向量实例冷启动全盘扫描数百 MiB~数 GiB 冷 SSTable。
     */
    public int rehydrateFromHotOnly(StorageEngine hotEngine) {
        if (hotEngine == null) {
            return 0;
        }
        return rehydrateFrom(hotEngine);
    }

    private int rehydrateFrom(StorageEngine source) {
        int count = 0;
        try (StorageIterator iterator = source.iterator()) {
            while (iterator.hasNext()) {
                io.tieringkv.storage.memory.KeyValueEntry entry = iterator.next();
                if (isVector(entry.value())) {
                    try {
                        vectorStore.put(new Embedding(
                                new String(entry.key(), StandardCharsets.UTF_8),
                                MultiModelCodec.decodeVector(entry.value())));
                        persistColdVectorMarkerIfNeeded();
                        count++;
                    } catch (IllegalArgumentException e) {
                        log.warn("Skipping invalid VECTOR payload during rehydrate: key={} reason={}",
                                new String(entry.key(), StandardCharsets.UTF_8), e.getMessage());
                    }
                }
            }
        }
        return count;
    }

    private static boolean isVector(byte[] value) {
        return value != null
                && TypedValueCodec.typeOf(value) == ValueType.VECTOR;
    }
}
