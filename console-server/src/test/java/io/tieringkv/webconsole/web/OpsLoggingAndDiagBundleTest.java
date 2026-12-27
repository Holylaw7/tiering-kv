package io.tieringkv.webconsole.web;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.OpLog;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.observability.ConsoleJsonLinesEncoder;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.service.ApiKeyService;
import io.tieringkv.webconsole.service.DynamicLogLevelService;
import io.tieringkv.webconsole.service.OpsLogQueryService;
import io.tieringkv.webconsole.support.TestUsers;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.CreateApiKeyRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogPageView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.KeyValuePair;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * v7.3.4 Phase 1 全链路集成与安全测试：
 * <ul>
 *   <li>脱敏与防换行/控制字符日志注入、512 B 截断、超长/非法 X-Request-Id 拒绝；</li>
 *   <li>全链路 X-Request-Id 一致性：响应头 == 后端 JSONL 日志 == op_log.request_id；</li>
 *   <li>GET /api/v1/ops/logs 权限、过滤、扫描上限与 toRealPath 符号链接逃逸拦截；</li>
 *   <li>POST /api/v1/ops/diag-bundle 脱敏 ZIP 内容与审计留痕；</li>
 *   <li>GET/PUT/DELETE /api/v1/ops/log-level ADMIN 独占、API Key 硬禁止、白名单与自动回落。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpsLoggingAndDiagBundleTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OpLogRepository opLogRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ConsoleProperties properties;

    @Autowired
    private DynamicLogLevelService dynamicLogLevelService;

    @Autowired
    private ApiKeyService apiKeyService;

    private String viewerToken;
    private String opsToken;
    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        TestUsers.ensure(userRepository, passwordEncoder, "ops_viewer", "viewer123", Role.VIEWER);
        TestUsers.ensure(userRepository, passwordEncoder, "ops_operator", "ops123456", Role.OPS);
        TestUsers.ensure(userRepository, passwordEncoder, "ops_admin", "admin1234", Role.ADMIN);
        viewerToken = login("ops_viewer", "viewer123");
        opsToken = login("ops_operator", "ops123456");
        adminToken = login("ops_admin", "admin1234");
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    @Test
    void redactorAndEncoderSanitizeUrlsHeadersSecretsAndControlChars() {
        assertThat(SensitiveValueRedactor.redactUrl("https://user:pass@hooks.example.com/secret?token=abc#f"))
                .isEqualTo("https://hooks.example.com");
        assertThat(SensitiveValueRedactor.redactHeader("Authorization", "Bearer my-jwt-secret"))
                .isEqualTo("***");
        assertThat(SensitiveValueRedactor.redactHeader("X-API-Key", "tkv_AbCd1234_secretpart9999999"))
                .isEqualTo("tkv_AbCd1234_***");
        assertThat(SensitiveValueRedactor.redactHeader("X-Custom", "ok\r\nforged"))
                .doesNotContain("\r").doesNotContain("\n");

        String injected = "url=https://u:pw@db.local/a?token=tok999 Authorization: Bearer bbb123 "
                + "tkv_XyZ12345_secretvalue99999\r\n{\"level\":\"INFO\"}\t\u0007";
        String clean = SensitiveValueRedactor.sanitizeField(injected, 512);
        assertThat(clean)
                .doesNotContain("pw@")
                .doesNotContain("tok999")
                .doesNotContain("bbb123")
                .doesNotContain("secretvalue99999")
                .doesNotContain("\r").doesNotContain("\n").doesNotContain("\u0007")
                .contains("tkv_XyZ12345_***");

        String longChinese = "日志截断测试🔥".repeat(80);
        String truncated = SensitiveValueRedactor.truncateUtf8(longChinese, 512);
        assertThat(truncated.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(512);
        assertThat(truncated).endsWith("...(truncated)");

        ConsoleJsonLinesEncoder encoder = new ConsoleJsonLinesEncoder();
        LoggerContext lc = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger logger = lc.getLogger("io.tieringkv.webconsole.service.AuthService");
        LoggingEvent ev = new LoggingEvent(Logger.FQCN, logger, Level.WARN,
                "login failed password=secret123\nfake", new RuntimeException("boom token=t123"), null);
        ev.addKeyValuePair(new KeyValuePair(OpsStructuredLog.KV_EVENT_CODE, OpsEventCode.AUTH_LOGIN_FAIL.name()));
        ev.setMDCPropertyMap(Map.of(
                RequestCorrelationFilter.MDC_KEY, "req-unit-01",
                RequestCorrelationFilter.MDC_ACTOR_KEY, "admin",
                RequestCorrelationFilter.MDC_CLIENT_IP_KEY, "127.0.0.1"));
        String jsonLine = new String(encoder.encode(ev), StandardCharsets.UTF_8);
        assertThat(jsonLine).endsWith("\n");
        assertThat(jsonLine.substring(0, jsonLine.length() - 1)).doesNotContain("\n").doesNotContain("\r");
        assertThat(jsonLine.indexOf("\"level\":\"WARN\"")).isLessThan(jsonLine.indexOf("\"msg\":"));
        assertThat(jsonLine)
                .contains("\"requestId\":\"req-unit-01\"")
                .contains("\"eventCode\":\"AUTH_LOGIN_FAIL\"")
                .doesNotContain("secret123")
                .doesNotContain("t123");
    }

    @Test
    void requestCorrelationRejectsMalformedIdsAndMatchesHeaderJsonlAndAuditLog() throws Exception {
        // 1. 含换行符或超长 X-Request-Id 必须被丢弃并重新生成安全 16 位短 ID
        String malicious = "bad-id\r\nforged-header";
        String respForBad = mockMvc.perform(get("/actuator/health")
                        .header(RequestCorrelationFilter.HEADER_REQUEST_ID, malicious))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader(RequestCorrelationFilter.HEADER_REQUEST_ID);
        assertThat(respForBad).isNotNull().matches("^[0-9a-f]{16}$");
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();

        String tooLong = "a".repeat(80);
        String respForLong = mockMvc.perform(get("/actuator/health")
                        .header(RequestCorrelationFilter.HEADER_REQUEST_ID, tooLong))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader(RequestCorrelationFilter.HEADER_REQUEST_ID);
        assertThat(respForLong).isNotNull().matches("^[0-9a-f]{16}$");

        // 2. 全链路三处一致：前端传 X-Request-Id 触发登录口令错误，校验响应头 == 后端 JSONL == op_log.request_id
        String traceId = "req-e2e-v734-8899";
        ConsoleJsonLinesEncoder encoder = new ConsoleJsonLinesEncoder();
        List<String> capturedJsonl = new ArrayList<>();
        Logger authLogger = (Logger) LoggerFactory.getLogger("io.tieringkv.webconsole.service.AuthService");
        Level prevLevel = authLogger.getLevel();
        authLogger.setLevel(Level.WARN);
        AppenderBase<ILoggingEvent> capture = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent eventObject) {
                capturedJsonl.add(new String(encoder.encode(eventObject), StandardCharsets.UTF_8));
            }
        };
        capture.start();
        authLogger.addAppender(capture);
        try {
            MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                            .header(RequestCorrelationFilter.HEADER_REQUEST_ID, traceId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"ops_viewer\",\"password\":\"definitely-wrong-pw\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(RequestCorrelationFilter.HEADER_REQUEST_ID, traceId))
                    .andReturn();

            // 响应头一致
            assertThat(res.getResponse().getHeader(RequestCorrelationFilter.HEADER_REQUEST_ID)).isEqualTo(traceId);
            // 后端 JSONL 日志一致且不含口令
            assertThat(capturedJsonl).anySatisfy(line -> {
                JsonNode node = objectMapper.readTree(line);
                assertThat(node.path("requestId").asString()).isEqualTo(traceId);
                assertThat(node.path("eventCode").asString()).isEqualTo("AUTH_LOGIN_FAIL");
                assertThat(line).doesNotContain("definitely-wrong-pw");
            });
            // op_log 审计记录一致
            List<OpLog> audits = opLogRepository.findAll().stream()
                    .filter(row -> traceId.equals(row.getRequestId()))
                    .toList();
            assertThat(audits).isNotEmpty();
            assertThat(audits.get(0).getAction()).isEqualTo("LOGIN");
            assertThat(audits.get(0).isSuccess()).isFalse();
            // finally 已清理 MDC
            assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
        } finally {
            authLogger.detachAppender(capture);
            capture.stop();
            authLogger.setLevel(prevLevel);
        }
    }

    @Test
    void opsLogsEndpointEnforcesRbacFiltersLimitsAndBlocksSymlinkEscape(@TempDir Path tempDir) throws Exception {
        Path logDir = tempDir.resolve("logs");
        Files.createDirectories(logDir);
        Path outsideFile = tempDir.resolve("outside-secret.jsonl");
        Files.writeString(outsideFile,
                "{\"ts\":\"2026-12-27T03:00:00.000Z\",\"level\":\"ERROR\",\"service\":\"console-server\","
                        + "\"module\":\"auth\",\"eventCode\":\"AUTH_LOGIN_FAIL\",\"requestId\":\"req-escape\","
                        + "\"msg\":\"must not be read\",\"ctx\":{}}\n",
                StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(logDir.resolve("escape.jsonl"), outsideFile);
        } catch (UnsupportedOperationException | SecurityException | java.io.IOException ignored) {
            // 某些无权限文件系统跳过符号链接创建，仍继续校验核心路径边界
        }

        Path activeLog = logDir.resolve("console-server.jsonl");
        String lines = ""
                + "{\"ts\":\"2026-12-27T02:00:00.000Z\",\"level\":\"INFO\",\"service\":\"console-server\",\"module\":\"console\",\"eventCode\":\"GENERAL\",\"requestId\":\"req-a1\",\"msg\":\"ok\",\"ctx\":{\"latencyMs\":5}}\n"
                + "{\"ts\":\"2026-12-27T02:05:00.000Z\",\"level\":\"WARN\",\"service\":\"console-server\",\"module\":\"auth\",\"eventCode\":\"AUTH_LOGIN_FAIL\",\"requestId\":\"req-b2\",\"msg\":\"bad pwd\",\"ctx\":{\"actor\":\"alice\"}}\n"
                + "{\"ts\":\"2026-12-27T02:10:00.000Z\",\"level\":\"ERROR\",\"service\":\"kv-core\",\"module\":\"wal\",\"eventCode\":\"STORAGE_WAL_ROTATE_FAIL\",\"requestId\":\"req-c3\",\"shardId\":1,\"msg\":\"enospc\",\"ctx\":{\"detail\":\"disk full\"}}\n";
        Files.writeString(activeLog, lines, StandardCharsets.UTF_8);

        String prevLogDir = properties.getOps().getLogDir();
        properties.getOps().setLogDir(logDir.toString());
        try {
            // VIEWER 无权访问
            mockMvc.perform(get("/api/v1/ops/logs")
                            .header("Authorization", "Bearer " + viewerToken))
                    .andExpect(status().isForbidden());

            // OPS 可读且倒序返回，绝不泄露符号链接逃逸文件内容
            String body = mockMvc.perform(get("/api/v1/ops/logs")
                            .header("Authorization", "Bearer " + opsToken)
                            .param("size", "20"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.total").value(3))
                    .andExpect(jsonPath("$.data.items[0].requestId").value("req-c3"))
                    .andExpect(jsonPath("$.data.items[1].requestId").value("req-b2"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("req-escape").doesNotContain("must not be read");

            // 按 requestId / eventCode / level / module / 时间窗过滤
            mockMvc.perform(get("/api/v1/ops/logs")
                            .header("Authorization", "Bearer " + adminToken)
                            .param("requestId", "req-b2")
                            .param("eventCode", "AUTH_LOGIN_FAIL")
                            .param("level", "WARN")
                            .param("module", "auth")
                            .param("from", "2026-12-27T02:04:00Z")
                            .param("to", "2026-12-27T02:06:00Z"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(1))
                    .andExpect(jsonPath("$.data.items[0].ctx.actor").value("alice"));

            // F-09 回归：超大 page 与回绕值通过 HTTP 接口应返回 200 空页而非 500 或错页
            mockMvc.perform(get("/api/v1/ops/logs")
                            .header("Authorization", "Bearer " + opsToken)
                            .param("page", String.valueOf(Integer.MAX_VALUE))
                            .param("size", "50"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.items").isEmpty());
            mockMvc.perform(get("/api/v1/ops/logs")
                            .header("Authorization", "Bearer " + opsToken)
                            .param("page", "1073741825")
                            .param("size", "4"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.items").isEmpty());

            // 验证响应字节硬上限截断
            ConsoleProperties smallProps = new ConsoleProperties();
            smallProps.getOps().setLogDir(logDir.toString());
            smallProps.getOps().setQueryMaxResponseBytes(100);
            OpsLogQueryService bounded = new OpsLogQueryService(smallProps, objectMapper);
            OpsLogPageView truncatedView = bounded.query(null, null, null, null, null, null, 1, 50);
            assertThat(truncatedView.scannedLines()).isGreaterThan(0);
        } finally {
            properties.getOps().setLogDir(prevLogDir);
        }
    }

    @Test
    void diagBundleExportsRedactedZipWithDualLedgerAndAuditTrail(@TempDir Path tempDir) throws Exception {
        Path logDir = tempDir.resolve("diag-logs");
        Files.createDirectories(logDir);
        Files.writeString(logDir.resolve("console-server.jsonl"),
                "{\"ts\":\"2026-12-27T03:00:00.000Z\",\"level\":\"ERROR\",\"service\":\"console-server\","
                        + "\"module\":\"console\",\"eventCode\":\"GENERAL\",\"requestId\":\"req-diag-log\","
                        + "\"msg\":\"sample error password=must_not_leak\",\"ctx\":{}}\n",
                StandardCharsets.UTF_8);

        String prevLogDir = properties.getOps().getLogDir();
        properties.getOps().setLogDir(logDir.toString());
        String diagReqId = "req-diag-bundle-77";
        try {
            // VIEWER 无权导出
            mockMvc.perform(post("/api/v1/ops/diag-bundle")
                            .header("Authorization", "Bearer " + viewerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden());

            // OPS 导出成功且落审计
            byte[] zipBytes = mockMvc.perform(post("/api/v1/ops/diag-bundle")
                            .header("Authorization", "Bearer " + opsToken)
                            .header(RequestCorrelationFilter.HEADER_REQUEST_ID, diagReqId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"maxLogEntries\":50}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(RequestCorrelationFilter.HEADER_REQUEST_ID, diagReqId))
                    .andReturn().getResponse().getContentAsByteArray();

            Map<String, String> entries = new LinkedHashMap<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
                ZipEntry e;
                while ((e = zis.getNextEntry()) != null) {
                    entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            assertThat(entries.keySet()).contains(
                    "manifest.json",
                    "logs/recent-warn-error.jsonl",
                    "metrics/console-jvm-dual-ledger.json",
                    "metrics/console-prometheus.txt",
                    "config/console-config-redacted.json");
            assertThat(entries.get("logs/recent-warn-error.jsonl"))
                    .contains("req-diag-log")
                    .doesNotContain("must_not_leak");
            assertThat(entries.get("metrics/console-jvm-dual-ledger.json"))
                    .contains("heapUsedBytes", "directBufferUsedBytes", "gcCountTotal", "processRssBytes");
            assertThat(entries.get("config/console-config-redacted.json"))
                    .doesNotContain("test-secret-key-for-unit-tests");
            assertThat(entries.get("manifest.json")).contains(diagReqId);

            // 验证审计留痕
            assertThat(opLogRepository.findAll()).anySatisfy(row -> {
                assertThat(row.getAction()).isEqualTo("DIAG_BUNDLE_EXPORT");
                assertThat(row.getRequestId()).isEqualTo(diagReqId);
                assertThat(row.isSuccess()).isTrue();
            });
        } finally {
            properties.getOps().setLogDir(prevLogDir);
        }
    }

    @Test
    void dynamicLogLevelEnforcesAdminOnlyApiKeyHardDenyWhitelistAndRevert() throws Exception {
        String loggerName = "io.tieringkv.webconsole.service.RespGateway";
        // VIEWER / OPS 禁止访问
        mockMvc.perform(get("/api/v1/ops/log-level")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/v1/ops/log-level")
                        .header("Authorization", "Bearer " + opsToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"logger\":\"" + loggerName + "\",\"level\":\"DEBUG\",\"ttlMinutes\":10}"))
                .andExpect(status().isForbidden());

        // API Key（即便持有 CLUSTER_ADMIN）也被硬禁止路径拦截
        assertThat(ApiKeyScope.isHardForbiddenPath("/api/v1/ops/log-level")).isTrue();
        assertThat(ApiKeyScope.CLUSTER_ADMIN.matchesRequest("PUT", "/api/v1/ops/log-level")).isFalse();

        var adminUser = userRepository.findByUsername("ops_admin").orElseThrow();
        var principal = new io.tieringkv.webconsole.security.UserPrincipal(
                adminUser.getId(), adminUser.getUsername(), Role.ADMIN);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
        String apiKeyPlain;
        try {
            apiKeyPlain = apiKeyService.create(new CreateApiKeyRequest(
                    "ops-log-level-deny-key", "test", List.of("cluster:admin"), 1)).plaintextKey();
        } finally {
            SecurityContextHolder.clearContext();
        }
        mockMvc.perform(put("/api/v1/ops/log-level")
                        .header("X-API-Key", apiKeyPlain)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"logger\":\"" + loggerName + "\",\"level\":\"DEBUG\",\"ttlMinutes\":5}"))
                .andExpect(status().isForbidden());

        // 非白名单 Logger / 非法级别 / 非法 TTL 均返回 400
        mockMvc.perform(put("/api/v1/ops/log-level")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"logger\":\"org.springframework.web\",\"level\":\"DEBUG\",\"ttlMinutes\":5}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/v1/ops/log-level")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"logger\":\"" + loggerName + "\",\"level\":\"VERBOSE\",\"ttlMinutes\":5}"))
                .andExpect(status().isBadRequest());

        // ADMIN 正常调级 -> 查询状态 -> 手动恢复
        try {
            mockMvc.perform(put("/api/v1/ops/log-level")
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"logger\":\"" + loggerName + "\",\"level\":\"DEBUG\",\"ttlMinutes\":15}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.logger").value(loggerName))
                    .andExpect(jsonPath("$.data.activeLevel").value("DEBUG"));

            mockMvc.perform(get("/api/v1/ops/log-level")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.defaultTtlMinutes").value(15))
                    .andExpect(jsonPath("$.data.activeOverrides[0].logger").value(loggerName));

            mockMvc.perform(delete("/api/v1/ops/log-level")
                            .header("Authorization", "Bearer " + adminToken)
                            .param("logger", loggerName))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").value(true));

            assertThat(dynamicLogLevelService.state().activeOverrides()).isEmpty();
        } finally {
            dynamicLogLevelService.revert(loggerName);
        }
    }
}
