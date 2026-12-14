package io.tieringkv.cache.block;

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
        int shardCount = computeShardCount(totalCapacity);
        this.shards = new S3FifoShard[shardCount];
        this.shardMask = shardCount - 1;
        int base = shardCount == 0 ? 0 : totalCapacity / shardCount;
        int remainder = shardCount == 0 ? 0 : totalCapacity % shardCount;
        for (int i = 0; i < shardCount; i++) {
            int cap = base + (i < remainder ? 1 : 0);
            this.shards[i] = new S3FifoShard(cap, memoryPool, statistics);
        }
    }

    private static int computeShardCount(int totalCapacity) {
        if (totalCapacity < MIN_ENTRIES_PER_SHARD * 2) {
            return 1;
        }
        int target = Math.min(MAX_SHARDS, totalCapacity / MIN_ENTRIES_PER_SHARD);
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
     * 零分配绝对位置只读访问（ADR-0397 Wave 10D）：直接传入节点预建的只读大端 {@link ByteBuffer} 视图与参数 {@code param}，
     * 消除每次冷读的 {@code DirectByteBuffer.asReadOnlyBuffer()} 与捕获 Lambda 分配；要求 {@code reader} 仅执行绝对偏移读、
     * 不修改视图 {@code position}/{@code limit} 且不将视图逃逸锁外。
     */
    public <P, T> T queryReadOnly(
            CacheKey key, P param, BiFunction<ByteBuffer, P, T> reader, T missSentinel) {
        return shardFor(key).queryReadOnly(key, param, reader, missSentinel);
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

    public CacheStatistics statistics() {
        return statistics;
    }

    private S3FifoShard shardFor(CacheKey key) {
        if (shardMask == 0) {
            return shards[0];
        }
        int h = key.hashCode();
        h ^= (h >>> 16);
        return shards[h & shardMask];
    }

    /** 单分片 S3-FIFO 引擎（Wave 10D 升级为无 ThreadLocal 悲观 StampedLock）：Small 10% + Main 90% + Ghost。 */
    private static final class S3FifoShard {

        private static final VarHandle NODE_FREQ;

        static {
            try {
                NODE_FREQ = MethodHandles.lookup().findVarHandle(Node.class, "freq", int.class);
            } catch (ReflectiveOperationException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        }

        private final StampedLock rwLock = new StampedLock();

        private final int capacity;
        private final int smallCapacity;
        private final int mainCapacity;
        private final int ghostCapacity;
        private final MemoryPool memoryPool;
        private final CacheStatistics statistics;

        private final Map<CacheKey, Node> index;
        private final ArrayDeque<Node> smallQueue;
        private final ArrayDeque<Node> mainQueue;
        private final LinkedHashSet<CacheKey> ghostSet;

        S3FifoShard(int capacity, MemoryPool memoryPool, CacheStatistics statistics) {
            this.capacity = capacity;
            this.smallCapacity = capacity <= 0 ? 0 : Math.max(1, capacity / 10);
            this.mainCapacity = Math.max(0, capacity - this.smallCapacity);
            this.ghostCapacity = Math.max(1, this.mainCapacity);
            this.memoryPool = memoryPool;
            this.statistics = statistics;
            this.index = new HashMap<>(Math.max(16, capacity));
            this.smallQueue = new ArrayDeque<>(Math.max(4, this.smallCapacity + 2));
            this.mainQueue = new ArrayDeque<>(Math.max(8, this.mainCapacity + 2));
            this.ghostSet = new LinkedHashSet<>(Math.max(8, this.ghostCapacity + 2));
        }

        ByteBuffer get(CacheKey key) {
            long stamp = rwLock.readLock();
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
                rwLock.unlockRead(stamp);
            }
        }

        <T> T query(CacheKey key, Function<ByteBuffer, T> reader, T missSentinel) {
            long stamp = rwLock.readLock();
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
                rwLock.unlockRead(stamp);
            }
        }

        <P, T> T queryReadOnly(CacheKey key, P param, BiFunction<ByteBuffer, P, T> reader, T missSentinel) {
            long stamp = rwLock.readLock();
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
                rwLock.unlockRead(stamp);
            }
        }

        void put(CacheKey key, ByteBuffer data) {
            long stamp = rwLock.writeLock();
            try {
                if (capacity <= 0 || index.containsKey(key)) {
                    return;
                }
                while (index.size() >= capacity) {
                    if (!evictOne()) {
                        break;
                    }
                }
                ByteBuffer copy = memoryPool.allocateRaw(data.remaining());
                boolean installed = false;
                try {
                    copy.put(data.duplicate());
                    copy.flip();
                    Node node = new Node(key, copy);
                    if (mainCapacity > 0 && ghostSet.remove(key)) {
                        // Ghost 再准入：二次出现的冷块直接进入 Main 队列
                        mainQueue.addLast(node);
                    } else {
                        smallQueue.addLast(node);
                    }
                    index.put(key, node);
                    installed = true;
                } finally {
                    if (!installed) {
                        memoryPool.release(copy);
                    }
                }
            } finally {
                rwLock.unlockWrite(stamp);
            }
        }

        private static void bumpFreqIfBelowMax(Node node) {
            int f = node.freq;
            if (f < MAX_FREQ) {
                NODE_FREQ.compareAndSet(node, f, f + 1);
            }
        }

        private boolean evictOne() {
            while (!smallQueue.isEmpty() || !mainQueue.isEmpty()) {
                if (smallQueue.size() > smallCapacity || mainQueue.isEmpty()) {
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
                    head.freq = 0;
                    mainQueue.addLast(head);
                    if (mainQueue.size() > mainCapacity) {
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
            long stamp = rwLock.writeLock();
            try {
                boolean anyRemoved = false;
                Iterator<Map.Entry<CacheKey, Node>> it = index.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<CacheKey, Node> entry = it.next();
                    if (entry.getKey().tableId() == tableId) {
                        Node node = entry.getValue();
                        node.removed = true;
                        memoryPool.release(node.buffer);
                        it.remove();
                        anyRemoved = true;
                    }
                }
                if (anyRemoved) {
                    smallQueue.removeIf(n -> n.removed);
                    mainQueue.removeIf(n -> n.removed);
                }
                ghostSet.removeIf(k -> k.tableId() == tableId);
            } finally {
                rwLock.unlockWrite(stamp);
            }
        }

        void clear() {
            long stamp = rwLock.writeLock();
            try {
                for (Node node : index.values()) {
                    node.removed = true;
                    memoryPool.release(node.buffer);
                }
                index.clear();
                smallQueue.clear();
                mainQueue.clear();
                ghostSet.clear();
            } finally {
                rwLock.unlockWrite(stamp);
            }
        }

        int size() {
            long stamp = rwLock.readLock();
            try {
                return index.size();
            } finally {
                rwLock.unlockRead(stamp);
            }
        }
    }

    private static final class Node {
        final CacheKey key;
        final ByteBuffer buffer;
        final ByteBuffer readOnlyView;
        volatile int freq;
        boolean removed;

        Node(CacheKey key, ByteBuffer buffer) {
            this.key = key;
            this.buffer = buffer;
            this.readOnlyView = buffer.asReadOnlyBuffer().order(ByteOrder.BIG_ENDIAN);
        }
    }
}
