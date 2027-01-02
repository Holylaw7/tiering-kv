package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenPrincipal;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.mcp.McpHttpHandler;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code tiering-agent-memory} 路由鉴权与租户隔离不变量门禁：
 * <ul>
 *   <li>行为矩阵覆盖全部 8 条受保护数据面路由：缺失/错误 token 必返 401；query/body/batch-item 伪造异租户 {@code tenant_id} 必返 403；
 *       省略 {@code tenant_id} 时强制从 {@code TokenPrincipal} 解析且跨租户完全不可见；</li>
 *   <li>静态源码门禁校验 {@link HttpMemoryServer} 仅 {@code /v1/healthz} 免鉴权，全部 {@code /v1/memory} 路由分支必调 {@code authenticate(exchange)}
 *       且不将用户输入直接赋作 {@code tenantId}。</li>
 * </ul>
 */
class AgentMemoryRouteAuthInvariantTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void allEightProtectedDataPlaneRoutesEnforceAuthAndResolveTenantFromTokenPrincipal(@TempDir Path dir)
            throws Exception {
        String tokenA = "tok-inv-tenant-a-001";
        String tokenB = "tok-inv-tenant-b-002";
        Path tokensFile = dir.resolve("tokens.json");
        Files.writeString(tokensFile, """
                {
                  "tokens": [
                    {"token": "%s", "tenant": "tenant-a", "agents": ["*"]},
                    {"token": "%s", "tenant": "tenant-b", "agents": ["*"]}
                  ]
                }
                """.formatted(tokenA, tokenB), StandardCharsets.UTF_8);

        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokensFile, null,
                16L << 20, 10_000, 1_000,
                2, 32, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokensFile);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();

            // /v1/healthz 为唯一公开端点
            assertThat(send("GET", base + "/v1/healthz", null, null).statusCode()).isEqualTo(200);

            record RouteCase(String method, String path, String body, String forgedTenantPath, String forgedTenantBody) {
            }

            List<RouteCase> protectedRoutes = List.of(
                    new RouteCase(
                            "POST", "/v1/memory/records",
                            "{\"id\":\"r-auth-1\",\"agent_id\":\"ag1\",\"kind\":\"semantic\",\"text\":\"hello\",\"embedding\":[1.0,0.0]}",
                            "/v1/memory/records?tenant_id=tenant-b",
                            "{\"tenant_id\":\"tenant-b\",\"id\":\"r-x\",\"agent_id\":\"ag1\",\"kind\":\"semantic\",\"text\":\"x\"}"),
                    new RouteCase(
                            "POST", "/v1/memory/batch",
                            "{\"atomic\":false,\"records\":[{\"id\":\"r-auth-2\",\"agent_id\":\"ag1\",\"kind\":\"semantic\",\"text\":\"b\",\"embedding\":[0.9,0.1]}]}",
                            "/v1/memory/batch?tenant_id=tenant-b",
                            "{\"tenant_id\":\"tenant-b\",\"atomic\":false,\"records\":[{\"id\":\"b1\",\"agent_id\":\"ag1\",\"kind\":\"semantic\",\"text\":\"b\"}]}"),
                    new RouteCase(
                            "POST", "/v1/memory/search",
                            "{\"agent_id\":\"ag1\",\"query_embedding\":[1.0,0.0],\"top_k\":5}",
                            "/v1/memory/search?tenant_id=tenant-b",
                            "{\"tenant_id\":\"tenant-b\",\"agent_id\":\"ag1\",\"query_embedding\":[1.0,0.0],\"top_k\":5}"),
                    new RouteCase(
                            "GET", "/v1/memory/stats?agent_id=ag1", null,
                            "/v1/memory/stats?agent_id=ag1&tenant_id=tenant-b", null),
                    new RouteCase(
                            "GET", "/v1/memory/records/r-auth-1?agent_id=ag1", null,
                            "/v1/memory/records/r-auth-1?agent_id=ag1&tenant_id=tenant-b", null),
                    new RouteCase(
                            "POST", "/v1/memory/sessions/s-auth-1/events",
                            "{\"agent_id\":\"ag1\",\"event\":{\"msg\":\"ev1\"}}",
                            "/v1/memory/sessions/s-auth-1/events?tenant_id=tenant-b",
                            "{\"tenant_id\":\"tenant-b\",\"agent_id\":\"ag1\",\"event\":{\"msg\":\"ev1\"}}"),
                    new RouteCase(
                            "GET", "/v1/memory/sessions/s-auth-1/events?agent_id=ag1", null,
                            "/v1/memory/sessions/s-auth-1/events?agent_id=ag1&tenant_id=tenant-b", null),
                    new RouteCase(
                            "DELETE", "/v1/memory/records/r-auth-1?agent_id=ag1", null,
                            "/v1/memory/records/r-auth-1?agent_id=ag1&tenant_id=tenant-b", null)
            );

            for (RouteCase rc : protectedRoutes) {
                // 1. 缺失 token -> 401
                assertThat(send(rc.method(), base + rc.path(), null, rc.body()).statusCode())
                        .as("无 token 访问 %s %s 必须返回 401", rc.method(), rc.path())
                        .isEqualTo(401);
                // 2. 错误 token -> 401
                assertThat(send(rc.method(), base + rc.path(), "invalid-token", rc.body()).statusCode())
                        .as("错误 token 访问 %s %s 必须返回 401", rc.method(), rc.path())
                        .isEqualTo(401);
                // 3. Query 伪造异租户 tenant_id -> 403
                assertThat(send(rc.method(), base + rc.forgedTenantPath(), tokenA, rc.body()).statusCode())
                        .as("Query 伪造 tenant_id 访问 %s %s 必须返回 403", rc.method(), rc.forgedTenantPath())
                        .isEqualTo(403);
                // 4. Body 伪造异租户 tenant_id -> 403
                if (rc.forgedTenantBody() != null) {
                    assertThat(send(rc.method(), base + rc.path(), tokenA, rc.forgedTenantBody()).statusCode())
                            .as("Body 伪造 tenant_id 访问 %s %s 必须返回 403", rc.method(), rc.path())
                            .isEqualTo(403);
                }
                // 5. 省略 tenant_id 使用合法 tokenA 放行（归属 tenant-a）
                int okStatus = send(rc.method(), base + rc.path(), tokenA, rc.body()).statusCode();
                assertThat(okStatus)
                        .as("合法 tokenA 省略 tenant_id 访问 %s %s 应成功", rc.method(), rc.path())
                        .isIn(200, 201);
            }

            // 6. Batch 单条 item 伪造 tenant_id 也必须返回逐项 403
            HttpResponse<String> batchItemForged = send("POST", base + "/v1/memory/batch", tokenA,
                    "{\"atomic\":false,\"records\":[{\"tenant_id\":\"tenant-b\",\"id\":\"b-forged\","
                            + "\"agent_id\":\"ag1\",\"kind\":\"semantic\",\"text\":\"x\"}]}");
            assertThat(batchItemForged.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(batchItemForged.body()).path("results").get(0).path("status").asInt())
                    .isEqualTo(403);

            // 7. 租户 B 不可见租户 A 刚写入的记录与事件（r-auth-2 与 s-auth-1）
            assertThat(send("GET", base + "/v1/memory/records/r-auth-2?agent_id=ag1", tokenB, null).statusCode())
                    .isEqualTo(404);
            JsonNode searchB = MAPPER.readTree(send("POST", base + "/v1/memory/search", tokenB,
                    "{\"agent_id\":\"ag1\",\"query_embedding\":[0.9,0.1],\"top_k\":5}").body());
            assertThat(searchB.path("items")).isEmpty();
            JsonNode eventsB = MAPPER.readTree(send("GET",
                    base + "/v1/memory/sessions/s-auth-1/events?agent_id=ag1", tokenB, null).body());
            assertThat(eventsB.path("items")).isEmpty();

            // 8. PR #10 增量动态门禁：POST /v1/memory/consolidate 完整 401/403/隔离矩阵
            String consBody = "{\"agent_id\":\"ag1\",\"dry_run\":true}";
            assertThat(send("POST", base + "/v1/memory/consolidate", null, consBody).statusCode()).isEqualTo(401);
            assertThat(send("POST", base + "/v1/memory/consolidate", "invalid-token", consBody).statusCode()).isEqualTo(401);
            assertThat(send("POST", base + "/v1/memory/consolidate?tenant_id=tenant-b", tokenA, consBody).statusCode()).isEqualTo(403);
            assertThat(send("POST", base + "/v1/memory/consolidate", tokenA,
                    "{\"tenant_id\":\"tenant-b\",\"agent_id\":\"ag1\",\"dry_run\":true}").statusCode()).isEqualTo(403);
            assertThat(send("POST", base + "/v1/memory/consolidate", tokenA, consBody).statusCode()).isEqualTo(200);

            // 9. PR #10 增量动态门禁：POST /mcp 完整 401/403/405/406/415 与工具参数禁 tenant_id 矩阵
            String mcpInit = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}";
            String mcpPutA = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_put\","
                    + "\"arguments\":{\"id\":\"r-mcp-a\",\"agent_id\":\"ag1\",\"kind\":\"semantic\",\"text\":\"mcp secret a\",\"embedding\":[1.0,0.0]}}}";
            String mcpForgedArgTenant = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_stats\","
                    + "\"arguments\":{\"tenant_id\":\"tenant-b\",\"agent_id\":\"ag1\"}}}";
            String mcpOwnArgTenant = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_stats\","
                    + "\"arguments\":{\"tenant_id\":\"tenant-a\",\"agent_id\":\"ag1\"}}}";

            assertThat(send("POST", base + "/mcp", null, mcpInit).statusCode()).isEqualTo(401);
            assertThat(send("POST", base + "/mcp", "invalid-token", mcpInit).statusCode()).isEqualTo(401);
            assertThat(send("POST", base + "/mcp?tenant_id=tenant-b", tokenA, mcpInit).statusCode()).isEqualTo(403);
            assertThat(send("POST", base + "/mcp", tokenA, mcpForgedArgTenant).statusCode()).isEqualTo(403);
            assertThat(send("POST", base + "/mcp", tokenA, mcpOwnArgTenant).statusCode()).isEqualTo(403);

            // GET /mcp -> 405 Allow: POST; 非 loopback Origin -> 403; 非 JSON Content-Type -> 415; SSE-only Accept -> 406
            HttpResponse<String> mcpGet = send("GET", base + "/mcp", tokenA, null);
            assertThat(mcpGet.statusCode()).isEqualTo(405);
            assertThat(mcpGet.headers().firstValue("Allow")).contains("POST");
            assertThat(sendWithHeaders(base + "/mcp", tokenA, mcpInit, "https://evil.example.com", "application/json", "application/json").statusCode())
                    .isEqualTo(403);
            assertThat(sendWithHeaders(base + "/mcp", tokenA, mcpInit, null, "text/plain", "application/json").statusCode())
                    .isEqualTo(415);
            assertThat(sendWithHeaders(base + "/mcp", tokenA, mcpInit, null, "application/json", "text/event-stream").statusCode())
                    .isEqualTo(406);

            // 合法 tokenA 经 /mcp 写入后，租户 B 经 /mcp 与 /v1 均完全不可见
            assertThat(send("POST", base + "/mcp", tokenA, mcpPutA).statusCode()).isEqualTo(200);
            HttpResponse<String> mcpSearchB = send("POST", base + "/mcp", tokenB,
                    "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\","
                            + "\"arguments\":{\"agent_id\":\"ag1\",\"query_embedding\":[1.0,0.0],\"top_k\":5}}}");
            assertThat(mcpSearchB.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(mcpSearchB.body()).path("result").path("structuredContent").path("items")).isEmpty();
        }
    }

    @Test
    void sourceInvariantLocksEveryMemoryRouteToAuthenticateAndPrincipalTenantId() throws Exception {
        // 1. 反射锁定 HttpMemoryServer.ROUTES 唯一事实源：仅 /v1/healthz 公开，其余 8 路由一律 BEARER_PRINCIPAL
        List<HttpMemoryServer.RouteSpec> publicRoutes = HttpMemoryServer.ROUTES.stream()
                .filter(r -> r.auth() == HttpMemoryServer.RouteAuth.PUBLIC)
                .toList();
        assertThat(publicRoutes).extracting(HttpMemoryServer.RouteSpec::pathPattern)
                .containsExactly("/v1/healthz");

        List<HttpMemoryServer.RouteSpec> protectedSpecs = HttpMemoryServer.ROUTES.stream()
                .filter(r -> r.auth() == HttpMemoryServer.RouteAuth.BEARER_PRINCIPAL)
                .toList();
        assertThat(protectedSpecs).extracting(HttpMemoryServer.RouteSpec::pathPattern)
                .containsExactlyInAnyOrder(
                        "/v1/memory/records",
                        "/v1/memory/batch",
                        "/v1/memory/search",
                        "/v1/memory/stats",
                        "/v1/memory/consolidate",
                        "/v1/memory/records/",
                        "/v1/memory/sessions/",
                        "/mcp"
                );

        // 2. 双文件静态源码门禁：HttpMemoryServer.java + McpHttpHandler.java
        Path serverSource = resolveSource("src/main/java/io/tieringkv/agentmemory/http/HttpMemoryServer.java");
        Path mcpSource = resolveSource("src/main/java/io/tieringkv/agentmemory/mcp/McpHttpHandler.java");
        assertThat(serverSource).exists();
        assertThat(mcpSource).exists();

        String serverSrc = Files.readString(serverSource, StandardCharsets.UTF_8);
        String mcpSrc = Files.readString(mcpSource, StandardCharsets.UTF_8);

        // HttpMemoryServer 全部 /v1/ 与 /mcp 路径字面量必须全部且仅在 ROUTES 中声明（零旁路影子路由）
        int routesStart = serverSrc.indexOf("public static final List<RouteSpec> ROUTES");
        int dispatchStart = serverSrc.indexOf("private void dispatch(");
        int authStart = serverSrc.indexOf("private TokenPrincipal authenticate(");
        assertThat(routesStart).isPositive();
        assertThat(dispatchStart).isGreaterThan(routesStart);
        assertThat(authStart).isGreaterThan(dispatchStart);

        String afterRoutes = serverSrc.substring(dispatchStart, authStart);
        Matcher shadowMatcher = Pattern.compile("\"(/v1/[^\"]+|/mcp[^\"]*)\"").matcher(afterRoutes);
        List<String> shadowPaths = new ArrayList<>();
        while (shadowMatcher.find()) {
            shadowPaths.add(shadowMatcher.group(1));
        }
        assertThat(shadowPaths)
                .as("HttpMemoryServer.dispatch 及其处理方法内严禁硬编码旁路路由字面量，全部须归口 ROUTES")
                .isEmpty();

        // dispatch 统一前置门禁必须调用 authenticate(exchange) 与 checkQueryTenantNotOverridden
        int dispatchEnd = serverSrc.indexOf("private static RouteSpec matchRoute(");
        String dispatchOnly = serverSrc.substring(dispatchStart, dispatchEnd);
        assertThat(dispatchOnly).contains("authenticate(exchange)");
        assertThat(dispatchOnly).contains("checkQueryTenantNotOverridden(query, principal.tenantId())");
        assertThat(dispatchOnly.indexOf("authenticate(exchange)"))
                .as("authenticate(exchange) 必须位于 switch (matched.id()) 分发之前")
                .isLessThan(dispatchOnly.indexOf("switch (matched.id())"));

        // 两文件均严禁将用户输入 tenant_id 直接作权威租户，且均强绑 principal.tenantId()
        assertThat(serverSrc).doesNotContain("firstParam(query, \"tenant_id\")");
        assertThat(mcpSrc).doesNotContain("firstParam(query, \"tenant_id\")");
        assertThat(serverSrc).contains("principal.tenantId()");
        assertThat(mcpSrc).contains("principal.tenantId()");
        assertThat(mcpSrc).as("McpHttpHandler 绝不得接入 SlowLog").doesNotContain("SlowLog");

        // 3. 反射锁定 McpHttpHandler.handlePost 强类型要求 TokenPrincipal 入口参数
        Method handlePost = Arrays.stream(McpHttpHandler.class.getDeclaredMethods())
                .filter(m -> "handlePost".equals(m.getName()))
                .findFirst()
                .orElseThrow();
        assertThat(Arrays.asList(handlePost.getParameterTypes())).contains(TokenPrincipal.class);
    }

    private static Path resolveSource(String relFromModule) {
        Path direct = Path.of(relFromModule);
        return Files.exists(direct) ? direct : Path.of("tiering-agent-memory").resolve(relFromModule);
    }

    private static HttpResponse<String> sendWithHeaders(
            String url, String token, String body, String origin, String contentType, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (origin != null) {
            b.header("Origin", origin);
        }
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        if (accept != null) {
            b.header("Accept", accept);
        }
        b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
