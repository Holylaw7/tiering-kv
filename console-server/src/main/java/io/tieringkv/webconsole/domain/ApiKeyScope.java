package io.tieringkv.webconsole.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * API Key 细粒度权限 Scope（Wave 8A / ADR-0389）：
 * 默认拒绝（Default-Deny）白名单语义，每个 Scope 精确绑定允许的 (HTTP Method, Path) 集合与最低角色门槛。
 */
public enum ApiKeyScope {

    METRICS_READ(
            "metrics:read",
            Role.VIEWER,
            "只读观测总览指标、慢查询、系统信息与 Prometheus 指标抓取"),
    INSTANCE_READ(
            "instance:read",
            Role.VIEWER,
            "只读查询纳管实例列表、集群拓扑与告警规则/事件"),
    INSTANCE_PROBE(
            "instance:probe",
            Role.OPS,
            "主动探测实例健康状态与读取实例列表"),
    BACKUP_READ(
            "backup:read",
            Role.VIEWER,
            "只读查询备份列表、定时策略、Checkpoint 状态与 PITR 窗口"),
    BACKUP_WRITE(
            "backup:write",
            Role.OPS,
            "触发逻辑备份、物理 Checkpoint、校验、定时任务立即执行与 PITR 预览"),
    AUDIT_READ(
            "audit:read",
            Role.ADMIN,
            "只读查询与导出审计日志（供 SIEM 拉取）"),
    CLUSTER_ADMIN(
            "cluster:admin",
            Role.ADMIN,
            "全量实例、备份恢复、告警、键空间、终端与 K8s 联邦运维（硬禁止管理用户与 API Key）");

    private static final Pattern INSTANCE_PROBE_PATH = Pattern.compile("^/api/v1/instances/\\d+/probe$");
    private static final Pattern BACKUP_VERIFY_PATH = Pattern.compile("^/api/v1/backups/\\d+/verify$");
    private static final Pattern SCHEDULE_RUN_NOW_PATH = Pattern.compile("^/api/v1/backups/schedules/\\d+/run-now$");

    private final String code;
    private final Role minRole;
    private final String description;

    ApiKeyScope(String code, Role minRole, String description) {
        this.code = code;
        this.minRole = minRole;
        this.description = description;
    }

    public String code() {
        return code;
    }

    public String authority() {
        return "SCOPE_" + code;
    }

    public Role minRole() {
        return minRole;
    }

    public String description() {
        return description;
    }

    /** 检查给定平台角色是否满足持有/签发本 Scope 的最低门槛。 */
    public boolean isAllowedForRole(Role role) {
        if (role == null) {
            return false;
        }
        return roleLevel(role) >= roleLevel(minRole);
    }

    public static int roleLevel(Role role) {
        return switch (role) {
            case VIEWER -> 1;
            case OPS -> 2;
            case ADMIN -> 3;
        };
    }

