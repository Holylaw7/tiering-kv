package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.ConsolidateResult;
import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.ScoringWeights;
import io.tieringkv.agentmemory.api.SearchHit;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.index.HybridScorer;
import io.tieringkv.agentmemory.index.IndexBudgetManager;
import io.tieringkv.agentmemory.index.IndexMode;
import io.tieringkv.agentmemory.mcp.McpProtocol;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * v7.4.1 PR-1（E4 契约补全）全链路验收门禁：
 * <ul>
 *   <li>不可变 Slot 头链：自动建链、显式 {@code supersedes_id} 409 冲突、幂等指纹隔离、删/过期不复活、
 *       重启 {@code decodeHeaderOnly} 完整恢复、{@code IndexBudgetManager} 槽位元数据硬预算与空 ns 归还、
 *       {@code consolidate} 按 {@code slot_key} 隔离且跳过 superseded 记录；</li>
 *   <li>{@code explain=true}：纯余弦/混合权重/HNSW/段回退/流式扫描全路径数学恒等与零租户/令牌泄露；</li>
 *   <li>{@code max_context_bytes}：UTF-8 多字节码点/代理对安全截断、REST &amp; MCP 双份封装严格 {@code <= 32 KiB} 零 500；</li>
 *   <li>MCP {@code tools/list} 同步新增 schema 参数且零 {@code tenant_id}。</li>
 * </ul>
 */
class SlotEvolutionExplainAndContextBudgetTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void slotEvolutionFullLifecycleRestartRecoveryBudgetAndConsolidateIsolation(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-slot\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000, 2, 16, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true)
                .withMvp2Options(IndexMode.HNSW_SQ8_RERANK, 2, 64, true, true, Set.of());
        AtomicLong clock = new AtomicLong(10_000L);
        MemoryScope ns = MemoryScope.namespace("t0", "a0");
        String nsHash = NamespaceKeys.namespaceHash("t0", "a0");
        float[] vec = new float[]{1f, 0f, 0f, 0f};

        try (MemTable mem = MemTable.create()) {
            String v1Id;
            String v2Id;
            String v3Id;
            try (DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens, clock::get, false)) {
                // 1. 首次写入槽位 user.theme
                MemoryRecord v1 = store.put(new PutMemory(
                        ns, null, MemoryKind.PROFILE, "theme: light", vec,
                        Map.of("tags", "pref"), 0.5, MemoryRecord.NO_EXPIRY, "idem-slot-1",
                        "user.theme", null));
                v1Id = v1.id();
                assertThat(v1.slotKey()).isEqualTo("user.theme");
                assertThat(v1.supersedesId()).isNull();
                assertThat(v1.isSuperseded()).isFalse();

                // 同幂等键同载荷重放返回同记录；改 slot_key 则 409 冲突
                MemoryRecord replay = store.put(new PutMemory(
                        ns, null, MemoryKind.PROFILE, "theme: light", vec,
                        Map.of("tags", "pref"), 0.5, MemoryRecord.NO_EXPIRY, "idem-slot-1",
                        "user.theme", null));
                assertThat(replay.id()).isEqualTo(v1Id);
                assertThatThrownBy(() -> store.put(new PutMemory(
                        ns, null, MemoryKind.PROFILE, "theme: light", vec,
                        Map.of("tags", "pref"), 0.5, MemoryRecord.NO_EXPIRY, "idem-slot-1",
                        "user.theme.other", null)))
                        .isInstanceOf(MemoryException.class)
                        .extracting(e -> ((MemoryException) e).httpStatus())
                        .isEqualTo(409);

                // 2. 自动链更新 v2（未传 supersedes_id -> 自动链接 v1）
                clock.addAndGet(1_000L);
                MemoryRecord v2 = store.put(new PutMemory(
                        ns, null, MemoryKind.PROFILE, "theme: dark", vec,
                        Map.of("tags", "pref"), 0.7, MemoryRecord.NO_EXPIRY, null,
                        "user.theme", null));
                v2Id = v2.id();
                assertThat(v2Id).isNotEqualTo(v1Id);
                assertThat(v2.slotKey()).isEqualTo("user.theme");
                assertThat(v2.supersedesId()).isEqualTo(v1Id);

                // v1 已被落盘标记 0x0103 superseded_by_id=v2Id，且禁止原地篡改
                MemoryRecord v1After = store.get(new MemoryKey(ns, v1Id), false).orElseThrow();
                assertThat(v1After.isSuperseded()).isTrue();
                assertThat(v1After.supersededById()).isEqualTo(v2Id);
                assertThatThrownBy(() -> store.put(new PutMemory(
                        ns, v1Id, MemoryKind.PROFILE, "tamper", vec, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null)))
                        .isInstanceOf(MemoryException.class)
                        .extracting(e -> ((MemoryException) e).httpStatus())
                        .isEqualTo(409);

                // 3. 显式 supersedes_id 乐观并发校验：陈旧 v1 -> 409；正确 v2 -> 201 v3；覆盖已有 ID -> 409
                assertThatThrownBy(() -> store.put(new PutMemory(
                        ns, null, MemoryKind.PROFILE, "stale", vec, Map.of(), 0.8, MemoryRecord.NO_EXPIRY, null,
                        "user.theme", v1Id)))
                        .isInstanceOf(MemoryException.class)
                        .extracting(e -> ((MemoryException) e).httpStatus())
                        .isEqualTo(409);
                assertThatThrownBy(() -> store.put(new PutMemory(
                        ns, v2Id, MemoryKind.PROFILE, "in-place", vec, Map.of(), 0.8, MemoryRecord.NO_EXPIRY, null,
                        "user.theme", null)))
                        .isInstanceOf(MemoryException.class)
                        .extracting(e -> ((MemoryException) e).httpStatus())
                        .isEqualTo(409);

                clock.addAndGet(1_000L);
                MemoryRecord v3 = store.put(new PutMemory(
                        ns, "theme-head-3", MemoryKind.PROFILE, "theme: high-contrast", vec,
                        Map.of("tags", "pref", "src", "ui"), 0.9, MemoryRecord.NO_EXPIRY, null,
                        "user.theme", v2Id));
                v3Id = v3.id();
                assertThat(v3Id).isEqualTo("theme-head-3");
                assertThat(v3.supersedesId()).isEqualTo(v2Id);

                // 另写入其它槽位与无槽位同文本记录，验证 consolidate 按 slot_key 隔离且绝不碰 superseded 历史记录
                store.put(new PutMemory(
                        ns, "other-slot-rec", MemoryKind.PROFILE, "theme: high-contrast", vec,
                        Map.of("tags", "pref"), 0.6, MemoryRecord.NO_EXPIRY, null,
                        "user.other", null));
                store.put(new PutMemory(
                        ns, "unslotted-1", MemoryKind.PROFILE, "theme: high-contrast", vec,
                        Map.of("tags", "pref"), 0.4, MemoryRecord.NO_EXPIRY, null));
                store.put(new PutMemory(
                        ns, "unslotted-2", MemoryKind.PROFILE, "  theme:  high-contrast ", vec,
                        Map.of("tags", "pref"), 0.8, MemoryRecord.NO_EXPIRY, null));

                // 4. 默认检索（include_superseded=false）仅返活跃头 v3（同时测试 HNSW/段索引 + metadata_equals 流式回退）
                SearchResult activeOnly = store.search(new MemoryQuery(
                        ns, vec, 10, null, Map.of(), Set.of(), null, null, true,
                        ScoringWeights.PURE_COSINE, "user.theme", false, true, null));
                assertThat(activeOnly.hits()).extracting(SearchHit::id).containsExactly(v3Id);
                assertThat(activeOnly.hits().get(0).slotKey()).isEqualTo("user.theme");
                assertThat(activeOnly.hits().get(0).supersedesId()).isEqualTo(v2Id);
                assertThat(activeOnly.hits().get(0).superseded()).isFalse();

                SearchResult streamingActive = store.search(new MemoryQuery(
                        ns, vec, 10, null, Map.of("src", "ui"), Set.of(), null, null, true,
                        ScoringWeights.PURE_COSINE, "user.theme", false, true, null));
                assertThat(streamingActive.hits()).extracting(SearchHit::id).containsExactly(v3Id);
                assertThat(streamingActive.hits().get(0).explain().source()).isEqualTo("streaming_exact");

                // 显式 include_superseded=true 返回完整演化链 [v1, v2, v3]
                SearchResult fullChain = store.search(new MemoryQuery(
                        ns, vec, 10, null, Map.of(), Set.of(), null, null, true,
                        ScoringWeights.PURE_COSINE, "user.theme", true, false, null));
                assertThat(fullChain.hits()).extracting(SearchHit::id).containsExactlyInAnyOrder(v1Id, v2Id, v3Id);
                assertThat(fullChain.hits().stream().filter(SearchHit::superseded).map(SearchHit::id))
                        .containsExactlyInAnyOrder(v1Id, v2Id);

                // 5. consolidate：仅合并无槽位的 unslotted-1/2，绝不跨 slot 合并，绝不删除 v1/v2
                ConsolidateResult cons = store.consolidate(ConsolidateRequest.of(ns, false));
                assertThat(cons.duplicateGroups()).isEqualTo(1);
                assertThat(cons.deletedRecords()).isEqualTo(1);
                assertThat(store.get(new MemoryKey(ns, v1Id), false)).isPresent();
                assertThat(store.get(new MemoryKey(ns, v2Id), false)).isPresent();
                assertThat(store.get(new MemoryKey(ns, v3Id), false)).isPresent();
                assertThat(store.get(new MemoryKey(ns, "other-slot-rec"), false)).isPresent();

                // 6. 槽位元数据严格计入 IndexBudgetManager.MANIFEST
                assertThat(store.catalog().slotMetadataAccountedBytes(nsHash)).isPositive();
                assertThat(store.catalog().budgetManager().categoryBytes(IndexBudgetManager.BudgetCategory.MANIFEST))
                        .isGreaterThanOrEqualTo(store.catalog().slotMetadataAccountedBytes(nsHash));

                // 7. 删除活跃头 v3：绝不复活 v1/v2，且显式 supersedes_id=v3 立即 409
                assertThat(store.delete(new MemoryKey(ns, v3Id))).isTrue();
                SearchResult afterDel = store.search(new MemoryQuery(
                        ns, vec, 10, null, Map.of(), Set.of(), null, null, true,
                        ScoringWeights.PURE_COSINE, "user.theme", false, false, null));
                assertThat(afterDel.hits()).isEmpty();
                assertThatThrownBy(() -> store.put(new PutMemory(
                        ns, null, MemoryKind.PROFILE, "after-del", vec, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null,
                        "user.theme", v3Id)))
                        .isInstanceOf(MemoryException.class)
                        .extracting(e -> ((MemoryException) e).httpStatus())
                        .isEqualTo(409);
            }

            // 8. 模拟进程重启：仅经 decodeHeaderOnly 启动头扫描，校验 v1/v2 仍被判为 superseded 绝不复活，且 other-slot-rec 仍为活跃头
            try (DefaultMemoryStore restarted = new DefaultMemoryStore(mem, cfg, tokens, clock::get, true)) {
                restarted.reconcileSync();
                assertThat(restarted.catalog().currentSlotHead(nsHash, "user.theme", clock.get())).isNull();
                assertThat(restarted.catalog().isSuperseded(nsHash, v1Id)).isTrue();
                assertThat(restarted.catalog().isSuperseded(nsHash, v2Id)).isTrue();
                assertThat(restarted.catalog().currentSlotHead(nsHash, "user.other", clock.get()))
                        .isEqualTo("other-slot-rec");

                SearchResult restartedTheme = restarted.search(new MemoryQuery(
                        ns, vec, 10, null, Map.of(), Set.of(), null, null, true,
                        ScoringWeights.PURE_COSINE, "user.theme", false, false, null));
                assertThat(restartedTheme.hits()).isEmpty();

                SearchResult restartedThemeHistory = restarted.search(new MemoryQuery(
                        ns, vec, 10, null, Map.of(), Set.of(), null, null, true,
                        ScoringWeights.PURE_COSINE, "user.theme", true, false, null));
                assertThat(restartedThemeHistory.hits()).extracting(SearchHit::id)
                        .containsExactlyInAnyOrder(v1Id, v2Id);

                // 9. TTL 到期场景：活跃头过期后绝不复活前序历史记录
                MemoryRecord ttlOld = restarted.put(new PutMemory(
                        ns, "ttl-v1", MemoryKind.WORKING, "old ttl", vec, Map.of(), 0.5, 60_000L, null,
                        "user.ephemeral", null));
                MemoryRecord ttlHead = restarted.put(new PutMemory(
                        ns, "ttl-v2", MemoryKind.WORKING, "head ttl", vec, Map.of(), 0.5, 5_000L, null,
                        "user.ephemeral", ttlOld.id()));
                assertThat(restarted.catalog().currentSlotHead(nsHash, "user.ephemeral", clock.get()))
                        .isEqualTo(ttlHead.id());
                // getAndTouch 续租已 superseded 的 ttl-v1 绝不可让其复活为活跃头
                clock.addAndGet(1_000L);
                restarted.getAndTouch(new MemoryKey(ns, ttlOld.id()), 120_000L, false);
                assertThat(restarted.catalog().currentSlotHead(nsHash, "user.ephemeral", clock.get()))
                        .isEqualTo(ttlHead.id());

                // 推进时钟使 ttl-v2 过期，ttl-v1 仍存活但绝不复活
                clock.addAndGet(10_000L);
                assertThat(restarted.catalog().currentSlotHead(nsHash, "user.ephemeral", clock.get())).isNull();
                SearchResult afterExpiry = restarted.search(new MemoryQuery(
                        ns, vec, 10, null, Map.of(), Set.of(), null, null, true,
                        ScoringWeights.PURE_COSINE, "user.ephemeral", false, false, null));
                assertThat(afterExpiry.hits()).isEmpty();

                // 10. 清空全部剩余记录 -> 空 namespace 释放全部槽位元数据 MANIFEST 预算
                for (String id : List.of(v1Id, v2Id, "other-slot-rec", "unslotted-1", "unslotted-2", "ttl-v1", "ttl-v2")) {
                    restarted.delete(new MemoryKey(ns, id));
                }
                assertThat(restarted.statsForNamespace(ns).records()).isZero();
                assertThat(restarted.catalog().slotMetadataAccountedBytes(nsHash)).isZero();
                assertThat(restarted.catalog().budgetManager().categoryBytes(IndexBudgetManager.BudgetCategory.MANIFEST))
                        .isZero();
                assertThat(restarted.catalog().budgetManager().totalAccountedBytes()).isZero();
            }
        }
    }

    @Test
    void slotMetadataRespectsHardIndexBudgetFailClosed(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-tiny\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        // 极小 64 字节硬预算，连单条 slot 元数据都放不下 -> 写前直接 CAPACITY_EXCEEDED，K1 零脏写、预算零泄漏
        AgentMemoryConfig tinyCfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                64L, 10_000, 1_000, 2, 16, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        MemoryScope ns = MemoryScope.namespace("t0", "a0");
        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, tinyCfg, tokens)) {
            assertThatThrownBy(() -> store.put(new PutMemory(
                    ns, "s1", MemoryKind.PROFILE, "budgeted", null, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null,
                    "very.long.slot.key.name", null)))
                    .isInstanceOf(MemoryException.class)
                    .satisfies(ex -> {
                        MemoryException me = (MemoryException) ex;
                        assertThat(me.code()).isEqualTo(MemoryException.Code.CAPACITY_EXCEEDED);
                        assertThat(me.httpStatus()).isEqualTo(422);
                    });
            assertThat(store.get(new MemoryKey(ns, "s1"), false)).isEmpty();
            assertThat(store.catalog().budgetManager().totalAccountedBytes()).isZero();
            assertThat(store.catalog().budgetManager().activeReservations()).isZero();
        }
    }

    @Test
    void explainMathematicalIdentityAndUtf8SafeMaxContextBytesAcrossRestAndMcp(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-e4\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000, 2, 32, 256 * 1024, 32 * 1024, 2048,
                64, 8, 60_000L, true)
                .withMvp2Options(IndexMode.HNSW_SQ8_RERANK, 2, 64, true, true, Set.of());
        AtomicLong clock = new AtomicLong(1_000_000L);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens, clock::get, false);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();
            String mcpUrl = base + "/mcp";

            // 1. 验证 truncateUtf8Safe 在 ASCII(1B) / Latin(2B) / CJK(3B) / Emoji(4B 代理对) 边界绝不劈裂码点
            String mixedUtf8 = "Aé中🚀B你🔥";
            for (int limit = 0; limit <= mixedUtf8.getBytes(StandardCharsets.UTF_8).length + 2; limit++) {
                String cut = JsonApiCodec.truncateUtf8Safe(mixedUtf8, limit);
                byte[] utf8 = cut.getBytes(StandardCharsets.UTF_8);
                assertThat(utf8.length).isLessThanOrEqualTo(limit);
                String roundtrip = new String(utf8, StandardCharsets.UTF_8);
                assertThat(roundtrip).isEqualTo(cut).doesNotContain("\uFFFD");
                assertThat(mixedUtf8.startsWith(cut)).isTrue();
            }

            // 2. 写入 4 条含中文/Emoji 的记录（超过 hnswExactThreshold=2 以触发 HNSW_SQ8_RERANK 段）
            String[] texts = {
                    "你好世界🚀Alpha记忆", // 4*3 + 4 + 5 + 2*3 = 27 bytes
                    "中文测试🔥Beta片段",  // 4*3 + 4 + 4 + 2*3 = 26 bytes
                    "第三条记忆🧠Gamma",  // 5*3 + 4 + 5 = 24 bytes
                    "第四条记录⚡Delta"   // 5*3 + 3 + 5 = 23 bytes
            };
            float[][] vecs = {
                    {1.0f, 0.0f, 0.0f, 0.0f},
                    {0.95f, 0.31f, 0.0f, 0.0f},
                    {0.85f, 0.52f, 0.0f, 0.0f},
                    {0.70f, 0.71f, 0.0f, 0.0f}
            };
            for (int i = 0; i < texts.length; i++) {
                clock.set(1_000_000L + i * 10_000L);
                String body = MAPPER.writeValueAsString(Map.of(
                        "agent_id", "a0",
                        "kind", "semantic",
                        "slot_key", "slot." + i,
                        "text", texts[i],
                        "embedding", vecs[i],
                        "importance", 0.2 + i * 0.2,
                        "metadata", Map.of("idx", String.valueOf(i))));
                HttpResponse<String> putResp = send("POST", base + "/v1/memory/records", "tok-e4", body);
                assertThat(putResp.statusCode()).isEqualTo(201);
                assertThat(MAPPER.readTree(putResp.body()).path("slot_key").asText()).isEqualTo("slot." + i);
            }

            // 3. 纯余弦 HNSW_SQ8_RERANK + explain=true
            clock.set(1_100_000L);
            HttpResponse<String> pureResp = send("POST", base + "/v1/memory/search", "tok-e4",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0,0.0,0.0],\"top_k\":4,\"explain\":true}");
            assertThat(pureResp.statusCode()).isEqualTo(200);
            JsonNode pureJson = MAPPER.readTree(pureResp.body());
            assertThat(pureJson.has("context_bytes")).isFalse();
            JsonNode pureHit0 = pureJson.path("items").get(0);
            JsonNode pureExp0 = pureHit0.path("explain");
            assertThat(pureExp0.path("source").asText()).isEqualTo("hnsw_sq8_rerank");
            assertThat(pureExp0.path("importance_term").asDouble()).isEqualTo(0.0);
            assertThat(pureExp0.path("recency_term").asDouble()).isEqualTo(0.0);
            assertThat(pureExp0.path("total_score").asDouble())
                    .isCloseTo(pureHit0.path("score").asDouble(), within(1e-12));

            // 4. 混合权重（触发 segment_exact_fallback）+ explain=true 数学恒等校验
            HttpResponse<String> hybridResp = send("POST", base + "/v1/memory/search", "tok-e4",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0,0.0,0.0],\"top_k\":4,\"explain\":true,"
                            + "\"scoring\":{\"sim_weight\":0.6,\"importance_weight\":0.25,\"recency_weight\":0.15,\"half_life_ms\":60000}}");
            assertThat(hybridResp.statusCode()).isEqualTo(200);
            JsonNode hybridJson = MAPPER.readTree(hybridResp.body());
            assertThat(hybridJson.path("items")).hasSize(4);
            ScoringWeights w = new ScoringWeights(0.6, 0.25, 0.15, 60_000L);
            for (JsonNode item : hybridJson.path("items")) {
                JsonNode exp = item.path("explain");
                assertThat(exp.path("source").asText()).isEqualTo("segment_exact_fallback");
                double simTerm = exp.path("similarity_term").asDouble();
                double impTerm = exp.path("importance_term").asDouble();
                double recTerm = exp.path("recency_term").asDouble();
                double total = exp.path("total_score").asDouble();
                assertThat(simTerm + impTerm + recTerm).isCloseTo(total, within(1e-12));
                assertThat(total).isCloseTo(item.path("score").asDouble(), within(1e-12));
                assertThat(exp.path("similarity").asDouble()).isCloseTo(item.path("similarity").asDouble(), within(1e-12));
                HybridScorer.ScoreBreakdown expected = HybridScorer.scoreBreakdown(
                        item.path("similarity").asDouble(),
                        item.path("importance").asDouble(),
                        java.time.Instant.parse(item.path("updated_at").asText()).toEpochMilli(),
                        1_100_000L, w);
                assertThat(total).isCloseTo(expected.totalScore(), within(1e-12));
            }

            // 5. REST max_context_bytes=35（恰好完整容纳第 1 条 27B + 第 2 条前 8B 的 2 个完整中文字符 6B）
            HttpResponse<String> boundedRest = send("POST", base + "/v1/memory/search", "tok-e4",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0,0.0,0.0],\"top_k\":4,"
                            + "\"explain\":true,\"max_context_bytes\":35}");
            assertThat(boundedRest.statusCode()).isEqualTo(200);
            JsonNode bJson = MAPPER.readTree(boundedRest.body());
            assertThat(bJson.path("context_truncated").asBoolean()).isTrue();
            assertThat(bJson.path("truncated").asBoolean()).isTrue();
            assertThat(bJson.path("context_bytes").asInt()).isLessThanOrEqualTo(35);
            assertThat(bJson.path("items")).hasSize(2);
            assertThat(bJson.path("items").get(0).path("text").asText()).isEqualTo(texts[0]);
            assertThat(bJson.path("items").get(1).path("text").asText()).isEqualTo("中文");
            assertThat(bJson.path("items").get(1).path("text_truncated").asBoolean()).isTrue();
            assertThat(bJson.path("context_bytes").asInt()).isEqualTo(27 + 6);

            // 6. MCP tools/list 包含新增 E4 schema 属性且零 tenant_id
            HttpResponse<String> toolsList = send("POST", mcpUrl, "tok-e4",
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
            assertThat(toolsList.statusCode()).isEqualTo(200);
            assertThat(toolsList.body().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1024);
            JsonNode tools = MAPPER.readTree(toolsList.body()).path("result").path("tools");
            for (JsonNode t : tools) {
                JsonNode props = t.path("inputSchema").path("properties");
                assertThat(props.has("tenant_id")).isFalse();
                if (McpProtocol.TOOL_PUT.equals(t.path("name").asText())) {
                    assertThat(props.has("slot_key")).isTrue();
                    assertThat(props.has("supersedes_id")).isTrue();
                } else if (McpProtocol.TOOL_SEARCH.equals(t.path("name").asText())) {
                    assertThat(props.has("slot_key")).isTrue();
                    assertThat(props.has("include_superseded")).isTrue();
                    assertThat(props.has("explain")).isTrue();
                    assertThat(props.has("max_context_bytes")).isTrue();
                }
            }

            // 7. MCP memory_put + memory_search 端到端 slot 演化、explain 与 max_context_bytes
            HttpResponse<String> mcpPut = send("POST", mcpUrl, "tok-e4",
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_put\","
                            + "\"arguments\":{\"agent_id\":\"a0\",\"kind\":\"semantic\",\"slot_key\":\"slot.0\","
                            + "\"text\":\"新头节点🚀\",\"embedding\":[1.0,0.0,0.0,0.0]}}}");
            assertThat(mcpPut.statusCode()).isEqualTo(200);
            JsonNode mcpPutRes = MAPPER.readTree(mcpPut.body()).path("result");
            assertThat(mcpPutRes.path("isError").asBoolean()).isFalse();
            assertThat(mcpPutRes.path("structuredContent").path("slot_key").asText()).isEqualTo("slot.0");
            assertThat(mcpPutRes.path("structuredContent").path("supersedes_id").asText()).isNotBlank();

            // 8. MCP 双份封装 <= 32 KiB 极限压测：单条/多条大文本 + explain=true + max_context_bytes=32000 绝不 500
            String hugeCjk = "汉🚀".repeat(1_000); // 2000 chars, ~7000 bytes per record (snippet_max_chars=2048)
            for (int i = 0; i < 10; i++) {
                String pBody = MAPPER.writeValueAsString(Map.of(
                        "agent_id", "big-agent",
                        "kind", "semantic",
                        "slot_key", "big.slot." + i,
                        "text", hugeCjk,
                        "embedding", new float[]{1f, 0f, 0f, 0f}));
                assertThat(send("POST", base + "/v1/memory/records", "tok-e4", pBody).statusCode()).isEqualTo(201);
            }
            HttpResponse<String> mcpHugeSearch = send("POST", mcpUrl, "tok-e4",
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\","
                            + "\"arguments\":{\"agent_id\":\"big-agent\",\"query_embedding\":[1.0,0.0,0.0,0.0],"
                            + "\"top_k\":10,\"explain\":true,\"max_context_bytes\":32000}}}");
            assertThat(mcpHugeSearch.statusCode()).isEqualTo(200);
            byte[] mcpBytes = mcpHugeSearch.body().getBytes(StandardCharsets.UTF_8);
            assertThat(mcpBytes.length).isLessThanOrEqualTo(32 * 1024);
            JsonNode mcpHugeResult = MAPPER.readTree(mcpHugeSearch.body()).path("result");
            assertThat(mcpHugeResult.path("isError").asBoolean()).isFalse();
            JsonNode sc = mcpHugeResult.path("structuredContent");
            assertThat(sc.path("truncated").asBoolean()).isTrue();
            assertThat(sc.path("context_truncated").asBoolean()).isTrue();
            assertThat(sc.path("items").size()).isGreaterThanOrEqualTo(1);
            assertThat(sc.path("items").get(0).path("explain").has("total_score")).isTrue();

            // 同时验证 REST 在 max_context_bytes > maxSearchResponseBytes 时也严格 <= 32 KiB
            HttpResponse<String> restHugeSearch = send("POST", base + "/v1/memory/search", "tok-e4",
                    "{\"agent_id\":\"big-agent\",\"query_embedding\":[1.0,0.0,0.0,0.0],"
                            + "\"top_k\":10,\"explain\":true,\"max_context_bytes\":65536}");
            assertThat(restHugeSearch.statusCode()).isEqualTo(200);
            assertThat(restHugeSearch.body().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1024);
            JsonNode restHugeJson = MAPPER.readTree(restHugeSearch.body());
            assertThat(restHugeJson.path("truncated").asBoolean()).isTrue();
            assertThat(restHugeJson.path("context_truncated").asBoolean()).isTrue();
            int actualTextSum = 0;
            List<String> returnedIds = new ArrayList<>();
            for (JsonNode item : restHugeJson.path("items")) {
                returnedIds.add(item.path("id").asText());
                actualTextSum += item.path("text").asText().getBytes(StandardCharsets.UTF_8).length;
            }
            assertThat(returnedIds).isNotEmpty();
            assertThat(restHugeJson.path("context_bytes").asInt()).isEqualTo(actualTextSum);
        }
    }

    private static HttpResponse<String> send(String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json");
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            b.header("Content-Type", "application/json; charset=utf-8");
            b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
