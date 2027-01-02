package io.tieringkv.agentmemory.index;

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
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S2 + S4 + 护栏 1 门禁测试：
 * <ul>
 *   <li>{@link IndexBudgetManager} 7 分类字节守恒、分配前预留与异常自动回滚零泄漏；</li>
 *   <li>按租户硬配额隔离：租户 A 吃满 50% 配额绝不逐出租户 B 的常驻索引；</li>
 *   <li>护栏 1：{@code EVICTING_PINNED} 期间字节继续留在账本中，直至最后一个 {@code IndexLease.close()}
 *       把 {@code pin -> 0} 才释放且绝不重复扣减；</li>
 *   <li>逐出冷态后 {@code include_cold=false} 跳过冷重建，{@code include_cold=true} 正常召回；</li>
 *   <li>高并发写/删/查/统计/逐出混合压测零死锁（严格 4 级单向锁序）。</li>
 * </ul>
 */
class IndexBudgetAndSegmentLifecycleTest {

    @Test
    void budgetManagerConservesCategoriesAndRollsBackUncommittedReservations() {
        TokenRegistry tokens = TokenRegistry.fromJson("{\"tA\":\"tok-a\",\"tB\":\"tok-b\"}");
        IndexBudgetManager mgr = new IndexBudgetManager(10_000L, true, tokens);

        assertThat(mgr.tenantQuotaBytes("tA")).isEqualTo(5_000L);
        assertThat(mgr.tenantQuotaBytes("tB")).isEqualTo(5_000L);

        // 分配前预留 + 异常退出自动回滚
        try (IndexBudgetManager.Reservation res = mgr.tryReserve("tA", IndexBudgetManager.BudgetCategory.BUILD, 4_000L)) {
            assertThat(res).isNotNull();
            assertThat(mgr.totalAccountedBytes()).isEqualTo(4_000L);
            assertThat(mgr.categoryBytes(IndexBudgetManager.BudgetCategory.BUILD)).isEqualTo(4_000L);
            assertThat(mgr.activeReservations()).isEqualTo(1);
            // tA 再预留 1,500 超 5,000 租户硬配额 -> null
            assertThat(mgr.tryReserve("tA", IndexBudgetManager.BudgetCategory.BUILD, 1_500L)).isNull();
            // tB 拥有独立 5,000 配额，不受 tA 影响
            try (IndexBudgetManager.Reservation bRes = mgr.tryReserve("tB", IndexBudgetManager.BudgetCategory.LOADING, 4_500L)) {
                assertThat(bRes).isNotNull();
                assertThat(mgr.totalAccountedBytes()).isEqualTo(8_500L);
            }
        }
        assertThat(mgr.totalAccountedBytes()).isZero();
        assertThat(mgr.activeReservations()).isZero();
        assertThat(mgr.peakAccountedBytes()).isEqualTo(8_500L);

        // 预留提交为多分类常驻字节并校验分类守恒
        IndexBudgetManager.Reservation r = mgr.tryReserve("tA", IndexBudgetManager.BudgetCategory.BUILD, 1_000L);
        IndexBudgetManager.BytesBreakdown actual = new IndexBudgetManager.BytesBreakdown(0L, 200L, 2_000L, 128L, 64L);
        assertThat(mgr.tryCommitReservation(r, actual)).isTrue();
        r.close(); // 提交后 close 幂等无副作用
        assertThat(mgr.activeReservations()).isZero();
        assertThat(mgr.totalAccountedBytes()).isEqualTo(2_392L);
        assertThat(sumCategories(mgr.snapshotForTenant("tA"))).isEqualTo(mgr.totalAccountedBytes());

        mgr.releaseBreakdown("tA", actual);
        assertThat(mgr.totalAccountedBytes()).isZero();
        assertThat(sumCategories(mgr.snapshotForTenant("tA"))).isZero();
    }

    @Test
    void tenantHardQuotaPreventsTenantAFromEvictingTenantBAndColdEvictionRespectsIncludeCold(@TempDir Path dir)
            throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"tA\":\"tok-a\",\"tB\":\"tok-b\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);

