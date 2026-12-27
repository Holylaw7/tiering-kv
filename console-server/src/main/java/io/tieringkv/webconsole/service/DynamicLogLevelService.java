package io.tieringkv.webconsole.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelOverrideView;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelStateView;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelUpdateRequest;
import jakarta.annotation.PreDestroy;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 不停机动态日志级别调节与 TTL 自动回落服务（v7.3.4 Phase 1，OD-5=A）：
 * <ul>
 *   <li>仅限白名单前缀 {@code io.tieringkv.*}，禁止篡改框架/SQL Logger 引发日志风暴；</li>
 *   <li>自动回落调度器采用 {@code daemon=true} 守护线程并在 {@link PreDestroy} 优雅关闭；</li>
 *   <li>每次调级与手动恢复均写 {@code op_log} 审计留痕。</li>
 * </ul>
 */
@Service
public class DynamicLogLevelService {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DynamicLogLevelService.class);
    private static final String ALLOWED_PREFIX = "io.tieringkv";
    private static final Pattern SAFE_LOGGER_NAME =
            Pattern.compile("^io\\.tieringkv(\\.[A-Za-z0-9_$]+)*$");
    private static final Set<String> ALLOWED_LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR");

    private final ConsoleProperties properties;
    private final AuditService auditService;
    private final ScheduledExecutorService scheduler;
    private final ConcurrentHashMap<String, ActiveOverride> overrides = new ConcurrentHashMap<>();

    private record ActiveOverride(
            String loggerName,
            Level originalLevel,
            Level activeLevel,
            Instant expiresAt,
            String updatedBy,
            ScheduledFuture<?> revertTask) {
    }

    public DynamicLogLevelService(ConsoleProperties properties, AuditService auditService) {
        this.properties = properties;
        this.auditService = auditService;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ops-log-level-ttl");
            t.setDaemon(true);
            return t;
        });
    }

    public LogLevelStateView state() {
        Instant now = Instant.now();
        List<LogLevelOverrideView> list = overrides.values().stream()
                .sorted(Comparator.comparing(ActiveOverride::loggerName))
                .map(ov -> toView(ov, now))
                .toList();
        return new LogLevelStateView(
                List.of(ALLOWED_PREFIX + ".*"),
                properties.getOps().getLogLevelDefaultTtlMinutes(),
                properties.getOps().getLogLevelMaxTtlMinutes(),
                list);
    }

    public LogLevelOverrideView update(LogLevelUpdateRequest request) {
        if (request == null) {
            throw BusinessException.badRequest("请求体不能为空");
        }
        String loggerName = validateLoggerName(request.logger());
        Level targetLevel = parseAllowedLevel(request.level());
        int defaultTtl = Math.max(1, properties.getOps().getLogLevelDefaultTtlMinutes());
        int maxTtl = Math.max(defaultTtl, properties.getOps().getLogLevelMaxTtlMinutes());
        int ttlMinutes = request.ttlMinutes() == null ? defaultTtl : request.ttlMinutes();
        if (ttlMinutes < 1 || ttlMinutes > maxTtl) {
            throw BusinessException.badRequest("ttlMinutes 必须在 1.." + maxTtl + " 之间");
        }

        LoggerContext context = requireLogbackContext();
        Logger target = context.getLogger(loggerName);
        String actor = currentActorSafe();
        Instant expiresAt = Instant.now().plusSeconds(ttlMinutes * 60L);

        ActiveOverride installed = overrides.compute(loggerName, (name, existing) -> {
            Level original = existing != null ? existing.originalLevel() : target.getLevel();
            if (existing != null && existing.revertTask() != null) {
                existing.revertTask().cancel(false);
            }
            target.setLevel(targetLevel);
            ScheduledFuture<?> future = scheduler.schedule(
                    () -> autoRevert(name, original), ttlMinutes, TimeUnit.MINUTES);
            return new ActiveOverride(name, original, targetLevel, expiresAt, actor, future);
        });

        String detail = "level=" + targetLevel + ",original=" + formatLevel(installed.originalLevel())
                + ",ttlMinutes=" + ttlMinutes;
        auditService.record("LOG_LEVEL_CHANGE", loggerName, detail, true);
        OpsStructuredLog.info(LOG, OpsEventCode.GENERAL,
                "Dynamic log level updated with auto-revert TTL",
                "logger", loggerName,
                "level", targetLevel.toString(),
                "originalLevel", formatLevel(installed.originalLevel()),
                "ttlMinutes", ttlMinutes);
        return toView(installed, Instant.now());
    }

    public boolean revert(String rawLoggerName) {
        String loggerName = validateLoggerName(rawLoggerName);
        ActiveOverride removed = overrides.remove(loggerName);
        if (removed == null) {
            return false;
        }
        if (removed.revertTask() != null) {
            removed.revertTask().cancel(false);
        }
        LoggerContext context = requireLogbackContext();
        context.getLogger(loggerName).setLevel(removed.originalLevel());
        auditService.record("LOG_LEVEL_CHANGE", loggerName,
                "reverted=" + formatLevel(removed.originalLevel()), true);
        OpsStructuredLog.info(LOG, OpsEventCode.GENERAL,
                "Dynamic log level reverted manually",
                "logger", loggerName,
                "restoredLevel", formatLevel(removed.originalLevel()));
        return true;
    }

    void autoRevert(String loggerName, Level originalLevel) {
        ActiveOverride current = overrides.remove(loggerName);
        if (current == null) {
            return;
        }
        try {
            LoggerContext context = requireLogbackContext();
            context.getLogger(loggerName).setLevel(originalLevel);
            OpsStructuredLog.info(LOG, OpsEventCode.GENERAL,
                    "Dynamic log level auto-reverted after TTL expiry",
                    "logger", loggerName,
                    "restoredLevel", formatLevel(originalLevel));
        } catch (RuntimeException ignored) {
            // 停机阶段忽略回落异常
        }
    }

    @PreDestroy
    public void shutdown() {
        for (String key : List.copyOf(overrides.keySet())) {
            ActiveOverride ov = overrides.remove(key);
            if (ov != null) {
                if (ov.revertTask() != null) {
                    ov.revertTask().cancel(false);
                }
                try {
                    ILoggerFactory factory = LoggerFactory.getILoggerFactory();
                    if (factory instanceof LoggerContext lc) {
                        lc.getLogger(ov.loggerName()).setLevel(ov.originalLevel());
                    }
                } catch (RuntimeException ignored) {
                    // 停机清理忽略异常
                }
            }
        }
        scheduler.shutdownNow();
    }

    private static String validateLoggerName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw BusinessException.badRequest("logger 不能为空");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 128 || !SAFE_LOGGER_NAME.matcher(trimmed).matches()) {
            throw BusinessException.badRequest("仅允许调节白名单前缀 " + ALLOWED_PREFIX + ".* 下的合法 Logger 名称");
        }
        return trimmed;
    }

    private static Level parseAllowedLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            throw BusinessException.badRequest("level 不能为空");
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_LEVELS.contains(norm)) {
            throw BusinessException.badRequest("不支持的日志级别：" + norm + "（仅支持 TRACE/DEBUG/INFO/WARN/ERROR）");
        }
        return Level.toLevel(norm, Level.INFO);
    }

    private static LoggerContext requireLogbackContext() {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (!(factory instanceof LoggerContext context)) {
            throw new BusinessException(500, 50000, "当前日志实现不支持 Logback 动态调级");
        }
        return context;
    }

    private static LogLevelOverrideView toView(ActiveOverride ov, Instant now) {
        long remainingSec = Math.max(0L, ov.expiresAt().getEpochSecond() - now.getEpochSecond());
        return new LogLevelOverrideView(
                ov.loggerName(),
                formatLevel(ov.originalLevel()),
                ov.activeLevel().toString(),
                ov.expiresAt().toString(),
                remainingSec,
                ov.updatedBy());
    }

    private static String formatLevel(Level level) {
        return level == null ? "INHERITED" : level.toString();
    }

    private static String currentActorSafe() {
        try {
            return SensitiveValueRedactor.sanitizeActor(SecurityUtils.currentUser().username());
        } catch (RuntimeException ignored) {
            return "system";
        }
    }
}
