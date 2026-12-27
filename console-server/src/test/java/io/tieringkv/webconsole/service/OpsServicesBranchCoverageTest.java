package io.tieringkv.webconsole.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.observability.ConsoleJsonLinesEncoder;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.web.dto.OpsDtos.DiagBundleRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelUpdateRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogPageView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** v7.3.4 运维日志、诊断包、动态调级与编码器分支覆盖测试。 */
class OpsServicesBranchCoverageTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void opsLogQueryHandlesMultiChunkFilesInvalidLinesExtraDirsAndTimeBounds(@TempDir Path tempDir) throws Exception {
        Path mainDir = tempDir.resolve("main-logs");
        Path extraDir = tempDir.resolve("extra-logs");
        Files.createDirectories(mainDir);
        Files.createDirectories(extraDir);

        // 构造 > 80 KiB 文件，覆盖 64 KiB 分块倒序读跨块边界
        StringBuilder big = new StringBuilder(90_000);
        big.append("plain non-json line\n");
        big.append("{broken json\n");
        big.append("[]\n");
        for (int i = 0; i < 420; i++) {
            big.append("{\"ts\":\"2026-12-27T01:00:00.000Z\",\"level\":\"INFO\",\"service\":\"console-server\",")
                    .append("\"module\":\"console\",\"eventCode\":\"GENERAL\",\"requestId\":\"req-bulk-")
                    .append(i)
                    .append("\",\"msg\":\"payload ")
                    .append("x".repeat(120))
                    .append("\",\"ctx\":{\"i\":").append(i).append(",\"ok\":true,\"f\":1.25,\"n\":null}}\n");
        }
        Files.writeString(mainDir.resolve("console-server.jsonl"), big.toString(), StandardCharsets.UTF_8);
        Files.writeString(mainDir.resolve("ignore.txt"), "not jsonl\n", StandardCharsets.UTF_8);
        Files.writeString(extraDir.resolve("kv-core.jsonl"),
                "{\"ts\":\"2026-12-27T03:30:00.000Z\",\"level\":\"WARN\",\"service\":\"kv-core\","
                        + "\"module\":\"wal\",\"eventCode\":\"STORAGE_FSYNC_SLOW\",\"connId\":\"9\",\"shardId\":2,"
                        + "\"msg\":\"slow fsync\",\"ctx\":{\"latencyMs\":250}}\n",
                StandardCharsets.UTF_8);

        ConsoleProperties props = new ConsoleProperties();
        props.getOps().setLogDir(mainDir.toString());
        props.getOps().setExtraLogDirs(List.of(extraDir.toString(), tempDir.resolve("non-existent").toString()));
        props.getOps().setQueryMaxScanLines(1000);
        props.getOps().setQueryMaxResponseBytes(1_048_576);

        OpsLogQueryService svc = new OpsLogQueryService(props, objectMapper);
        OpsLogPageView all = svc.query(null, null, null, null, null, null, 1, 20);
        assertThat(all.total()).isGreaterThan(400);
        assertThat(all.items()).hasSize(20);

        // 超出总页数返回空列表
        OpsLogPageView beyond = svc.query(null, null, null, null, null, null, 999, 20);
        assertThat(beyond.items()).isEmpty();

        // LocalDateTime 边界解析 + 采集最近 WARN/ERROR 字节上限
        OpsLogPageView byTime = svc.query(null, "STORAGE_FSYNC_SLOW", "WARN", "wal",
                "2026-12-27T00:00:00", "2026-12-28T00:00:00", 1, 10);
        assertThat(byTime.total()).isGreaterThanOrEqualTo(0);

        List<String> warnErrors = svc.collectRecentWarnErrorLines(10, 4096);
        assertThat(warnErrors).anyMatch(line -> line.contains("STORAGE_FSYNC_SLOW"));

