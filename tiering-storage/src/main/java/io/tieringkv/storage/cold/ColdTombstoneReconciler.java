package io.tieringkv.storage.cold;

import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.wal.WALManager;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 冷热墓碑与恢复态统一对账器（ADR-0403 / Batch 1：B1-P0-1、B1-P0-2、B1-P0-3）：
 * <ul>
 *   <li>启动对账：将 WAL / Checkpoint 恢复出的热层墓碑、已过期键及带 TTL 存活键覆盖的冷副本写入冷层墓碑并落盘；</li>
 *   <li>Checkpoint / BGSAVE 前置对账：在 {@code checkpoint.bin} 覆写与 WAL 裁剪之前，确保热层墓碑同步写入冷层并
 *       {@code cold.flushPending()} 持久化，保持 {@code checkpoint.bin} v1/v2 二进制格式零变更；</li>
 *   <li>运行期 TTL 到期回调：在 {@link MemTable} 释放段写锁后，经可重入 {@code L3(keyLock)} 清理冷副本并按版本号回收热层墓碑。</li>
 * </ul>
 */
public final class ColdTombstoneReconciler {

    private ColdTombstoneReconciler() {
    }

    /**
     * 启动恢复后将 MemTable 中的墓碑、已过期条目以及带 TTL 存活条目与冷层对账；
     * 若存在被遮蔽的冷副本则写入冷层墓碑并刷盘，防止后续过期或重启复活旧冷值。
     */
    public static void reconcileAfterRecovery(MemTable memTable, ColdStorageEngine cold) throws IOException {
        if (memTable == null || cold == null || !cold.hasColdData()) {
            return;
        }
        AtomicBoolean touchedCold = new AtomicBoolean(false);
        memTable.forEachTombstoneOrExpiredKey(key -> {
            if (cold.entry(key) != null) {
                cold.delete(key);
                touchedCold.set(true);
            }
        });
        memTable.forEachLiveTtlKey(key -> {
            if (cold.entry(key) != null) {
                cold.delete(key);
                touchedCold.set(true);
            }
        });
        if (touchedCold.get()) {
            cold.flushPending();
        }
    }

    /**
     * Checkpoint / BGSAVE 前置对账：先将 MemTable 中残留墓碑与已过期键同步写入冷层，
     * 再执行 {@link ColdStorageEngine#flushPending()} 将全部冷层待刷墓碑与条目落盘持久化。
     */
    public static void reconcileTombstonesAndFlush(MemTable memTable, ColdStorageEngine cold) throws IOException {
        if (cold == null) {
            return;
        }
        if (memTable != null && cold.hasColdData()) {
            memTable.forEachTombstoneOrExpiredKey(key -> {
                if (cold.entry(key) != null) {
                    cold.delete(key);
                }
            });
        }
        cold.flushPending();
    }

    /**
     * 在 {@link MemTable} 上安装运行期 TTL 到期冷层对账器（红线 2）：
     * 回调严格在释放 {@code MemTable.segment.lock} 后执行，且 {@code L3(keyLock)} 为同线程可重入 {@code ReentrantLock}。
     */
    public static void installColdExpiryReconciler(
            MemTable memTable, WALManager wal, ColdStorageEngine cold) {
        if (memTable == null || cold == null) {
            return;
        }
        memTable.setColdExpiryReconciler(new MemTable.ColdExpiryReconciler() {
            @Override
            public boolean hasColdData() {
                return cold.hasColdData();
            }

            @Override
            public void onExpired(byte[] key, long tombstoneVersion) {
                Runnable action = () -> {
                    KeyValueEntry current = memTable.getEntry(key);
                    if (current == null || !current.deleted() || current.version() != tombstoneVersion) {
                        return;
                    }
                    if (cold.entry(key) != null) {
                        cold.delete(key);
                    }
                    memTable.removeTombstoneIfVersion(key, tombstoneVersion);
                };
                if (wal != null) {
                    wal.withKeyLock(key, action);
                } else {
                    action.run();
                }
            }
        });
    }
}
