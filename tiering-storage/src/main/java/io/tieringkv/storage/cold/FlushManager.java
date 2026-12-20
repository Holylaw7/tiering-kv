package io.tieringkv.storage.cold;

import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.wal.WALManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * MemTable Flush（ADR-0017）：快照 → SSTable → 版本守卫移除内存 → WAL checkpoint。
 * 快照期间不阻塞写；快照后变更的键保留在内存（版本不一致）。
 */
public final class FlushManager {

    private FlushManager() {
    }

    public record FlushStats(long entriesFlushed, long bytesFlushed, long entriesRemaining) {
    }

    public static FlushStats flush(MemTable memTable, WALManager wal, ColdStorageEngine cold)
            throws IOException {
        if (wal != null) {
            return wal.withBackgroundTierReadLock(
                    () -> cold.withDemotionLock(() -> flushInternal(memTable, wal, cold)));
        }
        return cold.withDemotionLock(() -> flushInternal(memTable, null, cold));
    }

    private static FlushStats flushInternal(MemTable memTable, WALManager wal, ColdStorageEngine cold)
            throws IOException {
        List<KeyValueEntry> snapshot = new ArrayList<>();
        try (StorageIterator iterator = memTable.iterator()) {
            while (iterator.hasNext()) {
                snapshot.add(iterator.next());
            }
        }
        if (snapshot.isEmpty()) {
            return new FlushStats(0, 0, memTable.size());
        }
        cold.writeTable(snapshot);
        long bytesFlushed = 0;
        for (KeyValueEntry entry : snapshot) {
            bytesFlushed += entry.size();
        }
        long removed = 0;
        long now = System.currentTimeMillis();
        for (KeyValueEntry entry : snapshot) {
            if (wal != null) {
                boolean evicted = wal.withKeyLock(entry.key(), () -> reconcileFlushedEntry(memTable, cold, entry, now));
                if (evicted) {
                    removed++;
                }
            } else if (reconcileFlushedEntry(memTable, cold, entry, now)) {
                removed++;
            }
        }
        // 采集 WAL 安全低水位后先同步热层墓碑并刷冷层 pending，再原子落盘 checkpoint.bin 并裁剪已覆盖旧 WAL 段（v7.2.1 + ADR-0403）
        if (wal != null) {
            wal.checkpoint(memTable, () -> ColdTombstoneReconciler.reconcileTombstonesAndFlush(memTable, cold));
        } else {
            ColdTombstoneReconciler.reconcileTombstonesAndFlush(memTable, cold);
        }
        return new FlushStats(snapshot.size(), bytesFlushed, memTable.size());
    }

    private static boolean reconcileFlushedEntry(
            MemTable memTable, ColdStorageEngine cold, KeyValueEntry entry, long now) {
        if (memTable.removePhysicalIfVersion(entry.key(), entry.version())) {
            return true;
        }
        // Flush 期间若该键被并发删除、过期或覆写为带 TTL 键（如 SETEX），需在 L3(keyLock) 内同步写冷层墓碑防止旧冷值复活（v6.5.1 P1-03 + Wave 11D）
        KeyValueEntry latest = memTable.getEntry(entry.key());
        if (latest == null || latest.deleted() || !latest.isLive(now) || latest.expireTimestamp() >= 0L) {
            cold.delete(entry.key());
        }
        return false;
    }
}
