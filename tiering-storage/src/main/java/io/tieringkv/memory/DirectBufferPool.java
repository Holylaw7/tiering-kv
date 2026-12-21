package io.tieringkv.memory;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DirectByteBuffer 大小类池（ADR-0027 + ADR-0396 Wave 10C）：
 * <ul>
 *   <li>大小类升级为 4K / 8K / 16K / 64K / 256K：精准装块的新 SSTable 4 KiB 块 100% 命中 4K 桶（省 75% 堆外），
 *       存量 4113B v1 块亦落入 8K 桶而非 16K 桶（省 50% 堆外）；</li>
 *   <li>定长扁平桶数组 + {@link AtomicInteger} {@code O(1)} 精确限容，消除 {@code ConcurrentHashMap} 装箱与
 *       {@code ConcurrentLinkedDeque.size()} {@code O(N)} 遍历；</li>
 *   <li>回收时严格按精确容量入桶，杜绝非标准小缓冲污染大桶导致越界。</li>
 * </ul>
 */
public final class DirectBufferPool {

    public static final int[] SIZE_CLASSES = {4096, 8192, 16_384, 65_536, 262_144};
    private static final int MAX_PER_BUCKET = 64;

    private final AllocationTracker tracker;
    private final ConcurrentLinkedDeque<ByteBuffer>[] buckets;
    private final AtomicInteger[] bucketSizes;

    @SuppressWarnings("unchecked")
    public DirectBufferPool(AllocationTracker tracker) {
        this.tracker = tracker;
        this.buckets = new ConcurrentLinkedDeque[SIZE_CLASSES.length];
        this.bucketSizes = new AtomicInteger[SIZE_CLASSES.length];
        for (int i = 0; i < SIZE_CLASSES.length; i++) {
            this.buckets[i] = new ConcurrentLinkedDeque<>();
            this.bucketSizes[i] = new AtomicInteger();
        }
    }

    public ByteBuffer allocate(int size) {
        int idx = bucketIndex(size);
        if (idx < 0) {
            tracker.recordAllocate(size);
            return ByteBuffer.allocateDirect(size);
        }
        ByteBuffer reused = buckets[idx].poll();
        if (reused != null) {
            bucketSizes[idx].decrementAndGet();
            tracker.recordReuse();
            return reused;
        }
        int bucket = SIZE_CLASSES[idx];
        tracker.recordAllocate(bucket);
        return ByteBuffer.allocateDirect(bucket);
    }

    public void release(ByteBuffer buffer) {
        if (buffer == null || !buffer.isDirect()) {
            return;
        }
        int capacity = buffer.capacity();
        tracker.recordRelease(capacity);
        int idx = exactBucketIndex(capacity);
        if (idx < 0) {
            return; // 非标准大小：直接交给 GC
        }
        if (tryReserveSlot(idx)) {
            buffer.clear();
            buckets[idx].offer(buffer);
        }
    }

    public AllocationTracker tracker() {
        return tracker;
    }

    /** 返回给定请求长度实际占用的堆外池桶字节数（超最大类时按原长直接分配）。 */
    public static int alignedSize(int size) {
        if (size <= 0) {
            return 0;
        }
        int idx = bucketIndex(size);
        return idx < 0 ? size : SIZE_CLASSES[idx];
    }

    /** 当前缓存在 5 个大小类桶内的堆外直接内存字节数（O(1) 非负精确值，供 /metrics 观测）。 */
    public long pooledBytes() {
        long total = 0L;
        for (int i = 0; i < SIZE_CLASSES.length; i++) {
            total += (long) Math.max(0, bucketSizes[i].get()) * SIZE_CLASSES[i];
        }
        return total;
    }

    private boolean tryReserveSlot(int idx) {
        AtomicInteger counter = bucketSizes[idx];
        while (true) {
            int cur = counter.get();
            if (cur >= MAX_PER_BUCKET) {
                return false;
            }
            if (counter.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /** 返回首个容量 >= size 的大小类索引；超最大类返回 -1（不池化）。 */
    private static int bucketIndex(int size) {
        for (int i = 0; i < SIZE_CLASSES.length; i++) {
            if (size <= SIZE_CLASSES[i]) {
                return i;
            }
        }
        return -1;
    }

    /** 仅当 buffer 容量严格等于某个大小类时返回其索引，防止小缓冲误入大桶。 */
    private static int exactBucketIndex(int capacity) {
        for (int i = 0; i < SIZE_CLASSES.length; i++) {
            if (capacity == SIZE_CLASSES[i]) {
                return i;
            }
        }
        return -1;
    }
}
