package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.AuthSource;
import io.tieringkv.webconsole.domain.OidcAuthState;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.OidcAuthStateRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.JwtService;
import io.tieringkv.webconsole.security.OidcClient;
import io.tieringkv.webconsole.security.UserAuthStateCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 企业级 OIDC/OAuth2 PKCE (S256) 单点登录编排服务（Wave 8B / ADR-0390）：
 * <ul>
 *   <li>生成高熵 {@code state}/{@code txId}/{@code nonce}/{@code code_verifier}（PKCE S256）并落库多副本共享表；</li>
 *   <li>回调常量时间校验浏览器绑定 Cookie {@code tk_oidc_tx} 并原子单次消费 {@code state} 防 CSRF 与重放；</li>
 *   <li>后端换票 + JWKS 非对称验签 + 严格 Claim→RBAC 映射 + JIT 账号同步（严禁用户名碰撞劫持本地账号）。</li>
 * </ul>
 */
@Service
public class OidcAuthService {

    private final ConsoleProperties properties;
    private final OidcClient oidcClient;
    private final OidcAuthStateRepository stateRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuditService auditService;
    private UserAuthStateCache authStateCache;
    private DashboardSseHub sseHub;
    private TransactionTemplate txTemplate;
    private final SecureRandom secureRandom = new SecureRandom();

    public record OidcPublicConfig(boolean enabled, String providerName, boolean localLoginEnabled) {
    }

    public record AuthorizeInitiation(String authorizeUrl, String txId, long ttlSeconds) {
    }

    public record CallbackSuccess(String consoleJwt, String xsrfToken, long ttlSeconds,
                                  String redirectPath, User user) {
    }

    public OidcAuthService(ConsoleProperties properties,
                           OidcClient oidcClient,
                           OidcAuthStateRepository stateRepository,
                           UserRepository userRepository,
                           PasswordEncoder passwordEncoder,
                           JwtService jwtService,
                           AuditService auditService) {
        this.properties = properties;
        this.oidcClient = oidcClient;
        this.stateRepository = stateRepository;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.auditService = auditService;
    }

    @Autowired(required = false)
    void setAuthStateCache(UserAuthStateCache authStateCache) {
        this.authStateCache = authStateCache;
    }

    @Autowired(required = false)
    void setSseHub(DashboardSseHub sseHub) {
        this.sseHub = sseHub;
    }

    @Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    public OidcPublicConfig publicConfig() {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        if (oidc == null || !oidc.isEnabled()) {
            return new OidcPublicConfig(false, "SSO", true);
        }
        String name = oidc.getProviderName() == null || oidc.getProviderName().isBlank()
                ? "SSO" : oidc.getProviderName().trim();
        return new OidcPublicConfig(true, name, oidc.isLocalLoginEnabled());
    }

    /** 发起 OIDC Authorization Code + PKCE (S256) 登录，落库多副本共享状态（M4-P2-05：外部 discovery 移出 DB 事务）。 */
    public AuthorizeInitiation initiateAuthorize(String requestedRedirect) {
        ConsoleProperties.Oidc oidc = requireEnabledOidc();
        OidcClient.DiscoveryMetadata meta = oidcClient.discovery();

        String state = randomUrlSafe(32);
        String txId = randomUrlSafe(32);
        String nonce = randomUrlSafe(32);
        String codeVerifier = randomUrlSafe(32);
        String codeChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256Bytes(codeVerifier));
        String safeRedirect = sanitizeRedirectPath(requestedRedirect);
        long ttlSeconds = Math.max(60L, oidc.getStateTtlSeconds());

        inTx(() -> {
            stateRepository.deleteExpiredBefore(LocalDateTime.now().minusMinutes(5));
            OidcAuthState entity = new OidcAuthState();
            entity.setStateHash(sha256Hex(state));
            entity.setTxHash(sha256Hex(txId));
            entity.setNonce(nonce);
            entity.setCodeVerifier(codeVerifier);
            entity.setRedirectPath(safeRedirect);
            entity.setConsumed(0);
            entity.setExpiresAt(LocalDateTime.now().plusSeconds(ttlSeconds));
            stateRepository.save(entity);
            return null;
        });

