package io.tieringkv.cache.block;

/**
 * Block Cache 策略（ADR-0028 + Stage 3 ADR-0405 字节双上限）：
 * <ul>
 *   <li>{@code capacity}：最大缓存块数（0 = 禁用）；</li>
 *   <li>{@code maxBytes}：最大堆外字节预算（{@code <= 0} 表示仅按块数限容，100% 兼容存量调用）。</li>
 * </ul>
 */
public record CachePolicy(int capacity, long maxBytes) {

    public CachePolicy {
        if (capacity < 0) {
            throw new IllegalArgumentException("cache capacity must be >= 0, got: " + capacity);
        }
        if (maxBytes < 0L) {
            throw new IllegalArgumentException("cache maxBytes must be >= 0, got: " + maxBytes);
        }
    }

    public CachePolicy(int capacity) {
        this(capacity, 0L);
    }

    public static CachePolicy defaults() {
        return new CachePolicy(1024, 0L);
    }

    /**
     * 按字节预算构造有界策略（ADR-0407：按 2 KiB 小桶基准推导条目上限，
     * 防止 2,304 B 等小档热块在填满字节配额前被条目上限提前截断）。
     */
    public static CachePolicy ofBytes(long maxBytes) {
        if (maxBytes <= 0L) {
            return new CachePolicy(0, 0L);
        }
        int derivedEntries = (int) Math.min(Integer.MAX_VALUE, Math.max(64L, maxBytes / 2048L));
        return new CachePolicy(derivedEntries, maxBytes);
    }

    /** 按显式条目底线与字节上限组合构造（若 {@code maxBytes > 0}，自动抬升条目上限以充分利用字节配额）。 */
    public static CachePolicy of(int minCapacity, long maxBytes) {
        if (maxBytes <= 0L) {
            return new CachePolicy(minCapacity, 0L);
        }
        int derivedEntries = (int) Math.min(Integer.MAX_VALUE, Math.max(minCapacity, maxBytes / 2048L));
        return new CachePolicy(derivedEntries, maxBytes);
    }
}
