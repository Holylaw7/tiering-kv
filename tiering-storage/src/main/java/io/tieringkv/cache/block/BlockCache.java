package io.tieringkv.cache.block;

import io.tieringkv.memory.DirectBufferPool;
import io.tieringkv.memory.MemoryPool;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * SSTable Block Cache（ADR-0028 / B3 16 分片 S3-FIFO / Wave 10D 读写锁 / Stage 3.5 ADR-0406 原生原始键开放定址表）：
 *
 * <p>核心不变量：
 * <ul>
 *   <li>基于 SOSP'23 S3-FIFO 算法：同时受条目上限与字节上限（{@code smallMaxBytes = 10%} / {@code mainMaxBytes = 90%}）
 *       约束，严格守恒 {@code smallBytes + mainBytes == usedBytes <= maxBytes}，一次性冷扫仅在 Small 隔离区流转；</li>
 *   <li>分片内部索引与 Ghost 集合全部采用原生 {@code (long tableId, long blockOffset)} 开放定址哈希表 +
 *       <strong>Knuth Algorithm R 后移删除（Backward-Shift Deletion，零墓碑）</strong>，高频淘汰下探查链永不退化为 O(N)，
 *       同时彻底消除 {@code SSTableReader.blockCacheKeys[]} 与 {@code HashMap$Node} 老年代对象税；</li>
 *   <li>并发读走 16 分条缓存行隔离悲观 {@link StampedLock#readLock()}，所有 {@code put}/驱逐/{@code invalidate}/{@code clear}
 *       及其 {@code memoryPool.release()} 均严格在全分条写锁内执行，100% 守住 {@code v6.5.1 P0-10} 零堆外 UAF 红线。</li>
 * </ul>
 */
public final class BlockCache {

    private static final int MAX_SHARDS = 16;
    private static final int MIN_ENTRIES_PER_SHARD = 16;
    private static final int MAX_FREQ = 3;

    private final CachePolicy policy;
    private final MemoryPool memoryPool;
    private final CacheStatistics statistics = new CacheStatistics();
    private final S3FifoShard[] shards;
    private final int shardMask;
    private final AtomicLong effectiveMaxBytesGauge;

    public BlockCache(CachePolicy policy, MemoryPool memoryPool) {
        this.policy = policy;
        this.memoryPool = memoryPool;
        int totalCapacity = Math.max(0, policy.capacity());
        long totalMaxBytes = Math.max(0L, policy.maxBytes());
        this.effectiveMaxBytesGauge = new AtomicLong(totalMaxBytes);
        int shardCount = computeShardCount(totalCapacity, totalMaxBytes);
        this.shards = new S3FifoShard[shardCount];
        this.shardMask = shardCount - 1;
        int base = shardCount == 0 ? 0 : totalCapacity / shardCount;
        int remainder = shardCount == 0 ? 0 : totalCapacity % shardCount;
        long bytesBase = (shardCount == 0 || totalMaxBytes == 0L) ? 0L : totalMaxBytes / shardCount;
        long bytesRem = (shardCount == 0 || totalMaxBytes == 0L) ? 0L : totalMaxBytes % shardCount;
        for (int i = 0; i < shardCount; i++) {
            int cap = base + (i < remainder ? 1 : 0);
            long shardMaxBytes = totalMaxBytes == 0L
                    ? 0L
                    : Math.min(totalMaxBytes, Math.max(4096L, bytesBase + (i < bytesRem ? 1L : 0L)));
            this.shards[i] = new S3FifoShard(cap, shardMaxBytes, totalMaxBytes > 0L, memoryPool, statistics);
        }
    }

    private static int computeShardCount(int totalCapacity, long totalMaxBytes) {
        int effectiveCap = totalCapacity;
        if (totalMaxBytes > 0L) {
            // 按 8 KiB 对齐块估算字节容量下界，避免小字节预算（如 256 KiB）过度拆成 16 个极小分片破坏 S3-FIFO 比例
            int byteCap = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, totalMaxBytes / 8192L));
            effectiveCap = Math.min(effectiveCap, byteCap);
        }
        if (effectiveCap < MIN_ENTRIES_PER_SHARD * 2) {
            return 1;
        }
        int target = Math.min(MAX_SHARDS, effectiveCap / MIN_ENTRIES_PER_SHARD);
        return Math.max(1, Integer.highestOneBit(target));
    }

    /** 命中返回独立堆内缓冲副本（position 0，与池化堆外内存隔离，防并发淘汰 UAF）；未命中返回 null。 */
    public ByteBuffer get(CacheKey key) {
        return get(key.tableId(), key.blockOffset());
    }

    /** 原始双长整型零装箱 {@code get} 重载。 */
    public ByteBuffer get(long tableId, long blockOffset) {
        return shardFor(tableId, blockOffset).get(tableId, blockOffset);
    }

    /** 分片读锁内只读访问缓存块（不逃逸池化堆外内存）。 */
    public <T> T query(CacheKey key, Function<ByteBuffer, T> reader, T missSentinel) {
        return shardFor(key.tableId(), key.blockOffset())
                .query(key.tableId(), key.blockOffset(), reader, missSentinel);
    }

    /** 多参零分配块内只读回调（Wave 11C / ADR-0401）。 */
    @FunctionalInterface
    public interface BlockReadQuery<P1, P2, R> {
        R apply(ByteBuffer readOnlyView, P1 param1, P2 param2, long timestamp);
    }

    /** 零分配绝对位置只读访问（兼容 {@link CacheKey} 重载）。 */
    public <P, T> T queryReadOnly(
            CacheKey key, P param, BiFunction<ByteBuffer, P, T> reader, T missSentinel) {
        return queryReadOnly(key.tableId(), key.blockOffset(), param, reader, missSentinel);
    }

    /** 零分配原始键绝对位置只读访问（Stage 3.5 / ADR-0406 P3）。 */
    public <P, T> T queryReadOnly(
            long tableId, long blockOffset, P param, BiFunction<ByteBuffer, P, T> reader, T missSentinel) {
        return shardFor(tableId, blockOffset)
                .queryReadOnly(tableId, blockOffset, param, reader, missSentinel);
    }

    /** 多参零分配绝对位置只读访问（兼容 {@link CacheKey} 重载）。 */
    public <P1, P2, R> R queryReadOnly(
            CacheKey key,
            P1 param1,
            P2 param2,
            long timestamp,
            BlockReadQuery<P1, P2, R> reader,
            R missSentinel) {
        return queryReadOnly(key.tableId(), key.blockOffset(), param1, param2, timestamp, reader, missSentinel);
    }

    /** 多参零分配原始键绝对位置只读访问（Stage 3.5 / ADR-0406 P3）。 */
    public <P1, P2, R> R queryReadOnly(
            long tableId,
            long blockOffset,
            P1 param1,
            P2 param2,
            long timestamp,
            BlockReadQuery<P1, P2, R> reader,
            R missSentinel) {
        return shardFor(tableId, blockOffset)
                .queryReadOnly(tableId, blockOffset, param1, param2, timestamp, reader, missSentinel, true);
    }

    /** 探测式多参只读访问（兼容 {@link CacheKey} 重载）。 */
    public <P1, P2, R> R tryQueryReadOnly(
            CacheKey key,
            P1 param1,
            P2 param2,
            long timestamp,
            BlockReadQuery<P1, P2, R> reader,
            R missSentinel) {
        return tryQueryReadOnly(key.tableId(), key.blockOffset(), param1, param2, timestamp, reader, missSentinel);
    }

    /** 探测式多参原始键只读访问（未命中不递增 miss 统计，供事件循环无磁盘 I/O 命中直出）。 */
    public <P1, P2, R> R tryQueryReadOnly(
            long tableId,
            long blockOffset,
            P1 param1,
            P2 param2,
            long timestamp,
            BlockReadQuery<P1, P2, R> reader,
            R missSentinel) {
        return shardFor(tableId, blockOffset)
                .queryReadOnly(tableId, blockOffset, param1, param2, timestamp, reader, missSentinel, false);
    }

    public void put(CacheKey key, ByteBuffer data) {
        put(key.tableId(), key.blockOffset(), data);
    }

    /** 原始双长整型零装箱 {@code put} 重载（Stage 3.5 / ADR-0406 P3）。 */
    public void put(long tableId, long blockOffset, ByteBuffer data) {
        if (policy.capacity() <= 0) {
            return;
        }
        shardFor(tableId, blockOffset).put(tableId, blockOffset, data);
    }

    /** 失效某表的所有块（compaction 删除表时调用）。 */
    public void invalidate(long tableId) {
        for (S3FifoShard shard : shards) {
            shard.invalidate(tableId);
        }
    }

    public void clear() {
        for (S3FifoShard shard : shards) {
            shard.clear();
        }
    }

    public int size() {
        int total = 0;
        for (S3FifoShard shard : shards) {
            total += shard.size();
        }
        return total;
    }

    public int shardCount() {
        return shards.length;
    }

    /** 当前已缓存块占用的堆外池字节总数（O(shards) 无锁读取，精确对齐 DirectBufferPool 桶容量）。 */
    public long usedBytes() {
        long total = 0L;
        for (S3FifoShard shard : shards) {
            total += shard.usedBytes();
        }
        return total;
    }

    /** 当前已缓存块的真实有效载荷字节总数（不含 DirectBufferPool 槽位对齐余量，ADR-0407 可观测）。 */
    public long payloadBytes() {
        long total = 0L;
        for (S3FifoShard shard : shards) {
            total += shard.payloadBytes();
        }
        return total;
    }

    /** 当前 BlockCache 槽位内部碎片率 {@code (usedBytes - payloadBytes) / usedBytes}，空缓存返回 0.0。 */
    public double fragmentationRatio() {
        long used = usedBytes();
        if (used <= 0L) {
            return 0.0;
        }
        long payload = payloadBytes();
        if (payload >= used) {
            return 0.0;
        }
        return (used - payload) / (double) used;
    }

    /** 当前 S3-FIFO Small 隔离队列占用的堆外字节总数（与 {@link #mainBytes()} 之和严格等于 {@link #usedBytes()}）。 */
    public long smallBytes() {
        long total = 0L;
        for (S3FifoShard shard : shards) {
            total += shard.smallBytes();
        }
        return total;
    }

    /** 当前 S3-FIFO Main 热块队列占用的堆外字节总数（与 {@link #smallBytes()} 之和严格等于 {@link #usedBytes()}）。 */
    public long mainBytes() {
        long total = 0L;
        for (S3FifoShard shard : shards) {
            total += shard.mainBytes();
        }
        return total;
    }

    /** 配置的最大字节硬上限（0 表示仅按条目数限容）。 */
    public long maxBytes() {
        return policy.maxBytes();
    }

    /** 运行期当前生效的字节软预算（ADR-0407 Autopilot 可在 {@code [0, maxBytes()]} 内动态收缩与恢复）。 */
    public long effectiveMaxBytes() {
        return effectiveMaxBytesGauge.get();
    }

    /**
     * 运行期动态调整 BlockCache 有效字节软上限（ADR-0407 Redline 3）：
     * <ul>
     *   <li>严格夹紧在 {@code [0, policy.maxBytes()]} 内，绝不突破启动配置硬上限；</li>
     *   <li>每分片均在全分条 {@code writeLock} 内更新预算并立即驱逐超额冷块释放 {@code node.buffer}，
     *       100% 守住 {@code P0-10} 零堆外 UAF 与 {@code smallBytes + mainBytes == usedBytes <= effectiveMaxBytes}。</li>
     * </ul>
     *
     * @return 实际生效的软上限字节数（未启用字节限容时返回 0）
     */
    public long setEffectiveMaxBytes(long targetBytes) {
        long hardMax = policy.maxBytes();
        if (hardMax <= 0L) {
            return 0L;
        }
        long clamped = Math.max(0L, Math.min(hardMax, targetBytes));
        int shardCount = shards.length;
        long base = shardCount == 0 ? 0L : clamped / shardCount;
        long rem = shardCount == 0 ? 0L : clamped % shardCount;
        for (int i = 0; i < shardCount; i++) {
            long shardTarget = clamped == 0L ? 0L : base + (i < rem ? 1L : 0L);
            shards[i].setEffectiveMaxBytes(shardTarget);
        }
        effectiveMaxBytesGauge.set(clamped);
        return clamped;
    }

    public CacheStatistics statistics() {
        return statistics;
    }

    /** 测试诊断：返回全分片开放定址表当前最大探查链长，用于证伪高频淘汰零 O(N) 退化。 */
    public int maxProbeLengthForDiagnostics() {
        int max = 0;
        for (S3FifoShard shard : shards) {
            int p = shard.maxProbeLength();
            if (p > max) {
                max = p;
            }
        }
        return max;
    }

    private S3FifoShard shardFor(long tableId, long blockOffset) {
        if (shardMask == 0) {
            return shards[0];
        }
        // 高 4 位选分片，与开放定址表低位掩码严格正交，杜绝分片聚集
        return shards[(CacheKey.hash(tableId, blockOffset) >>> 28) & shardMask];
    }

    /** 单分片 S3-FIFO 引擎（16 分条缓存行隔离悲观 StampedLock + 原生开放定址后移删除索引）。 */
    private static final class S3FifoShard {

        private static final int DEFAULT_READ_STRIPES = 16;
        private static final int SMALL_READ_STRIPES = 4;
        private static final VarHandle NODE_FREQ;

        static {
            try {
                NODE_FREQ = MethodHandles.lookup().findVarHandle(Node.class, "freq", int.class);
            } catch (ReflectiveOperationException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        }

        private final PaddedStampedLock[] readStripes;
        private final int stripeMask;

        private final int capacity;
        private final boolean byteBounded;
        private volatile long maxBytes;
        private volatile long smallMaxBytes;
        private volatile long mainMaxBytes;
        private final int smallCapacity;
        private final int mainCapacity;
        private final int ghostCapacity;
        private final MemoryPool memoryPool;
        private final CacheStatistics statistics;
        private long usedBytes;
        private long payloadBytes;
        private long smallBytes;
        private long mainBytes;
        private final AtomicLong usedBytesGauge = new AtomicLong();
        private final AtomicLong payloadBytesGauge = new AtomicLong();
        private final AtomicLong smallBytesGauge = new AtomicLong();
        private final AtomicLong mainBytesGauge = new AtomicLong();

        private final NativeNodeMap index;
        private final ArrayDeque<Node> smallQueue;
        private final ArrayDeque<Node> mainQueue;
        private final NativeGhostSet ghostSet;

        S3FifoShard(int capacity, long maxBytes, boolean byteBounded, MemoryPool memoryPool, CacheStatistics statistics) {
            int maxStripes = capacity >= 32 ? DEFAULT_READ_STRIPES : SMALL_READ_STRIPES;
            int cpuStripes = nextPowerOfTwo(Math.max(1, Runtime.getRuntime().availableProcessors()));
            int stripeCount = Math.min(maxStripes, cpuStripes);
            this.readStripes = new PaddedStampedLock[stripeCount];
            for (int i = 0; i < stripeCount; i++) {
                this.readStripes[i] = new PaddedStampedLock();
            }
            this.stripeMask = stripeCount - 1;
            this.capacity = capacity;
            this.byteBounded = byteBounded;
            this.smallCapacity = capacity <= 0 ? 0 : Math.max(1, capacity / 10);
            this.mainCapacity = Math.max(0, capacity - this.smallCapacity);
            this.ghostCapacity = Math.max(1, this.mainCapacity);
            applyByteBudgetLocked(Math.max(0L, maxBytes));
            this.memoryPool = memoryPool;
            this.statistics = statistics;
            int initialMapExpected = this.byteBounded && this.maxBytes > 0L
                    ? Math.min(Math.max(16, capacity), (int) Math.min(Integer.MAX_VALUE, Math.max(16L, this.maxBytes / 2048L)))
                    : Math.max(16, capacity);
            this.index = new NativeNodeMap(initialMapExpected);
            this.smallQueue = new ArrayDeque<>(Math.max(4, Math.min(this.smallCapacity, initialMapExpected) + 2));
            this.mainQueue = new ArrayDeque<>(Math.max(8, Math.min(this.mainCapacity, initialMapExpected) + 2));
            this.ghostSet = new NativeGhostSet(this.ghostCapacity, initialMapExpected);
        }

        private void applyByteBudgetLocked(long budget) {
            this.maxBytes = Math.max(0L, budget);
            if (!this.byteBounded || this.maxBytes <= 0L) {
                this.smallMaxBytes = 0L;
                this.mainMaxBytes = 0L;
            } else if (this.mainCapacity == 0) {
                this.smallMaxBytes = this.maxBytes;
                this.mainMaxBytes = 0L;
            } else {
                long sm = Math.max(4096L, this.maxBytes / 10L);
                this.smallMaxBytes = Math.min(this.maxBytes, sm);
                this.mainMaxBytes = Math.max(0L, this.maxBytes - this.smallMaxBytes);
            }
        }

        void setEffectiveMaxBytes(long targetShardBytes) {
            if (!byteBounded) {
                return;
            }
            long[] stamps = lockAllWriteStripes();
            try {
                applyByteBudgetLocked(targetShardBytes);
                if (this.maxBytes == 0L) {
                    clearLocked();
                    return;
                }
                while (usedBytes > this.maxBytes) {
                    if (!evictOne(0, false)) {
                        break;
                    }
                }
            } finally {
                unlockAllWriteStripes(stamps);
            }
        }

        private static int nextPowerOfTwo(int v) {
            int highest = Integer.highestOneBit(Math.max(1, v));
            return highest == v ? v : highest << 1;
        }

        private int readStripeIndex() {
            if (stripeMask == 0) {
                return 0;
            }
            long tid = Thread.currentThread().threadId();
            return (int) ((tid ^ (tid >>> 4)) & stripeMask);
        }

        private long[] lockAllWriteStripes() {
            int n = readStripes.length;
            long[] stamps = new long[n];
            for (int i = 0; i < n; i++) {
                stamps[i] = readStripes[i].lock.writeLock();
            }
            return stamps;
        }

        private void unlockAllWriteStripes(long[] stamps) {
            for (int i = stamps.length - 1; i >= 0; i--) {
                readStripes[i].lock.unlockWrite(stamps[i]);
            }
        }

        ByteBuffer get(long tableId, long blockOffset) {
            int stripe = readStripeIndex();
            long stamp = readStripes[stripe].lock.readLock();
            try {
                Node node = index.get(tableId, blockOffset);
                if (node == null) {
                    statistics.miss();
                    return null;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                ByteBuffer src = node.buffer;
                int pos = src.position();
                int len = src.remaining();
                byte[] copy = new byte[len];
                src.get(pos, copy, 0, len);
                return ByteBuffer.wrap(copy);
            } finally {
                readStripes[stripe].lock.unlockRead(stamp);
            }
        }

        <T> T query(long tableId, long blockOffset, Function<ByteBuffer, T> reader, T missSentinel) {
            int stripe = readStripeIndex();
            long stamp = readStripes[stripe].lock.readLock();
            try {
                Node node = index.get(tableId, blockOffset);
                if (node == null) {
                    statistics.miss();
                    return missSentinel;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                return reader.apply(node.buffer.asReadOnlyBuffer());
            } finally {
                readStripes[stripe].lock.unlockRead(stamp);
            }
        }

        <P, T> T queryReadOnly(
                long tableId, long blockOffset, P param, BiFunction<ByteBuffer, P, T> reader, T missSentinel) {
            int stripe = readStripeIndex();
            long stamp = readStripes[stripe].lock.readLock();
            try {
                Node node = index.get(tableId, blockOffset);
                if (node == null) {
                    statistics.miss();
                    return missSentinel;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                return reader.apply(node.readOnlyView, param);
            } finally {
                readStripes[stripe].lock.unlockRead(stamp);
            }
        }

        <P1, P2, R> R queryReadOnly(
                long tableId,
                long blockOffset,
                P1 param1,
                P2 param2,
                long timestamp,
                BlockReadQuery<P1, P2, R> reader,
                R missSentinel,
                boolean countMiss) {
            int stripe = readStripeIndex();
            long stamp = countMiss
                    ? readStripes[stripe].lock.readLock()
                    : readStripes[stripe].lock.tryReadLock();
            if (stamp == 0L) {
                return missSentinel;
            }
            try {
                Node node = index.get(tableId, blockOffset);
                if (node == null) {
                    if (countMiss) {
                        statistics.miss();
                    }
                    return missSentinel;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                return reader.apply(node.readOnlyView, param1, param2, timestamp);
            } finally {
                readStripes[stripe].lock.unlockRead(stamp);
            }
        }

        void put(long tableId, long blockOffset, ByteBuffer data) {
            int dataLen = data.remaining();
            int entryBytes = DirectBufferPool.alignedSize(dataLen);
            long curMax = this.maxBytes;
            if (byteBounded && (curMax <= 0L || entryBytes > curMax)) {
                return;
            }
            if (readStripes.length == 1) {
                long stamp = readStripes[0].lock.writeLock();
                try {
                    putLocked(tableId, blockOffset, data, dataLen, entryBytes);
                } finally {
                    readStripes[0].lock.unlockWrite(stamp);
                }
                return;
            }
            long[] stamps = lockAllWriteStripes();
            try {
                putLocked(tableId, blockOffset, data, dataLen, entryBytes);
            } finally {
                unlockAllWriteStripes(stamps);
            }
        }

        private void putLocked(long tableId, long blockOffset, ByteBuffer data, int dataLen, int entryBytes) {
            if (capacity <= 0 || index.get(tableId, blockOffset) != null) {
                return;
            }
            long curMax = this.maxBytes;
            if (byteBounded && (curMax <= 0L || entryBytes > curMax)) {
                return;
            }
            boolean goingToMain = mainCapacity > 0 && ghostSet.contains(tableId, blockOffset);
            while (index.size() >= capacity
                    || (byteBounded && usedBytes + entryBytes > curMax)) {
                if (!evictOne(entryBytes, goingToMain)) {
                    break;
                }
            }
            // S3-FIFO 扫描溢出收敛：一旦 Main 已持有热点块，非 Ghost 新块严格受 smallMaxBytes（10%）约束，
            // 防止一次性冷扫借用剩余空间膨胀后长期霸占 >50% 堆外缓存（无锯齿抖动）
            if (byteBounded && !goingToMain && !mainQueue.isEmpty() && smallMaxBytes > 0L) {
                while (smallBytes + entryBytes > smallMaxBytes && !smallQueue.isEmpty()) {
                    if (!evictFromSmall()) {
                        break;
                    }
                }
            }
            if (byteBounded && usedBytes + entryBytes > curMax) {
                return;
            }
            ByteBuffer copy = memoryPool.allocateRaw(dataLen);
            boolean installed = false;
            Node node = null;
            boolean addedToMain = false;
            boolean addedToSmall = false;
            boolean putInIndex = false;
            int allocatedBytes = copy.capacity();
            try {
                copy.put(data.duplicate());
                copy.flip();
                node = new Node(tableId, blockOffset, copy, dataLen);
                boolean toMain = mainCapacity > 0 && ghostSet.contains(tableId, blockOffset);
                node.inMain = toMain;
                index.put(tableId, blockOffset, node);
                putInIndex = true;
                if (toMain) {
                    mainQueue.addLast(node);
                    addedToMain = true;
                    ghostSet.remove(tableId, blockOffset);
                    mainBytes += allocatedBytes;
                } else {
                    smallQueue.addLast(node);
                    addedToSmall = true;
                    smallBytes += allocatedBytes;
                }
                usedBytes = smallBytes + mainBytes;
                payloadBytes += dataLen;
                publishByteGauges();
                installed = true;
            } finally {
                if (!installed) {
                    if (addedToMain) {
                        mainQueue.removeLastOccurrence(node);
                    }
                    if (addedToSmall) {
                        smallQueue.removeLastOccurrence(node);
                    }
                    if (putInIndex) {
                        index.remove(tableId, blockOffset);
                    }
                    memoryPool.release(copy);
                }
            }
        }

        private static void bumpFreqIfBelowMax(Node node) {
            int f = node.freq;
            if (f < MAX_FREQ) {
                NODE_FREQ.compareAndSet(node, f, f + 1);
            }
        }

        private boolean evictOne(int incomingBytes, boolean goingToMain) {
            while (!smallQueue.isEmpty() || !mainQueue.isEmpty()) {
                boolean smallOver = !smallQueue.isEmpty() && (
                        smallQueue.size() > smallCapacity
                                || (!goingToMain && smallQueue.size() >= smallCapacity)
                                || (smallMaxBytes > 0L && (smallBytes > smallMaxBytes
                                        || (!goingToMain && smallBytes + incomingBytes > smallMaxBytes))));
                if (smallOver || mainQueue.isEmpty()) {
                    if (evictFromSmall()) {
                        return true;
                    }
                } else {
                    if (evictFromMain()) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean evictFromSmall() {
            while (!smallQueue.isEmpty()) {
                Node head = smallQueue.pollFirst();
                if (head.removed) {
                    continue;
                }
                if (head.freq > 0 && mainCapacity > 0) {
                    int cap = head.buffer.capacity();
                    head.freq = 0;
                    head.inMain = true;
                    smallBytes = Math.max(0L, smallBytes - cap);
                    mainBytes += cap;
                    usedBytes = smallBytes + mainBytes;
                    publishByteGauges();
                    mainQueue.addLast(head);
                    boolean mainOver = mainQueue.size() > mainCapacity
                            || (mainMaxBytes > 0L && mainBytes > mainMaxBytes);
                    if (mainOver) {
                        return evictFromMain();
                    }
                    if (!smallQueue.isEmpty()) {
                        continue;
                    }
                    return evictFromMain();
                }
                evictNode(head, true);
                return true;
            }
            return false;
        }

        private boolean evictFromMain() {
            while (!mainQueue.isEmpty()) {
                Node head = mainQueue.pollFirst();
                if (head.removed) {
                    continue;
                }
                int f = head.freq;
                if (f > 0) {
                    head.freq = f - 1;
                    mainQueue.addLast(head);
                } else {
                    evictNode(head, false);
                    return true;
                }
            }
            return false;
        }

        private void evictNode(Node node, boolean recordGhost) {
            node.removed = true;
            index.remove(node.tableId, node.blockOffset);
            int cap = node.buffer.capacity();
            if (node.inMain) {
                mainBytes = Math.max(0L, mainBytes - cap);
            } else {
                smallBytes = Math.max(0L, smallBytes - cap);
            }
            usedBytes = smallBytes + mainBytes;
            payloadBytes = Math.max(0L, payloadBytes - node.payloadLen);
            publishByteGauges();
            memoryPool.release(node.buffer);
            statistics.eviction();
            if (recordGhost && mainCapacity > 0) {
                ghostSet.add(node.tableId, node.blockOffset);
            }
        }

        void invalidate(long tableId) {
            long[] stamps = lockAllWriteStripes();
            try {
                boolean anyRemoved = index.removeByTableId(tableId, node -> {
                    node.removed = true;
                    int cap = node.buffer.capacity();
                    if (node.inMain) {
                        mainBytes = Math.max(0L, mainBytes - cap);
                    } else {
                        smallBytes = Math.max(0L, smallBytes - cap);
                    }
                    payloadBytes = Math.max(0L, payloadBytes - node.payloadLen);
                    memoryPool.release(node.buffer);
                });
                if (anyRemoved) {
                    usedBytes = smallBytes + mainBytes;
                    publishByteGauges();
                    smallQueue.removeIf(n -> n.removed);
                    mainQueue.removeIf(n -> n.removed);
                }
                ghostSet.removeByTableId(tableId);
            } finally {
                unlockAllWriteStripes(stamps);
            }
        }

        void clear() {
            long[] stamps = lockAllWriteStripes();
            try {
                clearLocked();
            } finally {
                unlockAllWriteStripes(stamps);
            }
        }

        private void clearLocked() {
            index.clear(node -> {
                node.removed = true;
                memoryPool.release(node.buffer);
            });
            smallQueue.clear();
            mainQueue.clear();
            ghostSet.clear();
            smallBytes = 0L;
            mainBytes = 0L;
            usedBytes = 0L;
            payloadBytes = 0L;
            publishByteGauges();
        }

        private void publishByteGauges() {
            smallBytesGauge.set(smallBytes);
            mainBytesGauge.set(mainBytes);
            usedBytesGauge.set(usedBytes);
            payloadBytesGauge.set(payloadBytes);
        }

        long usedBytes() {
            return usedBytesGauge.get();
        }

        long payloadBytes() {
            return payloadBytesGauge.get();
        }

        long smallBytes() {
            return smallBytesGauge.get();
        }

        long mainBytes() {
            return mainBytesGauge.get();
        }

        int size() {
            long stamp = readStripes[0].lock.readLock();
            try {
                return index.size();
            } finally {
                readStripes[0].lock.unlockRead(stamp);
            }
        }

        int maxProbeLength() {
            long stamp = readStripes[0].lock.readLock();
            try {
                return index.maxProbeLength();
            } finally {
                readStripes[0].lock.unlockRead(stamp);
            }
        }
    }

    /**
     * 原生 {@code (long tableId, long blockOffset) -> Node} 线性探查开放定址表（Stage 3.5 / ADR-0406 P3 Redline 2）：
     * 采用 Knuth Algorithm R 后移删除（Backward-Shift Deletion），零墓碑、高频淘汰探查链绝不退化为 O(N)。
     */
    private static final class NativeNodeMap {
        private static final int MIN_CAPACITY = 16;

        private long[] tableIds;
        private long[] offsets;
        private Node[] values;
        private int mask;
        private int resizeThreshold;
        private int size;

        NativeNodeMap(int expectedEntries) {
            int cap = tableSizeFor(expectedEntries);
            this.tableIds = new long[cap];
            this.offsets = new long[cap];
            this.values = new Node[cap];
            this.mask = cap - 1;
            this.resizeThreshold = thresholdFor(cap);
        }

        private static int tableSizeFor(int expected) {
            long needed = Math.max(MIN_CAPACITY, ((long) Math.max(1, expected) * 16L) / 10L + 1L);
            if (needed >= (1L << 30)) {
                return 1 << 30;
            }
            int highest = Integer.highestOneBit((int) needed);
            return highest == needed ? highest : highest << 1;
        }

        private static int thresholdFor(int cap) {
            return Math.max(1, (cap * 13) / 20); // 65% 负载因子
        }

        int size() {
            return size;
        }

        Node get(long tableId, long blockOffset) {
            int m = mask;
            int slot = CacheKey.hash(tableId, blockOffset) & m;
            Node[] vals = values;
            long[] tids = tableIds;
            long[] offs = offsets;
            while (true) {
                Node cur = vals[slot];
                if (cur == null) {
                    return null;
                }
                if (tids[slot] == tableId && offs[slot] == blockOffset) {
                    return cur;
                }
                slot = (slot + 1) & m;
            }
        }

        void put(long tableId, long blockOffset, Node node) {
            if (size >= resizeThreshold) {
                rehash(values.length << 1);
            }
            int m = mask;
            int slot = CacheKey.hash(tableId, blockOffset) & m;
            while (true) {
                Node cur = values[slot];
                if (cur == null) {
                    tableIds[slot] = tableId;
                    offsets[slot] = blockOffset;
                    values[slot] = node;
                    size++;
                    return;
                }
                if (tableIds[slot] == tableId && offsets[slot] == blockOffset) {
                    values[slot] = node;
                    return;
                }
                slot = (slot + 1) & m;
            }
        }

        void remove(long tableId, long blockOffset) {
            int m = mask;
            int slot = CacheKey.hash(tableId, blockOffset) & m;
            while (true) {
                Node cur = values[slot];
                if (cur == null) {
                    return;
                }
                if (tableIds[slot] == tableId && offsets[slot] == blockOffset) {
                    size--;
                    backwardShiftDelete(slot);
                    return;
                }
                slot = (slot + 1) & m;
            }
        }

        boolean removeByTableId(long targetTableId, java.util.function.Consumer<Node> onRemoved) {
            boolean any = false;
            int cap = values.length;
            int i = 0;
            while (i < cap) {
                Node cur = values[i];
                if (cur != null && tableIds[i] == targetTableId) {
                    size--;
                    onRemoved.accept(cur);
                    backwardShiftDelete(i);
                    any = true;
                    // 后移删除可能把后方其他槽位搬入位置 i，不递增 i 继续原地核查
                } else {
                    i++;
                }
            }
            return any;
        }

        void clear(java.util.function.Consumer<Node> onCleared) {
            for (int i = 0; i < values.length; i++) {
                Node cur = values[i];
                if (cur != null) {
                    onCleared.accept(cur);
                    values[i] = null;
                    tableIds[i] = 0L;
                    offsets[i] = 0L;
                }
            }
            size = 0;
        }

        int maxProbeLength() {
            int max = 0;
            int m = mask;
            for (int i = 0; i < values.length; i++) {
                if (values[i] != null) {
                    int natural = CacheKey.hash(tableIds[i], offsets[i]) & m;
                    int dist = ((i - natural) & m) + 1;
                    if (dist > max) {
                        max = dist;
                    }
                }
            }
            return max;
        }

        /** Knuth Algorithm R（6.4R）后移删除：严格维护线性探查链连续性，零墓碑残留。 */
        private void backwardShiftDelete(int hole) {
            int m = mask;
            int scan = (hole + 1) & m;
            while (values[scan] != null) {
                int natural = CacheKey.hash(tableIds[scan], offsets[scan]) & m;
                if (((hole - natural) & m) < ((scan - natural) & m)) {
                    tableIds[hole] = tableIds[scan];
                    offsets[hole] = offsets[scan];
                    values[hole] = values[scan];
                    hole = scan;
                }
                scan = (scan + 1) & m;
            }
            values[hole] = null;
            tableIds[hole] = 0L;
            offsets[hole] = 0L;
        }

        private void rehash(int newCap) {
            long[] oldT = tableIds;
            long[] oldO = offsets;
            Node[] oldV = values;
            long[] newT = new long[newCap];
            long[] newO = new long[newCap];
            Node[] newV = new Node[newCap];
            int newMask = newCap - 1;
            for (int i = 0; i < oldV.length; i++) {
                Node v = oldV[i];
                if (v != null) {
                    long tid = oldT[i];
                    long off = oldO[i];
                    int slot = CacheKey.hash(tid, off) & newMask;
                    while (newV[slot] != null) {
                        slot = (slot + 1) & newMask;
                    }
                    newT[slot] = tid;
                    newO[slot] = off;
                    newV[slot] = v;
                }
            }
            this.tableIds = newT;
            this.offsets = newO;
            this.values = newV;
            this.mask = newMask;
            this.resizeThreshold = thresholdFor(newCap);
        }
    }

    /**
     * 原生双长整型有界 FIFO Ghost 集合（开放定址 Knuth 后移删除 + 紧凑双数组环形队列）：
     * 零 {@code CacheKey} / {@code LinkedHashMap$Entry} 对象分配，按序淘汰最老 Ghost 键。
     */
    private static final class NativeGhostSet {
        private static final int MIN_CAPACITY = 16;

        private final int maxEntries;
        private long[] tableIds;
        private long[] offsets;
        private byte[] occupied;
        private int mask;
        private int resizeThreshold;
        private int size;

        private long[] fifoTableIds;
        private long[] fifoOffsets;
        private int fifoHead;
        private int fifoTail;
        private int fifoSize;

        NativeGhostSet(int maxEntries, int initialHint) {
            this.maxEntries = Math.max(1, maxEntries);
            int initExpected = Math.min(this.maxEntries, Math.max(8, initialHint));
            int cap = tableSizeFor(initExpected);
            this.tableIds = new long[cap];
            this.offsets = new long[cap];
            this.occupied = new byte[cap];
            this.mask = cap - 1;
            this.resizeThreshold = thresholdFor(cap);
            int initFifo = Math.max(16, Math.min(this.maxEntries * 2, initExpected * 2));
            this.fifoTableIds = new long[initFifo];
            this.fifoOffsets = new long[initFifo];
        }

        private static int tableSizeFor(int expected) {
            long needed = Math.max(MIN_CAPACITY, ((long) Math.max(1, expected) * 16L) / 10L + 1L);
            if (needed >= (1L << 30)) {
                return 1 << 30;
            }
            int highest = Integer.highestOneBit((int) needed);
            return highest == needed ? highest : highest << 1;
        }

        private static int thresholdFor(int cap) {
            return Math.max(1, (cap * 13) / 20);
        }

        boolean contains(long tableId, long blockOffset) {
            if (size == 0) {
                return false;
            }
            int m = mask;
            int slot = CacheKey.hash(tableId, blockOffset) & m;
            while (occupied[slot] != 0) {
                if (tableIds[slot] == tableId && offsets[slot] == blockOffset) {
                    return true;
                }
                slot = (slot + 1) & m;
            }
            return false;
        }

        boolean remove(long tableId, long blockOffset) {
            if (size == 0) {
                return false;
            }
            int m = mask;
            int slot = CacheKey.hash(tableId, blockOffset) & m;
            while (occupied[slot] != 0) {
                if (tableIds[slot] == tableId && offsets[slot] == blockOffset) {
                    size--;
                    backwardShiftDelete(slot);
                    return true;
                }
                slot = (slot + 1) & m;
            }
            return false;
        }

        void add(long tableId, long blockOffset) {
            if (contains(tableId, blockOffset)) {
                return;
            }
            while (size >= maxEntries) {
                if (!evictOldest()) {
                    break;
                }
            }
            if (size >= resizeThreshold) {
                rehash(occupied.length << 1);
            }
            int m = mask;
            int slot = CacheKey.hash(tableId, blockOffset) & m;
            while (occupied[slot] != 0) {
                slot = (slot + 1) & m;
            }
            tableIds[slot] = tableId;
            offsets[slot] = blockOffset;
            occupied[slot] = 1;
            size++;
            enqueueFifo(tableId, blockOffset);
        }

        void removeByTableId(long targetTableId) {
            if (size == 0) {
                return;
            }
            int cap = occupied.length;
            int i = 0;
            while (i < cap) {
                if (occupied[i] != 0 && tableIds[i] == targetTableId) {
                    size--;
                    backwardShiftDelete(i);
                } else {
                    i++;
                }
            }
            if (size == 0) {
                fifoHead = 0;
                fifoTail = 0;
                fifoSize = 0;
            }
        }

        void clear() {
            Arrays.fill(occupied, (byte) 0);
            size = 0;
            fifoHead = 0;
            fifoTail = 0;
            fifoSize = 0;
        }

        private void enqueueFifo(long tableId, long blockOffset) {
            if (fifoSize >= fifoTableIds.length) {
                compactOrGrowFifo();
            }
            fifoTableIds[fifoTail] = tableId;
            fifoOffsets[fifoTail] = blockOffset;
            fifoTail++;
            if (fifoTail == fifoTableIds.length) {
                fifoTail = 0;
            }
            fifoSize++;
        }

        private int findSlot(long tableId, long blockOffset) {
            if (size == 0) {
                return -1;
            }
            int m = mask;
            int slot = CacheKey.hash(tableId, blockOffset) & m;
            while (occupied[slot] != 0) {
                if (tableIds[slot] == tableId && offsets[slot] == blockOffset) {
                    return slot;
                }
                slot = (slot + 1) & m;
            }
            return -1;
        }

        private boolean evictOldest() {
            while (fifoSize > 0) {
                long tid = fifoTableIds[fifoHead];
                long off = fifoOffsets[fifoHead];
                fifoHead++;
                if (fifoHead == fifoTableIds.length) {
                    fifoHead = 0;
                }
                fifoSize--;
                if (remove(tid, off)) {
                    return true;
                }
            }
            return false;
        }

        private void compactOrGrowFifo() {
            int minCapForNextInsert = Math.max(16, size + 1);
            int targetCap = (size * 2 < fifoTableIds.length)
                    ? Math.max(minCapForNextInsert, fifoTableIds.length)
                    : Math.max(minCapForNextInsert, Math.max(maxEntries + 16, fifoTableIds.length * 2));
            long[] newT = new long[targetCap];
            long[] newO = new long[targetCap];
            boolean[] seen = new boolean[occupied.length];
            int idx = 0;
            int pos = fifoHead;
            for (int i = 0; i < fifoSize; i++) {
                long tid = fifoTableIds[pos];
                long off = fifoOffsets[pos];
                if (++pos == fifoTableIds.length) {
                    pos = 0;
                }
                int slot = findSlot(tid, off);
                if (slot >= 0 && !seen[slot]) {
                    seen[slot] = true;
                    if (idx >= targetCap) {
                        targetCap = Math.max(targetCap * 2, idx + 16);
                        newT = Arrays.copyOf(newT, targetCap);
                        newO = Arrays.copyOf(newO, targetCap);
                    }
                    newT[idx] = tid;
                    newO[idx] = off;
                    idx++;
                }
            }
            if (idx >= targetCap) {
                targetCap = Math.max(targetCap * 2, idx + 16);
                newT = Arrays.copyOf(newT, targetCap);
                newO = Arrays.copyOf(newO, targetCap);
            }
            this.fifoTableIds = newT;
            this.fifoOffsets = newO;
            this.fifoHead = 0;
            this.fifoTail = idx;
            this.fifoSize = idx;
        }

        private void backwardShiftDelete(int hole) {
            int m = mask;
            int scan = (hole + 1) & m;
            while (occupied[scan] != 0) {
                int natural = CacheKey.hash(tableIds[scan], offsets[scan]) & m;
                if (((hole - natural) & m) < ((scan - natural) & m)) {
                    tableIds[hole] = tableIds[scan];
                    offsets[hole] = offsets[scan];
                    occupied[hole] = 1;
                    hole = scan;
                }
                scan = (scan + 1) & m;
            }
            occupied[hole] = 0;
            tableIds[hole] = 0L;
            offsets[hole] = 0L;
        }

        private void rehash(int newCap) {
            long[] oldT = tableIds;
            long[] oldO = offsets;
            byte[] oldOcc = occupied;
            long[] newT = new long[newCap];
            long[] newO = new long[newCap];
            byte[] newOcc = new byte[newCap];
            int newMask = newCap - 1;
            for (int i = 0; i < oldOcc.length; i++) {
                if (oldOcc[i] != 0) {
                    long tid = oldT[i];
                    long off = oldO[i];
                    int slot = CacheKey.hash(tid, off) & newMask;
                    while (newOcc[slot] != 0) {
                        slot = (slot + 1) & newMask;
                    }
                    newT[slot] = tid;
                    newO[slot] = off;
                    newOcc[slot] = 1;
                }
            }
            this.tableIds = newT;
            this.offsets = newO;
            this.occupied = newOcc;
            this.mask = newMask;
            this.resizeThreshold = thresholdFor(newCap);
        }
    }

    /** 64B 缓存行隔离的悲观读写锁槽，消除单分片热块 64 线程并发读的 CAS 缓存行乒乓。 */
    private static final class PaddedStampedLock {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6;
        final StampedLock lock = new StampedLock();
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6;
    }

    private static final class Node {
        final long tableId;
        final long blockOffset;
        final ByteBuffer buffer;
        final ByteBuffer readOnlyView;
        final int payloadLen;
        volatile int freq;
        boolean inMain;
        boolean removed;

        Node(long tableId, long blockOffset, ByteBuffer buffer, int payloadLen) {
            this.tableId = tableId;
            this.blockOffset = blockOffset;
            this.buffer = buffer;
            this.readOnlyView = buffer.asReadOnlyBuffer().order(ByteOrder.BIG_ENDIAN);
            this.payloadLen = payloadLen;
        }
    }
}
