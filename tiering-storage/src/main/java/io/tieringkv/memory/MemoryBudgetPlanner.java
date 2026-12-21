package io.tieringkv.memory;

import io.tieringkv.storage.cold.ColdIoOptions;

/**
 * 容器零调优启动期内存配额规划器（Innovation A / ADR-0407）：
 *
 * <p>纯函数、零 I/O，基于 Stage 3.5 云端 NMT/smaps 实测账本推导：
 * <pre>
 *   fixedTax(C) = clamp(128 MiB + 0.04 * C, min(128 MiB, 0.35 * C), 256 MiB)
 *   headroom(C) = (C <= 384 MiB) ? 0.15 * C : max(64 MiB, 0.15 * C)
 *   usable      = max(32 MiB, C - fixedTax(C) - headroom(C))
 *   memLimit    = min(clamp(round4MiB(0.18 * usable), 16 MiB, 4 GiB), max(16 MiB, floor(0.35 * jvmMaxHeap)))
 *   blockCache  = clamp(round4MiB(0.09 * usable), 16 MiB, 512 MiB)  [C <= 512 MiB 钳位 <= 24 MiB]
 * </pre>
 */
public final class MemoryBudgetPlanner {

    private static final long MIB = 1L << 20;
    private static final long FOUR_MIB = 4L << 20;
    private static final long MIN_MEMTABLE_BYTES = 16L << 20;
    private static final long MAX_MEMTABLE_BYTES = 4096L << 20;
    private static final long MIN_BLOCK_CACHE_BYTES = 16L << 20;
    private static final long MAX_BLOCK_CACHE_BYTES = 512L << 20;
    private static final long TINY_CONTAINER_THRESHOLD = 384L << 20;
    private static final long HALF_GIB = 512L << 20;
    private static final long SMALL_CONTAINER_THRESHOLD = 640L << 20;
    private static final long ONE_HALF_GIB = 1536L << 20;
    private static final long TWO_HALF_GIB = 2560L << 20;

    private MemoryBudgetPlanner() {
    }

    public record BudgetPlan(
            long containerLimitBytes,
            long fixedTaxBytes,
            long headroomBytes,
            long usableBytes,
            long memTableLimitBytes,
            long blockCacheMaxBytes,
            int walShards,
            long walMaxSegmentBytes,
            int workerShardCount,
            int migrationWorkers,
            long coldPendingThresholdBytes,
            ColdIoOptions.ColdFadviseMode coldFadviseMode) {
    }

    /** 根据检测到的有限容器内存限额与当前 JVM 最大堆计算推荐配额计划。 */
    public static BudgetPlan plan(long containerLimitBytes, long jvmMaxHeapBytes) {
        if (containerLimitBytes <= 0L) {
            throw new IllegalArgumentException("containerLimitBytes must be positive, got: " + containerLimitBytes);
        }
        long minTax = Math.min(128L * MIB, (long) (containerLimitBytes * 0.35));
        long rawTax = (128L * MIB) + (long) (containerLimitBytes * 0.04);
        long fixedTax = clamp(rawTax, minTax, 256L * MIB);

        long headroom = containerLimitBytes <= TINY_CONTAINER_THRESHOLD
                ? Math.max(16L * MIB, (long) (containerLimitBytes * 0.15))
                : Math.max(64L * MIB, (long) (containerLimitBytes * 0.15));

        long usable = Math.max(32L * MIB, containerLimitBytes - fixedTax - headroom);

        long rawMemTable = clamp(roundTo4MiB((long) (usable * 0.18)), MIN_MEMTABLE_BYTES, MAX_MEMTABLE_BYTES);
        if (containerLimitBytes <= HALF_GIB) {
            rawMemTable = Math.min(rawMemTable, 48L * MIB);
        }
        long memTableLimit = rawMemTable;
        if (jvmMaxHeapBytes > 0L) {
            long heapSafeCap = Math.max(MIN_MEMTABLE_BYTES, (long) (jvmMaxHeapBytes * 0.35));
            memTableLimit = Math.min(memTableLimit, heapSafeCap);
        }

        long rawBlockCache = clamp(roundTo4MiB((long) (usable * 0.09)), MIN_BLOCK_CACHE_BYTES, MAX_BLOCK_CACHE_BYTES);
        if (containerLimitBytes <= HALF_GIB) {
            rawBlockCache = Math.min(rawBlockCache, 24L * MIB);
        }

        int walShards;
        long walMaxSeg;
        int workerShards;
        int migrationWorkers;
        long coldPending;
        ColdIoOptions.ColdFadviseMode fadviseMode;

        if (containerLimitBytes <= SMALL_CONTAINER_THRESHOLD) {
            walShards = 2;
            walMaxSeg = 8L * MIB;
            workerShards = 4;
            migrationWorkers = 1;
            coldPending = 2L * MIB;
            fadviseMode = ColdIoOptions.ColdFadviseMode.ALWAYS;
        } else if (containerLimitBytes <= ONE_HALF_GIB) {
            walShards = 4;
            walMaxSeg = 16L * MIB;
            workerShards = 4;
            migrationWorkers = 2;
            coldPending = 4L * MIB;
            // >= 1 GiB 保留 Profile 默认（compact=ALWAYS / standard=WRITE_SCAN），由运行期 Autopilot 在 total>=88% 按需异步 fadvise
            fadviseMode = null;
        } else if (containerLimitBytes <= TWO_HALF_GIB) {
            walShards = 8;
            walMaxSeg = 32L * MIB;
            workerShards = 8;
            migrationWorkers = 2;
            coldPending = 4L * MIB;
            fadviseMode = null;
        } else {
            walShards = 16;
            walMaxSeg = 64L * MIB;
            workerShards = 16;
            migrationWorkers = 2;
            coldPending = 4L * MIB;
            fadviseMode = null;
        }

        return new BudgetPlan(
                containerLimitBytes,
                fixedTax,
                headroom,
                usable,
                memTableLimit,
                rawBlockCache,
                walShards,
                walMaxSeg,
                workerShards,
                migrationWorkers,
                coldPending,
                fadviseMode);
    }

    private static long roundTo4MiB(long bytes) {
        if (bytes <= 0L) {
            return 0L;
        }
        return ((bytes + (FOUR_MIB / 2L)) / FOUR_MIB) * FOUR_MIB;
    }

    private static long clamp(long v, long min, long max) {
        return Math.max(min, Math.min(max, v));
    }
}
