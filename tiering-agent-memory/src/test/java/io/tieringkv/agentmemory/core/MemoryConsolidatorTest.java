package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.ConsolidateResult;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.ScoringWeights;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.index.IndexMode;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S5 确定性 {@code consolidate} 门禁测试（D3）：
 * <ul>
 *   <li>{@code dry_run=true} 绝对零 KV 写、零删除、零代际推进；</li>
 *   <li>同 {@code (tenant, agent, session, kind, canonicalText)} 合并（保留大小写、折叠空白）；</li>
 *   <li>winner 确定性全序 {@code version desc -> updatedAt desc -> id asc}；</li>
 *   <li>合并规则：{@code importance=max}、{@code createdAt=min}、{@code ttl=永久优先否则取最长}、tags 排序去重；</li>
 *   <li>二次 apply 严格幂等（0 变更），且 {@code namespaceGeneration} 递增联动 K3 段失效，检索零残留 loser。</li>
 * </ul>
 */
class MemoryConsolidatorTest {

    @Test
    void dryRunIsZeroWriteAndApplyIsDeterministicIdempotentAndInvalidatesSegments(@TempDir Path dir)
            throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-cons\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000, 2, 16, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true)
                .withMvp2Options(IndexMode.HNSW_SQ8_RERANK, 2, 64, true, true, Set.of());
        AtomicLong clock = new AtomicLong(1_000L);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens, clock::get, false)) {
            MemoryScope ns = MemoryScope.namespace("t0", "a0");
            MemoryScope s1 = new MemoryScope("t0", "a0", "sess-1");
            float[] vec = new float[]{1f, 0f, 0f, 0f};

            // 组 1（同 session=null, kind=SEMANTIC, 规范文本相同）：
            // rec-b 较早创建但含永久 TTL + 高 importance；rec-a 更新后 version 最高应为 winner
            clock.set(1_000L);
            store.put(new PutMemory(ns, "rec-b", MemoryKind.SEMANTIC, "  user   likes Java 25 ",
                    vec, Map.of("tags", "zeta,beta", "src", "chat"), 0.92, MemoryRecord.NO_EXPIRY, null));
            clock.set(2_000L);
            store.put(new PutMemory(ns, "rec-a", MemoryKind.SEMANTIC, "user likes Java 25",
                    null, Map.of("tags", "alpha,beta"), 0.40, 30_000L, null));
            clock.set(3_000L);
            // 再次更新 rec-a 使其 version 最高 -> 必为 winner，且应从 rec-b 补齐向量与永久 TTL
            store.put(new PutMemory(ns, "rec-a", MemoryKind.SEMANTIC, "user likes Java 25",
                    null, Map.of("tags", "alpha"), 0.45, 30_000L, null));

            // 非重复对照组：不同大小写、不同 kind、不同 session 绝不合并
            store.put(new PutMemory(ns, "rec-case", MemoryKind.SEMANTIC, "User Likes Java 25",
                    vec, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            store.put(new PutMemory(ns, "rec-kind", MemoryKind.PROFILE, "user likes Java 25",
                    vec, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            store.put(new PutMemory(s1, "rec-sess", MemoryKind.SEMANTIC, "user likes Java 25",
                    vec, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));

            // 先执行一次搜索加载 K3 段
            SearchResult before = store.search(new MemoryQuery(
                    ns, vec, 10, null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(before.hits()).extracting(h -> h.id()).contains("rec-b");

            // 1. dry_run=true：零写入、零删除、不推进 namespaceGeneration
            ConsolidateResult dry = store.consolidate(new ConsolidateRequest(ns, null, true, 256));
            assertThat(dry.dryRun()).isTrue();
            assertThat(dry.scannedRecords()).isEqualTo(5);
            assertThat(dry.duplicateGroups()).isEqualTo(1);
            assertThat(dry.mergedRecords()).isEqualTo(1);
            assertThat(dry.deletedRecords()).isZero();
            assertThat(dry.groups()).hasSize(1);
            assertThat(dry.groups().get(0).winnerId()).isEqualTo("rec-a");
            assertThat(dry.groups().get(0).loserIds()).containsExactly("rec-b");
            assertThat(store.get(new MemoryKey(ns, "rec-b"), false)).isPresent();
            long genBefore = dry.namespaceGeneration();

            // 2. apply（dry_run=false）：先写 winner、再按 version 条件删 loser、递增代际并失效旧段
            clock.set(5_000L);
            ConsolidateResult applied = store.consolidate(new ConsolidateRequest(ns, null, false, 256));
            assertThat(applied.dryRun()).isFalse();
            assertThat(applied.duplicateGroups()).isEqualTo(1);
            assertThat(applied.mergedRecords()).isEqualTo(1);
            assertThat(applied.deletedRecords()).isEqualTo(1);
            assertThat(applied.namespaceGeneration()).isGreaterThan(genBefore);

            // 验证 winner 合并字段
            MemoryRecord winner = store.get(new MemoryKey(ns, "rec-a"), true).orElseThrow();
            assertThat(winner.importance()).isEqualTo(0.92);
            assertThat(winner.createdAtMillis()).isEqualTo(1_000L);
            assertThat(winner.expiresAtMillis()).isEqualTo(MemoryRecord.NO_EXPIRY);
            assertThat(winner.metadata().get("tags")).isEqualTo("alpha,beta,zeta");
            assertThat(winner.metadata().get("src")).isEqualTo("chat");
            assertThat(winner.hasEmbedding()).isTrue();

            // loser 已删，对照组全部完好
            assertThat(store.get(new MemoryKey(ns, "rec-b"), false)).isEmpty();
            assertThat(store.get(new MemoryKey(ns, "rec-case"), false)).isPresent();
            assertThat(store.get(new MemoryKey(ns, "rec-kind"), false)).isPresent();
            assertThat(store.get(new MemoryKey(s1, "rec-sess"), false)).isPresent();

            // 检索应立即命中合并后的 rec-a 且绝不返回已删 rec-b（K3 段已联动失效重建）
            SearchResult after = store.search(new MemoryQuery(
                    ns, vec, 10, null, Map.of(), Set.of(), null, null, true, ScoringWeights.PURE_COSINE));
            assertThat(after.hits()).extracting(h -> h.id()).contains("rec-a").doesNotContain("rec-b");

            // 3. 严格可重入幂等：立即再跑一次零变更
            ConsolidateResult second = store.consolidate(new ConsolidateRequest(ns, null, false, 256));
            assertThat(second.duplicateGroups()).isZero();
            assertThat(second.mergedRecords()).isZero();
            assertThat(second.deletedRecords()).isZero();
        }
    }
}