    public static Optional<ApiKeyScope> fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (ApiKeyScope scope : values()) {
            if (scope.code.equals(normalized)) {
                return Optional.of(scope);
            }
        }
        return Optional.empty();
    }

    public static Set<ApiKeyScope> parseCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        Set<ApiKeyScope> out = new LinkedHashSet<>();
        for (String token : csv.split(",")) {
            fromCode(token).ifPresent(out::add);
        }
        return Set.copyOf(out);
    }

    public static String toCsv(Collection<ApiKeyScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return "";
        }
        return scopes.stream()
                .distinct()
                .sorted()
                .map(ApiKeyScope::code)
                .collect(Collectors.joining(","));
    }

    /**
     * 硬禁止路径（防权限持久化与横向提权，v7.3.3 M4-P1-01）：
     * 任何 API Key（含 {@link #CLUSTER_ADMIN}）均不得操作用户管理、API Key 管理或认证口令接口。
     * 对包含编码绕过、矩阵参数、反斜杠、双斜杠或路径穿越的异常 URI 一律 fail-closed 判为硬禁止。
     */
    public static boolean isHardForbiddenPath(String rawPath) {
        String path = normalizePath(rawPath);
        if (path == null) {
            return true;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.equals("/api/v1/users")
                || lower.startsWith("/api/v1/users/")
                || lower.equals("/api/v1/api-keys")
                || lower.startsWith("/api/v1/api-keys/")
                || lower.equals("/api/v1/ops/log-level")
                || lower.startsWith("/api/v1/ops/log-level/")
                || lower.equals("/api/v1/auth/login")
                || lower.equals("/api/v1/auth/password")
                || lower.equals("/api/v1/auth/logout")
                || lower.equals("/api/v1/auth/oidc")
                || lower.startsWith("/api/v1/auth/oidc/");
    }

    /** 精确判断本 Scope 是否放行指定 (HTTP Method, Path)。 */
    public boolean matchesRequest(String httpMethod, String rawPath) {
        if (httpMethod == null || rawPath == null) {
            return false;
        }
        String method = httpMethod.trim().toUpperCase(Locale.ROOT);
        String path = normalizePath(rawPath);
        if (path == null || isHardForbiddenPath(path)) {
            return false;
        }
        if ("GET".equals(method) && "/api/v1/auth/me".equals(path)) {
            return true;
        }
        return switch (this) {
            case METRICS_READ -> "GET".equals(method) && (
                    path.equals("/api/v1/dashboard/overview")
                            || path.equals("/api/v1/dashboard/trends")
                            || path.equals("/api/v1/system/info")
                            || path.equals("/api/v1/system/tables")
                            || path.equals("/api/v1/slowlog")
                            || path.equals("/actuator/prometheus")
                            || path.equals("/actuator/info")
                            || path.equals("/actuator/metrics")
                            || path.startsWith("/actuator/metrics/"));
            case INSTANCE_READ -> "GET".equals(method) && (
                    path.equals("/api/v1/instances")
                            || path.equals("/api/v1/cluster/topology")
                            || path.equals("/api/v1/cluster/k8s/clusters")
                            || path.equals("/api/v1/alerts/rules")
                            || path.equals("/api/v1/alerts/events"));
            case INSTANCE_PROBE -> ("POST".equals(method) && INSTANCE_PROBE_PATH.matcher(path).matches())
                    || ("GET".equals(method) && path.equals("/api/v1/instances"));
            case BACKUP_READ -> "GET".equals(method) && isBackupReadPath(path);
            case BACKUP_WRITE -> ("GET".equals(method) && isBackupReadPath(path))
                    || ("POST".equals(method) && (
                            path.equals("/api/v1/backups")
                                    || path.equals("/api/v1/backups/checkpoint")
                                    || BACKUP_VERIFY_PATH.matcher(path).matches()
                                    || SCHEDULE_RUN_NOW_PATH.matcher(path).matches()
                                    || path.equals("/api/v1/pitr/verify-snapshot")
                                    || path.equals("/api/v1/pitr/preview")));
            case AUDIT_READ -> "GET".equals(method) && (
                    path.equals("/api/v1/audit") || path.equals("/api/v1/audit/export"));
            case CLUSTER_ADMIN -> path.startsWith("/api/v1/")
                    || ("GET".equals(method) && (
                            path.equals("/actuator/prometheus")
                                    || path.equals("/actuator/info")
                                    || path.equals("/actuator/metrics")
                                    || path.startsWith("/actuator/metrics/")));
        };
    }

    private static boolean isBackupReadPath(String path) {
        return path.equals("/api/v1/backups")
                || path.equals("/api/v1/backups/checkpoint/status")
                || path.equals("/api/v1/backups/schedules")
                || path.equals("/api/v1/pitr/window")
                || path.equals("/api/v1/pitr/plans");
    }

    /**
     * 严格规范化请求路径（v7.3.3 M4-P1-01）：
     * <ul>
     *   <li>先在解码前 fail-closed 拦截非法/截断百分号编码、二次编码 {@code %25}、编码分隔符
     *       （{@code %2f/%5c/%3b/%2e/%00}）、矩阵参数 {@code ;}、反斜杠 {@code \}、双斜杠 {@code //}、点段与控制字符；</li>
     *   <li>执行 RFC 3986 UTF-8 解码（保留 {@code +} 字面值），再复检解码后的分隔符与穿越段；</li>
     *   <li>任何畸形或潜在解析器差异路径均返回 {@code null}，由调用方按 fail-closed 拒绝。</li>
     * </ul>
     */
    public static String canonicalizePath(String rawPath) {
        return normalizePath(rawPath);
    }

    static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        int q = rawPath.indexOf('?');
        String clean = q >= 0 ? rawPath.substring(0, q) : rawPath;
        if (clean.isEmpty() || clean.charAt(0) != '/') {
            return null;
        }
        if (containsUnsafeRawUriToken(clean)) {
            return null;
        }
        String decoded = percentDecodePath(clean);
        if (decoded == null || containsUnsafeDecodedPath(decoded)) {
            return null;
        }
        if (decoded.length() > 1 && decoded.endsWith("/")) {
            decoded = decoded.substring(0, decoded.length() - 1);
        }
        return decoded;
    }

    private static boolean containsUnsafeRawUriToken(String raw) {
        if (raw.contains("//") || raw.contains("..")) {
            return true;
        }
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c <= 0x1F || c == 0x7F || c == '\\' || c == ';') {
                return true;
            }
            if (c == '%') {
                if (i + 2 >= len) {
                    return true;
                }
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return true;
                }
                int b = (hi << 4) | lo;
                // 拒绝控制字符、二次编码(%25)、路径分隔符(%2f/%5c)、矩阵参数(%3b)与点号(%2e)
                if (b <= 0x1F || b == 0x7F || b == '%' || b == '/' || b == '\\' || b == ';' || b == '.') {
                    return true;
                }
                i += 2;
            }
        }
        return false;
    }

    private static String percentDecodePath(String raw) {
        if (raw.indexOf('%') < 0) {
            return raw;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c < 0x80) {
                out.write(c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static boolean containsUnsafeDecodedPath(String decoded) {
        if (decoded.isEmpty() || decoded.charAt(0) != '/'
                || decoded.contains("//")
                || decoded.contains("..")) {
            return true;
        }
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (c <= 0x1F || c == 0x7F || c == '\\' || c == ';') {
                return true;
            }
        }
        // 拒绝点段 "/./" 或尾部 "/."
        return decoded.contains("/./") || decoded.endsWith("/.");
    }
}
