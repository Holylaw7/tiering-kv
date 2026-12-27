package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.AppendEventResult;
import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.MemoryStats;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.ScoringWeights;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MemoryStoreAndIndexTest {

    private static AgentMemoryConfig testConfig(long indexBudgetBytes, int maxPerNs, int maxIdem) {
        return new AgentMemoryConfig(
                true, "127.0.0.1", 0, null, null,
                indexBudgetBytes, maxPerNs, maxIdem,
                2, 16, 2 * 1024 * 1024, 32 * 1024, 512,
                3, 2, 60_000L);
    }

    @Test
    void exactSearchHybridScoringFiltersAndStaleLivenessRecheck() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        TokenRegistry tokens = TokenRegistry.fromJson("{\"t00\":\"tok-0\",\"t01\":\"tok-1\"}");
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, testConfig(16L << 20, 100, 100), tokens, clock::get)) {
            MemoryScope ns = new MemoryScope("t00", "agent-00", "s01");
            store.put(new PutMemory(ns, "r1", MemoryKind.SEMANTIC, "alpha",
                    new float[]{1f, 0f, 0f}, Map.of("tags", "a,b", "env", "prod"), 0.2, MemoryRecord.NO_EXPIRY, null));
            store.put(new PutMemory(ns, "r2", MemoryKind.SEMANTIC, "beta",
                    new float[]{0.8f, 0.6f, 0f}, Map.of("tags", "a", "env", "dev"), 0.95, 5_000L, null));
            store.put(new PutMemory(new MemoryScope("t00", "agent-00", "s02"), "r3", MemoryKind.PROFILE, "gamma",
                    new float[]{0.9f, 0.435f, 0f}, Map.of("tags", "a,b"), 0.5, MemoryRecord.NO_EXPIRY, null));

            // 默认纯余弦精确排序
            SearchResult pure = store.search(new MemoryQuery(
                    MemoryScope.namespace("t00", "agent-00"), new float[]{1f, 0f, 0f}, 10,
                    null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(pure.hits()).extracting(h -> h.id()).containsExactly("r1", "r3", "r2");
            assertThat(pure.degraded()).isFalse();

            // 显式混合打分：高 importance 的 r2 提升
            SearchResult hybrid = store.search(new MemoryQuery(
                    MemoryScope.namespace("t00", "agent-00"), new float[]{1f, 0f, 0f}, 10,
                    null, Map.of(), Set.of(), null, null, true, new ScoringWeights(0.2, 0.8, 0.0, 60_000L)));
            assertThat(hybrid.hits().get(0).id()).isEqualTo("r2");

            // Filter-before-topK: session + kind + requiredTags + metadataEquals
            SearchResult tagFiltered = store.search(new MemoryQuery(
                    ns, new float[]{1f, 0f, 0f}, 5,
                    Set.of(MemoryKind.SEMANTIC), Map.of(), Set.of("b"), 0.1, null, true, ScoringWeights.PURE_COSINE));
            assertThat(tagFiltered.hits()).extracting(h -> h.id()).containsExactly("r1");

            SearchResult metaFiltered = store.search(new MemoryQuery(
                    MemoryScope.namespace("t00", "agent-00"), new float[]{1f, 0f, 0f}, 5,
                    null, Map.of("env", "dev"), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(metaFiltered.hits()).extracting(h -> h.id()).containsExactly("r2");

            // K1 Liveness 回查：直接从底层 KV 删除 r3（模拟过期/外部清理导致的索引 stale），search 绝不复活 r3
            mem.delete(NamespaceKeys.recordKey("t00", "agent-00", "r3"));
            SearchResult afterStale = store.search(new MemoryQuery(
                    MemoryScope.namespace("t00", "agent-00"), new float[]{1f, 0f, 0f}, 10,
                    null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(afterStale.hits()).extracting(h -> h.id()).containsExactly("r1", "r2");

            // TTL 过期不复活
            clock.addAndGet(6_000L);
            assertThat(store.get(new MemoryKey(ns, "r2"), false)).isEmpty();
            SearchResult afterTtl = store.search(new MemoryQuery(
                    MemoryScope.namespace("t00", "agent-00"), new float[]{1f, 0f, 0f}, 10,
                    null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(afterTtl.hits()).extracting(h -> h.id()).containsExactly("r1");
            assertThat(store.statsForTenant("t00").records()).isEqualTo(2L); // r1 + unnotified raw-deleted r3
        }
    }

    @Test
    void workingGetAndTouchExtendsOnlyAndPreservesEmbedding() {
        AtomicLong clock = new AtomicLong(10_000L);
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok");
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, testConfig(16L << 20, 100, 100), tokens, clock::get)) {
            MemoryScope scope = new MemoryScope("t00", "a0", "s1");
            MemoryKey key = new MemoryKey(scope, "w1");
            store.put(new PutMemory(scope, "w1", MemoryKind.WORKING, "note",
                    new float[]{1f, 2f}, Map.of(), 0.5, 5_000L, null)); // expires at 15_000

            // 尝试传更短 TTL（1000ms -> 11_000 <= 15_000）：绝不缩短
            MemoryRecord notShortened = store.getAndTouch(key, 1_000L, true).orElseThrow();
            assertThat(notShortened.expiresAtMillis()).isEqualTo(15_000L);
            assertThat(notShortened.version()).isEqualTo(1L);

            // 推进 3000ms 到 13_000，再 touch 10_000ms -> 延长到 23_000 且保留向量
            clock.set(13_000L);
            MemoryRecord extended = store.getAndTouch(key, 10_000L, true).orElseThrow();
            assertThat(extended.expiresAtMillis()).isEqualTo(23_000L);
            assertThat(extended.version()).isEqualTo(2L);
            assertThat(extended.embeddingCopy()).containsExactly(1f, 2f);

            // 永不过期记录绝不被缩短
            MemoryKey permKey = new MemoryKey(scope, "perm");
            store.put(new PutMemory(scope, "perm", MemoryKind.WORKING, "forever",
                    null, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            MemoryRecord stillPerm = store.getAndTouch(permKey, 1_000L, false).orElseThrow();
            assertThat(stillPerm.expiresAtMillis()).isEqualTo(MemoryRecord.NO_EXPIRY);
        }
    }

    @Test
    void episodicBucketRolloverEvictionAndCursorPagination() {
        AtomicLong clock = new AtomicLong(50_000L);
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok");
        // config: maxEventsPerBucket=3, maxBucketsPerSession=2 -> 最多保留最近 2 桶（最多 6 条）
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, testConfig(16L << 20, 100, 100), tokens, clock::get)) {
            MemoryScope sess = new MemoryScope("t00", "a0", "sess-ep");
            AppendEventResult r1 = null;
            for (int i = 1; i <= 7; i++) {
                clock.addAndGet(10L);
                AppendEventResult r = store.appendEvent(sess, "{\"step\":" + i + "}", null);
                if (i == 4) {
                    r1 = r;
                }
            }
            // 第 1..3 在桶 0（已被裁剪），第 4..6 在桶 1，第 7 在桶 2
            SessionEventsPage recent = store.recentEvents(sess, null, 10);
            assertThat(recent.items()).hasSize(4);
            assertThat(recent.items().get(0).payloadJson()).contains("\"step\":4");
            assertThat(recent.items().get(3).payloadJson()).contains("\"step\":7");

            // 游标向后拉取
            SessionEventsPage after = store.recentEvents(sess, r1.eventId(), 2);
            assertThat(after.items()).hasSize(2);
            assertThat(after.items().get(0).payloadJson()).contains("\"step\":5");
            assertThat(after.items().get(1).payloadJson()).contains("\"step\":6");
            assertThat(after.truncated()).isTrue();
        }
    }

    @Test
    void capacityCapLruBudgetEvictionStreamingFallbackAndBoundedIdempotency() {
        TokenRegistry tokens = TokenRegistry.fromJson("{\"t00\":\"tok-0\",\"t01\":\"tok-1\"}");
        // 预算仅容得下约 1 个小 namespace 索引（1024 B），maxRecordsPerNamespace=5，maxIdem=2
        AgentMemoryConfig tightCfg = testConfig(2048L, 5, 2);
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, tightCfg, tokens)) {
            MemoryScope ns0 = MemoryScope.namespace("t00", "a0");
            MemoryScope ns1 = MemoryScope.namespace("t01", "a0");

            // 幂等重放与冲突检测 + 有界 LRU
            MemoryRecord first = store.put(new PutMemory(ns0, "id1", MemoryKind.SEMANTIC, "hello",
                    new float[]{1f, 0f, 0f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, "k-idem-1"));
            MemoryRecord replay = store.put(new PutMemory(ns0, "id1", MemoryKind.SEMANTIC, "hello",
                    new float[]{1f, 0f, 0f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, "k-idem-1"));
            assertThat(replay.version()).isEqualTo(first.version());
            assertThatThrownBy(() -> store.put(new PutMemory(ns0, "id1", MemoryKind.SEMANTIC, "changed",
                    new float[]{1f, 0f, 0f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, "k-idem-1")))
                    .isInstanceOf(MemoryException.class)
                    .extracting(e -> ((MemoryException) e).code())
                    .isEqualTo(MemoryException.Code.CONFLICT);

            // 写满 5 条后第 6 条触顶 CAPACITY_EXCEEDED
            for (int i = 2; i <= 5; i++) {
                store.put(new PutMemory(ns0, "id" + i, MemoryKind.SEMANTIC, "m" + i,
                        new float[]{1f, i, 0f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, "k-idem-" + i));
            }
            assertThatThrownBy(() -> store.put(new PutMemory(ns0, "id6", MemoryKind.SEMANTIC, "overflow",
                    new float[]{1f, 0f, 0f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null)))
                    .isInstanceOf(MemoryException.class)
                    .extracting(e -> ((MemoryException) e).code())
                    .isEqualTo(MemoryException.Code.CAPACITY_EXCEEDED);

            // 另一个 namespace 也写入 5 条，预算 2048 B 触发 LRU 逐出
            for (int i = 1; i <= 5; i++) {
                store.put(new PutMemory(ns1, "x" + i, MemoryKind.SEMANTIC, "n" + i,
                        new float[]{0f, 1f, i, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            }
            store.search(new MemoryQuery(ns0, new float[]{1f, 0f, 0f, 0f}, 3,
                    null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            store.search(new MemoryQuery(ns1, new float[]{0f, 1f, 0f, 0f}, 3,
                    null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(store.catalog().totalResidentBytes()).isLessThanOrEqualTo(tightCfg.indexBudgetBytes());
        }

        // 单 namespace 超过全局极小预算（64 B）-> 自动退化为有界 top_k 流式扫描并置 degraded=true
        AgentMemoryConfig tinyBudget = testConfig(64L, 100, 10);
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, tinyBudget, tokens)) {
            MemoryScope ns = MemoryScope.namespace("t00", "a0");
            for (int i = 0; i < 10; i++) {
                store.put(new PutMemory(ns, "s" + i, MemoryKind.SEMANTIC, "doc " + i,
                        new float[]{1f, i * 0.1f, 0f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            }
            SearchResult res = store.search(new MemoryQuery(ns, new float[]{1f, 0f, 0f, 0f}, 3,
                    null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(res.degraded()).isTrue();
            assertThat(res.hits()).hasSize(3);
            assertThat(res.hits().get(0).id()).isEqualTo("s0");
            assertThat(store.catalog().totalResidentBytes()).isEqualTo(0L);
            assertThat(store.statsForTenant("t00").degraded()).isTrue();
        }
    }

    @Test
    void coldSstableDeleteExpiryAndStartupConcurrentReconcileStayExact(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok-0");
        MemoryPool pool = new MemoryPool();
        BlockCache cache = new BlockCache(CachePolicy.ofBytes(4L << 20), pool);
        IOStatistics ioStats = new IOStatistics();
        ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(dir.resolve("cold")), cache, ioStats);
        WALManager wal = new WALManager(new WALConfig(dir.resolve("wal"), 1 << 20, WALConfig.FsyncPolicy.ALWAYS));
        MemTable mem = MemTable.create(new MemoryManager(64L << 20));
        StorageEngine engine = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
        try {
            MemoryScope ns = new MemoryScope("t00", "agent-00", "s01");
            try (DefaultMemoryStore store = new DefaultMemoryStore(engine, testConfig(16L << 20, 1000, 100), tokens)) {
                for (int i = 0; i < 20; i++) {
                    store.put(new PutMemory(ns, "rec-" + i, MemoryKind.SEMANTIC, "payload " + i,
                            new float[]{1f, (float) i, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                }
                // 下沉冷 SSTable 后删除 rec-0，确认不复活
                List<KeyValueEntry> coldEntries = new ArrayList<>();
                try (StorageIterator it = mem.iterator()) {
                    while (it.hasNext()) {
                        coldEntries.add(it.next());
                    }
                }
                cold.writeTable(coldEntries);
                mem.removePhysical(NamespaceKeys.recordKey("t00", "agent-00", "rec-0"));
                assertThat(store.delete(new MemoryKey(ns, "rec-0"))).isTrue();
                assertThat(store.get(new MemoryKey(ns, "rec-0"), false)).isEmpty();
            }

            // 模拟重启并验证启动轻量头扫描并发 put/delete 对账零漂移（IB-2 防暗坑细则 #1）
            try (DefaultMemoryStore restarted = new DefaultMemoryStore(engine, testConfig(16L << 20, 1000, 100), tokens)) {
                restarted.startBackgroundReconcile();
                CountDownLatch done = new CountDownLatch(1);
                Thread mutator = new Thread(() -> {
                    restarted.put(new PutMemory(ns, "rec-new-1", MemoryKind.SEMANTIC, "concurrent add",
                            new float[]{1f, 0f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                    restarted.delete(new MemoryKey(ns, "rec-1"));
                    done.countDown();
                });
                mutator.start();
                done.await();
                restarted.catalog().awaitHeaderScan();

                // 初始 20 条 - 删 rec-0 = 19 条；重启并发 +1(rec-new-1) -1(rec-1) = 19 条精确无漂移
                MemoryStats stats = restarted.statsForTenant("t00");
                assertThat(stats.records()).isEqualTo(19L);
                assertThat(stats.namespaces()).isEqualTo(1);
                assertThat(stats.indexResidentBytes()).isEqualTo(0L); // 懒加载未搜索前为 0
                assertThat(restarted.get(new MemoryKey(ns, "rec-0"), false)).isEmpty();
                assertThat(restarted.get(new MemoryKey(ns, "rec-1"), false)).isEmpty();
                assertThat(restarted.get(new MemoryKey(ns, "rec-new-1"), false)).isPresent();
            }
        } finally {
            wal.close();
            cold.close();
            mem.close();
        }
    }
}
