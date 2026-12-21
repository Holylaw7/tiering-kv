package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stage 3（ADR-0405）10,000 步随机差分属性测试：
 * 在 pread + fadvise(always) + 早期 L0 (4) + 墓碑占比回收 + 自适应限速 + 有界 BlockCache + v1/v2 混读下，
 * 逐步与纯内存参考模型比对，验证 0 偏差、0 复活、0 丢数与重启一致性。
 */
class Stage3ColdIoAndCompactionDifferentialTest {

    @TempDir
    Path tempDir;

    @Test
    void tenThousandRandomOperationsWithRestartsAndV1V2MixMatchReferenceModelExactly() throws Exception {
        Path coldDir = tempDir.resolve("diff-10k");
        Map<String, byte[]> model = new HashMap<>();
        SplittableRandom rng = new SplittableRandom(730_405L);
        int keySpace = 200;

        // 先写入一张 v1 黄金旧表，验证 Stage 3 全新 pread/fadvise/compaction 栈 100% 向前兼容 v1+v2 混读
        ColdStorageEngine.Config v1Cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withFormatOptions(SstableFormatOptions.v1())
                .withCompactionThreshold(100);
        try (ColdStorageEngine legacy = new ColdStorageEngine(v1Cfg)) {
            List<KeyValueEntry> seedBatch = new ArrayList<>(40);
            long now = System.currentTimeMillis();
            for (int i = 0; i < 40; i++) {
                String k = keyName(i);
                byte[] v = randomValue(rng, 64, 256);
                seedBatch.add(KeyValueEntry.live(
                        k.getBytes(StandardCharsets.UTF_8), v, now, StorageEngine.NO_TTL, i + 1L));
                model.put(k, v);
            }
            legacy.writeTable(seedBatch);
        }

        ColdStorageEngine.Config v2Cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withFormatOptions(SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_LZ4, 8))
                .withPendingThresholdBytes(128L << 10)
                .withCompactionThreshold(4)
                .withTombstoneCompaction(0.25, 50L)
                .withColdIoMode(ColdIoOptions.ColdIoMode.PREAD)
                .withColdFadviseMode(ColdIoOptions.ColdFadviseMode.ALWAYS)
                .withCompactionRateMode(CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE);

        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(CachePolicy.of(256, 256L << 10), pool);
        ColdStorageEngine cold = new ColdStorageEngine(v2Cfg, cache, new IOStatistics());
        long versionSeq = 100L;
        try {
            for (int step = 1; step <= 10_000; step++) {
                int op = rng.nextInt(100);
                String k = keyName(rng.nextInt(keySpace));
                byte[] kb = k.getBytes(StandardCharsets.UTF_8);

                if (op < 45) {
                    // PUT（混合小/中/大高熵与可压缩值）
                    byte[] val = (op % 5 == 0)
                            ? ("compressible-".repeat(16) + step).getBytes(StandardCharsets.UTF_8)
                            : randomValue(rng, 32, 1024);
                    cold.put(KeyValueEntry.live(kb, val, System.currentTimeMillis(),
                            StorageEngine.NO_TTL, ++versionSeq));
                    model.put(k, val);
                } else if (op < 68) {
                    // DELETE
                    cold.delete(kb);
                    model.remove(k);
                } else if (op < 94) {
                    // GET 逐步逐键比对
                    byte[] actual = cold.get(kb);
                    byte[] expected = model.get(k);
                    assertThat(actual)
                            .as("GET mismatch at step %d for key %s", step, k)
                            .isEqualTo(expected);
                } else if (op < 97) {
                    // 显式 flushPending
                    cold.flushPending();
                } else {
                    // 显式 compactIfNeeded
                    cold.compactIfNeeded();
                }

                // 每 2,000 步全量 SCAN 校验 + 冷重启（验证懒加载、Manifest 持久化与 0 复活）
                if (step % 2_000 == 0) {
                    assertFullScanMatches(cold, model, step);
                    assertThat(cache.usedBytes()).isLessThanOrEqualTo(cache.maxBytes());
                    cold.close();
                    cache.clear();
                    cold = new ColdStorageEngine(v2Cfg, cache, new IOStatistics());
                    assertThat(cold.openReaderCount()).isZero();
                    assertFullScanMatches(cold, model, step);
                }
            }
        } finally {
            cold.close();
            cache.clear();
        }
        assertThat(cache.usedBytes()).isZero();
        assertThat(cache.size()).isZero();
        assertThat(pool.pooledBytes()).isGreaterThanOrEqualTo(0L);
    }

    private static void assertFullScanMatches(ColdStorageEngine cold, Map<String, byte[]> model, int step) {
        Map<String, byte[]> observed = new TreeMap<>();
        try (StorageIterator it = cold.iterator()) {
            while (it.hasNext()) {
                KeyValueEntry e = it.next();
                String key = new String(e.key(), StandardCharsets.UTF_8);
                assertThat(observed.put(key, e.value()))
                        .as("duplicate key %s in cold scan at step %d", key, step)
                        .isNull();
            }
        }
        assertThat(observed.keySet())
                .as("keyset mismatch at step %d", step)
                .isEqualTo(model.keySet());
        for (Map.Entry<String, byte[]> entry : model.entrySet()) {
            assertThat(observed.get(entry.getKey()))
                    .as("scan value mismatch for %s at step %d", entry.getKey(), step)
                    .isEqualTo(entry.getValue());
        }
    }

    private static String keyName(int idx) {
        return String.format("diff:k%04d", idx);
    }

    private static byte[] randomValue(SplittableRandom rng, int minLen, int maxLen) {
        int len = minLen + rng.nextInt(maxLen - minLen + 1);
        byte[] out = new byte[len];
        rng.nextBytes(out);
        return out;
    }
}
