package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.index.IndexMode;
import io.tieringkv.agentmemory.runtime.AgentMemoryExtension;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.extension.ServerExtensionContext;
import io.tieringkv.monitor.MetricsRegistry;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * E2 + E3 + E4 契约门禁测试：
 * <ul>
 *   <li>{@code /v1/healthz} 与 {@code /v1/memory/stats} additive 能力广告与全量预算/逐出/分段/consolidate 真实指标；</li>
 *   <li>E4（{@code slot_evolution}、{@code explain}、{@code max_context_bytes}）已开启并校验严格参数边界，
 *       保留占位名 {@code max_context_tokens} 继续维持 {@code 422 validation_error} Fail-Closed 拒收；</li>
 *   <li>{@link AgentMemoryExtension#prometheusMetrics()} 保留全部旧 10 项指标并暴露新增 MVP-2 指标。</li>
 * </ul>
 */
class CapabilityAndStatsContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void healthzAndStatsExposeAdditiveCapabilitiesAndUnimplementedV741FieldsStay422(@TempDir Path dir)
            throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-cap\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000, 2, 16, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();

            // 1. /v1/healthz additive 能力广告
            HttpResponse<String> hz = send("GET", base + "/v1/healthz", null, null);
            assertThat(hz.statusCode()).isEqualTo(200);
            JsonNode hzJson = MAPPER.readTree(hz.body());
            assertThat(hzJson.path("status").asText()).isEqualTo("ok");
            assertThat(hzJson.path("service").asText()).isEqualTo(HttpMemoryServer.SERVICE_NAME);
            assertThat(hzJson.path("api_version").asText()).isEqualTo(JsonApiCodec.API_VERSION);
            JsonNode features = hzJson.path("features");
            assertThat(features.path("hnsw_sq8").asBoolean()).isTrue();
            assertThat(features.path("segmented_budget").asBoolean()).isTrue();
            assertThat(features.path("consolidate").asBoolean()).isTrue();
            assertThat(features.path("mcp_http").asBoolean()).isTrue();
            assertThat(features.path("ext_tlv_roundtrip").asBoolean()).isTrue();
            assertThat(features.path("slot_evolution").asBoolean()).isTrue();
            assertThat(features.path("explain").asBoolean()).isTrue();
            assertThat(features.path("max_context_bytes").asBoolean()).isTrue();

            // 2. /v1/memory/stats 保留全部旧 5 字段 + E3 additive 细粒度指标
            assertThat(send("POST", base + "/v1/memory/records", "tok-cap",
                    "{\"id\":\"r1\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"hello\",\"embedding\":[1.0,0.0]}")
                    .statusCode()).isEqualTo(201);
            assertThat(send("POST", base + "/v1/memory/search", "tok-cap",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5}")
                    .statusCode()).isEqualTo(200);

            HttpResponse<String> st = send("GET", base + "/v1/memory/stats", "tok-cap", null);
            assertThat(st.statusCode()).isEqualTo(200);
            JsonNode stJson = MAPPER.readTree(st.body());
            assertThat(stJson.path("records").asLong()).isEqualTo(1L);
            assertThat(stJson.path("index_resident_bytes").asLong()).isPositive();
            assertThat(stJson.path("index_budget_bytes").asLong()).isEqualTo(16L << 20);
            assertThat(stJson.path("namespaces").asInt()).isEqualTo(1);
            assertThat(stJson.path("degraded").asBoolean()).isFalse();
            assertThat(stJson.path("schema_version").asInt()).isEqualTo(JsonApiCodec.STATS_SCHEMA_VERSION);
            assertThat(stJson.path("index_mode").asText()).isEqualTo(IndexMode.EXACT.configValue());
            assertThat(stJson.path("index_scan_state").asText()).isEqualTo("completed");
            assertThat(stJson.path("budget").path("by_category").has("hot")).isTrue();
            assertThat(stJson.path("budget").path("by_category").has("segment")).isTrue();
            assertThat(stJson.path("budget").path("by_category").has("build")).isTrue();
            assertThat(stJson.path("budget").path("by_category").has("loading")).isTrue();
            assertThat(stJson.path("eviction").has("budget_rejections_total")).isTrue();
            assertThat(stJson.path("eviction").has("pinned_deferrals_total")).isTrue();
            assertThat(stJson.path("segments").has("cold_evicted_namespaces")).isTrue();
            assertThat(stJson.path("consolidate").path("supported").asBoolean()).isTrue();
            assertThat(stJson.path("features").path("slot_evolution").asBoolean()).isTrue();
            assertThat(stJson.path("features").path("explain").asBoolean()).isTrue();
            assertThat(stJson.path("features").path("max_context_bytes").asBoolean()).isTrue();

            // 3. E4 契约校验：合法 E4 参数放行，非法类型/组合与保留名 max_context_tokens 严守 422 Fail-Closed
            assertThat(send("POST", base + "/v1/memory/records", "tok-cap",
                    "{\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"x\",\"slot_key\":\"k1\"}").statusCode())
                    .isEqualTo(201);
            assertThat(send("POST", base + "/v1/memory/records", "tok-cap",
                    "{\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"x\",\"supersedes_id\":\"r1\"}").statusCode())
                    .isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/records", "tok-cap",
                    "{\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"x\",\"slot_key\":\"bad key!\"}").statusCode())
                    .isEqualTo(422);
            HttpResponse<String> expOk = send("POST", base + "/v1/memory/search", "tok-cap",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"explain\":true,\"max_context_bytes\":4096}");
            assertThat(expOk.statusCode()).isEqualTo(200);
            JsonNode expJson = MAPPER.readTree(expOk.body());
            assertThat(expJson.path("items").get(0).path("explain").path("source").asText()).isEqualTo("exact_index");
            assertThat(expJson.has("context_bytes")).isTrue();
            assertThat(expJson.path("context_truncated").asBoolean()).isFalse();

            // 保留名 max_context_tokens 严禁接受，必须继续 422 拒收；max_context_bytes <= 0 同样 422
            assertThat(send("POST", base + "/v1/memory/search", "tok-cap",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"max_context_tokens\":512}").statusCode())
                    .isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/search", "tok-cap",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"max_context_bytes\":0}").statusCode())
                    .isEqualTo(422);

            // 4. K3 include_cold=false HTTP notice 透传回归：冷逐出后 HTTP 必须返回明确 notice
            assertThat(store.catalog().evictNamespaceIfLoaded(
                    io.tieringkv.agentmemory.codec.NamespaceKeys.namespaceHash("t0", "a0"))).isTrue();
            HttpResponse<String> coldSkip = send("POST", base + "/v1/memory/search", "tok-cap",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5,\"include_cold\":false}");
            assertThat(coldSkip.statusCode()).isEqualTo(200);
            JsonNode coldSkipJson = MAPPER.readTree(coldSkip.body());
            assertThat(coldSkipJson.path("items").size()).isZero();
            assertThat(coldSkipJson.path("degraded").asBoolean()).isFalse();
            assertThat(coldSkipJson.path("notice").asText()).isEqualTo("cold segments skipped (include_cold=false)");
        }
    }

    @Test
    void prometheusMetricsExposeLegacyAndMvp2SeriesAndConfigResolvesMvp2Keys(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-prom\"}", StandardCharsets.UTF_8);

        Map<String, String> cli = Map.of(
                "agent-memory.enabled", "true",
                "agent-memory.tokens-file", tokFile.toString(),
                "agent-memory.allow-insecure-resp", "true",
                "agent-memory.index-mode", "hnsw_sq8_rerank",
                "agent-memory.enforce-tenant-quota", "true",
                "agent-memory.segment-max-records", "512",
                "agent-memory.mcp-enabled", "true",
                "agent-memory.mcp-allowed-origins", "https://a.local,https://b.local"
        );
        AgentMemoryConfig resolved = AgentMemoryConfig.resolve(cli, null, k -> null, k -> null);
        resolved.validateWhenEnabled();
        assertThat(resolved.indexMode()).isEqualTo(IndexMode.HNSW_SQ8_RERANK);
        assertThat(resolved.segmentMaxRecords()).isEqualTo(512);
        assertThat(resolved.mcpAllowedOrigins()).containsExactlyInAnyOrder("https://a.local", "https://b.local");

        try (MemTable mem = MemTable.create();
             AgentMemoryExtension ext = new AgentMemoryExtension()) {
            ServerExtensionContext ctx = new ServerExtensionContext(
                    cli, null, TieringConfig.defaults(), mem, new MetricsRegistry(), k -> null, k -> null);
            assertThat(ext.initialize(ctx)).isTrue();
            ext.onStarted(ctx);
            String prom = ext.prometheusMetrics();
            assertThat(prom)
                    .contains("tieringkv_agent_memory_enabled")
                    .contains("tieringkv_agent_memory_index_resident_bytes")
                    .contains("tieringkv_agent_memory_index_peak_bytes")
                    .contains("tieringkv_agent_memory_budget_rejections_total")
                    .contains("tieringkv_agent_memory_pinned_eviction_deferrals_total")
                    .contains("tieringkv_agent_memory_resident_segments")
                    .contains("tieringkv_agent_memory_cold_evicted_namespaces")
                    .contains("tieringkv_agent_memory_consolidate_runs_total");
        }
    }

    private static HttpResponse<String> send(String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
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
