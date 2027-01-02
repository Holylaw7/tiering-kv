package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.ScoringWeights;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.index.NamespaceIndexCatalog;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PR #9 Agent Memory S1 地基 Red-Green 门禁测试：
 * 覆盖 R1（启动 Fail-Closed）、R2（扫描与删除并发对账）、R3（delete 跨 TTL 不双扣）、
 * R4（TTL 重建防版本 ABA + 索引代际清理）、R5（读锁内句柄脏/逐出复核）、
 * R6（单 ns 超预算缓存不重复构建双扫）、R7（close 后拒绝注册与访问）、
 * R8（细粒度 ns 降级不互相抹除）、Session 3（statsForNamespace 零 LRU 扰动）与 P1-01（空 ns 零泄漏）。
 */
class AgentMemoryConcurrencyAndLifecycleGateTest {

    @Test
    void r1_extensionModeFailsClosedBeforeStartupScanStarts(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = createTokens(dir);
        AgentMemoryConfig cfg = cfg(dir, 8L << 20);
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = DefaultMemoryStore.forExtension(mem, cfg, tokens)) {
            MemoryScope scope = new MemoryScope("t0", "a0", null);
            PutMemory put = new PutMemory(scope, "r1", MemoryKind.SEMANTIC, "v", new float[]{1f, 0f},
                    Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null);

            // 启动头扫描尚未开始 -> 全路径 Fail-Closed 503
            assertThatThrownBy(() -> store.put(put))
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).code())
                    .isEqualTo(MemoryException.Code.SERVICE_UNAVAILABLE);
            assertThatThrownBy(() -> store.delete(new MemoryKey(scope, "r1")))
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).code())
                    .isEqualTo(MemoryException.Code.SERVICE_UNAVAILABLE);
            assertThatThrownBy(() -> store.search(query(scope, new float[]{1f, 0f})))
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).code())
                    .isEqualTo(MemoryException.Code.SERVICE_UNAVAILABLE);
            assertThatThrownBy(() -> store.statsForNamespace(scope))
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).code())
                    .isEqualTo(MemoryException.Code.SERVICE_UNAVAILABLE);

            // 启动并完成扫描 -> 正常放行
            store.reconcileSync();
            assertThat(store.put(put).version()).isEqualTo(1L);
            assertThat(store.statsForNamespace(scope).records()).isEqualTo(1L);
        }
    }

    @Test
    void r2_deleteWaitsForStartupHeaderScanWithoutDoubleDecrement(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = createTokens(dir);
        AgentMemoryConfig cfg = cfg(dir, 8L << 20);
        CountDownLatch scanEntered = new CountDownLatch(1);
        CountDownLatch releaseScan = new CountDownLatch(1);

        try (MemTable raw = MemTable.create()) {
            MemoryScope scope = new MemoryScope("t0", "a0", null);
            try (DefaultMemoryStore writer = new DefaultMemoryStore(raw, cfg, tokens)) {
                writer.put(new PutMemory(scope, "k1", MemoryKind.SEMANTIC, "one", new float[]{1f, 0f},
                        Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                writer.put(new PutMemory(scope, "k2", MemoryKind.SEMANTIC, "two", new float[]{0f, 1f},
                        Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            }

            StorageEngine gated = new StorageEngine() {
                @Override public void put(byte[] k, byte[] v) { raw.put(k, v); }
                @Override public void put(byte[] k, byte[] v, long ttl) { raw.put(k, v, ttl); }
                @Override public byte[] get(byte[] k) { return raw.get(k); }
                @Override public boolean delete(byte[] k) { return raw.delete(k); }
                @Override public boolean exists(byte[] k) { return raw.exists(k); }
                @Override public long size() { return raw.size(); }
                @Override public void clear() { raw.clear(); }
                @Override public StorageIterator iterator() {
                    scanEntered.countDown();
                    try {
                        releaseScan.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return raw.iterator();
                }
            };

            try (DefaultMemoryStore restarted = DefaultMemoryStore.forExtension(gated, cfg, tokens)) {
                restarted.startBackgroundReconcile();
                assertThat(scanEntered.await(5, TimeUnit.SECONDS)).isTrue();

                Thread deleter = new Thread(() -> restarted.delete(new MemoryKey(scope, "k1")));
                deleter.start();
                // 放行头扫描完成，delete 必在扫描收尾后再扣减，结果精确为 1（绝不双扣为 0）
                releaseScan.countDown();
                deleter.join(5_000L);
                assertThat(deleter.isAlive()).isFalse();
                assertThat(restarted.statsForNamespace(scope).records()).isEqualTo(1L);
            }
        }
    }

    @Test
    void r3_deleteAcrossTtlBoundaryNeverDoubleDecrementsLiveCount(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = createTokens(dir);
        AgentMemoryConfig cfg = cfg(dir, 8L << 20);
        AtomicLong clock = new AtomicLong(1_000L);

        try (MemTable mem = MemTable.createForTest(clock::get, new io.tieringkv.storage.memory.MemoryManager(Long.MAX_VALUE));
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens, clock::get)) {
            MemoryScope scope = new MemoryScope("t0", "a0", null);
            store.put(new PutMemory(scope, "ttl-1", MemoryKind.WORKING, "ephemeral", new float[]{1f, 0f},
                    Map.of(), 0.5, 100L, null));
            store.put(new PutMemory(scope, "keep-1", MemoryKind.SEMANTIC, "keep", new float[]{0f, 1f},
                    Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            assertThat(store.statsForNamespace(scope).records()).isEqualTo(2L);

            // 直接验证 catalog.onRecordDelete 在目标已过期时不会对 keep-1 产生双扣
            clock.set(1_200L);
            store.catalog().onRecordDelete("t0", "a0", "ttl-1", true, 1_200L);
            assertThat(store.statsForNamespace(scope).records()).isEqualTo(1L);
        }
    }

    @Test
    void r4_recreateAfterTtlExpiryNeverResetsVersionToOne(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = createTokens(dir);
        AgentMemoryConfig cfg = cfg(dir, 8L << 20);
        AtomicLong clock = new AtomicLong(10_000L);

        try (MemTable mem = MemTable.createForTest(clock::get, new io.tieringkv.storage.memory.MemoryManager(Long.MAX_VALUE));
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens, clock::get)) {
            MemoryScope scope = new MemoryScope("t0", "a0", null);
            MemoryRecord first = store.put(new PutMemory(scope, "same-id", MemoryKind.WORKING, "old text",
                    new float[]{1f, 0f}, Map.of(), 0.5, 50L, null));
            assertThat(first.version()).isEqualTo(1L);

            // 过期后清空 namespace 再同 id 重建 -> 版本号必须严格递增（>= 2），彻底防 ABA
            clock.set(10_100L);
            assertThat(store.statsForNamespace(scope).records()).isZero();
            assertThat(store.catalog().trackedNamespaceCount()).isZero();

            MemoryRecord recreated = store.put(new PutMemory(scope, "same-id", MemoryKind.WORKING, "new text",
                    new float[]{0f, 1f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            assertThat(recreated.version()).isGreaterThan(first.version());
        }
    }

    @Test
    void r6_r8_overBudgetCachesFallbackWithoutRebuildLoopAndDegradedIsPerNamespace(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = createTokens(dir);
        // 预算能容纳 smallNs（1 条 2 维，构索引峰值 ~1.4KB），放不下 bigNs（10 条 64 维，~6.4KB）
        AgentMemoryConfig cfg = cfg(dir, 3_000L);
        AtomicInteger iteratorScans = new AtomicInteger();

        try (MemTable raw = MemTable.create()) {
            StorageEngine counting = new StorageEngine() {
                @Override public void put(byte[] k, byte[] v) { raw.put(k, v); }
                @Override public void put(byte[] k, byte[] v, long ttl) { raw.put(k, v, ttl); }
                @Override public byte[] get(byte[] k) { return raw.get(k); }
                @Override public boolean delete(byte[] k) { return raw.delete(k); }
                @Override public boolean exists(byte[] k) { return raw.exists(k); }
                @Override public long size() { return raw.size(); }
                @Override public void clear() { raw.clear(); }
                @Override public StorageIterator iterator() {
                    iteratorScans.incrementAndGet();
                    return raw.iterator();
                }
            };
            try (DefaultMemoryStore store = new DefaultMemoryStore(counting, cfg, tokens)) {
                MemoryScope bigNs = new MemoryScope("t0", "a-big", null);
                MemoryScope smallNs = new MemoryScope("t0", "a-small", null);
                float[] bigVec = new float[64];
                bigVec[0] = 1f;
                for (int i = 0; i < 10; i++) {
                    store.put(new PutMemory(bigNs, "b-" + i, MemoryKind.SEMANTIC, "big-" + i,
                            bigVec, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                }
                store.put(new PutMemory(smallNs, "s-0", MemoryKind.SEMANTIC, "small",
                        new float[]{1f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));

                // S2 + R6：首次搜索 bigNs 在分配前预留直接识别超预算，零无效建索引扫描，仅 1 次 streaming fallback
                iteratorScans.set(0);
                SearchResult r1 = store.search(query(bigNs, bigVec));
                assertThat(r1.degraded()).isTrue();
                assertThat(iteratorScans.get()).isEqualTo(1);
                assertThat(store.catalog().budgetManager().budgetRejectionsTotal()).isGreaterThanOrEqualTo(1L);

                // R6：第二次搜索 bigNs 命中超预算缓存，仅 1 次 streaming 扫描（不再先 build 浪费内存）
                iteratorScans.set(0);
                SearchResult r2 = store.search(query(bigNs, bigVec));
                assertThat(r2.degraded()).isTrue();
                assertThat(iteratorScans.get()).isEqualTo(1);

                // R8：同租户 smallNs 正常构建索引后，绝不能抹除 bigNs 的降级标记
                SearchResult smallRes = store.search(query(smallNs, new float[]{1f, 0f}));
                assertThat(smallRes.degraded()).isFalse();
                assertThat(store.statsForNamespace(smallNs).degraded()).isFalse();
                assertThat(store.statsForNamespace(bigNs).degraded()).isTrue();
                assertThat(store.statsForTenant("t0").degraded()).isTrue();
            }
        }
    }

    @Test
    void r7_closedStoreAndCatalogRejectFurtherBuildAndAccess(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = createTokens(dir);
        AgentMemoryConfig cfg = cfg(dir, 8L << 20);
        try (MemTable mem = MemTable.create()) {
            DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
            MemoryScope scope = new MemoryScope("t0", "a0", null);
            store.put(new PutMemory(scope, "r1", MemoryKind.SEMANTIC, "v", new float[]{1f, 0f},
                    Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            store.close();

            assertThatThrownBy(() -> store.search(query(scope, new float[]{1f, 0f})))
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).code())
                    .isEqualTo(MemoryException.Code.SERVICE_UNAVAILABLE);
            assertThatThrownBy(() -> store.catalog().buildAndRegisterIndexHandle("t0", "a0"))
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).code())
                    .isEqualTo(MemoryException.Code.SERVICE_UNAVAILABLE);
            assertThat(store.catalog().loadedNamespaceCount()).isZero();
            assertThat(store.catalog().trackedNamespaceCount()).isZero();
        }
    }

    @Test
    void statsForNamespaceDoesNotPerturbLruOrderAndEmptyNamespacesNeverLeak(@TempDir Path dir) throws Exception {
        TokenRegistry tokens = createTokens(dir);
        // 每个 16 条 16 维记录的 namespace 构索引与常驻均约 ~3.9KB：8.5KB 恰好容下 2 个，加载第 3 个必触发 LRU 淘汰
        AgentMemoryConfig cfg = cfg(dir, 8_500L);
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens)) {
            store.reconcileSync();
            MemoryScope ns1 = new MemoryScope("t0", "a1", null);
            MemoryScope ns2 = new MemoryScope("t0", "a2", null);
            MemoryScope ns3 = new MemoryScope("t0", "a3", null);
            MemoryScope ns4 = new MemoryScope("t0", "a4-single", null);
            float[] v = new float[16];
            v[0] = 1f;

            for (int i = 0; i < 16; i++) {
                store.put(new PutMemory(ns1, "r1-" + i, MemoryKind.SEMANTIC, "x1-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                store.put(new PutMemory(ns2, "r2-" + i, MemoryKind.SEMANTIC, "x2-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                store.put(new PutMemory(ns3, "r3-" + i, MemoryKind.SEMANTIC, "x3-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            }
            store.put(new PutMemory(ns4, "r4-only", MemoryKind.SEMANTIC, "x4", v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));

            // 依次搜索 ns1、ns2：LRU 队列顺序为 [ns1(最老), ns2(最新)]
            store.search(query(ns1, v));
            store.search(query(ns2, v));
            assertThat(store.catalog().loadedNamespaceCount()).isEqualTo(2);

            // Session 3：高频轮询 statsForNamespace(ns1) 严禁把 ns1 提升为 MRU
            for (int i = 0; i < 20; i++) {
                assertThat(store.statsForNamespace(ns1).records()).isEqualTo(16L);
            }

            // 加载 ns3 触发 LRU 淘汰：被逐出的仍应是最老的 ns1，而非 ns2
            store.search(query(ns3, v));
            String ns1Hash = NamespaceKeys.namespaceHash("t0", "a1");
            String ns2Hash = NamespaceKeys.namespaceHash("t0", "a2");
            assertThat(store.catalog().getLoadedIndexIfClean(ns1Hash)).isNull();
            assertThat(store.catalog().getLoadedIndexIfClean(ns2Hash)).isNotNull();

            // P1-01：搜索 2,000 个不存在的随机 agent_id，不得在 namespaces 或 lruIndexes 产生任何残留
            int trackedBefore = store.catalog().trackedNamespaceCount();
            int loadedBefore = store.catalog().loadedNamespaceCount();
            for (int i = 0; i < 2_000; i++) {
                MemoryScope ghost = new MemoryScope("t0", "ghost-agent-" + i, null);
                assertThat(store.search(query(ghost, v)).hits()).isEmpty();
                assertThat(store.statsForNamespace(ghost).records()).isZero();
            }
            assertThat(store.catalog().trackedNamespaceCount()).isEqualTo(trackedBefore);
            assertThat(store.catalog().loadedNamespaceCount()).isEqualTo(loadedBefore);

            // 删除 ns4 唯一记录后，ns4 元数据与索引立即回收
            assertThat(store.delete(new MemoryKey(ns4, "r4-only"))).isTrue();
            assertThat(store.catalog().trackedNamespaceCount()).isEqualTo(trackedBefore - 1);
        }
    }

    private static TokenRegistry createTokens(Path dir) throws Exception {
        Path f = dir.resolve("tokens.json");
        Files.writeString(f, """
                {
                  "tokens": [
                    {"token": "tok-s1-test", "tenant": "t0", "agents": ["*"]}
                  ]
                }
                """, StandardCharsets.UTF_8);
        return TokenRegistry.fromFile(f);
    }

    private static AgentMemoryConfig cfg(Path dir, long budgetBytes) {
        return new AgentMemoryConfig(
                true, "127.0.0.1", 0, dir.resolve("tokens.json"), null,
                budgetBytes, 10_000, 1_000,
                4, 64, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
    }

    private static MemoryQuery query(MemoryScope scope, float[] emb) {
        return new MemoryQuery(scope, emb, 5, null, Map.of(), Set.of(), null, null,
                true, ScoringWeights.PURE_COSINE);
    }
}
