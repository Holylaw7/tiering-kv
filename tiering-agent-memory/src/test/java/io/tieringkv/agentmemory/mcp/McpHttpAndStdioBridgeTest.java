package io.tieringkv.agentmemory.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.http.HttpMemoryServer;
import io.tieringkv.agentmemory.index.IndexMode;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S6 MCP Streamable HTTP（8 工具全覆盖 + 护栏 3 全响应 ≤ 32 KiB）与 {@link McpStdioBridge} 薄代理门禁。
 */
class McpHttpAndStdioBridgeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void mcpHttpCoversAllEightToolsNegotiationHeadersAnd32KiBGuardrail(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-mcp-e2e\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000, 2, 32, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true)
                .withMvp2Options(IndexMode.EXACT, 256, 2048, true, true, Set.of("https://trusted.local.test"));

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String url = "http://127.0.0.1:" + server.boundPort() + "/mcp";

            // 1. initialize：支持 2025-03-26 与 2025-06-18 头协商，放行配置白名单 Origin 与 loopback Origin
            HttpResponse<String> init1 = postMcp(url, "tok-mcp-e2e", "http://127.0.0.1:3000", "2025-03-26",
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}");
            assertThat(init1.statusCode()).isEqualTo(200);
            assertThat(init1.headers().firstValue(McpProtocol.HEADER_PROTOCOL_VERSION)).contains("2025-03-26");
            assertThat(MAPPER.readTree(init1.body()).path("result").path("protocolVersion").asText())
                    .isEqualTo("2025-03-26");

            HttpResponse<String> init2 = postMcp(url, "tok-mcp-e2e", "https://trusted.local.test", "2025-06-18",
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}");
            assertThat(init2.statusCode()).isEqualTo(200);
            assertThat(init2.headers().firstValue(McpProtocol.HEADER_PROTOCOL_VERSION)).contains("2025-06-18");
            assertThat(MAPPER.readTree(init2.body()).path("result").path("protocolVersion").asText())
                    .isEqualTo("2025-06-18");

            // 2. notifications/initialized -> 202 空响应体；ping -> 200
            HttpResponse<String> notif = postMcp(url, "tok-mcp-e2e", null, "2025-03-26",
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            assertThat(notif.statusCode()).isEqualTo(202);
            assertThat(notif.body()).isEmpty();
            assertThat(postMcp(url, "tok-mcp-e2e", null, null,
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}").statusCode()).isEqualTo(200);

            // 3. tools/list：精确暴露全部 8 工具、Schema 无 tenant_id、响应严格 <= 32 KiB
            HttpResponse<String> listResp = postMcp(url, "tok-mcp-e2e", null, null,
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}");
            assertThat(listResp.statusCode()).isEqualTo(200);
            assertThat(listResp.body().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1024);
            JsonNode toolsNode = MAPPER.readTree(listResp.body()).path("result").path("tools");
            List<String> toolNames = new ArrayList<>();
            for (JsonNode t : toolsNode) {
                toolNames.add(t.path("name").asText());
                assertThat(t.path("inputSchema").path("properties").has("tenant_id")).isFalse();
            }
            assertThat(toolNames).containsExactlyElementsOf(McpProtocol.ALL_TOOLS);

            // 4. 全 8 工具端到端往返：put x2 -> get -> search -> stats -> consolidate -> delete -> append_event -> recent_events
            JsonNode put1 = callTool(url, "tok-mcp-e2e", 10, McpProtocol.TOOL_PUT,
                    "{\"id\":\"m1\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"hello mcp\",\"embedding\":[1.0,0.0],\"importance\":0.4}");
            assertThat(put1.path("isError").asBoolean()).isFalse();
            assertThat(put1.path("structuredContent").path("id").asText()).isEqualTo("m1");

            callTool(url, "tok-mcp-e2e", 11, McpProtocol.TOOL_PUT,
                    "{\"id\":\"m2\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"  hello   mcp  \",\"embedding\":[1.0,0.0],\"importance\":0.9}");

            JsonNode got = callTool(url, "tok-mcp-e2e", 12, McpProtocol.TOOL_GET,
                    "{\"id\":\"m1\",\"agent_id\":\"a0\"}");
            assertThat(got.path("structuredContent").path("text").asText()).isEqualTo("hello mcp");

            // 护栏 3：memory_get include_embedding=true 拒绝（结构化 isError=true，零 500，<= 32 KiB）
            JsonNode getWithEmb = callTool(url, "tok-mcp-e2e", 13, McpProtocol.TOOL_GET,
                    "{\"id\":\"m1\",\"agent_id\":\"a0\",\"include_embedding\":true}");
            assertThat(getWithEmb.path("isError").asBoolean()).isTrue();

            // 护栏 3：大正文（8,000 字符）memory_get 最终完整 JSON-RPC 响应仍严格 <= 32 KiB
            String bigText = "B".repeat(8_000);
            callTool(url, "tok-mcp-e2e", 14, McpProtocol.TOOL_PUT,
                    "{\"id\":\"m-big\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"" + bigText + "\"}");
            HttpResponse<String> bigGetResp = postMcp(url, "tok-mcp-e2e", null, null,
                    "{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_get\","
                            + "\"arguments\":{\"id\":\"m-big\",\"agent_id\":\"a0\"}}}");
            assertThat(bigGetResp.statusCode()).isEqualTo(200);
            assertThat(bigGetResp.body().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1024);

            JsonNode search = callTool(url, "tok-mcp-e2e", 16, McpProtocol.TOOL_SEARCH,
                    "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5}");
            assertThat(search.path("structuredContent").path("items")).hasSize(2);

            JsonNode stats = callTool(url, "tok-mcp-e2e", 17, McpProtocol.TOOL_STATS, "{}");
            assertThat(stats.path("structuredContent").path("records").asLong()).isEqualTo(3L);
            assertThat(stats.path("structuredContent").path("consolidate").path("supported").asBoolean()).isTrue();

            JsonNode cons = callTool(url, "tok-mcp-e2e", 18, McpProtocol.TOOL_CONSOLIDATE,
                    "{\"agent_id\":\"a0\",\"dry_run\":false}");
            assertThat(cons.path("structuredContent").path("deleted_records").asInt()).isEqualTo(1);

            JsonNode del = callTool(url, "tok-mcp-e2e", 19, McpProtocol.TOOL_DELETE,
                    "{\"id\":\"m-big\",\"agent_id\":\"a0\"}");
            assertThat(del.path("structuredContent").path("deleted").asInt()).isEqualTo(1);

            JsonNode appEv = callTool(url, "tok-mcp-e2e", 20, McpProtocol.TOOL_APPEND_EVENT,
                    "{\"agent_id\":\"a0\",\"session_id\":\"s1\",\"event\":{\"role\":\"user\",\"msg\":\"hi\"}}");
            assertThat(appEv.path("structuredContent").path("event_id").asText()).isNotBlank();

            JsonNode recEv = callTool(url, "tok-mcp-e2e", 21, McpProtocol.TOOL_RECENT_EVENTS,
                    "{\"agent_id\":\"a0\",\"session_id\":\"s1\",\"limit\":10}");
            assertThat(recEv.path("structuredContent").path("items")).hasSize(1);

            // 5. McpStdioBridge 薄代理往返 + 安全护栏（禁 --token、禁非 loopback URL）
            Path singleTokFile = dir.resolve("bridge.token");
            Files.writeString(singleTokFile, "tok-mcp-e2e\n", StandardCharsets.UTF_8);

            assertThatThrownBy(() -> McpStdioBridge.parseOptions(
                    new String[]{"--url", url, "--token", "secret-cli"}, k -> null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("secret-cli");
            assertThatThrownBy(() -> McpStdioBridge.parseOptions(
                    new String[]{"--url", "http://example.com:8080/mcp"}, k -> "tok-mcp-e2e"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("loopback");

            McpStdioBridge.BridgeOptions fromEnv = McpStdioBridge.parseOptions(
                    new String[]{"--url", url}, Map.of(McpStdioBridge.ENV_TOKEN, "tok-mcp-e2e")::get);
            McpStdioBridge.BridgeOptions fromFile = McpStdioBridge.parseOptions(
                    new String[]{"--url=" + url, "--token-file=" + singleTokFile}, k -> null);
            assertThat(fromEnv.bearerToken()).isEqualTo("tok-mcp-e2e");
            assertThat(fromFile.bearerToken()).isEqualTo("tok-mcp-e2e");

            McpStdioBridge bridge = new McpStdioBridge(fromFile.endpointUri(), fromFile.bearerToken(), 5_000L);
            String ndjson = "{\"jsonrpc\":\"2.0\",\"id\":101,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}\n"
                    + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n"
                    + "{\"jsonrpc\":\"2.0\",\"id\":102,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_stats\",\"arguments\":{\"agent_id\":\"a0\"}}}\n";
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            bridge.runLoop(
                    new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                    new PrintStream(errBuf, true, StandardCharsets.UTF_8));

            assertThat(errBuf.toString(StandardCharsets.UTF_8)).isEmpty();
            String[] lines = outBuf.toString(StandardCharsets.UTF_8).trim().split("\\R");
            assertThat(lines).hasSize(2);
            assertThat(MAPPER.readTree(lines[0]).path("id").asInt()).isEqualTo(101);
            assertThat(MAPPER.readTree(lines[1]).path("id").asInt()).isEqualTo(102);
            assertThat(MAPPER.readTree(lines[1]).path("result").path("structuredContent").path("records").asLong())
                    .isEqualTo(1L);
        }
    }

    @Test
    void mcpDisabledReturns404(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-off\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                8L << 20, 10_000, 1_000, 2, 16, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true)
                .withMvp2Options(IndexMode.EXACT, 256, 2048, true, false, Set.of());

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String url = "http://127.0.0.1:" + server.boundPort() + "/mcp";
            assertThat(postMcp(url, "tok-off", null, null,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").statusCode()).isEqualTo(404);
        }
    }

    private static JsonNode callTool(String url, String token, int id, String name, String argsJson) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + name + "\",\"arguments\":" + argsJson + "}}";
        HttpResponse<String> resp = postMcp(url, token, null, "2025-03-26", body);
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1024);
        return MAPPER.readTree(resp.body()).path("result");
    }

    private static HttpResponse<String> postMcp(
            String url, String token, String origin, String protoVer, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json");
        if (origin != null) {
            b.header("Origin", origin);
        }
        if (protoVer != null) {
            b.header(McpProtocol.HEADER_PROTOCOL_VERSION, protoVer);
        }
        b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
