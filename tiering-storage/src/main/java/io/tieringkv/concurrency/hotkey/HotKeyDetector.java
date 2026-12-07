package io.tieringkv.concurrency.hotkey;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 热点检测（ADR-0025 / v7.0.1 零分配快路径）：窗口频率 ≥ 阈值标记热点；写失效移除。 */
public final class HotKeyDetector {

    private final AccessCounter counter = new AccessCounter();
    private final HotKeyPolicy policy;
    private final Set<HotKeyBytes> hotKeys = ConcurrentHashMap.newKeySet();

    public HotKeyDetector(HotKeyPolicy policy) {
        this.policy = policy;
    }

    /** 记录访问并返回是否热点。 */
    public boolean recordAndCheck(byte[] key, long nowMillis) {
        long count = counter.record(key, nowMillis, policy.windowMillis());
        if (count >= policy.hotThreshold()) {
            if (!containsHotKey(key)) {
                hotKeys.add(HotKeyBytes.copyOf(key));
                if (hotKeys.size() > policy.maxHotKeys()) {
                    hotKeys.clear(); // 简单裁剪：超限清空重建
                    return false;
                }
            }
            return true;
        }
        if (hotKeys.isEmpty()) {
            return false;
        }
        return containsHotKey(key);
    }

    public boolean isHot(byte[] key) {
        return !hotKeys.isEmpty() && containsHotKey(key);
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

    public int hotKeyCount() {
        return hotKeys.size();
    }

    private boolean containsHotKey(byte[] key) {
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        try {
            return hotKeys.contains(lookup);
        } finally {
            lookup.release();
        }
    }
}
