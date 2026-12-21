package io.tieringkv.concurrency.hotkey;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 热点检测（ADR-0025 + ADR-0396 Wave 10C）：
 * <ul>
 *   <li>底层计数采用固定 {@code 128 KiB} HeavyKeeper（零堆分配、抗百万级扫描）；</li>
 *   <li>热键集合采用有界最小淘汰 + 无锁 {@code minHotCount} 快速拒绝，彻底消除旧版
 *       {@code hotKeys.clear()} 悬崖与满容温键争抢全局准入锁的尾延迟尖峰；</li>
 *   <li>已晋升超高频热键（{@code count >= 512}，HeavyKeeper 衰减概率归零后）走 1/32 采样递增，
 *       高并发热点读路径零锁、零装箱、零缓存行 CAS 乒乓。</li>
 * </ul>
 */
public final class HotKeyDetector {

    private static final long HIGH_FREQ_SAMPLE_THRESHOLD = 512L;
    private static final int SAMPLE_STEP = 32;
    private static final int SAMPLE_MASK = SAMPLE_STEP - 1;
    /** Stage 3.5 / ADR-0406 P2：仅在生产高阈值（>= 512，如默认 1000）对非热键启用 1/8 采样，低阈值单测保持 1/1 精确计数。 */
    private static final long NON_HOT_SAMPLE_POLICY_THRESHOLD = 512L;
    private static final int NON_HOT_SAMPLE_STEP = 8;

    private final AccessCounter counter = new AccessCounter();
    private final HotKeyPolicy policy;
    private final int nonHotSampleStep;
    private final int nonHotSampleMask;
    private final ConcurrentHashMap<HotKeyBytes, HotSlot> hotKeys = new ConcurrentHashMap<>();
    private final Object admissionLock = new Object();
    /** 满容时当前热键集最低观测频次（无锁快速拒绝门限，防非热温键争抢 admissionLock）。 */
    private volatile long minHotCount;

    public HotKeyDetector(HotKeyPolicy policy) {
        this.policy = policy;
        this.nonHotSampleStep = policy.hotThreshold() >= NON_HOT_SAMPLE_POLICY_THRESHOLD ? NON_HOT_SAMPLE_STEP : 1;
        this.nonHotSampleMask = this.nonHotSampleStep - 1;
    }

    /** 记录访问并返回是否热点。 */
    public boolean recordAndCheck(byte[] key, long nowMillis) {
        long window = nowMillis / policy.windowMillis();
        if (!hotKeys.isEmpty()) {
            HotSlot existing = getHotSlot(key);
            if (existing != null) {
                long approx = existing.approxCount;
                if (existing.lastWindow != window) {
                    long c = counter.record(key, nowMillis, policy.windowMillis());
                    existing.lastWindow = window;
                    if (c > approx) {
                        existing.approxCount = c;
                    }
                } else if (approx < HIGH_FREQ_SAMPLE_THRESHOLD) {
                    long c = counter.record(key, nowMillis, policy.windowMillis());
                    if (c > approx) {
                        existing.approxCount = c;
                    }
                } else if ((ThreadLocalRandom.current().nextInt() & SAMPLE_MASK) == 0) {
                    long c = counter.record(key, nowMillis, policy.windowMillis());
                    long next = Math.max(c, approx + SAMPLE_STEP);
                    existing.approxCount = next;
                }
                return true;
            }
        }
        if (nonHotSampleStep > 1 && (ThreadLocalRandom.current().nextInt() & nonHotSampleMask) != 0) {
            return false;
        }
        long count = counter.record(key, nowMillis, policy.windowMillis(), nonHotSampleStep);
        if (count >= policy.hotThreshold()) {
            // 无锁快速拒绝：满容且未超过当前最冷热键频次时直接返回，零锁竞争
            if (hotKeys.size() >= policy.maxHotKeys() && count <= minHotCount) {
                return false;
            }
            return admitHotKey(key, count, window);
        }
        return false;
    }

    private boolean admitHotKey(byte[] key, long count, long window) {
        int maxHot = Math.max(0, policy.maxHotKeys());
        if (maxHot == 0) {
            return false;
        }
        synchronized (admissionLock) {
            HotSlot existing = getHotSlot(key);
            if (existing != null) {
                existing.lastWindow = window;
                if (count > existing.approxCount) {
                    existing.approxCount = count;
                }
                return true;
            }
            if (hotKeys.size() < maxHot) {
                hotKeys.put(HotKeyBytes.copyOf(key), new HotSlot(count, window));
                if (hotKeys.size() >= maxHot) {
                    recomputeMinHotCountLocked();
                }
                return true;
            }
            // 有界最小淘汰：仅当新键频次严格高于当前最冷热键时替换，绝不清空 Top 热键
            HotKeyBytes minKey = null;
            long minVal = Long.MAX_VALUE;
            long secondMinVal = Long.MAX_VALUE;
            for (Map.Entry<HotKeyBytes, HotSlot> entry : hotKeys.entrySet()) {
                long v = entry.getValue().approxCount;
                if (v < minVal) {
                    secondMinVal = minVal;
                    minVal = v;
                    minKey = entry.getKey();
                } else if (v < secondMinVal) {
                    secondMinVal = v;
                }
            }
            if (minKey != null && count > minVal) {
                hotKeys.remove(minKey);
                hotKeys.put(HotKeyBytes.copyOf(key), new HotSlot(count, window));
                minHotCount = Math.min(count, secondMinVal);
                return true;
            }
            minHotCount = minVal == Long.MAX_VALUE ? 0L : minVal;
            return false;
        }
    }

    private void recomputeMinHotCountLocked() {
        long minVal = Long.MAX_VALUE;
        for (HotSlot slot : hotKeys.values()) {
            long v = slot.approxCount;
            if (v < minVal) {
                minVal = v;
            }
        }
        minHotCount = minVal == Long.MAX_VALUE ? 0L : minVal;
    }

    public boolean isHot(byte[] key) {
        return !hotKeys.isEmpty() && getHotSlot(key) != null;
    }

    public void invalidate(byte[] key) {
        if (!hotKeys.isEmpty()) {
            HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
            try {
                if (hotKeys.remove(lookup) != null) {
                    minHotCount = 0L;
                }
            } finally {
                lookup.release();
            }
        }
        counter.reset(key);
    }

    public void clear() {
        hotKeys.clear();
        minHotCount = 0L;
        counter.clear();
    }

    public int hotKeyCount() {
        return hotKeys.size();
    }

    AccessCounter counter() {
        return counter;
    }

    private HotSlot getHotSlot(byte[] key) {
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        try {
            return hotKeys.get(lookup);
        } finally {
            lookup.release();
        }
    }

    private static final class HotSlot {
        volatile long approxCount;
        volatile long lastWindow;

        HotSlot(long approxCount, long lastWindow) {
            this.approxCount = approxCount;
            this.lastWindow = lastWindow;
        }
    }
}
