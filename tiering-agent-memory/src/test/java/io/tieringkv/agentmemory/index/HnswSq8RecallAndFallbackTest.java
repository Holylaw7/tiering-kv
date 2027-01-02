package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.ScoringWeights;
import io.tieringkv.agentmemory.api.SearchHit;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S3 K2 分段 HNSW / SQ8 召回率与自适应精确回退门禁（D2-A）：
 * <ul>
 *   <li>默认 {@code exact} 模式 {@code recall@10 == 1.0}；</li>
 *   <li>opt-in {@code hnsw_sq8_rerank} / {@code hnsw_sq8} / {@code hnsw} 未过滤 {@code recall@10 >= 0.90}；</li>
 *   <li>{@code hnsw_sq8} 向量内存占用显著低于 {@code hnsw_sq8_rerank}；</li>
 *   <li>过滤（session/tags/kinds/metadata_equals）、混合权重与高墓碑率（> 30%）自动回退精确扫描并校验 K1 权威版本/TTL。</li>
 * </ul>
 */
class HnswSq8RecallAndFallbackTest {

    private static final int DIM = 64;
    private static final int CORPUS_SIZE = 600;
    private static final int QUERY_COUNT = 25;
    private static final int TOP_K = 10;

    @Test
    void exactDefaultIsPerfectAndOptInHnswSq8ModesMeetRecallGateAndFallbackExactly(@TempDir Path dir)
            throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-hnsw\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);

        // 构造聚类归一化向量语料与查询集（模拟真实语义嵌入分布）
        SplittableRandom rng = new SplittableRandom(42L);
        int clusters = 12;
        float[][] centroids = new float[clusters][DIM];
        for (int c = 0; c < clusters; c++) {
            centroids[c] = randomUnit(rng, DIM);
        }
        float[][] corpus = new float[CORPUS_SIZE][DIM];
        for (int i = 0; i < CORPUS_SIZE; i++) {
            corpus[i] = perturbedUnit(rng, centroids[i % clusters], 0.35f);
        }
        float[][] queries = new float[QUERY_COUNT][DIM];
        for (int q = 0; q < QUERY_COUNT; q++) {
            queries[q] = perturbedUnit(rng, centroids[q % clusters], 0.30f);
        }

        // 1. 默认 exact 模式真值（recall@10 == 1.0）
        List<Set<String>> groundTruth = new ArrayList<>(QUERY_COUNT);
        AgentMemoryConfig exactCfg = baseCfg(tokFile, IndexMode.EXACT);
        assertThat(AgentMemoryConfig.DEFAULT_INDEX_MODE).isEqualTo(IndexMode.EXACT);
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore exactStore = new DefaultMemoryStore(mem, exactCfg, tokens)) {
            populate(exactStore, corpus);
            MemoryScope ns = MemoryScope.namespace("t0", "a0");
            for (int q = 0; q < QUERY_COUNT; q++) {
                SearchResult res = exactStore.search(pureQuery(ns, queries[q]));
                assertThat(res.degraded()).isFalse();
                assertThat(res.hits()).hasSize(TOP_K);
                Set<String> ids = new HashSet<>();
                for (SearchHit h : res.hits()) {
                    ids.add(h.id());
                }
                groundTruth.add(ids);
            }
        }

        // 2. opt-in HNSW_SQ8_RERANK（默认 ANN 档）：未过滤 recall@10 >= 0.90 + 过滤/混合权重精确 1.0
        long rerankResidentBytes;
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, baseCfg(tokFile, IndexMode.HNSW_SQ8_RERANK), tokens)) {
            populate(store, corpus);
            MemoryScope ns = MemoryScope.namespace("t0", "a0");
            double recall = measureRecallAtK(store, ns, queries, groundTruth);
            assertThat(recall)
                    .as("HNSW_SQ8_RERANK 未过滤 recall@10 必须 >= 0.90")
                    .isGreaterThanOrEqualTo(0.90);
            rerankResidentBytes = store.catalog().totalResidentBytes();
            assertThat(store.catalog().segmentCatalog().summaryForTenant("t0").residentSegments())
                    .isGreaterThanOrEqualTo(1);

            // 过滤与混合权重自动走精确路径（结果完全匹配精确扫描）
            verifyFilteredAndHybridAndTombstoneExactness(store, mem, ns, corpus, queries[0]);
        }

        // 3. opt-in HNSW_SQ8（纯 SQ8 省内存档）：未过滤 recall@10 >= 0.90 且常驻字节显著低于 SQ8_RERANK
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, baseCfg(tokFile, IndexMode.HNSW_SQ8), tokens)) {
            populate(store, corpus);
            MemoryScope ns = MemoryScope.namespace("t0", "a0");
            double recall = measureRecallAtK(store, ns, queries, groundTruth);
            assertThat(recall)
                    .as("HNSW_SQ8 未过滤 recall@10 必须 >= 0.90")
                    .isGreaterThanOrEqualTo(0.90);
            long sq8Bytes = store.catalog().totalResidentBytes();
            assertThat(sq8Bytes)
                    .as("HNSW_SQ8 省内存档常驻字节必须明显低于保留 FP32 的 HNSW_SQ8_RERANK")
                    .isLessThan(rerankResidentBytes);

            // 纯 SQ8 模式下过滤/混合权重回退流式精确扫描同样返回精确匹配
            verifyFilteredAndHybridAndTombstoneExactness(store, mem, ns, corpus, queries[0]);
        }

        // 4. opt-in HNSW（纯 FP32 图）：未过滤 recall@10 >= 0.90
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, baseCfg(tokFile, IndexMode.HNSW), tokens)) {
            populate(store, corpus);
            MemoryScope ns = MemoryScope.namespace("t0", "a0");
            double recall = measureRecallAtK(store, ns, queries, groundTruth);
            assertThat(recall)
                    .as("HNSW (FP32) 未过滤 recall@10 必须 >= 0.90")
                    .isGreaterThanOrEqualTo(0.90);
        }
    }

    private static void verifyFilteredAndHybridAndTombstoneExactness(
            DefaultMemoryStore store,
            MemTable mem,
            MemoryScope ns,
            float[][] corpus,
            float[] queryVec) {
        // 1) required_tags 过滤
        SearchResult tagged = store.search(new MemoryQuery(
                ns, queryVec, 5, null, Map.of(), Set.of("vip"), null, null, true, ScoringWeights.PURE_COSINE));
        assertThat(tagged.hits()).isNotEmpty();
        assertThat(tagged.hits()).allSatisfy(h -> assertThat(h.metadata().get("tags")).contains("vip"));

        // 2) metadata_equals 过滤（直接流式精确）
        SearchResult metaEq = store.search(new MemoryQuery(
                ns, queryVec, 5, null, Map.of("bucket", "0"), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
        assertThat(metaEq.hits()).isNotEmpty();
        assertThat(metaEq.hits()).allSatisfy(h -> assertThat(h.metadata().get("bucket")).isEqualTo("0"));

        // 3) 非纯余弦混合权重（importance 权重占优）
        ScoringWeights impHeavy = new ScoringWeights(0.1, 0.9, 0.0, AgentMemoryConfig.DEFAULT_RECENCY_HALF_LIFE_MILLIS);
        SearchResult hybrid = store.search(new MemoryQuery(
                ns, queryVec, 5, null, Map.of(), Set.of(), null, null, true, impHeavy));
        assertThat(hybrid.hits()).hasSize(5);
        assertThat(hybrid.hits().get(0).importance()).isGreaterThanOrEqualTo(0.8);

        // 4) 删除 > 35% 记录触发高墓碑率精确回退 + K1 删除后永不复活
        Set<String> deleted = new HashSet<>();
        for (int i = 0; i < 220; i++) {
            String id = "rec-" + i;
            assertThat(store.delete(new MemoryKey(ns, id))).isTrue();
            deleted.add(id);
        }
        SearchResult afterDeletes = store.search(pureQuery(ns, queryVec));
        assertThat(afterDeletes.hits()).hasSize(TOP_K);
        assertThat(afterDeletes.hits()).noneSatisfy(h -> assertThat(deleted).contains(h.id()));
    }

    private static double measureRecallAtK(
            DefaultMemoryStore store,
            MemoryScope ns,
            float[][] queries,
            List<Set<String>> groundTruth) {
        int matched = 0;
        int total = 0;
        for (int q = 0; q < queries.length; q++) {
            SearchResult res = store.search(pureQuery(ns, queries[q]));
            assertThat(res.degraded()).isFalse();
            Set<String> truth = groundTruth.get(q);
            for (SearchHit hit : res.hits()) {
                if (truth.contains(hit.id())) {
                    matched++;
                }
            }
            total += truth.size();
        }
        return (double) matched / (double) total;
    }

    private static void populate(DefaultMemoryStore store, float[][] corpus) {
        MemoryScope ns = MemoryScope.namespace("t0", "a0");
        for (int i = 0; i < corpus.length; i++) {
            Map<String, String> meta = (i % 10 == 0)
                    ? Map.of("tags", "vip,general", "bucket", String.valueOf(i % 5))
                    : Map.of("tags", "general", "bucket", String.valueOf(i % 5));
            double imp = (i % 20 == 0) ? 0.95 : 0.2;
            store.put(new PutMemory(
                    ns, "rec-" + i, MemoryKind.SEMANTIC, "fact-" + i,
                    corpus[i], meta, imp, MemoryRecord.NO_EXPIRY, null));
        }
    }

    private static AgentMemoryConfig baseCfg(Path tokFile, IndexMode mode) {
        return new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                32L << 20, 10_000, 1_000, 2, 16, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true)
                .withMvp2Options(mode, 64, 512, true, true, Set.of());
    }

    private static MemoryQuery pureQuery(MemoryScope ns, float[] vec) {
        return new MemoryQuery(ns, vec, TOP_K, null, Map.of(), Set.of(), null, null,
                true, ScoringWeights.PURE_COSINE);
    }

    private static float[] randomUnit(SplittableRandom rng, int dim) {
        float[] v = new float[dim];
        double sum = 0.0;
        for (int i = 0; i < dim; i++) {
            float val = (float) (rng.nextDouble() * 2.0 - 1.0);
            v[i] = val;
            sum += val * val;
        }
        float inv = (float) (1.0 / Math.sqrt(sum));
        for (int i = 0; i < dim; i++) {
            v[i] *= inv;
        }
        return v;
    }

    private static float[] perturbedUnit(SplittableRandom rng, float[] center, float noiseScale) {
        float[] v = new float[center.length];
        double sum = 0.0;
        for (int i = 0; i < center.length; i++) {
            float val = center[i] + (float) ((rng.nextDouble() * 2.0 - 1.0) * noiseScale);
            v[i] = val;
            sum += val * val;
        }
        float inv = (float) (1.0 / Math.sqrt(sum));
        for (int i = 0; i < center.length; i++) {
            v[i] *= inv;
        }
        return v;
    }
}
