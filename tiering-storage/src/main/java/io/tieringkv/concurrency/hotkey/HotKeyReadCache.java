package io.tieringkv.concurrency.hotkey;

import io.tieringkv.concurrency.RequestCoalescer;
import io.tieringkv.storage.StorageEngine;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 热点本地读缓存（ADR-0025）：短 TTL + 写失效；未命中走请求合并单 loader。
 * 热点子集实现"无锁读"（全量读仍走分段读锁，ADR-0024）。
 */
public final class HotKeyReadCache {

    private final HotKeyDetector detector;
    private final HotKeyPolicy policy;
    private final StorageEngine storage;
    private final RequestCoalescer coalescer = new RequestCoalescer();
    private final ConcurrentHashMap<HotKeyBytes, CachedValue> cache = new ConcurrentHashMap<>();

    public HotKeyReadCache(HotKeyDetector detector, HotKeyPolicy policy, StorageEngine storage) {
        this.detector = detector;
        this.policy = policy;
        this.storage = storage;
    }

    public byte[] get(byte[] key, long nowMillis) {
        if (!detector.recordAndCheck(key, nowMillis)) {
            return storage.get(key);
        }
        CachedValue cached = getCached(key);
        long currentVersion = storage.versionOf(key);
        if (cached != null) {
            // 版本一致即新鲜（消除 TTL 陈旧窗口，ADR-0328）；
            // 无版本存储（version=0）回退 TTL 兜底。
            if (cached.version() == currentVersion
                    && (cached.version() != 0
                    || cached.expireAt() > nowMillis)) {
                return cached.value();
            }
        }
        long preVersion = storage.versionOf(key);
        ByteBuffer wrapped = ByteBuffer.wrap(key);
        byte[] value = coalescer.coalesce(wrapped, () -> storage.get(key));
        if (value != null) {
            evictIfNeeded(nowMillis);
            cache.put(HotKeyBytes.copyOf(key), new CachedValue(value,
                    nowMillis + policy.cacheTtlMillis(),
                    preVersion));
        }
        return value;
    }

    private void evictIfNeeded(long nowMillis) {
        int maxEntries = Math.max(1, policy.maxHotKeys());
        if (cache.size() < maxEntries) {
            return;
        }
        cache.entrySet().removeIf(e -> e.getValue().expireAt() < nowMillis);
        if (cache.size() >= maxEntries) {
            java.util.Iterator<HotKeyBytes> it = cache.keySet().iterator();
            while (cache.size() >= maxEntries && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    public boolean isEmpty() {
        return cache.isEmpty();
    }

    public void clear() {
        cache.clear();
    }

    public void invalidate(byte[] key) {
        if (!cache.isEmpty()) {
            HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
            try {
                cache.remove(lookup);
            } finally {
                lookup.release();
            }
        }
        detector.invalidate(key);
    }

    private CachedValue getCached(byte[] key) {
        if (cache.isEmpty()) {
            return null;
        }
        HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
        try {
            return cache.get(lookup);
        } finally {
            lookup.release();
        }
    }

    private record CachedValue(byte[] value, long expireAt,
                               long version) {
    }
}
