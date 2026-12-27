package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.observability.RequestCorrelationFilter;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.service.ApiKeyService;
import io.tieringkv.webconsole.web.OidcController;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * 统一请求认证过滤器（v6.1.0 A2 + Wave 8A ADR-0389）：
 * <ul>
 *   <li>支持 {@code X-API-Key: tkv_...} 与 {@code Authorization: Bearer tkv_...} 细粒度 API Key 鉴权
 *       （仅写入 {@code SCOPE_*} 权限，由紧随其后的 {@link ApiKeyScopeEnforcementFilter} 执行默认拒绝白名单校验）；</li>
 *   <li>支持人类用户 {@code Authorization: Bearer <JWT>} 并实时校验启用状态与令牌版本号；</li>
 *   <li>任一校验失败均不写入 SecurityContext，交由入口点统一返回 401。</li>
 * </ul>
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String SESSION_COOKIE = "tk_console_session";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final UserAuthStateCache authStateCache;
    private final ApiKeyService apiKeyService;
    private final ConsoleProperties properties;

    public JwtAuthenticationFilter(JwtService jwtService) {
        this(jwtService, null, null, null, null);
    }

    public JwtAuthenticationFilter(JwtService jwtService, UserRepository userRepository) {
        this(jwtService, userRepository, null, null, null);
    }

    public JwtAuthenticationFilter(JwtService jwtService,
                                   UserRepository userRepository,
                                   UserAuthStateCache authStateCache) {
        this(jwtService, userRepository, authStateCache, null, null);
    }

    @Autowired
    public JwtAuthenticationFilter(JwtService jwtService,
                                   @Autowired(required = false) UserRepository userRepository,
                                   @Autowired(required = false) UserAuthStateCache authStateCache,
                                   @Autowired(required = false) ApiKeyService apiKeyService,
                                   @Autowired(required = false) ConsoleProperties properties) {
        this.jwtService = jwtService;
        this.userRepository = userRepository;
        this.authStateCache = authStateCache;
        this.apiKeyService = apiKeyService;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String apiKeyHeader = request.getHeader(API_KEY_HEADER);
            String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (apiKeyHeader != null && !apiKeyHeader.isBlank()) {
                authenticateApiKey(apiKeyHeader.trim(), request);
            } else if (authHeader != null && authHeader.startsWith(BEARER_PREFIX)) {
                String token = authHeader.substring(BEARER_PREFIX.length()).trim();
                if (token.startsWith(ApiKeyService.KEY_MAGIC_PREFIX)) {
                    authenticateApiKey(token, request);
                } else {
                    authenticateJwt(token, UserPrincipal.AuthMethod.JWT, request);
                }
            } else {
                String cookieToken = OidcController.readCookie(request, SESSION_COOKIE);
                if (cookieToken != null && !cookieToken.isBlank()) {
                    authenticateJwt(cookieToken.trim(), UserPrincipal.AuthMethod.COOKIE, request);
                }
            }
        }
        filterChain.doFilter(request, response);
    }

    private void authenticateApiKey(String rawKey, HttpServletRequest request) {
        if (apiKeyService == null) {
            return;
        }
        List<String> trusted = properties != null && properties.getSecurity() != null
                ? properties.getSecurity().getTrustedProxies() : List.of();
        String clientIp = ClientIpResolver.resolve(request, trusted);
        apiKeyService.authenticate(rawKey, clientIp).ifPresent(principal -> {
            List<GrantedAuthority> scopeAuthorities = principal.apiKeyScopes().stream()
                    .map(scope -> (GrantedAuthority) new SimpleGrantedAuthority(scope.authority()))
                    .toList();
            var authentication = new UsernamePasswordAuthenticationToken(principal, null, scopeAuthorities);
            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            RequestCorrelationFilter.bindActor(principal);
        });
    }

    private void authenticateJwt(String token, UserPrincipal.AuthMethod authMethod, HttpServletRequest request) {
        jwtService.parse(token)
                .flatMap(this::verifyActivePrincipal)
                .map(principal -> principal.withAuthMethod(authMethod))
                .ifPresent(principal -> {
                    var authentication = new UsernamePasswordAuthenticationToken(
                            principal, null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + principal.role().name())));
                    authentication.setDetails(
                            new WebAuthenticationDetailsSource().buildDetails(request));
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                    RequestCorrelationFilter.bindActor(principal);
                });
    }

    private Optional<UserPrincipal> verifyActivePrincipal(UserPrincipal candidate) {
        if (userRepository == null) {
            return Optional.of(candidate);
        }
        if (authStateCache != null) {
            return authStateCache.getOrLoad(
                            candidate.id(),
                            candidate.tokenVersion(),
                            id -> userRepository.findById(id).map(UserAuthStateCache.AuthState::from))
                    .filter(state -> state.status() == 1)
                    .filter(state -> state.tokenVersion() == candidate.tokenVersion())
                    .map(UserAuthStateCache.AuthState::toPrincipal);
        }
        return userRepository.findById(candidate.id())
                .filter(user -> user.getStatus() == 1)
                .filter(user -> user.getTokenVersion() == candidate.tokenVersion())
                .map(JwtAuthenticationFilter::toLivePrincipal);
    }

    private static UserPrincipal toLivePrincipal(User user) {
        return new UserPrincipal(user.getId(), user.getUsername(), user.getRole(), user.getTokenVersion());
    }
}
