package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.OpLog;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.security.ClientIpResolver;
import io.tieringkv.webconsole.security.SecurityUtils;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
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

    /**
     * 写审计（TD-102 + v6.5.2 P1-18）。
     *
     * <p>必须用 REQUIRES_NEW：失败操作往往伴随业务异常，若加入调用方事务会被一起回滚，
     * 导致"失败操作不留痕"。同时对所有定长列做防御性截断并统一经 {@link ClientIpResolver} 解析来源 IP，
     * 防止伪造超长 XFF 触发列长溢出静默丢审计。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String action, String target, String detail, boolean success) {
        OpLog entry = buildEntry(action, target, detail, success);
        if (metricsBinder != null) {
            metricsBinder.recordAudit(action, success);
        }
        try {
            repository.save(entry);
        } catch (RuntimeException ex) {
            // 审计失败不影响主流程，但必须可观测
            log.warn("审计日志写入失败 action={} target={}", action, target, ex);
        }
    }

    /**
     * 强一致审计写入（v7.3.4 Hotfix F-08）：适用于诊断包导出等要求强制落盘留痕的敏感操作，
     * 持久化异常直接上抛，绝不静默吞掉导致无痕放行。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordStrict(String action, String target, String detail, boolean success) {
        OpLog entry = buildEntry(action, target, detail, success);
        if (metricsBinder != null) {
            metricsBinder.recordAudit(action, success);
        }
        repository.save(entry);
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
        entry.setAction(clamp(action == null ? "UNKNOWN" : action, 64));
        entry.setTarget(clamp(target, 255));
        entry.setDetail(detail);
        entry.setIp(clamp(clientIp(), 64));
        entry.setSuccess(success);
        entry.setRequestId(clamp(RequestCorrelationFilter.currentRequestId(), 64));
        return entry;
    }

    public Page<OpLog> page(String action, int page, int size) {
        PageRequest request = PageRequest.of(Math.max(0, page - 1), Math.min(200, Math.max(1, size)));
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
        PageRequest request = PageRequest.of(Math.max(0, page - 1), Math.min(200, Math.max(1, size)),
                Sort.by(Sort.Direction.DESC, "createdAt"));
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