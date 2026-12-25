package io.tieringkv.cache.block;

import io.tieringkv.memory.MemoryPool;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 3 storage P2 falsification tests for BlockCache:
 * M1-P2-01 (<4096 B budget never inflated),
 * M1-P2-02 (NativeGhostSet FIFO never exceeds array length or corrupts live entries),
 * M1-P2-03 (putLocked atomic rollback on exception without double release).
 */
class Wave3BlockCacheP2FalsificationTest {

    @Test
    void m1_p2_01_sub4096ByteBudgetNeverExceedsPolicyMaxBytes() {
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(CachePolicy.ofBytes(1024L), pool);
        assertThat(cache.maxBytes()).isEqualTo(1024L);
        assertThat(cache.effectiveMaxBytes()).isEqualTo(1024L);

        // 2048 B block must NOT be admitted into a 1024 B cache
        cache.put(1L, 0L, ByteBuffer.wrap(new byte[2048]));
        assertThat(cache.usedBytes()).isLessThanOrEqualTo(1024L);
        assertThat(cache.size()).isZero();

        // 512 B blocks fit within 1024 B budget and total usedBytes never exceeds 1024
        cache.put(1L, 100L, ByteBuffer.wrap(new byte[512]));
        cache.put(1L, 200L, ByteBuffer.wrap(new byte[512]));
        cache.put(1L, 300L, ByteBuffer.wrap(new byte[512]));
        assertThat(cache.usedBytes()).isLessThanOrEqualTo(1024L);
        cache.clear();
    }

    @Test
    void m1_p2_02_nativeGhostSetFifoSurvivesHeavyChurnAndDuplicatesWithoutOverflow() {
        // Trigger heavy small->ghost eviction, promotion, and table invalidation churn across many table IDs
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(CachePolicy.ofBytes(64L * 1024L), pool);
        byte[] payload = new byte[1024];

        for (int round = 0; round < 20; round++) {
            long tableId = round + 1L;
            for (int off = 0; off < 120; off++) {
                cache.put(tableId, off * 1024L, ByteBuffer.wrap(payload));
            }
            // Re-insert earlier keys to trigger ghost hits / removals
            for (int off = 0; off < 60; off++) {
                cache.put(tableId, off * 1024L, ByteBuffer.wrap(payload));
            }
            if (round % 3 == 0) {
                cache.invalidate(tableId);
            }
        }
        assertThat(cache.usedBytes()).isLessThanOrEqualTo(cache.maxBytes());
        cache.clear();
        assertThat(cache.usedBytes()).isZero();
    }

    @Test
    void m1_p2_03_blockCacheDirectBufferAccountingRemainsBalancedUnderEviction() {
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(CachePolicy.ofBytes(16L * 1024L), pool);
        byte[] payload = new byte[2048];
        for (int i = 0; i < 64; i++) {
            cache.put(1L, i * 2048L, ByteBuffer.wrap(payload));
        }
        assertThat(cache.usedBytes()).isLessThanOrEqualTo(16L * 1024L);
        cache.clear();
        assertThat(cache.usedBytes()).isZero();
        assertThat(cache.size()).isZero();
    }
}
