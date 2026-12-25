package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.config.ProductionConfigGuard;
import io.tieringkv.webconsole.config.ProductionDatabaseCredentialGuard;
import io.tieringkv.webconsole.domain.AlertChannel;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.AuthSource;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.AlertChannelRepository;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.service.ApiKeyService;
import io.tieringkv.webconsole.service.UserService;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 1 Step 1.3（M4-P1-01 / M4-P1-02 / M5-P1-06）证伪与防回归单测。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class Wave1ConsoleSecurityFalsificationTest {

    private static final String STRONG_JWT = "Zk8Qv2LmN7pR4tXyA9bC3dE6fG1hJ5kM0nP8sU2w";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AlertChannelRepository alertChannelRepository;

    @Autowired
    private OpLogRepository opLogRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private UserService userService;

    @Autowired
    private ApiKeyService apiKeyService;

    private User adminUser;
    private User viewerUser;
    private String adminJwt;
    private String viewerJwt;

    @BeforeEach
    void setUp() {
        alertChannelRepository.deleteAll();
        adminUser = ensureUser("wave1_sec_admin", Role.ADMIN);
        viewerUser = ensureUser("wave1_sec_viewer", Role.VIEWER);
        adminJwt = jwtService.issue(adminUser);
        viewerJwt = jwtService.issue(viewerUser);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private User ensureUser(String username, Role role) {
        return userRepository.findByUsername(username).map(u -> {
            u.setRole(role);
            u.setStatus(1);
            u.setAuthSource(AuthSource.LOCAL);
            return userRepository.save(u);
        }).orElseGet(() -> {
            User u = new User();
            u.setUsername(username);
            u.setPassword(passwordEncoder.encode("StrongPass!2026"));
            u.setNickname(username);
            u.setRole(role);
            u.setStatus(1);
            u.setAuthSource(AuthSource.LOCAL);
            return userRepository.save(u);
        });
    }

    // ==================== M4-P1-01: URI encoding & service layer defense ====================

    @Test
    void m4_p1_01_apiKeyScopeRejectsPercentEncodedAndAnomalousHardForbiddenPaths() {
        List<String> bypassCandidates = List.of(
                "/api/v1/%75sers",
                "/api/v1/%55sers",
                "/api/v1/users;jsessionid=1",
                "/api/v1//users",
                "/api/v1/./users",
                "/api/v1/dashboard/../users",
                "/api/v1/api%2dkeys",
                "/api/v1/api-keys;x=1",
                "/api/v1/%2575sers",
                "/api/v1/users%2f1",
                "/api/v1/users%5c1",
                "/api/v1/auth/%70assword"
        );
        for (String candidate : bypassCandidates) {
            assertThat(ApiKeyScope.isHardForbiddenPath(candidate))
                    .as("Hard-forbidden path check must reject %s", candidate)
                    .isTrue();
            assertThat(ApiKeyScope.CLUSTER_ADMIN.matchesRequest("POST", candidate))
                    .as("CLUSTER_ADMIN must reject POST %s", candidate)
                    .isFalse();
            assertThat(ApiKeyScope.CLUSTER_ADMIN.matchesRequest("GET", candidate))
                    .as("CLUSTER_ADMIN must reject GET %s", candidate)
                    .isFalse();
        }
    }

    @Test
    void m4_p1_01_filterRejectsRawPercentEncodedUsersPathAndServiceLayerRejectsApiKeyPrincipal() throws Exception {
        ApiKeyScopeEnforcementFilter filter = new ApiKeyScopeEnforcementFilter(null, objectMapper);
        UserPrincipal apiKeyPrincipal = UserPrincipal.forApiKey(
                adminUser.getId(), adminUser.getUsername(), Role.ADMIN,
                99L, "tkv_wave1abc", Set.of(ApiKeyScope.CLUSTER_ADMIN));
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                apiKeyPrincipal, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        SecurityContextHolder.getContext().setAuthentication(auth);

        // 1) 模拟真实 Tomcat：requestURI 保留原始 %75sers，servletPath 为解码后 /api/v1/users
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/%75sers");
        req.setServletPath("/api/v1/users");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean(false);
        FilterChain chain = (r, s) -> chainCalled.set(true);

        filter.doFilter(req, resp, chain);
        assertThat(chainCalled.get()).as("Filter must NOT pass /api/v1/%%75sers downstream").isFalse();
        assertThat(resp.getStatus()).isEqualTo(403);

        // 2) Service 层纵深防御：即使绕过过滤器，UserService 与 ApiKeyService.list/availableScopes 也必须拒绝 API Key
        assertThatThrownBy(() -> userService.page(null, 1, 10))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("API Key");
        assertThatThrownBy(() -> apiKeyService.list(null, false))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("API Key");
        assertThatThrownBy(() -> apiKeyService.availableScopes())
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("API Key");
    }

    // ==================== M4-P1-02: Webhook URL redaction & blank-update preservation ====================

    @Test
    void m4_p1_02_webhookUrlRedactedForAllRolesAndAuditAndBlankUrlUpdatePreservesOriginal() throws Exception {
        String token = "WAVE1_UNIT_SECRET_TOKEN_9911";
        String rawUrl = "https://hooks.example.com:8443/services/T1/B2/PATH_CRED?access_token=" + token;

        String createBody = objectMapper.writeValueAsString(new java.util.LinkedHashMap<String, Object>() {{
            put("name", "wave1-redacted-hook");
            put("type", "WEBHOOK");
            put("url", rawUrl);
            put("secret", "hmac-secret-123");
            put("silenceSeconds", 300);
            put("enabled", true);
        }});

        // 1) ADMIN 创建：响应中的 url 必须脱敏为 origin
        MvcResult createRes = mockMvc.perform(post("/api/v1/alerts/channels")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("data");
        long channelId = created.get("id").asLong();
        assertThat(created.get("url").asText()).isEqualTo("https://hooks.example.com:8443");
        assertThat(createRes.getResponse().getContentAsString())
                .doesNotContain(token).doesNotContain("PATH_CRED");

        // 2) VIEWER 与 ADMIN 读取列表：url 全部脱敏
        for (String jwt : List.of(viewerJwt, adminJwt)) {
            MvcResult listRes = mockMvc.perform(get("/api/v1/alerts/channels")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                    .andExpect(status().isOk())
                    .andReturn();
            String body = listRes.getResponse().getContentAsString();
            assertThat(body).contains("https://hooks.example.com:8443")
                    .doesNotContain(token)
                    .doesNotContain("PATH_CRED");
        }

        // 3) 审计日志不得写入原始 Webhook URL 令牌
        assertThat(opLogRepository.findAll())
                .filteredOn(l -> "ALERT_CHANNEL_CREATE".equals(l.getAction())
                        && "wave1-redacted-hook".equals(l.getTarget()))
                .isNotEmpty()
                .allSatisfy(l -> assertThat(l.getDetail())
                        .isEqualTo("https://hooks.example.com:8443")
                        .doesNotContain(token)
                        .doesNotContain("PATH_CRED"));

        // 4) 编辑渠道时 url 留空：应保留数据库原完整 URL，不得覆写或报错
        String updateBody = objectMapper.writeValueAsString(new java.util.LinkedHashMap<String, Object>() {{
            put("name", "wave1-redacted-hook");
            put("type", "WEBHOOK");
            put("url", "");
            put("secret", "");
            put("silenceSeconds", 600);
            put("enabled", true);
        }});
        MvcResult updateRes = mockMvc.perform(put("/api/v1/alerts/channels/" + channelId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(updateRes.getResponse().getContentAsString())
                .get("data").get("url").asText()).isEqualTo("https://hooks.example.com:8443");
        AlertChannel persisted = alertChannelRepository.findById(channelId).orElseThrow();
        assertThat(persisted.getUrl()).isEqualTo(rawUrl);
        assertThat(persisted.getSilenceSeconds()).isEqualTo(600);

        // 5) 新建渠道时 url 为空仍必须返回 400
        String blankCreateBody = objectMapper.writeValueAsString(new java.util.LinkedHashMap<String, Object>() {{
            put("name", "wave1-blank-url-hook");
            put("type", "WEBHOOK");
            put("url", "   ");
            put("silenceSeconds", 300);
            put("enabled", true);
        }});
        mockMvc.perform(post("/api/v1/alerts/channels")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(blankCreateBody))
                .andExpect(status().isBadRequest());
    }

    // ==================== M5-P1-06: ProductionConfigGuard placeholders across 5 groups ====================

    @Test
    void m5_p1_06_productionConfigGuardRejectsEnvExamplePlaceholdersAcrossAllFiveGroups() {
        ConsoleProperties props = new ConsoleProperties();
        props.getJwt().setSecret("REPLACE_WITH_AT_LEAST_32_BYTES_RANDOM_JWT_SECRET");
        props.getBootstrap().setAdminPassword("REPLACE_WITH_STRONG_ADMIN_PASSWORD");
        props.getSecurity().setEncryptionKey("REPLACE_WITH_STATIC_ENCRYPTION_MASTER_KEY");
        props.getSecurity().setRequireEncryptionInProd(true);
        props.getBackup().setStorageType("s3");
        props.getBackup().getS3().setBucket("tiering-backups");
        props.getBackup().getS3().setAccessKey("REPLACE_S3_ACCESS_KEY");
        props.getBackup().getS3().setSecretKey("REPLACE_S3_SECRET_KEY");

        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.password", "REPLACE_WITH_STRONG_DB_PASSWORD")
                .withProperty("spring.datasource.username", "console_app")
                .withProperty("spring.datasource.url", "jdbc:mysql://db.internal:3306/tiering_console");

        ProductionConfigGuard guard = new ProductionConfigGuard(props, env);
        List<String> fatals = guard.check().stream()
                .filter(f -> "FATAL".equals(f.level()))
                .map(ProductionConfigGuard.Finding::key)
                .toList();

        assertThat(fatals).contains(
                "console.jwt.secret",
                "spring.datasource.password",
                "CONSOLE_ADMIN_PASSWORD",
                "console.security.encryption-key",
                "console.backup.s3.credentials"
        );

        // 也拦截 S3 默认弱凭据 minioadmin / rustfsadmin
        ConsoleProperties s3Weak = new ConsoleProperties();
        s3Weak.getJwt().setSecret(STRONG_JWT);
        s3Weak.getBootstrap().setAdminPassword("AdminPass!2026Prod");
        s3Weak.getSecurity().setEncryptionKey("Prod-Master-Encryption-Key-2026!");
        s3Weak.getBackup().setStorageType("s3");
        s3Weak.getBackup().getS3().setBucket("tiering-backups");
        s3Weak.getBackup().getS3().setAccessKey("minioadmin");
        s3Weak.getBackup().getS3().setSecretKey("minioadmin");
        ProductionConfigGuard weakGuard = new ProductionConfigGuard(s3Weak, new MockEnvironment()
                .withProperty("spring.datasource.password", "S3cure-db-pass-2026")
                .withProperty("spring.datasource.username", "console_app")
                .withProperty("spring.datasource.url", "jdbc:mysql://db.internal:3306/tiering_console"));
        assertThat(weakGuard.check())
                .anyMatch(f -> "FATAL".equals(f.level()) && "console.backup.s3.credentials".equals(f.key()));
    }

    // ==================== M4-P2-13 (piggyback): DB default admin123 guard ====================

    @Test
    void m4_p2_13_productionDatabaseCredentialGuardRejectsExistingDefaultAdmin123Hash() {
        User weakAdmin = userRepository.findByUsername("wave1_weak_admin").orElseGet(User::new);
        weakAdmin.setUsername("wave1_weak_admin");
        weakAdmin.setPassword(passwordEncoder.encode("admin123"));
        weakAdmin.setNickname("weak");
        weakAdmin.setRole(Role.ADMIN);
        weakAdmin.setStatus(1);
        weakAdmin.setAuthSource(AuthSource.LOCAL);
        userRepository.save(weakAdmin);
        java.util.Map<Long, String> originalWeakAdminHashes = new java.util.LinkedHashMap<>();
        try {
            ProductionDatabaseCredentialGuard dbGuard =
                    new ProductionDatabaseCredentialGuard(userRepository, passwordEncoder);
            assertThatThrownBy(dbGuard::verifyNoDefaultAdminPassword)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("默认口令");

            // 修正所有存量启用 ADMIN 弱口令后应放行（与测试执行顺序解耦，finally 还原）
            String rotatedHash = passwordEncoder.encode("RotatedStrongAdmin!2026");
            for (User activeAdmin : userRepository.findByRoleAndStatus(Role.ADMIN, 1)) {
                String stored = activeAdmin.getPassword();
                if (stored != null && !stored.isBlank() && passwordEncoder.matches("admin123", stored)) {
                    if (!"wave1_weak_admin".equals(activeAdmin.getUsername())) {
                        originalWeakAdminHashes.put(activeAdmin.getId(), stored);
                    }
                    activeAdmin.setPassword(rotatedHash);
                    userRepository.save(activeAdmin);
                }
            }
            dbGuard.verifyNoDefaultAdminPassword();
        } finally {
            userRepository.findByUsername("wave1_weak_admin").ifPresent(userRepository::delete);
            for (java.util.Map.Entry<Long, String> entry : originalWeakAdminHashes.entrySet()) {
                userRepository.findById(entry.getKey()).ifPresent(u -> {
                    u.setPassword(entry.getValue());
                    userRepository.save(u);
                });
            }
        }
    }
}
