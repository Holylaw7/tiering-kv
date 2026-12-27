package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.AuthSource;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.observability.LogRateLimiter;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.JwtService;
import io.tieringkv.webconsole.security.LoginAttemptGuard;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.UserAuthStateCache;
import io.tieringkv.webconsole.security.UserPrincipal;
import io.tieringkv.webconsole.web.dto.ChangePasswordRequest;
import io.tieringkv.webconsole.web.dto.LoginRequest;
import io.tieringkv.webconsole.web.dto.LoginResponse;
import io.tieringkv.webconsole.web.dto.UserView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/** 认证服务：口令校验 + 令牌签发。 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuditService auditService;
    private final LoginAttemptGuard attemptGuard;
    private final LogRateLimiter rateLimitWarnLimiter = new LogRateLimiter();
    /** v7.3.3 M4-P2-03：同成本哑散列，消除不存在/禁用/OIDC 账号分支与真实口令校验间的耗时侧信道。 */
    private final String dummyPasswordHash;
    private UserAuthStateCache authStateCache;
    private DashboardSseHub sseHub;
    private ConsoleProperties properties;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder,
                       JwtService jwtService, AuditService auditService,
                       LoginAttemptGuard attemptGuard) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.auditService = auditService;
        this.attemptGuard = attemptGuard;
        String encoded = passwordEncoder == null ? null : passwordEncoder.encode("tieringkv-dummy-timing-guard");
        this.dummyPasswordHash = encoded != null ? encoded : "$2a$10$dummyhashfortimingguard000000000000000000000000000000";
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
    void setProperties(ConsoleProperties properties) {
        this.properties = properties;
    }

    @Transactional
    public LoginResponse login(LoginRequest request) {
        return login(request, null);
    }

    @Transactional
    public LoginResponse login(LoginRequest request, String clientIp) {
        if (properties != null && properties.getOidc() != null
                && properties.getOidc().isEnabled()
                && !properties.getOidc().isLocalLoginEnabled()) {
            throw BusinessException.forbidden("已禁用本地口令登录，请使用企业单点登录（SSO）");
        }
        String username = request.username().trim();
        // v7.3.3 M4-P2-02/04：先原子预占来源 IP 与「用户名+IP」组合配额，消除并发放大与跨 IP 锁号 DoS
        if (!attemptGuard.tryAcquireIpAttempt(clientIp)) {
            long suppressed = rateLimitWarnLimiter.tryAcquire();
            if (suppressed >= 0L) {
                OpsStructuredLog.warn(log, OpsEventCode.AUTH_LOGIN_FAIL,
                        "登录被来源 IP 限流拦截", "username", username, "reason", "ip_rate_limited",
                        "suppressed", suppressed);
            } else {
                OpsStructuredLog.debug(log, OpsEventCode.AUTH_LOGIN_FAIL,
                        "登录被来源 IP 限流拦截（已节流）", "username", username, "reason", "ip_rate_limited");
            }
            auditService.record("LOGIN", username, "来源 IP(" + clientIp + ") 失败次数过多，已限流", false);
            throw BusinessException.tooManyRequests(
                    "当前来源失败尝试过多，请 " + attemptGuard.remainingIpSeconds(clientIp) + " 秒后再试");
        }
        if (!attemptGuard.tryAcquireUserAttempt(username, clientIp)) {
            attemptGuard.releaseIpAttempt(clientIp);
            long suppressed = rateLimitWarnLimiter.tryAcquire();
            if (suppressed >= 0L) {
                OpsStructuredLog.warn(log, OpsEventCode.AUTH_LOGIN_FAIL,
                        "登录被账号失败频率限流拦截", "username", username, "reason", "user_rate_limited",
                        "suppressed", suppressed);
            } else {
                OpsStructuredLog.debug(log, OpsEventCode.AUTH_LOGIN_FAIL,
                        "登录被账号失败频率限流拦截（已节流）", "username", username, "reason", "user_rate_limited");
            }
            auditService.record("LOGIN", username, "失败次数过多，已限流", false);
            throw BusinessException.tooManyRequests(
                    "登录失败次数过多，请 " + attemptGuard.remainingSeconds(username, clientIp) + " 秒后再试");
        }
        // v7.3.3 M4-P2-03：未知用户、禁用用户、OIDC 账号均执行等成本 BCrypt 比对并返回统一 401 文案防枚举
        User user = userRepository.findByUsername(username).orElse(null);
        if (user == null) {
            passwordEncoder.matches(request.password(), dummyPasswordHash);
            OpsStructuredLog.warn(log, OpsEventCode.AUTH_LOGIN_FAIL,
                    "登录认证失败", "username", username, "reason", "unknown_user");
            throw BusinessException.unauthorized("用户名或密码错误");
        }
        if (user.getStatus() != 1) {
            passwordEncoder.matches(request.password(), dummyPasswordHash);
            OpsStructuredLog.warn(log, OpsEventCode.AUTH_LOGIN_FAIL,
                    "登录认证失败（账号已禁用）", "username", user.getUsername(), "reason", "disabled");
            auditService.record("LOGIN", user.getUsername(), "账号已禁用", false);
            throw BusinessException.unauthorized("用户名或密码错误");
        }
        if (user.getAuthSource() == AuthSource.OIDC) {
            passwordEncoder.matches(request.password(), dummyPasswordHash);
            OpsStructuredLog.warn(log, OpsEventCode.AUTH_LOGIN_FAIL,
                    "登录认证失败（OIDC 账号禁止本地口令登录）", "username", user.getUsername(), "reason", "oidc_only");
            auditService.record("LOGIN", user.getUsername(), "OIDC 账号禁止本地口令登录", false);
            throw BusinessException.unauthorized("用户名或密码错误");
        }
        if (!passwordEncoder.matches(request.password(), user.getPassword())) {
            OpsStructuredLog.warn(log, OpsEventCode.AUTH_LOGIN_FAIL,
                    "登录认证失败（口令错误）", "username", user.getUsername(), "reason", "bad_password");
            auditService.record("LOGIN", user.getUsername(), "口令错误", false);
            throw BusinessException.unauthorized("用户名或密码错误");
        }
        attemptGuard.recordSuccess(username, clientIp);
        attemptGuard.releaseIpAttempt(clientIp);
        user.setLastLoginAt(LocalDateTime.now());
        userRepository.save(user);
        evictAuthCache(user.getId());
        String token = jwtService.issue(user);
        auditService.record("LOGIN", user.getUsername(), "登录成功", true);
        return new LoginResponse(token, jwtService.ttl().toSeconds(), UserView.of(user));
    }

    /**
     * 自助修改口令（TD-087 + v6.1.0 A2）：校验原口令 → 更新散列 → 递增 token_version 即时吊销旧令牌 → 审计留痕。
     */
    @Transactional
    public void changePassword(ChangePasswordRequest request) {
        UserPrincipal principal = SecurityUtils.currentUser();
        User user = userRepository.findById(principal.id())
                .orElseThrow(() -> BusinessException.unauthorized("用户不存在"));
        if (user.getAuthSource() == AuthSource.OIDC) {
            throw BusinessException.badRequest("SSO 账号请前往身份提供商修改密码");
        }
        if (!passwordEncoder.matches(request.oldPassword(), user.getPassword())) {
            auditService.record("PASSWORD_CHANGE", user.getUsername(), "原口令错误", false);
            throw BusinessException.badRequest("原口令不正确");
        }
        if (passwordEncoder.matches(request.newPassword(), user.getPassword())) {
            throw BusinessException.badRequest("新口令不能与原口令相同");
        }
        user.setPassword(passwordEncoder.encode(request.newPassword()));
        user.bumpTokenVersion();
        userRepository.save(user);
        evictAuthCache(user.getId());
        disconnectSse(user.getId(), "password_changed");
        attemptGuard.recordSuccess(user.getUsername());
        auditService.record("PASSWORD_CHANGE", user.getUsername(), "自助修改并吊销旧令牌", true);
    }

    /** 主动登出（v6.1.0 A2）：递增 token_version，立即使当前用户所有已签发 JWT 跨副本失效。 */
    @Transactional
    public void logout() {
        UserPrincipal principal = SecurityUtils.currentUser();
        User user = userRepository.findById(principal.id())
                .orElseThrow(() -> BusinessException.unauthorized("用户不存在"));
        user.bumpTokenVersion();
        userRepository.save(user);
        evictAuthCache(user.getId());
        disconnectSse(user.getId(), "logout");
        auditService.record("LOGOUT", user.getUsername(), "主动登出并吊销令牌", true);
    }

    private void evictAuthCache(Long userId) {
        if (authStateCache != null) {
            authStateCache.evictAfterCommit(userId);
        }
    }

    private void disconnectSse(Long userId, String reason) {
        if (sseHub != null) {
            sseHub.disconnectUserAfterCommit(userId, reason);
        }
    }

    public UserView currentUser() {
        return userRepository.findById(SecurityUtils.currentUser().id())
                .map(UserView::of)
                .orElseThrow(() -> BusinessException.unauthorized("用户不存在"));
    }
}
