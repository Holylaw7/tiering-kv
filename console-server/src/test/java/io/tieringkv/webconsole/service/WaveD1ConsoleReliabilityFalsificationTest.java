package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.common.GlobalExceptionHandler;
import io.tieringkv.webconsole.config.AsyncConfig;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.AlertLevel;
import io.tieringkv.webconsole.domain.AlertRule;
import io.tieringkv.webconsole.domain.BackupRecord;
import io.tieringkv.webconsole.domain.BackupSchedule;
import io.tieringkv.webconsole.domain.BackupScheduleMode;
import io.tieringkv.webconsole.domain.BackupStatus;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.InstanceStatus;
import io.tieringkv.webconsole.domain.OpLog;
import io.tieringkv.webconsole.domain.RestoreStatus;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.AlertRuleRepository;
import io.tieringkv.webconsole.repository.BackupCapacityRepository;
import io.tieringkv.webconsole.repository.BackupRecordRepository;
import io.tieringkv.webconsole.repository.BackupReservationRepository;
import io.tieringkv.webconsole.repository.BackupScheduleRepository;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.MetricPointRepository;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.ClientIpResolver;
import io.tieringkv.webconsole.security.JwtService;
import io.tieringkv.webconsole.security.PinnedK8sHttpClient;
import io.tieringkv.webconsole.support.TestUsers;
import io.tieringkv.webconsole.web.dto.AlertRuleRequest;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * v6.5.2 Wave D1 控制面可靠性与安全证伪测试（覆盖 P1-17..P1-25 与高价值 P2）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WaveD1ConsoleReliabilityFalsificationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private AuditService auditService;
    @Autowired
    private OpLogRepository opLogRepository;
    @Autowired
    private DbInstanceRepository instanceRepository;
    @Autowired
    private InstanceService instanceService;
    @Autowired
    private MetricPointRepository metricPointRepository;
    @Autowired
    private BackupRecordRepository backupRecordRepository;
    @Autowired
    private BackupScheduleRepository backupScheduleRepository;
    @Autowired
    private DashboardSseHub dashboardSseHub;
    @Autowired
    private BackupCapacityRepository backupCapacityRepository;
    @Autowired
    private BackupReservationRepository backupReservationRepository;
    @Autowired
    private BackupCapacityService backupCapacityService;
    @Autowired
    private AlertService alertService;
    @Autowired
    private AlertRuleRepository alertRuleRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ConsoleProperties consoleProperties;
    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void cleanup() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void p1_18_auditServiceUsesTrustedProxyClampIpEscapesCsvAndLikeWildcards() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/keys");
        req.setRemoteAddr("203.0.113.55"); // 非受信代理直连
        req.addHeader("X-Forwarded-For", "a".repeat(120)); // 伪造超长 XFF
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        auditService.record("D1_XFF_TEST", "target-100%_raw", "detail", true);
        List<OpLog> logs = opLogRepository.findAll().stream()
                .filter(l -> "D1_XFF_TEST".equals(l.getAction()))
                .toList();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getIp()).isEqualTo("203.0.113.55");

        // 受信代理场景下超长 XFF 必须截断至 <=64 字节而非因 SQL 长度异常静默丢弃审计
        MockHttpServletRequest trustedReq = new MockHttpServletRequest("POST", "/api/v1/keys");
        trustedReq.setRemoteAddr("127.0.0.1");
        trustedReq.addHeader("X-Forwarded-For", "198.51.100." + "9".repeat(80));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(trustedReq));

        auditService.record("D1_LONG_XFF", "t", "say \"hi\"\rnext", true);
        List<OpLog> longLogs = opLogRepository.findAll().stream()
                .filter(l -> "D1_LONG_XFF".equals(l.getAction()))
                .toList();
        assertThat(longLogs).hasSize(1);
        assertThat(longLogs.get(0).getIp().length()).isLessThanOrEqualTo(64);

        // CSV 导出必须正确包裹含孤立双引号和回车符的单元格
        String csv = auditService.exportCsv("D1_LONG_XFF", null, null, null, null);
        assertThat(csv).contains("\"say \"\"hi\"\"\rnext\"");

        // LIKE 搜索必须转义 % 与 _ 通配符
        auditService.record("D1_PCT_100%", "t", "d", true);
        auditService.record("D1_PCT_1000", "t", "d", true);
        var matched = auditService.search("D1_PCT_100%", null, null, null, null, 1, 20);
        assertThat(matched.getContent())
                .extracting(OpLog::getAction)
                .containsExactly("D1_PCT_100%");
    }

    @Test
    void p2_clientIpResolverParsesIpLiteralsWithoutDnsLookup() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        // 若 ClientIpResolver 仍调 InetAddress.getByName 查 DNS，会对不存在的域名触发阻塞查询
        req.addHeader("X-Forwarded-For", "spoofed.invalid.tld, 10.0.0.5");
        long start = System.nanoTime();
        String resolved = ClientIpResolver.resolve(req, List.of("127.0.0.1", "10.0.0.0/8", "fd00::/8"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertThat(resolved).isEqualTo("spoofed.invalid.tld");
        assertThat(elapsedMs).isLessThan(500L);
    }

    @Test
    void p1_19_monitorCollectOnceDoesNotOverwriteConcurrentPasswordOrResurrectDeletedInstance() {
        DbInstance inst = new DbInstance();
        inst.setName("d1-p1-19-" + System.nanoTime());
        inst.setHost("127.0.0.1");
        inst.setPort(16399);
        inst.setPassword("old-secret");
        inst.setStatus(InstanceStatus.UNKNOWN);
        inst = instanceRepository.save(inst);

        // 模拟 MonitorService 持有的 detached 快照
        DbInstance staleSnapshot = new DbInstance();
        staleSnapshot.setId(inst.getId());
        staleSnapshot.setName(inst.getName());
        staleSnapshot.setHost(inst.getHost());
        staleSnapshot.setPort(inst.getPort());
        staleSnapshot.setPassword("old-secret");
        staleSnapshot.setStatus(InstanceStatus.UNKNOWN);

        // 管理员并发修改口令与 TLS 开关
        inst.setPassword("new-rotated-secret");
        inst.setTlsEnabled(true);
        instanceRepository.save(inst);

        RespGateway gateway = mock(RespGateway.class);
        when(gateway.info(any())).thenReturn("# Server\r\nredis_version:6.5.2\r\n");
        MonitorService monitor = new MonitorService(
                instanceService, gateway, metricPointRepository, instanceRepository, alertService);
        monitor.collectOnce(staleSnapshot);

        DbInstance reloaded = instanceRepository.findById(inst.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(InstanceStatus.UP);
        assertThat(reloaded.getVersion()).isEqualTo("6.5.2");
        assertThat(reloaded.getPassword()).isEqualTo("new-rotated-secret");
        assertThat(reloaded.isTlsEnabled()).isTrue();

        // 管理员并发删除实例后，迟到的 collectOnce 绝不能复活该实例
        instanceRepository.deleteById(inst.getId());
        staleSnapshot.setStatus(InstanceStatus.UP);
        when(gateway.info(any())).thenThrow(new RuntimeException("connection refused"));
        monitor.collectOnce(staleSnapshot);
        assertThat(instanceRepository.findById(inst.getId())).isEmpty();
    }

    @Test
    void p1_22_claimDeletionCoversFailedBackupsAndPurgeDoesNotHoldDbTxDuringStorageIoAndManualDeleteSurfacesFailure()
            throws Exception {
        DbInstance inst = new DbInstance();
        inst.setName("d1-p1-22-" + System.nanoTime());
        inst.setHost("127.0.0.1");
        inst.setPort(16400);
        inst = instanceRepository.save(inst);

        BackupRecord failedRec = new BackupRecord();
        failedRec.setInstanceId(inst.getId());
        failedRec.setFileName("failed-old-" + System.nanoTime() + ".jsonl.gz");
        failedRec.setStatus(BackupStatus.FAILED);
        failedRec.setRestoreStatus(RestoreStatus.NONE);
        failedRec.setCreatedAt(LocalDateTime.now().minusDays(30));
        failedRec = backupRecordRepository.save(failedRec);

        // 1. 真实 H2 SQL 校验：claimDeletion 必须允许认领过期 FAILED 记录
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Long failedRecId = failedRec.getId();
        Integer claimed = tx.execute(s -> backupRecordRepository.claimDeletion(failedRecId, LocalDateTime.now()));
        assertThat(claimed).isEqualTo(1);
        backupRecordRepository.deleteById(failedRecId);

        // 2. purge() 执行存储删除 I/O 时绝不能持有活跃数据库事务
        BackupRecord expiredFailed = new BackupRecord();
        expiredFailed.setInstanceId(inst.getId());
        expiredFailed.setFileName("failed-tx-check-" + System.nanoTime() + ".jsonl.gz");
        expiredFailed.setStatus(BackupStatus.FAILED);
        expiredFailed.setRestoreStatus(RestoreStatus.NONE);
        expiredFailed.setCreatedAt(LocalDateTime.now().minusDays(30));
        expiredFailed = backupRecordRepository.save(expiredFailed);

        AtomicBoolean txActiveDuringStorageIo = new AtomicBoolean(false);
        BackupStorageBackend backend = mock(BackupStorageBackend.class);
        when(backend.storageKey()).thenReturn("mock-s3");
        when(backend.listObjects()).thenAnswer(inv -> {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                txActiveDuringStorageIo.set(true);
            }
            return List.of();
        });
        when(backend.deleteIfExists(anyString())).thenAnswer(inv -> {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                txActiveDuringStorageIo.set(true);
            }
            return true;
        });

        BackupRetentionService retention = new BackupRetentionService(
                backupRecordRepository, instanceRepository, consoleProperties, backend, transactionManager);
        var report = retention.purge();
        assertThat(txActiveDuringStorageIo.get()).isFalse();
        assertThat(report.deleted()).isGreaterThanOrEqualTo(1);
        assertThat(backupRecordRepository.findById(expiredFailed.getId())).isEmpty();

        // 3. 手工 delete() 遇到存储层删除异常不得静默成功
        BackupRecord manual = new BackupRecord();
        manual.setInstanceId(inst.getId());
        manual.setFileName("manual-fail-" + System.nanoTime() + ".jsonl.gz");
        manual.setStatus(BackupStatus.SUCCESS);
        manual.setRestoreStatus(RestoreStatus.NONE);
        manual.setCreatedAt(LocalDateTime.now());
        manual = backupRecordRepository.save(manual);

        BackupStorageBackend failingBackend = mock(BackupStorageBackend.class);
        when(failingBackend.storageKey()).thenReturn("mock-s3-fail");
        doThrow(new IOException("S3 DeleteObject 503")).when(failingBackend).deleteIfExists(anyString());
        BackupRetentionService failingRetention = new BackupRetentionService(
                backupRecordRepository, instanceRepository, consoleProperties, failingBackend, transactionManager);
        Long manualId = manual.getId();
        assertThatThrownBy(() -> failingRetention.delete(manualId))
                .isInstanceOf(BusinessException.class);
        backupRecordRepository.deleteById(manualId);
    }

    @Test
    void p1_23_exportExecutorReleasesQuotaWhenInstanceMissingAndBackupExecutorUsesAbortPolicy() {
        BackupRecord rec = new BackupRecord();
        rec.setId(99001L);
        rec.setInstanceId(88001L);
        rec.setFileName("missing-inst.jsonl.gz");
        rec.setStatus(BackupStatus.RUNNING);

        BackupRecordRepository repo = mock(BackupRecordRepository.class);
        when(repo.findById(99001L)).thenReturn(java.util.Optional.of(rec));
        InstanceService instSvc = mock(InstanceService.class);
        when(instSvc.require(88001L)).thenThrow(BusinessException.notFound("实例不存在"));
        BackupCapacityService capSvc = mock(BackupCapacityService.class);
        BackupStorageBackend backend = mock(BackupStorageBackend.class);

        BackupExportExecutor executor = new BackupExportExecutor(
                repo, instSvc, mock(KeyspaceService.class), mock(RespGateway.class),
                objectMapper, consoleProperties, backend, capSvc);
        executor.runExport(99001L);

        verify(capSvc).release(99001L, 0L);
        assertThat(rec.getStatus()).isEqualTo(BackupStatus.FAILED);

        // AsyncConfig backupExecutor 严禁使用 CallerRunsPolicy（防止阻塞 Tomcat HTTP 线程）
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) new AsyncConfig().backupExecutor();
        try {
            assertThat(pool.getThreadPoolExecutor().getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void p1_23_backupCapacityColdStartConcurrentReserveDoesNotFail() throws Exception {
        backupReservationRepository.deleteAll();
        backupCapacityRepository.deleteAll();

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                long recId = 70000L + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return backupCapacityService.reserve(1L, recId, 1024L);
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                assertThat(f.get()).isNotNull();
            }
        } finally {
            pool.shutdownNow();
            backupReservationRepository.deleteAll();
        }
    }

    @Test
    void p1_25_and_p2_keyspaceNoOuterTxAlertValidationGlobalErrorsAndTerminalHistoryRbac() throws Exception {
        // 1. KeyspaceService 写方法不应带 @Transactional 避免持 DB 连接阻塞 RESP 并与 REQUIRES_NEW 死锁
        for (String name : List.of("delete", "expire", "setString", "setHashField", "deleteHashField")) {
            Method m = java.util.Arrays.stream(KeyspaceService.class.getDeclaredMethods())
                    .filter(method -> method.getName().equals(name))
                    .findFirst().orElseThrow();
            assertThat(m.isAnnotationPresent(Transactional.class))
                    .as("KeyspaceService.%s 不应带 @Transactional", name)
                    .isFalse();
        }

        // 2. AlertService 改名重名返回 409、NaN 阈值返回 400
        String baseName = "d1-alert-" + System.nanoTime();
        AlertRule r1 = alertService.create(new AlertRuleRequest(
                baseName + "-1", null, "qps", "GT", 100.0, 0, AlertLevel.WARN, true));
        AlertRule r2 = alertService.create(new AlertRuleRequest(
                baseName + "-2", null, "qps", "GT", 200.0, 0, AlertLevel.WARN, true));
        try {
            assertThatThrownBy(() -> alertService.update(r2.getId(), new AlertRuleRequest(
                    baseName + "-1", null, "qps", "GT", 200.0, 0, AlertLevel.WARN, true)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(409);

            assertThatThrownBy(() -> alertService.create(new AlertRuleRequest(
                    baseName + "-nan", null, "qps", "GT", Double.NaN, 0, AlertLevel.WARN, true)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(400);
        } finally {
            alertRuleRepository.deleteById(r1.getId());
            alertRuleRepository.deleteById(r2.getId());
        }

        // 3. GlobalExceptionHandler 非法 JSON 返回 400、500 不泄露底层异常明细
        User admin = TestUsers.ensure(userRepository, passwordEncoder, "d1-admin", "secret123", Role.ADMIN);
        User viewer = TestUsers.ensure(userRepository, passwordEncoder, "d1-viewer", "secret123", Role.VIEWER);
        String adminToken = jwtService.issue(admin);
        String viewerToken = jwtService.issue(viewer);

        mockMvc.perform(post("/api/v1/alerts/rules")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken-json"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/audit")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("page", "not-a-number"))
                .andExpect(status().isBadRequest());

        var internalResp = new GlobalExceptionHandler().handleOther(
                new RuntimeException("SQL grammar leak: SELECT password FROM sys_user"),
                new MockHttpServletRequest("GET", "/api/v1/test"),
                null);
        assertThat(internalResp.getBody().message()).doesNotContain("SQL", "sys_user", "password");

        // 4. 超长 email 返回 400 而非 MySQL 500
        String longEmail = "a".repeat(125) + "@x.com";
        mockMvc.perform(post("/api/v1/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"d1_long_email","password":"secret123","email":"%s","role":"VIEWER"}
                                """.formatted(longEmail)))
                .andExpect(status().isBadRequest());

        // 5. P2: GET /api/v1/terminal/history 拒绝 VIEWER（403）
        mockMvc.perform(get("/api/v1/terminal/history")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/terminal/history")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // 6. P2: BackupController purge 与 delete 均写入审计日志
        mockMvc.perform(post("/api/v1/backups/purge")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        assertThat(opLogRepository.findAll().stream()
                .anyMatch(l -> "BACKUP_PURGE".equals(l.getAction()))).isTrue();
    }

    @Test
    void p1_17_sseHubDisconnectsOnLocalRevocationAndHaHeartbeatTokenVersionMismatch() {
        User u = TestUsers.ensure(userRepository, passwordEncoder, "d1-sse-user", "secret123", Role.OPS);
        long initialVer = u.getTokenVersion();

        AtomicBoolean completed = new AtomicBoolean(false);
        DashboardSseHub hub = new DashboardSseHub(
                consoleProperties, metricPointRepository, instanceRepository, alertService,
                timeout -> new SseEmitter(timeout) {
                    @Override
                    public void send(SseEventBuilder builder) {
                        // noop in unit harness
                    }

                    @Override
                    public void complete() {
                        completed.set(true);
                    }
                });
        hub.setUserRepository(userRepository);

        // 1. 本地主动断开（模拟登出/改密/禁用/删号）
        hub.subscribe(u.getId(), 1L, initialVer);
        assertThat(hub.activeConnectionCount()).isEqualTo(1);
        int closed = hub.disconnectUser(u.getId(), "logout");
        assertThat(closed).isEqualTo(1);
        assertThat(completed.get()).isTrue();
        assertThat(hub.activeConnectionCount()).isZero();

        // 2. HA 跨副本场景：对端副本已递增 tokenVersion，本副本心跳复核必须立即断开连接
        completed.set(false);
        hub.subscribe(u.getId(), 1L, initialVer);
        assertThat(hub.activeConnectionCount()).isEqualTo(1);
        u.bumpTokenVersion();
        userRepository.save(u);

        hub.sendHeartbeats();
        assertThat(completed.get()).isTrue();
        assertThat(hub.activeConnectionCount()).isZero();
    }

    @Test
    void p1_20_flywayV16CreatesMetricPointInstanceIdIndexOnH2MysqlMode() throws Exception {
        String jdbcUrl = "jdbc:h2:mem:flyway_v16_check;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Flyway flyway = Flyway.configure()
                .dataSource(jdbcUrl, "sa", "")
                .locations("classpath:db/migration")
                .load();
        List<String> versions = Arrays.stream(flyway.info().pending())
                .map(MigrationInfo::getVersion)
                .map(Object::toString)
                .toList();
        assertThat(versions).contains("15", "16");
        assertThat(Integer.parseInt(versions.get(versions.size() - 1))).isGreaterThanOrEqualTo(16);

        String v1Ddl = Files.readString(
                Path.of("src", "main", "resources", "db", "migration", "V1__init.sql"), StandardCharsets.UTF_8);
        String v16Ddl = Files.readString(
                Path.of("src", "main", "resources", "db", "migration", "V16__metric_point_instance_id_idx.sql"),
                StandardCharsets.UTF_8);
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute(v1Ddl);
            st.execute(v16Ddl);
            try (ResultSet rs = st.executeQuery(
                    "SELECT INDEX_NAME FROM INFORMATION_SCHEMA.INDEXES "
                            + "WHERE LOWER(TABLE_NAME) = 'metric_point' "
                            + "AND LOWER(INDEX_NAME) = 'idx_metric_point_instance_id'")) {
                assertThat(rs.next()).isTrue();
            }
        }
    }

    @Test
    void p1_21_pinnedK8sHttpClientConnectsDirectlyWithoutSecondDnsLookupAndCacheRetainsOnlyActive() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/apis/tieringkv.io/v1/namespaces/default/tieringkvclusters", exchange -> {
            byte[] resp = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            // 使用根本无法 DNS 解析的域名，但把连接目标固定到已校验的 127.0.0.1 -> 证明绝无二次 DNS 查询
            URI unresolvableUri = URI.create(
                    "http://pinned-only.k8s.invalid:" + port
                            + "/apis/tieringkv.io/v1/namespaces/default/tieringkvclusters");
            PinnedK8sHttpClient.HttpResponseData data = PinnedK8sHttpClient.send(
                    InetAddress.getByName("127.0.0.1"),
                    unresolvableUri, "GET", "test-token", null, null, 2000, 2000);
            assertThat(data.statusCode()).isEqualTo(200);
            assertThat(data.body()).isEqualTo("{\"items\":[]}");
        } finally {
            server.stop(0);
        }

        // HA 对账 retainOnly 必须驱逐对端已删/禁目标，同时保留 default 与仍启用的目标
        K8sTargetClientCache cache = new K8sTargetClientCache();
        try {
            cache.getOrCreate("default", "https://10.0.0.1:6443", null, null, 2000);
            cache.getOrCreate("prod-a", "https://10.0.0.2:6443", null, null, 2000);
            cache.getOrCreate("prod-deleted", "https://10.0.0.3:6443", null, null, 2000);
            int evicted = cache.retainOnly(Set.of("prod-a"));
            assertThat(evicted).isEqualTo(1);
            assertThat(cache.contains("default")).isTrue();
            assertThat(cache.contains("prod-a")).isTrue();
            assertThat(cache.contains("prod-deleted")).isFalse();
        } finally {
            cache.closeAll();
        }
    }

    @Test
    void p1_23_scheduleLeaseTtlExceedsPollIntervalAndAtomicClaimPreventsDoubleTrigger() {
        assertThat(BackupScheduleService.SCHEDULE_LEASE_TTL).isGreaterThanOrEqualTo(Duration.ofSeconds(60));

        BackupSchedule schedule = new BackupSchedule();
        schedule.setInstanceId(1L);
        schedule.setName("d1-atomic-" + System.nanoTime());
        schedule.setCronExpression("0 0 2 * * *");
        schedule.setMode(BackupScheduleMode.CHECKPOINT);
        schedule.setRetentionCount(3);
        schedule.setEnabled(true);
        schedule.setNextRunAt(LocalDateTime.now().minusMinutes(1));
        schedule = backupScheduleRepository.save(schedule);

        try {
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime next = now.plusHours(1);
            int first = backupScheduleRepository.claimDueSchedule(schedule.getId(), now, next);
            int second = backupScheduleRepository.claimDueSchedule(schedule.getId(), now, next);
            assertThat(first).isEqualTo(1);
            assertThat(second).isZero();
        } finally {
            backupScheduleRepository.deleteById(schedule.getId());
        }
    }

    @Test
    void p1_25_applicationYmlEnlargesHikariAndSchedulingPools() throws Exception {
        String yaml = Files.readString(Path.of("src", "main", "resources", "application.yml"), StandardCharsets.UTF_8);
        assertThat(yaml).contains("CONSOLE_SCHEDULING_POOL_SIZE:8");
        assertThat(yaml).contains("CONSOLE_DB_MAX_POOL_SIZE:20");
    }
}
