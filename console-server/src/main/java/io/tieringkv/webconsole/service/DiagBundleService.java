package io.tieringkv.webconsole.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.web.dto.OpsDtos.DiagBundleRequest;
import io.tieringkv.webconsole.web.dto.SystemInfoView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 一键脱敏诊断包导出服务（v7.3.4 Phase 1，OD-4=A）：
 * <ul>
 *   <li>纯 JDK {@link ZipOutputStream} 生成轻量 {@code .zip}，硬上限默认 10 MiB，超限自动截断并标记；</li>
 *   <li>包含最近 N 条脱敏 WARN/ERROR 日志、控制台与目标实例 JVM 堆内/堆外双账本、Prometheus 指标、
 *       最新 SlowLog 与脱敏配置摘要；每次导出均强制写入 {@code op_log} 审计留痕。</li>
 * </ul>
 */
@Service
public class DiagBundleService {

    private static final int MAX_PROMETHEUS_BYTES = 1_048_576;

    private final ConsoleProperties properties;
    private final OpsLogQueryService logQueryService;
    private final SlowLogService slowLogService;
    private final SystemInfoService systemInfoService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    @Autowired
    public DiagBundleService(ConsoleProperties properties,
                             OpsLogQueryService logQueryService,
                             SlowLogService slowLogService,
                             SystemInfoService systemInfoService,
                             AuditService auditService,
                             ObjectMapper objectMapper,
                             @Autowired(required = false) MeterRegistry meterRegistry) {
        this.properties = properties;
        this.logQueryService = logQueryService;
        this.slowLogService = slowLogService;
        this.systemInfoService = systemInfoService;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    public byte[] buildBundle(DiagBundleRequest request) {
        Long instanceId = request == null ? null : request.instanceId();
        int maxLogEntries = request != null && request.maxLogEntries() != null
                ? Math.min(2000, Math.max(10, request.maxLogEntries()))
                : properties.getOps().getDiagMaxLogEntries();
        int slowLogLimit = request != null && request.slowLogLimit() != null
                ? Math.min(256, Math.max(1, request.slowLogLimit()))
                : 128;
        int maxBundleBytes = Math.max(64 * 1024, properties.getOps().getDiagMaxBundleBytes());
        String target = instanceId != null ? "instance:" + instanceId : "console-self";

        ByteArrayOutputStream baos = new ByteArrayOutputStream(32 * 1024);
        List<String> includedFiles = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int[] rawBudget = {0};
        boolean[] truncated = {false};

        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            // 1. 最近 N 条 WARN/ERROR 脱敏 JSONL 日志
            int logByteCap = Math.min(maxBundleBytes / 2, 4 * 1024 * 1024);
            List<String> recentLines = logQueryService.collectRecentWarnErrorLines(maxLogEntries, logByteCap);
            String joinedLogs = recentLines.isEmpty() ? "" : String.join("\n", recentLines) + "\n";
            writeBoundedEntry(zos, "logs/recent-warn-error.jsonl",
                    joinedLogs.getBytes(StandardCharsets.UTF_8), maxBundleBytes, rawBudget, truncated, includedFiles);

            // 2. 控制台 JVM 堆内/堆外双账本快照
            Map<String, Object> consoleLedger = ConsoleMetricsBinder.captureJvmDualLedger();
            writeBoundedEntry(zos, "metrics/console-jvm-dual-ledger.json",
                    toPrettyJsonBytes(consoleLedger), maxBundleBytes, rawBudget, truncated, includedFiles);

            // 3. Prometheus 指标快照
            String promText = scrapePrometheusSafe();
            writeBoundedEntry(zos, "metrics/console-prometheus.txt",
                    promText.getBytes(StandardCharsets.UTF_8), maxBundleBytes, rawBudget, truncated, includedFiles);

            // 4. 脱敏后的控制台运行配置摘要
            Map<String, Object> safeConfig = buildRedactedConfigSummary();
            writeBoundedEntry(zos, "config/console-config-redacted.json",
                    toPrettyJsonBytes(safeConfig), maxBundleBytes, rawBudget, truncated, includedFiles);

            // 5. 可选目标 KV 实例 SlowLog 与脱敏系统信息（含内核双账本 INFO memory）
            if (instanceId != null) {
                try {
                    SlowLogService.SlowLogView slowLog = slowLogService.list(instanceId, slowLogLimit);
                    writeBoundedEntry(zos, "instance/slowlog.json",
                            toPrettyJsonBytes(slowLog), maxBundleBytes, rawBudget, truncated, includedFiles);
                } catch (RuntimeException ex) {
                    warnings.add("slowlog 采集失败: " + SensitiveValueRedactor.sanitizeField(ex.getMessage(), 200));
                }
                try {
                    SystemInfoView sysInfo = systemInfoService.snapshot(instanceId);
                    writeBoundedEntry(zos, "instance/system-info-redacted.json",
                            toPrettyJsonBytes(sysInfo), maxBundleBytes, rawBudget, truncated, includedFiles);
                } catch (RuntimeException ex) {
                    warnings.add("system-info 采集失败: " + SensitiveValueRedactor.sanitizeField(ex.getMessage(), 200));
                }
            }

            // 6. 清单文件
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("generatedAt", Instant.now().toString());
            manifest.put("requestId", RequestCorrelationFilter.currentRequestId());
            manifest.put("actor", currentActorSafe());
            manifest.put("instanceId", instanceId);
            manifest.put("maxBundleBytes", maxBundleBytes);
            manifest.put("maxLogEntries", maxLogEntries);
            manifest.put("logEntriesExported", recentLines.size());
            manifest.put("truncated", truncated[0]);
            manifest.put("includedFiles", includedFiles);
            manifest.put("warnings", warnings);
            byte[] manifestBytes = toPrettyJsonBytes(manifest);
            zos.putNextEntry(new ZipEntry("manifest.json"));
            zos.write(manifestBytes);
            zos.closeEntry();
        } catch (IOException ex) {
            auditService.record("DIAG_BUNDLE_EXPORT", target,
                    "failed=" + SensitiveValueRedactor.sanitizeField(ex.getMessage(), 180), false);
            throw new BusinessException(500, 50000, "生成脱敏诊断包失败：" + ex.getMessage());
        }

        byte[] zipBytes = baos.toByteArray();
        auditService.record("DIAG_BUNDLE_EXPORT", target,
                "sizeBytes=" + zipBytes.length + ",files=" + includedFiles.size()
                        + ",truncated=" + truncated[0],
                true);
        return zipBytes;
    }

