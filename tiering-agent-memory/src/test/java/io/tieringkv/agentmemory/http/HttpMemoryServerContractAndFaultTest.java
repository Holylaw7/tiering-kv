package io.tieringkv.agentmemory.http;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.runtime.AgentMemoryExtension;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.extension.ServerExtensionContext;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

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

class HttpMemoryServerContractAndFaultTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void fullHttpContractCrossTenantIsolation32KibTruncationAndZeroLogLeak(@TempDir Path dir) throws Exception {
        String tokenA = "tok-tenant-a-secret-9911";
        String tokenB = "tok-tenant-b-secret-8822";
        String secretMemoryText = "PRIVATE-MEMORY-SECRET-PAYLOAD-XYZ789";

        Path tokensFile = dir.resolve("tokens.json");
        Files.writeString(tokensFile, """
                {
                  "tokens": [
                    {"token": "%s", "tenant": "t00", "agents": ["agent-00", "agent-01"]},
                    {"token": "%s", "tenant": "t01", "agents": ["*"]}
                  ]
                }
                """.formatted(tokenA, tokenB), StandardCharsets.UTF_8);

        Logger rootLogger = (Logger) LoggerFactory.getLogger("io.tieringkv.agentmemory");
        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        rootLogger.addAppender(logCapture);

