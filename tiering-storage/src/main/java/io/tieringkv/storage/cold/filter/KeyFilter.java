package io.tieringkv.storage.cold.filter;

import io.tieringkv.storage.cold.ColdCorruptionException;

/**
 * SSTable 键过滤器统一抽象（ADR-0397 Wave 10D）：
 * 支持 v1 全局 FastRange {@link BloomFilter} 与 v2 64B 缓存行局部 {@link BlockedBloomFilter}。
 */
public interface KeyFilter {

    byte FORMAT_BLOOM_V1 = 1;
    byte FORMAT_BLOCKED_BLOOM_V2 = 2;

    void put(byte[] key);

    boolean mightContain(byte[] key);

    byte[] serialize();

    byte formatId();

    /** 按 Footer 声明的过滤器格式反序列化，未知格式 Fail-Closed 抛出 {@link ColdCorruptionException}。 */
    static KeyFilter deserialize(byte formatId, byte[] data) {
        return switch (formatId) {
            case FORMAT_BLOOM_V1 -> BloomFilter.deserialize(data);
            case FORMAT_BLOCKED_BLOOM_V2 -> BlockedBloomFilter.deserialize(data);
            default -> throw new ColdCorruptionException("unsupported bloom format: " + formatId);
        };
    }
}
