package io.tieringkv.observability;

import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * JVM 堆内/堆外双账本与进程 VmRSS 轻量采样器（v7.3.4 Phase 1）：
 * 纯 JDK 内置 MXBean + Linux {@code /proc/self/status} 只读采集，零三方依赖、零热路径开销（仅观测/诊断按需调用）。
 */
public final class JvmDualLedgerSnapshot {

    private static final Path PROC_SELF_STATUS = Path.of("/proc/self/status");

    public record GcStat(String name, long collectionCount, long collectionTimeMs) {
    }

    public record Snapshot(
            long heapUsedBytes,
            long heapCommittedBytes,
            long heapMaxBytes,
            long nonHeapUsedBytes,
            long directBufferUsedBytes,
            long directBufferCapacityBytes,
            long directBufferCount,
            long mappedBufferUsedBytes,
            long totalGcCount,
            long totalGcTimeMs,
            List<GcStat> gcStats,
            long processRssBytes) {

        public Snapshot {
            gcStats = gcStats == null ? List.of() : List.copyOf(gcStats);
        }
    }

    private JvmDualLedgerSnapshot() {
    }

    /** 采样当前 JVM 堆内、堆外 Direct/Mapped 缓冲、GC 停顿与进程 VmRSS。 */
    public static Snapshot capture() {
        return capture(PROC_SELF_STATUS);
    }

    static Snapshot capture(Path procStatusPath) {
        MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = memoryBean.getHeapMemoryUsage();
        MemoryUsage nonHeap = memoryBean.getNonHeapMemoryUsage();

        long directUsed = 0L;
        long directCap = 0L;
        long directCount = 0L;
        long mappedUsed = 0L;
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName())) {
                directUsed += Math.max(0L, pool.getMemoryUsed());
                directCap += Math.max(0L, pool.getTotalCapacity());
                directCount += Math.max(0L, pool.getCount());
            } else if ("mapped".equals(pool.getName())) {
                mappedUsed += Math.max(0L, pool.getMemoryUsed());
            }
        }

        List<GcStat> gcStats = new ArrayList<>();
        long totalGcCount = 0L;
        long totalGcTimeMs = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = Math.max(0L, gc.getCollectionCount());
            long timeMs = Math.max(0L, gc.getCollectionTime());
            totalGcCount += count;
            totalGcTimeMs += timeMs;
            gcStats.add(new GcStat(gc.getName(), count, timeMs));
        }

        long rssBytes = readProcessRssBytes(procStatusPath);
        return new Snapshot(
                Math.max(0L, heap.getUsed()),
                Math.max(0L, heap.getCommitted()),
                heap.getMax(),
                Math.max(0L, nonHeap.getUsed()),
                directUsed,
                directCap,
                directCount,
                mappedUsed,
                totalGcCount,
                totalGcTimeMs,
                gcStats,
                rssBytes);
    }

    static long readProcessRssBytes(Path procStatusPath) {
        if (procStatusPath == null || !Files.isReadable(procStatusPath)) {
            return -1L;
        }
        try {
            List<String> lines = Files.readAllLines(procStatusPath, StandardCharsets.UTF_8);
            return parseVmRssBytes(lines);
        } catch (IOException | SecurityException ignored) {
            return -1L;
        }
    }

    static long parseVmRssBytes(List<String> statusLines) {
        if (statusLines == null) {
            return -1L;
        }
        for (String line : statusLines) {
            if (line != null && line.startsWith("VmRSS:")) {
                String rest = line.substring("VmRSS:".length()).trim();
                String[] parts = rest.split("\\s+");
                if (parts.length >= 1) {
                    try {
                        long kb = Long.parseLong(parts[0]);
                        return kb >= 0L ? kb * 1024L : -1L;
                    } catch (NumberFormatException ignored) {
                        return -1L;
                    }
                }
            }
        }
        return -1L;
    }
}
