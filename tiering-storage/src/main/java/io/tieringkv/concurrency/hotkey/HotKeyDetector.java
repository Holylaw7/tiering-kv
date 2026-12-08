package io.tieringkv.concurrency.hotkey;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 热点检测（ADR-0025 + ADR-0396 Wave 10C）：
 * <ul>
 *   <li>底层计数采用固定 {@code 128 KiB} HeavyKeeper（零堆分配、抗百万级扫描）；</li>
 *   <li>热键集合采用有界最小淘汰（超 {@code maxHotKeys} 时仅淘汰频次最低热键，
 *       彻底消除旧版 {@code hotKeys.clear()} 引发的热缓存雪崩）。</li>
 * </ul>
 */
public final class HotKeyDetector {

    private final AccessCounter counter = new AccessCounter();
    private final HotKeyPolicy policy;
    private final ConcurrentHashMap<HotKeyBytes, Long> hotKeys = new ConcurrentHashMap<>();
    private final Object admissionLock = new Object();

    public HotKeyDetector(HotKeyPolicy policy) {
        this.policy = policy;
    }

    /** 记录访问并返回是否热点。 */
    public boolean recordAndCheck(byte[] key, long nowMillis) {
        long count = counter.record(key, nowMillis, policy.windowMillis());
        if (!hotKeys.isEmpty()) {
            Long existing = getHotCount(key);
            if (existing != null) {
                if (count > existing) {
                    updateHotCount(key, count);
                }
                return true;
            }
        }
        if (count >= policy.hotThreshold()) {
            return admitHotKey(key, count);
        }
        return false;
    }

    private boolean admitHotKey(byte[] key, long count) {
        int maxHot = Math.max(0, policy.maxHotKeys());
        if (maxHot == 0) {
            return false;
        }
        synchronized (admissionLock) {
            Long existing = getHotCount(key);
            if (existing != null) {
                if (count > existing) {
                    hotKeys.put(HotKeyBytes.copyOf(key), count);
                }
                return true;
            }
            if (hotKeys.size() < maxHot) {
                hotKeys.put(HotKeyBytes.copyOf(key), count);
                return true;
            }
            // 有界最小淘汰：仅当新键频次严格高于当前最冷热键时替换，绝不清空 Top 热键
            HotKeyBytes minKey = null;
            long minCount = Long.MAX_VALUE;
            for (Map.Entry<HotKeyBytes, Long> entry : hotKeys.entrySet()) {
                long v = entry.getValue();
                if (v < minCount) {
                    minCount = v;
                    minKey = entry.getKey();
                }
            }
            if (minKey != null && count > minCount) {
                hotKeys.remove(minKey);
                hotKeys.put(HotKeyBytes.copyOf(key), count);
                return true;
            }
            return false;
        }
    }

    public boolean isHot(byte[] key) {
        return !hotKeys.isEmpty() && getHotCount(key) != null;
    }

    public void invalidate(byte[] key) {
        if (!hotKeys.isEmpty()) {
            HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
            try {
                hotKeys.remove(lookup);
            } finally {
                lookup.release();
            }
        }
        counter.reset(key);
    }

    public void clear() {
        hotKeys.clear();
        counter.clear();
    }

    public int hotKeyCount() {
        return hotKeys.size();
    }

    AccessCounter counter() {
        return counter;
    }

    private Long getHotCount(byte[] key) {
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        try {
            return hotKeys.get(lookup);
        } finally {
            lookup.release();
        }
    }

    private void updateHotCount(byte[] key, long count) {
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        try {
            hotKeys.replace(lookup, count);
        } finally {
            lookup.release();
        }
    }
}
