package io.tieringkv.webconsole.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.domain.BackupRecord;
import io.tieringkv.webconsole.domain.BackupSchedule;
import io.tieringkv.webconsole.domain.BackupScheduleMode;
import io.tieringkv.webconsole.domain.BackupStatus;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.OpLog;
import io.tieringkv.webconsole.domain.RestoreStatus;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.repository.BackupRecordRepository;
import io.tieringkv.webconsole.repository.BackupScheduleRepository;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.resp.RespReply;
import io.tieringkv.webconsole.support.TestUsers;
import io.tieringkv.webconsole.web.BackupController;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AuditService 默认严格化与防回落不变量门禁：
 * <ul>
 *   <li>Spring 代理级 REQUIRES_NEW 事务验证：record 故障上抛并回滚外层事务；recordBestEffort 绝不触发 UnexpectedRollbackException、不污染外层事务并保留指标计数；</li>
 *   <li>决策 1A 锁定：安全拒绝证据点在审计库故障时 fail-closed 返回 503/500，绝不静默丢证据；</li>
 *   <li>5 处 catch 边界与 BackupService 资源清理：严格审计失败不覆写成功终态、不重复记失败审计、不泄漏 InputStream 与容量预留；</li>
 *   <li>静态源码门禁：锁定 recordBestEffort 仅限显式白名单的 8 处只读/测试调用点，禁止任何高危写回落到吞异常路径。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuditStrictnessInvariantTest {

    private static final Pattern BEST_EFFORT_CALL =
            Pattern.compile("auditService\\.recordBestEffort\\s*\\(\\s*\"([A-Z0-9_]+)\"");

    private static final Map<String, Set<String>> ALLOWED_BEST_EFFORT_CALLERS = Map.of(
            "PitrService.java", Set.of("SNAPSHOT_VERIFY", "PITR_PLAN_PREVIEW"),
            "BackupVerificationService.java", Set.of("VERIFY_BACKUP"),
            "AlertChannelService.java", Set.of("ALERT_CHANNEL_TEST")
    );

    @Autowired
    private AuditService auditService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DbInstanceRepository instanceRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private MockMvc mockMvc;

    @MockitoSpyBean
    private OpLogRepository opLogRepository;

    @Test
    void springProxyRequiresNewBestEffortNeverTriggersUnexpectedRollbackAndStrictRollsBackOuterTx() {
        assertThat(AopUtils.isAopProxy(auditService))
                .as("AuditService 必须经由真实 Spring 事务代理调用")
                .isTrue();

        TransactionTemplate outerTx = new TransactionTemplate(transactionManager);
        outerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        String bestEffortInstName = "audit-proxy-be-" + System.nanoTime();
        String strictInstName = "audit-proxy-strict-" + System.nanoTime();
        Long committedId = null;

        try {
            doThrow(new DataAccessResourceFailureException("simulated audit db outage"))
                    .when(opLogRepository).save(any(OpLog.class));

            double beforeCount = auditCounterValue("SNAPSHOT_VERIFY", false);

            // 1. recordBestEffort 在外层 REQUIRED 事务内失败：不得抛 UnexpectedRollbackException，外层业务正常提交，指标仍递增
            committedId = outerTx.execute(status -> {
                DbInstance inst = new DbInstance();
                inst.setName(bestEffortInstName);
                inst.setHost("127.0.0.1");
                inst.setPort(6399);
                inst.setEnabled(true);
                DbInstance saved = instanceRepository.save(inst);
                auditService.recordBestEffort("SNAPSHOT_VERIFY", bestEffortInstName, "proxy-test", false);
                return saved.getId();
            });

            assertThat(committedId).isNotNull();
            assertThat(instanceRepository.findById(committedId)).isPresent();
            assertThat(auditCounterValue("SNAPSHOT_VERIFY", false)).isEqualTo(beforeCount + 1.0);

            // 2. 默认严格 record 在外层 REQUIRED 事务内失败：异常上抛且外层事务完整回滚
            assertThatThrownBy(() -> outerTx.executeWithoutResult(status -> {
                DbInstance inst = new DbInstance();
                inst.setName(strictInstName);
                inst.setHost("127.0.0.1");
                inst.setPort(6398);
                inst.setEnabled(true);
                instanceRepository.save(inst);
                auditService.record("INSTANCE_CREATE", strictInstName, "proxy-strict-test", true);
            })).isInstanceOf(DataAccessResourceFailureException.class);

            assertThat(instanceRepository.findByName(strictInstName)).isEmpty();
        } finally {
            reset(opLogRepository);
            if (committedId != null) {
                instanceRepository.deleteById(committedId);
            }
        }
    }

    @Test
    void securityDenialEvidenceFailsClosedWhenAuditDbUnavailable() throws Exception {
        String user = "audit_failclosed_" + System.nanoTime();
        TestUsers.ensure(userRepository, passwordEncoder, user, "RightPass123!", Role.VIEWER);

        try {
            doThrow(new DataAccessResourceFailureException("audit db down during login denial"))
                    .when(opLogRepository).save(any(OpLog.class));

            // 决策 1A：登录失败写审计遇 DB 不可用必须 fail-closed 返 503，绝不静默丢拒绝证据
            mockMvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + user + "\",\"password\":\"WrongPass!\"}"))
                    .andExpect(status().isServiceUnavailable());
        } finally {
            reset(opLogRepository);
        }
    }

    @Test
    void strictAuditFailureDoesNotCorruptSuccessStateOrLeakResourcesAcrossRefactoredCallers() throws Exception {
        RuntimeException auditBoom = new RuntimeException("audit persistence failed");

        // 1. BackupRestoreExecutor: 成功恢复后严格审计抛错，不得把 SUCCEEDED 覆写为 FAILED，也不得再调 false 审计
        BackupRecordRepository recRepo = mock(BackupRecordRepository.class);
        InstanceService instSvc = mock(InstanceService.class);
        RespGateway gateway = mock(RespGateway.class);
        BackupStorageBackend storage = mock(BackupStorageBackend.class);
        AuditService failingAudit = mock(AuditService.class);

        DbInstance inst = new DbInstance();
        inst.setId(1L);
        inst.setName("inst-a");
        BackupRecord rec = new BackupRecord();
        rec.setId(10L);
        rec.setInstanceId(1L);
        rec.setFileName("b1.jsonl");
        rec.setStatus(BackupStatus.SUCCESS);
        when(recRepo.findById(10L)).thenReturn(Optional.of(rec));
        when(instSvc.require(1L)).thenReturn(inst);
        when(storage.openInput("b1.jsonl")).thenReturn(new ByteArrayInputStream("".getBytes(StandardCharsets.UTF_8)));
        doThrow(auditBoom).when(failingAudit).record(eq("RESTORE_BACKUP"), anyString(), anyString(), eq(true));

        BackupRestoreExecutor restoreExec = new BackupRestoreExecutor(
                recRepo, instSvc, gateway, new ObjectMapper(), storage, failingAudit);
        assertThatThrownBy(() -> restoreExec.runRestore(10L)).isSameAs(auditBoom);
        assertThat(rec.getRestoreStatus()).isEqualTo(RestoreStatus.SUCCEEDED);
        verify(failingAudit, never()).record(eq("RESTORE_BACKUP"), anyString(), anyString(), eq(false));

        // 2. BackupScheduleService: 成功执行策略后严格审计抛错，不得把 lastStatus 覆写为 FAILED
        BackupScheduleRepository schedRepo = mock(BackupScheduleRepository.class);
        DbInstanceRepository instRepo = mock(DbInstanceRepository.class);
        BackupService backupSvcMock = mock(BackupService.class);
        BackupSchedule sched = new BackupSchedule();
        sched.setId(20L);
        sched.setInstanceId(1L);
        sched.setName("nightly");
        sched.setMode(BackupScheduleMode.CHECKPOINT);
        when(schedRepo.findById(20L)).thenReturn(Optional.of(sched));
        when(backupSvcMock.triggerCheckpoint(1L))
                .thenReturn(new BackupService.CheckpointResult(true, "Background saving started", 1L));
        doThrow(auditBoom).when(failingAudit).record(eq("BACKUP_SCHEDULE_RUN"), eq("nightly"), anyString(), eq(true));

        BackupScheduleService schedSvc = new BackupScheduleService(
                schedRepo, instRepo, instSvc, backupSvcMock, null, failingAudit,
                new io.tieringkv.webconsole.config.ConsoleProperties(), null);
        assertThatThrownBy(() -> schedSvc.runNow(20L)).isSameAs(auditBoom);
        assertThat(sched.getLastStatus()).isEqualTo("SUCCESS");
        verify(failingAudit, never()).record(eq("BACKUP_SCHEDULE_RUN"), anyString(), anyString(), eq(false));

        // 3. BackupCheckpointService: BGSAVE 成功但严格审计抛错，不得伪报 BusinessException.upstream("触发 BGSAVE 失败")
        when(gateway.execute(inst, "BGSAVE")).thenReturn(new RespReply.Simple("Background saving started"));
        when(gateway.execute(inst, "LASTSAVE")).thenReturn(new RespReply.Integer(100L));
        doThrow(auditBoom).when(failingAudit).record(eq("BACKUP_CHECKPOINT"), eq("inst-a"), anyString(), eq(true));
        BackupCheckpointService cpSvc = new BackupCheckpointService(instSvc, gateway, failingAudit);
        assertThatThrownBy(() -> cpSvc.triggerCheckpoint(1L)).isSameAs(auditBoom);
        verify(failingAudit, never()).record(eq("BACKUP_CHECKPOINT"), anyString(), anyString(), eq(false));

        // 4. BackupController.delete: 删除成功后严格审计抛错，不得二次写入 false 审计
        BackupRetentionService retentionSvc = mock(BackupRetentionService.class);
        BackupCapacityService capSvc = mock(BackupCapacityService.class);
        BackupController controller = new BackupController(backupSvcMock, retentionSvc, capSvc);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "auditService", failingAudit);
        doThrow(auditBoom).when(failingAudit).record(eq("BACKUP_DELETE"), eq("backup#9"), eq("deleted"), eq(true));
        assertThatThrownBy(() -> controller.delete(9L)).isSameAs(auditBoom);
        verify(failingAudit, never()).record(eq("BACKUP_DELETE"), anyString(), anyString(), eq(false));

        // 5. BackupService.openDownload: 严格审计抛错必须关闭已打开 InputStream
        AtomicBoolean streamClosed = new AtomicBoolean(false);
        InputStream trackedStream = new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                streamClosed.set(true);
                super.close();
            }
        };
        when(storage.exists("b1.jsonl")).thenReturn(true);
        when(storage.openInput("b1.jsonl")).thenReturn(trackedStream);
        doThrow(auditBoom).when(failingAudit).record(eq("DOWNLOAD_BACKUP"), anyString(), eq("b1.jsonl"), eq(true));

        Executor directExec = Runnable::run;
        BackupService realBackupSvc = new BackupService(
                recRepo, instSvc, new io.tieringkv.webconsole.config.ConsoleProperties(),
                storage, directExec, failingAudit, capSvc, null,
                mock(BackupExportExecutor.class), restoreExec,
                mock(BackupVerificationService.class), cpSvc);
        assertThatThrownBy(() -> realBackupSvc.openDownload(10L)).isSameAs(auditBoom);
        assertThat(streamClosed.get()).as("审计失败时必须关闭已打开的备份下载流").isTrue();

        // 6. BackupService.export: 严格审计抛错必须释放容量预留并收敛终态 FAILED
        BackupRecord createdRec = new BackupRecord();
        createdRec.setId(77L);
        createdRec.setInstanceId(1L);
        createdRec.setStatus(BackupStatus.RUNNING);
        createdRec.setFileName("b77.jsonl.gz");
        when(recRepo.findFirstByInstanceIdAndStatusOrderByCreatedAtDesc(1L, BackupStatus.RUNNING))
                .thenReturn(Optional.empty());
        when(recRepo.findFirstByInstanceIdAndRestoreStatusOrderByRestoreStartedAtDesc(1L, RestoreStatus.RESTORING))
                .thenReturn(Optional.empty());
        doAnswer(inv -> {
            BackupRecord arg = inv.getArgument(0);
            if (arg.getId() == null) {
                arg.setId(77L);
            }
            return arg;
        }).when(recRepo).save(any(BackupRecord.class));
        when(capSvc.estimate(1L)).thenReturn(1024L);
        doThrow(auditBoom).when(failingAudit).record(eq("CREATE_BACKUP"), anyString(), anyString(), eq(true));

        assertThatThrownBy(() -> realBackupSvc.export(1L)).isSameAs(auditBoom);
        verify(capSvc).release(77L, 0L);
    }

    @Test
    void onlyApprovedReadOnlyOrTestCallersMayUseRecordBestEffort() throws Exception {
        Path srcRoot = Files.isDirectory(Path.of("src/main/java"))
                ? Path.of("src/main/java")
                : Path.of("console-server/src/main/java");
        assertThat(srcRoot).exists();

        List<String> violations = new ArrayList<>();
        int totalBestEffortCalls = 0;

        try (Stream<Path> files = Files.walk(srcRoot)) {
            List<Path> javaFiles = files.filter(p -> p.toString().endsWith(".java")).toList();
            for (Path file : javaFiles) {
                String fileName = file.getFileName().toString();
                if ("AuditService.java".equals(fileName)) {
                    continue;
                }
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (!content.contains("recordBestEffort(")) {
                    continue;
                }
                Matcher m = BEST_EFFORT_CALL.matcher(content);
                int matchedInFile = 0;
                while (m.find()) {
                    matchedInFile++;
                    totalBestEffortCalls++;
                    String action = m.group(1);
                    Set<String> allowedActions = ALLOWED_BEST_EFFORT_CALLERS.get(fileName);
                    if (allowedActions == null || !allowedActions.contains(action)) {
                        violations.add(fileName + " -> " + action);
                    }
                }
                // 防止动态拼接 action 绕过字面量匹配
                int rawOccurrences = content.split("recordBestEffort\\(", -1).length - 1;
                if (rawOccurrences != matchedInFile) {
                    violations.add(fileName + " -> non-literal recordBestEffort call ("
                            + rawOccurrences + " vs " + matchedInFile + ")");
                }
            }
        }

        assertThat(violations)
                .as("禁止高危写接口或未审批调用点回落到 AuditService.recordBestEffort")
                .isEmpty();
        assertThat(totalBestEffortCalls)
                .as("全仓 recordBestEffort 调用点须严格等于已审批 8 处")
                .isEqualTo(8);
    }

    private double auditCounterValue(String action, boolean success) {
        Counter counter = meterRegistry.find("tieringkv_console_audit_events_total")
                .tag("action", action)
                .tag("success", Boolean.toString(success))
                .counter();
        return counter == null ? 0.0 : counter.count();
    }
}
