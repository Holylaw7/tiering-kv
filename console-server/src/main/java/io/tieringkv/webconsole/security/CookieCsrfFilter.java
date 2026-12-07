package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.web.OidcController;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

/**
 * 严格边界双重提交 CSRF 校验过滤器（Wave 8B / ADR-0390）：
 * <ul>
 *   <li><b>仅对通过 {@code tk_console_session} Cookie 认证的写请求（非 GET/HEAD/OPTIONS/TRACE）生效</b>；</li>
 *   <li>对 {@code Authorization: Bearer}（含 {@code tkv_}）与 {@code X-API-Key} 请求完全免除校验，
 *       确保 CLI 脚本、Prometheus 抓取与既有 334+ 项接口测试 100% 兼容；</li>
 *   <li>使用 {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比对 {@code XSRF-TOKEN} Cookie 与
 *       {@code X-XSRF-TOKEN} 请求头。</li>
 * </ul>
 */
public class CookieCsrfFilter extends OncePerRequestFilter {

    public static final String XSRF_COOKIE = "XSRF-TOKEN";
    public static final String XSRF_HEADER = "X-XSRF-TOKEN";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final ObjectMapper objectMapper;

    public CookieCsrfFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null
                || !(auth.getPrincipal() instanceof UserPrincipal principal)
                || !principal.isCookieAuth()) {
            filterChain.doFilter(request, response);
            return;
        }
        String method = request.getMethod();
        if (method == null || SAFE_METHODS.contains(method.toUpperCase(java.util.Locale.ROOT))) {
            filterChain.doFilter(request, response);
            return;
        }
        String cookieToken = OidcController.readCookie(request, XSRF_COOKIE);
        String headerToken = request.getHeader(XSRF_HEADER);
        if (cookieToken == null || cookieToken.isBlank()
                || headerToken == null || headerToken.isBlank()
                || !MessageDigest.isEqual(
                        cookieToken.getBytes(StandardCharsets.UTF_8),
                        headerToken.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(objectMapper.writeValueAsString(
                    ApiResponse.error(40302, "CSRF 校验失败，请刷新页面后重试")));
            return;
        }
        filterChain.doFilter(request, response);
    }
}
