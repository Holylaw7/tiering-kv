package io.tieringkv.storage.memory;

import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.ExpirationMath;
import io.tieringkv.storage.types.ByteArrayKey;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.nio.charset.StandardCharsets;
import java.util.ServiceLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.UnaryOperator;

/**
 * 内存热层：64 段 SkipList + 分段读写锁（ADR-0007 / ADR-0008）。
 *
 * <p>写入单写者每段；读取读锁 + 惰性过期检查；DELETE 使用 tombstone；
 * TTL 采用惰性 + 主动混合（ADR-0009）；内存压力回调在锁外触发。
 */
public final class MemTable implements StorageEngine, AtomicStringOps, AutoCloseable {

    public static final int SEGMENT_COUNT = 256;
    private static final long DEFAULT_TTL_INTERVAL_MILLIS = 1000;
    private static volatile KeyspaceExpiryHook expiryHook =
            ServiceLoader.load(KeyspaceExpiryHook.class).findFirst().orElse(key -> {});

    public static void registerExpiryHook(KeyspaceExpiryHook hook) {
        expiryHook = hook == null ? key -> {} : hook;
    }

    /**
     * 冷层存在时 TTL 主动/立即到期对账器（ADR-0403 B1-P0-3）：
     * <ul>
     *   <li>{@link #hasColdData()} 为零 I/O 无锁检查，仅在冷层非空时于段锁内写入版本号墓碑；</li>
     *   <li>{@link #onExpired(byte[], long)} 严格在释放 {@code segment.lock} 后触发，绝不在段锁内执行磁盘 I/O。</li>
     * </ul>
     */
    public interface ColdExpiryReconciler {
        boolean hasColdData();

        void onExpired(byte[] key, long tombstoneVersion);
    }

    private final Segment[] segments = new Segment[SEGMENT_COUNT];
    private final MemoryManager memoryManager;
    private final Version version = new Version();
    private final TimeSource timeSource;
    private final AtomicLong liveSize = new AtomicLong();
    private final AtomicLong clearEpoch = new AtomicLong();
    private final TTLManager ttlManager;
    private final ScheduledExecutorService scheduler;
    private final AtomicReference<SnapshotSession> activeSnapshot = new AtomicReference<>();
    private volatile ColdExpiryReconciler coldExpiryReconciler;
    private volatile long lfuDecayIntervalMillis = 60_000L;

    public void setColdExpiryReconciler(ColdExpiryReconciler reconciler) {
        this.coldExpiryReconciler = reconciler;
    }

