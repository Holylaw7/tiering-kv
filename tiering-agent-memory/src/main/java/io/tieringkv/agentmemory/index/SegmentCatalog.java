package io.tieringkv.agentmemory.index;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * K3 分段清单元数据目录（锁序第 4 层最末端叶子锁，绝不回调上层锁）：
 * 记录每个 namespace 的常驻段列表、墓碑数、代际号以及是否因内存预算逐出进入 {@code COLD_EVICTED} 状态。
 */
public final class SegmentCatalog {

    public record SegmentDescriptor(
            long segmentId,
            long namespaceGeneration,
            IndexMode mode,
            int recordCount,
            int tombstoneCount,
            long segmentBytes) {
    }

    public record Summary(
            int residentSegments,
            int coldEvictedNamespaces,
            long tombstoneEntries) {
    }

    private final Object lock = new Object();
    private final Map<String, NamespaceSegmentEntry> entries = new HashMap<>();

    public void registerResident(
            String nsHash,
            String tenantId,
            long namespaceGeneration,
            List<MemoryIndexSegment> segments) {
        List<SegmentDescriptor> descs = new ArrayList<>(segments.size());
        for (MemoryIndexSegment seg : segments) {
            descs.add(new SegmentDescriptor(
                    seg.segmentId(), seg.namespaceGeneration(), seg.mode(),
                    seg.recordCount(), seg.tombstoneCount(), seg.segmentBytes()));
        }
        synchronized (lock) {
            NamespaceSegmentEntry entry = entries.computeIfAbsent(nsHash, k -> new NamespaceSegmentEntry(tenantId));
            entry.namespaceGeneration = namespaceGeneration;
            entry.coldEvicted = false;
            entry.descriptors = List.copyOf(descs);
        }
    }

    public void updateTombstones(String nsHash, List<MemoryIndexSegment> segments) {
        synchronized (lock) {
            NamespaceSegmentEntry entry = entries.get(nsHash);
            if (entry == null || entry.coldEvicted) {
                return;
            }
            List<SegmentDescriptor> descs = new ArrayList<>(segments.size());
            for (MemoryIndexSegment seg : segments) {
                descs.add(new SegmentDescriptor(
                        seg.segmentId(), seg.namespaceGeneration(), seg.mode(),
                        seg.recordCount(), seg.tombstoneCount(), seg.segmentBytes()));
            }
            entry.descriptors = List.copyOf(descs);
        }
    }

    public void markEvictedCold(String nsHash, String tenantId, long namespaceGeneration) {
        synchronized (lock) {
            NamespaceSegmentEntry entry = entries.computeIfAbsent(nsHash, k -> new NamespaceSegmentEntry(tenantId));
            entry.namespaceGeneration = namespaceGeneration;
            entry.coldEvicted = true;
            entry.descriptors = List.of();
        }
    }

    /** consolidate 或代际推进使旧段失效并清冷态标记（下次按需用新代际重建）。 */
    public void invalidateForGeneration(String nsHash, long newNamespaceGeneration) {
        synchronized (lock) {
            NamespaceSegmentEntry entry = entries.get(nsHash);
            if (entry != null) {
                entry.namespaceGeneration = newNamespaceGeneration;
                entry.descriptors = List.of();
                entry.coldEvicted = false;
            }
        }
    }

    public void removeNamespace(String nsHash) {
        synchronized (lock) {
            entries.remove(nsHash);
        }
    }

    public boolean isColdEvicted(String nsHash) {
        synchronized (lock) {
            NamespaceSegmentEntry entry = entries.get(nsHash);
            return entry != null && entry.coldEvicted;
        }
    }

    public List<SegmentDescriptor> descriptorsFor(String nsHash) {
        synchronized (lock) {
            NamespaceSegmentEntry entry = entries.get(nsHash);
            return entry == null ? List.of() : entry.descriptors;
        }
    }

    public Summary summaryForTenant(String tenantId) {
        synchronized (lock) {
            int segs = 0;
            int coldNs = 0;
            long tombstones = 0L;
            for (NamespaceSegmentEntry entry : entries.values()) {
                if (tenantId != null && !tenantId.equals(entry.tenantId)) {
                    continue;
                }
                if (entry.coldEvicted) {
                    coldNs++;
                }
                segs += entry.descriptors.size();
                for (SegmentDescriptor d : entry.descriptors) {
                    tombstones += d.tombstoneCount();
                }
            }
            return new Summary(segs, coldNs, tombstones);
        }
    }

    public Summary summaryForNamespace(String nsHash) {
        synchronized (lock) {
            NamespaceSegmentEntry entry = entries.get(nsHash);
            if (entry == null) {
                return new Summary(0, 0, 0L);
            }
            long tombstones = 0L;
            for (SegmentDescriptor d : entry.descriptors) {
                tombstones += d.tombstoneCount();
            }
            return new Summary(entry.descriptors.size(), entry.coldEvicted ? 1 : 0, tombstones);
        }
    }

    public void clear() {
        synchronized (lock) {
            entries.clear();
        }
    }

    private static final class NamespaceSegmentEntry {
        final String tenantId;
        long namespaceGeneration;
        boolean coldEvicted;
        List<SegmentDescriptor> descriptors = List.of();

        NamespaceSegmentEntry(String tenantId) {
            this.tenantId = tenantId;
        }
    }
}