    private void writeBoundedEntry(ZipOutputStream zos,
                                   String entryName,
                                   byte[] payload,
                                   int maxBundleBytes,
                                   int[] rawBudget,
                                   boolean[] truncated,
                                   List<String> includedFiles) throws IOException {
        int remaining = maxBundleBytes - rawBudget[0] - 8192; // 预留 8 KiB 给 manifest.json
        if (remaining <= 0) {
            truncated[0] = true;
            return;
        }
        byte[] toWrite = payload;
        if (payload.length > remaining) {
            toWrite = new byte[remaining];
            System.arraycopy(payload, 0, toWrite, 0, remaining);
            truncated[0] = true;
        }
        zos.putNextEntry(new ZipEntry(entryName));
        zos.write(toWrite);
        zos.closeEntry();
        rawBudget[0] += toWrite.length;
        includedFiles.add(entryName);
    }

    private String scrapePrometheusSafe() {
        String raw;
        if (meterRegistry instanceof PrometheusMeterRegistry prom) {
            raw = prom.scrape();
        } else {
            raw = "# PrometheusMeterRegistry unavailable in current profile\n";
        }
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PROMETHEUS_BYTES) {
            return new String(bytes, 0, MAX_PROMETHEUS_BYTES, StandardCharsets.UTF_8)
                    + "\n# truncated_at_bytes=" + MAX_PROMETHEUS_BYTES + "\n";
        }
        return raw;
    }

    /** 仅导出白名单非敏感运行配置，URL 统一经 {@link SensitiveValueRedactor#redactUrl} 脱敏。 */
    private Map<String, Object> buildRedactedConfigSummary() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        ConsoleProperties.Metrics m = properties.getMetrics();
        cfg.put("metrics", Map.of(
                "intervalMs", m.getIntervalMs(),
                "retentionHours", m.getRetentionHours(),
                "connectTimeoutMs", m.getConnectTimeoutMs(),
                "readTimeoutMs", m.getReadTimeoutMs()));
        ConsoleProperties.Pool p = properties.getPool();
        cfg.put("pool", Map.of(
                "maxIdle", p.getMaxIdle(),
                "maxTotal", p.getMaxTotal(),
                "borrowTimeoutMs", p.getBorrowTimeoutMs(),
                "maxIdleTimeMs", p.getMaxIdleTimeMs()));
        ConsoleProperties.Backup b = properties.getBackup();
        Map<String, Object> backupMap = new LinkedHashMap<>();
        backupMap.put("storageType", b.getStorageType());
        backupMap.put("compress", b.isCompress());
        backupMap.put("maxKeys", b.getMaxKeys());
        backupMap.put("scanCount", b.getScanCount());
        if ("s3".equalsIgnoreCase(b.getStorageType()) && b.getS3() != null) {
            backupMap.put("s3Endpoint", SensitiveValueRedactor.redactUrl(b.getS3().getEndpoint()));
            backupMap.put("s3Region", b.getS3().getRegion());
            backupMap.put("s3Bucket", b.getS3().getBucket());
            backupMap.put("s3CredentialsConfigured",
                    b.getS3().getAccessKey() != null && !b.getS3().getAccessKey().isBlank());
        }
        cfg.put("backup", backupMap);
        ConsoleProperties.Security s = properties.getSecurity();
        cfg.put("security", Map.of(
                "encryptionConfigured", s.getEncryptionKey() != null && !s.getEncryptionKey().isBlank(),
                "requireEncryptionInProd", s.isRequireEncryptionInProd(),
                "loginAttemptStore", s.getLoginAttemptStore(),
                "ipMaxFailures", s.getIpMaxFailures(),
                "blockPrivateWebhookUrls", s.isBlockPrivateWebhookUrls(),
                "jwtCacheTtlMs", s.getJwtCache().getTtlMs()));
        ConsoleProperties.Ops o = properties.getOps();
        cfg.put("ops", Map.of(
                "logMaxFileSize", o.getLogMaxFileSize(),
                "logMaxHistoryDays", o.getLogMaxHistoryDays(),
                "logTotalSizeCap", o.getLogTotalSizeCap(),
                "queryMaxScanLines", o.getQueryMaxScanLines(),
                "queryMaxResponseBytes", o.getQueryMaxResponseBytes(),
                "diagMaxBundleBytes", o.getDiagMaxBundleBytes(),
                "logLevelDefaultTtlMinutes", o.getLogLevelDefaultTtlMinutes(),
                "logLevelMaxTtlMinutes", o.getLogLevelMaxTtlMinutes()));
        ConsoleProperties.Oidc oidc = properties.getOidc();
        cfg.put("oidc", Map.of(
                "enabled", oidc.isEnabled(),
                "issuerUri", SensitiveValueRedactor.redactUrl(oidc.getIssuerUri()),
                "localLoginEnabled", oidc.isLocalLoginEnabled(),
                "unmappedRolePolicy", oidc.getUnmappedRolePolicy()));
        return cfg;
    }

    private byte[] toPrettyJsonBytes(Object value) {
        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static String currentActorSafe() {
        try {
            return SensitiveValueRedactor.sanitizeActor(SecurityUtils.currentUser().username());
        } catch (RuntimeException ignored) {
            return "anonymous";
        }
    }
}
