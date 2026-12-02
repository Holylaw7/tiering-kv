package io.tieringkv.webconsole.service;

import com.sun.net.httpserver.HttpServer;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.K8sFederationTarget;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.repository.K8sFederationTargetRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.InstanceCredentialCipher;
import io.tieringkv.webconsole.security.K8sEndpointGuard;
import io.tieringkv.webconsole.support.TestUsers;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sClusterListView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sClusterSummary;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sScaleRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetCreateRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetStatusView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetTestResult;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetUpdateRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetView;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 4 U2（ADR-0380）多 Kubernetes 集群联邦全链路证伪测试：
 * <ul>
 *   <li>Flyway V15 顺号发现与 H2 MODE=MySQL DDL + 唯一约束验证；</li>
 *   <li>方案 A（DB 为权威源 + 库空 env default 兼容 + 多目标旧写路由 Fail-Closed 400）；</li>
 *   <li>AES-256-GCM 密文落库、零明文 Token 泄露、编辑留空保原值、缓存即时驱逐与 Redirect.NEVER；</li>
 *   <li>有界并发扇出故障隔离（健康集群 / 慢超时 / 401 鉴权失败互不拖垮）与严格 ADMIN RBAC。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class K8sFederationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private K8sFederationTargetRepository targetRepository;

    @Autowired
    private K8sTargetClientCache springClientCache;

    @AfterEach
    void cleanup() {
        targetRepository.deleteAll();
        springClientCache.closeAll();
    }

    @Test
    void flywayV15MigrationIsDiscoveredSequentiallyAndExecutesCleanlyOnH2MysqlMode() throws Exception {
        String jdbcUrl = "jdbc:h2:mem:flyway_v15_check;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Flyway flyway = Flyway.configure()
                .dataSource(jdbcUrl, "sa", "")
                .locations("classpath:db/migration")
                .load();
        List<String> versions = Arrays.stream(flyway.info().pending())
                .map(MigrationInfo::getVersion)
                .map(Object::toString)
                .toList();
        assertThat(versions).contains("14", "15");
        assertThat(versions.indexOf("15")).isGreaterThan(versions.indexOf("14"));

        Path sqlPath = Path.of("src", "main", "resources", "db", "migration", "V15__k8s_federation_targets.sql");
        String ddl = Files.readString(sqlPath, StandardCharsets.UTF_8);
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute(ddl);
            st.execute("""
                    INSERT INTO k8s_federation_target
                      (target_key, display_name, region, environment, api_server, namespace,
                       encrypted_token, ca_cert_pem, enabled, created_by, created_at, updated_at)
                    VALUES
                      ('cn-east-prod', '华东生产集群', 'cn-east-1', 'prod', 'https://10.96.0.1:443', 'tiering-kv',
                       'enc:v1:sample', NULL, TRUE, 'admin', CURRENT_TIMESTAMP(3), CURRENT_TIMESTAMP(3))
                    """);
            try (ResultSet rs = st.executeQuery(
                    "SELECT target_key, environment, enabled FROM k8s_federation_target WHERE target_key = 'cn-east-prod'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("target_key")).isEqualTo("cn-east-prod");
                assertThat(rs.getString("environment")).isEqualTo("prod");
                assertThat(rs.getBoolean("enabled")).isTrue();
            }
            // 唯一键约束 uk_k8s_target_key 生效
            assertThatThrownBy(() -> st.execute("""
                    INSERT INTO k8s_federation_target
                      (target_key, display_name, region, environment, api_server, namespace,
                       encrypted_token, ca_cert_pem, enabled, created_by, created_at, updated_at)
                    VALUES
                      ('cn-east-prod', '重复键', 'cn-east-1', 'prod', 'https://10.96.0.2:443', 'tiering-kv',
                       'enc:v1:dup', NULL, TRUE, 'admin', CURRENT_TIMESTAMP(3), CURRENT_TIMESTAMP(3))
                    """)).hasMessageContaining("uk_k8s_target_key");
        }
    }

    @Test
    void concurrentFanoutIsolatesTimeoutAndUnauthorizedTargetsWhileEncryptionAndCacheEvictionHold() throws Exception {
        String secretTokenA = "eyJhbGciOiJSUzI1NiJ9.super-secret-east-token-12345";
        String secretTokenB = "eyJhbGciOiJSUzI1NiJ9.super-secret-unauth-token-99999";

        AtomicReference<String> lastScaledAuth = new AtomicReference<>();
        HttpServer healthyServer = startMockK8sServer(exchange -> {
            if ("PATCH".equals(exchange.getRequestMethod())) {
                lastScaledAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                writeJson(exchange, 200, """
                        {
                          "metadata": {"name": "prod-a", "namespace": "tiering-kv", "generation": 4},
                          "spec": {"metadataReplicas": 1, "storageReplicas": 5, "gatewayReplicas": 2, "image": "ghcr.io/holylaw7/tiering-kv:v6.4.0"},
                          "status": {"phase": "SCALING", "readyMetadata": 1, "readyStorage": 3, "readyGateway": 2}
                        }
                        """);
                return;
            }
            writeJson(exchange, 200, """
                    {
                      "items": [
                        {
                          "metadata": {"name": "prod-a", "namespace": "tiering-kv", "generation": 3},
                          "spec": {"metadataReplicas": 1, "storageReplicas": 3, "gatewayReplicas": 2, "image": "ghcr.io/holylaw7/tiering-kv:v6.4.0"},
                          "status": {"phase": "READY", "readyMetadata": 1, "readyStorage": 3, "readyGateway": 2}
                        },
                        {
                          "metadata": {"name": "prod-b", "namespace": "tiering-kv", "generation": 1},
                          "spec": {"metadataReplicas": 1, "storageReplicas": 2, "gatewayReplicas": 1, "image": "ghcr.io/holylaw7/tiering-kv:v6.4.0"},
                          "status": {"phase": "READY", "readyMetadata": 1, "readyStorage": 2, "readyGateway": 1}
                        }
                      ]
                    }
                    """);
        });

        HttpServer slowServer = startMockK8sServer(exchange -> {
            try {
                Thread.sleep(2500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            writeJson(exchange, 200, "{\"items\":[]}");
        });

        HttpServer unauthAndRedirectServer = startMockK8sServer(exchange -> {
            if (exchange.getRequestURI().getPath().contains("/namespaces/redir-ns/")) {
                exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            // 故意在错误响应体回显令牌，验证服务端脱敏
            writeJson(exchange, 401, "{\"message\":\"Unauthorized token=" + secretTokenB + "\"}");
        });

        ConsoleProperties props = new ConsoleProperties();
        props.getKubernetes().setEnabled(true); // 即使 env=true，方案 A 在 DB 非空时自动隐退 default
        props.getKubernetes().setFanoutTimeoutMs(600);
        props.getKubernetes().setAllowInsecureHttp(true);
        props.getKubernetes().setAllowLoopback(true);

        InstanceCredentialCipher cipher = new InstanceCredentialCipher("unit-test-aes256-master-key-0123456789");
        K8sEndpointGuard guard = new K8sEndpointGuard(props);
        K8sTargetClientCache cache = new K8sTargetClientCache();
        StringBuilder auditTrail = new StringBuilder();
        AuditService audit = mock(AuditService.class);
        doAnswer(inv -> {
            auditTrail.append(inv.getArgument(0, String.class)).append('|')
                    .append(inv.getArgument(1, String.class)).append('|')
                    .append(inv.getArgument(2, String.class)).append('\n');
            return null;
        }).when(audit).record(anyString(), anyString(), anyString(), anyBoolean());

        K8sOperatorBridgeService service = new K8sOperatorBridgeService(
                props, objectMapper, audit, targetRepository, cipher, guard, cache);

        try {
            // 1. 库空 + CONSOLE_K8S_ENABLED=true -> 暴露只读 default 环境变量目标
            List<K8sTargetView> initialTargets = service.listTargets();
            assertThat(initialTargets).hasSize(1);
            assertThat(initialTargets.get(0).targetKey()).isEqualTo("default");
            assertThat(initialTargets.get(0).readOnly()).isTrue();
            assertThat(initialTargets.get(0).source()).isEqualTo("ENV");
            assertThatThrownBy(() -> service.deleteTarget("default"))
                    .isInstanceOf(BusinessException.class);

            // 2. 新增第一个 DB 目标 healthy-east -> 方案 A 自动切为 DB 权威源，default 隐退
            K8sTargetView createdA = service.createTarget(new K8sTargetCreateRequest(
                    "healthy-east", "华东生产", "cn-east-1", "prod",
                    "http://127.0.0.1:" + healthyServer.getAddress().getPort(),
                    "tiering-kv", secretTokenA, null, true));
            assertThat(createdA.targetKey()).isEqualTo("healthy-east");
            assertThat(createdA.hasToken()).isTrue();
            assertThat(createdA.hasCustomCa()).isFalse();
            assertThat(service.listTargets()).extracting(K8sTargetView::targetKey)
                    .containsExactly("healthy-east");

            // 核验数据库落盘为 AES-256-GCM 密文且审计无明文泄露
            K8sFederationTarget storedA = targetRepository.findByTargetKey("healthy-east").orElseThrow();
            assertThat(storedA.getEncryptedToken()).startsWith(InstanceCredentialCipher.PREFIX);
            assertThat(storedA.getEncryptedToken()).doesNotContain(secretTokenA);
            assertThat(auditTrail.toString()).doesNotContain(secretTokenA);

            // 仅 1 个已启用目标时，旧写路由省略 targetKey 自动路由至唯一目标
            K8sClusterSummary scaledSole = service.scaleCluster("prod-a", new K8sScaleRequest(5, 2, null));
            assertThat(scaledSole.storageReplicas()).isEqualTo(5);
            assertThat(scaledSole.targetKey()).isEqualTo("healthy-east");
            assertThat(lastScaledAuth.get()).isEqualTo("Bearer " + secretTokenA);
            assertThat(cache.contains("healthy-east")).isTrue();

            // 3. 新增慢超时目标 slow-west 与 401 目标 unauth-eu
            service.createTarget(new K8sTargetCreateRequest(
                    "slow-west", "美西慢节点", "us-west-2", "staging",
                    "http://127.0.0.1:" + slowServer.getAddress().getPort(),
                    "tiering-kv", "token-slow", null, true));
            service.createTarget(new K8sTargetCreateRequest(
                    "unauth-eu", "欧洲无权集群", "eu-central-1", "prod",
                    "http://127.0.0.1:" + unauthAndRedirectServer.getAddress().getPort(),
                    "tiering-kv", secretTokenB, null, true));

            // 多目标存在时，旧写路由省略 targetKey 必须 Fail-Closed 返回 400（绝不盲猜）
            assertThatThrownBy(() -> service.scaleCluster("prod-a", new K8sScaleRequest(6, null, null)))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("显式指定 targetKey");

            // 指定 targetKey 的新路由照常执行
            K8sClusterSummary scaledTargeted = service.scaleCluster(
                    "healthy-east", "prod-a", new K8sScaleRequest(5, 2, null));
            assertThat(scaledTargeted.targetKey()).isEqualTo("healthy-east");

            // 4. 有界并发扇出故障隔离证伪：总耗时受 600ms 单目标超时封顶，healthy-east 完整返回
            long t0 = System.nanoTime();
            K8sClusterListView aggregated = service.listClusters();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertThat(elapsedMs).isLessThan(2000L);
            assertThat(aggregated.enabled()).isTrue();
            assertThat(aggregated.clusters()).hasSize(2);
            assertThat(aggregated.clusters()).extracting(K8sClusterSummary::name)
                    .containsExactly("prod-a", "prod-b");
            assertThat(aggregated.clusters()).allSatisfy(c -> {
                assertThat(c.targetKey()).isEqualTo("healthy-east");
                assertThat(c.region()).isEqualTo("cn-east-1");
            });
            assertThat(aggregated.targetStatuses()).hasSize(3);

            K8sTargetStatusView stHealthy = aggregated.targetStatuses().get(0);
            K8sTargetStatusView stSlow = aggregated.targetStatuses().get(1);
            K8sTargetStatusView stUnauth = aggregated.targetStatuses().get(2);
            assertThat(stHealthy.reachable()).isTrue();
            assertThat(stHealthy.clusterCount()).isEqualTo(2);
            assertThat(stSlow.reachable()).isFalse();
            assertThat(stSlow.error()).contains("超时");
            assertThat(stUnauth.reachable()).isFalse();
            assertThat(stUnauth.error()).contains("401").doesNotContain(secretTokenB);

            // 5. 主动连通性探测 + 302 重定向防 SSRF（Redirect.NEVER）
            K8sTargetTestResult okProbe = service.testTarget("healthy-east");
            assertThat(okProbe.reachable()).isTrue();
            assertThat(okProbe.clusterCount()).isEqualTo(2);
            assertThat(okProbe.httpStatus()).isEqualTo(200);

            K8sTargetTestResult failProbe = service.testTarget("unauth-eu");
            assertThat(failProbe.reachable()).isFalse();
            assertThat(failProbe.httpStatus()).isEqualTo(401);
            assertThat(failProbe.error()).doesNotContain(secretTokenB);

            // 更新目标：Token 留空保留原加密凭据，且立刻驱逐 HttpClient 缓存；同时验证 302 不跟随跳转
            assertThat(cache.contains("unauth-eu")).isTrue();
            service.updateTarget("unauth-eu", new K8sTargetUpdateRequest(
                    "欧洲重定向探测", "eu-central-1", "prod",
                    "http://127.0.0.1:" + unauthAndRedirectServer.getAddress().getPort(),
                    "redir-ns", "", null, false, true));
            assertThat(cache.contains("unauth-eu")).isFalse();
            assertThat(targetRepository.findByTargetKey("unauth-eu").orElseThrow().getEncryptedToken())
                    .startsWith(InstanceCredentialCipher.PREFIX);

            K8sTargetTestResult redirectProbe = service.testTarget("unauth-eu");
            assertThat(redirectProbe.reachable()).isFalse();
            assertThat(redirectProbe.httpStatus()).isEqualTo(302);

            // 删除目标后立刻驱逐缓存
            assertThat(cache.contains("unauth-eu")).isTrue();
            service.deleteTarget("unauth-eu");
            assertThat(cache.contains("unauth-eu")).isFalse();
        } finally {
            service.shutdown();
            healthyServer.stop(0);
            slowServer.stop(0);
            unauthAndRedirectServer.stop(0);
        }
    }

    @Test
    void federationCrudAndTestEndpointsEnforceAdminRbacAndSsrfValidationOverMockMvc() throws Exception {
        TestUsers.ensure(userRepository, passwordEncoder, "admin", "admin123", Role.ADMIN);
        TestUsers.ensure(userRepository, passwordEncoder, "ops", "ops123", Role.OPS);
        TestUsers.ensure(userRepository, passwordEncoder, "viewer", "viewer123", Role.VIEWER);

        String adminToken = login("admin", "admin123");
        String opsToken = login("ops", "ops123");
        String viewerToken = login("viewer", "viewer123");

        String createVpcJson = """
                {
                  "targetKey": "vpc-prod-east",
                  "displayName": "华东 VPC 集群",
                  "region": "cn-east-1",
                  "environment": "prod",
                  "apiServer": "https://10.96.0.1:443",
                  "namespace": "tiering-kv",
                  "bearerToken": "secret-sa-jwt-never-echoed",
                  "enabled": true
                }
                """;

        // OPS 与 VIEWER 禁止创建/编辑/删除/探测目标（仅 ADMIN）
        mockMvc.perform(post("/api/v1/cluster/k8s/targets")
                        .header("Authorization", "Bearer " + opsToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createVpcJson))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/cluster/k8s/targets")
                        .header("Authorization", "Bearer " + viewerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createVpcJson))
                .andExpect(status().isForbidden());

        // ADMIN 创建 VPC 私网 HTTPS 目标成功，且返回体绝不包含明文 Token
        String createdResp = mockMvc.perform(post("/api/v1/cluster/k8s/targets")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createVpcJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targetKey").value("vpc-prod-east"))
                .andExpect(jsonPath("$.data.hasToken").value(true))
                .andExpect(jsonPath("$.data.source").value("DB"))
                .andReturn().getResponse().getContentAsString();
        assertThat(createdResp).doesNotContain("secret-sa-jwt-never-echoed");

        // SSRF 拦截：云元数据 / 环回 / 非 HTTPS / 非法 CA PEM 均返回 400
        String imdsJson = createVpcJson.replace("vpc-prod-east", "evil-imds")
                .replace("https://10.96.0.1:443", "https://169.254.169.254");
        mockMvc.perform(post("/api/v1/cluster/k8s/targets")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(imdsJson))
                .andExpect(status().isBadRequest());

        String loopbackJson = createVpcJson.replace("vpc-prod-east", "evil-loop")
                .replace("https://10.96.0.1:443", "https://127.0.0.1:6443");
        mockMvc.perform(post("/api/v1/cluster/k8s/targets")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loopbackJson))
                .andExpect(status().isBadRequest());

        String badCaJson = """
                {
                  "targetKey": "bad-ca-target",
                  "displayName": "Bad CA",
                  "apiServer": "https://10.96.0.2:443",
                  "namespace": "tiering-kv",
                  "bearerToken": "tok",
                  "caCertPem": "-----BEGIN CERTIFICATE-----NOT_VALID-----END CERTIFICATE-----"
                }
                """;
        mockMvc.perform(post("/api/v1/cluster/k8s/targets")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badCaJson))
                .andExpect(status().isBadRequest());

        // VIEWER 可只读查看目标列表（无明文 Token），但禁止执行连通性探测与删除
        String listResp = mockMvc.perform(get("/api/v1/cluster/k8s/targets")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].targetKey").value("vpc-prod-east"))
                .andReturn().getResponse().getContentAsString();
        assertThat(listResp).doesNotContain("secret-sa-jwt-never-echoed");

        mockMvc.perform(post("/api/v1/cluster/k8s/targets/vpc-prod-east/test")
                        .header("Authorization", "Bearer " + opsToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/v1/cluster/k8s/targets/vpc-prod-east")
                        .header("Authorization", "Bearer " + opsToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\":\"x\",\"apiServer\":\"https://10.96.0.1:443\",\"namespace\":\"tiering-kv\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/cluster/k8s/targets/vpc-prod-east")
                        .header("Authorization", "Bearer " + opsToken))
                .andExpect(status().isForbidden());

        // ADMIN 删除成功
        mockMvc.perform(delete("/api/v1/cluster/k8s/targets/vpc-prod-east")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("data").path("token").asString();
    }

    private static HttpServer startMockK8sServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/apis/tieringkv.io/v1/", handler);
        server.start();
        return server;
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