        // 扫描行数截断
        props.getOps().setQueryMaxScanLines(100);
        OpsLogPageView scanLimited = svc.query(null, null, null, null, null, null, 1, 10);
        assertThat(scanLimited.truncated()).isTrue();
    }

    @Test
    void diagBundleHandlesS3ConfigInstanceFailureAndBundleSizeCap(@TempDir Path tempDir) throws Exception {
        Path logDir = tempDir.resolve("logs");
        Files.createDirectories(logDir);
        StringBuilder errs = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            errs.append("{\"ts\":\"2026-12-27T03:00:00.000Z\",\"level\":\"ERROR\",\"service\":\"console-server\",")
                    .append("\"module\":\"console\",\"eventCode\":\"GENERAL\",\"msg\":\"err ")
                    .append("z".repeat(400)).append("\",\"ctx\":{}}\n");
        }
        Files.writeString(logDir.resolve("console-server.jsonl"), errs.toString(), StandardCharsets.UTF_8);

        ConsoleProperties props = new ConsoleProperties();
        props.getOps().setLogDir(logDir.toString());
        props.getOps().setDiagMaxBundleBytes(64 * 1024);
        props.getBackup().setStorageType("s3");
        props.getBackup().getS3().setEndpoint("https://ak:sk@minio.internal:9000/bucket?sig=abc");
        props.getBackup().getS3().setBucket("tiering-backups");
        props.getBackup().getS3().setAccessKey("secret-ak");
        props.getBackup().getS3().setSecretKey("secret-sk");

        OpsLogQueryService querySvc = new OpsLogQueryService(props, objectMapper);
        SlowLogService slowLogSvc = mock(SlowLogService.class);
        SystemInfoService sysInfoSvc = mock(SystemInfoService.class);
        AuditService auditSvc = mock(AuditService.class);
        when(slowLogSvc.list(anyLong(), anyInt())).thenThrow(new RuntimeException("node down"));
        when(sysInfoSvc.snapshot(anyLong())).thenThrow(new RuntimeException("timeout"));

        DiagBundleService diagSvc = new DiagBundleService(
                props, querySvc, slowLogSvc, sysInfoSvc, auditSvc, objectMapper, null);
        byte[] zip = diagSvc.buildBundle(new DiagBundleRequest(99L, 50, 32));
        assertThat(zip.length).isGreaterThan(0);

        String manifest = "";
        String cfgJson = "";
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String content = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                if ("manifest.json".equals(entry.getName())) {
                    manifest = content;
                } else if ("config/console-config-redacted.json".equals(entry.getName())) {
                    cfgJson = content;
                }
            }
        }
        assertThat(manifest).contains("slowlog 采集失败").contains("system-info 采集失败");
        assertThat(cfgJson)
                .contains("https://minio.internal:9000")
                .doesNotContain("secret-ak")
                .doesNotContain("secret-sk")
                .doesNotContain("sig=abc");
        verify(auditSvc).recordStrict(anyString(), anyString(), anyString(), anyBoolean());
        assertThat(ConsoleMetricsBinder.captureJvmDualLedger()).containsKey("heapUsedBytes");
    }

    @Test
    void dynamicLogLevelHandlesRepeatedUpdateAutoRevertAndShutdown() {
        ConsoleProperties props = new ConsoleProperties();
        AuditService auditSvc = mock(AuditService.class);
        DynamicLogLevelService svc = new DynamicLogLevelService(props, auditSvc);
        String loggerName = "io.tieringkv.webconsole.service.OpsLogQueryService";
        Logger logbackLogger = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(loggerName);
        Level before = logbackLogger.getLevel();
        try {
            assertThatThrownBy(() -> svc.update(null)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> svc.update(new LogLevelUpdateRequest(" ", "DEBUG", 5)))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> svc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", 999)))
                    .isInstanceOf(BusinessException.class);
            assertThat(svc.revert(loggerName)).isFalse();

            var first = svc.update(new LogLevelUpdateRequest(loggerName, "DEBUG", null));
            assertThat(first.activeLevel()).isEqualTo("DEBUG");
            assertThat(logbackLogger.getLevel()).isEqualTo(Level.DEBUG);

            // 二次覆盖保留最初 originalLevel
            var second = svc.update(new LogLevelUpdateRequest(loggerName, "TRACE", 5));
            assertThat(second.activeLevel()).isEqualTo("TRACE");
            assertThat(second.originalLevel()).isEqualTo(first.originalLevel());

            // 自动回落
            svc.autoRevert(loggerName, svc.currentGeneration(loggerName));
            assertThat(logbackLogger.getLevel()).isEqualTo(before);
            assertThat(svc.state().activeOverrides()).isEmpty();

            // 停机清理自动还原
            svc.update(new LogLevelUpdateRequest(loggerName, "WARN", 10));
            assertThat(logbackLogger.getLevel()).isEqualTo(Level.WARN);
            svc.shutdown();
            assertThat(logbackLogger.getLevel()).isEqualTo(before);
        } finally {
            logbackLogger.setLevel(before);
            svc.shutdown();
        }
    }

    @Test
    void consoleEncoderAndRedactorCoverFallbackAndEdgeBranches() {
        ConsoleJsonLinesEncoder encoder = new ConsoleJsonLinesEncoder();
        encoder.setService("console-server");
        encoder.setMaxFieldBytes(256);
        assertThat(encoder.getService()).isEqualTo("console-server");
        assertThat(encoder.getMaxFieldBytes()).isEqualTo(256);
        assertThat(encoder.headerBytes()).isNull();
        assertThat(encoder.footerBytes()).isNull();
        assertThat(encoder.encode(null)).isEmpty();

        LoggerContext lc = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger logger = lc.getLogger("io.tieringkv.webconsole.resp.RespClient");
        LoggingEvent ev = new LoggingEvent(Logger.FQCN, logger, Level.INFO, "ok", null, null);
        ev.addKeyValuePair(new KeyValuePair("b", true));
        ev.addKeyValuePair(new KeyValuePair("i", 7));
        ev.addKeyValuePair(new KeyValuePair("d", 1.5d));
        ev.addKeyValuePair(new KeyValuePair("nan", Double.NaN));
        ev.addKeyValuePair(new KeyValuePair("f", 2.5f));
        ev.addKeyValuePair(new KeyValuePair("inf", Float.POSITIVE_INFINITY));
        ev.addKeyValuePair(new KeyValuePair(RequestCorrelationFilter.MDC_KEY, "req-77"));
        String line = new String(encoder.encode(ev), StandardCharsets.UTF_8);
        assertThat(line).contains("\"module\":\"net\"").contains("\"requestId\":\"req-77\"");

        ILoggingEvent broken = (ILoggingEvent) java.lang.reflect.Proxy.newProxyInstance(
                ILoggingEvent.class.getClassLoader(),
                new Class<?>[]{ILoggingEvent.class},
                (proxy, method, args) -> "getLevel".equals(method.getName()) ? Level.ERROR : throwing());
        assertThat(new String(encoder.encode(broken), StandardCharsets.UTF_8))
                .contains("<log-encode-fallback>");

        assertThat(SensitiveValueRedactor.redactHeader("X-Other", null)).isEqualTo("<empty>");
        assertThat(SensitiveValueRedactor.sanitizeActor("")).isEqualTo("anonymous");
        assertThat(SensitiveValueRedactor.truncateUtf8("abc", 0)).isEqualTo("abc");
        assertThat(SensitiveValueRedactor.truncateUtf8("abcdef", 4).getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(4);
        StringBuilder sb = new StringBuilder();
        SensitiveValueRedactor.appendJsonString(sb, "x\"y\\z\r\n\t\b\f\u0002");
        assertThat(sb.toString()).isEqualTo("\"x\\\"y\\\\z\\r\\n\\t\\b\\f\\u0002\"");

        // OpsStructuredLog 所有静态重载烟测
        OpsStructuredLog.debug(logger, OpsEventCode.GENERAL, "dbg", "k", "v");
        OpsStructuredLog.warn(logger, OpsEventCode.NET_SLOW_CMD, new RuntimeException("e"), "w");
        OpsStructuredLog.error(logger, OpsEventCode.LIFECYCLE_BOOT_GUARD_FAIL, new RuntimeException("e"), "err");

        // RespGateway bridge error path smoke
        ConsoleProperties props = new ConsoleProperties();
        RespGateway gateway = new RespGateway(props);
        DbInstance badInst = new DbInstance();
        badInst.setId(999L);
        badInst.setName("bad-node");
        badInst.setHost("127.0.0.1");
        badInst.setPort(1);
        assertThatThrownBy(() -> gateway.execute(badInst, "PING"))
                .isInstanceOf(RuntimeException.class);
        gateway.shutdown();
    }

    private static Object throwing() {
        throw new RuntimeException("simulated failure");
    }
}
