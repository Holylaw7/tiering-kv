package io.tieringkv.storage.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 主动过期调度（ADR-0009 混合策略 + v7.4.0 P0-01 索引化可撤销最小堆）：
 * <ul>
 *   <li>按 {@code (expireMillis, version)} 维护索引化二叉最小堆，并通过 {@code (segmentIndex, key)} 映射
 *       实现 O(log N) 原地覆盖更新与 {@link #cancel(int, byte[])} 撤销，杜绝高频覆盖/续期/删除导致的堆只增不减 OOM；</li>
 *   <li><strong>严格单向锁序防死锁</strong>：{@link MemTable} 持分段写锁调用 {@code schedule/cancel/clear}，
 *       因此 {@link #expireOnce()} 必须在释放 {@code heapLock} 之后再回调 {@link MemTable#expireIfMatches}；</li>
 *   <li>后台周期任务受异常隔离保护（P2-16），单次非致命异常不会令主动过期永久停摆。</li>
 * </ul>
 */
public final class TTLManager {

    private static final Logger LOG = LoggerFactory.getLogger(TTLManager.class);

    private static final class KeySlot {
        final int segmentIndex;
        final byte[] key;
        final int hash;

        KeySlot(int segmentIndex, byte[] key) {
            this.segmentIndex = segmentIndex;
            this.key = key;
            this.hash = 31 * segmentIndex + Arrays.hashCode(key);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof KeySlot other)) {
                return false;
            }
            return this.segmentIndex == other.segmentIndex
                    && this.hash == other.hash
                    && Arrays.equals(this.key, other.key);
        }
    }

    private static final class ScheduledExpiry {
        long expireMillis;
        long version;
        final int segmentIndex;
        final byte[] key;
        final KeySlot slot;

        ScheduledExpiry(long expireMillis, long version, int segmentIndex, byte[] ownedKey, KeySlot ownedSlot) {
            this.expireMillis = expireMillis;
            this.version = version;
            this.segmentIndex = segmentIndex;
            this.key = ownedKey;
            this.slot = ownedSlot;
        }
    }

    private final Object heapLock = new Object();
    private final ArrayList<ScheduledExpiry> heap = new ArrayList<>();
    private final HashMap<KeySlot, Integer> keyToIndex = new HashMap<>();
    private final MemTable memTable;
    private final ScheduledExecutorService scheduler;
    private final long intervalMillis;

    public TTLManager(MemTable memTable, ScheduledExecutorService scheduler, long intervalMillis) {
        this.memTable = memTable;
        this.scheduler = scheduler;
        this.intervalMillis = intervalMillis;
    }

    public void start() {
        if (scheduler != null) {
            scheduler.scheduleWithFixedDelay(
                    this::expireOnceSafely, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        }
    }

    private void expireOnceSafely() {
        try {
            expireOnce();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) {
                throw vme;
            }
            LOG.warn("TTLManager active expiry cycle failed; scheduler will continue on next tick", t);
        }
    }

    /** 调度或原地更新键的过期时间（同键覆盖/续期零额外堆节点累积）。 */
    public void schedule(long expireMillis, long version, int segmentIndex, byte[] key) {
        if (key == null) {
            return;
        }
        KeySlot lookup = new KeySlot(segmentIndex, key);
        synchronized (heapLock) {
            Integer existingIdx = keyToIndex.get(lookup);
            if (existingIdx != null) {
                int idx = existingIdx;
                ScheduledExpiry node = heap.get(idx);
                if (node.version > version) {
                    return;
                }
                node.expireMillis = expireMillis;
                node.version = version;
                rebalanceLocked(idx);
                return;
            }
            byte[] ownedKey = key.clone();
            KeySlot ownedSlot = new KeySlot(segmentIndex, ownedKey);
            ScheduledExpiry node = new ScheduledExpiry(expireMillis, version, segmentIndex, ownedKey, ownedSlot);
            int idx = heap.size();
            heap.add(node);
            keyToIndex.put(ownedSlot, idx);
            siftUpLocked(idx);
        }
    }

    /** 撤销指定键的待过期调度节点（删除/PERSIST/无 TTL 覆盖/物理移除时调用）。 */
    public void cancel(int segmentIndex, byte[] key) {
        if (key == null) {
            return;
        }
        KeySlot lookup = new KeySlot(segmentIndex, key);
        synchronized (heapLock) {
            Integer existingIdx = keyToIndex.get(lookup);
            if (existingIdx != null) {
                removeAtLocked(existingIdx);
            }
        }
    }

    /** 全量清空待过期调度表（配合 {@link MemTable#clear()} 避免 FLUSHDB 后旧节点滞留堆内）。 */
    public void clear() {
        synchronized (heapLock) {
            heap.clear();
            keyToIndex.clear();
        }
    }

    /** 当前最小堆内跟踪的待过期键数量（应始终 {@code <=} 热层存活 TTL 键数）。 */
    public int size() {
        synchronized (heapLock) {
            return heap.size();
        }
    }

    /**
     * 清扫到当前时刻为止已到期的条目，返回实际移除数量。
     * 严守单向锁序：在 {@code heapLock} 内出堆后立即释放锁，再回调 {@link MemTable#expireIfMatches}。
     */
    public long expireOnce() {
        long now = memTable.nowMillis();
        long removed = 0;
        while (true) {
            ScheduledExpiry next;
            synchronized (heapLock) {
                if (heap.isEmpty() || heap.get(0).expireMillis > now) {
                    break;
                }
                next = removeAtLocked(0);
            }
            if (memTable.expireIfMatches(next.segmentIndex, next.key, next.version, next.expireMillis)) {
                removed++;
            }
        }
        return removed;
    }

    private ScheduledExpiry removeAtLocked(int idx) {
        ScheduledExpiry removed = heap.get(idx);
        keyToIndex.remove(removed.slot);
        int lastIdx = heap.size() - 1;
        ScheduledExpiry last = heap.remove(lastIdx);
        if (idx < lastIdx) {
            heap.set(idx, last);
            keyToIndex.put(last.slot, idx);
            rebalanceLocked(idx);
        }
        return removed;
    }

    private void rebalanceLocked(int idx) {
        int afterUp = siftUpLocked(idx);
        siftDownLocked(afterUp);
    }

    private int siftUpLocked(int idx) {
        ScheduledExpiry target = heap.get(idx);
        while (idx > 0) {
            int parent = (idx - 1) >>> 1;
            ScheduledExpiry parentNode = heap.get(parent);
            if (compare(target, parentNode) >= 0) {
                break;
            }
            heap.set(idx, parentNode);
            keyToIndex.put(parentNode.slot, idx);
            idx = parent;
        }
        heap.set(idx, target);
        keyToIndex.put(target.slot, idx);
        return idx;
    }

    private void siftDownLocked(int idx) {
        int size = heap.size();
        int half = size >>> 1;
        ScheduledExpiry target = heap.get(idx);
        while (idx < half) {
            int child = (idx << 1) + 1;
            ScheduledExpiry best = heap.get(child);
            int right = child + 1;
            if (right < size && compare(heap.get(right), best) < 0) {
                child = right;
                best = heap.get(right);
            }
            if (compare(target, best) <= 0) {
                break;
            }
            heap.set(idx, best);
            keyToIndex.put(best.slot, idx);
            idx = child;
        }
        heap.set(idx, target);
        keyToIndex.put(target.slot, idx);
    }

    private static int compare(ScheduledExpiry a, ScheduledExpiry b) {
        int cmp = Long.compare(a.expireMillis, b.expireMillis);
        return cmp != 0 ? cmp : Long.compare(a.version, b.version);
    }
}
