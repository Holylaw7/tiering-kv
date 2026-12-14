package io.tieringkv.storage.memory;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 内存计量：统计 usedBytes / maxBytes，并持有淘汰回调（锁外触发）。
 *
 * <p>TD-083 + v7.1.0 ZGC 加固：只按"键 + 值字节数"计量可能低估真实占用，
 * 但直接比较 {@code Runtime.totalMemory() - freeMemory()} 会在 JDK 25
 * Generational ZGC 高吞吐下被年轻代未回收瞬态垃圾误判 OOM。因此堆兜底改由
 * {@link MemoryPoolMXBean} 采样 Old/Tenured 池的 {@code collectionUsage}
 * （首轮 Old Gen GC 前回退 Old 池当前晋升占用，完全排除 Young/Eden 瞬态垃圾，
 * 50ms 节流采样避免热路径 JNI 分配）；逻辑计量 {@code usedBytes > maxBytes}
 * 仍每次同步精确判定。
 */
public final class MemoryManager {

    private static final long HEAP_SAMPLE_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);

    private volatile long maxBytes;
    private final long heapLimitBytes;
    private final MemoryPoolMXBean oldGenPool;
    private final LongSupplier customHeapPressureSupplier;
    private final AtomicLong nextHeapSampleNanos = new AtomicLong();
    private volatile long cachedOldGenBytes;

    private final AtomicLong usedBytes = new AtomicLong();
    private volatile EvictionCallback evictionCallback;

    public MemoryManager(long maxBytes) {
        this(maxBytes, defaultHeapLimit());
    }

    /** 测试/定制用：heapLimitBytes<=0 表示只按计量值判定（旧行为）。 */
    public MemoryManager(long maxBytes, long heapLimitBytes) {
        this(maxBytes, heapLimitBytes, null);
    }

    /** 构造器重载（单测注入确定性老年代水位探针用）。 */
    public MemoryManager(long maxBytes, long heapLimitBytes, LongSupplier customHeapPressureSupplier) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        this.maxBytes = maxBytes;
        this.heapLimitBytes = heapLimitBytes;
        this.customHeapPressureSupplier = customHeapPressureSupplier;
        this.oldGenPool = customHeapPressureSupplier == null ? resolveOldGenPool() : null;
        if (this.oldGenPool != null && heapLimitBytes > 0) {
            this.cachedOldGenBytes = sampleOldGenBytes(this.oldGenPool);
            this.nextHeapSampleNanos.set(System.nanoTime() + HEAP_SAMPLE_INTERVAL_NANOS);
        }
    }

    private static long defaultHeapLimit() {
        double ratio = 0.9;
        String raw = System.getProperty("tieringkv.memory.heap-ratio");
        if (raw != null && !raw.isBlank()) {
            try {
                ratio = Double.parseDouble(raw.trim());
            } catch (NumberFormatException ignored) {
                // 非法配置退回默认值
            }
        }
        if (ratio <= 0 || ratio > 1) {
            ratio = 0.9;
        }
        return (long) (Runtime.getRuntime().maxMemory() * ratio);
    }

    static MemoryPoolMXBean resolveOldGenPool() {
        List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans();
        for (int i = 0; i < pools.size(); i++) {
            MemoryPoolMXBean pool = pools.get(i);
            if (pool.getType() != MemoryType.HEAP) {
                continue;
            }
            String name = pool.getName();
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.contains("old") || lower.contains("tenured")) {
                return pool;
            }
        }
        return null;
    }

    static long sampleOldGenBytes(MemoryPoolMXBean pool) {
        if (pool == null) {
            return 0L;
        }
        MemoryUsage collection = pool.getCollectionUsage();
        if (collection != null && collection.getUsed() > 0L) {
            return collection.getUsed();
        }
        // 首轮 Old Gen GC 发生前，读取 Old/Tenured 池当前晋升占用（完全排除 Young/Eden 瞬态垃圾）
        MemoryUsage current = pool.getUsage();
        return current == null ? 0L : Math.max(0L, current.getUsed());
    }

    public void setEvictionCallback(EvictionCallback callback) {
        this.evictionCallback = callback;
    }

    public EvictionCallback evictionCallback() {
        return evictionCallback;
    }

    public void add(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("negative delta");
        }
        usedBytes.addAndGet(bytes);
    }

    public void remove(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("negative delta");
        }
        usedBytes.updateAndGet(current -> Math.max(0, current - bytes));
    }

    public long usedBytes() {
        return usedBytes.get();
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** 运行期动态调整内存上限（供 CONFIG SET maxmemory 接线）。 */
    public void setMaxBytes(long maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        this.maxBytes = maxBytes;
    }

    /** 当前 JVM 总堆占用（total - free，供可观测诊断使用）。 */
    public long heapUsedBytes() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    /** 当前用于 OOM 兜底判定的老年代真实存活水位（排除 Young/Eden 瞬态垃圾）。 */
    public long heapPressureBytes() {
        if (customHeapPressureSupplier != null) {
            return Math.max(0L, customHeapPressureSupplier.getAsLong());
        }
        if (oldGenPool == null) {
            return 0L;
        }
        long now = System.nanoTime();
        long next = nextHeapSampleNanos.get();
        if (now - next >= 0L && nextHeapSampleNanos.compareAndSet(next, now + HEAP_SAMPLE_INTERVAL_NANOS)) {
            long sampled = sampleOldGenBytes(oldGenPool);
            cachedOldGenBytes = sampled;
            return sampled;
        }
        return cachedOldGenBytes;
    }

    public long heapLimitBytes() {
        return heapLimitBytes;
    }

    /**
     * 计量超限，或老年代真实存活堆占用接近上限（TD-083 + v7.1.0 ZGC 修复）。
     *
     * <p>不在业务请求热路径同步调用 {@code System.gc()}，且绝不因 ZGC/G1 年轻代瞬态垃圾触发误报。
     */
    public boolean isOverLimit() {
        if (usedBytes.get() > maxBytes) {
            return true;
        }
        if (heapLimitBytes <= 0) {
            return false;
        }
        return heapPressureBytes() > heapLimitBytes;
    }
}
