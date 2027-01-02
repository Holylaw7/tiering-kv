package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.storage.ColdValueCopier;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.io.MmapSSTableReader;
import io.tieringkv.storage.memory.KeyValueEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.StampedLock;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * 冷存储引擎（ADR-0017）：pending 缓冲 + SSTable 列表 + Manifest。
 * 读取顺序：pending → 新表 → 旧表；compaction 全量合并（ADR-0019）。
 */
public final class ColdStorageEngine implements TierStorage, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ColdStorageEngine.class);

    /** Wave 10D Blocked Bloom 默认位密度（10.5 bpk 精确理论 FPR = 0.7810%，严格优于 v1 0.82%）。 */
    public static final double DEFAULT_BLOOM_BITS_PER_KEY = 10.5;
    /** Stage 3 / ADR-0405：早期 L0 Compaction 默认触发阈值（由 8 降至 4，压低 L0 积压与读放大）。 */
    public static final int DEFAULT_COMPACTION_THRESHOLD = 4;
    /** Stage 3 / ADR-0405：默认墓碑占比回收门限（25%）。 */
    public static final double DEFAULT_TOMBSTONE_COMPACTION_RATIO = 0.25;
    /** Stage 3 / ADR-0405：默认墓碑回收最小绝对条数（防极小表频繁合并）。 */
    public static final long DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT = 1_000L;

    public record Config(
            Path directory,
            int blockTargetBytes,
            double bloomBitsPerKey,
            long pendingThresholdBytes,
            int compactionThreshold,
            SstableFormatOptions formatOptions,
            double compactionRateLimitMbps,
            ColdIoOptions.ColdIoMode coldIoMode,
            ColdIoOptions.ColdFadviseMode coldFadviseMode,
            double tombstoneCompactionRatio,
            long tombstoneCompactionMinCount,
            CompactionRateLimitOptions.CompactionRateMode compactionRateMode,
            AdaptiveCompactionRateLimiter.Policy adaptiveRatePolicy) {

        public Config {
            formatOptions = formatOptions == null ? SstableFormatOptions.resolveDefault() : formatOptions;
            compactionRateLimitMbps = CompactionRateLimitOptions.validateMbps(compactionRateLimitMbps);
            coldIoMode = coldIoMode == null ? ColdIoOptions.ColdIoMode.PREAD : coldIoMode;
            coldFadviseMode = coldFadviseMode == null ? ColdIoOptions.ColdFadviseMode.WRITE_SCAN : coldFadviseMode;
            if (!Double.isFinite(tombstoneCompactionRatio)
                    || tombstoneCompactionRatio < 0.0 || tombstoneCompactionRatio > 1.0) {
                throw new IllegalArgumentException(
                        "tombstoneCompactionRatio must be in [0.0, 1.0], got: " + tombstoneCompactionRatio);
            }
            if (tombstoneCompactionMinCount < 1L) {
                throw new IllegalArgumentException(
                        "tombstoneCompactionMinCount must be >= 1, got: " + tombstoneCompactionMinCount);
            }
            if (compactionRateMode == null) {
                compactionRateMode = compactionRateLimitMbps > 0.0
                        ? CompactionRateLimitOptions.CompactionRateMode.STATIC
                        : CompactionRateLimitOptions.CompactionRateMode.OFF;
            }
            adaptiveRatePolicy = adaptiveRatePolicy == null
                    ? AdaptiveCompactionRateLimiter.Policy.defaults()
                    : adaptiveRatePolicy;
        }

        public Config(
                Path directory,
                int blockTargetBytes,
                double bloomBitsPerKey,
                long pendingThresholdBytes,
                int compactionThreshold) {
            this(directory, blockTargetBytes, bloomBitsPerKey, pendingThresholdBytes,
                    compactionThreshold, SstableFormatOptions.resolveDefault(),
                    CompactionRateLimitOptions.resolveDefaultMbps(),
                    ColdIoOptions.ColdIoMode.PREAD,
                    ColdIoOptions.ColdFadviseMode.WRITE_SCAN,
                    DEFAULT_TOMBSTONE_COMPACTION_RATIO,
                    DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
                    null,
                    AdaptiveCompactionRateLimiter.Policy.defaults());
        }

        public Config(
                Path directory,
                int blockTargetBytes,
                double bloomBitsPerKey,
                long pendingThresholdBytes,
                int compactionThreshold,
                SstableFormatOptions formatOptions) {
            this(directory, blockTargetBytes, bloomBitsPerKey, pendingThresholdBytes,
                    compactionThreshold, formatOptions,
                    CompactionRateLimitOptions.resolveDefaultMbps(),
                    ColdIoOptions.ColdIoMode.PREAD,
                    ColdIoOptions.ColdFadviseMode.WRITE_SCAN,
                    DEFAULT_TOMBSTONE_COMPACTION_RATIO,
                    DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
                    null,
                    AdaptiveCompactionRateLimiter.Policy.defaults());
        }

        public Config(
                Path directory,
                int blockTargetBytes,
                double bloomBitsPerKey,
                long pendingThresholdBytes,
                int compactionThreshold,
                SstableFormatOptions formatOptions,
                double compactionRateLimitMbps) {
            this(directory, blockTargetBytes, bloomBitsPerKey, pendingThresholdBytes,
                    compactionThreshold, formatOptions, compactionRateLimitMbps,
                    ColdIoOptions.ColdIoMode.PREAD,
                    ColdIoOptions.ColdFadviseMode.WRITE_SCAN,
                    DEFAULT_TOMBSTONE_COMPACTION_RATIO,
                    DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
                    null,
                    AdaptiveCompactionRateLimiter.Policy.defaults());
        }

        public Config(
                Path directory,
                int blockTargetBytes,
                double bloomBitsPerKey,
                long pendingThresholdBytes,
                int compactionThreshold,
                SstableFormatOptions formatOptions,
                double compactionRateLimitMbps,
                ColdIoOptions.ColdIoMode coldIoMode,
                ColdIoOptions.ColdFadviseMode coldFadviseMode) {
            this(directory, blockTargetBytes, bloomBitsPerKey, pendingThresholdBytes,
                    compactionThreshold, formatOptions, compactionRateLimitMbps,
                    coldIoMode, coldFadviseMode,
                    DEFAULT_TOMBSTONE_COMPACTION_RATIO,
                    DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
                    null,
                    AdaptiveCompactionRateLimiter.Policy.defaults());
        }

        public Config withFormatOptions(SstableFormatOptions options) {
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, options,
                    compactionRateLimitMbps, coldIoMode, coldFadviseMode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    compactionRateMode, adaptiveRatePolicy);
        }

        public Config withCompactionRateLimitMbps(double mbps) {
            CompactionRateLimitOptions.CompactionRateMode nextMode =
                    compactionRateMode == CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE
                            ? CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE
                            : (mbps > 0.0
                                    ? CompactionRateLimitOptions.CompactionRateMode.STATIC
                                    : CompactionRateLimitOptions.CompactionRateMode.OFF);
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, formatOptions,
                    mbps, coldIoMode, coldFadviseMode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    nextMode, adaptiveRatePolicy);
        }

        public Config withCompactionThreshold(int threshold) {
            if (threshold < 2) {
                throw new IllegalArgumentException("compactionThreshold must be >= 2, got: " + threshold);
            }
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, threshold, formatOptions,
                    compactionRateLimitMbps, coldIoMode, coldFadviseMode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    compactionRateMode, adaptiveRatePolicy);
        }

        public Config withPendingThresholdBytes(long bytes) {
            if (bytes < 1L) {
                throw new IllegalArgumentException("pendingThresholdBytes must be >= 1, got: " + bytes);
            }
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    bytes, compactionThreshold, formatOptions,
                    compactionRateLimitMbps, coldIoMode, coldFadviseMode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    compactionRateMode, adaptiveRatePolicy);
        }

        public Config withColdIoMode(ColdIoOptions.ColdIoMode mode) {
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, formatOptions,
                    compactionRateLimitMbps, mode, coldFadviseMode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    compactionRateMode, adaptiveRatePolicy);
        }

        public Config withColdFadviseMode(ColdIoOptions.ColdFadviseMode mode) {
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, formatOptions,
                    compactionRateLimitMbps, coldIoMode, mode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    compactionRateMode, adaptiveRatePolicy);
        }

        public Config withTombstoneCompaction(double ratio, long minCount) {
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, formatOptions,
                    compactionRateLimitMbps, coldIoMode, coldFadviseMode,
                    ratio, minCount, compactionRateMode, adaptiveRatePolicy);
        }

        public Config withCompactionRateMode(CompactionRateLimitOptions.CompactionRateMode mode) {
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, formatOptions,
                    compactionRateLimitMbps, coldIoMode, coldFadviseMode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    mode, adaptiveRatePolicy);
        }

        public Config withAdaptiveRatePolicy(AdaptiveCompactionRateLimiter.Policy policy) {
            return new Config(directory, blockTargetBytes, bloomBitsPerKey,
                    pendingThresholdBytes, compactionThreshold, formatOptions,
                    compactionRateLimitMbps, coldIoMode, coldFadviseMode,
                    tombstoneCompactionRatio, tombstoneCompactionMinCount,
                    compactionRateMode, policy);
        }

        public static Config defaults(Path directory) {
            double defaultMbps = CompactionRateLimitOptions.resolveDefaultMbps();
            return new Config(directory, 4096, DEFAULT_BLOOM_BITS_PER_KEY, 4L << 20,
                    DEFAULT_COMPACTION_THRESHOLD,
                    SstableFormatOptions.resolveDefault(),
                    defaultMbps,
                    ColdIoOptions.ColdIoMode.PREAD,
                    ColdIoOptions.ColdFadviseMode.WRITE_SCAN,
                    DEFAULT_TOMBSTONE_COMPACTION_RATIO,
                    DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
                    defaultMbps > 0.0
                            ? CompactionRateLimitOptions.CompactionRateMode.STATIC
                            : CompactionRateLimitOptions.CompactionRateMode.OFF,
                    AdaptiveCompactionRateLimiter.Policy.defaults());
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
     * L1.5 热→冷降级串行锁（Wave 11D 浸泡证伪加固）：
     * 串行化 {@link FlushManager} 与 {@link io.tieringkv.storage.tiering.MigrationScheduler} 对同一
     * {@code MemTable -> ColdStorageEngine} 的降级落盘与物理移除，彻底消除：
     * (1) 并发物理移除导致另一方误判 {@code latest == null} 错写冷墓碑丢活键；
     * (2) 较旧 Flush 快照晚于较新 Migration 落盘造成冷层版本倒退。
     * 严守无环锁序 {@code L1(backgroundTierLock) -> L1.5(demotionLock) -> L2(checkpointLock) -> L3(keyLock) -> L4(rwStripes)}；
     * 前台读写与后台 Compaction 均不获取本锁，零延迟/吞吐影响。
     */
    private final ReentrantLock demotionLock = new ReentrantLock();

    @FunctionalInterface
    public interface IoSupplier<T> {
        T get() throws IOException;
    }

    public <T> T withDemotionLock(IoSupplier<T> action) throws IOException {
        demotionLock.lock();
        try {
            return action.get();
        } finally {
            demotionLock.unlock();
        }
    }

    public void withDemotionLock(Runnable action) {
        demotionLock.lock();
        try {
            action.run();
        } finally {
            demotionLock.unlock();
        }
    }
    /**
     * Wave 10D 16 分条无 ThreadLocal 悲观读写锁：
     * 读路径按 {@code Thread.threadId() & 15} 落入独立分条悲观读锁（彻底消除单 {@code ReentrantReadWriteLock}
     * 在 64 线程冷读下的状态字缓存行乒乓与 {@code ThreadLocalHoldCounter} 分配）；
     * 写路径（flush/compaction/clear/pin）按 {@code 0..15} 严格升序加齐全部写锁，保证 100% 强互斥与无死锁。
     */
    private static final int READ_LOCK_STRIPES = resolveReadLockStripes();
    private static final int READ_LOCK_MASK = READ_LOCK_STRIPES - 1;
    private final StripedLock[] rwStripes = initStripes();

    private static int resolveReadLockStripes() {
        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        int highest = Integer.highestOneBit(cpus);
        int pow2 = highest == cpus ? cpus : highest << 1;
        return Math.min(16, Math.max(1, pow2));
    }

    private static StripedLock[] initStripes() {
        StripedLock[] stripes = new StripedLock[READ_LOCK_STRIPES];
        for (int i = 0; i < READ_LOCK_STRIPES; i++) {
            stripes[i] = new StripedLock();
        }
        return stripes;
    }

    private int readStripeIndex() {
        if (READ_LOCK_MASK == 0) {
            return 0;
        }
        long tid = Thread.currentThread().threadId();
        return (int) ((tid ^ (tid >>> 4)) & READ_LOCK_MASK);
    }

    private long lockReadStripe(int stripe) {
        return rwStripes[stripe].lock.readLock();
    }

    private long tryLockReadStripe(int stripe) {
        return rwStripes[stripe].lock.tryReadLock();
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

    /** 仅用于并发证伪单测：可控持有全部写条带以验证事件循环内联探针非阻塞回退。 */
    long[] lockAllWriteStripesForTest() {
        return lockAllWriteStripes();
    }

    /** 仅用于并发证伪单测：成对释放 {@link #lockAllWriteStripesForTest()}。 */
    void unlockAllWriteStripesForTest(long[] stamps) {
        unlockAllWriteStripes(stamps);
    }

    /** 64B 缓存行隔离的分条悲观读写锁，避免相邻分条 false sharing。 */
    private static final class StripedLock {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6;
        final StampedLock lock = new StampedLock();
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6;
    }
    /** 后台 1s 精确计数全扫冷盘体积上限（4 MiB）；超出后走 O(tables) 元数据估算，杜绝 1C1G 每秒全扫磁盘。 */
    public static final long EXACT_LIVE_COUNT_MAX_DISK_BYTES = 4L << 20;

    /**
     * L3.5 持久化/Manifest 发布串行锁：
     * 唯一串行化所有 {@code Manifest.write()}、{@code tables}/{@code clearEpoch} 变更与双代 {@code pending} 落盘，
     * 将 SSTable 写盘/fsync、Manifest fsync、BlockCache 失效与无 Pin 旧表删除完全移出 {@code L4(rwStripes)} 全写条带锁。
     * 严守单向锁序 {@code L1 -> L1.5(demotionLock) -> L2 -> L3 -> L3.5(persistLock) -> L4(rwStripes) -> L4.5(BlockCache)}；
     * 持锁期间绝不回调 {@code WALManager}、{@code MemTable} 或 {@code compactionTrigger}。
     */
    private final ReentrantLock persistLock = new ReentrantLock();
    private TreeMap<ByteBuffer, KeyValueEntry> pending = new TreeMap<>(Keys::compareBuffers);
    /** 正在刷盘中的冻结不可变上一代 pending（仅在 persistLock 刷盘 Phase 1→3 期间非空，严禁任何就地修改）。 */
    private TreeMap<ByteBuffer, KeyValueEntry> flushingPending;
    private long flushingPendingBytes;
    private long flushingPendingTombstoneCount;
    /** 仅用于并发证伪单测：在 Phase 2 写完 .sst 后、Manifest.write 之前触发可控停顿钩子（生产恒为 null）。 */
    private volatile Runnable beforeFlushManifestHookForTest;
    private final List<SSTableMeta> tables = new ArrayList<>(); // 旧 → 新
    /** 与 {@code tables} 严格同步的紧凑读槽数组：每个 {@code TableSlot} 自带无锁引用计数，读路径零 L4 持锁磁盘 I/O。 */
    private volatile TableSlot[] tableSlots = new TableSlot[0];
    private volatile boolean hasColdData;
    private volatile long totalColdDiskBytes;
    private final Map<Long, SSTableReader> readers = new ConcurrentHashMap<>();
    /** 已从 {@code tables} 下线但仍有活跃读者/外部 Pin 或 Windows mmap 延迟删盘的退休槽集合（无锁并发集）。 */
    private final Set<TableSlot> retiredSlots = ConcurrentHashMap.newKeySet();
    private final CompactionManager compactionManager;
    private final BlockCache blockCache;
    private final IOStatistics ioStats;
    private final boolean useMmap;
    private long clearEpoch;
    private long nextTableId = 1;
    private long pendingBytes;
    private long pendingTombstoneCount;
    /** 内存精确追踪每张 SSTable 内部墓碑数（Manifest v2 零格式变更，支持高墓碑占比自动回收）。 */
    private final Map<Long, Long> tableTombstoneCounts = new HashMap<>();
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
    private volatile boolean closing;
    private boolean closed;
    private final int startupOrphansCleaned;
    /** Compaction 是否正在执行（INFO 用，TD-097；同时兼任 Wave 11D 3 阶段无锁合并单飞门控）。 */
    private final java.util.concurrent.atomic.AtomicBoolean compacting =
            new java.util.concurrent.atomic.AtomicBoolean();
    private volatile Thread activeCompactionThread;
    /** Wave 11D / Stage 3：Compaction 写入限速器（OFF 时为 null 零开销；ADAPTIVE 时为 AdaptiveCompactionRateLimiter）。 */
    private final CompactionRateLimiter compactionRateLimiter;
    private final AdaptiveCompactionRateLimiter adaptiveRateLimiter;
    private final java.util.concurrent.atomic.LongAdder compactionThrottledNanos =
            new java.util.concurrent.atomic.LongAdder();
    private volatile LongConsumer compactionThrottledListener;
    private volatile DoubleConsumer compactionRateChangeListener;
    private volatile Runnable adaptiveBrakeListener;
    private volatile LongSupplier walFsyncP99NanosSupplier = () -> 0L;
    /** 可选异步合并触发器（由 TieringController 接入独立单线程 compactionPool，脱离 L1/L3/L4 锁与 flushWorkers）。 */
    private volatile Runnable compactionTrigger;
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

    /** 注册限速休眠耗时监听（TieringController 接线至 StorageMetrics）。 */
    public void setCompactionThrottledListener(LongConsumer listener) {
        this.compactionThrottledListener = listener;
    }

    /** 注册自适应调速后最新速率监听（TieringController 同步发布至 StorageMetrics）。 */
    public void setCompactionRateChangeListener(DoubleConsumer listener) {
        this.compactionRateChangeListener = listener;
    }

    /** 注册前台 WAL fsync P99 刹车事件监听（TieringController 同步计数至 StorageMetrics）。 */
    public void setAdaptiveBrakeListener(Runnable listener) {
        this.adaptiveBrakeListener = listener;
    }

    /** 注入前台滑动窗口 WAL fsync P99 纳秒供应商（供 AdaptiveCompactionRateLimiter 主动刹车）。 */
    public void setWalFsyncP99NanosSupplier(LongSupplier supplier) {
        LongSupplier effective = supplier == null ? () -> 0L : supplier;
        this.walFsyncP99NanosSupplier = effective;
        if (this.adaptiveRateLimiter != null) {
            this.adaptiveRateLimiter.setWalFsyncP99NanosSupplier(effective);
        }
    }

    /** 注册异步 Compaction 触发器（生产环境由 TieringController 绑定单线程 compactionPool）。 */
    public void setCompactionTrigger(Runnable trigger) {
        this.compactionTrigger = trigger;
    }

    public double compactionRateLimitMbps() {
        if (adaptiveRateLimiter != null) {
            return adaptiveRateLimiter.currentRateMbps();
        }
        return config.compactionRateLimitMbps();
    }

    public CompactionRateLimitOptions.CompactionRateMode compactionRateMode() {
        return config.compactionRateMode();
    }

    public long adaptiveCompactionBrakes() {
        return adaptiveRateLimiter == null ? 0L : adaptiveRateLimiter.brakeCount();
    }

    /** 当前内存追踪到的冷层墓碑总数（pending + flushingPending + 活跃 SSTable 内存计数，供观测与测试）。 */
    public long trackedTombstoneCount() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            long total = pendingTombstoneCount + flushingPendingTombstoneCount;
            for (SSTableMeta meta : tables) {
                total += tableTombstoneCounts.getOrDefault(meta.id(), 0L);
            }
            return total;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 仅用于并发证伪单测：在 Phase 2 落盘 Manifest 之前插入可控停顿点。 */
    void setBeforeFlushManifestHookForTest(Runnable hook) {
        this.beforeFlushManifestHookForTest = hook;
    }

    AdaptiveCompactionRateLimiter adaptiveRateLimiter() {
        return adaptiveRateLimiter;
    }

    private int currentSstableCount() {
        return tableSlots.length;
    }

    public long compactionThrottledNanos() {
        return compactionThrottledNanos.sum();
    }

    /** 停机前置信号（Wave 11D 红线 2）：毫秒级唤醒并取消在途限速合并，绝不拖慢优雅停机。 */
    public void cancelCompaction() {
        closing = true;
        CompactionRateLimiter limiter = this.compactionRateLimiter;
        if (limiter != null) {
            limiter.cancel();
        }
        Thread worker = this.activeCompactionThread;
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
            LockSupport.unpark(worker);
        }
    }

    private void onCompactionThrottled(long nanos) {
        if (nanos > 0L) {
            compactionThrottledNanos.add(nanos);
            LongConsumer listener = this.compactionThrottledListener;
            if (listener != null) {
                listener.accept(nanos);
            }
        }
    }

    private boolean isClosingOrClosed() {
        return closing || closed;
    }

    public boolean isCompacting() {
        return compacting.get();
    }

    /**
     * 无锁异步投递全部活跃冷表页缓存清理任务（ADR-0407 Autopilot 高水位页缓存卸压入口）：
     * 仅遍历 {@code volatile tableSlots} 并向去重单线程 {@link io.tieringkv.storage.io.ColdFadviseExecutor}
     * 投递，全程不持 {@code rwLock}、不阻塞前台读写、严守 {@code ENOENT} 静默红线。
     *
     * @return 成功入队的文件数量（非 Linux / FFM 未激活返回 0）
     */
    public int adviseAllOpenTablesDontNeedAsync() {
        TableSlot[] slots = this.tableSlots;
        if (slots == null || slots.length == 0) {
            return 0;
        }
        int enqueued = 0;
        Path dir = config.directory();
        for (TableSlot slot : slots) {
            if (slot != null && slot.meta != null) {
                if (io.tieringkv.storage.io.ColdFadviseExecutor.enqueueDontNeedFile(
                        dir.resolve(slot.meta.fileName()), slot.meta.fileSize())) {
                    enqueued++;
                }
            }
        }
        return enqueued;
    }

    /**
     * 按需将最老的若干 SSTable（{@code tableSlots} 由旧到新）异步加入
     * {@code posix_fadvise(POSIX_FADV_DONTNEED)} 队列，直至累计释放字节达到 {@code targetBytes}；
     * {@code targetBytes <= 0} 时等价于 {@link #adviseAllOpenTablesDontNeedAsync()} 全量清理。
     * 用于 Autopilot 纯 OS 页缓存触顶（真实工作集安全）时的精准卸压，避免一次洗空全部热冷表页缓存。
     *
     * @param targetBytes 目标释放字节数（{@code <= 0} 表示全量）
     * @return 成功入队的文件数量（非 Linux / FFM 未激活返回 0）
     */
    @FunctionalInterface
    interface FadviseSubmitter {
        boolean enqueue(Path path, boolean wholeFile, long offset, long length);
    }

    private static final FadviseSubmitter DEFAULT_FADVISE_SUBMITTER = (path, wholeFile, offset, length) ->
            wholeFile
                    ? io.tieringkv.storage.io.ColdFadviseExecutor.enqueueDontNeedFile(path, length)
                    : io.tieringkv.storage.io.ColdFadviseExecutor.enqueueDontNeedRange(path, offset, length);

    public int adviseOldestOpenTablesDontNeedAsync(long targetBytes) {
        if (targetBytes <= 0L) {
            return adviseAllOpenTablesDontNeedAsync();
        }
        return adviseOldestOpenTablesDontNeedAsync(targetBytes, DEFAULT_FADVISE_SUBMITTER);
    }

    /**
     * v7.3.3 M1-P2-04：仅在入队成功时累加 {@code bytesEnqueued} 并推进单表 {@code advisedPrefixBytes} 游标；
     * 入队失败立即中止不虚计字节，避免大表多次增量卸压时永远卡在 offset=0 重复重试同一前缀。
     */
    int adviseOldestOpenTablesDontNeedAsync(long targetBytes, FadviseSubmitter submitter) {
        if (targetBytes <= 0L || submitter == null) {
            return 0;
        }
        TableSlot[] slots = this.tableSlots;
        if (slots == null || slots.length == 0) {
            return 0;
        }
        int enqueued = adviseOldestPass(slots, targetBytes, submitter);
        if (enqueued == 0) {
            boolean anyReset = false;
            for (TableSlot slot : slots) {
                if (slot != null && slot.meta != null && slot.advisedPrefixBytes > 0L) {
                    slot.advisedPrefixBytes = 0L;
                    anyReset = true;
                }
            }
            if (anyReset) {
                enqueued = adviseOldestPass(slots, targetBytes, submitter);
            }
        }
        return enqueued;
    }

    private int adviseOldestPass(TableSlot[] slots, long targetBytes, FadviseSubmitter submitter) {
        int enqueued = 0;
        long bytesEnqueued = 0L;
        Path dir = config.directory();
        for (TableSlot slot : slots) {
            if (slot == null || slot.meta == null) {
                continue;
            }
            long remaining = targetBytes - bytesEnqueued;
            if (remaining <= 0L) {
                break;
            }
            long fileSize = Math.max(0L, slot.meta.fileSize());
            long alreadyAdvised = Math.min(fileSize, Math.max(0L, slot.advisedPrefixBytes));
            long unadvised = fileSize - alreadyAdvised;
            if (unadvised <= 0L) {
                continue;
            }
            Path path = dir.resolve(slot.meta.fileName());
            if (unadvised <= remaining) {
                boolean ok = alreadyAdvised == 0L
                        ? submitter.enqueue(path, true, 0L, fileSize)
                        : submitter.enqueue(path, false, alreadyAdvised, unadvised);
                if (!ok) {
                    break;
                }
                enqueued++;
                bytesEnqueued += unadvised;
                slot.advisedPrefixBytes = fileSize;
            } else {
                long aligned = remaining & io.tieringkv.storage.io.PosixFadviseNative.PAGE_ALIGN_MASK;
                long chunkLen = aligned > 0L ? aligned : remaining;
                chunkLen = Math.min(chunkLen, unadvised);
                boolean ok = submitter.enqueue(path, false, alreadyAdvised, chunkLen);
                if (ok) {
                    enqueued++;
                    bytesEnqueued += chunkLen;
                    slot.advisedPrefixBytes = alreadyAdvised + chunkLen;
                }
                break;
            }
        }
        return enqueued;
    }

    public ColdStorageEngine(Config config) throws IOException {
        this(config, null, null);
    }

    /** IO 优化构造（Stage 3 / ADR-0405）：按 {@link Config#coldIoMode()} 自动选择 pread 或 mmap 读取 + 有界 BlockCache。 */
    public ColdStorageEngine(
            Config config,
            BlockCache blockCache,
            IOStatistics ioStats) throws IOException {
        this(config, blockCache, ioStats, config.coldIoMode() == ColdIoOptions.ColdIoMode.MMAP);
    }

    /** IO 优化构造：显式指定 mmap / pread 读取 + BlockCache（均为可选，100% 兼容存量调用）。 */
    public ColdStorageEngine(
            Config config,
            BlockCache blockCache,
            IOStatistics ioStats,
            boolean useMmap) throws IOException {
        this.config = config;
        this.blockCache = blockCache;
        this.ioStats = ioStats;
        this.useMmap = useMmap;
        if (config.compactionRateMode() == CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE) {
            AdaptiveCompactionRateLimiter adaptive = new AdaptiveCompactionRateLimiter(
                    config.adaptiveRatePolicy(),
                    this::currentSstableCount,
                    () -> this.walFsyncP99NanosSupplier.getAsLong(),
                    this::onCompactionThrottled);
            adaptive.setRateChangeListener(rate -> {
                DoubleConsumer listener = this.compactionRateChangeListener;
                if (listener != null) {
                    listener.accept(rate);
                }
            });
            adaptive.setBrakeListener(() -> {
                Runnable listener = this.adaptiveBrakeListener;
                if (listener != null) {
                    listener.run();
                }
            });
            if (ioStats != null && Runtime.getRuntime().availableProcessors() <= 1) {
                final java.util.concurrent.atomic.AtomicLong lastObservedReads =
                        new java.util.concurrent.atomic.AtomicLong();
                adaptive.setForegroundReadBusySupplier(() -> {
                    long cur = ioStats.readCount();
                    long prev = lastObservedReads.getAndSet(cur);
                    return (cur - prev) >= 8L;
                });
            }
            this.adaptiveRateLimiter = adaptive;
            this.compactionRateLimiter = adaptive;
        } else if (config.compactionRateMode() == CompactionRateLimitOptions.CompactionRateMode.STATIC) {
            this.adaptiveRateLimiter = null;
            this.compactionRateLimiter = CompactionRateLimiter.ofMbps(
                    config.compactionRateLimitMbps(), this::onCompactionThrottled);
        } else {
            this.adaptiveRateLimiter = null;
            this.compactionRateLimiter = null;
        }
        Files.createDirectories(config.directory());
        Manifest.ManifestState manifestState = Manifest.readState(config.directory());
        this.clearEpoch = manifestState.clearEpoch();
        List<SSTableMeta> loaded = manifestState.tables();
        tables.addAll(loaded);
        // v7.3.3 M1-P2-05：从 Manifest v3 回填每表墓碑计数，重启后保留墓碑回收触发与精确元数据活键估算
        for (SSTableMeta meta : loaded) {
            tableTombstoneCounts.put(meta.id(), Math.max(0L, meta.tombstoneCount()));
        }
        syncTableSlotsLocked();
        refreshHasColdDataLocked();
        nextTableId = loaded.stream().mapToLong(SSTableMeta::id).max().orElse(0) + 1;
        this.startupOrphansCleaned = sweepOrphanFilesOnStartup(config.directory(), loaded);
        this.compactionManager = new CompactionManager(this);
        if (ioStats != null) {
            ioStats.setMappedBytes(useMmap ? totalColdDiskBytes : 0L);
        }
        // Stage 3 / ADR-0405 懒加载启动：严禁构造期全扫所有 .sst Data Block，仅按 O(tables) 元数据估算初始活键数
        long approxEntries = 0L;
        long approxTombstones = 0L;
        for (SSTableMeta meta : loaded) {
            approxEntries += meta.entryCount();
            approxTombstones += Math.max(0L, meta.tombstoneCount());
        }
        this.liveCountCache = Math.max(0L, approxEntries - approxTombstones);
        this.liveCountKnown = true;
        this.liveCountDirty = !loaded.isEmpty();
        startLiveCountRefresher();
    }

    /** 当前实际生效的冷盘 I/O 模式（pread 或 mmap）。 */
    public ColdIoOptions.ColdIoMode activeColdIoMode() {
        return useMmap ? ColdIoOptions.ColdIoMode.MMAP : ColdIoOptions.ColdIoMode.PREAD;
    }

    /** 当前生效的 Linux {@code posix_fadvise} 页缓存提示策略。 */
    public ColdIoOptions.ColdFadviseMode coldFadviseMode() {
        return config.coldFadviseMode();
    }

    /** 当前活跃 SSTable 总磁盘字节数（O(1) 无锁）。 */
    public long totalDiskBytes() {
        return totalColdDiskBytes;
    }

    /** 当前已打开的 SSTableReader 数量（供懒加载启动与测试诊断）。 */
    public int openReaderCount() {
        return readers.size();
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
        while (true) {
            final TableSlot[] slots;
            int stripe = readStripeIndex();
            long stamp = lockReadStripe(stripe);
            try {
                KeyValueEntry memEntry = lookupPendingLocked(key);
                if (memEntry != null) {
                    return memEntry.isLive(now)
                            ? pendingMapper.apply(memEntry.value())
                            : notFound;
                }
                slots = this.tableSlots;
            } finally {
                unlockReadStripe(stripe, stamp);
            }
            // 已释放 L4 读锁：按 tableSlots 由新到旧无锁扫描，仅在命中范围围栏的表上做单次 CAS Pin，
            // 彻底消除 10–400ms 磁盘 FileRead 持 L4 读锁引发的写条带车队阻塞！
            boolean needRetry = false;
            for (int i = slots.length - 1; i >= 0; i--) {
                TableSlot slot = slots[i];
                if (!inKeyRange(slot.meta, key)) {
                    rangePrunedTables.increment();
                    continue;
                }
                if (!slot.tryPin()) {
                    needRetry = true;
                    break;
                }
                try {
                    SSTableReader reader = slot.getOrOpenReader(this);
                    Object found = blockCache == null
                            ? readLiveValueNoCache(slot.meta, reader, key, now, copier)
                            : readLiveValueWithCache(slot.meta, reader, key, now, copier);
                    if (found == Block.ENTRY_NOT_LIVE) {
                        return notFound;
                    }
                    if (found != null) {
                        return (R) found;
                    }
                } finally {
                    slot.unpin(this);
                }
            }
            if (!needRetry || closed) {
                return notFound;
            }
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
    /**
     * 自适应事件循环冷缓存内联探针开关（Stage 3 / ADR-0405）：
     * 在均匀随机冷盘扫描（BlockCache 命中率 &lt; 15%）场景下关闭事件循环上的重复 Bloom/Index 探测，
     * 避免对 85%+ 必走磁盘的请求在事件循环与分片线程间做双倍元数据扫描；
     * 每 512 次冷缓存访问自动滑窗重评，工作负载切回热 Zipf 时毫秒级自动恢复内联直出。
     */
    private static final long INLINE_PROBE_EVAL_WINDOW = 512L;
    private volatile boolean inlineColdProbeEnabled = true;
    private final java.util.concurrent.atomic.AtomicLong inlineProbeLastTotal = new java.util.concurrent.atomic.AtomicLong();
    private volatile long inlineProbeLastHits;
    /** Stage 3.5 / ADR-0406 P0：32 KiB 无锁二次命中看门器（低命中冷扫期放行 100% 二次命中热点块、旁路 ~90%+ 一次性随机扫块）。 */
    private final ColdReadDoorkeeper coldReadDoorkeeper = new ColdReadDoorkeeper();

    private void maybeUpdateInlineProbePolicy() {
        if (blockCache == null) {
            return;
        }
        io.tieringkv.cache.block.CacheStatistics stats = blockCache.statistics();
        long hits = stats.hits();
        long total = hits + stats.misses();
        long prevTotal = inlineProbeLastTotal.get();
        if (total - prevTotal < INLINE_PROBE_EVAL_WINDOW) {
            return;
        }
        if (inlineProbeLastTotal.compareAndSet(prevTotal, total)) {
            long windowTotal = total - prevTotal;
            long windowHits = hits - inlineProbeLastHits;
            inlineProbeLastHits = hits;
            inlineColdProbeEnabled = windowTotal <= 0L || (windowHits * 100L >= windowTotal * 15L);
        }
    }

    public Object tryReadCachedLiveValue(byte[] key,
                                         Function<byte[], ?> pendingMapper,
                                         ColdValueCopier<?> copier,
                                         Object notFound) {
        long now = System.currentTimeMillis();
        final TableSlot[] slots;
        int stripe = readStripeIndex();
        long stamp = tryLockReadStripe(stripe);
        if (stamp == 0L) {
            return NEEDS_ASYNC_IO;
        }
        try {
            KeyValueEntry memEntry = lookupPendingLocked(key);
            if (memEntry != null) {
                return memEntry.isLive(now)
                        ? pendingMapper.apply(memEntry.value())
                        : notFound;
            }
            slots = this.tableSlots;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
        if (slots.length == 0) {
            return notFound;
        }
        if (blockCache == null || !inlineColdProbeEnabled || blockCache.usedBytes() == 0L) {
            return NEEDS_ASYNC_IO;
        }
        for (int i = slots.length - 1; i >= 0; i--) {
            TableSlot slot = slots[i];
            if (!inKeyRange(slot.meta, key)) {
                rangePrunedTables.increment();
                continue;
            }
            if (!slot.tryPin()) {
                return NEEDS_ASYNC_IO;
            }
            try {
                SSTableReader reader = slot.reader;
                if (reader == null) {
                    return NEEDS_ASYNC_IO;
                }
                if (!reader.mightContain(key)) {
                    continue;
                }
                int blockIdx = reader.locateBlockIndex(key);
                long tableId = slot.meta.id();
                long blockOffset = reader.blockOffsetAt(blockIdx);
                Object cached = blockCache.tryQueryReadOnly(
                        tableId,
                        blockOffset,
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
            } finally {
                slot.unpin(this);
            }
        }
        return notFound;
    }

    /**
     * 读取存活条目（TD-086）：与 {@link #get} 的可见性一致，但保留 TTL 等元数据，
     * 供上层把冷层数据回填热层时还原过期时间。
     *
     * @return 存活条目；不存在、已删除或已过期返回 null
     */
    public KeyValueEntry entry(byte[] key) {
        long now = System.currentTimeMillis();
        KeyValueEntry entry = findEntry(key);
        // 首个命中的条目决定结果：tombstone/过期视为不存在（不再查旧表）
        return entry != null && entry.isLive(now) ? entry : null;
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

    /** 后台校正：单线程、串行、失败保留上一次有效快照；冷盘 > 4 MiB 时走 O(tables) 元数据估算严禁每秒全盘扫块。 */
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
                    if (totalColdDiskBytes > EXACT_LIVE_COUNT_MAX_DISK_BYTES) {
                        refreshLiveCountFromMetadata();
                    } else {
                        refreshLiveCount();
                    }
                } catch (RuntimeException ex) {
                    // 保留旧快照，下个周期重试
                }
            }
        }, "cold-live-count-refresher");
        thread.setDaemon(true);
        this.liveCountRefresher = thread;
        thread.start();
    }

    /** O(tables) 零磁盘 I/O 活键数估算：供大冷盘后台周期刷新，避免 1C1G 每秒全扫数百 MiB 数据块。 */
    private void refreshLiveCountFromMetadata() {
        long now = System.currentTimeMillis();
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            long total = 0L;
            long tombstones = 0L;
            for (SSTableMeta meta : tables) {
                total += meta.entryCount();
                tombstones += tableTombstoneCounts.getOrDefault(meta.id(), 0L);
            }
            for (KeyValueEntry entry : pending.values()) {
                if (entry.isLive(now)) {
                    total++;
                }
            }
            long unshadowedFlushingTombstones = 0L;
            if (flushingPending != null) {
                for (Map.Entry<ByteBuffer, KeyValueEntry> entry : flushingPending.entrySet()) {
                    if (!pending.containsKey(entry.getKey())) {
                        KeyValueEntry val = entry.getValue();
                        if (val.isLive(now)) {
                            total++;
                        } else if (val.deleted()) {
                            unshadowedFlushingTombstones++;
                        }
                    }
                }
            }
            liveCountCache = Math.max(0L, total - tombstones - pendingTombstoneCount - unshadowedFlushingTombstones);
            liveCountDirty = false;
            liveCountKnown = true;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    private void invalidateLiveCount() {
        liveCountDirty = true;
    }

    /** 统一两代 pending 查表顺序：pending（最新）→ flushingPending（冻结刷盘中）。 */
    private KeyValueEntry lookupPendingLocked(byte[] key) {
        boolean hasPending = !pending.isEmpty();
        boolean hasFlushing = flushingPending != null && !flushingPending.isEmpty();
        if (!hasPending && !hasFlushing) {
            return null;
        }
        ByteBuffer wrapped = Keys.wrap(key);
        if (hasPending) {
            KeyValueEntry pendingEntry = pending.get(wrapped);
            if (pendingEntry != null) {
                return pendingEntry;
            }
        }
        if (hasFlushing) {
            return flushingPending.get(wrapped);
        }
        return null;
    }

    private KeyValueEntry findEntry(byte[] key) {
        while (true) {
            final TableSlot[] slots;
            int stripe = readStripeIndex();
            long stamp = lockReadStripe(stripe);
            try {
                KeyValueEntry memEntry = lookupPendingLocked(key);
                if (memEntry != null) {
                    return memEntry;
                }
                slots = this.tableSlots;
            } finally {
                unlockReadStripe(stripe, stamp);
            }
            boolean needRetry = false;
            for (int i = slots.length - 1; i >= 0; i--) {
                TableSlot slot = slots[i];
                if (!inKeyRange(slot.meta, key)) {
                    rangePrunedTables.increment();
                    continue;
                }
                if (!slot.tryPin()) {
                    needRetry = true;
                    break;
                }
                try {
                    SSTableReader reader = slot.getOrOpenReader(this);
                    KeyValueEntry entry = blockCache == null
                            ? readEntry(slot.meta, reader, key)
                            : readEntryWithCache(slot.meta, reader, key);
                    if (entry != null) {
                        return entry;
                    }
                } finally {
                    slot.unpin(this);
                }
            }
            if (!needRetry || closed) {
                return null;
            }
        }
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
        boolean needFlush = false;
        boolean shouldCompact = false;
        long[] stamps = lockAllWriteStripes();
        try {
            ensureOpen();
            KeyValueEntry prev = pending.put(Keys.wrap(entry.key()), entry);
            if (prev != null) {
                pendingBytes = Math.max(0L, pendingBytes - prev.size());
                if (prev.deleted()) {
                    pendingTombstoneCount = Math.max(0L, pendingTombstoneCount - 1L);
                }
            }
            pendingBytes += entry.size();
            if (entry.deleted()) {
                pendingTombstoneCount++;
            }
            this.hasColdData = true;
            invalidateLiveCount();
            boolean flushForSize = pendingBytes >= config.pendingThresholdBytes();
            boolean flushForTombstones = !flushForSize
                    && !compacting.get()
                    && pendingTombstoneCount > 0L
                    && needsTombstoneCompactionLocked();
            if (flushForSize || flushForTombstones) {
                needFlush = true;
            } else if (!compacting.get() && needsTombstoneCompactionLocked()) {
                shouldCompact = true;
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
        // 严格遵守 L3.5(persistLock) -> L4(rwStripes) 无环锁序：释放 L4.W 后再进 L3.5 刷盘
        if (needFlush) {
            persistLock.lock();
            try {
                shouldCompact = flushPendingUnderPersistLock(true) || shouldCompact;
            } finally {
                persistLock.unlock();
            }
        }
        if (shouldCompact && !closing) {
            triggerCompactionAfterUnlock();
        }
    }

    @Override
    public void delete(byte[] key) {
        put(KeyValueEntry.tombstone(key, System.currentTimeMillis(), System.nanoTime()));
    }

    /** 快照迭代（pending → flushingPending → 所有表，最新优先），过滤 tombstone 与过期；懒加载打开文件移至 L4 锁外。 */
    public StorageIterator iterator() {
        long now = System.currentTimeMillis();
        final List<KeyValueEntry> pendingSnapshot;
        final List<KeyValueEntry> flushingSnapshot;
        final List<TableSlot> pinnedSlots;
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            pendingSnapshot = new ArrayList<>(pending.values());
            flushingSnapshot = (flushingPending != null && !flushingPending.isEmpty())
                    ? new ArrayList<>(flushingPending.values())
                    : null;
            TableSlot[] slots = this.tableSlots;
            pinnedSlots = new ArrayList<>(slots.length);
            for (TableSlot slot : slots) {
                if (slot.tryPinExternal()) {
                    pinnedSlots.add(slot);
                }
            }
        } finally {
            unlockReadStripe(stripe, stamp);
        }
        List<MergingIterator.Source> sources = new ArrayList<>(pinnedSlots.size() + 2);
        int priority = pinnedSlots.size() + 2;
        sources.add(new MergingIterator.Source(
                new MergingIterator.ListIterator(pendingSnapshot), priority));
        if (flushingSnapshot != null) {
            sources.add(new MergingIterator.Source(
                    new MergingIterator.ListIterator(flushingSnapshot), pinnedSlots.size() + 1));
        }
        try {
            for (int i = pinnedSlots.size() - 1; i >= 0; i--) {
                TableSlot slot = pinnedSlots.get(i);
                try {
                    sources.add(new MergingIterator.Source(slot.getOrOpenReader(this).iterator(), i));
                } catch (IOException e) {
                    throw new ColdCorruptionException(
                            "iterate " + slot.meta.fileName() + " failed: " + e.getMessage());
                }
            }
            MergingIterator merged = new MergingIterator(sources);
            return new FilteringIterator(merged, now, () -> releaseExternalPins(pinnedSlots));
        } catch (RuntimeException e) {
            releaseExternalPins(pinnedSlots);
            throw e;
        }
    }

    /** 直接把有序快照写成新表（FlushManager 用）；表内键唯一、升序。磁盘写/fsync 移出 L4，合并在释放全部锁后触发。 */
    public SSTableMeta writeTable(List<KeyValueEntry> entries) throws IOException {
        SSTableMeta meta = null;
        boolean shouldCompact = false;
        persistLock.lock();
        try {
            // Wave 11D 浸泡证伪加固：先将较早的 pending（含历史 cold.delete 墓碑）落盘为更旧 SSTable，
            // 再写入本次新表，彻底杜绝旧 pending 墓碑或旧值反向遮蔽新写入 SSTable（时间倒流丢活键）
            flushPendingUnderPersistLock(false);

            final long reservedTableId;
            final long capturedClearEpoch;
            final List<SSTableMeta> candidateTables;
            long[] p1Stamps = lockAllWriteStripes();
            try {
                ensureOpen();
                reservedTableId = this.nextTableId++;
                capturedClearEpoch = this.clearEpoch;
                candidateTables = new ArrayList<>(this.tables.size() + 1);
                candidateTables.addAll(this.tables);
            } finally {
                unlockAllWriteStripes(p1Stamps);
            }

            long writtenTombstones;
            boolean manifestCommitted = false;
            try {
                // WRITE_SCAN 模式保留刚刷盘热 L0 表的内核可回收页缓存（高时间局部性且 pread 零 VmRSS 计费），
                // 仅在 Compaction 归并写与 DiskIterator 顺序扫时驱逐页缓存；ALWAYS（--profile=compact）则全量即时驱逐。
                ColdIoOptions.ColdFadviseMode flushFadvise =
                        config.coldFadviseMode() == ColdIoOptions.ColdFadviseMode.ALWAYS
                                ? ColdIoOptions.ColdFadviseMode.ALWAYS
                                : ColdIoOptions.ColdFadviseMode.OFF;
                try (SSTableWriter writer = new SSTableWriter(config.directory(), reservedTableId,
                        Math.max(1, entries.size()), config.bloomBitsPerKey(),
                        config.blockTargetBytes(), config.formatOptions(),
                        null, flushFadvise)) {
                    for (KeyValueEntry entry : entries) {
                        writer.writeEntry(entry);
                    }
                    meta = writer.finish();
                    writtenTombstones = writer.tombstoneCount();
                }
                Runnable hook = this.beforeFlushManifestHookForTest;
                if (hook != null) {
                    hook.run();
                }
                candidateTables.add(meta);
                try {
                    // v7.3.3 M1-P1-07：严格先写 Manifest 落盘，成功后再提交内存状态；失败则立即清理未入账新 .sst
                    Manifest.write(config.directory(), capturedClearEpoch, candidateTables);
                    manifestCommitted = true;
                } catch (IOException e) {
                    OpsStructuredLog.error(LOG, OpsEventCode.STORAGE_MANIFEST_COMMIT_FAIL, e,
                            "Manifest commit failed during flush",
                            "phase", "flush", "tables", candidateTables.size());
                    deleteQuietly(meta.path(config.directory()));
                    throw e;
                }
                long[] p3Stamps = lockAllWriteStripes();
                try {
                    this.nextTableId = Math.max(this.nextTableId, meta.id() + 1);
                    this.tables.add(meta);
                    this.tableTombstoneCounts.put(meta.id(), writtenTombstones);
                    syncTableSlotsLocked();
                    this.hasColdData = true;
                    invalidateLiveCount();
                    shouldCompact = this.tables.size() >= config.compactionThreshold()
                            || needsTombstoneCompactionLocked();
                } finally {
                    unlockAllWriteStripes(p3Stamps);
                }
            } catch (Throwable failure) {
                if (!manifestCommitted) {
                    if (meta != null) {
                        deleteQuietly(meta.path(config.directory()));
                    } else {
                        deleteQuietly(sstablePathForId(reservedTableId));
                    }
                }
                throw failure;
            }
        } finally {
            persistLock.unlock();
        }
        if (shouldCompact && !closing) {
            triggerCompactionAfterUnlock();
        }
        return meta;
    }

    /**
     * 阈值合并（Wave 11D 3 阶段 Pin → 锁外限速 I/O → 重加锁原子安装）：
     * 全程绝不在持有 {@code rwStripes} 写锁期间执行磁盘合并或令牌桶休眠。
     */
    public boolean compactIfNeeded() {
        try {
            return executeCompaction(CompactionMode.IF_NEEDED, null) != null;
        } catch (IOException e) {
            OpsStructuredLog.error(LOG, OpsEventCode.STORAGE_COMPACTION_FAIL, e,
                    "Cold SSTable compaction failed", "mode", "IF_NEEDED");
            throw new ColdCorruptionException("compaction failed: " + e.getMessage());
        }
    }

    /** 全量合并（Wave 11D 3 阶段无锁 I/O）。 */
    public SSTableMeta compactAll() throws IOException {
        try {
            return executeCompaction(CompactionMode.ALL, null);
        } catch (IOException e) {
            OpsStructuredLog.error(LOG, OpsEventCode.STORAGE_COMPACTION_FAIL, e,
                    "Cold SSTable compaction failed", "mode", "ALL");
            throw e;
        }
    }

    /** Leveled compaction（ADR-0323 + Wave 11D 3 阶段无锁 I/O）：合并 nextMergeLevel 与下一级表。 */
    public SSTableMeta compactLeveled(LeveledCompaction leveled)
            throws IOException {
        if (leveled == null) {
            throw new IllegalArgumentException(
                    "leveled compaction required");
        }
        return executeCompaction(CompactionMode.LEVELED, leveled);
    }

    private final java.util.concurrent.atomic.AtomicLong tablesSnapshotCalls =
            new java.util.concurrent.atomic.AtomicLong();

    /** 冷层 pending 条目数（O(1)，含刷盘中冻结代，供观测用）。 */
    public int pendingCount() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return pending.size() + (flushingPending == null ? 0 : flushingPending.size());
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 冷层 pending 字节数（O(1)，含刷盘中冻结代，供观测用）。 */
    public long pendingByteSize() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            return pendingBytes + flushingPendingBytes;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 冷层是否持有任何待刷条目或 SSTable（O(1) 无锁 volatile 读，零 StampedLock 争用）。 */
    public boolean hasColdData() {
        return hasColdData;
    }

    private void refreshHasColdDataLocked() {
        this.hasColdData = !pending.isEmpty()
                || (flushingPending != null && !flushingPending.isEmpty())
                || !tables.isEmpty();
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

    private static List<SSTableMeta> buildCompactedTablesList(
            List<SSTableMeta> currentTables,
            List<SSTableMeta> inputs,
            SSTableMeta effectiveOutput) {
        Set<Long> inputIds = new HashSet<>(inputs.size() * 2);
        for (SSTableMeta input : inputs) {
            inputIds.add(input.id());
        }
        int maxInputIndex = -1;
        for (int i = 0; i < currentTables.size(); i++) {
            if (inputIds.contains(currentTables.get(i).id())) {
                maxInputIndex = i;
            }
        }
        List<SSTableMeta> nextTables = new ArrayList<>(currentTables.size() - inputIds.size() + 1);
        boolean inserted = false;
        for (int i = 0; i < currentTables.size(); i++) {
            SSTableMeta existing = currentTables.get(i);
            if (!inputIds.contains(existing.id())) {
                if (!inserted && i > maxInputIndex) {
                    nextTables.add(effectiveOutput);
                    inserted = true;
                }
                nextTables.add(existing);
            }
        }
        if (!inserted) {
            nextTables.add(effectiveOutput);
        }
        return nextTables;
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

    private enum CompactionMode {
        IF_NEEDED,
        ALL,
        LEVELED
    }

    private record CompactionPlan(
            List<SSTableMeta> inputs,
            List<TableSlot> pinnedSlots,
            long outputId,
            long capturedClearEpoch,
            boolean dropTombstones,
            LeveledCompaction leveled,
            int leveledFrom,
            List<SSTableMeta> leveledOlderTarget) {
    }

    private void triggerCompactionAfterUnlock() {
        Runnable asyncTrigger = this.compactionTrigger;
        if (asyncTrigger != null) {
            asyncTrigger.run();
        } else {
            compactIfNeeded();
        }
    }

    private void triggerAsyncCompactionIfConfigured() {
        Runnable asyncTrigger = this.compactionTrigger;
        if (asyncTrigger != null && !closing && !closed) {
            asyncTrigger.run();
        }
    }

    private void flushPendingForTombstoneCompactionIfNeeded(CompactionMode mode) {
        if (mode != CompactionMode.IF_NEEDED || closing || closed) {
            return;
        }
        boolean needPreFlush;
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            needPreFlush = !closing && !closed
                    && !compacting.get()
                    && pendingTombstoneCount > 0L
                    && needsTombstoneCompactionLocked();
        } finally {
            unlockReadStripe(stripe, stamp);
        }
        if (!needPreFlush) {
            return;
        }
        persistLock.lock();
        try {
            if (!closing && !closed && !compacting.get()) {
                flushPendingUnderPersistLock(true);
            }
        } finally {
            persistLock.unlock();
        }
    }

    /**
     * 3 阶段无锁 Compaction 协议（Wave 11D / ADR-0402 + D1-A 缩锁）：
     * <ol>
     *   <li>前置墓碑刷盘（如需要）：在进入 Phase 1 {@code L4.W} 之前经 {@code L3.5} 落盘；</li>
     *   <li>Phase 1（微秒级 L4 写锁）：单飞 CAS、快照输入表、预留 {@code outputId}、递增 {@code readerPins} 防并发删除；</li>
     *   <li>Phase 2（零锁零 {@code synchronized}）：执行 {@link CompactionTask} 与 64 KiB 令牌桶限速写盘；</li>
     *   <li>Phase 3（L3.5 串行，Manifest.write / BlockCache.invalidate / 无 Pin 旧表删除全移出 L4.W）：
     *       校验 {@code !closed && !closing && clearEpoch 匹配 && allInputsPresent} 后在 L4 外持久化 Manifest；
     *       一旦 {@code manifestCommitted = true}，随后微秒级 L4.W 无条件提交内存 {@code tables} 保盘内一致；
     *       任一失效/取消/异常均在 {@code finally} 删除未入账新 {@code .sst} 防孤儿文件泄漏（红线 1）。</li>
     * </ol>
     */
    private SSTableMeta executeCompaction(CompactionMode mode, LeveledCompaction leveled) throws IOException {
        flushPendingForTombstoneCompactionIfNeeded(mode);
        CompactionPlan plan = prepareCompactionPlan(mode, leveled);
        if (plan == null) {
            return null;
        }
        long startedAt = System.nanoTime();
        SSTableMeta output = null;
        SSTableMeta committedOutput = null;
        boolean manifestCommitted = false;
        boolean installed = false;
        boolean pinsReleased = false;
        boolean needRetrigger = false;
        try {
            if (adaptiveRateLimiter != null) {
                adaptiveRateLimiter.evaluateNow();
            }
            CompactionTask task = new CompactionTask(
                    config,
                    plan.inputs(),
                    plan.outputId(),
                    plan.dropTombstones(),
                    compactionRateLimiter,
                    this::isClosingOrClosed);
            output = task.run();
            long outputTombstones = task.lastOutputTombstoneCount();

            // 脱离可中断 Phase 2，避免停机 interrupt 误伤 Phase 3 的 Manifest.write FileChannel
            activeCompactionThread = null;
            boolean phase2Interrupted = Thread.interrupted();
            try {
                if (phase2Interrupted || closing || closed) {
                    return null;
                }
                persistLock.lock();
                try {
                    final List<SSTableMeta> nextTables;
                    final SSTableMeta effectiveOutput;
                    final long effectiveTombstones;
                    final long capturedEpochForManifest;
                    final boolean canCommit;
                    int stripe = readStripeIndex();
                    long checkStamp = lockReadStripe(stripe);
                    try {
                        canCommit = !closed && !closing
                                && this.clearEpoch == plan.capturedClearEpoch()
                                && allInputsPresentLocked(plan.inputs());
                        if (canCommit) {
                            effectiveTombstones = Math.max(Math.max(0L, outputTombstones), output.tombstoneCount());
                            effectiveOutput = output.tombstoneCount() == effectiveTombstones
                                    ? output
                                    : output.withTombstoneCount(effectiveTombstones);
                            nextTables = buildCompactedTablesList(this.tables, plan.inputs(), effectiveOutput);
                            capturedEpochForManifest = this.clearEpoch;
                        } else {
                            effectiveTombstones = 0L;
                            effectiveOutput = null;
                            nextTables = null;
                            capturedEpochForManifest = 0L;
                        }
                    } finally {
                        unlockReadStripe(stripe, checkStamp);
                    }

                    if (canCommit) {
                        // Phase 3b（已释放 L4，仅持 L3.5）：锁外持久化 Manifest（S-4 移出 L4.W）
                        try {
                            Manifest.write(config.directory(), capturedEpochForManifest, nextTables);
                            manifestCommitted = true;
                        } catch (IOException e) {
                            OpsStructuredLog.error(LOG, OpsEventCode.STORAGE_MANIFEST_COMMIT_FAIL, e,
                                    "Manifest commit failed during compaction",
                                    "phase", "compaction", "tables", nextTables.size());
                            throw e;
                        }

                        // Phase 3c（微秒级 L4.W）：一旦 manifestCommitted = true，无条件提交内存 tables 保盘内一致
                        List<TableSlot> immediateReclaim = new ArrayList<>(plan.pinnedSlots().size());
                        long[] installStamps = lockAllWriteStripes();
                        try {
                            this.tables.clear();
                            this.tables.addAll(nextTables);
                            for (SSTableMeta input : plan.inputs()) {
                                this.tableTombstoneCounts.remove(input.id());
                            }
                            this.tableTombstoneCounts.put(effectiveOutput.id(), effectiveTombstones);
                            this.nextTableId = Math.max(this.nextTableId, effectiveOutput.id() + 1);
                            syncTableSlotsLocked();
                            refreshHasColdDataLocked();

                            // 先释放本次 Compaction 自身的外部 Pin，再下线引擎引用；仅当全部读者与外部 Pin 归零才立即锁外删盘
                            for (TableSlot inputSlot : plan.pinnedSlots()) {
                                inputSlot.markRetiredForDelete();
                                this.retiredSlots.add(inputSlot);
                                inputSlot.unpinExternalDeferReclaim();
                                if (inputSlot.dropEngineRef() == 0) {
                                    this.retiredSlots.remove(inputSlot);
                                    immediateReclaim.add(inputSlot);
                                }
                            }
                            pinsReleased = true;

                            if (plan.leveled() != null) {
                                plan.leveled().promoteMerged(
                                        plan.leveledFrom(), plan.leveledOlderTarget(), effectiveOutput);
                            }
                            // 全量去重合并收口为单表时，output.entryCount() 即精确活键数，零额外磁盘 I/O 校准快照
                            if (plan.dropTombstones()
                                    && this.tables.size() == 1
                                    && this.pending.isEmpty()
                                    && this.flushingPending == null) {
                                liveCountCache = effectiveOutput.entryCount();
                                liveCountDirty = false;
                                liveCountKnown = true;
                            }
                            committedOutput = effectiveOutput;
                            installed = true;
                            needRetrigger = !closing && !closed
                                    && (this.tables.size() >= config.compactionThreshold()
                                            || needsTombstoneCompactionLocked());
                        } finally {
                            unlockAllWriteStripes(installStamps);
                        }

                        // Phase 3d（已释放 L4，仍在 L3.5 内）：锁外失效 BlockCache 与关闭删除无引用旧表
                        if (blockCache != null) {
                            for (SSTableMeta input : plan.inputs()) {
                                blockCache.invalidate(input.id());
                            }
                        }
                        for (TableSlot slot : immediateReclaim) {
                            reclaimSlot(slot);
                        }
                        cleanupRetiredSlots();
                        compacting.set(false);
                    } else {
                        releaseExternalPins(plan.pinnedSlots());
                        pinsReleased = true;
                        cleanupRetiredSlots();
                        compacting.set(false);
                    }
                } finally {
                    persistLock.unlock();
                }

                if (installed) {
                    notifyCompaction(plan.inputs(), committedOutput, System.nanoTime() - startedAt);
                    if (needRetrigger) {
                        triggerAsyncCompactionIfConfigured();
                    }
                    return committedOutput;
                }
                return null;
            } finally {
                if (phase2Interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (CompactionCancelledException cancelled) {
            return null;
        } finally {
            // ADR-0405（根治 Wave11D 中断抖动 #4）：暂存并清除中断位，确保 Phase 3 残表删除与 Pin 释放绝不被陈旧中断干扰
            boolean wasInterrupted = Thread.interrupted();
            try {
                // 红线 1：仅在 Manifest 尚未提交时物理删除新 .sst，既防孤儿文件泄漏又防误删已提交输出表
                if (!manifestCommitted && output != null) {
                    deleteQuietly(output.path(config.directory()));
                }
                if (!pinsReleased) {
                    releaseExternalPins(plan.pinnedSlots());
                    cleanupRetiredSlots();
                }
                activeCompactionThread = null;
                compacting.set(false);
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private CompactionPlan prepareCompactionPlan(CompactionMode mode, LeveledCompaction leveled) {
        if (closing || closed) {
            return null;
        }
        long[] stamps = lockAllWriteStripes();
        try {
            if (closing || closed) {
                return null;
            }
            if (!compacting.compareAndSet(false, true)) {
                return null;
            }
            boolean handedOff = false;
            try {
                final List<SSTableMeta> inputs;
                final boolean dropTombstones;
                int leveledFrom = -1;
                List<SSTableMeta> olderTarget = List.of();
                if (mode == CompactionMode.LEVELED) {
                    int from = leveled.nextMergeLevel();
                    if (from < 0) {
                        return null;
                    }
                    olderTarget = leveled.tablesAt(from + 1);
                    List<SSTableMeta> newerSource = leveled.tablesAt(from);
                    List<SSTableMeta> combined = new ArrayList<>(olderTarget.size() + newerSource.size());
                    // MergingIterator 优先级高者胜：必须将更旧的 from+1 层放在前面、更新的 from 层放在后面（v6.5.1 P1-04）
                    combined.addAll(olderTarget);
                    combined.addAll(newerSource);
                    if (combined.size() < 2) {
                        return null;
                    }
                    boolean hasDeeperLevels = false;
                    for (int lvl = from + 2; lvl <= leveled.maxLevel(); lvl++) {
                        if (!leveled.tablesAt(lvl).isEmpty()) {
                            hasDeeperLevels = true;
                            break;
                        }
                    }
                    inputs = List.copyOf(combined);
                    dropTombstones = !hasDeeperLevels;
                    leveledFrom = from;
                } else {
                    boolean tombstoneTriggered = mode == CompactionMode.IF_NEEDED
                            && needsTombstoneCompactionLocked();
                    if (mode == CompactionMode.IF_NEEDED
                            && tables.size() < config.compactionThreshold()
                            && !tombstoneTriggered) {
                        return null;
                    }
                    if (tables.size() < 2 && !(tombstoneTriggered && tables.size() == 1)) {
                        return null;
                    }
                    if (mode == CompactionMode.IF_NEEDED
                            && !tombstoneTriggered
                            && tables.size() < Math.max(16, config.compactionThreshold() * 4)) {
                        // Stage 3 通用尺寸分层选择（Size-Tiered / Universal Compaction Size-Ratio）：
                        // 当已凑足阈值批次的较新小表且更老表显著大于当前批次平均尺寸（>= 2×，已属更深 L1 层）时，
                        // 仅合并较新小表并保留墓碑（dropTombstones=false），彻底消除 O(N^2) 大底表反复重写与 1C CPU 争抢；
                        // 墓碑触发或全层尺寸均衡时执行全量合并（dropTombstones=true）。
                        int n = tables.size();
                        int threshold = config.compactionThreshold();
                        int start = n - 1;
                        long subsetBytes = Math.max(1L, tables.get(start).fileSize());
                        while (start > 0) {
                            SSTableMeta older = tables.get(start - 1);
                            long olderBytes = Math.max(1L, older.fileSize());
                            int picked = n - start;
                            if (picked < 2) {
                                start--;
                                subsetBytes += olderBytes;
                                continue;
                            }
                            if (picked >= threshold && olderBytes * picked >= subsetBytes * 2L) {
                                break;
                            }
                            if (olderBytes <= subsetBytes) {
                                start--;
                                subsetBytes += olderBytes;
                            } else {
                                break;
                            }
                        }
                        inputs = List.copyOf(tables.subList(start, n));
                        dropTombstones = (start == 0);
                    } else {
                        inputs = List.copyOf(tables);
                        dropTombstones = true;
                    }
                }
                long outputId = nextTableId++;
                long capturedClearEpoch = this.clearEpoch;
                TableSlot[] currentSlots = this.tableSlots;
                Map<Long, TableSlot> slotById = new HashMap<>(currentSlots.length * 2);
                for (TableSlot slot : currentSlots) {
                    slotById.put(slot.meta.id(), slot);
                }
                List<TableSlot> pinnedSlots = new ArrayList<>(inputs.size());
                for (SSTableMeta input : inputs) {
                    TableSlot slot = slotById.get(input.id());
                    if (slot != null && slot.tryPinExternal()) {
                        pinnedSlots.add(slot);
                    }
                }
                activeCompactionThread = Thread.currentThread();
                handedOff = true;
                return new CompactionPlan(
                        inputs, pinnedSlots, outputId, capturedClearEpoch, dropTombstones,
                        leveled, leveledFrom, olderTarget);
            } finally {
                if (!handedOff) {
                    compacting.set(false);
                }
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    private boolean allInputsPresentLocked(List<SSTableMeta> inputs) {
        if (tables.size() < inputs.size()) {
            return false;
        }
        Set<Long> liveIds = new HashSet<>(tables.size() * 2);
        for (SSTableMeta table : tables) {
            liveIds.add(table.id());
        }
        for (SSTableMeta input : inputs) {
            if (!liveIds.contains(input.id())) {
                return false;
            }
        }
        return true;
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 启动孤儿清扫逻辑兜底
        }
    }

    private Path sstablePathForId(long id) {
        return config.directory().resolve(String.format("%08d.sst", id));
    }

    /** 同步将内存中暂存缓冲刷盘为持久化 SSTable 与 Manifest（N1-B 物理快照使用）；磁盘 I/O 与合并均在 L4 锁外执行。 */
    public void flushPending() {
        boolean shouldCompact;
        persistLock.lock();
        try {
            shouldCompact = flushPendingUnderPersistLock(false);
        } finally {
            persistLock.unlock();
        }
        if (shouldCompact && !closing) {
            triggerCompactionAfterUnlock();
        }
    }

    private boolean needsTombstoneCompactionLocked() {
        double ratioThreshold = config.tombstoneCompactionRatio();
        if (ratioThreshold <= 0.0 || tables.isEmpty()) {
            return false;
        }
        long totalTableEntries = 0L;
        long totalTableTombstones = 0L;
        for (SSTableMeta table : tables) {
            totalTableEntries += table.entryCount();
            totalTableTombstones += tableTombstoneCounts.getOrDefault(table.id(), 0L);
        }
        long totalTombstones = totalTableTombstones + pendingTombstoneCount + flushingPendingTombstoneCount;
        long totalEntries = totalTableEntries + pending.size()
                + (flushingPending == null ? 0 : flushingPending.size());
        if (totalTombstones < config.tombstoneCompactionMinCount() || totalEntries <= 0L) {
            return false;
        }
        return ((double) totalTombstones / (double) totalEntries) >= ratioThreshold;
    }

    /**
     * 3 阶段双代 pending 刷盘（调用方必须已持 {@code L3.5(persistLock)} 且未持 {@code L4(rwStripes)}）：
     * Phase 1 在微秒级 L4.W 内冻结切换 {@code pending -> flushingPending}；
     * Phase 2 释放 L4 后执行 SSTable 写盘/fsync 与 Manifest 落盘；
     * Phase 3 成功时微秒级 L4.W 提交新表并清 {@code flushingPending}，失败时删除未入账 .sst 并无损回滚合并，
     * 精确同步复原 {@code pendingBytes} 与 {@code pendingTombstoneCount}。
     */
    private boolean flushPendingUnderPersistLock(boolean requireThresholdOnly) {
        final TreeMap<ByteBuffer, KeyValueEntry> batch;
        final long reservedTableId;
        final long capturedClearEpoch;
        final List<SSTableMeta> candidateTables;

        long[] p1Stamps = lockAllWriteStripes();
        try {
            if (requireThresholdOnly) {
                if (closed || pending.isEmpty()) {
                    return false;
                }
                boolean flushForSize = pendingBytes >= config.pendingThresholdBytes();
                boolean flushForTombstones = !flushForSize
                        && !compacting.get()
                        && pendingTombstoneCount > 0L
                        && needsTombstoneCompactionLocked();
                if (!flushForSize && !flushForTombstones) {
                    return false;
                }
            } else {
                ensureOpen();
                if (pending.isEmpty()) {
                    return false;
                }
            }
            batch = this.pending;
            this.flushingPending = batch;
            this.flushingPendingBytes = this.pendingBytes;
            this.flushingPendingTombstoneCount = this.pendingTombstoneCount;
            this.pending = new TreeMap<>(Keys::compareBuffers);
            this.pendingBytes = 0L;
            this.pendingTombstoneCount = 0L;
            reservedTableId = this.nextTableId++;
            capturedClearEpoch = this.clearEpoch;
            candidateTables = new ArrayList<>(this.tables.size() + 1);
            candidateTables.addAll(this.tables);
        } finally {
            unlockAllWriteStripes(p1Stamps);
        }

        SSTableMeta meta = null;
        long writtenTombstones = 0L;
        boolean manifestCommitted = false;
        try {
            ColdIoOptions.ColdFadviseMode flushFadvise =
                    config.coldFadviseMode() == ColdIoOptions.ColdFadviseMode.ALWAYS
                            ? ColdIoOptions.ColdFadviseMode.ALWAYS
                            : ColdIoOptions.ColdFadviseMode.OFF;
            try (SSTableWriter writer = new SSTableWriter(config.directory(), reservedTableId,
                    batch.size(), config.bloomBitsPerKey(), config.blockTargetBytes(),
                    config.formatOptions(), null, flushFadvise)) {
                for (KeyValueEntry entry : batch.values()) {
                    writer.writeEntry(entry);
                }
                meta = writer.finish();
                writtenTombstones = writer.tombstoneCount();
            }
            Runnable hook = this.beforeFlushManifestHookForTest;
            if (hook != null) {
                hook.run();
            }
            candidateTables.add(meta);
            try {
                // v7.3.3 M1-P1-07：先持久化 Manifest，再提交 tables 并清 flushingPending；失败则删新 .sst 并无损回滚
                Manifest.write(config.directory(), capturedClearEpoch, candidateTables);
                manifestCommitted = true;
            } catch (IOException e) {
                OpsStructuredLog.error(LOG, OpsEventCode.STORAGE_MANIFEST_COMMIT_FAIL, e,
                        "Manifest commit failed during pending flush",
                        "phase", "pending_flush", "tables", candidateTables.size());
                deleteQuietly(meta.path(config.directory()));
                throw e;
            }

            long[] p3Stamps = lockAllWriteStripes();
            try {
                this.nextTableId = Math.max(this.nextTableId, meta.id() + 1);
                this.tables.add(meta);
                this.tableTombstoneCounts.put(meta.id(), writtenTombstones);
                syncTableSlotsLocked();
                this.flushingPending = null;
                this.flushingPendingBytes = 0L;
                this.flushingPendingTombstoneCount = 0L;
                refreshHasColdDataLocked();
                return this.tables.size() >= config.compactionThreshold() || needsTombstoneCompactionLocked();
            } finally {
                unlockAllWriteStripes(p3Stamps);
            }
        } catch (Throwable failure) {
            if (!manifestCommitted) {
                if (meta != null) {
                    deleteQuietly(meta.path(config.directory()));
                } else {
                    deleteQuietly(sstablePathForId(reservedTableId));
                }
                rollbackFlushingPending(batch);
            }
            if (failure instanceof IOException ioe) {
                throw new ColdCorruptionException("pending flush failed: " + ioe.getMessage());
            }
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw new ColdCorruptionException("pending flush failed: " + failure.getMessage());
        }
    }

    /** 刷盘失败回滚：将未落盘的冻结批次无损合并回活跃 pending，精确复原 pendingBytes 与 pendingTombstoneCount。 */
    private void rollbackFlushingPending(TreeMap<ByteBuffer, KeyValueEntry> batch) {
        long[] stamps = lockAllWriteStripes();
        try {
            if (this.flushingPending == batch) {
                for (Map.Entry<ByteBuffer, KeyValueEntry> entry : batch.entrySet()) {
                    if (!this.pending.containsKey(entry.getKey())) {
                        KeyValueEntry restored = entry.getValue();
                        this.pending.put(entry.getKey(), restored);
                        this.pendingBytes += restored.size();
                        if (restored.deleted()) {
                            this.pendingTombstoneCount++;
                        }
                    }
                }
                this.flushingPending = null;
                this.flushingPendingBytes = 0L;
                this.flushingPendingTombstoneCount = 0L;
                refreshHasColdDataLocked();
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
    }

    private KeyValueEntry readEntry(SSTableMeta meta, SSTableReader reader, byte[] key) {
        try {
            return reader.get(key);
        } catch (IOException e) {
            throw new ColdCorruptionException("read " + meta.fileName() + " failed: " + e.getMessage());
        }
    }

    /** BlockCache 路径（B3 + v7.0.1 + Wave 10D + Stage 3.5 原始双长整型零分配读锁优化）。 */
    private KeyValueEntry readEntryWithCache(SSTableMeta meta, SSTableReader reader, byte[] key) {
        try {
            if (!reader.mightContain(key)) {
                return null;
            }
            int blockIdx = reader.locateBlockIndex(key);
            long tableId = meta.id();
            long blockOffset = reader.blockOffsetAt(blockIdx);
            KeyValueEntry cached = blockCache.queryReadOnly(
                    tableId,
                    blockOffset,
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
            int blockSize = reader.blockSizeAt(blockIdx);
            long t0 = System.nanoTime();
            ByteBuffer raw = reader.readBlockBuffer(blockOffset, blockSize);
            if (ioStats != null) {
                ioStats.recordRead(System.nanoTime() - t0);
            }
            ByteBuffer prepared = Block.verifyAndDecompress(raw);
            KeyValueEntry found = Block.findEntry(prepared, key, false);
            blockCache.put(tableId, blockOffset, prepared);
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

    /** BlockCache 冷读零拷贝直出路径（Wave 11C + Stage 3.5 P3 零 CacheKey/IndexEntry 分配）。 */
    private Object readLiveValueWithCache(
            SSTableMeta meta, SSTableReader reader, byte[] key, long nowMillis, ColdValueCopier<?> copier) {
        try {
            if (!reader.mightContain(key)) {
                return null;
            }
            int blockIdx = reader.locateBlockIndex(key);
            long tableId = meta.id();
            long blockOffset = reader.blockOffsetAt(blockIdx);
            Object cached = blockCache.queryReadOnly(
                    tableId,
                    blockOffset,
                    key,
                    copier,
                    nowMillis,
                    Block::findLiveValueCached,
                    VALUE_CACHE_MISS);
            if (cached != VALUE_CACHE_MISS) {
                if (ioStats != null) {
                    ioStats.recordCacheHit();
                }
                maybeUpdateInlineProbePolicy();
                return cached;
            }
            if (ioStats != null) {
                ioStats.recordCacheMiss();
            }
            maybeUpdateInlineProbePolicy();
            return loadColdBlockAndFindLiveValue(
                    reader, tableId, blockOffset, reader.blockSizeAt(blockIdx), key, nowMillis, copier);
        } catch (IOException e) {
            throw new ColdCorruptionException(
                    "read " + meta.fileName() + " failed: " + e.getMessage());
        }
    }

    private Object loadColdBlockAndFindLiveValue(
            SSTableReader reader,
            long tableId,
            long blockOffset,
            int blockSize,
            byte[] key,
            long nowMillis,
            ColdValueCopier<?> copier) throws IOException {
        long t0 = System.nanoTime();
        ByteBuffer raw = reader.readBlockBuffer(blockOffset, blockSize);
        if (ioStats != null) {
            ioStats.recordRead(System.nanoTime() - t0);
        }
        // Stage 3.5 / ADR-0406：低命中（< 15%）随机/扫描期启用 32 KiB 无锁二次命中看门器（TinyLFU Doorkeeper）：
        // - 一次性冷扫/均匀随机未命中（首次出现）直接单遍验签查值并旁路 BlockCache 写锁/8 KiB 堆外拷贝/淘汰抖动；
        // - 任何热点块在第 2 次访问时 100% 放行进入 S3-FIFO BlockCache（彻底消除旧版 hashCode & 7 == 0 永久封杀 87.5% 死锁）。
        if (!inlineColdProbeEnabled
                && blockCache.usedBytes() > 0L
                && !coldReadDoorkeeper.seenBeforeOrRecord(tableId, blockOffset)) {
            return Block.findLiveValue(raw, key, copier, nowMillis, true);
        }
        ByteBuffer prepared = Block.verifyAndDecompress(raw);
        // 先写入 BlockCache 再执行 copier，确保缓存写入异常时绝不泄漏外部拷贝产出（如 RespEncodedBuf）
        blockCache.put(tableId, blockOffset, prepared);
        return Block.findLiveValue(prepared, key, copier, nowMillis, false);
    }

    private void syncTableSlotsLocked() {
        TableSlot[] prev = this.tableSlots;
        Map<Long, TableSlot> prevById = null;
        if (prev != null && prev.length > 0) {
            prevById = new HashMap<>(prev.length * 2);
            for (TableSlot slot : prev) {
                if (slot != null && slot.meta != null) {
                    prevById.put(slot.meta.id(), slot);
                }
            }
        }
        int n = tables.size();
        TableSlot[] next = new TableSlot[n];
        long diskBytes = 0L;
        Path dir = config.directory();
        for (int i = 0; i < n; i++) {
            SSTableMeta meta = tables.get(i);
            TableSlot existing = prevById == null ? null : prevById.get(meta.id());
            // 复用已有 TableSlot 以保持其无锁引用计数、懒加载 Reader 与 advisedPrefixBytes 游标连续
            TableSlot slot = existing != null
                    ? existing
                    : new TableSlot(meta, meta.path(dir), readers.get(meta.id()));
            next[i] = slot;
            diskBytes += meta.fileSize();
        }
        this.tableSlots = next;
        this.totalColdDiskBytes = diskBytes;
    }

    private SSTableReader openReaderFromDisk(SSTableMeta meta) throws IOException {
        return useMmap
                ? MmapSSTableReader.open(meta, config.directory())
                : SSTableReader.open(meta, config.directory(), config.coldFadviseMode());
    }

    /**
     * 每张 SSTable 的生命周期与无锁引用计数句柄（{@code kref_get_unless_zero}）：
     * <ul>
     *   <li>{@code refs} 初始值为 {@code 1}（引擎所有权）；任意并发读或外部 Pin 通过 {@link #tryPin()} /
     *       {@link #tryPinExternal()} CAS 递增，退出时递减；</li>
     *   <li>仅当引擎已下线且所有在途读/迭代器/快照退出使 {@code refs} 归零时，由最后一个归还者关闭 Reader 并按需删盘；</li>
     *   <li>彻底消除读路径持 {@code L4(rwStripes)} 执行磁盘 {@code pread}/{@code open} 引发的写锁车队阻塞。</li>
     * </ul>
     */
    private static final class TableSlot {
        final SSTableMeta meta;
        final Path path;
        final AtomicInteger refs = new AtomicInteger(1);
        final AtomicInteger externalPins = new AtomicInteger(0);
        private final ReentrantLock openLock = new ReentrantLock();
        volatile SSTableReader reader;
        volatile boolean deleteOnReclaim;
        volatile long advisedPrefixBytes;

        TableSlot(SSTableMeta meta, Path path, SSTableReader reader) {
            this.meta = meta;
            this.path = path;
            this.reader = reader;
        }

        boolean tryPin() {
            int c = refs.get();
            while (c > 0) {
                if (refs.compareAndSet(c, c + 1)) {
                    return true;
                }
                c = refs.get();
            }
            return false;
        }

        boolean tryPinExternal() {
            if (!tryPin()) {
                return false;
            }
            externalPins.incrementAndGet();
            return true;
        }

        void unpin(ColdStorageEngine engine) {
            if (refs.decrementAndGet() == 0) {
                engine.reclaimSlot(this);
            }
        }

        void unpinExternal(ColdStorageEngine engine) {
            externalPins.decrementAndGet();
            if (refs.decrementAndGet() == 0) {
                engine.reclaimSlot(this);
            }
        }

        void unpinExternalDeferReclaim() {
            externalPins.decrementAndGet();
            refs.decrementAndGet();
        }

        void markRetiredForDelete() {
            this.deleteOnReclaim = true;
        }

        void markClosingWithoutDelete() {
            this.deleteOnReclaim = false;
        }

        int dropEngineRef() {
            return refs.decrementAndGet();
        }

        SSTableReader getOrOpenReader(ColdStorageEngine engine) {
            SSTableReader existing = this.reader;
            if (existing != null) {
                return existing;
            }
            openLock.lock();
            try {
                existing = this.reader;
                if (existing != null) {
                    return existing;
                }
                try {
                    SSTableReader opened = engine.openReaderFromDisk(meta);
                    this.reader = opened;
                    engine.readers.put(meta.id(), opened);
                    return opened;
                } catch (IOException e) {
                    throw new ColdCorruptionException("open " + meta.fileName() + " failed: " + e.getMessage());
                }
            } finally {
                openLock.unlock();
            }
        }

        SSTableReader detachReaderForClose() {
            openLock.lock();
            try {
                SSTableReader current = this.reader;
                if (current != null) {
                    this.reader = null;
                }
                return current;
            } finally {
                openLock.unlock();
            }
        }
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
     * 在微秒级 {@code L4(rwStripes.readLock)} 内以 O(tables + pending) 纯内存开销捕获冷层一致切面并无锁 Pin 全部活跃 SSTable。
     * 严禁在锁内执行任何磁盘 I/O。
     */
    public ColdSnapshotPin acquireSnapshotPin() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            ensureOpen();
            List<KeyValueEntry> pendingCopy = mergedPendingSnapshotLocked();
            TableSlot[] currentSlots = this.tableSlots;
            List<SSTableMeta> tableCopy = new ArrayList<>(currentSlots.length);
            List<TableSlot> pinnedSlots = new ArrayList<>(currentSlots.length);
            for (TableSlot slot : currentSlots) {
                if (slot.tryPinExternal()) {
                    tableCopy.add(slot.meta);
                    pinnedSlots.add(slot);
                }
            }
            return new ColdSnapshotPin(
                    clearEpoch,
                    pendingCopy,
                    tableCopy,
                    config.directory(),
                    config.bloomBitsPerKey(),
                    config.blockTargetBytes(),
                    config.formatOptions(),
                    () -> releaseExternalPins(pinnedSlots));
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 合并两代 pending 为严格按键升序唯一的快照列表（活跃 pending 覆盖同键冻结 flushingPending）。 */
    private List<KeyValueEntry> mergedPendingSnapshotLocked() {
        boolean hasPending = !pending.isEmpty();
        boolean hasFlushing = flushingPending != null && !flushingPending.isEmpty();
        if (!hasPending && !hasFlushing) {
            return List.of();
        }
        if (!hasFlushing) {
            return new ArrayList<>(pending.values());
        }
        if (!hasPending) {
            return new ArrayList<>(flushingPending.values());
        }
        TreeMap<ByteBuffer, KeyValueEntry> merged = new TreeMap<>(Keys::compareBuffers);
        merged.putAll(flushingPending);
        merged.putAll(pending);
        return new ArrayList<>(merged.values());
    }

    /** 诊断用：启动时从冷目录清扫掉的未入 MANIFEST 孤儿 `.sst` / `.tmp` 文件数量。 */
    public int startupOrphansCleaned() {
        return startupOrphansCleaned;
    }

    /** 诊断用：当前持有的 SSTable 外部读/快照/合并总引用计数。 */
    public int activePinCount() {
        int stripe = readStripeIndex();
        long stamp = lockReadStripe(stripe);
        try {
            int total = 0;
            for (TableSlot slot : this.tableSlots) {
                total += slot.externalPins.get();
            }
            for (TableSlot slot : this.retiredSlots) {
                total += slot.externalPins.get();
            }
            return total;
        } finally {
            unlockReadStripe(stripe, stamp);
        }
    }

    /** 诊断用：等待 Pin 释放或延迟删除的退休 SSTable 条目数。 */
    public int retiredReaderCount() {
        return retiredSlots.size();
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

    private void releaseExternalPins(List<TableSlot> pinnedSlots) {
        if (pinnedSlots.isEmpty()) {
            return;
        }
        for (TableSlot slot : pinnedSlots) {
            slot.unpinExternal(this);
        }
    }

    private void reclaimSlot(TableSlot slot) {
        SSTableReader reader = slot.detachReaderForClose();
        if (reader != null) {
            readers.remove(slot.meta.id(), reader);
            try {
                reader.close();
            } catch (IOException ignored) {
            }
        } else {
            readers.remove(slot.meta.id());
        }
        if (slot.deleteOnReclaim) {
            try {
                Files.deleteIfExists(slot.path);
                retiredSlots.remove(slot);
            } catch (IOException e) {
                // Windows mmap 文件尚未解除映射：留在 retiredSlots 待后续周期重试删除
                retiredSlots.add(slot);
            }
        } else {
            retiredSlots.remove(slot);
        }
    }

    private void cleanupRetiredSlots() {
        if (retiredSlots.isEmpty()) {
            return;
        }
        for (TableSlot slot : retiredSlots) {
            if (slot.refs.get() == 0) {
                reclaimSlot(slot);
            }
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
        persistLock.lock();
        try {
            final boolean needed;
            long[] stamps = lockAllWriteStripes();
            try {
                ensureOpen();
                needed = walCommittedClearEpoch > this.clearEpoch;
            } finally {
                unlockAllWriteStripes(stamps);
            }
            if (!needed) {
                return false;
            }
            clearToEpochUnderPersistLock(walCommittedClearEpoch);
            return true;
        } finally {
            persistLock.unlock();
        }
    }

    /** 运行期清空冷层并推进 Manifest v2 clearEpoch（已包含 force + ATOMIC_MOVE + 父目录 fsync）。 */
    public void clearToEpoch(long targetEpoch) {
        persistLock.lock();
        try {
            final long resolvedEpoch;
            long[] stamps = lockAllWriteStripes();
            try {
                ensureOpen();
                resolvedEpoch = Math.max(this.clearEpoch, targetEpoch);
            } finally {
                unlockAllWriteStripes(stamps);
            }
            clearToEpochUnderPersistLock(resolvedEpoch);
        } finally {
            persistLock.unlock();
        }
    }

    public void clear() {
        persistLock.lock();
        try {
            final long resolvedEpoch;
            long[] stamps = lockAllWriteStripes();
            try {
                ensureOpen();
                resolvedEpoch = this.clearEpoch;
            } finally {
                unlockAllWriteStripes(stamps);
            }
            clearToEpochUnderPersistLock(resolvedEpoch);
        } finally {
            persistLock.unlock();
        }
    }

    private void clearToEpochUnderPersistLock(long targetEpoch) {
        try {
            // v7.3.3 M1-P1-07：先在 L4 锁外持久化空表与 targetEpoch 的 Manifest，成功后再清空内存与删除旧 .sst
            Manifest.write(config.directory(), targetEpoch, List.of());
        } catch (IOException e) {
            OpsStructuredLog.error(LOG, OpsEventCode.STORAGE_MANIFEST_COMMIT_FAIL, e,
                    "Manifest commit failed during clear",
                    "phase", "clear", "targetEpoch", targetEpoch);
            throw new ColdCorruptionException("clear manifest failed: " + e.getMessage());
        }
        TableSlot[] oldSlots;
        List<TableSlot> immediateReclaim;
        long[] stamps = lockAllWriteStripes();
        try {
            pending.clear();
            pendingBytes = 0L;
            pendingTombstoneCount = 0L;
            flushingPending = null;
            flushingPendingBytes = 0L;
            flushingPendingTombstoneCount = 0L;
            tableTombstoneCounts.clear();
            oldSlots = this.tableSlots;
            immediateReclaim = new ArrayList<>(oldSlots.length);
            tables.clear();
            this.tableSlots = new TableSlot[0];
            this.hasColdData = false;
            this.totalColdDiskBytes = 0L;
            this.clearEpoch = targetEpoch;
            liveCountCache = 0;
            liveCountDirty = false;
            liveCountKnown = true;
            for (TableSlot slot : oldSlots) {
                slot.markRetiredForDelete();
                this.retiredSlots.add(slot);
                if (slot.dropEngineRef() == 0) {
                    this.retiredSlots.remove(slot);
                    immediateReclaim.add(slot);
                }
            }
        } finally {
            unlockAllWriteStripes(stamps);
        }
        if (blockCache != null) {
            for (TableSlot slot : oldSlots) {
                blockCache.invalidate(slot.meta.id());
            }
        }
        for (TableSlot slot : immediateReclaim) {
            reclaimSlot(slot);
        }
        cleanupRetiredSlots();
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("cold storage is closed");
        }
    }

    @Override
    public void close() throws IOException {
        cancelCompaction();
        if (liveCountRefresher != null) {
            liveCountRefresher.interrupt();
        }
        awaitActiveCompactionStopped();
        persistLock.lock();
        try {
            boolean needCloseFlush;
            long[] checkStamps = lockAllWriteStripes();
            try {
                needCloseFlush = !closed && !pending.isEmpty();
            } finally {
                unlockAllWriteStripes(checkStamps);
            }
            try {
                if (needCloseFlush) {
                    flushPendingUnderPersistLock(false);
                }
            } finally {
                TableSlot[] liveSlotsToClose;
                long[] closeStamps = lockAllWriteStripes();
                try {
                    liveSlotsToClose = this.tableSlots;
                    this.tableSlots = new TableSlot[0];
                    this.hasColdData = false;
                    this.closed = true;
                } finally {
                    unlockAllWriteStripes(closeStamps);
                }
                for (TableSlot slot : liveSlotsToClose) {
                    slot.markClosingWithoutDelete();
                    if (slot.dropEngineRef() == 0) {
                        reclaimSlot(slot);
                    }
                }
                cleanupRetiredSlots();
            }
        } finally {
            persistLock.unlock();
        }
    }

    private void awaitActiveCompactionStopped() {
        long deadline = System.nanoTime() + 500_000_000L;
        while (compacting.get() && System.nanoTime() < deadline) {
            Thread worker = this.activeCompactionThread;
            if (worker == Thread.currentThread()) {
                return;
            }
            if (worker != null) {
                worker.interrupt();
                LockSupport.unpark(worker);
            }
            LockSupport.parkNanos(1_000_000L);
        }
    }

    /**
     * 32 KiB（262,144 bit）无锁二次命中布隆看门器（Stage 3.5 / ADR-0406）：
     * 仅在滑窗命中率 < 15% 时启用；首次冷未命中写 2 bit 并旁路 BlockCache 写锁，二次访问 100% 准入；
     * 每累计 65,536 次新插入自动滑窗清零防位图饱和，零堆分配。
     */
    private static final class ColdReadDoorkeeper {
        private static final int WORDS = 4096; // 4096 * 8 = 32 KiB = 262,144 bits
        private static final int BIT_MASK = (WORDS << 6) - 1;
        private static final int RESET_INSERT_THRESHOLD = 65_536;

        private final java.util.concurrent.atomic.AtomicLongArray bits =
                new java.util.concurrent.atomic.AtomicLongArray(WORDS);
        private final java.util.concurrent.atomic.AtomicInteger inserts =
                new java.util.concurrent.atomic.AtomicInteger();

        boolean seenBeforeOrRecord(long tableId, long blockOffset) {
            int h = io.tieringkv.cache.block.CacheKey.hash(tableId, blockOffset);
            int b1 = h & BIT_MASK;
            int b2 = ((h >>> 14) ^ (h * 0x9e3779b1)) & BIT_MASK;
            int w1 = b1 >>> 6;
            int w2 = b2 >>> 6;
            long m1 = 1L << (b1 & 63);
            long m2 = 1L << (b2 & 63);
            long v1 = bits.get(w1);
            long v2 = bits.get(w2);
            if ((v1 & m1) != 0L && (v2 & m2) != 0L) {
                return true;
            }
            if ((v1 & m1) == 0L) {
                setBit(w1, m1, v1);
            }
            if ((v2 & m2) == 0L) {
                setBit(w2, m2, v2);
            }
            if (inserts.incrementAndGet() >= RESET_INSERT_THRESHOLD
                    && inserts.getAndSet(0) >= RESET_INSERT_THRESHOLD) {
                for (int i = 0; i < WORDS; i++) {
                    if (bits.get(i) != 0L) {
                        bits.set(i, 0L);
                    }
                }
            }
            return false;
        }

        private void setBit(int word, long mask, long observed) {
            long cur = observed;
            while ((cur & mask) == 0L) {
                if (bits.compareAndSet(word, cur, cur | mask)) {
                    return;
                }
                cur = bits.get(word);
            }
        }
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