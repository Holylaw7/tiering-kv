package io.tieringkv.webconsole.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.service.OpsLogQueryService.WarnErrorCollection;
import io.tieringkv.webconsole.web.dto.OpsDtos.DiagBundleRequest;
import io.tieringkv.webconsole.web.dto.SystemInfoView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 一键脱敏诊断包导出服务（v7.3.4 Phase 1 + Hotfix F-02/F-07/F-08 加固）：
 * <ul>
 *   <li>纯 JDK {@link ZipOutputStream} 生成轻量 {@code .zip}，硬上限默认 10 MiB，超限按完整记录/UTF-8 边界截断并如实标记；</li>
 *   <li>SlowLog 条目默认拒绝原始参数，统一遮盖所有 {@code args} 为 {@code <redacted>} 并对 {@code message} 脱敏；</li>
 *   <li>外层 {@code try/finally} 强制对成功与全部异常路径写入强一致 {@code DIAG_BUNDLE_EXPORT} 审计，审计落盘失败绝不静默放行。</li>
 * </ul>
 */
@Service
public class DiagBundleService {

    private static final Logger LOG = LoggerFactory.getLogger(DiagBundleService.class);
    private static final int MAX_PROMETHEUS_BYTES = 1_048_576;
    private static final int MANIFEST_RESERVE_BYTES = 8192;
    private static final String REDACTED_ARG = "<redacted>";

    private final ConsoleProperties properties;
    private final OpsLogQueryService logQueryService;
    private final SlowLogService slowLogService;
    private final SystemInfoService systemInfoService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    private record PrometheusSnapshot(String text, boolean truncated) {
    }

    private static final class BundleBudget {
        final int maxBundleBytes;
        int rawUsed;
        boolean truncated;
        final List<String> includedFiles = new ArrayList<>();
        final Set<String> truncatedReasons = new LinkedHashSet<>();
        final Map<String, Boolean> entryTruncated = new LinkedHashMap<>();

        BundleBudget(int maxBundleBytes) {
            this.maxBundleBytes = maxBundleBytes;
        }

        int remaining() {
            return maxBundleBytes - rawUsed - MANIFEST_RESERVE_BYTES;
        }

        void markTruncated(String entryName, String reason) {
            this.truncated = true;
            this.truncatedReasons.add(reason);
            this.entryTruncated.put(entryName, true);
        }

        void writeEntry(ZipOutputStream zos, String entryName, byte[] payload, boolean entryWasTruncated)
                throws IOException {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(payload);
            zos.closeEntry();
            rawUsed += payload.length;
            includedFiles.add(entryName);
            entryTruncated.put(entryName, entryWasTruncated);
        }
    }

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
        BundleBudget budget = new BundleBudget(maxBundleBytes);
        List<String> warnings = new ArrayList<>();

        boolean succeeded = false;
        Throwable failure = null;
        String auditDetail = null;
        byte[] zipBytes = null;

