package io.tieringkv.cache.block;

import io.tieringkv.memory.DirectBufferPool;
import io.tieringkv.memory.MemoryPool;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * SSTable Block Cache（ADR-0028 / B3 16 分片 S3-FIFO / ADR-0397 Wave 10D 读写锁升级）：
 *
 * <p>基于 SOSP'23 S3-FIFO 算法：每个分片独立持有悲观读写锁（{@link StampedLock#readLock()}/{@link StampedLock#writeLock()}，
 * 彻底消除 {@code ReentrantReadWriteLock} 每分片 {@code ThreadLocalHoldCounter} 在 64 线程下的哈希冲突与分配风暴，
 * 严禁使用 {@code tryOptimisticRead()} 触碰堆外池内存），由 Small（10% 准入队列）、Main（90% 热块队列）与
 * Ghost（幽灵再准入队列）组成——并发 {@code get()}/{@code query()}/{@code queryReadOnly()} 走共享读锁无阻塞并行，
 * {@code Node.freq} 采用 {@code VarHandle} 饱和懒写（达到 {@code MAX_FREQ=3} 后零写入、零缓存行乒乓），
 * 所有 {@code put()}/驱逐/{@code invalidate()}/{@code clear()} 及其 {@code memoryPool.release()} 均严格在
 * 分片写锁内执行，100% 守住 {@code v6.5.1 P0-10} 零堆外 UAF 红线；容量 &lt; 32 时退化为单分片以保持小容量精确语义。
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

    public BlockCache(CachePolicy policy, MemoryPool memoryPool) {
        this.policy = policy;
        this.memoryPool = memoryPool;
        int totalCapacity = Math.max(0, policy.capacity());
        long totalMaxBytes = Math.max(0L, policy.maxBytes());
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
                    : Math.max(4096L, bytesBase + (i < bytesRem ? 1L : 0L));
            this.shards[i] = new S3FifoShard(cap, shardMaxBytes, memoryPool, statistics);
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
        return shardFor(key).get(key);
    }

    /**
     * 分片读锁内只读访问缓存块（v7.0.1 / Wave 10D）：为通用回调提供独立 {@code asReadOnlyBuffer()} 视图，
     * 省去整块（4–16 KiB）堆数组拷贝，同时池化内存绝不逃逸分片读锁边界（严守 v6.5.1 P0-10 零 UAF 约束）。
     * 块未命中时返回 {@code missSentinel}（允许 {@code reader} 合法返回 {@code null} 表示块命中但键不在块内）。
     */
    public <T> T query(CacheKey key, Function<ByteBuffer, T> reader, T missSentinel) {
        return shardFor(key).query(key, reader, missSentinel);
    }

    /**
     * 多参零分配块内只读回调（Wave 11C / ADR-0401）：配合静态方法引用免去捕获 Lambda 与中间上下文对象分配。
     */
    @FunctionalInterface
    public interface BlockReadQuery<P1, P2, R> {
        R apply(ByteBuffer readOnlyView, P1 param1, P2 param2, long timestamp);
    }

    /**
     * 零分配绝对位置只读访问（ADR-0397 Wave 10D）：直接传入节点预建的只读大端 {@link ByteBuffer} 视图与参数 {@code param}，
     * 消除每次冷读的 {@code DirectByteBuffer.asReadOnlyBuffer()} 与捕获 Lambda 分配；要求 {@code reader} 仅执行绝对偏移读、
     * 不修改视图 {@code position}/{@code limit} 且不将视图逃逸锁外。
     */
    public <P, T> T queryReadOnly(
            CacheKey key, P param, BiFunction<ByteBuffer, P, T> reader, T missSentinel) {
        return shardFor(key).queryReadOnly(key, param, reader, missSentinel);
    }

    /** 多参零分配绝对位置只读访问（Wave 11C / ADR-0401）：严格在分片悲观读锁内执行，绝不逃逸堆外视图。 */
    public <P1, P2, R> R queryReadOnly(
            CacheKey key,
            P1 param1,
            P2 param2,
            long timestamp,
            BlockReadQuery<P1, P2, R> reader,
            R missSentinel) {
        return shardFor(key).queryReadOnly(key, param1, param2, timestamp, reader, missSentinel, true);
    }

    /** 探测式多参只读访问（未命中不递增 miss 统计，供事件循环无磁盘 I/O 命中直出、未命中转异步线程补读）。 */
    public <P1, P2, R> R tryQueryReadOnly(
            CacheKey key,
            P1 param1,
            P2 param2,
            long timestamp,
            BlockReadQuery<P1, P2, R> reader,
            R missSentinel) {
        return shardFor(key).queryReadOnly(key, param1, param2, timestamp, reader, missSentinel, false);
    }

    public void put(CacheKey key, ByteBuffer data) {
        if (policy.capacity() <= 0) {
            return;
        }
        shardFor(key).put(key, data);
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

    /** 配置的最大字节上限（0 表示仅按条目数限容）。 */
    public long maxBytes() {
        return policy.maxBytes();
    }

    public CacheStatistics statistics() {
        return statistics;
    }

    private S3FifoShard shardFor(CacheKey key) {
        if (shardMask == 0) {
            return shards[0];
        }
        // 使用高 4 位选分片，与 HashMap.hash() 所用低位严格正交，杜绝 15/16 桶空闲与红黑树退化
        return shards[(key.hashCode() >>> 28) & shardMask];
    }

    /** 单分片 S3-FIFO 引擎（Wave 10D 升级为 16 分条缓存行隔离悲观 StampedLock）：Small 10% + Main 90% + Ghost。 */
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
        private final long maxBytes;
        private final long smallMaxBytes;
        private final long mainMaxBytes;
        private final int smallCapacity;
        private final int mainCapacity;
        private final int ghostCapacity;
        private final MemoryPool memoryPool;
        private final CacheStatistics statistics;
        private long usedBytes;
        private long smallBytes;
        private long mainBytes;
        private final AtomicLong usedBytesGauge = new AtomicLong();
        private final AtomicLong smallBytesGauge = new AtomicLong();
        private final AtomicLong mainBytesGauge = new AtomicLong();

        private final Map<CacheKey, Node> index;
        private final ArrayDeque<Node> smallQueue;
        private final ArrayDeque<Node> mainQueue;
        private final LinkedHashSet<CacheKey> ghostSet;

        S3FifoShard(int capacity, long maxBytes, MemoryPool memoryPool, CacheStatistics statistics) {
            int maxStripes = capacity >= 32 ? DEFAULT_READ_STRIPES : SMALL_READ_STRIPES;
            int cpuStripes = nextPowerOfTwo(Math.max(1, Runtime.getRuntime().availableProcessors()));
            int stripeCount = Math.min(maxStripes, cpuStripes);
            this.readStripes = new PaddedStampedLock[stripeCount];
            for (int i = 0; i < stripeCount; i++) {
                this.readStripes[i] = new PaddedStampedLock();
            }
            this.stripeMask = stripeCount - 1;
            this.capacity = capacity;
            this.maxBytes = Math.max(0L, maxBytes);
            this.smallCapacity = capacity <= 0 ? 0 : Math.max(1, capacity / 10);
            this.mainCapacity = Math.max(0, capacity - this.smallCapacity);
            this.ghostCapacity = Math.max(1, this.mainCapacity);
            if (this.maxBytes <= 0L) {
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
            this.memoryPool = memoryPool;
            this.statistics = statistics;
            this.index = new HashMap<>(Math.max(16, capacity));
            this.smallQueue = new ArrayDeque<>(Math.max(4, this.smallCapacity + 2));
            this.mainQueue = new ArrayDeque<>(Math.max(8, this.mainCapacity + 2));
            this.ghostSet = new LinkedHashSet<>(Math.max(8, this.ghostCapacity + 2));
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

        ByteBuffer get(CacheKey key) {
            int stripe = readStripeIndex();
            long stamp = readStripes[stripe].lock.readLock();
            try {
                Node node = index.get(key);
                if (node == null) {
                    statistics.miss();
                    return null;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                // v6.5.1 P0-10：在分片悲观读锁内拷贝为独立堆内数组再释放锁，彻底杜绝池回收/淘汰导致的堆外 UAF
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

        <T> T query(CacheKey key, Function<ByteBuffer, T> reader, T missSentinel) {
            int stripe = readStripeIndex();
            long stamp = readStripes[stripe].lock.readLock();
            try {
                Node node = index.get(key);
                if (node == null) {
                    statistics.miss();
                    return missSentinel;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                // v6.5.1 P0-10 + v7.0.1 + Wave 10D：多核在分片悲观读锁内并行只读访问，池化内存绝不逃逸锁边界
                return reader.apply(node.buffer.asReadOnlyBuffer());
            } finally {
                readStripes[stripe].lock.unlockRead(stamp);
            }
        }

        <P, T> T queryReadOnly(CacheKey key, P param, BiFunction<ByteBuffer, P, T> reader, T missSentinel) {
            int stripe = readStripeIndex();
            long stamp = readStripes[stripe].lock.readLock();
            try {
                Node node = index.get(key);
                if (node == null) {
                    statistics.miss();
                    return missSentinel;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                // 零分配复用预建只读视图；回调仅执行绝对偏移读且严禁逃逸读锁
                return reader.apply(node.readOnlyView, param);
            } finally {
                readStripes[stripe].lock.unlockRead(stamp);
            }
        }

        <P1, P2, R> R queryReadOnly(
                CacheKey key,
                P1 param1,
                P2 param2,
                long timestamp,
                BlockReadQuery<P1, P2, R> reader,
                R missSentinel,
                boolean countMiss) {
            int stripe = readStripeIndex();
            long stamp = readStripes[stripe].lock.readLock();
            try {
                Node node = index.get(key);
                if (node == null) {
                    if (countMiss) {
                        statistics.miss();
                    }
                    return missSentinel;
                }
                bumpFreqIfBelowMax(node);
                statistics.hit();
                // Wave 11C / P0-10：在分片悲观读锁内完成零切片绝对偏移拷出，堆外视图绝不逃逸
                return reader.apply(node.readOnlyView, param1, param2, timestamp);
            } finally {
                readStripes[stripe].lock.unlockRead(stamp);
            }
        }

        void put(CacheKey key, ByteBuffer data) {
            int dataLen = data.remaining();
            int entryBytes = DirectBufferPool.alignedSize(dataLen);
            // 防巨型单块洗池护栏：超整分片字节配额的超大块直接跳过缓存，不驱逐热块
            if (maxBytes > 0L && entryBytes > maxBytes) {
                return;
            }
            if (readStripes.length == 1) {
                long stamp = readStripes[0].lock.writeLock();
                try {
                    putLocked(key, data, dataLen, entryBytes);
                } finally {
                    readStripes[0].lock.unlockWrite(stamp);
                }
                return;
            }
            long[] stamps = lockAllWriteStripes();
            try {
                putLocked(key, data, dataLen, entryBytes);
            } finally {
                unlockAllWriteStripes(stamps);
            }
        }

        private void putLocked(CacheKey key, ByteBuffer data, int dataLen, int entryBytes) {
            if (capacity <= 0 || index.containsKey(key)) {
                return;
            }
            boolean goingToMain = mainCapacity > 0 && ghostSet.contains(key);
            while (index.size() >= capacity
                    || (maxBytes > 0L && usedBytes + entryBytes > maxBytes)) {
                if (!evictOne(entryBytes, goingToMain)) {
                    break;
                }
            }
            if (maxBytes > 0L && usedBytes + entryBytes > maxBytes) {
                return;
            }
            ByteBuffer copy = memoryPool.allocateRaw(dataLen);
            boolean installed = false;
            try {
                copy.put(data.duplicate());
                copy.flip();
                Node node = new Node(key, copy);
                int allocatedBytes = copy.capacity();
                if (mainCapacity > 0 && ghostSet.remove(key)) {
                    // Ghost 再准入：二次出现的冷块直接进入 Main 队列
                    node.inMain = true;
                    mainQueue.addLast(node);
                    mainBytes += allocatedBytes;
                } else {
                    node.inMain = false;
                    smallQueue.addLast(node);
                    smallBytes += allocatedBytes;
                }
                index.put(key, node);
                usedBytes = smallBytes + mainBytes;
                publishByteGauges();
                installed = true;
            } finally {
                if (!installed) {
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
                    // 若未满 Main 且 Small 还有剩余，继续在 Small 找 freq=0 候选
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
            index.remove(node.key);
            int cap = node.buffer.capacity();
            if (node.inMain) {
                mainBytes = Math.max(0L, mainBytes - cap);
            } else {
                smallBytes = Math.max(0L, smallBytes - cap);
            }
            usedBytes = smallBytes + mainBytes;
            publishByteGauges();
            memoryPool.release(node.buffer);
            statistics.eviction();
            if (recordGhost && mainCapacity > 0) {
                ghostSet.remove(node.key);
                ghostSet.add(node.key);
                while (ghostSet.size() > ghostCapacity) {
                    Iterator<CacheKey> it = ghostSet.iterator();
                    it.next();
                    it.remove();
                }
            }
        }

        void invalidate(long tableId) {
            long[] stamps = lockAllWriteStripes();
            try {
                boolean anyRemoved = false;
                Iterator<Map.Entry<CacheKey, Node>> it = index.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<CacheKey, Node> entry = it.next();
                    if (entry.getKey().tableId() == tableId) {
                        Node node = entry.getValue();
                        node.removed = true;
                        int cap = node.buffer.capacity();
                        if (node.inMain) {
                            mainBytes = Math.max(0L, mainBytes - cap);
                        } else {
                            smallBytes = Math.max(0L, smallBytes - cap);
                        }
                        memoryPool.release(node.buffer);
                        it.remove();
                        anyRemoved = true;
                    }
                }
                if (anyRemoved) {
                    usedBytes = smallBytes + mainBytes;
                    publishByteGauges();
                    smallQueue.removeIf(n -> n.removed);
                    mainQueue.removeIf(n -> n.removed);
                }
                ghostSet.removeIf(k -> k.tableId() == tableId);
            } finally {
                unlockAllWriteStripes(stamps);
            }
        }

        void clear() {
            long[] stamps = lockAllWriteStripes();
            try {
                for (Node node : index.values()) {
                    node.removed = true;
                    memoryPool.release(node.buffer);
                }
                index.clear();
                smallQueue.clear();
                mainQueue.clear();
                ghostSet.clear();
                smallBytes = 0L;
                mainBytes = 0L;
                usedBytes = 0L;
                publishByteGauges();
            } finally {
                unlockAllWriteStripes(stamps);
            }
        }

        private void publishByteGauges() {
            smallBytesGauge.set(smallBytes);
            mainBytesGauge.set(mainBytes);
            usedBytesGauge.set(usedBytes);
        }

        long usedBytes() {
            return usedBytesGauge.get();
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
        final CacheKey key;
        final ByteBuffer buffer;
        final ByteBuffer readOnlyView;
        volatile int freq;
        boolean inMain;
        boolean removed;

        Node(CacheKey key, ByteBuffer buffer) {
            this.key = key;
            this.buffer = buffer;
            this.readOnlyView = buffer.asReadOnlyBuffer().order(ByteOrder.BIG_ENDIAN);
        }
    }
}
