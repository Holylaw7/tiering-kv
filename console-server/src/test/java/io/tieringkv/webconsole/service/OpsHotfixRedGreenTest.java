package io.tieringkv.webconsole.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.common.GlobalExceptionHandler;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.observability.ConsoleJsonLinesEncoder;
import io.tieringkv.webconsole.observability.LogRateLimiter;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.JwtService;
import io.tieringkv.webconsole.security.LoginAttemptGuard;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.service.OpsLogQueryService.WarnErrorCollection;
import io.tieringkv.webconsole.web.dto.LoginRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.DiagBundleRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelUpdateRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogPageView;
import io.tieringkv.webconsole.web.dto.SystemInfoView;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.KeyValuePair;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v7.3.4 Hotfix Red -> Green 全量回归测试集（覆盖 F-01 ~ F-10 与 2 处残余加固）。
 */
class OpsHotfixRedGreenTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void f01StaleAutoRevertHookInterleavingAndConcurrentStressNeverLeakDebugOrTrace() throws Exception {
        ConsoleProperties props = new ConsoleProperties();
        AuditService auditSvc = mock(AuditService.class);
        DynamicLogLevelService svc = new DynamicLogLevelService(props, auditSvc);
        String loggerName = "io.tieringkv.webconsole.service.F01RaceTestLogger";
        Logger logbackLogger = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(loggerName);
        Level initial = Level.INFO;
        logbackLogger.setLevel(initial);
        try {
            // 1. 交错二：更新 DEBUG -> 更新 TRACE -> 调用旧任务的 autoRevert(gen1)，断言 TRACE 覆盖仍在
            svc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", 5));
            long gen1 = svc.currentGeneration(loggerName);
            svc.update(new LogLevelUpdateRequest(loggerName, "TRACE", 5));
            long gen2 = svc.currentGeneration(loggerName);
            assertThat(gen2).isGreaterThan(gen1);

            assertThat(svc.autoRevert(loggerName, gen1)).isFalse();
            assertThat(logbackLogger.getLevel()).isEqualTo(Level.TRACE);
            assertThat(svc.state().activeOverrides()).hasSize(1);

            // 调用当前 generation 的 autoRevert 正常恢复到最初原级 INFO
            assertThat(svc.autoRevert(loggerName, gen2)).isTrue();
            assertThat(logbackLogger.getLevel()).isEqualTo(initial);
            assertThat(svc.state().activeOverrides()).isEmpty();

            // 2. 交错一：锁内 hook 在 remove 后暂停，同时并发 update(TRACE)，断言新覆盖记录的 original 仍是 INFO
            svc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", 5));
            long genBeforeHook = svc.currentGeneration(loggerName);
            CountDownLatch enteredHook = new CountDownLatch(1);
            CountDownLatch releaseHook = new CountDownLatch(1);
            svc.setAfterRemoveHook(() -> {
                enteredHook.countDown();
                try {
                    releaseHook.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Boolean> revertFuture = pool.submit(() -> svc.autoRevert(loggerName, genBeforeHook));
                assertThat(enteredHook.await(2, TimeUnit.SECONDS)).isTrue();
                Future<String> updateOriginalFuture = pool.submit(() ->
                        svc.update(new LogLevelUpdateRequest(loggerName, "TRACE", 5)).originalLevel());
                // 让并发 update 阻塞在 stateLock 上片刻，再放行 autoRevert
                Thread.sleep(30L);
                releaseHook.countDown();

                assertThat(revertFuture.get(2, TimeUnit.SECONDS)).isTrue();
                String capturedOriginal = updateOriginalFuture.get(2, TimeUnit.SECONDS);
                assertThat(capturedOriginal).isEqualTo("INFO");
                long traceGen = svc.currentGeneration(loggerName);
                svc.setAfterRemoveHook(null);
                assertThat(svc.autoRevert(loggerName, traceGen)).isTrue();
                assertThat(logbackLogger.getLevel()).isEqualTo(initial);

                // 3. 双线程高并发 update / autoRevert / revert 压力回归
                AtomicReference<Throwable> err = new AtomicReference<>();
                Future<?> t1 = pool.submit(() -> {
                    try {
                        for (int i = 0; i < 60; i++) {
                            svc.update(new LogLevelUpdateRequest(loggerName, i % 2 == 0 ? "DEBUG" : "TRACE", 5));
                            long g = svc.currentGeneration(loggerName);
                            if (i % 3 == 0 && g > 0) {
                                svc.autoRevert(loggerName, g);
                            }
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                });
                Future<?> t2 = pool.submit(() -> {
                    try {
                        for (int i = 0; i < 60; i++) {
                            long g = svc.currentGeneration(loggerName);
                            if (i % 2 == 0) {
                                svc.revert(loggerName);
                            } else if (g > 0) {
                                svc.autoRevert(loggerName, g);
                            }
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                });
                t1.get(5, TimeUnit.SECONDS);
                t2.get(5, TimeUnit.SECONDS);
                assertThat(err.get()).isNull();
                svc.revert(loggerName);
                assertThat(logbackLogger.getLevel()).isEqualTo(initial);
                assertThat(svc.state().activeOverrides()).isEmpty();
            } finally {
                svc.setAfterRemoveHook(null);
                pool.shutdownNow();
            }
        } finally {
            logbackLogger.setLevel(initial);
            svc.shutdown();
        }
    }

    @Test
    void f04ShutdownScheduleFailureAndConcurrentShutdownUpdateNeverLeakLevel() throws Exception {
        ConsoleProperties props = new ConsoleProperties();
        AuditService auditSvc = mock(AuditService.class);
        String loggerName = "io.tieringkv.webconsole.service.F04TestLogger";
        Logger logbackLogger = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(loggerName);
        Level initial = Level.INFO;
        logbackLogger.setLevel(initial);

        // 1. update(DEBUG) -> shutdown() -> 恢复原级 -> 再 update 被拒绝且不改级别
        DynamicLogLevelService svc = new DynamicLogLevelService(props, auditSvc);
        try {
            svc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", 5));
            assertThat(logbackLogger.getLevel()).isEqualTo(Level.DEBUG);
            svc.shutdown();
            assertThat(logbackLogger.getLevel()).isEqualTo(initial);
            assertThat(svc.state().activeOverrides()).isEmpty();

            assertThatThrownBy(() -> svc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", 5)))
                    .isInstanceOf(BusinessException.class);
            assertThat(logbackLogger.getLevel()).isEqualTo(initial);
            assertThat(svc.state().activeOverrides()).isEmpty();
        } finally {
            logbackLogger.setLevel(initial);
            svc.shutdown();
        }

        // 2. 可控 Executor 拒绝调度：先 schedule 再 setLevel，失败时原级别与状态完全未受污染
        ScheduledExecutorService rejectingScheduler = mock(ScheduledExecutorService.class);
        when(rejectingScheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenThrow(new RejectedExecutionException("scheduler closed"));
        DynamicLogLevelService rejectingSvc = new DynamicLogLevelService(props, auditSvc, rejectingScheduler);
        try {
            assertThatThrownBy(() -> rejectingSvc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", 5)))
                    .isInstanceOf(BusinessException.class);
            assertThat(logbackLogger.getLevel()).isEqualTo(initial);
            assertThat(rejectingSvc.state().activeOverrides()).isEmpty();
        } finally {
            logbackLogger.setLevel(initial);
            rejectingSvc.shutdown();
        }

        // 3. 并发 update 与 shutdown 交替：结束后最终级别恒等于初始值且无残留覆盖
        for (int round = 0; round < 10; round++) {
            DynamicLogLevelService raceSvc = new DynamicLogLevelService(props, auditSvc);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            try {
                Future<?> updater = pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 20; i++) {
                            try {
                                raceSvc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", 5));
                            } catch (BusinessException ignored) {
                                // 关闭后被拒绝属预期行为
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                });
                Future<?> killer = pool.submit(() -> {
                    try {
                        start.await();
                        raceSvc.shutdown();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                });
                start.countDown();
                updater.get(3, TimeUnit.SECONDS);
                killer.get(3, TimeUnit.SECONDS);
                assertThat(logbackLogger.getLevel()).isEqualTo(initial);
                assertThat(raceSvc.state().activeOverrides()).isEmpty();
            } finally {
                pool.shutdownNow();
                raceSvc.shutdown();
                logbackLogger.setLevel(initial);
            }
        }
    }

    @Test
    void f02DiagBundleRedactsAllSlowLogRawArgsSanitizesMessageAndOmitsInstanceWhenNull(@TempDir Path tempDir) throws Exception {
        Path logDir = tempDir.resolve("logs");
        Files.createDirectories(logDir);
        ConsoleProperties props = new ConsoleProperties();
        props.getOps().setLogDir(logDir.toString());
        OpsLogQueryService querySvc = new OpsLogQueryService(props, objectMapper);
        SlowLogService slowLogSvc = mock(SlowLogService.class);
        SystemInfoService sysInfoSvc = mock(SystemInfoService.class);
        AuditService auditSvc = mock(AuditService.class);

        when(slowLogSvc.list(eq(7L), anyInt())).thenReturn(new SlowLogService.SlowLogView(
                true,
                4L,
                List.of(
                        new SlowLogService.SlowLogEntryView(1L, 1795420001L, 9000L, "SET",
                                List.of("SET", "app:jwt-secret", "SENTINEL_JWT_SECRET_999")),
                        new SlowLogService.SlowLogEntryView(2L, 1795420002L, 8000L, "MSET",
                                List.of("MSET", "db:password", "SENTINEL_DB_PASS_888")),
                        new SlowLogService.SlowLogEntryView(3L, 1795420003L, 7000L, "CONFIG",
                                List.of("CONFIG", "SET", "masterauth", "SENTINEL_MASTERAUTH_777")),
                        new SlowLogService.SlowLogEntryView(4L, 1795420004L, 6000L, "AUTH",
                                List.of("auth", "<redacted>"))
                ),
                "upstream warning password=SENTINEL_MSG_PASS_666"));
        when(sysInfoSvc.snapshot(eq(7L))).thenReturn(null);

        DiagBundleService diagSvc = new DiagBundleService(
                props, querySvc, slowLogSvc, sysInfoSvc, auditSvc, objectMapper, null);
        byte[] zip = diagSvc.buildBundle(new DiagBundleRequest(7L, 50, 32));
        Map<String, String> entries = unzip(zip);

        String slowlogJson = entries.get("instance/slowlog.json");
        assertThat(slowlogJson).isNotNull();
        // 所有 ZIP 条目中均不得出现任何哨兵明文
        for (String content : entries.values()) {
            assertThat(content)
                    .doesNotContain("SENTINEL_JWT_SECRET_999")
                    .doesNotContain("SENTINEL_DB_PASS_888")
                    .doesNotContain("SENTINEL_MASTERAUTH_777")
                    .doesNotContain("SENTINEL_MSG_PASS_666");
        }

        JsonNode root = objectMapper.readTree(slowlogJson);
        assertThat(root.path("entries").size()).isEqualTo(4);
        for (JsonNode entry : root.path("entries")) {
            for (JsonNode arg : entry.path("args")) {
                assertThat(arg.asString()).isEqualTo("<redacted>");
            }
        }

        // 无 instanceId 时不写任何 instance/* 条目
        Map<String, String> selfEntries = unzip(diagSvc.buildBundle(new DiagBundleRequest(null, 50, 32)));
        assertThat(selfEntries.keySet()).noneMatch(name -> name.startsWith("instance/"));
    }

    @Test
    void f03ControlPlaneRateLimitAnd4xxWarnLogsAreThrottledAndLimiterRecoversAcrossWindows() {
        // 0. LogRateLimiter 确定性跨窗口测试
        AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(5L));
        LogRateLimiter limiter = new LogRateLimiter(LogRateLimiter.DEFAULT_INTERVAL_NANOS, clock::get);
        assertThat(limiter.tryAcquire()).isEqualTo(0L);
        for (int i = 0; i < 25; i++) {
            assertThat(limiter.tryAcquire()).isEqualTo(-1L);
        }
        assertThat(limiter.suppressedCount()).isEqualTo(25L);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1L));
        assertThat(limiter.tryAcquire()).isEqualTo(25L);
        assertThat(limiter.suppressedCount()).isZero();

        // 1. GlobalExceptionHandler 4xx / 403 / 401 WARN 限频
        Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        Level prevHandlerLevel = handlerLogger.getLevel();
        handlerLogger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> handlerAppender = new ListAppender<>();
        handlerAppender.start();
        handlerLogger.addAppender(handlerAppender);
        try {
            GlobalExceptionHandler handler = new GlobalExceptionHandler();
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            for (int i = 0; i < 100; i++) {
                handler.handleBusiness(BusinessException.tooManyRequests("rate limited"), req);
            }
            assertThat(handlerAppender.list.size()).isLessThanOrEqualTo(3);

            handlerAppender.list.clear();
            for (int i = 0; i < 50; i++) {
                handler.handleAccessDenied(new AccessDeniedException("denied"), req);
                handler.handleAuth(new BadCredentialsException("bad"), req);
            }
            assertThat(handlerAppender.list.size()).isLessThanOrEqualTo(3);
        } finally {
            handlerLogger.detachAppender(handlerAppender);
            handlerAppender.stop();
            handlerLogger.setLevel(prevHandlerLevel);
        }

        // 2. AuthService IP 限流与用户限流命中分支 WARN 均受 1s CAS 限频保护
        Logger authLogger = (Logger) LoggerFactory.getLogger(AuthService.class);
        Level prevAuthLevel = authLogger.getLevel();
        authLogger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> authAppender = new ListAppender<>();
        authAppender.start();
        authLogger.addAppender(authAppender);
        try {
            UserRepository userRepo = mock(UserRepository.class);
            PasswordEncoder encoder = mock(PasswordEncoder.class);
            JwtService jwtService = mock(JwtService.class);
            AuditService auditService = mock(AuditService.class);
            LoginAttemptGuard guard = mock(LoginAttemptGuard.class);
            when(guard.tryAcquireIpAttempt(anyString())).thenReturn(false);
            when(guard.remainingIpSeconds(anyString())).thenReturn(60L);
            AuthService authService = new AuthService(userRepo, encoder, jwtService, auditService, guard);
            for (int i = 0; i < 50; i++) {
                assertThatThrownBy(() -> authService.login(new LoginRequest("admin", "bad"), "10.0.0.9"))
                        .isInstanceOf(BusinessException.class);
            }
            assertThat(authAppender.list.size()).isLessThanOrEqualTo(3);

            authAppender.list.clear();
            when(guard.tryAcquireIpAttempt(anyString())).thenReturn(true);
            when(guard.tryAcquireUserAttempt(anyString(), anyString())).thenReturn(false);
            when(guard.remainingSeconds(anyString(), anyString())).thenReturn(60L);
            for (int i = 0; i < 50; i++) {
                assertThatThrownBy(() -> authService.login(new LoginRequest("admin", "bad"), "10.0.0.9"))
                        .isInstanceOf(BusinessException.class);
            }
            assertThat(authAppender.list.size()).isLessThanOrEqualTo(3);
        } finally {
            authLogger.detachAppender(authAppender);
            authAppender.stop();
            authLogger.setLevel(prevAuthLevel);
        }
    }

    @Test
    void f05RedactorAndEncoderMaskJsonQuotedSecretsCtxKeysAndUrlPathTokens() throws Exception {
        String jsonPayload = "{\"password\":\"SENTINEL_JSON_PW\",\"token\": \"SENTINEL_JSON_TOK\","
                + "\"clientSecret\":123456,\"hasPassword\":true,\"user\":\"alice\"}";
        String maskedJson = SensitiveValueRedactor.sanitizeField(jsonPayload, 512);
        assertThat(maskedJson)
                .doesNotContain("SENTINEL_JSON_PW")
                .doesNotContain("SENTINEL_JSON_TOK")
                .doesNotContain("123456");
        JsonNode jsonNode = objectMapper.readTree(maskedJson);
        assertThat(jsonNode.path("user").asString()).isEqualTo("alice");
        assertThat(jsonNode.path("hasPassword").asBoolean()).isTrue();
        assertThat(jsonNode.path("password").asString()).isEqualTo("***");
        assertThat(jsonNode.path("clientSecret").asString()).isEqualTo("***");

        String escapedJson = "resp={\\\"password\\\":\\\"SENTINEL_ESC_PW\\\"}";
        assertThat(SensitiveValueRedactor.sanitizeField(escapedJson, 512)).doesNotContain("SENTINEL_ESC_PW");

        String quoted = "password=\"SENTINEL_DQ_PW\" credential='SENTINEL_SQ_CRED' token=\"SENTINEL_UNCLOSED";
        String maskedQuoted = SensitiveValueRedactor.sanitizeField(quoted, 512);
        assertThat(maskedQuoted)
                .doesNotContain("SENTINEL_DQ_PW")
                .doesNotContain("SENTINEL_SQ_CRED")
                .doesNotContain("SENTINEL_UNCLOSED");

        String mixedUrl = "webhook failed HTTpS://user:pass@hooks.example.invalid:8443/services/T000/B000/SENTINEL_PATH_TOKEN?k=v#f";
        String maskedUrl = SensitiveValueRedactor.sanitizeField(mixedUrl, 512);
        assertThat(maskedUrl)
                .doesNotContain("SENTINEL_PATH_TOKEN")
                .doesNotContain("user:pass")
                .contains("https://hooks.example.invalid:8443");

        ConsoleJsonLinesEncoder encoder = new ConsoleJsonLinesEncoder();
        LoggerContext lc = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger logger = lc.getLogger("io.tieringkv.webconsole.service.AuthService");
        LoggingEvent ev = new LoggingEvent(Logger.FQCN, logger, Level.WARN, "ctx secret test", null, null);
        ev.addKeyValuePair(new KeyValuePair("password", "SENTINEL_BARE_CTX_PW"));
        ev.addKeyValuePair(new KeyValuePair("accessToken", "SENTINEL_BARE_CTX_TOK"));
        ev.addKeyValuePair(new KeyValuePair("hasPassword", true));
        ev.addKeyValuePair(new KeyValuePair("s3CredentialsConfigured", true));
        String line = new String(encoder.encode(ev), StandardCharsets.UTF_8);
        assertThat(line)
                .doesNotContain("SENTINEL_BARE_CTX_PW")
                .doesNotContain("SENTINEL_BARE_CTX_TOK");
        JsonNode parsed = objectMapper.readTree(line);
        assertThat(parsed.path("ctx").path("password").asString()).isEqualTo("***");
        assertThat(parsed.path("ctx").path("accessToken").asString()).isEqualTo("***");
        assertThat(parsed.path("ctx").path("hasPassword").asBoolean()).isTrue();
        assertThat(parsed.path("ctx").path("s3CredentialsConfigured").asBoolean()).isTrue();
    }

    @Test
    void f06CollectRecentWarnErrorUsesJsonNodeRedactionAndPreservesValidJson(@TempDir Path tempDir) throws Exception {
        Path logDir = tempDir.resolve("logs");
        Files.createDirectories(logDir);

        ConsoleJsonLinesEncoder encoder = new ConsoleJsonLinesEncoder();
        LoggerContext lc = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger logger = lc.getLogger("io.tieringkv.webconsole.service.AuthService");

        LoggingEvent urlEvent = new LoggingEvent(Logger.FQCN, logger, Level.WARN,
                "webhook call failed https://hooks.example.invalid/hook/SENTINEL_PATH?token=SENTINEL_Q_TOK", null, null);
        urlEvent.addKeyValuePair(new KeyValuePair(OpsStructuredLog.KV_EVENT_CODE, OpsEventCode.GENERAL.name()));

        LoggingEvent quotedUserEvent = new LoggingEvent(Logger.FQCN, logger, Level.WARN,
                "登录认证失败", null, null);
        quotedUserEvent.addKeyValuePair(new KeyValuePair(OpsStructuredLog.KV_EVENT_CODE, OpsEventCode.AUTH_LOGIN_FAIL.name()));
        quotedUserEvent.addKeyValuePair(new KeyValuePair("username", "password=\"SENTINEL_U_PW"));

        // 第三方/外部 JSONL 直接含明文 ctx.password 和 query URL
        String thirdPartyLine = "{\"ts\":\"2026-12-27T04:00:00.000Z\",\"level\":\"ERROR\",\"service\":\"ext\","
                + "\"module\":\"console\",\"eventCode\":\"GENERAL\","
                + "\"msg\":\"call https://api.example.invalid/v1/secret?sig=SENTINEL_EXT_SIG\","
                + "\"ctx\":{\"password\":\"SENTINEL_EXT_PW\",\"nested\":{\"token\":\"SENTINEL_NESTED_TOK\"},"
                + "\"arr\":[\"https://hooks.example.invalid/services/SENTINEL_ARR_TOK\"]}}\n";

        String encodedLines = new String(encoder.encode(urlEvent), StandardCharsets.UTF_8)
                + new String(encoder.encode(quotedUserEvent), StandardCharsets.UTF_8)
                + thirdPartyLine;
        Files.writeString(logDir.resolve("console-server.jsonl"), encodedLines, StandardCharsets.UTF_8);

        ConsoleProperties props = new ConsoleProperties();
        props.getOps().setLogDir(logDir.toString());
        OpsLogQueryService svc = new OpsLogQueryService(props, objectMapper);

        WarnErrorCollection collected = svc.collectRecentWarnError(10, 65536);
        assertThat(collected.lines()).hasSize(3);
        assertThat(collected.truncated()).isFalse();
        for (String line : collected.lines()) {
            JsonNode node = objectMapper.readTree(line);
            assertThat(node.isObject()).isTrue();
            assertThat(line)
                    .doesNotContain("SENTINEL_PATH")
                    .doesNotContain("SENTINEL_Q_TOK")
                    .doesNotContain("SENTINEL_U_PW")
                    .doesNotContain("SENTINEL_EXT_SIG")
                    .doesNotContain("SENTINEL_EXT_PW")
                    .doesNotContain("SENTINEL_NESTED_TOK")
                    .doesNotContain("SENTINEL_ARR_TOK");
        }
    }

    @Test
    void f07ManifestReportsAllTruncationSourcesAndKeepsEveryJsonEntryValidUnder64KiBBudget(@TempDir Path tempDir) throws Exception {
        Path logDir = tempDir.resolve("logs");
        Files.createDirectories(logDir);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("{\"ts\":\"2026-12-27T03:00:00.000Z\",\"level\":\"ERROR\",\"service\":\"console-server\",")
                    .append("\"module\":\"console\",\"eventCode\":\"GENERAL\",\"msg\":\"err ")
                    .append("m".repeat(150)).append("\",\"ctx\":{\"i\":").append(i).append("}}\n");
        }
        Files.writeString(logDir.resolve("console-server.jsonl"), sb.toString(), StandardCharsets.UTF_8);

        ConsoleProperties props = new ConsoleProperties();
        props.getOps().setLogDir(logDir.toString());
        props.getOps().setDiagMaxBundleBytes(64 * 1024);
        OpsLogQueryService querySvc = new OpsLogQueryService(props, objectMapper);
        SlowLogService slowLogSvc = mock(SlowLogService.class);
        SystemInfoService sysInfoSvc = mock(SystemInfoService.class);
        AuditService auditSvc = mock(AuditService.class);

        // 1. maxLogEntries 命中必须令 manifest.truncated = true 且记录原因
        DiagBundleService diag1 = new DiagBundleService(
                props, querySvc, slowLogSvc, sysInfoSvc, auditSvc, objectMapper, null);
        Map<String, String> entries1 = unzip(diag1.buildBundle(new DiagBundleRequest(null, 10, 32)));
        JsonNode manifest1 = objectMapper.readTree(entries1.get("manifest.json"));
        assertThat(manifest1.path("truncated").asBoolean()).isTrue();
        assertThat(manifest1.path("truncatedReasons").toString()).contains("logs:max_entries");

        // 2. 恰好完整（40 条 WARN/ERROR，maxLogEntries=40）时 manifest.truncated = false
        ConsoleProperties exactProps = new ConsoleProperties();
        exactProps.getOps().setLogDir(logDir.toString());
        exactProps.getOps().setDiagMaxBundleBytes(10 * 1024 * 1024);
        DiagBundleService diagExact = new DiagBundleService(
                exactProps, new OpsLogQueryService(exactProps, objectMapper),
                slowLogSvc, sysInfoSvc, auditSvc, objectMapper, null);
        Map<String, String> exactEntries = unzip(diagExact.buildBundle(new DiagBundleRequest(null, 40, 32)));
        JsonNode exactManifest = objectMapper.readTree(exactEntries.get("manifest.json"));
        assertThat(exactManifest.path("truncated").asBoolean()).isFalse();
        assertThat(exactManifest.path("logEntriesExported").asInt()).isEqualTo(40);

        // 3. 低 queryMaxScanLines 命中扫描上限必须令 manifest.truncated = true
        Path bigScanDir = tempDir.resolve("scan-limit-logs");
        Files.createDirectories(bigScanDir);
        StringBuilder scanSb = new StringBuilder();
        for (int i = 0; i < 150; i++) {
            scanSb.append("{\"ts\":\"2026-12-27T03:00:00.000Z\",\"level\":\"INFO\",\"service\":\"console-server\",")
                    .append("\"module\":\"console\",\"eventCode\":\"GENERAL\",\"msg\":\"info\",\"ctx\":{}}\n");
        }
        Files.writeString(bigScanDir.resolve("console-server.jsonl"), scanSb.toString(), StandardCharsets.UTF_8);
        ConsoleProperties lowScanProps = new ConsoleProperties();
        lowScanProps.getOps().setLogDir(bigScanDir.toString());
        lowScanProps.getOps().setQueryMaxScanLines(100);
        DiagBundleService diagScan = new DiagBundleService(
                lowScanProps, new OpsLogQueryService(lowScanProps, objectMapper),
                slowLogSvc, sysInfoSvc, auditSvc, objectMapper, null);
        JsonNode scanManifest = objectMapper.readTree(
                unzip(diagScan.buildBundle(new DiagBundleRequest(null, 50, 32))).get("manifest.json"));
        assertThat(scanManifest.path("truncated").asBoolean()).isTrue();
        assertThat(scanManifest.path("truncatedReasons").toString()).contains("logs:max_scan_lines");

        // 4. Prometheus > 1 MiB 必须令 manifest.truncated = true 且记录原因
        PrometheusMeterRegistry prom = mock(PrometheusMeterRegistry.class);
        when(prom.scrape()).thenReturn("# HELP m test\n" + "metric_a 1\n".repeat(110_000));
        DiagBundleService diagProm = new DiagBundleService(
                exactProps, new OpsLogQueryService(exactProps, objectMapper),
                slowLogSvc, sysInfoSvc, auditSvc, objectMapper, prom);
        JsonNode promManifest = objectMapper.readTree(
                unzip(diagProm.buildBundle(new DiagBundleRequest(null, 500, 32))).get("manifest.json"));
        assertThat(promManifest.path("truncated").asBoolean()).isTrue();
        assertThat(promManifest.path("truncatedReasons").toString()).contains("max_prometheus_bytes");

        // 5. 64 KiB bundle 预算下所有 .json 与 .jsonl 条目必须 100% 合法可解析
        List<SlowLogService.SlowLogEntryView> hugeSlow = java.util.stream.IntStream.range(0, 200)
                .mapToObj(i -> new SlowLogService.SlowLogEntryView(
                        i, 1795420000L + i, 5000L, "GET", List.of("GET", "key-" + "x".repeat(200))))
                .toList();
        when(slowLogSvc.list(eq(5L), anyInt()))
                .thenReturn(new SlowLogService.SlowLogView(true, 200L, hugeSlow, null));
        Map<String, String> hugeCfg = new LinkedHashMap<>();
        for (int i = 0; i < 400; i++) {
            hugeCfg.put("cfg_key_" + i, "val_" + "y".repeat(100));
        }
        when(sysInfoSvc.snapshot(eq(5L))).thenReturn(new SystemInfoView(
                null, null, null, null, null, List.of(), hugeCfg, List.of(), Map.of()));

        DiagBundleService diagBounded = new DiagBundleService(
                props, querySvc, slowLogSvc, sysInfoSvc, auditSvc, objectMapper, prom);
        Map<String, String> boundedEntries = unzip(diagBounded.buildBundle(new DiagBundleRequest(5L, 500, 200)));
        for (Map.Entry<String, String> e : boundedEntries.entrySet()) {
            if (e.getKey().endsWith(".json")) {
                assertThat(objectMapper.readTree(e.getValue()).isObject())
                        .as("JSON entry must stay valid under 64KiB budget: " + e.getKey())
                        .isTrue();
            } else if (e.getKey().endsWith(".jsonl")) {
                for (String line : e.getValue().split("\n")) {
                    if (!line.isBlank()) {
                        assertThat(objectMapper.readTree(line).isObject()).isTrue();
                    }
                }
            }
        }
        assertThat(objectMapper.readTree(boundedEntries.get("manifest.json")).path("truncated").asBoolean()).isTrue();

        // 6. 无大 Prometheus 挤占预算时，SlowLog 与 SystemInfo 各自触发记录/键值边界裁剪并保持合法 JSON
        Path tinyLogDir = tempDir.resolve("tiny-logs");
        Files.createDirectories(tinyLogDir);
        ConsoleProperties trimProps = new ConsoleProperties();
        trimProps.getOps().setLogDir(tinyLogDir.toString());
        trimProps.getOps().setDiagMaxBundleBytes(64 * 1024);

        List<SlowLogService.SlowLogEntryView> bigSlowEntries = java.util.stream.IntStream.range(0, 500)
                .mapToObj(i -> new SlowLogService.SlowLogEntryView(
                        i, 1795420000L + i, 5000L, "GET",
                        List.of("GET", "k1", "k2", "k3", "k4", "k5")))
                .toList();
        when(slowLogSvc.list(eq(6L), anyInt()))
                .thenReturn(new SlowLogService.SlowLogView(true, 500L, bigSlowEntries, null));
        when(sysInfoSvc.snapshot(eq(6L))).thenReturn(new SystemInfoView(
                null, null, null, null, null, List.of(), hugeCfg, List.of(), Map.of()));

        PrometheusMeterRegistry failingProm = mock(PrometheusMeterRegistry.class);
        when(failingProm.scrape()).thenThrow(new RuntimeException("prom error"));
        DiagBundleService diagTrim = new DiagBundleService(
                trimProps, new OpsLogQueryService(trimProps, objectMapper),
                slowLogSvc, sysInfoSvc, auditSvc, objectMapper, failingProm);
        Map<String, String> trimmedEntries = unzip(diagTrim.buildBundle(new DiagBundleRequest(6L, 500, 256)));
        JsonNode slowNode = objectMapper.readTree(trimmedEntries.get("instance/slowlog.json"));
        assertThat(slowNode.path("truncated").asBoolean()).isTrue();
        assertThat(slowNode.path("entries").size()).isGreaterThan(0);
        if (trimmedEntries.containsKey("instance/system-info-redacted.json")) {
            assertThat(objectMapper.readTree(trimmedEntries.get("instance/system-info-redacted.json")).isObject())
                    .isTrue();
        }
        assertThat(trimmedEntries.get("manifest.json")).contains("prometheus 采集失败");

        // 单独触发 SystemInfo 键值边界裁剪（无 SlowLog 挤占预算）
        when(slowLogSvc.list(eq(8L), anyInt()))
                .thenReturn(new SlowLogService.SlowLogView(true, 0L, List.of(), null));
        Map<String, String> giantCfg = new LinkedHashMap<>();
        for (int i = 0; i < 600; i++) {
            giantCfg.put("cfg_item_" + i, "v".repeat(120));
        }
        when(sysInfoSvc.snapshot(eq(8L))).thenReturn(new SystemInfoView(
                null, null, null, null, null, List.of(), giantCfg, List.of(), Map.of()));
        Map<String, String> sysTrimEntries = unzip(diagTrim.buildBundle(new DiagBundleRequest(8L, 500, 32)));
        JsonNode sysTrimNode = objectMapper.readTree(sysTrimEntries.get("instance/system-info-redacted.json"));
        assertThat(sysTrimNode.path("truncated").asBoolean()).isTrue();
        assertThat(sysTrimNode.path("config").size()).isGreaterThan(0);
        assertThat(sysTrimNode.path("config").size()).isLessThan(600);

        // sanitizeSlowLogForBundle 空值边界
        assertThat(DiagBundleService.sanitizeSlowLogForBundle(null).supported()).isFalse();
        SlowLogService.SlowLogView edgeView = new SlowLogService.SlowLogView(
                true, 1L, java.util.Arrays.asList(null, new SlowLogService.SlowLogEntryView(1L, 0L, 1L, null, List.of())), null);
        assertThat(DiagBundleService.sanitizeSlowLogForBundle(edgeView).entries()).hasSize(1);
    }

    @Test
    void f08DiagBundleAuditsRuntimeExceptionRejectsSilentAuditFailureAndSkipsInvalidPath(@TempDir Path tempDir) {
        // 1. 非法 extraLogDirs 优雅跳过而不抛 InvalidPathException
        ConsoleProperties badPathProps = new ConsoleProperties();
        badPathProps.getOps().setLogDir(tempDir.toString());
        badPathProps.getOps().setExtraLogDirs(List.of("invalid\u0000path"));
        OpsLogQueryService pathSvc = new OpsLogQueryService(badPathProps, objectMapper);
        OpsLogPageView page = pathSvc.query(null, null, null, null, null, null, 1, 10);
        assertThat(page.items()).isEmpty();

        // 2. RuntimeException 路径必须落 DIAG_BUNDLE_EXPORT 失败审计（且脱敏详情）
        ConsoleProperties props = new ConsoleProperties();
        OpsLogQueryService failingQuery = mock(OpsLogQueryService.class);
        when(failingQuery.collectRecentWarnError(anyInt(), anyInt()))
                .thenThrow(new RuntimeException("unexpected boom password=SENTINEL_ERR_PW"));
        AuditService auditMock = mock(AuditService.class);
        DiagBundleService diagFail = new DiagBundleService(
                props, failingQuery, mock(SlowLogService.class), mock(SystemInfoService.class),
                auditMock, objectMapper, null);
        assertThatThrownBy(() -> diagFail.buildBundle(new DiagBundleRequest(null, 50, 10)))
                .isInstanceOf(BusinessException.class)
                .hasMessageNotContaining("SENTINEL_ERR_PW");
        verify(auditMock).recordStrict(eq("DIAG_BUNDLE_EXPORT"), eq("console-self"), anyString(), eq(false));

        // 3. 审计持久化失败时，导出不得静默返回成功 ZIP
        OpLogRepository failingRepo = mock(OpLogRepository.class);
        when(failingRepo.save(any())).thenThrow(new RuntimeException("db unavailable"));
        AuditService realAudit = new AuditService(failingRepo);
        ConsoleProperties okProps = new ConsoleProperties();
        okProps.getOps().setLogDir(tempDir.toString());
        DiagBundleService diagAuditFail = new DiagBundleService(
                okProps, new OpsLogQueryService(okProps, objectMapper),
                mock(SlowLogService.class), mock(SystemInfoService.class),
                realAudit, objectMapper, null);
        assertThatThrownBy(() -> diagAuditFail.buildBundle(new DiagBundleRequest(null, 50, 10)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("审计留痕失败");

        // 4. 配置存在 null 字段时 buildRedactedConfigSummary 不应因 Map.of 抛 NPE
        ConsoleProperties nullFieldProps = new ConsoleProperties();
        nullFieldProps.getOps().setLogDir(tempDir.toString());
        nullFieldProps.getOps().setLogMaxFileSize(null);
        nullFieldProps.getOidc().setUnmappedRolePolicy(null);
        DiagBundleService diagNullSafe = new DiagBundleService(
                nullFieldProps, new OpsLogQueryService(nullFieldProps, objectMapper),
                mock(SlowLogService.class), mock(SystemInfoService.class),
                mock(AuditService.class), objectMapper, null);
        assertThat(diagNullSafe.buildBundle(new DiagBundleRequest(null, 50, 10))).isNotEmpty();
    }

    @Test
    void f09PaginationHandlesIntOverflowOnEmptyAndPopulatedLogsWithoutWrapAround(@TempDir Path tempDir) throws Exception {
        Path emptyDir = tempDir.resolve("empty");
        Files.createDirectories(emptyDir);
        ConsoleProperties emptyProps = new ConsoleProperties();
        emptyProps.getOps().setLogDir(emptyDir.toString());
        OpsLogQueryService emptySvc = new OpsLogQueryService(emptyProps, objectMapper);
        assertThat(emptySvc.query(null, null, null, null, null, null, Integer.MAX_VALUE, 50).items()).isEmpty();
        assertThat(emptySvc.query(null, null, null, null, null, null, 21474837, 200).items()).isEmpty();

        Path logDir = tempDir.resolve("logs");
        Files.createDirectories(logDir);
        Files.writeString(logDir.resolve("console-server.jsonl"),
                "{\"ts\":\"2026-12-27T02:00:00.000Z\",\"level\":\"INFO\",\"service\":\"console-server\","
                        + "\"module\":\"console\",\"eventCode\":\"GENERAL\",\"msg\":\"one\",\"ctx\":{}}\n"
                        + "{\"ts\":\"2026-12-27T02:01:00.000Z\",\"level\":\"INFO\",\"service\":\"console-server\","
                        + "\"module\":\"console\",\"eventCode\":\"GENERAL\",\"msg\":\"two\",\"ctx\":{}}\n",
                StandardCharsets.UTF_8);

        ConsoleProperties props = new ConsoleProperties();
        props.getOps().setLogDir(logDir.toString());
        OpsLogQueryService svc = new OpsLogQueryService(props, objectMapper);

        assertThat(svc.query(null, null, null, null, null, null, Integer.MAX_VALUE, 50).items()).isEmpty();
        assertThat(svc.query(null, null, null, null, null, null, 21474837, 200).items()).isEmpty();
        assertThat(svc.query(null, null, null, null, null, null, 1073741825, 4).items()).isEmpty();
        assertThat(svc.query(null, null, null, null, null, null, 10737420, 200).items()).isEmpty();

        // 正常分页与非正 page 回落
        OpsLogPageView p0 = svc.query(null, null, null, null, null, null, 0, 1);
        assertThat(p0.page()).isEqualTo(1);
        assertThat(p0.items()).hasSize(1);
        assertThat(p0.items().get(0).msg()).isEqualTo("two");
        OpsLogPageView p2 = svc.query(null, null, null, null, null, null, 2, 1);
        assertThat(p2.items()).hasSize(1);
        assertThat(p2.items().get(0).msg()).isEqualTo("one");
    }

    @Test
    void f10EmptyLinesAndGiantSingleLineRespectScanByteAndLineHardCeilings(@TempDir Path tempDir) throws Exception {
        // 1. 纯空行文件计入扫描配额
        Path emptyLinesDir = tempDir.resolve("empty-lines");
        Files.createDirectories(emptyLinesDir);
        Files.writeString(emptyLinesDir.resolve("empty-lines.jsonl"), "\n".repeat(5000), StandardCharsets.UTF_8);

        ConsoleProperties props = new ConsoleProperties();
        props.getOps().setLogDir(emptyLinesDir.toString());
        props.getOps().setQueryMaxScanLines(100);
        OpsLogQueryService svc = new OpsLogQueryService(props, objectMapper);
        OpsLogPageView view = svc.query(null, null, null, null, null, null, 1, 10);
        assertThat(view.truncated()).isTrue();
        assertThat(view.scannedLines()).isLessThanOrEqualTo(100);

        // 2. 单条超大行受 query-max-scan-bytes 原始读取字节硬顶约束
        Path giantLineDir = tempDir.resolve("giant-line");
        Files.createDirectories(giantLineDir);
        Files.writeString(giantLineDir.resolve("giant.jsonl"), "x".repeat(200_000), StandardCharsets.UTF_8);
        ConsoleProperties byteProps = new ConsoleProperties();
        byteProps.getOps().setLogDir(giantLineDir.toString());
        byteProps.getOps().setQueryMaxScanBytes(8192L);
        OpsLogQueryService byteSvc = new OpsLogQueryService(byteProps, objectMapper);
        WarnErrorCollection col = byteSvc.collectRecentWarnError(50, 65536);
        assertThat(col.truncated()).isTrue();
        assertThat(col.scannedBytes()).isLessThanOrEqualTo(8192L);
        assertThat(col.truncatedReasons()).contains("logs:max_scan_bytes");
        assertThat(byteSvc.query(null, null, null, null, null, null, 1, 10).truncated()).isTrue();

        // 3. 超大配置值不得突破 20,000 行 / 1 MiB 响应 / 16 MiB 原始扫描硬顶
        ConsoleProperties oversizedProps = new ConsoleProperties();
        oversizedProps.getOps().setQueryMaxScanLines(500_000);
        oversizedProps.getOps().setQueryMaxResponseBytes(50_000_000);
        oversizedProps.getOps().setQueryMaxScanBytes(500_000_000L);
        OpsLogQueryService clamped = new OpsLogQueryService(oversizedProps, objectMapper);
        assertThat(clamped.effectiveMaxScanLines()).isEqualTo(OpsLogQueryService.HARD_MAX_SCAN_LINES);
        assertThat(clamped.effectiveMaxResponseBytes()).isEqualTo(OpsLogQueryService.HARD_MAX_RESPONSE_BYTES);
        assertThat(clamped.effectiveMaxScanBytes()).isEqualTo(OpsLogQueryService.HARD_MAX_SCAN_BYTES);
    }

    @Test
    void residualHardeningClearsMdcOnHeaderFailureAndFallbackNeverTouchesEvent() throws Exception {
        RequestCorrelationFilter filter = new RequestCorrelationFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/actuator/health");
        req.addHeader(RequestCorrelationFilter.HEADER_REQUEST_ID, "req-mdc-cleanup-01");
        HttpServletResponse badResp = mock(HttpServletResponse.class);
        doThrow(new RuntimeException("header write failed"))
                .when(badResp).setHeader(anyString(), anyString());
        FilterChain chain = mock(FilterChain.class);

        assertThatThrownBy(() -> filter.doFilter(req, badResp, chain))
                .isInstanceOf(RuntimeException.class);
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();

        ConsoleJsonLinesEncoder encoder = new ConsoleJsonLinesEncoder();
        ILoggingEvent totallyBroken = (ILoggingEvent) java.lang.reflect.Proxy.newProxyInstance(
                ILoggingEvent.class.getClassLoader(),
                new Class<?>[]{ILoggingEvent.class},
                (proxy, method, args) -> {
                    throw new RuntimeException("every method throws including getLevel");
                });
        String fallback = new String(encoder.encode(totallyBroken), StandardCharsets.UTF_8);
        assertThat(fallback).contains("<log-encode-fallback>").endsWith("\n");
        assertThat(objectMapper.readTree(fallback).path("level").asString()).isEqualTo("ERROR");
    }

    private static Map<String, String> unzip(byte[] zipBytes) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }
}
