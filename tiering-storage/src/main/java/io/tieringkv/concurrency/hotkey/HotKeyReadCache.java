package io.tieringkv.concurrency.hotkey;

import io.tieringkv.concurrency.RequestCoalescer;
import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.StorageEngine;

import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 热点本地读缓存（ADR-0025 + ADR-0328 + ADR-0396 Wave 10C 无锁分段 Epoch）：
 * <ul>
 *   <li>当底层存储支持 {@link StorageEngine#writeEpochOf(byte[])}（如 {@code MemTable} 256 分段写 Epoch）时，
 *       热命中仅执行纯 {@code volatile} 读（零分段读锁、零跳表遍历、零原子 RMW）；</li>
 *   <li>请求合并携加载前 Epoch 标签：若跟随线程进入晚于在途写（{@code loaded.preEpoch < callEpoch}），
 *       拒绝搭便车并直读存储，彻底杜绝并发写-读下的倒退读与脏缓存污染；</li>
 *   <li>底层不支持 {@code writeEpochOf}（返回 0）时自动回落 {@code versionOf(key)} / TTL 校验。</li>
 * </ul>
 */
public final class HotKeyReadCache {

    private static final int INVALIDATION_STRIPES = 256;
    private static final int STRIPE_MASK = INVALIDATION_STRIPES - 1;

    private final HotKeyDetector detector;
    private final HotKeyPolicy policy;
    private final StorageEngine storage;
    private final RequestCoalescer legacyCoalescer = new RequestCoalescer();
    private final ConcurrentHashMap<HotKeyBytes, CompletableFuture<CoalescedLoad>> epochInFlight =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<HotKeyBytes, CachedValue> cache = new ConcurrentHashMap<>();
    private final AtomicLongArray localInvalidationEpochs = new AtomicLongArray(INVALIDATION_STRIPES);
    private final AtomicLong clearEpoch = new AtomicLong(1L);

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
        long storageEpoch = storage.writeEpochOf(key);
        if (storageEpoch != 0L) {
            return getWithWriteEpoch(key, nowMillis, cached, storageEpoch);
        }
        return getWithLegacyVersion(key, nowMillis, cached);
    }

    private byte[] getWithWriteEpoch(byte[] key,
                                     long nowMillis,
                                     CachedValue cached,
                                     long callStorageEpoch) {
        int stripe = stripeOf(key);
        long callLocalEpoch = localInvalidationEpochs.get(stripe);
        long callClearEpoch = clearEpoch.get();
        if (cached != null
                && cached.storageEpoch() == callStorageEpoch
                && cached.localEpoch() == callLocalEpoch
                && cached.clearEpoch() == callClearEpoch
                && cached.expireAt() > nowMillis) {
            return cached.value();
        }
        CoalescedLoad loaded = coalesceEpochLoad(key, stripe);
        // 线性一致性守卫：若搭便车的在途加载早于本次 get 调用前的一次写入，绝不返回或缓存旧值
        if (loaded.preStorageEpoch() < callStorageEpoch
                || loaded.preLocalEpoch() < callLocalEpoch
                || loaded.preClearEpoch() < callClearEpoch) {
            return storage.get(key);
        }
        byte[] value = loaded.value();
        if (value != null) {
            long cacheExpireAt = computeCacheExpireAt(key, nowMillis);
            // 双检 Epoch：若加载期间该分段发生并发写/删/清空，绝不回填陈旧值
            if (storage.writeEpochOf(key) == loaded.preStorageEpoch()
                    && localInvalidationEpochs.get(stripe) == loaded.preLocalEpoch()
                    && clearEpoch.get() == loaded.preClearEpoch()
                    && cacheExpireAt > nowMillis) {
                evictIfNeeded(nowMillis);
                cache.put(HotKeyBytes.copyOf(key), new CachedValue(
                        value, cacheExpireAt,
                        loaded.preStorageEpoch(), loaded.preLocalEpoch(), loaded.preClearEpoch()));
            }
        }
        return value;
    }

    private CoalescedLoad coalesceEpochLoad(byte[] key, int stripe) {
        if (!epochInFlight.isEmpty()) {
            HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
            CompletableFuture<CoalescedLoad> existing;
            try {
                existing = epochInFlight.get(lookup);
            } finally {
                lookup.release();
            }
            if (existing != null) {
                return existing.join();
            }
        }
        HotKeyBytes ownedKey = HotKeyBytes.copyOf(key);
        CompletableFuture<CoalescedLoad> created = new CompletableFuture<>();
        CompletableFuture<CoalescedLoad> existing = epochInFlight.putIfAbsent(ownedKey, created);
        if (existing != null) {
            return existing.join();
        }
        try {
            long preStorage = storage.writeEpochOf(key);
            long preLocal = localInvalidationEpochs.get(stripe);
            long preClear = clearEpoch.get();
            byte[] value = storage.get(key);
            CoalescedLoad result = new CoalescedLoad(value, preStorage, preLocal, preClear);
            created.complete(result);
            return result;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            throw t;
        } finally {
            epochInFlight.remove(ownedKey, created);
        }
    }

    private byte[] getWithLegacyVersion(byte[] key, long nowMillis, CachedValue cached) {
        long currentVersion = storage.versionOf(key);
        if (cached != null
                && cached.storageEpoch() == currentVersion
                && (cached.storageEpoch() != 0L || cached.expireAt() > nowMillis)) {
            return cached.value();
        }
        long preVersion = storage.versionOf(key);
        ByteBuffer wrapped = ByteBuffer.wrap(key);
        byte[] value = legacyCoalescer.coalesce(wrapped, () -> storage.get(key));
        if (value != null) {
            evictIfNeeded(nowMillis);
            cache.put(HotKeyBytes.copyOf(key), new CachedValue(
                    value, nowMillis + policy.cacheTtlMillis(), preVersion, 0L, 0L));
        }
        return value;
    }

    private long computeCacheExpireAt(byte[] key, long nowMillis) {
        long ttlCap = nowMillis + policy.cacheTtlMillis();
        if (storage instanceof AtomicStringOps atomic) {
            long remTtl = atomic.ttlMillis(key);
            if (remTtl == -2L) {
                return nowMillis;
            }
            if (remTtl > 0L) {
                long keyExpireAt = nowMillis + remTtl;
                if (keyExpireAt < ttlCap) {
                    return keyExpireAt;
                }
            }
        }
        return ttlCap;
    }

    private void evictIfNeeded(long nowMillis) {
        int maxEntries = Math.max(1, policy.maxHotKeys());
        if (cache.size() < maxEntries) {
            return;
        }
        cache.entrySet().removeIf(e -> e.getValue().expireAt() <= nowMillis);
        if (cache.size() >= maxEntries) {
            Iterator<HotKeyBytes> it = cache.keySet().iterator();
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
        clearEpoch.incrementAndGet();
        cache.clear();
        detector.clear();
    }

    public void invalidate(byte[] key) {
        invalidateCacheOnly(key);
        detector.invalidate(key);
    }

    /** 仅失效本地缓存与在途合并（写前调用，避免写前/写后双次重置 HeavyKeeper）。 */
    void invalidateCacheOnly(byte[] key) {
        boolean hasCache = !cache.isEmpty();
        if (hasCache || !epochInFlight.isEmpty()) {
            localInvalidationEpochs.incrementAndGet(stripeOf(key));
        }
        if (hasCache) {
            HotKeyBytes lookup = HotKeyBytes.borrowLookup(key);
            try {
                cache.remove(lookup);
            } finally {
                lookup.release();
            }
        }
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

    private static int stripeOf(byte[] key) {
        int h = 0x811c9dc5;
        for (int i = 0; i < key.length; i++) {
            h ^= (key[i] & 0xFF);
            h *= 0x01000193;
        }
        return (h ^ (h >>> 16)) & STRIPE_MASK;
    }

    private record CoalescedLoad(byte[] value,
                                 long preStorageEpoch,
                                 long preLocalEpoch,
                                 long preClearEpoch) {
    }

    private record CachedValue(byte[] value,
                               long expireAt,
                               long storageEpoch,
                               long localEpoch,
                               long clearEpoch) {
    }
}
