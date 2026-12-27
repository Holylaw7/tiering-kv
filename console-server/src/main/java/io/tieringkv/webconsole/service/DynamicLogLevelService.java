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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 不停机动态日志级别调节与 TTL 自动回落服务（v7.3.4 Phase 1 + Hotfix F-01/F-04 加固）：
 * <ul>
 *   <li>仅限白名单前缀 {@code io.tieringkv.*}，禁止篡改框架/SQL Logger 引发日志风暴；</li>
 *   <li>状态迁移、{@code scheduler.schedule}、{@code Logger.setLevel} 与 {@link #shutdown()} 均在同一临界区内串行化，
 *       并配合递增 {@code generation} 校验与 {@code closed} 封闭标志消除 TTL/重复调级/停机竞态；</li>
 *   <li>先调度成功再修改级别、失败回滚，每次调级与手动恢复均写 {@code op_log} 审计留痕。</li>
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
    private final Object stateLock = new Object();
    private final Map<String, ActiveOverride> overrides = new HashMap<>();
    private long nextGeneration = 0L;
    private boolean closed = false;
    /** 仅同包单测注入的锁内暂停钩子，生产恒为 null。 */
    private volatile Runnable afterRemoveHook;

    private record ActiveOverride(
            long generation,
            String loggerName,
            Level originalLevel,
            Level activeLevel,
            Instant expiresAt,
            String updatedBy,
            ScheduledFuture<?> revertTask) {
    }

    @Autowired
    public DynamicLogLevelService(ConsoleProperties properties, AuditService auditService) {
        this(properties, auditService, Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ops-log-level-ttl");
            t.setDaemon(true);
            return t;
        }));
    }

    DynamicLogLevelService(ConsoleProperties properties,
                           AuditService auditService,
                           ScheduledExecutorService scheduler) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    void setAfterRemoveHook(Runnable afterRemoveHook) {
        this.afterRemoveHook = afterRemoveHook;
    }

    long currentGeneration(String loggerName) {
        synchronized (stateLock) {
            ActiveOverride ov = overrides.get(loggerName);
            return ov == null ? -1L : ov.generation();
        }
    }

    public LogLevelStateView state() {
        Instant now = Instant.now();
        List<ActiveOverride> snapshot;
        synchronized (stateLock) {
            snapshot = List.copyOf(overrides.values());
        }
        List<LogLevelOverrideView> list = snapshot.stream()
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

        ActiveOverride installed;
        synchronized (stateLock) {
            if (closed) {
                throw new BusinessException(503, 50300, "动态日志调级服务正在关闭，已拒绝调级请求");
            }
            ActiveOverride existing = overrides.get(loggerName);
            Level original = existing != null ? existing.originalLevel() : target.getLevel();
            long generation = ++nextGeneration;

            ScheduledFuture<?> future;
            try {
                future = scheduler.schedule(
                        (Runnable) () -> autoRevert(loggerName, generation), ttlMinutes, TimeUnit.MINUTES);
            } catch (RuntimeException ex) {
                throw new BusinessException(503, 50300, "无法调度日志级别自动回落任务：" + ex.getMessage());
            }

            try {
                target.setLevel(targetLevel);
            } catch (RuntimeException ex) {
                future.cancel(false);
                Level rollbackLevel = existing != null ? existing.activeLevel() : original;
                try {
                    target.setLevel(rollbackLevel);
                } catch (RuntimeException ignored) {
                    // 尽力回滚级别
                }
                throw ex;
            }

            if (existing != null && existing.revertTask() != null) {
                existing.revertTask().cancel(false);
            }
            installed = new ActiveOverride(generation, loggerName, original, targetLevel, expiresAt, actor, future);
            overrides.put(loggerName, installed);
        }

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
        LoggerContext context = requireLogbackContext();
        ActiveOverride removed;
        synchronized (stateLock) {
            removed = overrides.remove(loggerName);
            if (removed == null) {
                return false;
            }
            invokeAfterRemoveHook();
            if (removed.revertTask() != null) {
                removed.revertTask().cancel(false);
            }
            context.getLogger(loggerName).setLevel(removed.originalLevel());
        }
        auditService.record("LOG_LEVEL_CHANGE", loggerName,
                "reverted=" + formatLevel(removed.originalLevel()), true);
        OpsStructuredLog.info(LOG, OpsEventCode.GENERAL,
                "Dynamic log level reverted manually",
                "logger", loggerName,
                "restoredLevel", formatLevel(removed.originalLevel()));
        return true;
    }

    boolean autoRevert(String loggerName, long expectedGeneration) {
        ActiveOverride reverted;
        synchronized (stateLock) {
            if (closed) {
                return false;
            }
            ActiveOverride current = overrides.get(loggerName);
            if (current == null || current.generation() != expectedGeneration) {
                return false;
            }
            overrides.remove(loggerName);
            invokeAfterRemoveHook();
            restoreLevelSafe(loggerName, current.originalLevel());
            reverted = current;
        }
        OpsStructuredLog.info(LOG, OpsEventCode.GENERAL,
                "Dynamic log level auto-reverted after TTL expiry",
                "logger", loggerName,
                "restoredLevel", formatLevel(reverted.originalLevel()));
        return true;
    }

    @PreDestroy
    public void shutdown() {
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            closed = true;
            List<ActiveOverride> active = List.copyOf(overrides.values());
            overrides.clear();
            for (ActiveOverride ov : active) {
                if (ov.revertTask() != null) {
                    ov.revertTask().cancel(false);
                }
                restoreLevelSafe(ov.loggerName(), ov.originalLevel());
            }
        }
        scheduler.shutdownNow();
    }

    private void invokeAfterRemoveHook() {
        Runnable hook = this.afterRemoveHook;
        if (hook != null) {
            hook.run();
        }
    }

    private static void restoreLevelSafe(String loggerName, Level originalLevel) {
        try {
            ILoggerFactory factory = LoggerFactory.getILoggerFactory();
            if (factory instanceof LoggerContext lc) {
                lc.getLogger(loggerName).setLevel(originalLevel);
            }
        } catch (RuntimeException ignored) {
            // 停机阶段忽略回落异常
        }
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