        try {
            try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
                // 1. 最近 N 条 WARN/ERROR 脱敏 JSONL 日志（回传真实截断标记并按完整行边界写入）
                int logByteCap = Math.min(maxBundleBytes / 2, 4 * 1024 * 1024);
                WarnErrorCollection logCollection = logQueryService.collectRecentWarnError(maxLogEntries, logByteCap);
                if (logCollection.truncated()) {
                    budget.truncated = true;
                    budget.truncatedReasons.addAll(logCollection.truncatedReasons());
                }
                int exportedLogs = writeBoundedJsonlEntry(
                        zos, "logs/recent-warn-error.jsonl", logCollection.lines(), budget, logCollection.truncated());

                // 2. 控制台 JVM 堆内/堆外双账本快照
                writeBoundedJsonEntry(zos, "metrics/console-jvm-dual-ledger.json",
                        ConsoleMetricsBinder.captureJvmDualLedger(), budget);

                // 3. Prometheus 指标快照（回传 1 MiB 截断并按 UTF-8/换行边界截断）
                PrometheusSnapshot promSnapshot = scrapePrometheusSafe(warnings);
                if (promSnapshot.truncated()) {
                    budget.markTruncated("metrics/console-prometheus.txt",
                            "metrics/console-prometheus.txt:max_prometheus_bytes");
                }
                writeBoundedTextEntry(zos, "metrics/console-prometheus.txt", promSnapshot.text(),
                        budget, promSnapshot.truncated());

                // 4. 脱敏后的控制台运行配置摘要
                writeBoundedJsonEntry(zos, "config/console-config-redacted.json",
                        buildRedactedConfigSummary(), budget);

                // 5. 可选目标 KV 实例 SlowLog（F-02 强制全参脱敏）与脱敏系统信息
                if (instanceId != null) {
                    try {
                        SlowLogService.SlowLogView safeSlowLog =
                                sanitizeSlowLogForBundle(slowLogService.list(instanceId, slowLogLimit));
                        writeBoundedSlowLogEntry(zos, "instance/slowlog.json", safeSlowLog, budget);
                    } catch (RuntimeException ex) {
                        warnings.add("slowlog 采集失败: " + SensitiveValueRedactor.sanitizeField(ex.getMessage(), 200));
                    }
                    try {
                        SystemInfoView sysInfo = systemInfoService.snapshot(instanceId);
                        writeBoundedSystemInfoEntry(zos, "instance/system-info-redacted.json", sysInfo, budget);
                    } catch (RuntimeException ex) {
                        warnings.add("system-info 采集失败: " + SensitiveValueRedactor.sanitizeField(ex.getMessage(), 200));
                    }
                }

                // 6. 清单文件（如实记录全局与逐条目截断标记及原因）
                Map<String, Object> manifest = new LinkedHashMap<>();
                manifest.put("generatedAt", Instant.now().toString());
                manifest.put("requestId", RequestCorrelationFilter.currentRequestId());
                manifest.put("actor", currentActorSafe());
                manifest.put("instanceId", instanceId);
                manifest.put("maxBundleBytes", maxBundleBytes);
                manifest.put("maxLogEntries", maxLogEntries);
                manifest.put("logEntriesExported", exportedLogs);
                manifest.put("logScannedLines", logCollection.scannedLines());
                manifest.put("truncated", budget.truncated);
                manifest.put("truncatedReasons", List.copyOf(budget.truncatedReasons));
                manifest.put("entryTruncated", budget.entryTruncated);
                manifest.put("includedFiles", budget.includedFiles);
                manifest.put("warnings", warnings);
                zos.putNextEntry(new ZipEntry("manifest.json"));
                zos.write(toPrettyJsonBytes(manifest));
                zos.closeEntry();
            }

