package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.security.ClientIpResolver;
import io.tieringkv.webconsole.security.CookieCsrfFilter;
import io.tieringkv.webconsole.security.JwtAuthenticationFilter;
import io.tieringkv.webconsole.security.LoginAttemptGuard;
import io.tieringkv.webconsole.service.OidcAuthService;
import io.tieringkv.webconsole.service.OidcAuthService.AuthorizeInitiation;
import io.tieringkv.webconsole.service.OidcAuthService.CallbackSuccess;
import io.tieringkv.webconsole.service.OidcAuthService.OidcPublicConfig;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/**
 * OIDC/OAuth2 SSO 登录入口与回调端点（Wave 8B / ADR-0390）：
 * 回调成功后通过 {@code HttpOnly; SameSite=Lax} 会话 Cookie + {@code XSRF-TOKEN} 交接会话，
 * URL 与前端 {@code localStorage} 全程零令牌。
 */
@RestController
@RequestMapping("/api/v1/auth/oidc")
public class OidcController {

    public static final String OIDC_TX_COOKIE = "tk_oidc_tx";

    private final OidcAuthService oidcAuthService;
    private LoginAttemptGuard attemptGuard;
    private ConsoleProperties properties;

    public OidcController(OidcAuthService oidcAuthService) {
        this.oidcAuthService = oidcAuthService;
    }

    @Autowired(required = false)
    void setAttemptGuard(LoginAttemptGuard attemptGuard) {
        this.attemptGuard = attemptGuard;
    }

    @Autowired(required = false)
    void setProperties(ConsoleProperties properties) {
        this.properties = properties;
    }

    /** 公开查询 OIDC 启用状态与提供商名称（供登录页动态渲染 SSO 按钮）。 */
    @GetMapping("/config")
    public ApiResponse<OidcPublicConfig> config() {
        return ApiResponse.ok(oidcAuthService.publicConfig());
    }

    /** 发起 OIDC Authorization Code + PKCE (S256) 授权跳转，同时下发 HttpOnly 防 CSRF 事务 Cookie。 */
    @GetMapping("/authorize")
    public ResponseEntity<Void> authorize(
            @RequestParam(required = false) String redirect,
            HttpServletRequest request) {
        if (!allowOidcRateLimit(request)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        AuthorizeInitiation init = oidcAuthService.initiateAuthorize(redirect);
        ResponseCookie txCookie = ResponseCookie.from(OIDC_TX_COOKIE, init.txId())
                .httpOnly(true)
                .secure(isSecureRequest(request))
                .sameSite("Lax")
                .path("/api/v1/auth/oidc")
                .maxAge(init.ttlSeconds())
                .build();
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.SET_COOKIE, txCookie.toString())
                .location(URI.create(init.authorizeUrl()))
                .build();
    }

    /** IdP 授权回调：核验 Cookie/state/nonce/JWKS，签发 HttpOnly 会话 Cookie + XSRF-TOKEN 并重定向回控制台。 */
    @GetMapping("/callback")
    public ResponseEntity<Void> callback(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String error,
            @RequestParam(name = "error_description", required = false) String errorDescription,
            HttpServletRequest request) {
        if (!allowOidcRateLimit(request)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        boolean secure = isSecureRequest(request);
        String txCookieValue = readCookie(request, OIDC_TX_COOKIE);
        ResponseCookie clearTx = ResponseCookie.from(OIDC_TX_COOKIE, "")
                .httpOnly(true)
                .secure(secure)
                .sameSite("Lax")
                .path("/api/v1/auth/oidc")
                .maxAge(0)
                .build();
        try {
            CallbackSuccess ok = oidcAuthService.handleCallback(code, state, txCookieValue, error, errorDescription);
            ResponseCookie sessionCookie = ResponseCookie.from(JwtAuthenticationFilter.SESSION_COOKIE, ok.consoleJwt())
                    .httpOnly(true)
                    .secure(secure)
                    .sameSite("Lax")
                    .path("/")
                    .maxAge(ok.ttlSeconds())
                    .build();
            ResponseCookie xsrfCookie = ResponseCookie.from(CookieCsrfFilter.XSRF_COOKIE, ok.xsrfToken())
                    .httpOnly(false)
                    .secure(secure)
                    .sameSite("Lax")
                    .path("/")
                    .maxAge(ok.ttlSeconds())
                    .build();
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.SET_COOKIE, clearTx.toString())
                    .header(HttpHeaders.SET_COOKIE, sessionCookie.toString())
                    .header(HttpHeaders.SET_COOKIE, xsrfCookie.toString())
                    .location(URI.create("/#" + ok.redirectPath()))
                    .build();
        } catch (BusinessException ex) {
            String errCode = ex.getStatus() == 403 ? "unmapped_role" : "oidc_failed";
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.SET_COOKIE, clearTx.toString())
                    .location(URI.create("/#/login?oidc_error=" + errCode))
                    .build();
        }
    }

    private boolean allowOidcRateLimit(HttpServletRequest request) {
        if (attemptGuard == null || request == null) {
            return true;
        }
        List<String> trusted = properties != null && properties.getSecurity() != null
                ? properties.getSecurity().getTrustedProxies()
                : List.of();
        String clientIp = ClientIpResolver.resolve(request, trusted);
        return attemptGuard.tryAcquireOidcAttempt(clientIp);
    }

    public static boolean isSecureRequest(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        if (request.isSecure()) {
            return true;
        }
        String proto = request.getHeader("X-Forwarded-Proto");
        return proto != null && "https".equalsIgnoreCase(proto.trim());
    }

    public static String readCookie(HttpServletRequest request, String name) {
        if (request == null || request.getCookies() == null) {
            return null;
        }
        for (Cookie c : request.getCookies()) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }
}
