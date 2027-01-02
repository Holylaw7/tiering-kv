package io.tieringkv.agentmemory.http;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.FileAppender;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.mcp.McpStdioBridge;
import io.tieringkv.logging.JsonLinesEncoder;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code tiering-agent-memory} 端到端金丝雀（Canary Secret）零泄密门禁：
 * 注入高熵假 Bearer token 与假记忆正文哨兵，贯穿 401/403、写入、批量、检索、事件、损坏记录与配置解析异常路径，
 * 扫描落盘 {@link JsonLinesEncoder} JSONL 日志文件、{@link SlowLog} 与全部错误响应体/HTTP 头，断言零泄露。
 */
class AgentMemoryCanaryLeakTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void bearerTokenAndMemoryBodyCanariesNeverLeakToDiskJsonlSlowLogOrErrorResponses(@TempDir Path dir)
            throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String canaryToken = "CNRY_AM_TOK_" + suffix;
        String canaryWrongToken = "CNRY_AM_BADTOK_" + suffix;
        String canaryBody = "CNRY_AM_MEMORY_SECRET_BODY_" + suffix;
        String canaryEvent = "CNRY_AM_EVENT_SECRET_" + suffix;

        List<String> allCanaries = List.of(canaryToken, canaryWrongToken, canaryBody, canaryEvent);

        Path tokensFile = dir.resolve("tokens.json");
        Files.writeString(tokensFile, """
                {
                  "tokens": [
                    {"token": "%s", "tenant": "t-canary", "agents": ["agent-a"]}
                  ]
                }
                """.formatted(canaryToken), StandardCharsets.UTF_8);

        // 挂载真实 JsonLinesEncoder -> 落盘 JSONL 文件
        Path jsonlFile = dir.resolve("agent-memory.jsonl");
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        JsonLinesEncoder encoder = new JsonLinesEncoder();
        encoder.setContext(ctx);
        encoder.setService("tiering-agent-memory");
        encoder.start();

        FileAppender<ILoggingEvent> fileAppender = new FileAppender<>();
        fileAppender.setContext(ctx);
        fileAppender.setName("agent-memory-canary-jsonl");
        fileAppender.setFile(jsonlFile.toString());
        fileAppender.setEncoder(encoder);
        fileAppender.setImmediateFlush(true);
        fileAppender.start();

        Logger amLogger = (Logger) LoggerFactory.getLogger("io.tieringkv.agentmemory");
        Logger slowLogger = (Logger) LoggerFactory.getLogger("io.tieringkv.observability.SlowLog");
        Level prevAmLevel = amLogger.getLevel();
        Level prevSlowLevel = slowLogger.getLevel();
        amLogger.addAppender(fileAppender);
        slowLogger.addAppender(fileAppender);
        amLogger.setLevel(Level.DEBUG);
        slowLogger.setLevel(Level.DEBUG);

        // 同进程 SlowLog 脱敏核验（含 AUTH / CONFIG SET requirepass / CONFIG SET masterauth / HELLO AUTH）
        SlowLog slowLog = new SlowLog(0L, 64);

        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokensFile, null,
                16L << 20, 10_000, 1_000,
                2, 32, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokensFile);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();

            // 1. 401（缺失、错误、超长含哨兵 token）与 403（跨租户、越权 agent）
            assertErrorHasZeroCanary("401-wrong", send("GET", base + "/v1/memory/stats?agent_id=agent-a", canaryWrongToken, null), 401, allCanaries);
            assertErrorHasZeroCanary("401-huge", send("GET", base + "/v1/memory/stats?agent_id=agent-a", canaryWrongToken + "x".repeat(4_200), null), 401, allCanaries);
            assertErrorHasZeroCanary("403-tenant", send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"tenant_id\":\"other\",\"agent_id\":\"agent-a\",\"kind\":\"semantic\",\"text\":\"" + canaryBody + "\"}"), 403, allCanaries);
            assertErrorHasZeroCanary("403-agent", send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"agent_id\":\"agent-forbidden\",\"kind\":\"semantic\",\"text\":\"" + canaryBody + "\"}"), 403, allCanaries);

            // 2. 正常写入、批量、检索、事件写入与读取（带哨兵正文）
            HttpResponse<String> putResp = send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"id\":\"c1\",\"agent_id\":\"agent-a\",\"kind\":\"semantic\",\"text\":\""
                            + canaryBody + "\",\"embedding\":[1.0,0.0,0.0]}");
            assertThat(putResp.statusCode()).isEqualTo(201);
            assertHeadersZeroCanary("put-headers", putResp, allCanaries);
            assertZeroCanary("put-body", putResp.body(), allCanaries);

            HttpResponse<String> searchResp = send("POST", base + "/v1/memory/search", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"query_embedding\":[1.0,0.0,0.0],\"top_k\":5}");
            assertThat(searchResp.statusCode()).isEqualTo(200);
            assertHeadersZeroCanary("search-headers", searchResp, allCanaries);
            // 合法同租户搜索响应包含记忆正文，但严禁包含 token
            assertZeroCanary("search-body-no-token", searchResp.body(), List.of(canaryToken, canaryWrongToken));

            HttpResponse<String> evResp = send("POST", base + "/v1/memory/sessions/s1/events", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"event\":{\"secret\":\"" + canaryEvent + "\"}}");
            assertThat(evResp.statusCode()).isEqualTo(201);
            assertZeroCanary("append-event-body", evResp.body(), allCanaries);

            // 3. 异常输入路径（400 畸形 JSON、413 超限、422 校验错误）均不得回显正文/token 哨兵
            assertErrorHasZeroCanary("400-bad-json", send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"text\":\"" + canaryBody), 400, allCanaries);
            assertErrorHasZeroCanary("413-oversized", send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"kind\":\"semantic\",\"text\":\"" + canaryBody + "a".repeat(70_000) + "\"}"), 413, allCanaries);
            assertErrorHasZeroCanary("422-invalid-kind", send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"kind\":\"bad\",\"text\":\"" + canaryBody + "\"}"), 422, allCanaries);

            // 4. 损坏底层 K1 记录触发 KvMemoryRepository WARN 日志
            mem.put(NamespaceKeys.recordKey("t-canary", "agent-a", "corrupt-1"),
                    ("CORRUPT_" + canaryBody).getBytes(StandardCharsets.UTF_8));
            assertErrorHasZeroCanary("404-corrupt", send("GET", base + "/v1/memory/records/corrupt-1?agent_id=agent-a", canaryToken, null), 404, allCanaries);

            // 5. TokenRegistry 解析失败与重复 token 异常路径绝不回显明文 token
            assertThatThrownBy(() -> TokenRegistry.fromJson("{\"t-canary\": " + canaryToken + "}"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(canaryToken);
            assertThatThrownBy(() -> TokenRegistry.fromJson(
                    "{\"t1\":\"" + canaryToken + "\",\"t2\":\"" + canaryToken + "\"}"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(canaryToken);

            // 6. SlowLog 路径（验证敏感凭据命令零明文残留）
            slowLog.record("auth", List.of(canaryToken.getBytes(StandardCharsets.UTF_8)), 50_000L);
            slowLog.record("config", List.of(
                    "SET".getBytes(StandardCharsets.UTF_8),
                    "requirepass".getBytes(StandardCharsets.UTF_8),
                    canaryToken.getBytes(StandardCharsets.UTF_8)), 50_000L);
            slowLog.record("config", List.of(
                    "SET".getBytes(StandardCharsets.UTF_8),
                    "masterauth".getBytes(StandardCharsets.UTF_8),
                    canaryToken.getBytes(StandardCharsets.UTF_8)), 50_000L);
            slowLog.record("hello", List.of(
                    "3".getBytes(StandardCharsets.UTF_8),
                    "AUTH".getBytes(StandardCharsets.UTF_8),
                    "default".getBytes(StandardCharsets.UTF_8),
                    canaryToken.getBytes(StandardCharsets.UTF_8)), 50_000L);

            // 7. PR #10 增量金丝雀覆盖：POST /v1/memory/consolidate（含哨兵重复正文与错误路径）
            HttpResponse<String> dupPut = send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"id\":\"c2\",\"agent_id\":\"agent-a\",\"kind\":\"semantic\",\"text\":\""
                            + canaryBody + "\",\"embedding\":[1.0,0.0,0.0]}");
            assertThat(dupPut.statusCode()).isEqualTo(201);
            HttpResponse<String> consOk = send("POST", base + "/v1/memory/consolidate", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"dry_run\":false}");
            assertThat(consOk.statusCode()).isEqualTo(200);
            assertHeadersZeroCanary("consolidate-headers", consOk, allCanaries);
            assertZeroCanary("consolidate-body", consOk.body(), allCanaries);
            assertErrorHasZeroCanary("consolidate-403", send("POST", base + "/v1/memory/consolidate", canaryToken,
                    "{\"tenant_id\":\"other\",\"agent_id\":\"agent-a\",\"dry_run\":true}"), 403, allCanaries);

            // 8. PR #10 增量金丝雀覆盖：POST /mcp（401、403 bad Origin、403 tenant_id、畸形 JSON、正常工具调用）
            String mcpPutCanary = "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_put\","
                    + "\"arguments\":{\"id\":\"c-mcp\",\"agent_id\":\"agent-a\",\"kind\":\"semantic\",\"text\":\""
                    + canaryBody + "\",\"embedding\":[1.0,0.0,0.0]}}}";
            assertErrorHasZeroCanary("mcp-401", send("POST", base + "/mcp", canaryWrongToken, mcpPutCanary), 401, allCanaries);
            HttpRequest badOriginReq = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + canaryToken)
                    .header("Origin", "https://attacker.example.com")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mcpPutCanary, StandardCharsets.UTF_8))
                    .build();
            assertErrorHasZeroCanary("mcp-403-origin",
                    HTTP.send(badOriginReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)), 403, allCanaries);
            assertErrorHasZeroCanary("mcp-403-tenant", send("POST", base + "/mcp", canaryToken,
                    "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_put\","
                            + "\"arguments\":{\"tenant_id\":\"other\",\"agent_id\":\"agent-a\",\"kind\":\"semantic\",\"text\":\""
                            + canaryBody + "\"}}}"), 403, allCanaries);
            assertErrorHasZeroCanary("mcp-400-bad-json", send("POST", base + "/mcp", canaryToken,
                    "{\"jsonrpc\":\"2.0\",\"text\":\"" + canaryBody), 400, allCanaries);
            HttpResponse<String> mcpPutOk = send("POST", base + "/mcp", canaryToken, mcpPutCanary);
            assertThat(mcpPutOk.statusCode()).isEqualTo(200);
            assertHeadersZeroCanary("mcp-put-headers", mcpPutOk, allCanaries);
            assertZeroCanary("mcp-put-body", mcpPutOk.body(), allCanaries);

            // 9. PR #10 增量金丝雀覆盖：McpStdioBridge 错误/鉴权失败路径 stderr 零秘密、stdout 纯协议
            ByteArrayOutputStream bridgeOut = new ByteArrayOutputStream();
            ByteArrayOutputStream bridgeErr = new ByteArrayOutputStream();
            McpStdioBridge badTokenBridge = new McpStdioBridge(URI.create(base + "/mcp"), canaryWrongToken, 3_000L);
            String stdioInput = mcpPutCanary + "\n";
            badTokenBridge.runLoop(
                    new ByteArrayInputStream(stdioInput.getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(bridgeOut, true, StandardCharsets.UTF_8),
                    new PrintStream(bridgeErr, true, StandardCharsets.UTF_8));
            assertZeroCanary("mcp-stdio-stdout", bridgeOut.toString(StandardCharsets.UTF_8), allCanaries);
            assertZeroCanary("mcp-stdio-stderr", bridgeErr.toString(StandardCharsets.UTF_8), allCanaries);

            // 10. v7.4.1 E4 增量金丝雀覆盖：slot 演化、409 冲突、explain=true 与 max_context_bytes（REST & MCP）零泄密
            HttpResponse<String> slotPut1 = send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"kind\":\"profile\",\"slot_key\":\"pref.canary\",\"text\":\""
                            + canaryBody + "\",\"embedding\":[1.0,0.0,0.0]}");
            assertThat(slotPut1.statusCode()).isEqualTo(201);
            assertZeroCanary("slot-put-body", slotPut1.body(), allCanaries);
            assertErrorHasZeroCanary("slot-409-conflict", send("POST", base + "/v1/memory/records", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"kind\":\"profile\",\"slot_key\":\"pref.canary\","
                            + "\"supersedes_id\":\"wrong-head\",\"text\":\"" + canaryBody + "\"}"), 409, allCanaries);
            HttpResponse<String> explainResp = send("POST", base + "/v1/memory/search", canaryToken,
                    "{\"agent_id\":\"agent-a\",\"query_embedding\":[1.0,0.0,0.0],\"top_k\":5,"
                            + "\"slot_key\":\"pref.canary\",\"explain\":true,\"max_context_bytes\":128}");
            assertThat(explainResp.statusCode()).isEqualTo(200);
            assertHeadersZeroCanary("explain-headers", explainResp, allCanaries);
            assertZeroCanary("explain-no-token-no-tenant", explainResp.body(),
                    List.of(canaryToken, canaryWrongToken, "t-canary"));
            HttpResponse<String> mcpExplain = send("POST", base + "/mcp", canaryToken,
                    "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\","
                            + "\"arguments\":{\"agent_id\":\"agent-a\",\"query_embedding\":[1.0,0.0,0.0],"
                            + "\"slot_key\":\"pref.canary\",\"explain\":true,\"max_context_bytes\":128}}}");
            assertThat(mcpExplain.statusCode()).isEqualTo(200);
            assertZeroCanary("mcp-explain-no-token-no-tenant", mcpExplain.body(),
                    List.of(canaryToken, canaryWrongToken, "t-canary"));
        } finally {
            amLogger.detachAppender(fileAppender);
            slowLogger.detachAppender(fileAppender);
            amLogger.setLevel(prevAmLevel);
            slowLogger.setLevel(prevSlowLevel);
            fileAppender.stop();
            encoder.stop();
        }

        // 断言 SlowLog 全部条目零哨兵泄露
        List<SlowLog.Entry> slowEntries = slowLog.latest(64);
        assertThat(slowEntries).hasSize(4);
        for (SlowLog.Entry entry : slowEntries) {
            for (String arg : entry.arguments()) {
                assertZeroCanary("SlowLog entry " + entry.arguments().get(0), arg, allCanaries);
            }
        }

        // 断言落盘 JSONL 文件非空且零哨兵泄露
        assertThat(Files.exists(jsonlFile)).isTrue();
        String diskJsonl = Files.readString(jsonlFile, StandardCharsets.UTF_8);
        assertThat(diskJsonl).isNotBlank();
        assertZeroCanary("disk agent-memory.jsonl", diskJsonl, allCanaries);
    }

    private static void assertErrorHasZeroCanary(
            String label, HttpResponse<String> resp, int expectedStatus, List<String> canaries) {
        assertThat(resp.statusCode()).as(label).isEqualTo(expectedStatus);
        assertHeadersZeroCanary(label + " headers", resp, canaries);
        assertZeroCanary(label + " body", resp.body(), canaries);
    }

    private static void assertHeadersZeroCanary(String label, HttpResponse<String> resp, List<String> canaries) {
        resp.headers().map().forEach((name, values) -> {
            for (String v : values) {
                assertZeroCanary(label + " [" + name + "]", v, canaries);
            }
        });
    }

    private static void assertZeroCanary(String surface, String text, List<String> canaries) {
        if (text == null || text.isEmpty()) {
            return;
        }
        for (String canary : canaries) {
            assertThat(text).as("Canary secret leaked in %s", surface).doesNotContain(canary);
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