        Path portFile = dir.resolve("am.port");
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokensFile, portFile,
                16L << 20, 10_000, 1_000,
                4, 32, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L);
        TokenRegistry tokens = TokenRegistry.fromFile(tokensFile);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();
            assertThat(Files.readString(portFile, StandardCharsets.US_ASCII)).isEqualTo(String.valueOf(server.boundPort()));

            // 1. /v1/healthz 免鉴权
            HttpResponse<String> health = send("GET", base + "/v1/healthz", null, null);
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(health.body()).get("status").asText()).isEqualTo("ok");

            // 2. 401 / 403 / 404 / 405 / 400 / 413 / 422
            assertThat(send("GET", base + "/v1/memory/stats", null, null).statusCode()).isEqualTo(401);
            assertThat(send("GET", base + "/v1/memory/stats", "wrong-tok", null).statusCode()).isEqualTo(401);
            assertThat(send("GET", base + "/v1/unknown", tokenA, null).statusCode()).isEqualTo(404);
            HttpResponse<String> mna = send("PUT", base + "/v1/memory/stats", tokenA, "{}");
            assertThat(mna.statusCode()).isEqualTo(405);
            assertThat(mna.headers().firstValue("Allow")).contains("GET");

            // 伪造 tenant_id -> 403
            HttpResponse<String> crossTenantBody = send("POST", base + "/v1/memory/records", tokenA,
                    "{\"tenant_id\":\"t01\",\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":\"x\"}");
            assertThat(crossTenantBody.statusCode()).isEqualTo(403);
            assertThat(send("GET", base + "/v1/memory/stats?tenant_id=t01", tokenA, null).statusCode()).isEqualTo(403);
            // 越权 agent_id -> 403
            assertThat(send("POST", base + "/v1/memory/records", tokenA,
                    "{\"agent_id\":\"agent-99\",\"kind\":\"semantic\",\"text\":\"x\"}").statusCode()).isEqualTo(403);
            // 畸形 JSON -> 400; 未知字段 / query_text / top_k>20 -> 422
            assertThat(send("POST", base + "/v1/memory/records", tokenA, "{bad").statusCode()).isEqualTo(400);
            assertThat(send("POST", base + "/v1/memory/records", tokenA,
                    "{\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":\"x\",\"unknown_x\":1}").statusCode())
                    .isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/search", tokenA,
                    "{\"agent_id\":\"agent-00\",\"query_text\":\"hi\",\"query_embedding\":[1.0]}").statusCode())
                    .isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/search", tokenA,
                    "{\"agent_id\":\"agent-00\",\"query_embedding\":[1.0],\"top_k\":21}").statusCode())
                    .isEqualTo(422);
            // 超 64 KiB -> 413
            String bigBody = "{\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":\"" + "a".repeat(70_000) + "\"}";
            assertThat(send("POST", base + "/v1/memory/records", tokenA, bigBody).statusCode()).isEqualTo(413);

            // 3. CRUD + Working touch + 默认不回传 embedding + 跨租户不可见
            HttpResponse<String> putA = send("POST", base + "/v1/memory/records", tokenA,
                    """
                    {"id":"sec-1","agent_id":"agent-00","session_id":"s1","kind":"working",
                     "text":"%s","embedding":[1.0,0.0,0.0],"metadata":{"tags":"t1"},"importance":0.8,"ttl_ms":10000}
                    """.formatted(secretMemoryText));
            assertThat(putA.statusCode()).isEqualTo(201);
            assertThat(putA.headers().firstValue("X-Request-Id")).isPresent();

            HttpResponse<String> getDefault = send("GET",
                    base + "/v1/memory/records/sec-1?agent_id=agent-00&session_id=s1&touch_ttl_ms=60000", tokenA, null);
            assertThat(getDefault.statusCode()).isEqualTo(200);
            JsonNode getNode = MAPPER.readTree(getDefault.body());
            assertThat(getNode.has("embedding")).isFalse();
            assertThat(getNode.get("version").asLong()).isEqualTo(2L); // extended TTL

            HttpResponse<String> getWithEmb = send("GET",
                    base + "/v1/memory/records/sec-1?agent_id=agent-00&include_embedding=true", tokenA, null);
            assertThat(MAPPER.readTree(getWithEmb.body()).get("embedding").size()).isEqualTo(3);

            // 租户 B 查/删/搜均不可见租户 A 数据
            assertThat(send("GET", base + "/v1/memory/records/sec-1?agent_id=agent-00", tokenB, null).statusCode())
                    .isEqualTo(404);
            HttpResponse<String> delB = send("DELETE", base + "/v1/memory/records/sec-1?agent_id=agent-00", tokenB, null);
            assertThat(MAPPER.readTree(delB.body()).get("deleted").asInt()).isEqualTo(0);
            HttpResponse<String> searchB = send("POST", base + "/v1/memory/search", tokenB,
                    "{\"agent_id\":\"agent-00\",\"query_embedding\":[1.0,0.0,0.0],\"top_k\":5}");
            assertThat(MAPPER.readTree(searchB.body()).get("items").size()).isEqualTo(0);

            // 4. 非原子批量写（含 1 条合法 + 1 条 422）
            HttpResponse<String> batch = send("POST", base + "/v1/memory/batch", tokenA,
                    """
                    {"atomic":false,"records":[
                      {"id":"b1","agent_id":"agent-00","kind":"semantic","text":"batch ok","embedding":[0.9,0.1,0.0]},
                      {"id":"b2","agent_id":"agent-00","kind":"invalid_kind","text":"bad"}
                    ]}
                    """);
            assertThat(batch.statusCode()).isEqualTo(200);
            JsonNode batchJson = MAPPER.readTree(batch.body());
            assertThat(batchJson.get("atomic").asBoolean()).isFalse();
            assertThat(batchJson.get("results").get(0).get("status").asInt()).isEqualTo(201);
            assertThat(batchJson.get("results").get(1).get("status").asInt()).isEqualTo(422);

            // 5. 32 KiB 响应上限截断验证（20 条 × ~2 KiB metadata+snippet > 32 KiB）
            String longText = "x".repeat(600);
            String bigMeta = "m".repeat(1800);
            for (int i = 0; i < 20; i++) {
                HttpResponse<String> r = send("POST", base + "/v1/memory/records", tokenA,
                        """
                        {"id":"cap-%02d","agent_id":"agent-01","kind":"semantic","text":"%s",
                         "embedding":[1.0,0.0],"metadata":{"pad":"%s"}}
                        """.formatted(i, longText, bigMeta));
                assertThat(r.statusCode()).isEqualTo(201);
            }
            HttpResponse<String> searchCap = send("POST", base + "/v1/memory/search", tokenA,
                    "{\"agent_id\":\"agent-01\",\"query_embedding\":[1.0,0.0],\"top_k\":20}");
            assertThat(searchCap.statusCode()).isEqualTo(200);
            byte[] searchBytes = searchCap.body().getBytes(StandardCharsets.UTF_8);
            assertThat(searchBytes.length).isLessThanOrEqualTo(32 * 1024);
            JsonNode capJson = MAPPER.readTree(searchCap.body());
            assertThat(capJson.get("truncated").asBoolean()).isTrue();
            assertThat(capJson.get("items").size()).isLessThan(20);
            assertThat(capJson.get("items").get(0).get("text_truncated").asBoolean()).isTrue();
            assertThat(capJson.get("items").get(0).get("text").asText()).hasSize(512);

            // 6. Episodic HTTP 端点
            HttpResponse<String> evPost = send("POST", base + "/v1/memory/sessions/sess-1/events", tokenA,
                    "{\"agent_id\":\"agent-00\",\"event\":{\"action\":\"tool_call\"}}");
            assertThat(evPost.statusCode()).isEqualTo(201);
            HttpResponse<String> evGet = send("GET", base + "/v1/memory/sessions/sess-1/events?agent_id=agent-00", tokenA, null);
            assertThat(evGet.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(evGet.body()).get("items").size()).isEqualTo(1);

            // 7. Stats（AM-P2-15: 受限 token 无 agent_id 返 403，带 agent_id 返 200；wildcard token 无 agent_id 返 200）
            assertThat(send("GET", base + "/v1/memory/stats", tokenA, null).statusCode()).isEqualTo(403);
            HttpResponse<String> statsA0 = send("GET", base + "/v1/memory/stats?agent_id=agent-00", tokenA, null);
            assertThat(statsA0.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(statsA0.body()).get("records").asLong()).isEqualTo(2L);
            HttpResponse<String> statsA1 = send("GET", base + "/v1/memory/stats?agent_id=agent-01", tokenA, null);
            assertThat(statsA1.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(statsA1.body()).get("records").asLong()).isEqualTo(20L);
            assertThat(send("GET", base + "/v1/memory/stats", tokenB, null).statusCode()).isEqualTo(200);
            assertThat(server.stopAcceptingAndDrain(500L)).isTrue();
        } finally {
            rootLogger.detachAppender(logCapture);
        }

        // 零明文泄露日志红线断言
        for (ILoggingEvent ev : logCapture.list) {
            String msg = ev.getFormattedMessage();
            assertThat(msg).doesNotContain(tokenA).doesNotContain(tokenB).doesNotContain(secretMemoryText);
            if (ev.getKeyValuePairs() != null) {
                for (var kv : ev.getKeyValuePairs()) {
                    String val = String.valueOf(kv.value);
                    assertThat(val).doesNotContain(tokenA).doesNotContain(tokenB).doesNotContain(secretMemoryText);
                }
            }
        }
    }

    @Test
    void disabledExtensionLeavesZeroThreadsZeroPortZeroMetricsAndEnabledCleansUp(@TempDir Path dir) throws Exception {
        try (MemTable mem = MemTable.create()) {
            AgentMemoryExtension disabled = new AgentMemoryExtension();
            ServerExtensionContext offCtx = new ServerExtensionContext(
                    Map.of(), null, TieringConfig.defaults(), mem, null, k -> null, k -> null);
            assertThat(disabled.initialize(offCtx)).isFalse();
            assertThat(disabled.additionalCommands(offCtx)).isEmpty();
            assertThat(disabled.boundPort()).isEqualTo(-1);
            assertThat(disabled.prometheusMetrics()).isEmpty();
            long amThreads = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().startsWith("agent-memory-"))
                    .count();
            assertThat(amThreads).isZero();

            Path tok = dir.resolve("tok.json");
            Files.writeString(tok, "{\"t00\":\"tok-0\"}", StandardCharsets.UTF_8);
            AgentMemoryExtension enabled = new AgentMemoryExtension();
            ServerExtensionContext onCtx = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true",
                            "agent-memory.port", "0",
                            "agent-memory.tokens-file", tok.toString(),
                            "agent-memory.allow-insecure-resp", "true"),
                    null, TieringConfig.defaults(), mem, null, k -> null, k -> null);
            assertThat(enabled.initialize(onCtx)).isTrue();
            enabled.onStarted(onCtx);
            try {
                assertThat(enabled.boundPort()).isPositive();
                assertThat(enabled.prometheusMetrics()).contains("tieringkv_agent_memory_enabled 1");
                assertThat(enabled.stopAccepting(500L)).isTrue();
            } finally {
                enabled.close();
            }
        }
    }

    private static HttpResponse<String> send(String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5));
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