        String scopesParam = String.join(" ",
                oidc.getScopes() == null || oidc.getScopes().isEmpty()
                        ? List.of("openid", "profile", "email", "groups") : oidc.getScopes());
        String sep = meta.authorizationEndpoint().contains("?") ? "&" : "?";
        String url = meta.authorizationEndpoint() + sep
                + "response_type=code"
                + "&client_id=" + OidcClient.urlEncode(oidc.getClientId().trim())
                + "&redirect_uri=" + OidcClient.urlEncode(oidc.getRedirectUri().trim())
                + "&scope=" + OidcClient.urlEncode(scopesParam)
                + "&state=" + OidcClient.urlEncode(state)
                + "&nonce=" + OidcClient.urlEncode(nonce)
                + "&code_challenge=" + OidcClient.urlEncode(codeChallenge)
                + "&code_challenge_method=S256";
        return new AuthorizeInitiation(url, txId, ttlSeconds);
    }

    /** 处理 IdP 回调：短事务消费 state -> 事务外换票验签 -> 短事务同步用户并签发会话（v7.3.3 M4-P2-05）。 */
    public CallbackSuccess handleCallback(String code, String state, String txCookieValue,
                                          String error, String errorDescription) {
        ConsoleProperties.Oidc oidc = requireEnabledOidc();
        if (error != null && !error.isBlank()) {
            auditService.record("OIDC_LOGIN_FAILED", "oidc", "idp_error=" + error, false);
            throw BusinessException.unauthorized("OIDC 登录被拒绝：" + error);
        }
        if (code == null || code.isBlank() || state == null || state.isBlank()
                || txCookieValue == null || txCookieValue.isBlank()) {
            auditService.record("OIDC_LOGIN_FAILED", "oidc", "missing code/state/tx_cookie", false);
            throw BusinessException.unauthorized("OIDC 回调参数或浏览器会话绑定缺失");
        }

        OidcAuthState stored = inTx(() -> {
            OidcAuthState found = stateRepository.findByStateHash(sha256Hex(state))
                    .orElseThrow(() -> {
                        auditService.record("OIDC_LOGIN_FAILED", "oidc", "unknown_state", false);
                        return BusinessException.unauthorized("OIDC 授权状态无效或已过期");
                    });

            // 常量时间校验浏览器绑定 Cookie（防 Login CSRF）
            byte[] expectedTx = decodeHexSafe(found.getTxHash());
            byte[] actualTx = sha256Bytes(txCookieValue);
            if (expectedTx == null || !MessageDigest.isEqual(expectedTx, actualTx)) {
                auditService.record("OIDC_LOGIN_FAILED", "oidc", "csrf_tx_mismatch", false);
                throw BusinessException.unauthorized("OIDC 会话绑定校验失败（疑似 CSRF）");
            }

            // 多副本原子单次消费（防重放与并发双消费）
            int consumed = stateRepository.consumeAtomically(found.getId(), LocalDateTime.now());
            if (consumed != 1) {
                auditService.record("OIDC_LOGIN_FAILED", "oidc", "state_replayed_or_expired", false);
                throw BusinessException.unauthorized("OIDC 授权状态已使用或已过期，请重新登录");
            }
            return found;
        });

        OidcClient.OidcIdentity identity;
        try {
            identity = oidcClient.exchangeCodeAndVerify(code, stored.getCodeVerifier(), stored.getNonce());
        } catch (BusinessException ex) {
            auditService.record("OIDC_LOGIN_FAILED", "oidc", ex.getMessage(), false);
            throw ex;
        }

        Optional<Role> mappedRole = mapGroupsToRole(identity.groups(), oidc);
        if (mappedRole.isEmpty()) {
            auditService.record("OIDC_LOGIN_DENIED", identity.username(),
                    "unmapped_groups=" + identity.groups(), false);
            throw BusinessException.forbidden("您的 SSO 账号未命中任何已授权角色组，访问已拒绝");
        }

        User user = inTx(() -> provisionOrSyncUser(identity, mappedRole.get()));
        String consoleJwt = jwtService.issue(user);
        String xsrfToken = randomUrlSafe(32);
        auditService.record("OIDC_LOGIN", user.getUsername(),
                "issuer=" + identity.issuer() + ",role=" + user.getRole() + ",groups=" + identity.groups(), true);
        return new CallbackSuccess(consoleJwt, xsrfToken, jwtService.ttl().toSeconds(),
                stored.getRedirectPath(), user);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        if (txTemplate != null) {
            return txTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    /** 映射外部 groups/roles Claim 至本地最低必要角色（ADMIN > OPS > VIEWER；未命中按 policy 裁决）。 */
    public static Optional<Role> mapGroupsToRole(List<String> userGroups, ConsoleProperties.Oidc oidc) {
        Set<String> normalized = new LinkedHashSet<>();
        if (userGroups != null) {
            for (String g : userGroups) {
                if (g != null && !g.isBlank()) {
                    normalized.add(g.trim());
                }
            }
        }
        if (intersects(normalized, oidc.getAdminGroups())) {
            return Optional.of(Role.ADMIN);
        }
        if (intersects(normalized, oidc.getOpsGroups())) {
            return Optional.of(Role.OPS);
        }
        if (intersects(normalized, oidc.getViewerGroups())) {
            return Optional.of(Role.VIEWER);
        }
        String policy = oidc.getUnmappedRolePolicy() == null
                ? "DENY" : oidc.getUnmappedRolePolicy().trim().toUpperCase(Locale.ROOT);
        if ("VIEWER".equals(policy)) {
            return Optional.of(Role.VIEWER);
        }
        return Optional.empty();
    }

    private User provisionOrSyncUser(OidcClient.OidcIdentity identity, Role role) {
        Optional<User> existingOpt = userRepository.findByExternalIssuerAndExternalSubject(
                identity.issuer(), identity.subject());
        if (existingOpt.isPresent()) {
            User existing = existingOpt.get();
            if (existing.getStatus() != 1) {
                auditService.record("OIDC_LOGIN_FAILED", existing.getUsername(), "account_disabled", false);
                throw BusinessException.unauthorized("登录认证失败，请联系管理员");
            }
            boolean roleChanged = existing.getRole() != role;
            existing.setRole(role);
            existing.setNickname(clamp(identity.nickname(), 64));
            if (identity.email() != null && !identity.email().isBlank()) {
                existing.setEmail(clamp(identity.email(), 128));
            }
            existing.setLastLoginAt(LocalDateTime.now());
            if (roleChanged) {
                existing.bumpTokenVersion();
            }
            userRepository.save(existing);
            if (authStateCache != null) {
                authStateCache.evictAfterCommit(existing.getId());
            }
            if (roleChanged && sseHub != null) {
                sseHub.disconnectUserAfterCommit(existing.getId(), "oidc_role_changed");
            }
            return existing;
        }

        // 新建 OIDC 联邦账号：严格防与本地账号撞名劫持（如外部 preferred_username=admin 绝不关联本地 admin）
        String username = allocateSafeUsername(identity);
        User created = new User();
        created.setUsername(username);
        // 写入不可用的高熵随机 BCrypt 散列，并在 AuthService 禁止 OIDC 账号走本地口令登录
        created.setPassword(passwordEncoder.encode("OIDC_UNUSABLE_" + randomUrlSafe(32)));
        created.setNickname(clamp(identity.nickname(), 64));
        created.setEmail(clamp(identity.email(), 128));
        created.setRole(role);
        created.setStatus(1);
        created.setAuthSource(AuthSource.OIDC);
        created.setExternalIssuer(clamp(identity.issuer(), 255));
        created.setExternalSubject(clamp(identity.subject(), 191));
        created.setLastLoginAt(LocalDateTime.now());
        return userRepository.save(created);
    }

    private String allocateSafeUsername(OidcClient.OidcIdentity identity) {
        String raw = identity.username() == null ? "oidc_user" : identity.username().trim();
        String sanitized = raw.replaceAll("[^a-zA-Z0-9._@-]", "_");
        if (sanitized.isBlank() || sanitized.replace("_", "").isEmpty()) {
            sanitized = "oidc_user";
        }
        String candidate = clamp(sanitized, 64);
        if (!userRepository.existsByUsername(candidate)) {
            return candidate;
        }
        String subSuffix = sha256Hex(identity.issuer() + "|" + identity.subject()).substring(0, 8);
        String base = clamp(sanitized, 50);
        String withSuffix = base + "_sso_" + subSuffix;
        if (!userRepository.existsByUsername(withSuffix)) {
            return withSuffix;
        }
        return "oidc_" + sha256Hex(identity.issuer() + "|" + identity.subject()).substring(0, 16);
    }

    private ConsoleProperties.Oidc requireEnabledOidc() {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        if (oidc == null || !oidc.isEnabled()) {
            throw BusinessException.notFound("OIDC 单点登录未启用");
        }
        return oidc;
    }

    static String sanitizeRedirectPath(String requested) {
        if (requested == null || requested.isBlank()) {
            return "/dashboard";
        }
        String trimmed = requested.trim();
        if (!trimmed.startsWith("/") || trimmed.startsWith("//")
                || trimmed.contains("://") || trimmed.contains("\r") || trimmed.contains("\n")) {
            return "/dashboard";
        }
        return clamp(trimmed, 255);
    }

    private static boolean intersects(Set<String> actual, List<String> configured) {
        if (actual.isEmpty() || configured == null || configured.isEmpty()) {
            return false;
        }
        for (String group : configured) {
            if (group != null && !group.isBlank() && actual.contains(group.trim())) {
                return true;
            }
        }
        return false;
    }

    private String randomUrlSafe(int bytes) {
        byte[] buf = new byte[bytes];
        secureRandom.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    static String sha256Hex(String raw) {
        return HexFormat.of().formatHex(sha256Bytes(raw));
    }

    static byte[] sha256Bytes(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(raw.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static byte[] decodeHexSafe(String hex) {
        if (hex == null || hex.length() != 64) {
            return null;
        }
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String clamp(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }
}
