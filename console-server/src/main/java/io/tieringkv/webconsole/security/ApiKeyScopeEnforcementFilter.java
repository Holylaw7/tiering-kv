package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.service.AuditService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
        String path = resolvePath(request);
        if ("OPTIONS".equalsIgnoreCase(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        List<ApiKeyScope> matched = new ArrayList<>();
        if (!ApiKeyScope.isHardForbiddenPath(path)) {
            for (ApiKeyScope scope : principal.apiKeyScopes()) {
                if (scope.matchesRequest(method, path)) {
                    matched.add(scope);
                }
            }
        }

        if (matched.isEmpty()) {
            if (auditService != null) {
                auditService.record("API_KEY_DENIED", method + " " + path,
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

    private static String resolvePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            return uri.substring(ctx.length());
        }
        return uri;
    }

    private void writeForbidden(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.error(40301, message)));
    }
}