            zipBytes = baos.toByteArray();
            succeeded = true;
            auditDetail = "sizeBytes=" + zipBytes.length
                    + ",files=" + budget.includedFiles.size()
                    + ",truncated=" + budget.truncated;
        } catch (IOException ex) {
            failure = ex;
            String safeErr = SensitiveValueRedactor.sanitizeField(ex.getMessage(), 180);
            auditDetail = "failed=" + safeErr;
            throw new BusinessException(500, 50000, "生成脱敏诊断包失败：" + safeErr);
        } catch (RuntimeException ex) {
            failure = ex;
            String safeErr = SensitiveValueRedactor.sanitizeField(
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(), 180);
            auditDetail = "failed=" + safeErr;
            if (ex instanceof BusinessException be) {
                throw be;
            }
            throw new BusinessException(500, 50000, "生成脱敏诊断包失败：" + safeErr);
        } finally {
            // 仅在正常完成或 IO/RuntimeException 路径写审计（保留 Error/OOM 直接上抛）
            if (succeeded || failure != null) {
                try {
                    auditService.recordStrict("DIAG_BUNDLE_EXPORT", target, auditDetail, succeeded);
                } catch (RuntimeException auditEx) {
                    OpsStructuredLog.error(LOG, OpsEventCode.GENERAL, auditEx,
                            "DIAG_BUNDLE_EXPORT audit persistence failed",
                            "target", target,
                            "exportSucceeded", succeeded);
                    if (succeeded) {
                        throw new BusinessException(500, 50000, "诊断包审计留痕失败，已拒绝导出");
                    }
                }
            }
        }
        return zipBytes;
    }

    /**
     * F-02 默认拒绝脱敏：仅保留元数据与命令名，统一将全部原始 {@code args} 遮盖为 {@code <redacted>}，
     * 并对 {@code message} 过统一脱敏器。
     */
    static SlowLogService.SlowLogView sanitizeSlowLogForBundle(SlowLogService.SlowLogView raw) {
        if (raw == null) {
            return new SlowLogService.SlowLogView(false, 0L, List.of(), null);
        }
        List<SlowLogService.SlowLogEntryView> sanitizedEntries = new ArrayList<>();
        if (raw.entries() != null) {
            for (SlowLogService.SlowLogEntryView entry : raw.entries()) {
                if (entry == null) {
                    continue;
                }
                String safeCommand = entry.command() == null
                        ? ""
                        : SensitiveValueRedactor.sanitizeField(entry.command(), 64);
                List<String> rawArgs = entry.args();
                List<String> safeArgs = rawArgs == null || rawArgs.isEmpty()
                        ? List.of()
                        : Collections.nCopies(rawArgs.size(), REDACTED_ARG);
                sanitizedEntries.add(new SlowLogService.SlowLogEntryView(
                        entry.id(),
                        entry.timestampSeconds(),
                        entry.durationMicros(),
                        safeCommand,
                        safeArgs));
            }
        }
        String safeMessage = raw.message() == null
                ? null
                : SensitiveValueRedactor.sanitizeField(raw.message(), 512);
        return new SlowLogService.SlowLogView(
                raw.supported(),
                raw.totalLen(),
                List.copyOf(sanitizedEntries),
                safeMessage);
    }

    private int writeBoundedJsonlEntry(ZipOutputStream zos,
                                       String entryName,
                                       List<String> lines,
                                       BundleBudget budget,
                                       boolean alreadyTruncated) throws IOException {
        int remaining = budget.remaining();
        if (remaining <= 0) {
            budget.markTruncated(entryName, entryName + ":bundle_budget");
            return 0;
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream(Math.min(remaining, 32 * 1024));
        int exported = 0;
        boolean hitBudget = false;
        for (String line : lines) {
            byte[] lineBytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            if (buf.size() + lineBytes.length > remaining) {
                hitBudget = true;
                budget.markTruncated(entryName, entryName + ":bundle_budget");
                break;
            }
            buf.write(lineBytes);
            exported++;
        }
        budget.writeEntry(zos, entryName, buf.toByteArray(), alreadyTruncated || hitBudget);
        return exported;
    }

    private void writeBoundedTextEntry(ZipOutputStream zos,
                                       String entryName,
                                       String text,
                                       BundleBudget budget,
                                       boolean alreadyTruncated) throws IOException {
        int remaining = budget.remaining();
        if (remaining <= 0) {
            budget.markTruncated(entryName, entryName + ":bundle_budget");
            return;
        }
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        boolean hitBudget = false;
        if (payload.length > remaining) {
            hitBudget = true;
            budget.markTruncated(entryName, entryName + ":bundle_budget");
            String marker = "\n# truncated_at_bytes=" + remaining + "\n";
            int contentBudget = Math.max(0, remaining - marker.getBytes(StandardCharsets.UTF_8).length);
            String truncatedText = contentBudget > 0
                    ? truncateTextAtLineOrUtf8Boundary(text, contentBudget) + marker
                    : SensitiveValueRedactor.truncateUtf8Raw(text, remaining);
            payload = truncatedText.getBytes(StandardCharsets.UTF_8);
        }
        budget.writeEntry(zos, entryName, payload, alreadyTruncated || hitBudget);
    }

    private void writeBoundedJsonEntry(ZipOutputStream zos,
                                       String entryName,
                                       Object payloadObj,
                                       BundleBudget budget) throws IOException {
        int remaining = budget.remaining();
        if (remaining <= 0) {
            budget.markTruncated(entryName, entryName + ":bundle_budget");
            return;
        }
        byte[] fitted = fitPrettyOrCompact(payloadObj, remaining);
        if (fitted != null) {
            budget.writeEntry(zos, entryName, fitted, false);
            return;
        }
        writeTruncatedJsonStub(zos, entryName, toCompactJsonBytes(payloadObj).length, remaining, budget);
    }

    private void writeBoundedSlowLogEntry(ZipOutputStream zos,
                                          String entryName,
                                          SlowLogService.SlowLogView safeSlowLog,
                                          BundleBudget budget) throws IOException {
        int remaining = budget.remaining();
        if (remaining <= 0) {
            budget.markTruncated(entryName, entryName + ":bundle_budget");
            return;
        }
        byte[] fitted = fitPrettyOrCompact(safeSlowLog, remaining);
        if (fitted != null) {
            budget.writeEntry(zos, entryName, fitted, false);
            return;
        }

        // 按完整 SlowLogEntryView 记录边界裁剪，保证合法 JSON
        budget.markTruncated(entryName, entryName + ":bundle_budget");
        List<SlowLogService.SlowLogEntryView> kept = new ArrayList<>();
        byte[] baseBytes = toCompactJsonBytes(buildSlowLogWrapper(safeSlowLog, kept));
        if (baseBytes.length + 16 > remaining) {
            writeTruncatedJsonStub(zos, entryName, toCompactJsonBytes(safeSlowLog).length, remaining, budget);
            return;
        }
        int used = baseBytes.length + 8;
        for (SlowLogService.SlowLogEntryView entry : safeSlowLog.entries()) {
            int entryCost = toCompactJsonBytes(entry).length + 1;
            if (used + entryCost > remaining) {
                break;
            }
            kept.add(entry);
            used += entryCost;
        }
        budget.writeEntry(zos, entryName, toCompactJsonBytes(buildSlowLogWrapper(safeSlowLog, kept)), true);
    }

    private static Map<String, Object> buildSlowLogWrapper(SlowLogService.SlowLogView view,
                                                           List<SlowLogService.SlowLogEntryView> kept) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("supported", view.supported());
        map.put("totalLen", view.totalLen());
        map.put("entriesExported", kept.size());
        map.put("truncated", true);
        map.put("entries", kept);
        map.put("message", view.message());
        return map;
    }

    private void writeBoundedSystemInfoEntry(ZipOutputStream zos,
                                             String entryName,
                                             SystemInfoView sysInfo,
                                             BundleBudget budget) throws IOException {
        if (sysInfo == null) {
            writeBoundedJsonEntry(zos, entryName, Map.of("available", false), budget);
            return;
        }
        int remaining = budget.remaining();
        if (remaining <= 0) {
            budget.markTruncated(entryName, entryName + ":bundle_budget");
            return;
        }
        byte[] fitted = fitPrettyOrCompact(sysInfo, remaining);
        if (fitted != null) {
            budget.writeEntry(zos, entryName, fitted, false);
            return;
        }

        // 按完整键值边界裁剪 config，确保输出恒为合法 JSON 对象
        budget.markTruncated(entryName, entryName + ":bundle_budget");
        int fullLen = toCompactJsonBytes(sysInfo).length;
        Map<String, Object> trimmed = new LinkedHashMap<>();
        trimmed.put("truncated", true);
        trimmed.put("originalBytes", fullLen);
        trimmed.put("instance", sysInfo.instance());
        trimmed.put("server", sysInfo.server());
        trimmed.put("clients", sysInfo.clients());
        trimmed.put("memory", sysInfo.memory());
        trimmed.put("stats", sysInfo.stats());
        trimmed.put("warnings", sysInfo.warnings());
        Map<String, String> keptConfig = new LinkedHashMap<>();
        trimmed.put("config", keptConfig);

        byte[] baseBytes = toCompactJsonBytes(trimmed);
        if (baseBytes.length > remaining) {
            writeTruncatedJsonStub(zos, entryName, fullLen, remaining, budget);
            return;
        }
        int used = baseBytes.length;
        if (sysInfo.config() != null) {
            for (Map.Entry<String, String> kv : sysInfo.config().entrySet()) {
                Map<String, String> single = Collections.singletonMap(kv.getKey(), kv.getValue());
                int pairCost = toCompactJsonBytes(single).length; // 含 {} 约多算 1B，确保严格 <= remaining
                if (used + pairCost > remaining) {
                    break;
                }
                keptConfig.put(kv.getKey(), kv.getValue());
                used += pairCost;
            }
        }
        budget.writeEntry(zos, entryName, toCompactJsonBytes(trimmed), true);
    }

    private byte[] fitPrettyOrCompact(Object value, int remaining) {
        byte[] pretty = toPrettyJsonBytes(value);
        if (pretty.length <= remaining) {
            return pretty;
        }
        byte[] compact = toCompactJsonBytes(value);
        return compact.length <= remaining ? compact : null;
    }

    private void writeTruncatedJsonStub(ZipOutputStream zos,
                                        String entryName,
                                        int originalBytes,
                                        int remaining,
                                        BundleBudget budget) throws IOException {
        budget.markTruncated(entryName, entryName + ":bundle_budget");
        Map<String, Object> stub = new LinkedHashMap<>();
        stub.put("truncated", true);
        stub.put("entry", entryName);
        stub.put("reason", "bundle_budget");
        stub.put("originalBytes", originalBytes);
        stub.put("budgetBytes", remaining);
        byte[] stubBytes = toCompactJsonBytes(stub);
        if (stubBytes.length <= remaining) {
            budget.writeEntry(zos, entryName, stubBytes, true);
        }
    }

    private PrometheusSnapshot scrapePrometheusSafe(List<String> warnings) {
        if (!(meterRegistry instanceof PrometheusMeterRegistry prom)) {
            return new PrometheusSnapshot("# PrometheusMeterRegistry unavailable in current profile\n", false);
        }
        String raw;
        try {
            raw = prom.scrape();
        } catch (RuntimeException ex) {
            warnings.add("prometheus 采集失败: " + SensitiveValueRedactor.sanitizeField(ex.getMessage(), 200));
            return new PrometheusSnapshot("# Prometheus scrape failed\n", false);
        }
        if (raw == null) {
            return new PrometheusSnapshot("", false);
        }
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PROMETHEUS_BYTES) {
            String marker = "\n# truncated_at_bytes=" + MAX_PROMETHEUS_BYTES + "\n";
            int contentBudget = Math.max(0, MAX_PROMETHEUS_BYTES - marker.getBytes(StandardCharsets.UTF_8).length);
            String prefix = truncateTextAtLineOrUtf8Boundary(raw, contentBudget);
            return new PrometheusSnapshot(prefix + marker, true);
        }
        return new PrometheusSnapshot(raw, false);
    }

    private static String truncateTextAtLineOrUtf8Boundary(String text, int maxBytes) {
        String utf8Prefix = SensitiveValueRedactor.truncateUtf8Raw(text, maxBytes);
        int lastNewline = utf8Prefix.lastIndexOf('\n');
        return lastNewline > 0 ? utf8Prefix.substring(0, lastNewline) : utf8Prefix;
    }

    /** 仅导出白名单非敏感运行配置，使用 null-safe Map 并经 {@link SensitiveValueRedactor#redactUrl} 脱敏 URL。 */
    private Map<String, Object> buildRedactedConfigSummary() {
        Map<String, Object> cfg = new LinkedHashMap<>();

        ConsoleProperties.Metrics m = properties.getMetrics();
        Map<String, Object> metricsMap = new LinkedHashMap<>();
        metricsMap.put("intervalMs", m.getIntervalMs());
        metricsMap.put("retentionHours", m.getRetentionHours());
        metricsMap.put("connectTimeoutMs", m.getConnectTimeoutMs());
        metricsMap.put("readTimeoutMs", m.getReadTimeoutMs());
        cfg.put("metrics", metricsMap);

        ConsoleProperties.Pool p = properties.getPool();
        Map<String, Object> poolMap = new LinkedHashMap<>();
        poolMap.put("maxIdle", p.getMaxIdle());
        poolMap.put("maxTotal", p.getMaxTotal());
        poolMap.put("borrowTimeoutMs", p.getBorrowTimeoutMs());
        poolMap.put("maxIdleTimeMs", p.getMaxIdleTimeMs());
        cfg.put("pool", poolMap);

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
        Map<String, Object> securityMap = new LinkedHashMap<>();
        securityMap.put("encryptionConfigured", s.getEncryptionKey() != null && !s.getEncryptionKey().isBlank());
        securityMap.put("requireEncryptionInProd", s.isRequireEncryptionInProd());
        securityMap.put("loginAttemptStore", s.getLoginAttemptStore());
        securityMap.put("ipMaxFailures", s.getIpMaxFailures());
        securityMap.put("blockPrivateWebhookUrls", s.isBlockPrivateWebhookUrls());
        securityMap.put("jwtCacheTtlMs", s.getJwtCache() == null ? 0L : s.getJwtCache().getTtlMs());
        cfg.put("security", securityMap);

        ConsoleProperties.Ops o = properties.getOps();
        Map<String, Object> opsMap = new LinkedHashMap<>();
        opsMap.put("logMaxFileSize", o.getLogMaxFileSize());
        opsMap.put("logMaxHistoryDays", o.getLogMaxHistoryDays());
        opsMap.put("logTotalSizeCap", o.getLogTotalSizeCap());
        opsMap.put("queryMaxScanLines", o.getQueryMaxScanLines());
        opsMap.put("queryMaxScanBytes", o.getQueryMaxScanBytes());
        opsMap.put("queryMaxResponseBytes", o.getQueryMaxResponseBytes());
        opsMap.put("diagMaxBundleBytes", o.getDiagMaxBundleBytes());
        opsMap.put("logLevelDefaultTtlMinutes", o.getLogLevelDefaultTtlMinutes());
        opsMap.put("logLevelMaxTtlMinutes", o.getLogLevelMaxTtlMinutes());
        cfg.put("ops", opsMap);

        ConsoleProperties.Oidc oidc = properties.getOidc();
        Map<String, Object> oidcMap = new LinkedHashMap<>();
        oidcMap.put("enabled", oidc.isEnabled());
        oidcMap.put("issuerUri", SensitiveValueRedactor.redactUrl(oidc.getIssuerUri()));
        oidcMap.put("localLoginEnabled", oidc.isLocalLoginEnabled());
        oidcMap.put("unmappedRolePolicy", oidc.getUnmappedRolePolicy());
        cfg.put("oidc", oidcMap);

        return cfg;
    }

    private byte[] toPrettyJsonBytes(Object value) {
        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] toCompactJsonBytes(Object value) {
        String json = objectMapper.writeValueAsString(value);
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
