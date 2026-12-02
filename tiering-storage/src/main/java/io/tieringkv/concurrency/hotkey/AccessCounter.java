package io.tieringkv.concurrency.hotkey;

import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 时间窗访问计数（ADR-0025 + v6.5.2 P1-09）：跨窗自动重置，严格限制最大条目上限防 OOM。 */
public final class AccessCounter {

    public static final int DEFAULT_MAX_ENTRIES = 100_000;

    private final int maxEntries;
    private final ConcurrentHashMap<ByteBuffer, HotKeyEntry> counters = new ConcurrentHashMap<>();

    public AccessCounter() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public AccessCounter(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
    }

    /** 记录访问并返回当前窗口计数。 */
    public long record(byte[] key, long nowMillis, long windowMillis) {
        long window = nowMillis / windowMillis;
        ByteBuffer lookup = ByteBuffer.wrap(key);
        if (counters.size() >= maxEntries && !counters.containsKey(lookup)) {
            evictForCapacity(window);
            if (counters.size() >= maxEntries) {
                return 1L;
            }
        }
        return counters.compute(lookup, (ignored, entry) -> {
            if (entry == null || entry.window() != window) {
                return new HotKeyEntry(window, 1);
            }
            return entry.increment();
        }).count();
    }

    private void evictForCapacity(long currentWindow) {
        counters.entrySet().removeIf(e -> e.getValue().window() != currentWindow);
        if (counters.size() < maxEntries) {
            return;
        }
        // 同窗突发海量随机键时淘汰最冷 / 一批旧槽位，严守 maxEntries 上限
        int targetDrop = Math.max(1, maxEntries / 8);
        int dropped = 0;
        Iterator<Map.Entry<ByteBuffer, HotKeyEntry>> it = counters.entrySet().iterator();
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
        HotKeyEntry entry = counters.get(ByteBuffer.wrap(key));
        return entry == null ? 0 : entry.count();
    }

    public void reset(byte[] key) {
        counters.remove(ByteBuffer.wrap(key));
    }
}
