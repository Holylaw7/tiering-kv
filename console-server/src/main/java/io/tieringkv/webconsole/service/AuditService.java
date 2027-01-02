package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.common.PageBounds;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.OpLog;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.observability.LogRateLimiter;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.security.ClientIpResolver;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.security.UserPrincipal;
import jakarta.persistence.criteria.Predicate;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** 审计服务：所有写操作留痕。 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    /** CSV 导出上限（避免一次导出拖垮服务）。 */
    private static final int EXPORT_LIMIT = 10_000;
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final OpLogRepository repository;
    private final ConsoleMetricsBinder metricsBinder;
    private final ConsoleProperties properties;
    private final LogRateLimiter failureWarnLimiter = new LogRateLimiter();
    private TransactionTemplate requiresNewTxTemplate;

    public AuditService(OpLogRepository repository) {
        this(repository, null, null);
    }

    public AuditService(OpLogRepository repository, ConsoleMetricsBinder metricsBinder) {
        this(repository, metricsBinder, null);
    }

    @Autowired
    public AuditService(OpLogRepository repository,
                        @Autowired(required = false) ConsoleMetricsBinder metricsBinder,
                        @Autowired(required = false) ConsoleProperties properties) {
        this.repository = repository;
        this.metricsBinder = metricsBinder;
        this.properties = properties;
    }

    @Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager == null) {
            this.requiresNewTxTemplate = null;
            return;
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNewTxTemplate = template;
    }

    /**
     * 默认强一致审计写入（TD-102 + v6.5.2 P1-18 + 安全不变量门禁收紧）：
     *
     * <p>使用 {@code REQUIRES_NEW} 确保失败操作不被外层业务事务回滚；持久化异常直接上抛（fail-closed），
     * 杜绝高危写/配置变更/安全拒绝静默无痕放行。仅极少数只读校验/不可逆外部测试可显式调用
     * {@link #recordBestEffort(String, String, String, boolean)}。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String action, String target, String detail, boolean success) {
        OpLog entry = buildEntry(action, target, detail, success);
        if (metricsBinder != null) {
            metricsBinder.recordAudit(action, success);
        }
        repository.save(entry);
    }

    /**
     * 强一致审计写入（v7.3.4 Hotfix F-08）：与默认严格 {@link #record} 语义等价，保留显式入口以兼容既有调用与测试。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordStrict(String action, String target, String detail, boolean success) {
        OpLog entry = buildEntry(action, target, detail, success);
        if (metricsBinder != null) {
            metricsBinder.recordAudit(action, success);
        }
        repository.save(entry);
    }

    /**
     * 显式最佳努力审计写入：仅限白名单只读校验/预览或不可撤回外部测试。
     *
     * <p>刻意不标注 {@code @Transactional}，而是通过独立 {@code REQUIRES_NEW} {@link TransactionTemplate}
     * 在事务提交边界外捕获持久化异常，避免 Spring 代理下内层 {@code save} 抛错标 {@code rollbackOnly}
     * 后于提交时触发 {@code UnexpectedRollbackException}；同时保留既有失败指标计数与 1s CAS WARN 日志。
     */
    public void recordBestEffort(String action, String target, String detail, boolean success) {
        OpLog entry = buildEntry(action, target, detail, success);
        if (metricsBinder != null) {
            metricsBinder.recordAudit(action, success);
        }
        try {
            if (requiresNewTxTemplate != null) {
                requiresNewTxTemplate.executeWithoutResult(status -> repository.save(entry));
            } else {
                repository.save(entry);
            }
        } catch (RuntimeException ex) {
            long suppressed = failureWarnLimiter.tryAcquire();
            if (suppressed >= 0L) {
                OpsStructuredLog.warn(log, OpsEventCode.GENERAL, ex,
                        "最佳努力审计日志写入失败",
                        "action", SensitiveValueRedactor.sanitizeField(action, 64),
                        "target", SensitiveValueRedactor.sanitizeField(target, 128),
                        "suppressed", suppressed);
            } else {
                OpsStructuredLog.debug(log, OpsEventCode.GENERAL,
                        "最佳努力审计日志写入失败（已节流）",
                        "action", SensitiveValueRedactor.sanitizeField(action, 64),
                        "target", SensitiveValueRedactor.sanitizeField(target, 128));
            }
        }
    }

    private OpLog buildEntry(String action, String target, String detail, boolean success) {
        OpLog entry = new OpLog();
        try {
            UserPrincipal principal = SecurityUtils.currentUser();
            entry.setUserId(principal.id());
            entry.setUsername(clamp(principal.username(), 64));
        } catch (BusinessException ignored) {
            entry.setUsername("anonymous");
        }
        String safeTarget = target == null ? null : SensitiveValueRedactor.maskSecrets(target);
        String safeDetail = detail == null ? null : SensitiveValueRedactor.maskSecrets(detail);
        entry.setAction(clamp(action == null ? "UNKNOWN" : action, 64));
        entry.setTarget(clamp(safeTarget, 255));
        entry.setDetail(safeDetail);
        entry.setIp(clamp(clientIp(), 64));
        entry.setSuccess(success);
        entry.setRequestId(clamp(RequestCorrelationFilter.currentRequestId(), 64));
        return entry;
    }

    public Page<OpLog> page(String action, int page, int size) {
        if (PageBounds.isOffsetOverflow(page, size)) {
            return Page.empty(PageRequest.of(0, PageBounds.safeSize(size)));
        }
        PageRequest request = PageBounds.of(page, size);
        return action == null || action.isBlank()
                ? repository.findAllByOrderByCreatedAtDesc(request)
                : repository.findByActionContainingOrderByCreatedAtDesc(action, request);
    }

    /** 多条件查询（TD-090）：动作/用户模糊、结果、时间区间。 */
    public Page<OpLog> search(String action, String username, Boolean success,
                              LocalDateTime from, LocalDateTime to, int page, int size) {
        return search(action, username, success, null, from, to, page, size);
    }

    /** 多条件查询（v6.4.0 D2 扩展：支持按 requestId 精确/模糊追踪）。 */
    public Page<OpLog> search(String action, String username, Boolean success, String requestId,
                              LocalDateTime from, LocalDateTime to, int page, int size) {
        if (PageBounds.isOffsetOverflow(page, size)) {
            return Page.empty(PageRequest.of(0, PageBounds.safeSize(size)));
        }
        PageRequest request = PageBounds.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return repository.findAll(specification(action, username, success, requestId, from, to), request);
    }

    /** 导出 CSV（TD-090）：最多导出最近 {@value #EXPORT_LIMIT} 条。 */
    public String exportCsv(String action, String username, Boolean success,
                            LocalDateTime from, LocalDateTime to) {
        return exportCsv(action, username, success, null, from, to);
    }

    /** 导出 CSV（v6.4.0 D2：附带请求链路 ID 列）。 */
    public String exportCsv(String action, String username, Boolean success, String requestId,
                            LocalDateTime from, LocalDateTime to) {
        PageRequest first = PageRequest.of(0, EXPORT_LIMIT, Sort.by(Sort.Direction.DESC, "createdAt"));
        List<OpLog> rows = repository
                .findAll(specification(action, username, success, requestId, from, to), first)
                .getContent();
        StringBuilder csv = new StringBuilder("\uFEFF");
        csv.append("时间,用户,动作,对象,详情,IP,结果,请求ID\n");
        for (OpLog row : rows) {
            csv.append(csvCell(format(row.getCreatedAt()))).append(',')
                    .append(csvCell(row.getUsername())).append(',')
                    .append(csvCell(row.getAction())).append(',')
                    .append(csvCell(row.getTarget())).append(',')
                    .append(csvCell(row.getDetail())).append(',')
                    .append(csvCell(row.getIp())).append(',')
                    .append(row.isSuccess() ? "成功" : "失败").append(',')
                    .append(csvCell(row.getRequestId())).append('\n');
        }
        return csv.toString();
    }

    private Specification<OpLog> specification(String action, String username,
                                               Boolean success, String requestId,
                                               LocalDateTime from, LocalDateTime to) {
        return (root, query, builder) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (action != null && !action.isBlank()) {
                predicates.add(builder.like(builder.lower(root.get("action")),
                        "%" + escapeLike(action.toLowerCase(java.util.Locale.ROOT)) + "%", '\\'));
            }
            if (username != null && !username.isBlank()) {
                predicates.add(builder.like(builder.lower(root.get("username")),
                        "%" + escapeLike(username.toLowerCase(java.util.Locale.ROOT)) + "%", '\\'));
            }
            if (success != null) {
                predicates.add(builder.equal(root.get("success"), success));
            }
            if (requestId != null && !requestId.isBlank()) {
                predicates.add(builder.like(builder.lower(root.get("requestId")),
                        "%" + escapeLike(requestId.trim().toLowerCase(java.util.Locale.ROOT)) + "%", '\\'));
            }
            if (from != null) {
                predicates.add(builder.greaterThanOrEqualTo(root.get("createdAt"), from));
            }
            if (to != null) {
                predicates.add(builder.lessThanOrEqualTo(root.get("createdAt"), to));
            }
            return builder.and(predicates.toArray(new Predicate[0]));
        };
    }

    private static String format(LocalDateTime time) {
        return time == null ? "" : TIME_FORMAT.format(time);
    }

    static String csvCell(String value) {
        if (value == null) {
            return "";
        }
        String sanitized = neutralizeFormula(value);
        String escaped = sanitized.replace("\"", "\"\"");
        boolean needsQuotes = sanitized.indexOf(',') >= 0
                || sanitized.indexOf('"') >= 0
                || sanitized.indexOf('\n') >= 0
                || sanitized.indexOf('\r') >= 0;
        return needsQuotes ? "\"" + escaped + "\"" : escaped;
    }

    /** 中和 Excel / LibreOffice CSV 公式注入前缀（v7.3.3 M4-P2-08）。 */
    private static String neutralizeFormula(String value) {
        if (value.isEmpty()) {
            return value;
        }
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@'
                || first == '\t' || first == '\r') {
            return "'" + value;
        }
        int idx = 0;
        while (idx < value.length() && Character.isWhitespace(value.charAt(idx))) {
            idx++;
        }
        if (idx < value.length()) {
            char firstNonWs = value.charAt(idx);
            if (firstNonWs == '=' || firstNonWs == '+' || firstNonWs == '-' || firstNonWs == '@') {
                return "'" + value;
            }
        }
        return value;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static String clamp(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private String clientIp() {
        if (RequestContextHolder.getRequestAttributes()
                instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            List<String> trusted = properties != null && properties.getSecurity() != null
                    ? properties.getSecurity().getTrustedProxies()
                    : List.of();
            String resolved = ClientIpResolver.resolve(request, trusted);
            return resolved != null ? resolved : "unknown";
        }
        return "unknown";
    }
}