package io.tieringkv.agentmemory.http;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code tiering-agent-memory} 抗日志放大（401/403）与极端输入边界矩阵门禁：
 * <ul>
 *   <li>1 秒内连打 200 次 401 与 200 次 403，断言 {@code WARN/ERROR} 日志严格 {@code ≤ 2} 条；</li>
 *   <li>覆盖检索越界（{@code top_k=0/1000}、{@code NaN/Infinity} 向量）、分页溢出、非法路径字符、畸形 JSON/Method、
 *       超限请求体（{@code > 2 MiB} → 413），断言零 500、零未捕获异常、搜索响应严格 {@code ≤ 32 KiB}。</li>
 * </ul>
 */
class AgentMemoryAntiAmplificationAndBoundaryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void burst200UnauthorizedAndForbiddenWithin1sEmitsAtMostTwoWarnOrErrorLogs(@TempDir Path dir) throws Exception {
        Path tokensFile = dir.resolve("tokens.json");
        Files.writeString(tokensFile, """
                {
                  "tokens": [
                    {"token": "tok-valid-amp", "tenant": "t-amp", "agents": ["agent-0"]}
                  ]
                }
                """, StandardCharsets.UTF_8);

        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokensFile, null,
                16L << 20, 10_000, 1_000,
                4, 64, AgentMemoryConfig.DEFAULT_MAX_REQUEST_BYTES,
                AgentMemoryConfig.DEFAULT_MAX_SEARCH_RESPONSE_BYTES, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokensFile);

        Logger amLogger = (Logger) LoggerFactory.getLogger("io.tieringkv.agentmemory");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        amLogger.addAppender(appender);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();
            appender.list.clear();

            long startNs = System.nanoTime();
            for (int i = 0; i < 200; i++) {
                String tok = (i % 2 == 0) ? "wrong-tok-" + i : "tok-valid-amp";
                String url = (i % 2 == 0)
                        ? base + "/v1/memory/stats?agent_id=agent-0"
                        : base + "/v1/memory/stats?agent_id=forbidden-agent";
                HttpResponse<String> resp = send("GET", url, tok, null);
                assertThat(resp.statusCode()).isEqualTo(i % 2 == 0 ? 401 : 403);
            }
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

            long warnOrError = appender.list.stream()
                    .filter(ev -> ev.getLevel().isGreaterOrEqual(Level.WARN))
                    .count();
            long maxAllowed = elapsedMs < 1_000L ? 2L : 2L * ((elapsedMs / 1_000L) + 1L);
            assertThat(warnOrError)
                    .as("200 次 401/403 突发（耗时 %d ms）WARN/ERROR 条数必须严格受限", elapsedMs)
                    .isLessThanOrEqualTo(maxAllowed);

            // PR #10 增量抗放大门禁：1s 内对 POST /mcp 连打 200 次 401 + 非法 Origin 403 + 伪造 tenant_id 403，WARN/ERROR <= 2
            appender.list.clear();
            long mcpStartNs = System.nanoTime();
            String mcpCall = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_stats\",\"arguments\":{\"agent_id\":\"agent-0\"}}}";
            String mcpForged = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_stats\",\"arguments\":{\"tenant_id\":\"evil\",\"agent_id\":\"agent-0\"}}}";
            for (int i = 0; i < 200; i++) {
                HttpResponse<String> resp;
                int kind = i % 3;
                if (kind == 0) {
                    resp = send("POST", base + "/mcp", "wrong-mcp-tok-" + i, mcpCall);
                    assertThat(resp.statusCode()).isEqualTo(401);
                } else if (kind == 1) {
                    HttpRequest badOrigin = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                            .timeout(Duration.ofSeconds(5))
                            .header("Authorization", "Bearer tok-valid-amp")
                            .header("Origin", "https://evil.example.com")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(mcpCall, StandardCharsets.UTF_8))
                            .build();
                    resp = HTTP.send(badOrigin, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertThat(resp.statusCode()).isEqualTo(403);
                } else {
                    resp = send("POST", base + "/mcp", "tok-valid-amp", mcpForged);
                    assertThat(resp.statusCode()).isEqualTo(403);
                }
            }
            long mcpElapsedMs = (System.nanoTime() - mcpStartNs) / 1_000_000L;
            long mcpWarnOrError = appender.list.stream()
                    .filter(ev -> ev.getLevel().isGreaterOrEqual(Level.WARN))
                    .count();
            long mcpMaxAllowed = mcpElapsedMs < 1_000L ? 2L : 2L * ((mcpElapsedMs / 1_000L) + 1L);
            assertThat(mcpWarnOrError)
                    .as("200 次 /mcp 401/403 突发（耗时 %d ms）WARN/ERROR 条数必须严格受限", mcpElapsedMs)
                    .isLessThanOrEqualTo(mcpMaxAllowed);
        } finally {
            amLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void extremeInputBoundaryMatrixReturnsZero500AndCapsSearchResponseAt32KiB(@TempDir Path dir) throws Exception {
        Path tokensFile = dir.resolve("tokens.json");
        Files.writeString(tokensFile, "{\"t0\":\"tok-bnd\"}", StandardCharsets.UTF_8);

        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokensFile, null,
                16L << 20, 10_000, 1_000,
                4, 32, AgentMemoryConfig.DEFAULT_MAX_REQUEST_BYTES,
                AgentMemoryConfig.DEFAULT_MAX_SEARCH_RESPONSE_BYTES, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokensFile);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();

            // 1. 检索越界：top_k=0/1000/-1/Integer.MAX_VALUE 与 NaN/Infinity/溢出浮点向量 -> 400/422，零 500
            String[] badSearchBodies = {
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":0}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":-1}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":1000}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":" + Integer.MAX_VALUE + "}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[NaN,1.0],\"top_k\":5}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[Infinity,1.0],\"top_k\":5}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[\"NaN\",1.0],\"top_k\":5}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[\"Infinity\",1.0],\"top_k\":5}",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1e309,1.0],\"top_k\":5}"
            };
            for (String body : badSearchBodies) {
                int sc = send("POST", base + "/v1/memory/search", "tok-bnd", body).statusCode();
                assertThat(sc).as("search body=%s", body).isIn(400, 422);
            }

            // 2. 分页/limit 溢出与负值 -> 422，零 500
            for (String badLimit : new String[]{"0", "-1", String.valueOf(Integer.MAX_VALUE), "4294967297"}) {
                int sc = send("GET", base + "/v1/memory/sessions/s1/events?agent_id=a0&limit=" + badLimit,
                        "tok-bnd", null).statusCode();
                assertThat(sc).as("events limit=%s", badLimit).isEqualTo(422);
            }

            // 3. 非法路径字符（原始 Socket 发送畸形 %ZZ）、控制字符、路径穿越、畸形 JSON、非法 Method -> 4xx，零 500
            int rawMalformedStatus = sendRawHttpStatus(
                    server.boundPort(),
                    "GET /v1/memory/records/bad%ZZid?agent_id=a0 HTTP/1.1\r\n"
                            + "Host: 127.0.0.1\r\n"
                            + "Authorization: Bearer tok-bnd\r\n"
                            + "Connection: close\r\n\r\n");
            assertThat(rawMalformedStatus).isEqualTo(400);
            assertThat(send("GET", base + "/v1/memory/sessions/bad%00s/events?agent_id=a0", "tok-bnd", null).statusCode())
                    .isEqualTo(422);
            assertThat(send("GET", base + "/v1/memory/records/../stats", "tok-bnd", null).statusCode())
                    .isBetween(400, 499);
            assertThat(send("POST", base + "/v1/memory/records", "tok-bnd", "{not_json").statusCode())
                    .isEqualTo(400);
            HttpResponse<String> wrongMethod = send("PUT", base + "/v1/memory/search", "tok-bnd", "{}");
            assertThat(wrongMethod.statusCode()).isEqualTo(405);
            assertThat(wrongMethod.headers().firstValue("Allow")).contains("POST");

            // 4. 超限请求体（> 2 MiB）-> 413，零 500
            int over2MiB = AgentMemoryConfig.DEFAULT_MAX_REQUEST_BYTES + 2048;
            String hugeBody = "{\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"" + "a".repeat(over2MiB) + "\"}";
            assertThat(send("POST", base + "/v1/memory/records", "tok-bnd", hugeBody).statusCode())
                    .isEqualTo(413);

            // 5. 搜索响应体积严格 <= 32 KiB
            String longText = "T".repeat(1000);
            String bigMeta = "M".repeat(2500);
            for (int i = 0; i < 20; i++) {
                HttpResponse<String> put = send("POST", base + "/v1/memory/records", "tok-bnd",
                        "{\"id\":\"cap-" + i + "\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\""
                                + longText + "\",\"embedding\":[1.0,0.0],\"metadata\":{\"pad\":\"" + bigMeta + "\"}}");
                assertThat(put.statusCode()).isEqualTo(201);
            }
            HttpResponse<String> search = send("POST", base + "/v1/memory/search", "tok-bnd",
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":20}");
            assertThat(search.statusCode()).isEqualTo(200);
            assertThat(search.body().getBytes(StandardCharsets.UTF_8).length)
                    .isLessThanOrEqualTo(32 * 1024);
            JsonNode json = MAPPER.readTree(search.body());
            assertThat(json.path("truncated").asBoolean()).isTrue();

            // 6. PR #10 增量极端边界矩阵：/v1/memory/consolidate 与 /mcp（零 500 + JSON-RPC 最终响应 <= 32 KiB）
            assertThat(send("PUT", base + "/v1/memory/consolidate", "tok-bnd", "{}").statusCode()).isEqualTo(405);
            assertThat(send("POST", base + "/v1/memory/consolidate", "tok-bnd",
                    "{\"agent_id\":\"a0\",\"unknown_x\":1}").statusCode()).isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/consolidate", "tok-bnd",
                    "{\"agent_id\":\"a0\",\"max_groups\":0}").statusCode()).isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/consolidate", "tok-bnd",
                    "{\"agent_id\":\"a0\",\"max_groups\":99999}").statusCode()).isEqualTo(422);

            HttpResponse<String> mcpGet = send("GET", base + "/mcp", "tok-bnd", null);
            assertThat(mcpGet.statusCode()).isEqualTo(405);
            assertThat(mcpGet.headers().firstValue("Allow")).contains("POST");
            assertThat(send("POST", base + "/mcp", "tok-bnd", "{broken").statusCode()).isEqualTo(400);
            assertThat(send("POST", base + "/mcp", "tok-bnd", "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]").statusCode())
                    .isEqualTo(400);
            HttpRequest badProto = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer tok-bnd")
                    .header("Content-Type", "application/json")
                    .header("MCP-Protocol-Version", "2099-01-01")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", StandardCharsets.UTF_8))
                    .build();
            assertThat(HTTP.send(badProto, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode())
                    .isEqualTo(400);
            assertThat(send("POST", base + "/mcp", "tok-bnd",
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"pad\":\"" + "a".repeat(over2MiB) + "\"}").statusCode())
                    .isEqualTo(413);

            // /mcp memory_search 越界 top_k 与 NaN -> 200 JSON-RPC isError / 400 parse error，零 500
            for (String badRpc : new String[]{
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\",\"arguments\":{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":0}}}",
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\",\"arguments\":{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":1000}}}",
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\",\"arguments\":{\"agent_id\":\"a0\",\"query_embedding\":[\"NaN\",1.0],\"top_k\":5}}}"
            }) {
                HttpResponse<String> r = send("POST", base + "/mcp", "tok-bnd", badRpc);
                assertThat(r.statusCode()).isIn(200, 400);
                assertThat(r.body().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1024);
            }

            // /mcp memory_search 连同 JSON-RPC 2.0 + content + structuredContent 外壳最终字节严格 <= 32 KiB（护栏 3）
            HttpResponse<String> mcpBigSearch = send("POST", base + "/mcp", "tok-bnd",
                    "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\","
                            + "\"arguments\":{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":20}}}");
            assertThat(mcpBigSearch.statusCode()).isEqualTo(200);
            assertThat(mcpBigSearch.body().getBytes(StandardCharsets.UTF_8).length)
                    .as("含完整 JSON-RPC 2.0 外壳的 /mcp memory_search 响应必须严格 <= 32 KiB")
                    .isLessThanOrEqualTo(32 * 1024);
            JsonNode mcpSearchJson = MAPPER.readTree(mcpBigSearch.body());
            assertThat(mcpSearchJson.path("result").path("structuredContent").path("truncated").asBoolean()).isTrue();
        }
    }

    @Test
    void oversized413EarlyCloseDelivers413ReliablyWithoutTcpResetOrAmplification(@TempDir Path dir) throws Exception {
        Path tokensFile = dir.resolve("tokens.json");
        Files.writeString(tokensFile, """
                {
                  "tokens": [
                    {"token": "tok-413", "tenant": "t-413", "agents": ["*"]}
                  ]
                }
                """, StandardCharsets.UTF_8);

        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokensFile, null,
                16L << 20, 10_000, 1_000,
                4, 32, AgentMemoryConfig.DEFAULT_MAX_REQUEST_BYTES,
                AgentMemoryConfig.DEFAULT_MAX_SEARCH_RESPONSE_BYTES, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokensFile);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();
            int over2MiB = AgentMemoryConfig.DEFAULT_MAX_REQUEST_BYTES + 2048;
            String hugeRecordBody = "{\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\""
                    + "a".repeat(over2MiB) + "\"}";
            String hugeMcpBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"pad\":\""
                    + "b".repeat(over2MiB) + "\"}";

            // 1. 连续多轮超 2 MiB POST（含 /v1/memory/records 与 /mcp，涵盖复用连接与全新连接）均稳定返回 413，零 TCP RST 异常
            for (int i = 0; i < 4; i++) {
                HttpResponse<String> r1 = send("POST", base + "/v1/memory/records", "tok-413", hugeRecordBody);
                assertThat(r1.statusCode()).isEqualTo(413);
                assertThat(MAPPER.readTree(r1.body()).path("error").path("code").asText())
                        .isEqualTo("payload_too_large");

                HttpResponse<String> r2 = send("POST", base + "/mcp", "tok-413", hugeMcpBody);
                assertThat(r2.statusCode()).isEqualTo(413);
                assertThat(MAPPER.readTree(r2.body()).path("error").path("code").asText())
                        .isEqualTo("payload_too_large");
            }
            try (HttpClient freshClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
                HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/v1/memory/records"))
                        .timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer tok-413")
                        .header("Content-Type", "application/json; charset=utf-8")
                        .POST(HttpRequest.BodyPublishers.ofString(hugeRecordBody, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> freshResp = freshClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(freshResp.statusCode()).isEqualTo(413);
            }

            // 2. 防带宽/内存放大与防 Slowloris：声明 100 MiB Content-Length 但发送 0 字节正文，立即返回 413 且绝不阻塞或全量排空
            long startNs = System.nanoTime();
            int raw413 = sendRawHttpStatus(
                    server.boundPort(),
                    "POST /v1/memory/records HTTP/1.1\r\n"
                            + "Host: 127.0.0.1\r\n"
                            + "Authorization: Bearer tok-413\r\n"
                            + "Content-Type: application/json\r\n"
                            + "Content-Length: 104857600\r\n"
                            + "\r\n");
            long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertThat(raw413).isEqualTo(413);
            assertThat(elapsedMs).as("100 MiB 0-byte 413 必须毫秒级返回响应头，不得阻塞等待正文").isLessThan(2_000L);

            // 3. 流式 Transfer-Encoding: chunked 超 2 MiB 请求也稳定返回 413 且零 TCP RST 异常
            byte[] hugeBytes = hugeRecordBody.getBytes(StandardCharsets.UTF_8);
            HttpRequest chunkedReq = HttpRequest.newBuilder(URI.create(base + "/v1/memory/records"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer tok-413")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(hugeBytes)))
                    .build();
            HttpResponse<String> chunkedResp = HTTP.send(chunkedReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(chunkedResp.statusCode()).isEqualTo(413);
            assertThat(MAPPER.readTree(chunkedResp.body()).path("error").path("code").asText())
                    .isEqualTo("payload_too_large");

            // 4. 全部 413 早断后服务端正常处理合法请求且无并发许可/inFlight 泄漏
            HttpResponse<String> okAfter = send("POST", base + "/v1/memory/records", "tok-413",
                    "{\"id\":\"after-413\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"healthy\"}");
            assertThat(okAfter.statusCode()).isEqualTo(201);
        }
    }

    private static int sendRawHttpStatus(int port, String rawRequest) throws Exception {
        try (java.net.Socket sock = new java.net.Socket("127.0.0.1", port)) {
            sock.setSoTimeout(5_000);
            sock.getOutputStream().write(rawRequest.getBytes(StandardCharsets.US_ASCII));
            sock.getOutputStream().flush();
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
            String statusLine = reader.readLine();
            assertThat(statusLine).isNotNull();
            String[] parts = statusLine.split(" ");
            assertThat(parts.length).isGreaterThanOrEqualTo(2);
            return Integer.parseInt(parts[1]);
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
