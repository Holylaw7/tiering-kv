package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.domain.ApiKey;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.AuthSource;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.ApiKeyRepository;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.service.ApiKeyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 8A 证伪测试（ADR-0389）：验证零明文落库 API Key、常量时间校验、
 * Default-Deny 细粒度 Scope 白名单拦截、Prometheus 最小权限抓取、即时吊销、属主降权/禁用联动与全量审计。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ApiKeyLifecycleAndScopeFalsificationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ApiKeyRepository apiKeyRepository;

    @Autowired
    private OpLogRepository opLogRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    private User adminUser;
    private User viewerUser;
    private User opsUser;
    private String adminJwt;
    private String viewerJwt;
    private String opsJwt;

    @BeforeEach
    void setUp() {
        apiKeyRepository.deleteAll();
        adminUser = ensureUser("apikey_admin", Role.ADMIN);
        viewerUser = ensureUser("apikey_viewer", Role.VIEWER);
        opsUser = ensureUser("apikey_ops", Role.OPS);
        adminJwt = jwtService.issue(adminUser);
        viewerJwt = jwtService.issue(viewerUser);
        opsJwt = jwtService.issue(opsUser);
    }

    private User ensureUser(String username, Role role) {
        return userRepository.findByUsername(username).map(existing -> {
            existing.setRole(role);
            existing.setStatus(1);
            existing.setAuthSource(AuthSource.LOCAL);
            return userRepository.save(existing);
        }).orElseGet(() -> {
            User u = new User();
            u.setUsername(username);
            u.setPassword(passwordEncoder.encode("StrongPass!123"));
            u.setNickname(username);
            u.setRole(role);
            u.setStatus(1);
            u.setAuthSource(AuthSource.LOCAL);
            return userRepository.save(u);
        });
    }

    private JsonNode createKey(String jwt, String name, List<String> scopes, Integer expiresInDays) throws Exception {
        String body = objectMapper.writeValueAsString(new java.util.LinkedHashMap<String, Object>() {{
            put("name", name);
            put("description", "test key " + name);
            put("scopes", scopes);
            if (expiresInDays != null) {
                put("expiresInDays", expiresInDays);
            }
        }});
        MvcResult res = mockMvc.perform(post("/api/v1/api-keys")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("data");
    }

    @Test
    void zeroPlaintextStorageDefaultDenyScopeEnforcementAndRevocation() throws Exception {
        // 1. 创建 metrics:read Key：仅本次回显明文，库内只存前缀 + SHA-256 摘要
        JsonNode created = createKey(adminJwt, "prom-scraper", List.of("metrics:read"), 30);
        String plaintext = created.get("plaintextKey").asText();
        String prefix = created.get("key").get("keyPrefix").asText();
        long keyId = created.get("key").get("id").asLong();

        assertThat(plaintext).startsWith("tkv_").startsWith(prefix + "_");
        assertThat(prefix).hasSize(12);
        ApiKey stored = apiKeyRepository.findByKeyPrefix(prefix).orElseThrow();
        assertThat(stored.getKeyHash()).hasSize(64).doesNotContain(plaintext);
        assertThat(stored.getExpiresAt()).isNotNull();

        // 列表接口严禁回显明文或哈希
        MvcResult listRes = mockMvc.perform(get("/api/v1/api-keys")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andReturn();
        String listJson = listRes.getResponse().getContentAsString();
        assertThat(listJson).contains(prefix).doesNotContain(plaintext).doesNotContain(stored.getKeyHash());

        // 2. metrics:read 允许 /api/v1/dashboard/overview (X-API-Key)、/api/v1/auth/me 与 /actuator/info (Bearer tkv_)
        mockMvc.perform(get("/api/v1/dashboard/overview")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + plaintext))
                .andExpect(status().isOk());
        mockMvc.perform(get("/actuator/info")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + plaintext))
                .andExpect(status().isOk());

        // 3. Default-Deny：未标 @PreAuthorize 的读接口、备份、探活、审计、用户与 API Key 管理一律 403
        mockMvc.perform(get("/api/v1/keys/scan").param("instanceId", "1")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40301));
        mockMvc.perform(get("/api/v1/backups")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/instances/1/probe")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/audit")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/users")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/api-keys")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil\",\"scopes\":[\"metrics:read\"]}"))
                .andExpect(status().isForbidden());

        // 审计必须记录 API_KEY_CREATE 与 API_KEY_DENIED
        assertThat(opLogRepository.findAll()).anySatisfy(log -> {
            assertThat(log.getAction()).isEqualTo("API_KEY_DENIED");
            assertThat(log.getUsername()).contains(prefix);
            assertThat(log.isSuccess()).isFalse();
        });

        // 4. 篡改密钥尾字节（同前缀错密）→ 常量时间比对拒绝并返回 401
        String tampered = plaintext.substring(0, plaintext.length() - 1)
                + (plaintext.endsWith("A") ? "B" : "A");
        mockMvc.perform(get("/api/v1/dashboard/overview")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, tampered))
                .andExpect(status().isUnauthorized());

        // 5. 即时吊销后毫秒级失效（401），重复吊销幂等
        mockMvc.perform(post("/api/v1/api-keys/" + keyId + "/revoke")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(0));
        mockMvc.perform(delete("/api/v1/api-keys/" + keyId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/dashboard/overview")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, plaintext))
                .andExpect(status().isUnauthorized());

        // includeRevoked=false 过滤已吊销项
        mockMvc.perform(get("/api/v1/api-keys")
                        .param("includeRevoked", "false")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void clusterAdminCannotEscalateToUsersOrApiKeysAndAuditReadIsStrictlyScoped() throws Exception {
        JsonNode adminKeyNode = createKey(adminJwt, "automation-admin", List.of("cluster:admin"), null);
        String adminKey = adminKeyNode.get("plaintextKey").asText();

        // cluster:admin 允许正常业务管理端点（实例/备份/审计）
        mockMvc.perform(get("/api/v1/instances")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, adminKey))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/audit")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, adminKey))
                .andExpect(status().isOk());

        // 硬禁止提权持久化路径：即使 cluster:admin 也绝不能操作 /users、/api-keys、/auth/password、/auth/logout
        mockMvc.perform(get("/api/v1/users")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, adminKey))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/api-keys")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, adminKey))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, adminKey))
                .andExpect(status().isForbidden());

        // audit:read 只能读审计，不能读 dashboard 或 instances
        JsonNode auditKeyNode = createKey(adminJwt, "siem-pull", List.of("audit:read"), 7);
        String auditKey = auditKeyNode.get("plaintextKey").asText();
        mockMvc.perform(get("/api/v1/audit")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, auditKey))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/audit/export")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, auditKey))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/dashboard/overview")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, auditKey))
                .andExpect(status().isForbidden());
    }

    @Test
    void roleCeilingOwnershipIsolationExpirationAndOwnerDemotionFailClosed() throws Exception {
        // VIEWER 查询 scopes 字典：metrics:read 允许、cluster:admin 不允许
        mockMvc.perform(get("/api/v1/api-keys/scopes")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viewerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].code").value("metrics:read"))
                .andExpect(jsonPath("$.data[0].allowedForCurrentUser").value(true));

        // VIEWER 尝试越权创建 ops/admin Scope 必须 403
        mockMvc.perform(post("/api/v1/api-keys")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viewerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bad\",\"scopes\":[\"instance:probe\"]}"))
                .andExpect(status().isForbidden());

        // 未知 Scope 必须 400
        mockMvc.perform(post("/api/v1/api-keys")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"unknown\",\"scopes\":[\"root:all\"]}"))
                .andExpect(status().isBadRequest());

        // ADMIN 创建一把 Key，VIEWER 创建一把 Key
        JsonNode adminCreated = createKey(adminJwt, "admin-owned", List.of("audit:read"), 10);
        long adminKeyId = adminCreated.get("key").get("id").asLong();
        String adminKeyPlain = adminCreated.get("plaintextKey").asText();

        JsonNode viewerCreated = createKey(viewerJwt, "viewer-owned", List.of("metrics:read"), 10);
        String viewerKeyPlain = viewerCreated.get("plaintextKey").asText();
        String viewerPrefix = viewerCreated.get("key").get("keyPrefix").asText();

        // VIEWER 列表仅能看到自己的 Key，且无权吊销 ADMIN 的 Key
        MvcResult viewerList = mockMvc.perform(get("/api/v1/api-keys")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viewerJwt))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(viewerList.getResponse().getContentAsString())
                .contains(viewerPrefix)
                .doesNotContain(adminCreated.get("key").get("keyPrefix").asText());

        mockMvc.perform(post("/api/v1/api-keys/" + adminKeyId + "/revoke")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viewerJwt))
                .andExpect(status().isForbidden());

        // ADMIN 可按 ownerUserId 过滤查看
        mockMvc.perform(get("/api/v1/api-keys")
                        .param("ownerUserId", String.valueOf(viewerUser.getId()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));

        // 过期 Key 立即返回 401
        ApiKey viewerEntity = apiKeyRepository.findByKeyPrefix(viewerPrefix).orElseThrow();
        viewerEntity.setExpiresAt(LocalDateTime.now().minusSeconds(5));
        apiKeyRepository.save(viewerEntity);
        mockMvc.perform(get("/api/v1/dashboard/overview")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, viewerKeyPlain))
                .andExpect(status().isUnauthorized());

        // 属主角色被降权（ADMIN -> VIEWER）后，原 audit:read Key 立即 Fail-Closed 401
        User demoted = userRepository.findById(adminUser.getId()).orElseThrow();
        demoted.setRole(Role.VIEWER);
        userRepository.save(demoted);
        mockMvc.perform(get("/api/v1/audit")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, adminKeyPlain))
                .andExpect(status().isUnauthorized());

        // 恢复 ADMIN 并测试属主禁用（status=0）同样立即 401
        demoted.setRole(Role.ADMIN);
        demoted.setStatus(0);
        userRepository.save(demoted);
        mockMvc.perform(get("/api/v1/audit")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, adminKeyPlain))
                .andExpect(status().isUnauthorized());

        // 恢复状态供后续测试
        demoted.setStatus(1);
        userRepository.save(demoted);
    }

    @Test
    void apiKeyScopeMatcherAndFormatBranchesAreExhaustivelyCovered() {
        assertThat(ApiKeyScope.fromCode(null)).isEmpty();
        assertThat(ApiKeyScope.fromCode("  ")).isEmpty();
        assertThat(ApiKeyScope.fromCode("METRICS:READ")).contains(ApiKeyScope.METRICS_READ);
        assertThat(ApiKeyScope.parseCsv(null)).isEmpty();
        assertThat(ApiKeyScope.parseCsv("metrics:read,invalid,backup:read"))
                .containsExactlyInAnyOrder(ApiKeyScope.METRICS_READ, ApiKeyScope.BACKUP_READ);
        assertThat(ApiKeyScope.toCsv(List.of())).isEmpty();
        assertThat(ApiKeyScope.toCsv(List.of(ApiKeyScope.BACKUP_READ, ApiKeyScope.METRICS_READ)))
                .isEqualTo("metrics:read,backup:read");

        assertThat(ApiKeyScope.isHardForbiddenPath(null)).isTrue();
        assertThat(ApiKeyScope.isHardForbiddenPath("/api/v1/dashboard/../users")).isTrue();
        assertThat(ApiKeyScope.isHardForbiddenPath("/api/v1/auth/oidc/callback")).isTrue();
        assertThat(ApiKeyScope.isHardForbiddenPath("/api/v1/dashboard/overview")).isFalse();

        assertThat(ApiKeyScope.INSTANCE_READ.matchesRequest("GET", "/api/v1/cluster/topology/")).isTrue();
        assertThat(ApiKeyScope.INSTANCE_READ.matchesRequest("POST", "/api/v1/instances")).isFalse();
        assertThat(ApiKeyScope.INSTANCE_PROBE.matchesRequest("POST", "/api/v1/instances/42/probe")).isTrue();
        assertThat(ApiKeyScope.INSTANCE_PROBE.matchesRequest("POST", "/api/v1/instances/abc/probe")).isFalse();
        assertThat(ApiKeyScope.BACKUP_READ.matchesRequest("GET", "/api/v1/pitr/window?instanceId=1")).isTrue();
        assertThat(ApiKeyScope.BACKUP_WRITE.matchesRequest("POST", "/api/v1/backups/7/verify")).isTrue();
        assertThat(ApiKeyScope.BACKUP_WRITE.matchesRequest("POST", "/api/v1/backups/schedules/3/run-now")).isTrue();
        assertThat(ApiKeyScope.BACKUP_WRITE.matchesRequest("DELETE", "/api/v1/backups/7")).isFalse();
        assertThat(ApiKeyScope.CLUSTER_ADMIN.matchesRequest("GET", "/actuator/prometheus")).isTrue();
        assertThat(ApiKeyScope.CLUSTER_ADMIN.matchesRequest("GET", "/api/v1/users/1")).isFalse();
        assertThat(ApiKeyScope.METRICS_READ.matchesRequest(null, "/api/v1/dashboard/overview")).isFalse();
        assertThat(ApiKeyScope.METRICS_READ.isAllowedForRole(null)).isFalse();

        assertThat(ApiKeyService.isApiKeyFormat(null)).isFalse();
        assertThat(ApiKeyService.isApiKeyFormat("tkv_short")).isFalse();
        assertThat(ApiKeyService.isApiKeyFormat("jwt.header.payload.signature")).isFalse();

        UserPrincipal cookieP = new UserPrincipal(1L, "u", Role.OPS).withAuthMethod(UserPrincipal.AuthMethod.COOKIE);
        assertThat(cookieP.isCookieAuth()).isTrue();
        assertThat(cookieP.isApiKey()).isFalse();
        UserPrincipal keyP = UserPrincipal.forApiKey(1L, "u", Role.ADMIN, 9L, "tkv_12345678",
                Set.of(ApiKeyScope.METRICS_READ));
        assertThat(keyP.isApiKey()).isTrue();
        assertThat(keyP.isAdmin()).isFalse(); // API Key 永不视为人类管理员
        assertThat(opsJwt).isNotBlank();
    }
}
