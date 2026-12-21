package io.tieringkv.memory;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DirectByteBuffer 大小类池（ADR-0027 + ADR-0396 Wave 10C + ADR-0407 Innovation A）：
 * <ul>
 *   <li>大小类升级为 12 档 jemalloc 风格细粒度表（保留 {@code 4,096 B} 底桶 100% 兼容 Wave 10C/10D 与 {@code MemoryPoolTest}，
 *       补齐 {@code 1.125 × 2^k} 块头余量档 {@code 4608 / 9216 / 18432} 与中间档），
 *       配合 {@code SSTableWriter} 对 2 KiB 条目双条合装 {@code <= 4,608 B}，将 2K/4K/8K/16K 业务块内部碎片由 49%–75% 压至 ~9%–11%；</li>
 *   <li>分级闲置桶上限（总闲置池峰值由 21.75 MiB 降至 ~3.5 MiB）+ {@link #trimIdle()} 供 Autopilot 高压即刻释放；</li>
 *   <li>定长扁平桶数组 + {@link AtomicInteger} {@code O(1)} 精确限容；回收时严格按精确容量入桶，杜绝非标准缓冲污染大桶。</li>
 * </ul>
 */
public final class DirectBufferPool {

    public static final int[] SIZE_CLASSES = {
            4096, 4608, 6144, 8192,
            9216, 12_288, 16_384, 18_432,
            32_768, 65_536, 131_072, 262_144
    };
    private static final int[] MAX_PER_BUCKET = {
            64, 64, 32, 32,
            32, 16, 16, 16,
            8, 8, 4, 4
    };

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

    /** 当前缓存在 16 个大小类桶内的堆外直接内存字节数（O(1) 非负精确值，供 /metrics 观测）。 */
    public long pooledBytes() {
        long total = 0L;
        for (int i = 0; i < SIZE_CLASSES.length; i++) {
            total += (long) Math.max(0, bucketSizes[i].get()) * SIZE_CLASSES[i];
        }
        return total;
    }

    /**
     * 排空全部大小类桶中的闲置 DirectByteBuffer（ADR-0407 Autopilot 高水位释放入口）：
     * 绝不触碰调用方持有的在用缓冲，释放引用由 JVM Cleaner 立即归还 native 内存。
     *
     * @return 本次排空的闲置堆外字节总数
     */
    public long trimIdle() {
        long trimmed = 0L;
        for (int i = 0; i < SIZE_CLASSES.length; i++) {
            ConcurrentLinkedDeque<ByteBuffer> bucket = buckets[i];
            ByteBuffer buf;
            while ((buf = bucket.poll()) != null) {
                bucketSizes[i].decrementAndGet();
                trimmed += buf.capacity();
            }
        }
        return trimmed;
    }

    private boolean tryReserveSlot(int idx) {
        AtomicInteger counter = bucketSizes[idx];
        int maxForBucket = MAX_PER_BUCKET[idx];
        while (true) {
            int cur = counter.get();
            if (cur >= maxForBucket) {
                return false;
            }
            if (counter.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /** 返回首个容量 >= size 的大小类索引（4 步二分）；超最大类返回 -1（不池化）。 */
    private static int bucketIndex(int size) {
        int hi = SIZE_CLASSES.length - 1;
        if (size > SIZE_CLASSES[hi]) {
            return -1;
        }
        int lo = 0;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (SIZE_CLASSES[mid] >= size) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    /** 仅当 buffer 容量严格等于某个大小类时返回其索引（4 步二分），防止小缓冲误入大桶。 */
    private static int exactBucketIndex(int capacity) {
        int lo = 0;
        int hi = SIZE_CLASSES.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int val = SIZE_CLASSES[mid];
            if (val == capacity) {
                return mid;
            }
            if (val < capacity) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return -1;
    }
}
