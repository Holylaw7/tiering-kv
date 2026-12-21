package io.tieringkv.cache.block;

/** Block Cache 键（ADR-0028 / Wave 10D splitmix64 雪崩哈希：消除 4KiB 块偏移对齐导致的分片倾斜与探查聚集）。 */
public record CacheKey(long tableId, long blockOffset) {

    /** 原始双长整型 splitmix64 雪崩哈希（供 {@link BlockCache} 零装箱分片与原生开放定址表复用）。 */
    public static int hash(long tableId, long blockOffset) {
        long h = tableId * 0x9e3779b97f4a7c15L ^ blockOffset;
        h = (h ^ (h >>> 33)) * 0xff51afd7ed558ccdL;
        h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return (int) (h ^ (h >>> 33));
    }

    @Override
    public int hashCode() {
        return hash(tableId, blockOffset);
    }
}
