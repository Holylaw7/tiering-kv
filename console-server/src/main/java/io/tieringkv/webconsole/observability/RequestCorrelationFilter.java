package io.tieringkv.webconsole.observability;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.security.ClientIpResolver;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.security.UserPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 全链路请求关联过滤器（v6.4.0 D2 + v7.3.4 Phase 1）：
 * <ul>
 *   <li>优先接续合法上游 {@code X-Request-Id}（严格校验字符集与长度上限防日志注入）或 W3C {@code traceparent}，
 *       缺失或非法时自动生成 16 位十六进制短 ID；</li>
 *   <li>将 {@code requestId} 与 {@code clientIp} 写入 SLF4J MDC，响应头原样回写 {@code X-Request-Id}；</li>
 *   <li>请求认证完成后由认证过滤器补充脱敏 {@code actor}，请求结束在 {@code finally} 强制 {@link MDC#clear()} 防止线程池串号。</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestCorrelationFilter extends OncePerRequestFilter {

    public static final String HEADER_REQUEST_ID = "X-Request-Id";
    public static final String HEADER_TRACEPARENT = "traceparent";
    public static final String MDC_KEY = "requestId";
    public static final String MDC_ACTOR_KEY = "actor";
    public static final String MDC_CLIENT_IP_KEY = "clientIp";

    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._:-]{4,64}$");
    private static final Pattern W3C_TRACEPARENT = Pattern.compile(
            "^[0-9a-f]{2}-([0-9a-f]{32})-[0-9a-f]{16}-[0-9a-f]{2}$");

    private final ConsoleProperties properties;

    public RequestCorrelationFilter() {
        this(null);
    }

    @Autowired
    public RequestCorrelationFilter(@Autowired(required = false) ConsoleProperties properties) {
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        try {
            String requestId = resolveRequestId(request);
            MDC.put(MDC_KEY, requestId);
            List<String> trusted = properties != null && properties.getSecurity() != null
                    ? properties.getSecurity().getTrustedProxies()
                    : List.of();
            String clientIp = ClientIpResolver.resolve(request, trusted);
            if (clientIp != null && !clientIp.isBlank()) {
                MDC.put(MDC_CLIENT_IP_KEY, SensitiveValueRedactor.sanitizeField(clientIp, 64));
            }
            response.setHeader(HEADER_REQUEST_ID, requestId);
            filterChain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }

    /** 认证通过后向当前请求 MDC 绑定脱敏主体标识（人类用户名或 API Key 前缀）。 */
    public static void bindActor(UserPrincipal principal) {
        if (principal == null) {
            return;
        }
        String actor = principal.isApiKey()
                ? "apikey/" + SensitiveValueRedactor.sanitizeField(principal.apiKeyPrefix(), 24)
                : SensitiveValueRedactor.sanitizeActor(principal.username());
        MDC.put(MDC_ACTOR_KEY, actor);
    }

    static String resolveRequestId(HttpServletRequest request) {
        String explicit = request.getHeader(HEADER_REQUEST_ID);
        if (explicit != null) {
            String trimmed = explicit.trim();
            if (SAFE_REQUEST_ID.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        String traceparent = request.getHeader(HEADER_TRACEPARENT);
        if (traceparent != null) {
            var matcher = W3C_TRACEPARENT.matcher(traceparent.trim().toLowerCase(java.util.Locale.ROOT));
            if (matcher.matches()) {
                String traceId = matcher.group(1);
                if (!"00000000000000000000000000000000".equals(traceId)) {
                    return traceId;
                }
            }
        }
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public static String currentRequestId() {
        String id = MDC.get(MDC_KEY);
        return id == null || id.isBlank() ? null : id;
    }
}