    private MemTable(MemoryManager memoryManager, TimeSource timeSource, boolean startTtlScheduler) {
        this.memoryManager = memoryManager;
        this.timeSource = timeSource;
        for (int i = 0; i < SEGMENT_COUNT; i++) {
            segments[i] = new Segment();
        }
        if (startTtlScheduler) {
            scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "ttl-expirer");
                thread.setDaemon(true);
                return thread;
            });
        } else {
            scheduler = null;
        }
        ttlManager = new TTLManager(this, scheduler, DEFAULT_TTL_INTERVAL_MILLIS);
        ttlManager.start();
    }

    /** 生产默认：真实时钟 + 后台 TTL 清扫线程。 */
    public static MemTable create() {
        return new MemTable(new MemoryManager(Long.MAX_VALUE), System::currentTimeMillis, true);
    }

    public static MemTable create(MemoryManager memoryManager) {
        return new MemTable(memoryManager, System::currentTimeMillis, true);
    }

    /** 测试用：可注入时钟、无后台线程，通过 {@link #activeExpire()} 手动清扫。 */
    public static MemTable createForTest(TimeSource timeSource, MemoryManager memoryManager) {
        return new MemTable(memoryManager, timeSource, false);
    }

    @Override
    public void put(byte[] key, byte[] value) {
        put(key, value, NO_TTL);
    }

    @Override
    public void put(byte[] key, byte[] value, long ttlMillis) {
        putInternal(key, value, ttlMillis, false);
    }

    /**
     * 所有权转移写入（B2 + ADR-0396 Wave 10C）：调用方保证不再修改 key/value 数组时跳过二次 clone。
     */
    @Override
    public void putOwned(byte[] key, byte[] value, long ttlMillis) {
        putInternal(key, value, ttlMillis, true);
    }

    private void putInternal(byte[] key, byte[] value, long ttlMillis, boolean owned) {
        if (ttlMillis != NO_TTL && ttlMillis <= 0) {
            // Redis 语义：SET ... EX 0 立即过期（等价于删除）
            expireImmediately(key);
            return;
        }
        long now = timeSource.nowMillis();
        long versionId = version.next();
        long decayMs = this.lfuDecayIntervalMillis;
        KeyValueEntry entry;
        if (owned) {
            entry = KeyValueEntry.liveOwned(key, value, now, ttlMillis, versionId, decayMs);
        } else {
            entry = KeyValueEntry.live(key, value, now, ttlMillis, versionId);
            entry.initLfuSlot(now, decayMs);
        }
        int segmentIndex = segmentIndex(key);
        Segment segment = segments[segmentIndex];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry old = segment.list.putAndGetOld(entry);
            recordPreImageLocked(old);
            if (old != null) {
                removeMemory(segment, old.size());
                if (old.isLive(now)) {
                    liveSize.decrementAndGet();
                }
            }
            addMemory(segment, entry.size());
            liveSize.incrementAndGet();
            if (entry.expireTimestamp() >= 0) {
                ttlManager.schedule(entry.expireTimestamp(), versionId, segmentIndex, key);
            } else if (old != null && old.expireTimestamp() >= 0) {
                ttlManager.cancel(segmentIndex, key);
            }
            segment.bumpWriteEpoch();
        } finally {
            segment.lock.writeLock().unlock();
        }
        notifyMemoryPressureIfNeeded();
    }

    /** 批量应用（ADR-0048）：先全量校验，再按段分组、单段单锁顺序应用。 */
    @Override
    public int applyBatch(BatchWriteRequest request) {
        long now = timeSource.nowMillis();
        for (Mutation mutation : request.mutations()) {
            if (mutation.key() == null || mutation.key().length == 0) {
                throw new IllegalArgumentException("empty key in batch");
            }
            if (mutation.type() == Mutation.Type.PUT && mutation.value() == null) {
                throw new IllegalArgumentException("null value in batch");
            }
        }
        // 版本号按请求顺序预分配（ADR-0048：version ordering）
        long[] versions = new long[request.mutations().size()];
        for (int i = 0; i < versions.length; i++) {
            versions[i] = version.next();
        }
        Map<Integer, List<VersionedMutation>> bySegment = new HashMap<>();
        for (int i = 0; i < request.mutations().size(); i++) {
            Mutation mutation = request.mutations().get(i);
            bySegment.computeIfAbsent(segmentIndex(mutation.key()),
                    ignored -> new ArrayList<>())
                    .add(new VersionedMutation(mutation, versions[i]));
        }
        int applied = 0;
        for (Map.Entry<Integer, List<VersionedMutation>> group : bySegment.entrySet()) {
            Segment segment = segments[group.getKey()];
            segment.lock.writeLock().lock();
            try {
                for (VersionedMutation vm : group.getValue()) {
                    Mutation mutation = vm.mutation();
                    if (mutation.type() == Mutation.Type.PUT) {
                        if (mutation.ttlMillis() != NO_TTL && mutation.ttlMillis() <= 0) {
                            applyDeleteLocked(segment, mutation.key(), now, vm.version());
                        } else {
                            long versionId = vm.version();
                            KeyValueEntry entry = KeyValueEntry.live(
                                    mutation.key(), mutation.value(), now,
                                    mutation.ttlMillis(), versionId);
                            KeyValueEntry old = segment.list.putAndGetOld(entry);
                            recordPreImageLocked(old);
                            if (old != null) {
                                removeMemory(segment, old.size());
                                if (old.isLive(now)) {
                                    liveSize.decrementAndGet();
                                }
                            }
                            addMemory(segment, entry.size());
                            liveSize.incrementAndGet();
                            if (entry.expireTimestamp() >= 0) {
                                ttlManager.schedule(entry.expireTimestamp(), versionId,
                                        group.getKey(), mutation.key());
                            } else if (old != null && old.expireTimestamp() >= 0) {
                                ttlManager.cancel(group.getKey(), mutation.key());
                            }
                        }
                    } else {
                        applyDeleteLocked(segment, mutation.key(), now, vm.version());
                    }
                    applied++;
                }
                segment.bumpWriteEpoch();
            } finally {
                segment.lock.writeLock().unlock();
            }
        }
        notifyMemoryPressureIfNeeded();
        return applied;
    }

    /**
     * 零拷贝批量应用（ADR-0059）：RawMutation 不克隆数组，所有权转移给
     * MemTable；按段分组、单段单锁一次批量插入；版本按请求顺序分配。
     * 调用方必须在转移后停止修改 key/value 数组。
     */
    public int applyRawBatch(List<RawMutation> mutations) {
        if (mutations.isEmpty()) {
            throw new IllegalArgumentException("raw batch must not be empty");
        }
        long now = timeSource.nowMillis();
        int n = mutations.size();
        long[] versions = new long[n];
        for (int i = 0; i < n; i++) {
            versions[i] = version.next();
        }
        // 平面桶分组：避免 Map<Integer,List<Integer>> 装箱与哈希开销
        int[] counts = new int[SEGMENT_COUNT];
        for (int i = 0; i < n; i++) {
            RawMutation mutation = mutations.get(i);
            if (mutation.key() == null || mutation.key().length == 0) {
                throw new IllegalArgumentException("empty key in raw batch");
            }
            if (mutation.value() == null) {
                throw new IllegalArgumentException("null value in raw batch");
            }
            counts[segmentIndex(mutation.key())]++;
        }
        int[] offsets = new int[SEGMENT_COUNT + 1];
        for (int s = 0; s < SEGMENT_COUNT; s++) {
            offsets[s + 1] = offsets[s] + counts[s];
        }
        int[] cursor = offsets.clone();
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            RawMutation mutation = mutations.get(i);
            order[cursor[segmentIndex(mutation.key())]++] = i;
        }
        int applied = 0;
        for (int s = 0; s < SEGMENT_COUNT; s++) {
            int from = offsets[s];
            int to = offsets[s + 1];
            if (from == to) {
                continue;
            }
            Segment segment = segments[s];
            segment.lock.writeLock().lock();
            try {
                for (int k = from; k < to; k++) {
                    int i = order[k];
                    RawMutation mutation = mutations.get(i);
                    if (mutation.ttlMillis() != NO_TTL && mutation.ttlMillis() <= 0) {
                        applyDeleteLocked(segment, mutation.key(), now, versions[i]);
                    } else {
                        KeyValueEntry entry = KeyValueEntry.liveOwned(
                                mutation.key(), mutation.value(), now,
                                mutation.ttlMillis(), versions[i]);
                        KeyValueEntry old = segment.list.putAndGetOld(entry);
                        recordPreImageLocked(old);
                        if (old != null) {
                            removeMemory(segment, old.size());
                            if (old.isLive(now)) {
                                liveSize.decrementAndGet();
                            }
                        }
                        addMemory(segment, entry.size());
                        liveSize.incrementAndGet();
                        if (entry.expireTimestamp() >= 0) {
                            ttlManager.schedule(entry.expireTimestamp(), versions[i],
                                    s, mutation.key());
                        } else if (old != null && old.expireTimestamp() >= 0) {
                            ttlManager.cancel(s, mutation.key());
                        }
                    }
                    applied++;
                }
                segment.bumpWriteEpoch();
            } finally {
                segment.lock.writeLock().unlock();
            }
        }
        notifyMemoryPressureIfNeeded();
        return applied;
    }

    private void applyDeleteLocked(Segment segment, byte[] key, long now, long versionId) {
        KeyValueEntry current = segment.list.get(key);
        if (current != null && current.isLive(now)) {
            recordPreImageLocked(current);
            KeyValueEntry tombstone = KeyValueEntry.tombstone(key, now, versionId);
            segment.list.put(tombstone);
            removeMemory(segment, current.size());
            addMemory(segment, tombstone.size());
            liveSize.decrementAndGet();
            if (current.expireTimestamp() >= 0) {
                ttlManager.cancel(segmentIndex(key), key);
            }
            segment.bumpWriteEpoch();
        }
    }

    private record VersionedMutation(Mutation mutation, long version) {
    }

    @Override
    public byte[] get(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.readLock().lock();
        try {
            KeyValueEntry entry = segment.list.get(key);
            if (entry != null && entry.isLive(now)) {
                entry.touchLfu(now, lfuDecayIntervalMillis);
                return entry.value();
            }
            return null;
        } finally {
            segment.lock.readLock().unlock();
        }
    }

    @Override
    public boolean hasTombstone(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.readLock().lock();
        try {
            KeyValueEntry entry = segment.list.get(key);
            return entry != null && (entry.deleted() || entry.isExpired(now));
        } finally {
            segment.lock.readLock().unlock();
        }
    }

    /** 返回当前条目（可能为 tombstone / 过期），供淘汰管理校验；不克隆。 */
    /** 写入 tombstone（WAL 恢复 DELETE / 已过期 PUT 防冷层复活）。 */
    public void putTombstone(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = segment.list.get(key);
            boolean wasLive = current != null && current.isLive(now);
            recordPreImageLocked(current);
            KeyValueEntry tombstone = KeyValueEntry.tombstone(key, now, version.next());
            segment.list.put(tombstone);
            if (current != null) {
                removeMemory(segment, current.size());
            }
            addMemory(segment, tombstone.size());
            if (wasLive) {
                liveSize.decrementAndGet();
            }
            if (current != null && current.expireTimestamp() >= 0) {
                ttlManager.cancel(segmentIndex(key), key);
            }
            segment.bumpWriteEpoch();
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    public KeyValueEntry getEntry(byte[] key) {
        Segment segment = segments[segmentIndex(key)];
        segment.lock.readLock().lock();
        try {
            return segment.list.get(key);
        } finally {
            segment.lock.readLock().unlock();
        }
    }

    @Override
    public boolean delete(byte[] key) {
        long now = timeSource.nowMillis();
        int segIdx = segmentIndex(key);
        Segment segment = segments[segIdx];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = segment.list.get(key);
            if (current == null || !current.isLive(now)) {
                return false;
            }
            recordPreImageLocked(current);
            KeyValueEntry tombstone = KeyValueEntry.tombstone(key, now, version.next());
            segment.list.put(tombstone);
            removeMemory(segment, current.size());
            addMemory(segment, tombstone.size());
            liveSize.decrementAndGet();
            if (current.expireTimestamp() >= 0) {
                ttlManager.cancel(segIdx, key);
            }
            segment.bumpWriteEpoch();
            return true;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    /**
     * 物理移除（淘汰专用）：不产生 tombstone，立即回收内存。
     * 用户 DEL 仍走 tombstone（WAL / Snapshot / LSM 需要删除历史）。
     */
    @Override
    public boolean removePhysical(byte[] key) {
        long now = timeSource.nowMillis();
        int segIdx = segmentIndex(key);
        Segment segment = segments[segIdx];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = segment.list.get(key);
            if (current == null || !current.isLive(now)) {
                return false;
            }
            recordPreImageLocked(current);
            segment.list.remove(key);
            removeMemory(segment, current.size());
            liveSize.decrementAndGet();
            if (current.expireTimestamp() >= 0) {
                ttlManager.cancel(segIdx, key);
            }
            segment.bumpWriteEpoch();
            return true;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    /** 批量物理移除（ADR-0078）：按段分组、单段单锁，GC 高频路径。 */
    @Override
    public long removeAll(List<byte[]> keys) {
        long now = timeSource.nowMillis();
        Map<Integer, List<byte[]>> bySegment = new HashMap<>();
        for (byte[] key : keys) {
            bySegment.computeIfAbsent(segmentIndex(key), ignored -> new ArrayList<>())
                    .add(key);
        }
        long removed = 0;
        for (Map.Entry<Integer, List<byte[]>> group : bySegment.entrySet()) {
            Segment segment = segments[group.getKey()];
            segment.lock.writeLock().lock();
            try {
                boolean segChanged = false;
                for (byte[] key : group.getValue()) {
                    KeyValueEntry current = segment.list.get(key);
                    if (current == null || !current.isLive(now)) {
                        continue;
                    }
                    recordPreImageLocked(current);
                    segment.list.remove(key);
                    removeMemory(segment, current.size());
                    liveSize.decrementAndGet();
                    if (current.expireTimestamp() >= 0) {
                        ttlManager.cancel(group.getKey(), key);
                    }
                    removed++;
                    segChanged = true;
                }
                if (segChanged) {
                    segment.bumpWriteEpoch();
                }
            } finally {
                segment.lock.writeLock().unlock();
            }
        }
        return removed;
    }

    /**
     * O(SEGMENT_COUNT) 全量清空（Wave 3C K1）：
     * 按严格升序锁住全部 256 个分段写锁，一次性重置跳表（含 tombstone）并精确归还内存账本；
     * 单调 {@code version} 计数器保持不回退，确保 WATCH/EXEC 冲突检测与 TTLManager 版本守卫语义严格不变。
     */
    @Override
    public void clear() {
        int locked = 0;
        try {
            for (int i = 0; i < SEGMENT_COUNT; i++) {
                lockSegmentWrite(segments[i]);
                locked++;
            }
            SnapshotSession snap = activeSnapshot.get();
            long reclaimedBytes = 0L;
            for (int i = 0; i < SEGMENT_COUNT; i++) {
                Segment segment = segments[i];
                if (snap != null) {
                    for (KeyValueEntry entry : segment.list.entriesInOrder()) {
                        snap.recordPreImage(entry);
                    }
                }
                segment.list.clear();
                reclaimedBytes += segment.bytes;
                segment.bytes = 0L;
                segment.bumpWriteEpoch();
            }
            if (reclaimedBytes > 0L) {
                memoryManager.remove(reclaimedBytes);
            }
            ttlManager.clear();
            liveSize.set(0L);
            clearEpoch.incrementAndGet();
        } finally {
            for (int i = locked - 1; i >= 0; i--) {
                unlockSegmentWrite(segments[i]);
            }
        }
    }

    private static void lockSegmentWrite(Segment segment) {
        segment.lock.writeLock().lock();
    }

    private static void unlockSegmentWrite(Segment segment) {
        segment.lock.writeLock().unlock();
    }

    /**
     * 版本守卫式物理移除（Flush 用）：仅当当前条目版本与快照版本一致且存活时
     * 才移除；快照后被并发更新的键保留在内存。
     */
    public boolean removePhysicalIfVersion(byte[] key, long expectedVersion) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = segment.list.get(key);
            if (current == null || current.version() != expectedVersion || !current.isLive(now)) {
                return false;
            }
            recordPreImageLocked(current);
            segment.list.remove(key);
            removeMemory(segment, current.size());
            liveSize.decrementAndGet();
            if (current.expireTimestamp() >= 0) {
                ttlManager.cancel(segmentIndex(key), key);
            }
            segment.bumpWriteEpoch();
            return true;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    /**
     * 版本守卫式墓碑回收（ADR-0403 B1-P0-3）：仅当当前条目仍为指定版本的墓碑时物理移除，
     * 防止在冷层墓碑落盘后长期滞留热层内存。
     */
    public boolean removeTombstoneIfVersion(byte[] key, long expectedVersion) {
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = segment.list.get(key);
            if (current == null || !current.deleted() || current.version() != expectedVersion) {
                return false;
            }
            recordPreImageLocked(current);
            segment.list.remove(key);
            removeMemory(segment, current.size());
            segment.bumpWriteEpoch();
            return true;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    /**
     * 锁外遍历全部墓碑与已过期键（ADR-0403 B1-P0-1）：先逐段持读锁收集，释放段锁后再回调消费，
     * 严禁在 {@code segment.lock} 内执行任何冷层 I/O。
     */
    public void forEachTombstoneOrExpiredKey(java.util.function.Consumer<byte[]> consumer) {
        long now = timeSource.nowMillis();
        for (Segment segment : segments) {
            List<byte[]> matched = null;
            segment.lock.readLock().lock();
            try {
                for (KeyValueEntry entry : segment.list.entriesInOrder()) {
                    if (entry.deleted() || entry.isExpired(now)) {
                        if (matched == null) {
                            matched = new ArrayList<>();
                        }
                        matched.add(entry.key());
                    }
                }
            } finally {
                segment.lock.readLock().unlock();
            }
            if (matched != null) {
                for (byte[] key : matched) {
                    consumer.accept(key);
                }
            }
        }
    }

    /**
     * 锁外遍历全部带 TTL 存活键（ADR-0403 B1-P0-3 启动恢复对账专用）：绝不在段锁内执行冷层 I/O。
     */
    public void forEachLiveTtlKey(java.util.function.Consumer<byte[]> consumer) {
        long now = timeSource.nowMillis();
        for (Segment segment : segments) {
            List<byte[]> matched = null;
            segment.lock.readLock().lock();
            try {
                for (KeyValueEntry entry : segment.list.entriesInOrder()) {
                    if (entry.expireTimestamp() >= 0L && entry.isLive(now)) {
                        if (matched == null) {
                            matched = new ArrayList<>();
                        }
                        matched.add(entry.key());
                    }
                }
            } finally {
                segment.lock.readLock().unlock();
            }
            if (matched != null) {
                for (byte[] key : matched) {
                    consumer.accept(key);
                }
            }
        }
    }

    @Override
    public boolean exists(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.readLock().lock();
        try {
            KeyValueEntry entry = segment.list.get(key);
            return entry != null && entry.isLive(now);
        } finally {
            segment.lock.readLock().unlock();
        }
    }

    @Override
    public long size() {
        return liveSize.get();
    }

    // ---------- 原子字符串操作（ADR-0269：段写锁内 read-modify-write） ----------

    @Override
    public long increment(byte[] key, long delta) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            long base = current == null ? 0
                    : Long.parseLong(new String(current.value(),
                    StandardCharsets.UTF_8));
            long result = Math.addExact(base, delta);
            byte[] next = Long.toString(result)
                    .getBytes(StandardCharsets.UTF_8);
            applyLiveLocked(segment, KeyValueEntry.live(key, next, now,
                    remainingTtl(current, now), version.next()), now);
            return result;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public int append(byte[] key, byte[] value) {
        if (value == null) {
            throw new IllegalArgumentException("null value");
        }
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            byte[] base = current == null ? new byte[0] : current.value();
            byte[] merged = Arrays.copyOf(base,
                    base.length + value.length);
            System.arraycopy(value, 0, merged, base.length,
                    value.length);
            applyLiveLocked(segment, KeyValueEntry.live(key, merged,
                    now, remainingTtl(current, now), version.next()),
                    now);
            return merged.length;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public byte[] getSet(byte[] key, byte[] value) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            byte[] old = current == null ? null : current.value();
            applyLiveLocked(segment, KeyValueEntry.live(key, value,
                    now, NO_TTL, version.next()), now);
            return old;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public byte[] getAndSetPreservingTtl(byte[] key, byte[] value) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            byte[] old = current == null ? null : current.value();
            applyLiveLocked(segment, KeyValueEntry.live(key, value,
                    now, remainingTtl(current, now), version.next()),
                    now);
            return old;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public byte[] getDelete(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            if (current == null) {
                return null;
            }
            byte[] old = current.value();
            recordPreImageLocked(current);
            KeyValueEntry tombstone = KeyValueEntry.tombstone(key,
                    now, version.next());
            segment.list.put(tombstone);
            removeMemory(segment, current.size());
            addMemory(segment, tombstone.size());
            liveSize.decrementAndGet();
            if (current.expireTimestamp() >= 0) {
                ttlManager.cancel(segmentIndex(key), key);
            }
            segment.bumpWriteEpoch();
            return old;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public boolean putIfAbsent(byte[] key, byte[] value) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            if (liveOrNull(segment, key, now) != null) {
                return false;
            }
            applyLiveLocked(segment, KeyValueEntry.live(key, value,
                    now, NO_TTL, version.next()), now);
            return true;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public long ttlMillis(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.readLock().lock();
        try {
            KeyValueEntry entry = segment.list.get(key);
            if (entry == null || !entry.isLive(now)) {
                return -2;
            }
            return entry.expireTimestamp() < 0
                    ? -1 : entry.expireTimestamp() - now;
        } finally {
            segment.lock.readLock().unlock();
        }
    }

    @Override
    public boolean persist(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            if (current == null || current.expireTimestamp() < 0) {
                return false;
            }
            applyLiveLocked(segment, KeyValueEntry.live(key,
                    current.value(), now, NO_TTL, version.next()),
                    now);
            return true;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public boolean expireAt(byte[] key, long expireAtMillis) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            if (current == null) {
                return false;
            }
            if (ExpirationMath.isExpired(expireAtMillis, now)) {
                applyDeleteLocked(segment, key, now, version.next());
            } else {
                applyLiveLocked(segment, KeyValueEntry.live(key,
                        current.value(), now,
                        ExpirationMath.remainingMillis(expireAtMillis, now), version.next()), now);
            }
            return true;
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public byte[] update(byte[] key,
                         UnaryOperator<byte[]> transform) {
        if (transform == null) {
            throw new IllegalArgumentException(
                    "transform required");
        }
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            byte[] old = current == null ? null : current.value();
            byte[] next = transform.apply(old);
            if (next == null) {
                if (current != null) {
                    applyDeleteLocked(segment, key, now,
                            version.next());
                }
                return null;
            }
            applyLiveLocked(segment, KeyValueEntry.live(key, next,
                    now, remainingTtl(current, now),
                    version.next()), now);
            return next;
        } finally {
            segment.lock.writeLock().unlock();
        }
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
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry current = liveOrNull(segment, key, now);
            byte[] old = current == null ? null : current.value();
            if (requireStringPrevious && old != null
                    && TypedValueCodec.typeOf(old) != ValueType.STRING) {
                throw new WrongValueTypeException();
            }
            if (condition == SetCondition.IF_ABSENT && current != null) {
                return new SetResult(false, old);
            }
            if (condition == SetCondition.IF_PRESENT && current == null) {
                return new SetResult(false, null);
            }
            long effectiveTtl = ttlMillis == KEEP_TTL
                    ? remainingTtl(current, now)
                    : ttlMillis;
            if (effectiveTtl != NO_TTL && effectiveTtl <= 0L) {
                if (current != null) {
                    applyDeleteLocked(segment, key, now, version.next());
                }
                return new SetResult(true, old);
            }
            applyLiveLocked(segment,
                    KeyValueEntry.live(key, value, now, effectiveTtl, version.next()),
                    now);
            return new SetResult(true, old);
        } finally {
            segment.lock.writeLock().unlock();
        }
    }

    @Override
    public boolean rename(byte[] oldKey, byte[] newKey) {
        if (Arrays.equals(oldKey, newKey)) {
            return exists(oldKey);
        }
        long now = timeSource.nowMillis();
        int srcIdx = segmentIndex(oldKey);
        int dstIdx = segmentIndex(newKey);
        if (srcIdx == dstIdx) {
            Segment seg = segments[srcIdx];
            seg.lock.writeLock().lock();
            try {
                return renameLocked(seg, seg, oldKey, newKey, now);
            } finally {
                seg.lock.writeLock().unlock();
            }
        }
        int first = Math.min(srcIdx, dstIdx);
        int second = Math.max(srcIdx, dstIdx);
        Segment firstSeg = segments[first];
        Segment secondSeg = segments[second];
        firstSeg.lock.writeLock().lock();
        try {
            secondSeg.lock.writeLock().lock();
            try {
                return renameLocked(segments[srcIdx], segments[dstIdx], oldKey, newKey, now);
            } finally {
                secondSeg.lock.writeLock().unlock();
            }
        } finally {
            firstSeg.lock.writeLock().unlock();
        }
    }

    private boolean renameLocked(Segment srcSeg, Segment dstSeg, byte[] oldKey, byte[] newKey, long now) {
        KeyValueEntry src = liveOrNull(srcSeg, oldKey, now);
        if (src == null) {
            return false;
        }
        long ttl = remainingTtl(src, now);
        applyLiveLocked(dstSeg,
                KeyValueEntry.live(newKey, src.value(), now, ttl, version.next()),
                now);
        applyDeleteLocked(srcSeg, oldKey, now, version.next());
        return true;
    }

    @Override
    public long versionOf(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.readLock().lock();
        try {
            KeyValueEntry entry = segment.list.get(key);
            return entry != null && entry.isLive(now)
                    ? entry.version() : 0;
        } finally {
            segment.lock.readLock().unlock();
        }
    }

    /** v7.3.3 M2-P1-05：防 ABA WATCH 令牌，区分存活（+ver）、墓碑/过期（-ver）与 clear 纪元。 */
    @Override
    public long watchTokenOf(byte[] key) {
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.readLock().lock();
        try {
            KeyValueEntry entry = segment.list.get(key);
            if (entry == null) {
                long epoch = clearEpoch.get();
                return epoch == 0L ? 0L : (Long.MIN_VALUE + epoch);
            }
            return entry.isLive(now) ? entry.version() : -entry.version();
        } finally {
            segment.lock.readLock().unlock();
        }
    }

    /** 无锁分段写 Epoch（ADR-0396 Wave 10C）：单次纯 volatile 读，零锁零跳表查找。 */
    @Override
    public long writeEpochOf(byte[] key) {
        return segments[segmentIndex(key)].writeEpoch;
    }

    /** 段内单条应用（写锁内调用）：替换旧条目并维护内存/TTL 调度。 */
    private void applyLiveLocked(Segment segment,
                                 KeyValueEntry entry, long now) {
        KeyValueEntry old = segment.list.putAndGetOld(entry);
        recordPreImageLocked(old);
        if (old != null) {
            removeMemory(segment, old.size());
            if (old.isLive(now)) {
                liveSize.decrementAndGet();
            }
        }
        addMemory(segment, entry.size());
        liveSize.incrementAndGet();
        if (entry.expireTimestamp() >= 0) {
            ttlManager.schedule(entry.expireTimestamp(),
                    entry.version(), segmentIndex(entry.key()),
                    entry.key());
        } else if (old != null && old.expireTimestamp() >= 0) {
            ttlManager.cancel(segmentIndex(entry.key()), entry.key());
        }
        segment.bumpWriteEpoch();
    }

    private static KeyValueEntry liveOrNull(Segment segment,
                                            byte[] key, long now) {
        KeyValueEntry entry = segment.list.get(key);
        return entry != null && entry.isLive(now) ? entry : null;
    }

    private static long remainingTtl(KeyValueEntry entry, long now) {
        if (entry == null || entry.expireTimestamp() < 0) {
            return NO_TTL;
        }
        long remaining = entry.expireTimestamp() - now;
        return remaining > 0 ? remaining : NO_TTL;
    }

    @Override
    public StorageIterator iterator() {
        long now = timeSource.nowMillis();
        List<List<KeyValueEntry>> perSegment = new ArrayList<>(SEGMENT_COUNT);
        for (Segment segment : segments) {
            segment.lock.readLock().lock();
            try {
                List<KeyValueEntry> live = new ArrayList<>();
                for (KeyValueEntry entry : segment.list.entriesInOrder()) {
                    if (entry.isLive(now)) {
                        live.add(entry);
                    }
                }
                perSegment.add(live);
            } finally {
                segment.lock.readLock().unlock();
            }
        }
        return new MergingIterator(perSegment);
    }

    /**
     * 分段范围迭代器（ADR-0063）：仅快照 [from, to] 段的条目，
     * 供并行迁移按段分片（各 worker 独立快照，无跨 worker 竞争）。
     */
    public StorageIterator segmentIterator(int from, int to) {
        if (from < 0 || to >= SEGMENT_COUNT || from > to) {
            throw new IllegalArgumentException(
                    "invalid segment range " + from + ".." + to);
        }
        long now = timeSource.nowMillis();
        List<List<KeyValueEntry>> perSegment = new ArrayList<>(to - from + 1);
        for (int s = from; s <= to; s++) {
            Segment segment = segments[s];
            segment.lock.readLock().lock();
            try {
                List<KeyValueEntry> live = new ArrayList<>();
                for (KeyValueEntry entry : segment.list.entriesInOrder()) {
                    if (entry.isLive(now)) {
                        live.add(entry);
                    }
                }
                perSegment.add(live);
            } finally {
                segment.lock.readLock().unlock();
            }
        }
        return new MergingIterator(perSegment);
    }

    /**
     * 供 TTLManager 调用：仅当版本与过期时间均匹配且确实到期时移除，
     * 防止误删"已重新设置 TTL"的新数据（ADR-0009 版本守卫 + ADR-0403 B1-P0-3 冷层防复活）。
     */
    boolean expireIfMatches(int segmentIndex, byte[] key, long versionId, long expireMillis) {
        ColdExpiryReconciler reconciler = this.coldExpiryReconciler;
        long tombstoneVersion = 0L;
        Segment segment = segments[segmentIndex];
        segment.lock.writeLock().lock();
        try {
            long now = timeSource.nowMillis();
            KeyValueEntry current = segment.list.get(key);
            if (current == null
                    || current.version() != versionId
                    || current.expireTimestamp() != expireMillis
                    || !current.isExpired(now)) {
                return false;
            }
            recordPreImageLocked(current);
            removeMemory(segment, current.size());
            if (reconciler != null && reconciler.hasColdData()) {
                long nextVer = version.next();
                KeyValueEntry tombstone = KeyValueEntry.tombstone(key, now, nextVer);
                segment.list.put(tombstone);
                addMemory(segment, tombstone.size());
                tombstoneVersion = nextVer;
            } else {
                segment.list.remove(key);
            }
            liveSize.decrementAndGet();
            segment.bumpWriteEpoch();
            expiryHook.publishExpired(key);
        } finally {
            segment.lock.writeLock().unlock();
        }
        if (tombstoneVersion != 0L) {
            reconciler.onExpired(key, tombstoneVersion);
        }
        return true;
    }

    /** 主动过期入口：后台线程周期调用；测试可直接调用。 */
    public long activeExpire() {
        return ttlManager.expireOnce();
    }

    /** 当前 TTLManager 最小堆内待过期条目数（供长稳门禁与监控验证有界性，P0-01）。 */
    public int scheduledTtlCount() {
        return ttlManager.size();
    }

    long nowMillis() {
        return timeSource.nowMillis();
    }

    public MemoryManager memoryManager() {
        return memoryManager;
    }

    /** 配置内联 Morris-LFU 衰减步长（毫秒），与 SampledLfuPolicy 共享一致时钟口径。 */
    public void setLfuDecayIntervalMillis(long decayIntervalMillis) {
        if (decayIntervalMillis > 0) {
            this.lfuDecayIntervalMillis = decayIntervalMillis;
        }
    }

    public long lfuDecayIntervalMillis() {
        return lfuDecayIntervalMillis;
    }

    /**
     * O(sampleSize) 随机存活条目抽样（B2 近似 LFU 淘汰专用）：
     * 高密场景直接随机探测非空段；稀疏场景无锁跳过空段兜底，避免单锁与全表扫描。
     */
    public List<KeyValueEntry> sampleLiveEntries(int sampleSize, long nowMillis) {
        long live = liveSize.get();
        if (sampleSize <= 0 || live <= 0) {
            return List.of();
        }
        int target = (int) Math.min(sampleSize, live);
        List<KeyValueEntry> samples = new ArrayList<>(target);
        long[] visitedSegments = new long[SEGMENT_COUNT >>> 6];
        java.util.concurrent.ThreadLocalRandom rng = java.util.concurrent.ThreadLocalRandom.current();
        int randomProbes = Math.min(SEGMENT_COUNT, Math.max(target * 2, 16));
        for (int i = 0; i < randomProbes && samples.size() < target; i++) {
            int segIdx = rng.nextInt(SEGMENT_COUNT);
            long bit = 1L << (segIdx & 63);
            if ((visitedSegments[segIdx >>> 6] & bit) != 0L) {
                continue;
            }
            Segment segment = segments[segIdx];
            if (segment.list.size() == 0) {
                continue;
            }
            visitedSegments[segIdx >>> 6] |= bit;
            segment.lock.readLock().lock();
            try {
                KeyValueEntry sampled = segment.list.sampleLive(nowMillis);
                if (sampled != null) {
                    samples.add(sampled);
                }
            } finally {
                segment.lock.readLock().unlock();
            }
        }
        // 稀疏表补齐：随机探测未凑齐目标样本量时，单次无锁跳过空段与已采段补齐样本池，
        // 避免仅命中少数分段（恰好为热键）导致淘汰器无从对比而误逐热键
        if (samples.size() < target && liveSize.get() > 0) {
            int start = rng.nextInt(SEGMENT_COUNT);
            for (int offset = 0; offset < SEGMENT_COUNT && samples.size() < target; offset++) {
                int segIdx = (start + offset) & (SEGMENT_COUNT - 1);
                long bit = 1L << (segIdx & 63);
                if ((visitedSegments[segIdx >>> 6] & bit) != 0L) {
                    continue;
                }
                Segment segment = segments[segIdx];
                if (segment.list.size() == 0) {
                    continue;
                }
                visitedSegments[segIdx >>> 6] |= bit;
                segment.lock.readLock().lock();
                try {
                    KeyValueEntry sampled = segment.list.sampleLive(nowMillis);
                    if (sampled != null) {
                        samples.add(sampled);
                    }
                } finally {
                    segment.lock.readLock().unlock();
                }
            }
        }
        return samples;
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private void expireImmediately(byte[] key) {
        ColdExpiryReconciler reconciler = this.coldExpiryReconciler;
        long tombstoneVersion = 0L;
        long now = timeSource.nowMillis();
        Segment segment = segments[segmentIndex(key)];
        segment.lock.writeLock().lock();
        try {
            KeyValueEntry old = segment.list.get(key);
            if (old != null && old.isLive(now)) {
                recordPreImageLocked(old);
                removeMemory(segment, old.size());
                if (reconciler != null && reconciler.hasColdData()) {
                    long nextVer = version.next();
                    KeyValueEntry tombstone = KeyValueEntry.tombstone(key, now, nextVer);
                    segment.list.put(tombstone);
                    addMemory(segment, tombstone.size());
                    tombstoneVersion = nextVer;
                } else {
                    segment.list.remove(key);
                }
                liveSize.decrementAndGet();
                if (old.expireTimestamp() >= 0) {
                    ttlManager.cancel(segmentIndex(key), key);
                }
                segment.bumpWriteEpoch();
                expiryHook.publishExpired(key);
            }
        } finally {
            segment.lock.writeLock().unlock();
        }
        if (tombstoneVersion != 0L) {
            reconciler.onExpired(key, tombstoneVersion);
        }
        notifyMemoryPressureIfNeeded();
    }

    /**
     * 开启 O(1) Copy-on-Write 一致快照会话（ADR-0376）：
     * 仅登记切面版本号与时刻，绝不遍历跳表或阻塞写；后续并发写自动留存 {@code <= cutVersion} 预像。
     */
    public SnapshotSession beginSnapshot() {
        long cutVersion = version.current();
        long cutTimeMillis = timeSource.nowMillis();
        SnapshotSession session = new SnapshotSession(this, cutVersion, cutTimeMillis);
        if (!activeSnapshot.compareAndSet(null, session)) {
            throw new IllegalStateException("memtable snapshot session already active");
        }
        return session;
    }

    private void recordPreImageLocked(KeyValueEntry old) {
        SnapshotSession snap = activeSnapshot.get();
        if (snap != null && old != null) {
            snap.recordPreImage(old);
        }
    }

    /**
     * MemTable Copy-on-Write 一致快照会话（ADR-0376）：
     * 屏障内 O(1) 创建，屏障外逐段物化并合并预像，{@link #close()} 幂等释放全部预像内存。
     */
    public static final class SnapshotSession implements AutoCloseable {

        private final MemTable owner;
        private final long cutVersion;
        private final long cutTimeMillis;
        private final ConcurrentHashMap<ByteArrayKey, KeyValueEntry> preImage = new ConcurrentHashMap<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private SnapshotSession(MemTable owner, long cutVersion, long cutTimeMillis) {
            this.owner = owner;
            this.cutVersion = cutVersion;
            this.cutTimeMillis = cutTimeMillis;
        }

        public long cutVersion() {
            return cutVersion;
        }

        public long cutTimeMillis() {
            return cutTimeMillis;
        }

        void recordPreImage(KeyValueEntry old) {
            if (!closed.get() && old != null && old.version() <= cutVersion) {
                preImage.putIfAbsent(new ByteArrayKey(old.key()), old);
            }
        }

        /**
         * 在屏障外无阻塞物化切面时刻的精确存活键列表（按无符号字节升序排列，与 CheckpointManager 契约一致）。
         */
        public List<KeyValueEntry> materializeEntries() {
            if (closed.get()) {
                throw new IllegalStateException("memtable snapshot session already closed");
            }
            TreeMap<ByteArrayKey, KeyValueEntry> merged = new TreeMap<>(
                    (a, b) -> Arrays.compareUnsigned(a.data(), b.data()));
            for (Segment segment : owner.segments) {
                segment.lock.readLock().lock();
                try {
                    for (KeyValueEntry entry : segment.list.entriesInOrder()) {
                        if (entry.version() <= cutVersion && entry.isLive(cutTimeMillis)) {
                            merged.put(new ByteArrayKey(entry.key()), entry);
                        }
                    }
                } finally {
                    segment.lock.readLock().unlock();
                }
            }
            // 预像对切面状态具权威性：凡 <= cutVersion 被并发改写/删除/迁移/清空的键均在此还原
            for (Map.Entry<ByteArrayKey, KeyValueEntry> e : preImage.entrySet()) {
                KeyValueEntry original = e.getValue();
                if (original.isLive(cutTimeMillis)) {
                    merged.put(e.getKey(), original);
                } else {
                    merged.remove(e.getKey());
                }
            }
            return List.copyOf(merged.values());
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                owner.activeSnapshot.compareAndSet(this, null);
                preImage.clear();
            }
        }
    }

    private void addMemory(Segment segment, long bytes) {
        segment.bytes += bytes;
        memoryManager.add(bytes);
    }

    private void removeMemory(Segment segment, long bytes) {
        segment.bytes -= bytes;
        memoryManager.remove(bytes);
    }

    private void notifyMemoryPressureIfNeeded() {
        if (memoryManager.isOverLimit()) {
            EvictionCallback callback = memoryManager.evictionCallback();
            if (callback != null) {
                callback.onMemoryPressure(memoryManager.usedBytes(), memoryManager.maxBytes());
            }
        }
    }

    private int segmentIndex(byte[] key) {
        return fnv1a(key) & (SEGMENT_COUNT - 1);
    }

    /** FNV-1a 32 位哈希：确定性、分布均匀、与 JVM 无关。 */
    private static int fnv1a(byte[] data) {
        int hash = 0x811c9dc5;
        for (byte b : data) {
            hash ^= (b & 0xff);
            hash *= 0x01000193;
        }
        return hash;
    }

    private static final class Segment {
        private final SkipList list = new SkipList();
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private long bytes;
        private long nextEpoch = 1L;
        private volatile long writeEpoch = 1L;

        void bumpWriteEpoch() {
            // 仅在 segment.lock.writeLock() 内单写者调用：非 volatile 递增 + 单次 volatile 发布（SpotBugs 零告警）
            writeEpoch = ++nextEpoch;
        }
    }

    /** 64 段有序列表的多路归并迭代器（弱一致快照，ADR-0008）。 */
    private static final class MergingIterator implements StorageIterator {

        private final PriorityQueue<SegmentCursor> heap;

        private MergingIterator(List<List<KeyValueEntry>> perSegment) {
            heap = new PriorityQueue<>(perSegment.size(),
                    Comparator.comparing((SegmentCursor cursor) -> cursor.peek().key(),
                            (a, b) -> Arrays.compareUnsigned(a, b)));
            for (List<KeyValueEntry> entries : perSegment) {
                if (!entries.isEmpty()) {
                    heap.offer(new SegmentCursor(entries));
                }
            }
        }

        @Override
        public boolean hasNext() {
            return !heap.isEmpty();
        }

        @Override
        public KeyValueEntry next() {
            SegmentCursor cursor = heap.poll();
            KeyValueEntry entry = cursor.peek();
            cursor.advance();
            if (cursor.hasNext()) {
                heap.offer(cursor);
            }
            return entry;
        }

        @Override
        public void close() {
            // 快照迭代器：无资源需释放
        }

        private static final class SegmentCursor {
            private final List<KeyValueEntry> entries;
            private int index;

            private SegmentCursor(List<KeyValueEntry> entries) {
                this.entries = entries;
            }

            private KeyValueEntry peek() {
                return entries.get(index);
            }

            private boolean hasNext() {
                return index < entries.size();
            }

            private void advance() {
                index++;
            }
        }
    }
}