        // 全局 16KB -> tA 8KB、tB 8KB（每个 16 条 16 维 ns ~4KB，每租户最多常驻 2 个）
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16_500L, 10_000, 1_000, 2, 16, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens)) {
            float[] v = new float[16];
            v[0] = 1f;
            MemoryScope b1 = MemoryScope.namespace("tB", "b1");
            MemoryScope a1 = MemoryScope.namespace("tA", "a1");
            MemoryScope a2 = MemoryScope.namespace("tA", "a2");
            MemoryScope a3 = MemoryScope.namespace("tA", "a3");

            for (int i = 0; i < 16; i++) {
                store.put(new PutMemory(b1, "b-" + i, MemoryKind.SEMANTIC, "tb-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                store.put(new PutMemory(a1, "a1-" + i, MemoryKind.SEMANTIC, "ta1-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                store.put(new PutMemory(a2, "a2-" + i, MemoryKind.SEMANTIC, "ta2-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                store.put(new PutMemory(a3, "a3-" + i, MemoryKind.SEMANTIC, "ta3-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            }

            // 先加载 tB/b1，再让 tA 连续加载 a1, a2, a3 触发 tA 内部配额逐出
            assertThat(store.search(q(b1, v, true)).hits()).hasSize(5);
            assertThat(store.search(q(a1, v, true)).hits()).hasSize(5);
            assertThat(store.search(q(a2, v, true)).hits()).hasSize(5);
            assertThat(store.search(q(a3, v, true)).hits()).hasSize(5);

            // 租户硬配额护栏：tB/b1 必须完好常驻，被逐出的只能是 tA 内部最老的 a1
            String b1Hash = NamespaceKeys.namespaceHash("tB", "b1");
            String a1Hash = NamespaceKeys.namespaceHash("tA", "a1");
            assertThat(store.catalog().getLoadedIndexIfClean(b1Hash)).isNotNull();
            assertThat(store.catalog().getLoadedIndexIfClean(a1Hash)).isNull();
            assertThat(store.catalog().isColdEvicted(a1Hash)).isTrue();
            assertThat(store.catalog().budgetManager().tenantAccountedBytes("tA"))
                    .isLessThanOrEqualTo(store.catalog().budgetManager().tenantQuotaBytes("tA"));

            // include_cold=false 跳过已逐出冷态 a1，不触发冷重建；include_cold=true 正常重载召回
            SearchResult skipped = store.search(q(a1, v, false));
            assertThat(skipped.hits()).isEmpty();
            assertThat(skipped.notice()).contains("include_cold=false");
            assertThat(store.catalog().isColdEvicted(a1Hash)).isTrue();

            SearchResult reloaded = store.search(q(a1, v, true));
            assertThat(reloaded.hits()).hasSize(5);
            assertThat(store.catalog().isColdEvicted(a1Hash)).isFalse();
        }
    }

    @Test
    void guardrail1EvictingPinnedKeepsBytesAccountedUntilFinalLeaseClose(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-pin\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000, 2, 16, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens)) {
            MemoryScope ns = MemoryScope.namespace("t0", "a-pin");
            float[] v = new float[]{1f, 0f, 0f, 0f};
            store.put(new PutMemory(ns, "p1", MemoryKind.SEMANTIC, "pinned", v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            assertThat(store.search(q(ns, v, true)).hits()).hasSize(1);

            String nsHash = NamespaceKeys.namespaceHash("t0", "a-pin");
            IndexBudgetManager budget = store.catalog().budgetManager();
            long accountedBefore = budget.totalAccountedBytes();
            assertThat(accountedBefore).isPositive();

            // 并发持 2 个 Pin 租约期间触发逐出：进入 EVICTING_PINNED，字节必须 100% 留在账本里
            NamespaceIndexBundle.IndexLease lease1 = store.catalog().acquireLoadedLeaseIfClean(nsHash);
            NamespaceIndexBundle.IndexLease lease2 = store.catalog().acquireLoadedLeaseIfClean(nsHash);
            assertThat(lease1).isNotNull();
            assertThat(lease2).isNotNull();

            assertThat(store.catalog().evictNamespaceIfLoaded(nsHash)).isTrue();
            assertThat(budget.pinnedDeferralsTotal()).isEqualTo(1L);
            assertThat(budget.totalAccountedBytes())
                    .as("护栏 1：EVICTING_PINNED 期间字节绝不得提前释放")
                    .isEqualTo(accountedBefore);

            // 关闭第一个 lease，pin=1 仍未归零 -> 字节继续保留
            lease1.close();
            assertThat(budget.totalAccountedBytes()).isEqualTo(accountedBefore);

            // 关闭最后一个 lease，pin -> 0 -> 精确释放一次，重复 close 幂等不负扣
            lease2.close();
            lease2.close();
            assertThat(budget.totalAccountedBytes()).isZero();
            assertThat(sumCategories(budget.snapshotForTenant("t0"))).isZero();
        }
    }

    @Test
    void concurrentReadWriteEvictStatsObeysLockOrderWithoutDeadlock(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-conc\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                12_000L, 10_000, 1_000, 4, 32, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens)) {
            store.reconcileSync();
            ExecutorService pool = Executors.newFixedThreadPool(6);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(6);
            AtomicReference<Throwable> err = new AtomicReference<>();
            float[] v = new float[]{1f, 0f, 0f, 0f};

            for (int t = 0; t < 6; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 60; i++) {
                            MemoryScope ns = MemoryScope.namespace("t0", "a-" + (i % 4));
                            if (tid % 3 == 0) {
                                store.put(new PutMemory(ns, "k-" + tid + "-" + i, MemoryKind.SEMANTIC,
                                        "body-" + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                            } else if (tid % 3 == 1) {
                                store.search(q(ns, v, true));
                            } else {
                                store.statsForNamespace(ns);
                                store.statsForTenant("t0");
                            }
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(15, TimeUnit.SECONDS)).as("并发压测必须在 15s 内无死锁完成").isTrue();
            pool.shutdownNow();
            assertThat(err.get()).isNull();
            assertThat(store.catalog().budgetManager().totalAccountedBytes())
                    .isLessThanOrEqualTo(cfg.indexBudgetBytes());
            assertThat(store.catalog().budgetManager().activeReservations()).isZero();
        }
    }

    private static long sumCategories(IndexBudgetManager.Snapshot snap) {
        long sum = 0L;
        for (long v : snap.byCategory().values()) {
            sum += v;
        }
        return sum;
    }

    private static MemoryQuery q(MemoryScope scope, float[] emb, boolean includeCold) {
        return new MemoryQuery(scope, emb, 5, null, Map.of(), Set.of(), null, null,
                includeCold, ScoringWeights.PURE_COSINE);
    }
}
