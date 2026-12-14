package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheKey;
import io.tieringkv.storage.ColdValueCopier;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.io.MmapSSTableReader;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * 冷存储引擎（ADR-0017）：pending 缓冲 + SSTable 列表 + Manifest。
 * 读取顺序：pending → 新表 → 旧表；compaction 全量合并（ADR-0019）。
 */
public final class ColdStorageEngine implements TierStorage, AutoCloseable {

    /** Wave 10D Blocked Bloom 默认位密度（10.5 bpk 精确理论 FPR = 0.7810%，严格优于 v1 0.82%）。 */
    public static final double DEFAULT_BLOOM_BITS_PER_KEY = 10.5;

    public record Config(
            Path directory,
            int blockTargetBytes,
            double bloomBitsPerKey,
            long pendingThresholdBytes,
            int compactionThreshold,
            SstableFormatOptions formatOptions) {

        public Config {
            formatOptions = formatOptions == null ? SstableFormatOptions.resolveDefault() : formatOptions;
        }

        public Config(
                Path directory,
                int blockTargetBytes,
                double bloomBitsPerKey,
                long pendingThresholdBytes,
                int compactionThreshold) {
            this(directory, blockTargetBytes, bloomBitsPerKey, pendingThresholdBytes,
                    compactionThreshold, SstableFormatOptions.resolveDefault());
        }

        public Config withFormatOptions(SstableFormatOptions options) {
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, options);
        }

