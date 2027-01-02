package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenPrincipal;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonApiCodecAndHttpEdgeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TokenPrincipal T00 = TokenPrincipal.allAgents("t00");
    private static final TokenPrincipal RESTRICTED = new TokenPrincipal("t00", Set.of("agent-00"), false);

    @Test
    void jsonApiCodecRejectsMalformedAndInvalidInputs() throws Exception {
        // parseJsonObject edge cases
        assertThatThrownBy(() -> JsonApiCodec.parseJsonObject(null))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseJsonObject(new byte[0]))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseJsonObject("   ".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseJsonObject("{bad".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseJsonObject("[1,2]".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(MemoryException.class);

        // Tenant override & >8 unknown fields truncation & long unknown field name
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"tenant_id\":\"t01\",\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class)
                .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(403);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"tenant_id\":123,\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class)
                .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(403);

        String longField = "x".repeat(80);
        String manyUnknown = "{\"u1\":1,\"u2\":2,\"u3\":3,\"u4\":4,\"u5\":5,\"u6\":6,\"u7\":7,\"u8\":8,\"u9\":9,\""
                + longField + "\":10}";
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory((ObjectNode) MAPPER.readTree(manyUnknown), T00))
                .isInstanceOf(MemoryException.class)
                .hasMessageContaining("...");

        // Missing/invalid agent_id, restricted agent, invalid session_id, id, kind, text
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"\",\"kind\":\"semantic\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":1,\"kind\":\"semantic\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"agent-99\",\"kind\":\"semantic\",\"text\":\"x\"}"), RESTRICTED))
                .isInstanceOf(MemoryException.class)
                .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(403);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"agent-00\",\"session_id\":42,\"kind\":\"semantic\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"agent-00\",\"id\":\"bad id!\",\"kind\":\"semantic\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"agent-00\",\"id\":123,\"kind\":\"semantic\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"agent-00\",\"kind\":\"bogus\",\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"agent-00\",\"kind\":1,\"text\":\"x\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":123}"), T00))
                .isInstanceOf(MemoryException.class);

        // Embedding, metadata, importance, ttl validation failures
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"embedding\":[]}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"embedding\":[\"bad\"]}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"embedding\":[1e300]}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"metadata\":\"nope\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"metadata\":{\"k\":1}}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"metadata\":{\"k\":\""
                        + "v".repeat(5000) + "\"}}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"importance\":\"high\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parsePutMemory(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"kind\":\"semantic\",\"text\":\"x\",\"ttl_ms\":1.5}"), T00))
                .isInstanceOf(MemoryException.class);

        // Batch validation failures
        assertThatThrownBy(() -> JsonApiCodec.parseBatchItems(
                (ObjectNode) MAPPER.readTree("{\"records\":[]}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseBatchItems(
                (ObjectNode) MAPPER.readTree("{\"records\":[{}],\"atomic\":true}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseBatchItems(
                (ObjectNode) MAPPER.readTree("{\"records\":[{}],\"atomic\":\"no\"}"), T00))
                .isInstanceOf(MemoryException.class);

        // Search validation failures & full valid scoring/filter parse
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_text\":\"hi\",\"query_embedding\":[1]}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"top_k\":21}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"top_k\":\"5\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"filters\":\"bad\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"session_id\":\"s1\",\"filters\":{\"session_id\":\"s2\"}}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"kinds\":\"semantic\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"required_tags\":\"tag\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"required_tags\":[1]}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"since_ms\":\"now\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"include_cold\":\"yes\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"scoring\":\"bad\"}"), T00))
                .isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"query_embedding\":[1],\"scoring\":{\"sim_weight\":\"bad\"}}"), T00))
                .isInstanceOf(MemoryException.class);

        MemoryQuery rich = JsonApiCodec.parseSearchQuery(
                (ObjectNode) MAPPER.readTree("{\"tenant_id\":\"t00\",\"agent_id\":\"a\",\"session_id\":\"s1\","
                        + "\"filters\":{\"session_id\":\"s1\"},\"query_embedding\":[1.0,0.0],\"top_k\":5,"
                        + "\"kinds\":[\"semantic\",\"profile\"],\"required_tags\":[\"vip\"],\"min_importance\":0.2,"
                        + "\"since_ms\":1000,\"include_cold\":false,\"metadata_equals\":{\"k\":\"v\"},"
                        + "\"scoring\":{\"sim_weight\":0.6,\"importance_weight\":0.2,\"recency_weight\":0.2,\"half_life_ms\":3600000}}"),
                T00);
        assertThat(rich.topK()).isEqualTo(5);
        assertThat(rich.kinds()).containsExactlyInAnyOrder(MemoryKind.SEMANTIC, MemoryKind.PROFILE);
        assertThat(rich.includeCold()).isFalse();
        assertThat(rich.weights().isPureCosine()).isFalse();

        // Append event parsing (missing, string, object, max_events_per_bucket)
        assertThatThrownBy(() -> JsonApiCodec.parseAppendEvent(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\"}"), T00))
                .isInstanceOf(MemoryException.class);
        JsonApiCodec.ParsedEventInput strEvent = JsonApiCodec.parseAppendEvent(
                (ObjectNode) MAPPER.readTree("{\"agent_id\":\"a\",\"event\":\"raw-text\",\"max_events_per_bucket\":10}"), T00);
        assertThat(strEvent.eventJson()).isEqualTo("raw-text");
        assertThat(strEvent.maxEventsPerBucket()).isEqualTo(10);

        // Response serialization: includeEmbedding null vs non-null, bounded search truncation & notices
        MemoryRecord noEmb = new MemoryRecord(
                new MemoryKey(new MemoryScope("t00", "a", null), "r0"),
                MemoryKind.WORKING, "hi", null, 0.0, Map.of("k", "v"), 0.5, 1000L, 1000L, MemoryRecord.NO_EXPIRY, 1L, null);
        ObjectNode getNoEmb = JsonApiCodec.recordGetResponse(noEmb, true);
        assertThat(getNoEmb.get("embedding").isNull()).isTrue();
        assertThat(getNoEmb.get("session_id").isNull()).isTrue();
        assertThat(getNoEmb.get("expires_at").isNull()).isTrue();

        MemoryRecord withEmb = new MemoryRecord(
                new MemoryKey(new MemoryScope("t00", "a", "s1"), "r1"),
                MemoryKind.SEMANTIC, "hi", new float[]{1f, 2f}, Math.sqrt(5.0), Map.of(), 0.5, 1000L, 1000L, 5000L, 1L, null);
        ObjectNode getWithEmb = JsonApiCodec.recordGetResponse(withEmb, true);
        assertThat(getWithEmb.get("embedding")).hasSize(2);
        assertThat(getWithEmb.get("expires_at").isTextual()).isTrue();

        List<SearchHit> bigHits = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            bigHits.add(new SearchHit("r-" + i, 0.9, 0.9, MemoryKind.SEMANTIC,
                    "x".repeat(400), i == 0, Map.of("tag", "t"), 0.5, 1000L, 1000L));
        }
        byte[] bounded = JsonApiCodec.encodeSearchResponseBounded(
                new SearchResult(bigHits, false, true, "fallback"), 1500);
        assertThat(bounded.length).isLessThanOrEqualTo(1500);
        JsonNode boundedJson = MAPPER.readTree(bounded);
        assertThat(boundedJson.get("truncated").asBoolean()).isTrue();
        assertThat(boundedJson.get("degraded").asBoolean()).isTrue();
        assertThat(boundedJson.get("notice").asText()).contains("truncated");

        byte[] degradedOnly = JsonApiCodec.encodeSearchResponseBounded(
                new SearchResult(List.of(), false, true, null), 2048);
        assertThat(MAPPER.readTree(degradedOnly).get("notice").asText()).contains("streaming");

        byte[] truncatedOnly = JsonApiCodec.encodeSearchResponseBounded(
                new SearchResult(List.of(), true, false, null), 2048);
        assertThat(MAPPER.readTree(truncatedOnly).get("notice").asText()).contains("truncated");
    }

    @Test
    void httpServerEnforcesMethodsPathsLimitsPortFileAndDraining(@TempDir Path dir) throws Exception {
        Path portFile = dir.resolve("http.port");
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok-0");
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, null, portFile,
                16L << 20, 1000, 1000, 2, 8, 2048, 32 * 1024, 512, 64, 8, 3_600_000L);
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

        try (DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();
            assertThat(Files.readString(portFile).trim()).isEqualTo(String.valueOf(server.boundPort()));

            // 405 Method Not Allowed across endpoints + Allow header
            HttpResponse<String> r405Health = send(http, "POST", base + "/v1/healthz", null, "{}");
            assertThat(r405Health.statusCode()).isEqualTo(405);
            assertThat(r405Health.headers().firstValue("Allow")).contains("GET");

            assertThat(send(http, "GET", base + "/v1/memory/records", "tok-0", null).statusCode()).isEqualTo(405);
            assertThat(send(http, "GET", base + "/v1/memory/batch", "tok-0", null).statusCode()).isEqualTo(405);
            assertThat(send(http, "GET", base + "/v1/memory/search", "tok-0", null).statusCode()).isEqualTo(405);
            assertThat(send(http, "POST", base + "/v1/memory/stats", "tok-0", "{}").statusCode()).isEqualTo(405);
            assertThat(send(http, "PUT", base + "/v1/memory/records/r1?agent_id=a", "tok-0", "{}").statusCode()).isEqualTo(405);
            assertThat(send(http, "DELETE", base + "/v1/memory/sessions/s1/events?agent_id=a", "tok-0", null).statusCode()).isEqualTo(405);

            // 404 unknown route & missing record GET; idempotent 200 deleted=false on missing DELETE
            assertThat(send(http, "GET", base + "/v1/unknown", "tok-0", null).statusCode()).isEqualTo(404);
            assertThat(send(http, "GET", base + "/v1/memory/records/missing?agent_id=agent-00", "tok-0", null).statusCode()).isEqualTo(404);
            HttpResponse<String> delMissing = send(http, "DELETE", base + "/v1/memory/records/missing?agent_id=agent-00", "tok-0", null);
            assertThat(delMissing.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(delMissing.body()).get("deleted").asBoolean()).isFalse();

            // Query param errors: missing agent_id, non-true boolean flag -> 404 on missing, bad int/long -> 422, bad percent-encoding -> 400
            assertThat(send(http, "GET", base + "/v1/memory/records/r1", "tok-0", null).statusCode()).isEqualTo(422);
            assertThat(send(http, "GET", base + "/v1/memory/records/r1?agent_id=a&include_embedding=maybe", "tok-0", null).statusCode()).isEqualTo(404);
            assertThat(send(http, "GET", base + "/v1/memory/records/r1?agent_id=a&touch_ttl_ms=abc", "tok-0", null).statusCode()).isEqualTo(422);
            assertThat(send(http, "GET", base + "/v1/memory/sessions/s1/events?agent_id=a&limit=abc", "tok-0", null).statusCode()).isEqualTo(422);
            assertThat(send(http, "GET", base + "/v1/memory/records/bad%20id?agent_id=a", "tok-0", null).statusCode()).isEqualTo(404);
            assertThat(send(http, "GET", base + "/v1/memory/stats?tenant_id=t99", "tok-0", null).statusCode()).isEqualTo(403);
            assertThat(send(http, "GET", base + "/v1/memory/stats?agent_id=agent-00", "tok-0", null).statusCode()).isEqualTo(200);

            // X-Request-Id echoed cleanly (valid vs invalid characters stripped/regenerated)
            HttpRequest reqWithId = HttpRequest.newBuilder(URI.create(base + "/v1/healthz"))
                    .header("X-Request-Id", "trace-abc-123")
                    .GET().build();
            HttpResponse<String> idResp = http.send(reqWithId, HttpResponse.BodyHandlers.ofString());
            assertThat(idResp.headers().firstValue("X-Request-Id")).contains("trace-abc-123");

            // 413 Payload Too Large (exceeds configured maxRequestBytes=2048)
            String oversized = "{\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":\"" + "a".repeat(2500) + "\"}";
            assertThat(send(http, "POST", base + "/v1/memory/records", "tok-0", oversized).statusCode()).isEqualTo(413);

            // Put + Get with include_embedding=true + invalid batch item mixed with valid item
            String putOk = "{\"id\":\"r1\",\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":\"hello\",\"embedding\":[1.0,0.0]}";
            assertThat(send(http, "POST", base + "/v1/memory/records", "tok-0", putOk).statusCode()).isEqualTo(201);
            HttpResponse<String> getEmb = send(http, "GET",
                    base + "/v1/memory/records/r1?agent_id=agent-00&include_embedding=true", "tok-0", null);
            assertThat(getEmb.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(getEmb.body()).get("embedding")).hasSize(2);

            String mixedBatch = "{\"records\":[\"not-an-object\",{\"id\":\"r2\",\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":\"ok\"}]}";
            HttpResponse<String> batchResp = send(http, "POST", base + "/v1/memory/batch", "tok-0", mixedBatch);
            assertThat(batchResp.statusCode()).isEqualTo(200);
            JsonNode batchResults = MAPPER.readTree(batchResp.body()).get("results");
            assertThat(batchResults.get(0).get("status").asInt()).isEqualTo(422);
            assertThat(batchResults.get(1).get("status").asInt()).isEqualTo(201);

            // Drain -> stopAcceptingAndDrain
            server.stopAcceptingAndDrain(500L);
            assertThat(server.requestsTotal()).isGreaterThan(10L);
            assertThat(server.errorsTotal()).isGreaterThan(5L);
        }
    }

    private static HttpResponse<String> send(
            HttpClient http, String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
