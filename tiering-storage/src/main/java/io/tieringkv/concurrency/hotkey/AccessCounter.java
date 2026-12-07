package io.tieringkv.concurrency.hotkey;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 时间窗访问计数（ADR-0025 + v6.5.2 P1-09 + v7.0.1 零分配热路径）：跨窗自动重置，严守条目上限防 OOM。 */
public final class AccessCounter {

    public static final int DEFAULT_MAX_ENTRIES = 100_000;

    private final int maxEntries;
    private final ConcurrentHashMap<HotKeyBytes, HotKeyEntry> counters = new ConcurrentHashMap<>();

    public AccessCounter() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public AccessCounter(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
    }

    /** 记录访问并返回当前窗口计数（命中已有键走无锁、零堆分配快路径）。 */
    public long record(byte[] key, long nowMillis, long windowMillis) {
        long window = nowMillis / windowMillis;
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        HotKeyEntry existing;
        try {
            existing = counters.get(lookup);
        } finally {
            lookup.release();
        }
        if (existing != null) {
            return existing.record(window);
        }
        if (counters.size() >= maxEntries) {
            evictForCapacity(window);
            if (counters.size() >= maxEntries) {
                return 1L;
            }
        }
        HotKeyEntry created = new HotKeyEntry(window, 1L);
        HotKeyEntry previous = counters.putIfAbsent(HotKeyBytes.copyOf(key), created);
        return previous == null ? 1L : previous.record(window);
    }

    private void evictForCapacity(long currentWindow) {
        counters.entrySet().removeIf(e -> e.getValue().window() != currentWindow);
        if (counters.size() < maxEntries) {
            return;
        }
        // 同窗突发海量随机键时淘汰最冷 / 一批旧槽位，严守 maxEntries 上限
        int targetDrop = Math.max(1, maxEntries / 8);
        int dropped = 0;
        Iterator<Map.Entry<HotKeyBytes, HotKeyEntry>> it = counters.entrySet().iterator();
        while (it.hasNext() && dropped < targetDrop) {
            it.next();
            it.remove();
            dropped++;
        }
    }

    public int trackedSize() {
        return counters.size();
    }

    public long count(byte[] key) {
        if (counters.isEmpty()) {
            return 0;
        }
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        try {
            HotKeyEntry entry = counters.get(lookup);
            return entry == null ? 0 : entry.count();
        } finally {
            lookup.release();
        }
    }

    public void reset(byte[] key) {
        if (counters.isEmpty()) {
            return;
        }
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        try {
            counters.remove(lookup);
        } finally {
            lookup.release();
        }
    }
}
