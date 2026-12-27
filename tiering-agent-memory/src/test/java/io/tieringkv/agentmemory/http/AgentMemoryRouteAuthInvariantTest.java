package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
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
        }
    }

    @Test
    void sourceInvariantLocksEveryMemoryRouteToAuthenticateAndPrincipalTenantId() throws Exception {
        Path serverSource = Files.exists(Path.of("src/main/java/io/tieringkv/agentmemory/http/HttpMemoryServer.java"))
                ? Path.of("src/main/java/io/tieringkv/agentmemory/http/HttpMemoryServer.java")
                : Path.of("tiering-agent-memory/src/main/java/io/tieringkv/agentmemory/http/HttpMemoryServer.java");
        assertThat(serverSource).exists();

        String src = Files.readString(serverSource, StandardCharsets.UTF_8);
        int dispatchStart = src.indexOf("private void dispatch(");
        int authStart = src.indexOf("private TokenPrincipal authenticate(");
        assertThat(dispatchStart).isPositive();
        assertThat(authStart).isGreaterThan(dispatchStart);

        String dispatchBody = src.substring(dispatchStart, authStart);
        // 枚举 dispatch 内所有 /v1/ 路径字面量
        Matcher pathMatcher = Pattern.compile("\"(/v1/[^\"]+)\"").matcher(dispatchBody);
        List<String> routeLiterals = new java.util.ArrayList<>();
        while (pathMatcher.find()) {
            routeLiterals.add(pathMatcher.group(1));
        }
        assertThat(routeLiterals).containsExactlyInAnyOrder(
                "/v1/healthz",
                "/v1/memory/records",
                "/v1/memory/batch",
                "/v1/memory/search",
                "/v1/memory/stats",
                "/v1/memory/records/",
                "/v1/memory/sessions/"
        );

        // 7 个数据面分支（records POST、batch POST、search POST、stats GET、records/{id} GET/DELETE、sessions POST、sessions GET）
        // 必须逐一调用 authenticate(exchange) 与 checkQueryTenantNotOverridden
        int authCalls = dispatchBody.split("authenticate\\(exchange\\)", -1).length - 1;
        int tenantChecks = dispatchBody.split("checkQueryTenantNotOverridden\\(", -1).length - 1;
        assertThat(authCalls).isEqualTo(7);
        assertThat(tenantChecks).isEqualTo(7);

        // 禁止把 query 中的 tenant_id 直接作为权威租户传给 store 或 createValidatedScope
        assertThat(dispatchBody).doesNotContain("firstParam(query, \"tenant_id\")");
        assertThat(dispatchBody).contains("principal.tenantId()");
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
