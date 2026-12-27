package io.tieringkv.webconsole.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.observability.ConsoleJsonLinesEncoder;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.service.AuditService;
import io.tieringkv.webconsole.support.TestUsers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 端到端「哨兵金丝雀（Canary Secret）」零泄密门禁：
 * 注入运行期唯一高熵凭据哨兵（Bearer、API Key、Redis 口令、Basic Auth URL），
 * 贯穿认证失败、业务异常、SlowLog、SystemInfo、/api/v1/ops/logs、/api/v1/ops/diag-bundle（raw ZIP + 全部 7 个条目与条目名）、
 * HTTP 响应头及 /api/v1/audit + CSV 导出，全出口子串扫描命中即 FAIL。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CanarySecretLeakGateTest {

    private static final Set<String> EXPECTED_DIAG_ENTRIES = Set.of(
            "logs/recent-warn-error.jsonl",
            "metrics/console-jvm-dual-ledger.json",
            "metrics/console-prometheus.txt",
            "config/console-config-redacted.json",
            "instance/slowlog.json",
            "instance/system-info-redacted.json",
            "manifest.json"
    );

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private DbInstanceRepository instanceRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ConsoleProperties properties;

    @Autowired
    private AuditService auditService;

    @Test
    void canarySecretsNeverLeakAcrossLogsResponsesSlowLogDiagBundleHeadersAndAudit(@TempDir Path tempDir)
            throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String canaryBearer = "CNRY_BEARER_" + suffix;
        String canaryRedisPw = "CNRY_REDISPW_" + suffix;
        String canaryUrlPw = "CNRY_URLPW_" + suffix;
        String canaryUrlToken = "CNRY_URLTOK_" + suffix;
        String canaryApiKeyTail = "CNRY_AKTAIL_" + suffix;
        String canaryApiKey = "tkv_AbCd1234_" + canaryApiKeyTail;
        String canaryBasicUrl = "https://svc:" + canaryUrlPw + "@canary.invalid:9443/hook/path?token=" + canaryUrlToken;
        String canaryS3Secret = "CNRY_S3SK_" + suffix;

        List<String> allCanaries = List.of(
                canaryBearer, canaryRedisPw, canaryUrlPw, canaryUrlToken, canaryApiKeyTail, canaryS3Secret);

        String adminUser = "canary_admin_" + suffix.substring(0, 8);
        TestUsers.ensure(userRepository, passwordEncoder, adminUser, "AdminPass123!", Role.ADMIN);
        String adminToken = login(adminUser, "AdminPass123!");

        ConsoleJsonLinesEncoder encoder = new ConsoleJsonLinesEncoder();
        encoder.start();
        List<String> encodedJsonl = new CopyOnWriteArrayList<>();
        Logger webconsoleLogger = (Logger) LoggerFactory.getLogger("io.tieringkv.webconsole");
        Level prevLevel = webconsoleLogger.getLevel();
        AppenderBase<ILoggingEvent> capture = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent eventObject) {
                byte[] bytes = encoder.encode(eventObject);
                encodedJsonl.add(new String(bytes, StandardCharsets.UTF_8));
            }
        };
        capture.start();
        webconsoleLogger.addAppender(capture);
        webconsoleLogger.setLevel(Level.DEBUG);

        String prevLogDir = properties.getOps().getLogDir();
        String prevStorageType = properties.getBackup().getStorageType();
        String prevS3Endpoint = properties.getBackup().getS3().getEndpoint();
        String prevS3Secret = properties.getBackup().getS3().getSecretKey();
        String prevOidcIssuer = properties.getOidc().getIssuerUri();
        String prevOidcSecret = properties.getOidc().getClientSecret();

        DbInstance savedInst = null;
        try (StubRespServer stub = new StubRespServer(args -> {
            String cmd = args.get(0).toUpperCase(Locale.ROOT);
            if ("PING".equals(cmd)) {
                return "+PONG\r\n";
            }
            if ("INFO".equals(cmd)) {
                return bulkReply("# Server\r\ntieringkv_version:7.3.5\r\nrequirepass:" + canaryRedisPw
                        + "\r\nwebhook_url:" + canaryBasicUrl + "\r\n");
            }
            if ("CONFIG".equals(cmd) && args.size() >= 2 && "GET".equalsIgnoreCase(args.get(1))) {
                return "*8\r\n"
                        + bulkReply("requirepass") + bulkReply(canaryRedisPw)
                        + bulkReply("masterauth") + bulkReply(canaryRedisPw)
                        + bulkReply("api_key") + bulkReply(canaryApiKey)
                        + bulkReply("archive_endpoint") + bulkReply(canaryBasicUrl);
            }
            if ("SLOWLOG".equals(cmd) && args.size() >= 2) {
                String sub = args.get(1).toUpperCase(Locale.ROOT);
                return switch (sub) {
                    case "LEN" -> ":5\r\n";
                    case "GET" -> "*5\r\n"
                            + slowEntry(1, List.of("AUTH", canaryRedisPw))
                            + slowEntry(2, List.of("CONFIG", "SET", "requirepass", canaryRedisPw))
                            + slowEntry(3, List.of("CONFIG", "SET", "masterauth", canaryRedisPw))
                            + slowEntry(4, List.of("SET", "k:secret", "password=" + canaryRedisPw))
                            + slowEntry(5, List.of("SET", "k:url", canaryBasicUrl));
                    case "RESET" -> "-ERR upstream reset failed password=" + canaryRedisPw
                            + " url=" + canaryBasicUrl + "\r\n";
                    default -> "-ERR unknown\r\n";
                };
            }
            return "+OK\r\n";
        })) {
            // 配置临时日志目录与含金丝雀的配置项
            properties.getOps().setLogDir(tempDir.toString());
            properties.getBackup().setStorageType("s3");
            properties.getBackup().getS3().setEndpoint(canaryBasicUrl);
            properties.getBackup().getS3().setSecretKey(canaryS3Secret);
            properties.getOidc().setIssuerUri(canaryBasicUrl);
            properties.getOidc().setClientSecret(canaryS3Secret);

            // 预置包含各类凭据模式的原始 JSONL 日志以校验 /ops/logs 与 diag-bundle 二次脱敏
            String rawJsonl = "{\"ts\":\"2026-12-27T04:00:00.000Z\",\"level\":\"WARN\",\"service\":\"console-server\","
                    + "\"module\":\"auth\",\"eventCode\":\"AUTH_LOGIN_FAIL\","
                    + "\"msg\":\"auth fail password=" + canaryRedisPw + " Authorization: Bearer " + canaryBearer
                    + " url=" + canaryBasicUrl + " key=" + canaryApiKey + "\","
                    + "\"ctx\":{\"password\":\"" + canaryRedisPw + "\",\"token\":\"" + canaryBearer
                    + "\",\"apiKey\":\"" + canaryApiKey + "\",\"url\":\"" + canaryBasicUrl + "\"}}\n";
            Files.writeString(tempDir.resolve("console-server.jsonl"), rawJsonl, StandardCharsets.UTF_8);

            DbInstance inst = new DbInstance();
            inst.setName("canary-inst-" + suffix.substring(0, 6));
            inst.setHost("127.0.0.1");
            inst.setPort(stub.port());
            inst.setEnabled(true);
            savedInst = instanceRepository.save(inst);

            // 1. 认证失败路径（错密登录 + 假 Bearer + 假 API Key）
            MvcResult loginFail = mockMvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + adminUser + "\",\"password\":\"" + canaryRedisPw + "\"}"))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            assertZeroCanaryInMvcResult("login-fail", loginFail, allCanaries);

            MvcResult badBearer = mockMvc.perform(get("/api/v1/auth/me")
                            .header("Authorization", "Bearer " + canaryBearer))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            assertZeroCanaryInMvcResult("bad-bearer", badBearer, allCanaries);

            MvcResult badApiKey = mockMvc.perform(get("/api/v1/auth/me")
                            .header("X-API-Key", canaryApiKey))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            assertZeroCanaryInMvcResult("bad-apikey", badApiKey, allCanaries);

            // 2. 业务异常 + SlowLog Reset 上游错误（含 password= 与 Basic Auth URL）
            MvcResult slowResetErr = mockMvc.perform(post("/api/v1/slowlog/reset")
                            .param("instanceId", String.valueOf(savedInst.getId()))
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isBadGateway())
                    .andReturn();
            assertZeroCanaryInMvcResult("slowlog-reset-err", slowResetErr, allCanaries);

            // 直接触发带凭据串的日志与审计写入，检验统一脱敏兜底
            OpsStructuredLog.warn(webconsoleLogger, OpsEventCode.GENERAL,
                    new BusinessException(502, 50200,
                            "upstream err Authorization: Bearer " + canaryBearer + " url=" + canaryBasicUrl),
                    "canary business failure password=" + canaryRedisPw,
                    "secret", canaryRedisPw, "token", canaryBearer);
            auditService.record("CANARY_AUDIT_CHECK", "url=" + canaryBasicUrl,
                    "password=" + canaryRedisPw + " key=" + canaryApiKey + " Authorization: Bearer " + canaryBearer,
                    false);

            // 3. GET /api/v1/slowlog
            MvcResult slowLogResp = mockMvc.perform(get("/api/v1/slowlog")
                            .param("instanceId", String.valueOf(savedInst.getId()))
                            .param("limit", "20")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andReturn();
            assertZeroCanaryInMvcResult("GET /api/v1/slowlog", slowLogResp, allCanaries);

            // 4. GET /api/v1/system/info
            MvcResult sysInfoResp = mockMvc.perform(get("/api/v1/system/info")
                            .param("instanceId", String.valueOf(savedInst.getId()))
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andReturn();
            assertZeroCanaryInMvcResult("GET /api/v1/system/info", sysInfoResp, allCanaries);

            // 5. GET /api/v1/ops/logs
            MvcResult opsLogsResp = mockMvc.perform(get("/api/v1/ops/logs")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andReturn();
            assertZeroCanaryInMvcResult("GET /api/v1/ops/logs", opsLogsResp, allCanaries);

            // 6. POST /api/v1/ops/diag-bundle（raw ZIP 字节 + 条目名 + 全部 7 个解压条目 + HTTP 头）
            MvcResult diagResp = mockMvc.perform(post("/api/v1/ops/diag-bundle")
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"instanceId\":" + savedInst.getId() + ",\"maxLogEntries\":50,\"slowLogLimit\":20}"))
                    .andExpect(status().isOk())
                    .andReturn();
            assertZeroCanaryInHeaders("diag-bundle headers", diagResp, allCanaries);
            byte[] rawZip = diagResp.getResponse().getContentAsByteArray();
            assertThat(rawZip).isNotEmpty();
            assertZeroCanary("diag-bundle raw ZIP bytes", new String(rawZip, StandardCharsets.ISO_8859_1), allCanaries);

            Set<String> seenEntries = new LinkedHashSet<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(rawZip), StandardCharsets.UTF_8)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    String name = entry.getName();
                    seenEntries.add(name);
                    assertZeroCanary("diag-bundle entry name", name, allCanaries);
                    String content = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    assertZeroCanary("diag-bundle entry " + name, content, allCanaries);
                }
            }
            assertThat(seenEntries)
                    .as("诊断包必须完整包含全部 7 个固定 ZIP 条目")
                    .containsExactlyInAnyOrderElementsOf(EXPECTED_DIAG_ENTRIES);

            // 7. GET /api/v1/audit 与 GET /api/v1/audit/export (CSV)
            MvcResult auditJson = mockMvc.perform(get("/api/v1/audit")
                            .param("size", "50")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andReturn();
            assertZeroCanaryInMvcResult("GET /api/v1/audit", auditJson, allCanaries);

            MvcResult auditCsv = mockMvc.perform(get("/api/v1/audit/export")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andReturn();
            assertZeroCanaryInMvcResult("GET /api/v1/audit/export", auditCsv, allCanaries);

            // 8. 全部捕获的 ConsoleJsonLinesEncoder 输出行
            assertThat(encodedJsonl).isNotEmpty();
            for (String line : encodedJsonl) {
                assertThat(objectMapper.readTree(line).isObject()).isTrue();
                assertZeroCanary("JSONL log line", line, allCanaries);
            }
        } finally {
            webconsoleLogger.detachAppender(capture);
            webconsoleLogger.setLevel(prevLevel);
            capture.stop();
            encoder.stop();
            properties.getOps().setLogDir(prevLogDir);
            properties.getBackup().setStorageType(prevStorageType);
            properties.getBackup().getS3().setEndpoint(prevS3Endpoint);
            properties.getBackup().getS3().setSecretKey(prevS3Secret);
            properties.getOidc().setIssuerUri(prevOidcIssuer);
            properties.getOidc().setClientSecret(prevOidcSecret);
            if (savedInst != null) {
                instanceRepository.deleteById(savedInst.getId());
            }
        }
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    private static void assertZeroCanaryInMvcResult(String label, MvcResult result, List<String> canaries)
            throws Exception {
        assertZeroCanaryInHeaders(label + " headers", result, canaries);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertZeroCanary(label + " body", body, canaries);
    }

    private static void assertZeroCanaryInHeaders(String label, MvcResult result, List<String> canaries) {
        for (String hName : result.getResponse().getHeaderNames()) {
            Collection<String> vals = result.getResponse().getHeaders(hName);
            for (String v : vals) {
                assertZeroCanary(label + " [" + hName + "]", v, canaries);
            }
        }
    }

    private static void assertZeroCanary(String surface, String text, List<String> canaries) {
        if (text == null || text.isEmpty()) {
            return;
        }
        for (String canary : canaries) {
            assertThat(text)
                    .as("Canary secret leaked in %s", surface)
                    .doesNotContain(canary);
        }
    }

    private static String bulkReply(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        return "$" + bytes.length + "\r\n" + s + "\r\n";
    }

    private static String slowEntry(long id, List<String> args) {
        StringBuilder sb = new StringBuilder();
        sb.append("*4\r\n:").append(id).append("\r\n:1795420001\r\n:12000\r\n*")
                .append(args.size()).append("\r\n");
        for (String a : args) {
            sb.append(bulkReply(a));
        }
        return sb.toString();
    }

    @FunctionalInterface
    interface RespHandler {
        String handle(List<String> args);
    }

    static final class StubRespServer implements AutoCloseable {
        private final ServerSocket server;
        private final Thread worker;

        StubRespServer(RespHandler handler) throws IOException {
            this.server = new ServerSocket(0);
            this.worker = Thread.startVirtualThread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        Thread.startVirtualThread(() -> serve(client, handler));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private static void serve(Socket socket, RespHandler handler) {
            try (socket;
                 BufferedReader reader = new BufferedReader(
                         new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                 OutputStream out = socket.getOutputStream()) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("*")) {
                        continue;
                    }
                    int count = Integer.parseInt(line.substring(1).trim());
                    List<String> args = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        String lenLine = reader.readLine();
                        if (lenLine == null || !lenLine.startsWith("$")) {
                            return;
                        }
                        int len = Integer.parseInt(lenLine.substring(1).trim());
                        char[] buf = new char[len];
                        int read = 0;
                        while (read < len) {
                            int n = reader.read(buf, read, len - read);
                            if (n < 0) {
                                return;
                            }
                            read += n;
                        }
                        reader.readLine();
                        args.add(new String(buf));
                    }
                    out.write(handler.handle(args).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            worker.interrupt();
        }
    }
}
