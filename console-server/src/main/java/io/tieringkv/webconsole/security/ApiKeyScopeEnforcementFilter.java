package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.service.AuditService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * API Key 默认拒绝（Default-Deny）细粒度 Scope 拦截器（Wave 8A / ADR-0389）：
 * <ul>
 *   <li>仅在 {@link SecurityConfig} 中紧随 {@link JwtAuthenticationFilter} 注册（绝不加 {@code @Component} 避免重复注册）；</li>
 *   <li>对人类 JWT / Cookie 用户直接放行，零性能与行为影响；</li>
 *   <li>对 API Key 请求强制校验当前 {@code (Method, Path)} 是否命中已授 Scope 白名单（且不在硬禁止提权路径内）：
 *       未命中立即返回 HTTP 403 并记入 {@code API_KEY_DENIED} 审计日志；命中时仅对本次请求授予匹配 Scope 所需的最小角色。</li>
 * </ul>
 */
public class ApiKeyScopeEnforcementFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyScopeEnforcementFilter.class);

    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public ApiKeyScopeEnforcementFilter(AuditService auditService, ObjectMapper objectMapper) {
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof UserPrincipal principal) || !principal.isApiKey()) {
            filterChain.doFilter(request, response);
            return;
        }

        String method = request.getMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            filterChain.doFilter(request, response);
            return;
        }
        String path = resolveCanonicalPath(request);
        boolean blockedPath = (path == null) || ApiKeyScope.isHardForbiddenPath(path);

        List<ApiKeyScope> matched = new ArrayList<>();
        if (!blockedPath) {
            for (ApiKeyScope scope : principal.apiKeyScopes()) {
                if (scope.matchesRequest(method, path)) {
                    matched.add(scope);
                }
            }
        }

        if (matched.isEmpty()) {
            String auditTarget = path != null ? path : safeAuditPath(request.getRequestURI());
            OpsStructuredLog.warn(log,
                    blockedPath ? OpsEventCode.AUTH_PATH_BLOCKED : OpsEventCode.AUTH_APIKEY_DENIED,
                    blockedPath ? "API Key 请求命中规范化异常或硬禁止路径" : "API Key 缺少所需权限 Scope",
                    "method", method,
                    "path", auditTarget,
                    "prefix", principal.apiKeyPrefix(),
                    "scopes", ApiKeyScope.toCsv(principal.apiKeyScopes()));
            if (auditService != null) {
                auditService.record("API_KEY_DENIED", method + " " + auditTarget,
                        "prefix=" + principal.apiKeyPrefix()
                                + ",scopes=" + ApiKeyScope.toCsv(principal.apiKeyScopes()),
                        false);
            }
            writeForbidden(response, "API Key 缺少访问该接口所需的权限 Scope");
            return;
        }

        // 仅对本次已白名单放行的请求授予匹配 Scope 所需的最小角色（且绝不超过属主自身角色）
        Role grantedRole = Role.VIEWER;
        List<GrantedAuthority> authorities = new ArrayList<>();
        for (ApiKeyScope scope : principal.apiKeyScopes()) {
            authorities.add(new SimpleGrantedAuthority(scope.authority()));
        }
        for (ApiKeyScope scope : matched) {
            if (ApiKeyScope.roleLevel(scope.minRole()) > ApiKeyScope.roleLevel(grantedRole)) {
                grantedRole = scope.minRole();
            }
        }
        if (ApiKeyScope.roleLevel(grantedRole) > ApiKeyScope.roleLevel(principal.role())) {
            grantedRole = principal.role();
        }
        authorities.add(new SimpleGrantedAuthority("ROLE_" + grantedRole.name()));

        UsernamePasswordAuthenticationToken scopedAuth =
                new UsernamePasswordAuthenticationToken(principal, null, authorities);
        scopedAuth.setDetails(auth.getDetails());
        SecurityContextHolder.getContext().setAuthentication(scopedAuth);
        filterChain.doFilter(request, response);
    }

    /**
     * 统一解码并交叉核验 raw requestURI 与容器解码后的 servletPath/pathInfo（v7.3.3 M4-P1-01）：
     * 任一侧异常或两者规范化结果不一致均返回 {@code null}（fail-closed 拒绝）。
     */
    private static String resolveCanonicalPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || uri.isBlank()) {
            return null;
        }
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        String canonicalUri = ApiKeyScope.canonicalizePath(uri);
        if (canonicalUri == null) {
            return null;
        }
        String servletPath = request.getServletPath();
        String pathInfo = request.getPathInfo();
        String containerRaw = (servletPath == null ? "" : servletPath)
                + (pathInfo == null ? "" : pathInfo);
        if (!containerRaw.isEmpty()) {
            String canonicalContainer = ApiKeyScope.canonicalizePath(containerRaw);
            if (canonicalContainer == null || !canonicalContainer.equals(canonicalUri)) {
                return null;
            }
        }
        return canonicalUri;
    }

    private static String safeAuditPath(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return "<empty>";
        }
        String cleaned = rawUri.replaceAll("[\\r\\n\\t]", "");
        return cleaned.length() > 128 ? cleaned.substring(0, 128) : cleaned;
    }

    private void writeForbidden(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.error(40301, message)));
    }
}
