package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.PitrRecoveryPlanRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.support.TestUsers;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Wave 4 K3-3（ADR-0378）PITR 控制面 API、RBAC、二次确认审计与 Flyway V1..V14 迁移测试。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PitrApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private DbInstanceRepository instanceRepository;

    @Autowired
    private PitrRecoveryPlanRepository planRepository;

    @Autowired
    private OpLogRepository opLogRepository;

    @Test
    void flywayV14IsSequentialAfterV13AndExecutesCleanlyOnH2MySqlMode() throws Exception {
        String jdbcUrl = "jdbc:h2:mem:pitr_v14_ddl_" + System.nanoTime()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var flyway = Flyway.configure()
                .dataSource(jdbcUrl, "sa", "")
                .locations("classpath:db/migration")
                .load();
        var pending = flyway.info().pending();
        assertThat(pending.length).isGreaterThanOrEqualTo(14);
        assertThat(pending[12].getVersion().getVersion()).isEqualTo("13");
        assertThat(pending[13].getVersion().getVersion()).isEqualTo("14");
        assertThat(pending[13].getScript()).isEqualTo("V14__pitr_recovery_plans.sql");

        String sql = new String(
                getClass().getClassLoader().getResourceAsStream("db/migration/V14__pitr_recovery_plans.sql")
                        .readAllBytes(),
                StandardCharsets.UTF_8);
        try (var conn = java.sql.DriverManager.getConnection(jdbcUrl, "sa", "");
             var stmt = conn.createStatement()) {
            stmt.execute(sql);
            stmt.executeUpdate("""
                    INSERT INTO pitr_recovery_plan (
                      instance_id, instance_name, base_snapshot_id, target_mode, target_timestamp_ms,
                      target_data_dir, archive_backend, archive_location, segments_to_replay,
                      clear_barriers_crossed, vector_scope, cli_command, status, approved_by, note, created_at
                    ) VALUES (
                      1, 'prod-1', 'snap-1', 'LATEST', 1735000000000,
                      '/tmp/pitr-out', 's3', 's3://bucket/p', 4,
                      0, 'PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS', 'scripts/pitr-restore.sh',
                      'APPROVED', 'admin', 'v14 check', CURRENT_TIMESTAMP
                    )
                    """);
            try (var rs = stmt.executeQuery("SELECT COUNT(*) FROM pitr_recovery_plan")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
    }

    @Test
    void pitrWindowVerifyPreviewApproveRbacAndLegacyFallback() throws Exception {
        TestUsers.ensure(userRepository, passwordEncoder, "pitradmin", "admin123", Role.ADMIN);
        TestUsers.ensure(userRepository, passwordEncoder, "pitrops", "ops12345", Role.OPS);
        TestUsers.ensure(userRepository, passwordEncoder, "pitrview", "view1234", Role.VIEWER);
        String adminToken = login("pitradmin", "admin123");
        String opsToken = login("pitrops", "ops12345");
        String viewerToken = login("pitrview", "view1234");

        AtomicBoolean legacyMode = new AtomicBoolean(false);
        AtomicBoolean planValid = new AtomicBoolean(true);

        String snapId = "snap-1735000000000-000001";
        try (BackupCheckpointApiTest.StubRespServer stub = new BackupCheckpointApiTest.StubRespServer(args -> {
            String cmd = args.get(0).toUpperCase(Locale.ROOT);
            if ("PING".equals(cmd)) {
                return "+PONG\r\n";
            }
            if (legacyMode.get() && (cmd.startsWith("PITR.") || cmd.equals("SNAPSHOT.VERIFY"))) {
                return "-ERR unknown command '" + cmd.toLowerCase(Locale.ROOT) + "'\r\n";
            }
            return switch (cmd) {
                case "PITR.WINDOW" -> respBulk("{\"supported\":true,\"archiveEnabled\":true,"
                        + "\"archiveBackend\":\"s3\","
                        + "\"archiveLocation\":\"s3://tkv-prod/wal-pitr/ (http://rustfs:9000)\","
                        + "\"earliestTimestampMillis\":1735000000000,"
                        + "\"latestTimestampMillis\":1735000300000,"
                        + "\"vectorScope\":\"PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS\","
                        + "\"snapshots\":[{\"snapshotId\":\"" + snapId + "\","
                        + "\"createdAtEpochMillis\":1735000000000,\"clearEpoch\":0,"
                        + "\"walShardCount\":4,\"memTableEntries\":120,\"coldTableCount\":2,"
                        + "\"localAvailable\":true,\"archivedInStore\":true}]}");
                case "SNAPSHOT.VERIFY" -> respBulk("{\"valid\":true,\"snapshotId\":\"" + snapId + "\","
                        + "\"createdAtEpochMillis\":1735000000000,\"clearEpoch\":0,"
                        + "\"walShardCount\":4,\"memTableEntries\":120,\"coldTableCount\":2,"
                        + "\"fileCount\":6,\"archivedInStore\":true,\"errors\":[]}");
                case "PITR.PLAN" -> {
                    if (!planValid.get()) {
                        yield respBulk("{\"valid\":false,\"selectedSnapshotId\":\"" + snapId + "\","
                                + "\"snapshotSource\":\"ARCHIVE\",\"targetMode\":\"TIMESTAMP\","
                                + "\"targetTimestampMillis\":1735000200000,\"baseCreatedAtEpochMillis\":1735000000000,"
                                + "\"baseClearEpoch\":0,\"estimatedClearEpoch\":0,\"clearBarriersCrossed\":0,"
                                + "\"shardCount\":4,\"segmentsToReplay\":0,\"bytesToReplay\":0,"
                                + "\"vectorScope\":\"PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS\","
                                + "\"archiveBackend\":\"s3\","
                                + "\"archiveLocation\":\"s3://tkv-prod/wal-pitr/ (http://rustfs:9000)\","
                                + "\"gaps\":[{\"shardId\":1,\"fromSequence\":2,\"toSequence\":2,"
                                + "\"reason\":\"MISSING_SEGMENT_SEQUENCE\"}],"
                                + "\"error\":\"WAL archive continuity gap detected\"}");
                    }
                    yield respBulk("{\"valid\":true,\"selectedSnapshotId\":\"" + snapId + "\","
                            + "\"snapshotSource\":\"ARCHIVE\",\"targetMode\":\"TIMESTAMP\","
                            + "\"targetTimestampMillis\":1735000200000,\"baseCreatedAtEpochMillis\":1735000000000,"
                            + "\"baseClearEpoch\":0,\"estimatedClearEpoch\":1,\"clearBarriersCrossed\":1,"
                            + "\"shardCount\":4,\"segmentsToReplay\":8,\"bytesToReplay\":4096,"
                            + "\"vectorScope\":\"PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS\","
                            + "\"archiveBackend\":\"s3\","
                            + "\"archiveLocation\":\"s3://tkv-prod/wal-pitr/ (http://rustfs:9000)\","
                            + "\"gaps\":[],\"error\":null}");
                }
                default -> "+OK\r\n";
            };
        })) {
            DbInstance inst = new DbInstance();
            inst.setName("pitr-prod-" + System.nanoTime());
            inst.setHost("127.0.0.1");
            inst.setPort(stub.port());
            inst.setEnabled(true);
            inst = instanceRepository.save(inst);

            try {
                // 1. VIEWER 可查询 PITR.WINDOW，但无权 verify/preview/approve
                mockMvc.perform(get("/api/v1/pitr/window")
                                .param("instanceId", String.valueOf(inst.getId()))
                                .header("Authorization", "Bearer " + viewerToken))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.supported").value(true))
                        .andExpect(jsonPath("$.data.archiveBackend").value("s3"))
                        .andExpect(jsonPath("$.data.snapshots[0].snapshotId").value(snapId));

                mockMvc.perform(post("/api/v1/pitr/verify-snapshot")
                                .param("instanceId", String.valueOf(inst.getId()))
                                .header("Authorization", "Bearer " + viewerToken))
                        .andExpect(status().isForbidden());

                // 2. OPS 可执行 SNAPSHOT.VERIFY 与 Dry-Run 预演，但严禁审批计划 (403)
                mockMvc.perform(post("/api/v1/pitr/verify-snapshot")
                                .param("instanceId", String.valueOf(inst.getId()))
                                .param("snapshotId", snapId)
                                .header("Authorization", "Bearer " + opsToken))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.valid").value(true))
                        .andExpect(jsonPath("$.data.archivedInStore").value(true));

                String previewBody = """
                        {"instanceId":%d,"targetMode":"TIMESTAMP","targetTimestampMillis":1735000200000,
                         "baseSnapshotId":"%s","targetDataDir":"/var/lib/tiering-kv/pitr-2026"}
                        """.formatted(inst.getId(), snapId);
                mockMvc.perform(post("/api/v1/pitr/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(previewBody)
                                .header("Authorization", "Bearer " + opsToken))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.valid").value(true))
                        .andExpect(jsonPath("$.data.segmentsToReplay").value(8))
                        .andExpect(jsonPath("$.data.clearBarriersCrossed").value(1))
                        .andExpect(jsonPath("$.data.cliCommand").value(
                                org.hamcrest.Matchers.allOf(
                                        org.hamcrest.Matchers.containsString("scripts/pitr-restore.sh"),
                                        org.hamcrest.Matchers.containsString("--archive-type s3"),
                                        org.hamcrest.Matchers.containsString("--s3-bucket tkv-prod"),
                                        org.hamcrest.Matchers.containsString("--target-dir /var/lib/tiering-kv/pitr-2026"),
                                        org.hamcrest.Matchers.containsString("<YOUR_ACCESS_KEY>"))));

                String approveBody = """
                        {"instanceId":%d,"targetMode":"TIMESTAMP","targetTimestampMillis":1735000200000,
                         "baseSnapshotId":"%s","targetDataDir":"/var/lib/tiering-kv/pitr-2026",
                         "confirmInstanceName":"%s","note":"incident drill"}
                        """.formatted(inst.getId(), snapId, inst.getName());

                mockMvc.perform(post("/api/v1/pitr/plans")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(approveBody)
                                .header("Authorization", "Bearer " + opsToken))
                        .andExpect(status().isForbidden());

                // 3. ADMIN 缺少/错误二次确认实例名 -> 400
                String badConfirmBody = """
                        {"instanceId":%d,"targetMode":"TIMESTAMP","targetTimestampMillis":1735000200000,
                         "baseSnapshotId":"%s","targetDataDir":"/var/lib/tiering-kv/pitr-2026",
                         "confirmInstanceName":"wrong-name","note":"test"}
                        """.formatted(inst.getId(), snapId);
                mockMvc.perform(post("/api/v1/pitr/plans")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(badConfirmBody)
                                .header("Authorization", "Bearer " + adminToken))
                        .andExpect(status().isBadRequest());

                // 4. 相对路径/路径穿越 targetDataDir -> 400
                String badPathBody = """
                        {"instanceId":%d,"targetMode":"TIMESTAMP","targetTimestampMillis":1735000200000,
                         "baseSnapshotId":"%s","targetDataDir":"../relative-escape",
                         "confirmInstanceName":"%s"}
                        """.formatted(inst.getId(), snapId, inst.getName());
                mockMvc.perform(post("/api/v1/pitr/plans")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(badPathBody)
                                .header("Authorization", "Bearer " + adminToken))
                        .andExpect(status().isBadRequest());

                // 5. Dry-Run 断链失败时 ADMIN 审批被拒且不落库
                planValid.set(false);
                mockMvc.perform(post("/api/v1/pitr/plans")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(approveBody)
                                .header("Authorization", "Bearer " + adminToken))
                        .andExpect(status().isBadRequest());
                assertThat(planRepository.findByInstanceIdOrderByCreatedAtDesc(inst.getId())).isEmpty();

                // 6. Dry-Run 通过 + ADMIN 二次确认成功 -> 落库 V14 + 审计留痕 + 列表可查
                planValid.set(true);
                mockMvc.perform(post("/api/v1/pitr/plans")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(approveBody)
                                .header("Authorization", "Bearer " + adminToken))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("APPROVED"))
                        .andExpect(jsonPath("$.data.approvedBy").value("pitradmin"))
                        .andExpect(jsonPath("$.data.baseSnapshotId").value(snapId));

                mockMvc.perform(get("/api/v1/pitr/plans")
                                .param("instanceId", String.valueOf(inst.getId()))
                                .header("Authorization", "Bearer " + viewerToken))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.length()").value(1));

                assertThat(opLogRepository.findAll()).anyMatch(l ->
                        "PITR_PLAN_APPROVE".equals(l.getAction()) && l.isSuccess());

                // 7. 旧版数据面未知命令 -> PITR.WINDOW 优雅降级 supported=false
                legacyMode.set(true);
                mockMvc.perform(get("/api/v1/pitr/window")
                                .param("instanceId", String.valueOf(inst.getId()))
                                .header("Authorization", "Bearer " + viewerToken))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.supported").value(false));
            } finally {
                planRepository.deleteAll(planRepository.findByInstanceIdOrderByCreatedAtDesc(inst.getId()));
                instanceRepository.deleteById(inst.getId());
            }
        }
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode node = objectMapper.readTree(body);
        return node.path("data").path("token").asText();
    }

    private static String respBulk(String utf8) {
        byte[] bytes = utf8.getBytes(StandardCharsets.UTF_8);
        return "$" + bytes.length + "\r\n" + utf8 + "\r\n";
    }
}