        public static Config defaults(Path directory) {
            return new Config(directory, 4096, DEFAULT_BLOOM_BITS_PER_KEY, 4L << 20, 8,
                    SstableFormatOptions.resolveDefault());
        }
    }

    /** BlockCache 块未命中哨兵（区分“块未命中需读盘”与“块命中但目标键不在块内返回 null”）。 */
    private static final KeyValueEntry CACHE_MISS =
            KeyValueEntry.fromOwned(new byte[0], null, 0L, 0L, -1L, 0L, true);
    /** 哨兵值：标识冷层需要执行磁盘 I/O（BlockCache 未命中或 Reader 尚未打开），事件循环绝不阻塞，须转交工作线程。 */
    public static final Object NEEDS_ASYNC_IO = new Object();

    private static final Object VALUE_CACHE_MISS = new Object();
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final ColdValueCopier<byte[]> COPY_HEAP_BYTES = (src, offset, length) -> {
        if (length == 0) {
            return EMPTY_BYTES;
        }
        byte[] out = new byte[length];
        src.get(offset, out, 0, length);
        return out;
    };

    private final Config config;
    /**
     * Wave 10D 16 分条无 ThreadLocal 悲观读写锁：
     * 读路径按 {@code Thread.threadId() & 15} 落入独立分条悲观读锁（彻底消除单 {@code ReentrantReadWriteLock}
     * 在 64 线程冷读下的状态字缓存行乒乓与 {@code ThreadLocalHoldCounter} 分配）；
     * 写路径（flush/compaction/clear/pin）按 {@code 0..15} 严格升序加齐全部写锁，保证 100% 强互斥与无死锁。
     */
    private static final int READ_LOCK_STRIPES = 16;
    private static final int READ_LOCK_MASK = READ_LOCK_STRIPES - 1;
    private final StripedLock[] rwStripes = initStripes();

    private static StripedLock[] initStripes() {
        StripedLock[] stripes = new StripedLock[READ_LOCK_STRIPES];
        for (int i = 0; i < READ_LOCK_STRIPES; i++) {
            stripes[i] = new StripedLock();
        }
        return stripes;
    }

    private int readStripeIndex() {
        long tid = Thread.currentThread().threadId();
        return (int) ((tid ^ (tid >>> 4)) & READ_LOCK_MASK);
    }

    private long lockReadStripe(int stripe) {
        return rwStripes[stripe].lock.readLock();
    }

    private void unlockReadStripe(int stripe, long stamp) {
        rwStripes[stripe].lock.unlockRead(stamp);
    }

    private long[] lockAllWriteStripes() {
        long[] stamps = new long[READ_LOCK_STRIPES];
        for (int i = 0; i < READ_LOCK_STRIPES; i++) {
            stamps[i] = rwStripes[i].lock.writeLock();
        }
        return stamps;
    }

    private void unlockAllWriteStripes(long[] stamps) {
        for (int i = READ_LOCK_STRIPES - 1; i >= 0; i--) {
            rwStripes[i].lock.unlockWrite(stamps[i]);
        }
    }

    /** 64B 缓存行隔离的分条悲观读写锁，避免相邻分条 false sharing。 */
    private static final class StripedLock {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6;
        final StampedLock lock = new StampedLock();
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6;
    }
    private final TreeMap<ByteBuffer, KeyValueEntry> pending = new TreeMap<>(Keys::compareBuffers);
    private final List<SSTableMeta> tables = new ArrayList<>(); // 旧 → 新
    /** 与 {@code tables} 严格同步的紧凑读槽数组：读路径单次 volatile 读直取 {@code SSTableReader}，零 Map/装箱/Lambda 开销。 */
    private TableSlot[] tableSlots = new TableSlot[0];
    private final Map<Long, SSTableReader> readers = new ConcurrentHashMap<>();
    private final Map<Long, Integer> readerPins = new HashMap<>();
    private final List<RetiredReader> retiredReaders = new ArrayList<>();
    private final CompactionManager compactionManager;
    private final BlockCache blockCache;
    private final IOStatistics ioStats;
    private final boolean useMmap;
    private long clearEpoch;
    private long nextTableId = 1;
    private long pendingBytes;
    /** 存活键计数缓存（TD-086）：写入置脏，查询时惰性重算。 */
    /**
     * 存活键计数（F1，ADR-0370）：对上层只暴露快照值，不在 INFO 请求线程里全量扫描。
     *
     * <p>写入只置脏（{@code liveCountDirty}），由后台线程定期重算并发布；
     * 构造时同步算一次，避免刚启动时 INFO 报 0。
     */
    private volatile boolean liveCountDirty = true;
    private volatile long liveCountCache;
    private volatile boolean liveCountKnown;
    private Thread liveCountRefresher;
    private boolean closed;
    private final int startupOrphansCleaned;
    /** Compaction 是否正在执行（INFO 用，TD-097）。 */
    private final java.util.concurrent.atomic.AtomicBoolean compacting =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** 范围围栏剪枝跳过表计数（ADR-0396 Wave 10C / Wave 10D LongAdder 消除 64 线程缓存行乒乓）。 */
    private final java.util.concurrent.atomic.LongAdder rangePrunedTables =
            new java.util.concurrent.atomic.LongAdder();
    /** 合并回调（TD-096）：由上层接线到 StorageMetrics，避免冷层反向依赖 tiering。 */
    private volatile CompactionListener compactionListener;

    /** 合并事件监听（输入字节 / 输出字节 / 耗时）。 */
    public interface CompactionListener {
        void onCompaction(long inputBytes, long outputBytes, long latencyNanos);
    }

    public void setCompactionListener(CompactionListener listener) {
        this.compactionListener = listener;
    }

    public boolean isCompacting() {
        return compacting.get();
    }

    public ColdStorageEngine(Config config) throws IOException {
        this(config, null, null, false);
    }

    /** IO 优化构造：mmap 读取 + BlockCache（均为可选）。 */
    public ColdStorageEngine(
            Config config,
            BlockCache blockCache,
            IOStatistics ioStats,
            boolean useMmap) throws IOException {
        this.config = config;
        this.blockCache = blockCache;
        this.ioStats = ioStats;
        this.useMmap = useMmap;
        Files.createDirectories(config.directory());
        Manifest.ManifestState manifestState = Manifest.readState(config.directory());
        this.clearEpoch = manifestState.clearEpoch();
        List<SSTableMeta> loaded = manifestState.tables();
        tables.addAll(loaded);
        syncTableSlotsLocked();
        nextTableId = loaded.stream().mapToLong(SSTableMeta::id).max().orElse(0) + 1;
        this.startupOrphansCleaned = sweepOrphanFilesOnStartup(config.directory(), loaded);
        this.compactionManager = new CompactionManager(this);
        if (ioStats != null) {
            ioStats.setMappedBytes(loaded.stream().mapToLong(SSTableMeta::fileSize).sum());
        }
        // 启动时算一次，之后交给后台线程；INFO 只读快照
        try {
            refreshLiveCount();
        } catch (RuntimeException ex) {
            // 计数失败不影响读写，后台线程会重试
            liveCountCache = 0;
            liveCountKnown = false;
        }
        startLiveCountRefresher();
    }

    @Override
    public byte[] get(byte[] key) {
        return readLiveValue(key, Function.identity(), COPY_HEAP_BYTES, null);
    }

    /**
     * 冷层存活值零拷贝直出（Wave 11C / ADR-0401）：
     * <ul>
     *   <li>{@code pending} 命中（已在堆内）：校验存活后直接经 {@code pendingMapper} 映射（零额外拷贝）；</li>
     *   <li>SSTable / {@code BlockCache} 命中：严格在分片悲观 {@code StampedLock.readLock()} 内校验墓碑/TTL 并由
     *       {@code copier} 同步拷出至独立目标缓冲，消除 {@code KeyValueEntry} 与 {@code targetKey.clone()}；</li>
     *   <li>任一较新表命中墓碑或已过期条目即刻终止并返回 {@code notFound}，绝不回查旧表复活旧值。</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    public <R> R readLiveValue(byte[] key,
                               Function<byte[], R> pendingMapper,
                               ColdValueCopier<R> copier,
                               R notFound) {
        long now = System.currentTimeMillis();
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            if (!pending.isEmpty()) {
                KeyValueEntry pendingEntry = pending.get(Keys.wrap(key));
                if (pendingEntry != null) {
                    return pendingEntry.isLive(now)
                            ? pendingMapper.apply(pendingEntry.value())
                            : notFound;
                }
            }
            TableSlot[] slots = this.tableSlots;
            for (int i = slots.length - 1; i >= 0; i--) {
                TableSlot slot = slots[i];
                if (!inKeyRange(slot.meta, key)) {
                    rangePrunedTables.increment();
                    continue;
                }
                SSTableReader reader = slot.reader;
                if (reader == null) {
                    reader = readerForSlot(slot);
                }
                Object found = blockCache == null
                        ? readLiveValueNoCache(slot.meta, reader, key, now, copier)
                        : readLiveValueWithCache(slot.meta, reader, key, now, copier);
                if (found == Block.ENTRY_NOT_LIVE) {
                    return notFound;
                }
                if (found != null) {
                    return (R) found;
                }
            }
            return notFound;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /**
     * 无磁盘 I/O 探测式冷层直读（Wave 11C Round 2 JFR 调优）：
     * <ul>
     *   <li>仅访问内存 {@code pending}、范围围栏、Blocked Bloom 与已驻留 {@code BlockCache}（严格在悲观读锁内拷出）；</li>
     *   <li>一旦遇到任意表需打开文件或 {@code BlockCache} 未命中，立刻返回 {@link #NEEDS_ASYNC_IO}（绝不在网络事件循环执行磁盘 I/O），
     *       交由分片工作线程走完整 {@link #readLiveValue} 路径加载并回填缓存。</li>
     * </ul>
     */
    public Object tryReadCachedLiveValue(byte[] key,
                                         Function<byte[], ?> pendingMapper,
                                         ColdValueCopier<?> copier,
                                         Object notFound) {
        long now = System.currentTimeMillis();
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            if (!pending.isEmpty()) {
                KeyValueEntry pendingEntry = pending.get(Keys.wrap(key));
                if (pendingEntry != null) {
                    return pendingEntry.isLive(now)
                            ? pendingMapper.apply(pendingEntry.value())
                            : notFound;
                }
            }
            TableSlot[] slots = this.tableSlots;
            if (slots.length == 0) {
                return notFound;
            }
            if (blockCache == null) {
                return NEEDS_ASYNC_IO;
            }
            for (int i = slots.length - 1; i >= 0; i--) {
                TableSlot slot = slots[i];
                if (!inKeyRange(slot.meta, key)) {
                    rangePrunedTables.increment();
                    continue;
                }
                SSTableReader reader = slot.reader;
                if (reader == null) {
                    return NEEDS_ASYNC_IO;
                }
                if (!reader.mightContain(key)) {
                    continue;
                }
                int blockIdx = reader.locateBlockIndex(key);
                CacheKey cacheKey = reader.cacheKeyAt(blockIdx);
                Object cached = blockCache.tryQueryReadOnly(
                        cacheKey,
                        key,
                        copier,
                        now,
                        Block::findLiveValueCached,
                        VALUE_CACHE_MISS);
                if (cached == VALUE_CACHE_MISS) {
                    return NEEDS_ASYNC_IO;
                }
                if (ioStats != null) {
                    ioStats.recordCacheHit();
                }
                if (cached == Block.ENTRY_NOT_LIVE) {
                    return notFound;
                }
                if (cached != null) {
                    return cached;
                }
            }
            return notFound;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /**
     * 读取存活条目（TD-086）：与 {@link #get} 的可见性一致，但保留 TTL 等元数据，
     * 供上层把冷层数据回填热层时还原过期时间。
     *
     * @return 存活条目；不存在、已删除或已过期返回 null
     */
    public KeyValueEntry entry(byte[] key) {
        long now = System.currentTimeMillis();
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            KeyValueEntry entry = findEntryLocked(key);
            // 首个命中的条目决定结果：tombstone/过期视为不存在（不再查旧表）
            return entry != null && entry.isLive(now) ? entry : null;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /**
     * 冷层存活键数（精确，供 DBSIZE 汇总）。
     *
     * <p>实现取舍：键可能经由 `put`（逐条迁移）或 `writeTable`（整表 flush /
     * compaction）进入冷层，逐条维护计数器需要在整表写入时做 N 次历史查询，
     * 代价过高。这里改为**脏标记 + 惰性全量计数**：发生写入后首次查询触发
     * 一次迭代，之后命中缓存，直到下一次写入。
     */
    public long liveCount() {
        // F1：只读快照，绝不在此处扫描冷层
        return liveCountCache;
    }

    /** 重新扫描并发布计数快照（后台线程与测试使用，不在 INFO 路径调用；B3 迭代移至锁外不阻塞读写）。 */
    public void refreshLiveCount() {
        long counted = 0;
        try (StorageIterator iterator = iterator()) {
            while (iterator.hasNext()) {
                iterator.next();
                counted++;
            }
        }
        liveCountCache = counted;
        liveCountDirty = false;
        liveCountKnown = true;
    }

    /** 计数快照是否已就绪（供测试与诊断）。 */
    public boolean liveCountKnown() {
        return liveCountKnown;
    }

    /** 是否有未合并到快照的写入（供测试与诊断）。 */
    public boolean liveCountStale() {
        return liveCountDirty;
    }

    /** 后台校正：单线程、串行、失败保留上一次有效快照。 */
    private void startLiveCountRefresher() {
        Thread thread = new Thread(() -> {
            while (!closed) {
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!liveCountDirty || closed) {
                    continue;
                }
                try {
                    refreshLiveCount();
                } catch (RuntimeException ex) {
                    // 保留旧快照，下个周期重试
                }
            }
        }, "cold-live-count-refresher");
        thread.setDaemon(true);
        this.liveCountRefresher = thread;
        thread.start();
    }

    private void invalidateLiveCount() {
        liveCountDirty = true;
    }

    private KeyValueEntry findEntryLocked(byte[] key) {
        if (!pending.isEmpty()) {
            KeyValueEntry pendingEntry = pending.get(Keys.wrap(key));
            if (pendingEntry != null) {
                return pendingEntry;
            }
        }
        TableSlot[] slots = this.tableSlots;
        for (int i = slots.length - 1; i >= 0; i--) {
            TableSlot slot = slots[i];
            if (!inKeyRange(slot.meta, key)) {
                rangePrunedTables.increment();
                continue;
            }
            SSTableReader reader = slot.reader;
            if (reader == null) {
                reader = readerForSlot(slot);
            }
            KeyValueEntry entry = blockCache == null
                    ? readEntry(slot.meta, reader, key)
                    : readEntryWithCache(slot.meta, reader, key);
            if (entry != null) {
                return entry;
            }
        }
        return null;
    }

    /** 范围围栏剪枝（ADR-0396 Wave 10C）：无符号字典序校验 [firstKey, lastKey]，越界表零 I/O 零 Bloom 跳过。 */
    static boolean inKeyRange(SSTableMeta meta, byte[] key) {
        if (meta.entryCount() <= 0) {
            return false;
        }
        byte[] first = meta.firstKey();
        if (first != null && first.length > 0 && Keys.compare(key, first) < 0) {
            return false;
        }
        byte[] last = meta.lastKey();
        if (last != null && last.length > 0 && Keys.compare(key, last) > 0) {
            return false;
        }
        return true;
    }

    /** 诊断用：范围围栏剪枝累计跳过的 SSTable 表数。 */
    long rangePrunedTableCount() {
        return rangePrunedTables.sum();
    }

    @Override
    public void put(KeyValueEntry entry) {
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            pending.put(Keys.wrap(entry.key()), entry);
            pendingBytes += entry.size();
            invalidateLiveCount();
            if (pendingBytes >= config.pendingThresholdBytes()) {
                flushPendingLocked();
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    @Override
    public void delete(byte[] key) {
        put(KeyValueEntry.tombstone(key, System.currentTimeMillis(), System.nanoTime()));
    }

    /** 快照迭代（pending + 所有表，最新优先），过滤 tombstone 与过期。 */
    public StorageIterator iterator() {
        long now = System.currentTimeMillis();
        long[] stamps = lockAllWriteStripes();
        try {
            List<KeyValueEntry> pendingSnapshot = new ArrayList<>(pending.values());
            List<MergingIterator.Source> sources = new ArrayList<>();
            List<Long> pinnedIds = new ArrayList<>(tables.size());
            int priority = tables.size() + 1;
            sources.add(new MergingIterator.Source(
                    new MergingIterator.ListIterator(pendingSnapshot), priority));
            for (int i = tables.size() - 1; i >= 0; i--) {
                SSTableMeta meta = tables.get(i);
                try {
                    sources.add(new MergingIterator.Source(readerFor(meta).iterator(), i));
                    readerPins.merge(meta.id(), 1, Integer::sum);
                    pinnedIds.add(meta.id());
                } catch (IOException e) {
                    releasePinsLocked(pinnedIds);
                    throw new ColdCorruptionException(
                            "iterate " + meta.fileName() + " failed: " + e.getMessage());
                } catch (RuntimeException e) {
                    releasePinsLocked(pinnedIds);
                    throw e;
                }
            }
            try {
                MergingIterator merged = new MergingIterator(sources);
                return new FilteringIterator(merged, now, () -> releasePins(pinnedIds));
            } catch (RuntimeException e) {
                releasePinsLocked(pinnedIds);
                throw e;
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    /** 直接把有序快照写成新表（FlushManager 用）；表内键唯一、升序。 */
    public SSTableMeta writeTable(List<KeyValueEntry> entries) throws IOException {
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            SSTableMeta meta;
            try (SSTableWriter writer = new SSTableWriter(config.directory(), nextTableId,
                    Math.max(1, entries.size()), config.bloomBitsPerKey(),
                    config.blockTargetBytes(), config.formatOptions())) {
                for (KeyValueEntry entry : entries) {
                    writer.writeEntry(entry);
                }
                meta = writer.finish();
            }
            nextTableId++;
            tables.add(meta);
            syncTableSlotsLocked();
            Manifest.write(config.directory(), clearEpoch, tables);
            invalidateLiveCount();
            compactIfNeededLocked();
            return meta;
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    public boolean compactIfNeeded() {
        long[] stamps = lockAllWriteStripes();
        try {
            return compactIfNeededLocked();
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    public SSTableMeta compactAll() throws IOException {
        long[] stamps = lockAllWriteStripes();
        try {
            return compactAllLocked();
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    /** Leveled compaction（ADR-0323）：合并 nextMergeLevel 与下一级表。 */
    public SSTableMeta compactLeveled(LeveledCompaction leveled)
            throws IOException {
        if (leveled == null) {
            throw new IllegalArgumentException(
                    "leveled compaction required");
        }
        long[] stamps = lockAllWriteStripes();
        try {
            int from = leveled.nextMergeLevel();
            if (from < 0) {
                return null;
            }
            List<SSTableMeta> olderTarget = leveled.tablesAt(from + 1);
            List<SSTableMeta> newerSource = leveled.tablesAt(from);
            List<SSTableMeta> inputs = new ArrayList<>(olderTarget.size() + newerSource.size());
            // MergingIterator 优先级高者胜：必须将更旧的 from+1 层放在前面、更新的 from 层放在后面（v6.5.1 P1-04）
            inputs.addAll(olderTarget);
            inputs.addAll(newerSource);
            if (inputs.size() < 2) {
                return null;
            }
            boolean hasDeeperLevels = false;
            for (int lvl = from + 2; lvl <= leveled.maxLevel(); lvl++) {
                if (!leveled.tablesAt(lvl).isEmpty()) {
                    hasDeeperLevels = true;
                    break;
                }
            }
            long startedAt = System.nanoTime();
            compacting.set(true);
            try {
                SSTableMeta output = new CompactionTask(
                        config, inputs, nextTableId, !hasDeeperLevels).run();
                nextTableId++;
                installCompaction(output, inputs);
                leveled.promoteMerged(from, olderTarget, output);
                notifyCompaction(inputs, output, System.nanoTime() - startedAt);
                return output;
            } finally {
                compacting.set(false);
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    private final java.util.concurrent.atomic.AtomicLong tablesSnapshotCalls =
            new java.util.concurrent.atomic.AtomicLong();

    /** 冷层 pending 条目数（O(1)，供观测用）。 */
    public int pendingCount() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return pending.size();
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 冷层 pending 字节数（O(1)，供观测用）。 */
    public long pendingByteSize() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return pendingBytes;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 冷层是否持有任何待刷条目或 SSTable（O(1)，不触发 tablesSnapshot 复制）。 */
    public boolean hasColdData() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return !pending.isEmpty() || !tables.isEmpty();
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    public List<SSTableMeta> tablesSnapshot() {
        tablesSnapshotCalls.incrementAndGet();
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return List.copyOf(tables);
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 诊断用：tablesSnapshot 被调用的次数（验证写路径不再触发全量复制）。 */
    public long tablesSnapshotCalls() {
        return tablesSnapshotCalls.get();
    }

    CompactionManager compactionManager() {
        return compactionManager;
    }

    Config config() {
        return config;
    }

    long nextTableId() {
        return nextTableId;
    }

    void installCompaction(SSTableMeta output, List<SSTableMeta> inputs) throws IOException {
        java.util.Set<Long> inputIds = new java.util.HashSet<>(inputs.size());
        for (SSTableMeta input : inputs) {
            inputIds.add(input.id());
        }
        int maxInputIndex = -1;
        for (int i = 0; i < tables.size(); i++) {
            if (inputIds.contains(tables.get(i).id())) {
                maxInputIndex = i;
            }
        }
        List<SSTableMeta> nextTables = new ArrayList<>(tables.size() - inputIds.size() + 1);
        boolean inserted = false;
        for (int i = 0; i < tables.size(); i++) {
            SSTableMeta existing = tables.get(i);
            if (!inputIds.contains(existing.id())) {
                if (!inserted && i > maxInputIndex) {
                    nextTables.add(output);
                    inserted = true;
                }
                nextTables.add(existing);
            }
        }
        if (!inserted) {
            nextTables.add(output);
        }
        tables.clear();
        tables.addAll(nextTables);
        nextTableId = Math.max(nextTableId, output.id() + 1);
        Manifest.write(config.directory(), clearEpoch, tables);
        for (SSTableMeta input : inputs) {
            if (blockCache != null) {
                blockCache.invalidate(input.id());
            }
            SSTableReader reader = readers.remove(input.id());
            Path path = input.path(config.directory());
            if (readerPins.getOrDefault(input.id(), 0) > 0) {
                retiredReaders.add(new RetiredReader(input.id(), reader, path));
            } else {
                closeAndDeleteQuietly(reader, path, input.id());
            }
        }
        syncTableSlotsLocked();
        cleanupRetiredLocked();
    }

    private void notifyCompaction(List<SSTableMeta> inputs, SSTableMeta output, long latencyNanos) {
        CompactionListener listener = this.compactionListener;
        if (listener == null) {
            return;
        }
        long inputBytes = inputs.stream().mapToLong(SSTableMeta::fileSize).sum();
        long outputBytes = output == null ? 0 : output.fileSize();
        listener.onCompaction(inputBytes, outputBytes, latencyNanos);
    }

    private boolean compactIfNeededLocked() {
        if (tables.size() < config.compactionThreshold()) {
            return false;
        }
        try {
            compactAllLocked();
            return true;
        } catch (IOException e) {
            throw new ColdCorruptionException("compaction failed: " + e.getMessage());
        }
    }

    private SSTableMeta compactAllLocked() throws IOException {
        if (tables.size() < 2) {
            return null;
        }
        List<SSTableMeta> inputs = new ArrayList<>(tables);
        long startedAt = System.nanoTime();
        compacting.set(true);
        try {
            SSTableMeta output = new CompactionTask(
                    config, inputs, nextTableId).run();
            nextTableId++;
            installCompaction(output, inputs);
            notifyCompaction(inputs, output, System.nanoTime() - startedAt);
            return output;
        } finally {
            compacting.set(false);
        }
    }

    /** 同步将内存中暂存缓冲刷盘为持久化 SSTable 与 Manifest（N1-B 物理快照使用）。 */
    public void flushPending() {
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            flushPendingLocked();
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    private void flushPendingLocked() {
        if (pending.isEmpty()) {
            return;
        }
        try {
            List<KeyValueEntry> entries = new ArrayList<>(pending.values());
            SSTableMeta meta;
            try (SSTableWriter writer = new SSTableWriter(config.directory(), nextTableId,
                    entries.size(), config.bloomBitsPerKey(), config.blockTargetBytes(),
                    config.formatOptions())) {
                for (KeyValueEntry entry : entries) {
                    writer.writeEntry(entry);
                }
                meta = writer.finish();
            }
            nextTableId++;
            tables.add(meta);
            syncTableSlotsLocked();
            pending.clear();
            pendingBytes = 0;
            Manifest.write(config.directory(), clearEpoch, tables);
            compactIfNeededLocked();
        } catch (IOException e) {
            throw new ColdCorruptionException("pending flush failed: " + e.getMessage());
        }
    }

    private KeyValueEntry readEntry(SSTableMeta meta, SSTableReader reader, byte[] key) {
        try {
            return reader.get(key);
        } catch (IOException e) {
            throw new ColdCorruptionException("read " + meta.fileName() + " failed: " + e.getMessage());
        }
    }

    /** BlockCache 路径（B3 + v7.0.1 + Wave 10D 零分配读锁优化）：预建 CacheKey + 只读视图 + 静态方法引用。 */
    private KeyValueEntry readEntryWithCache(SSTableMeta meta, SSTableReader reader, byte[] key) {
        try {
            if (!reader.mightContain(key)) {
                return null;
            }
            int blockIdx = reader.locateBlockIndex(key);
            CacheKey cacheKey = reader.cacheKeyAt(blockIdx);
            KeyValueEntry cached = blockCache.queryReadOnly(
                    cacheKey,
                    key,
                    Block::findEntryCached,
                    CACHE_MISS);
            if (cached != CACHE_MISS) {
                if (ioStats != null) {
                    ioStats.recordCacheHit();
                }
                return cached;
            }
            if (ioStats != null) {
                ioStats.recordCacheMiss();
            }
            BlockIndex.IndexEntry blockEntry = reader.blockEntryAt(blockIdx);
            long t0 = System.nanoTime();
            ByteBuffer raw = reader.readBlockBuffer(blockEntry);
            if (ioStats != null) {
                ioStats.recordRead(System.nanoTime() - t0);
            }
            ByteBuffer prepared = Block.verifyAndDecompress(raw);
            KeyValueEntry found = Block.findEntry(prepared, key, false);
            blockCache.put(cacheKey, prepared);
            return found;
        } catch (IOException e) {
            throw new ColdCorruptionException(
                    "read " + meta.fileName() + " failed: " + e.getMessage());
        }
    }

    private Object readLiveValueNoCache(
            SSTableMeta meta, SSTableReader reader, byte[] key, long nowMillis, ColdValueCopier<?> copier) {
        try {
            return reader.getLiveValue(key, nowMillis, copier);
        } catch (IOException e) {
            throw new ColdCorruptionException("read " + meta.fileName() + " failed: " + e.getMessage());
        }
    }

    /** BlockCache 冷读零拷贝直出路径（Wave 11C / ADR-0401）：与 {@link #readEntryWithCache} 保持 100% 一致指标与缓存准入。 */
    private Object readLiveValueWithCache(
            SSTableMeta meta, SSTableReader reader, byte[] key, long nowMillis, ColdValueCopier<?> copier) {
        try {
            if (!reader.mightContain(key)) {
                return null;
            }
            int blockIdx = reader.locateBlockIndex(key);
            CacheKey cacheKey = reader.cacheKeyAt(blockIdx);
            Object cached = blockCache.queryReadOnly(
                    cacheKey,
                    key,
                    copier,
                    nowMillis,
                    Block::findLiveValueCached,
                    VALUE_CACHE_MISS);
            if (cached != VALUE_CACHE_MISS) {
                if (ioStats != null) {
                    ioStats.recordCacheHit();
                }
                return cached;
            }
            if (ioStats != null) {
                ioStats.recordCacheMiss();
            }
            BlockIndex.IndexEntry blockEntry = reader.blockEntryAt(blockIdx);
            long t0 = System.nanoTime();
            ByteBuffer raw = reader.readBlockBuffer(blockEntry);
            if (ioStats != null) {
                ioStats.recordRead(System.nanoTime() - t0);
            }
            ByteBuffer prepared = Block.verifyAndDecompress(raw);
            // 先写入 BlockCache 再执行 copier，确保缓存写入异常时绝不泄漏外部拷贝产出（如 RespEncodedBuf）
            blockCache.put(cacheKey, prepared);
            return Block.findLiveValue(prepared, key, copier, nowMillis, false);
        } catch (IOException e) {
            throw new ColdCorruptionException(
                    "read " + meta.fileName() + " failed: " + e.getMessage());
        }
    }

    private SSTableReader readerForSlot(TableSlot slot) {
        SSTableReader reader = readerFor(slot.meta);
        slot.reader = reader;
        return reader;
    }

    private void syncTableSlotsLocked() {
        int n = tables.size();
        TableSlot[] next = new TableSlot[n];
        for (int i = 0; i < n; i++) {
            SSTableMeta meta = tables.get(i);
            next[i] = new TableSlot(meta, readers.get(meta.id()));
        }
        this.tableSlots = next;
    }

    private static final class TableSlot {
        final SSTableMeta meta;
        volatile SSTableReader reader;

        TableSlot(SSTableMeta meta, SSTableReader reader) {
            this.meta = meta;
            this.reader = reader;
        }
    }

    private SSTableReader readerFor(SSTableMeta meta) {
        SSTableReader existing = readers.get(meta.id());
        if (existing != null) {
            return existing;
        }
        return readers.computeIfAbsent(meta.id(), id -> {
            try {
                return useMmap
                        ? MmapSSTableReader.open(meta, config.directory())
                        : SSTableReader.open(meta, config.directory());
            } catch (IOException e) {
                throw new ColdCorruptionException("open " + meta.fileName() + " failed: " + e.getMessage());
            }
        });
    }

    /**
     * 真一致物理快照冷层固定句柄（ADR-0376）：
     * 在 {@code rwLock.writeLock()} 下微秒级递增所有活跃 SSTable 的 {@code readerPins} 并浅拷贝 {@code pending}，
     * 不触发磁盘刷盘；后台 Compaction 与 {@code clearToEpoch} 仍可并发推进，退休表因 Pin 保护而延迟删除，
     * 直至 {@link #close()} 幂等释放后立即清扫。
     */
    public static final class ColdSnapshotPin implements AutoCloseable {

        private final long clearEpoch;
        private final List<KeyValueEntry> pendingSnapshot;
        private final List<SSTableMeta> pinnedTables;
        private final Path coldDirectory;
        private final double bloomBitsPerKey;
        private final int blockTargetBytes;
        private final SstableFormatOptions formatOptions;
        private final Runnable releaseAction;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private ColdSnapshotPin(
                long clearEpoch,
                List<KeyValueEntry> pendingSnapshot,
                List<SSTableMeta> pinnedTables,
                Path coldDirectory,
                double bloomBitsPerKey,
                int blockTargetBytes,
                SstableFormatOptions formatOptions,
                Runnable releaseAction) {
            this.clearEpoch = clearEpoch;
            this.pendingSnapshot = List.copyOf(pendingSnapshot);
            this.pinnedTables = List.copyOf(pinnedTables);
            this.coldDirectory = coldDirectory;
            this.bloomBitsPerKey = bloomBitsPerKey;
            this.blockTargetBytes = blockTargetBytes;
            this.formatOptions = formatOptions;
            this.releaseAction = releaseAction;
        }

        public long clearEpoch() {
            return clearEpoch;
        }

        public List<KeyValueEntry> pendingSnapshot() {
            return pendingSnapshot;
        }

        public List<SSTableMeta> pinnedTables() {
            return pinnedTables;
        }

        public Path coldDirectory() {
            return coldDirectory;
        }

        public double bloomBitsPerKey() {
            return bloomBitsPerKey;
        }

        public int blockTargetBytes() {
            return blockTargetBytes;
        }

        public SstableFormatOptions formatOptions() {
            return formatOptions;
        }

        public boolean isReleased() {
            return released.get();
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                releaseAction.run();
            }
        }
    }

    /**
     * 在 {@code L4(rwLock.writeLock)} 内以 O(tables + pending) 纯内存开销捕获冷层一致切面并 Pin 全部活跃 SSTable。
     * 严禁在锁内执行任何磁盘 I/O。
     */
    public ColdSnapshotPin acquireSnapshotPin() {
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            List<KeyValueEntry> pendingCopy = new ArrayList<>(pending.values());
            List<SSTableMeta> tableCopy = List.copyOf(tables);
            List<Long> pinnedIds = new ArrayList<>(tableCopy.size());
            for (SSTableMeta meta : tableCopy) {
                readerPins.merge(meta.id(), 1, Integer::sum);
                pinnedIds.add(meta.id());
            }
            return new ColdSnapshotPin(
                    clearEpoch,
                    pendingCopy,
                    tableCopy,
                    config.directory(),
                    config.bloomBitsPerKey(),
                    config.blockTargetBytes(),
                    config.formatOptions(),
                    () -> releasePins(pinnedIds));
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    /** 诊断用：启动时从冷目录清扫掉的未入 MANIFEST 孤儿 `.sst` / `.tmp` 文件数量。 */
    public int startupOrphansCleaned() {
        return startupOrphansCleaned;
    }

    /** 诊断用：当前持有的 SSTable 读/快照总引用计数。 */
    public int activePinCount() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            int total = 0;
            for (Integer count : readerPins.values()) {
                total += count;
            }
            return total;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 诊断用：等待 Pin 释放或延迟删除的退休 SSTable 条目数。 */
    public int retiredReaderCount() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return retiredReaders.size();
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    private static int sweepOrphanFilesOnStartup(Path directory, List<SSTableMeta> liveTables) {
        if (!Files.isDirectory(directory)) {
            return 0;
        }
        Set<String> liveNames = new HashSet<>(liveTables.size());
        for (SSTableMeta meta : liveTables) {
            liveNames.add(meta.fileName());
        }
        int cleaned = 0;
        try (Stream<Path> files = Files.list(directory)) {
            List<Path> candidates = files.toList();
            for (Path file : candidates) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                Path fileNamePath = file.getFileName();
                if (fileNamePath == null) {
                    continue;
                }
                String name = fileNamePath.toString();
                boolean isOrphanSst = name.endsWith(".sst") && !liveNames.contains(name);
                boolean isOrphanTmp = name.endsWith(".tmp");
                if (isOrphanSst || isOrphanTmp) {
                    try {
                        if (Files.deleteIfExists(file)) {
                            cleaned++;
                        }
                    } catch (IOException ignored) {
                        // 启动清扫失败不阻断冷层打开，交由后续生命周期重试
                    }
                }
            }
        } catch (IOException ignored) {
            return cleaned;
        }
        return cleaned;
    }

    private void releasePins(List<Long> pinnedIds) {
        if (pinnedIds.isEmpty()) {
            return;
        }
        long[] stamps = lockAllWriteStripes();
        try {
            releasePinsLocked(pinnedIds);
            cleanupRetiredLocked();
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    private void releasePinsLocked(List<Long> pinnedIds) {
        for (Long id : pinnedIds) {
            Integer count = readerPins.get(id);
            if (count == null || count <= 1) {
                readerPins.remove(id);
            } else {
                readerPins.put(id, count - 1);
            }
        }
    }

    private void cleanupRetiredLocked() {
        if (retiredReaders.isEmpty()) {
            return;
        }
        ListIterator<RetiredReader> it = retiredReaders.listIterator();
        while (it.hasNext()) {
            RetiredReader retired = it.next();
            if (readerPins.getOrDefault(retired.id(), 0) > 0) {
                continue;
            }
            if (retired.reader() != null) {
                try {
                    retired.reader().close();
                } catch (IOException ignored) {
                }
            }
            try {
                Files.deleteIfExists(retired.path());
                it.remove();
            } catch (IOException e) {
                // Windows mmap 文件尚未解除映射：原地清空 reader 引用留待下次回收，避免 ConcurrentModificationException
                if (retired.reader() != null) {
                    it.set(new RetiredReader(retired.id(), null, retired.path()));
                }
            }
        }
    }

    private boolean closeAndDeleteQuietly(SSTableReader reader, Path path, long id) {
        if (reader != null) {
            try {
                reader.close();
            } catch (IOException ignored) {
            }
        }
        try {
            Files.deleteIfExists(path);
            return true;
        } catch (IOException e) {
            // Windows 下 mmap 文件可能尚未被 GC 解除映射；暂存列表待后续周期重试删除
            retiredReaders.add(new RetiredReader(id, null, path));
            return false;
        }
    }

    /** 当前冷层 Manifest v2 已持久收敛的 clearEpoch。 */
    public long clearEpoch() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return clearEpoch;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /**
     * 启动恢复对账（Wave 3C K1）：仅当 WAL 已提交的 {@code walCommittedClearEpoch} 严格大于冷层当前
     * {@code clearEpoch} 时，补清陈旧冷层 SSTable 并推进 Manifest v2；若冷层已处于或高于该纪元（含清空后新落冷表），
     * 严格保留不误删。
     *
     * @return 若实际执行了补清返回 {@code true}
     */
    public boolean reconcileClearEpoch(long walCommittedClearEpoch) {
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            if (walCommittedClearEpoch <= this.clearEpoch) {
                return false;
            }
            clearToEpochLocked(walCommittedClearEpoch);
            return true;
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    /** 运行期清空冷层并推进 Manifest v2 clearEpoch（已包含 force + ATOMIC_MOVE + 父目录 fsync）。 */
    public void clearToEpoch(long targetEpoch) {
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            clearToEpochLocked(Math.max(this.clearEpoch, targetEpoch));
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    public void clear() {
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            clearToEpochLocked(this.clearEpoch);
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    private void clearToEpochLocked(long targetEpoch) {
        pending.clear();
        pendingBytes = 0;
        for (SSTableMeta table : tables) {
            if (blockCache != null) {
                blockCache.invalidate(table.id());
            }
            SSTableReader reader = readers.remove(table.id());
            Path path = table.path(config.directory());
            if (readerPins.getOrDefault(table.id(), 0) > 0) {
                retiredReaders.add(new RetiredReader(table.id(), reader, path));
            } else {
                closeAndDeleteQuietly(reader, path, table.id());
            }
        }
        tables.clear();
        this.tableSlots = new TableSlot[0];
        this.clearEpoch = targetEpoch;
        try {
            Manifest.write(config.directory(), this.clearEpoch, tables);
        } catch (IOException e) {
            throw new ColdCorruptionException("clear manifest failed: " + e.getMessage());
        }
        liveCountCache = 0;
        liveCountDirty = false;
        liveCountKnown = true;
        cleanupRetiredLocked();
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("cold storage is closed");
        }
    }

    @Override
    public void close() throws IOException {
        if (liveCountRefresher != null) {
            liveCountRefresher.interrupt();
        }
        long[] stamps = lockAllWriteStripes();
        try {
            try {
                if (!closed && !pending.isEmpty()) {
                    flushPendingLocked();
                }
            } finally {
                for (SSTableReader reader : readers.values()) {
                    reader.close();
                }
                readers.clear();
                this.tableSlots = new TableSlot[0];
                cleanupRetiredLocked();
                closed = true;
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    private record RetiredReader(long id, SSTableReader reader, Path path) {
    }

    /** 过滤 tombstone / 过期条目的迭代包装。 */
    private static final class FilteringIterator implements StorageIterator {
        private final StorageIterator delegate;
        private final long now;
        private final Runnable onClose;
        private KeyValueEntry next;
        private boolean closed;

        private FilteringIterator(StorageIterator delegate, long now, Runnable onClose) {
            this.delegate = delegate;
            this.now = now;
            this.onClose = onClose;
            advance();
        }

        @Override
        public boolean hasNext() {
            return next != null;
        }

        @Override
        public KeyValueEntry next() {
            KeyValueEntry entry = next;
            advance();
            return entry;
        }

        private void advance() {
            next = null;
            while (delegate.hasNext()) {
                KeyValueEntry candidate = delegate.next();
                if (candidate.isLive(now)) {
                    next = candidate;
                    break;
                }
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                delegate.close();
            } finally {
                if (onClose != null) {
                    onClose.run();
                }
            }
        }
    }
}