package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.domain.ApiKey;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.ApiKeyRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.UserPrincipal;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.ApiKeyCreateResponse;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.ApiKeyScopeView;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.ApiKeyView;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.CreateApiKeyRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 细粒度 API Key 生命周期管理与常量时间鉴权服务（Wave 8A / ADR-0389）：
 * <ul>
 *   <li>格式 {@code tkv_<8位Base62前缀>_<43位Base64URL(256-bit CSPRNG)>}；</li>
 *   <li>创建瞬间仅回显一次明文，库内仅存 {@code key_prefix} 与 {@code SHA-256} 摘要；</li>
 *   <li>校验使用 {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比对，并实时联动校验属主状态与角色上限。</li>
 * </ul>
 */
@Service
public class ApiKeyService {

    public static final String KEY_MAGIC_PREFIX = "tkv_";
    private static final int PREFIX_RANDOM_LEN = 8;
    private static final int KEY_PREFIX_TOTAL_LEN = KEY_MAGIC_PREFIX.length() + PREFIX_RANDOM_LEN; // 12
    private static final int SECRET_RANDOM_BYTES = 32; // 256-bit
    private static final int MAX_ACTIVE_KEYS_PER_USER = 20;
    private static final long LAST_USED_THROTTLE_MILLIS = 60_000L;
    private static final char[] BASE62 =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();

    private final ApiKeyRepository apiKeyRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final TransactionTemplate requiresNewTx;
    private final SecureRandom secureRandom = new SecureRandom();
    private final ConcurrentHashMap<Long, Long> lastUsedTouchAt = new ConcurrentHashMap<>();
    private DashboardSseHub sseHub;

    @Autowired(required = false)
    void setSseHub(DashboardSseHub sseHub) {
        this.sseHub = sseHub;
    }

    public ApiKeyService(ApiKeyRepository apiKeyRepository,
                         UserRepository userRepository,
                         AuditService auditService) {
        this(apiKeyRepository, userRepository, auditService, null);
    }

    @Autowired
    public ApiKeyService(ApiKeyRepository apiKeyRepository,
                         UserRepository userRepository,
                         AuditService auditService,
                         @Autowired(required = false) TransactionTemplate transactionTemplate) {
        this.apiKeyRepository = apiKeyRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        if (transactionTemplate != null && transactionTemplate.getTransactionManager() != null) {
            TransactionTemplate copy = new TransactionTemplate(transactionTemplate.getTransactionManager());
            copy.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTx = copy;
        } else {
            this.requiresNewTx = null;
        }
    }

    /** 列出所有可选 Scope 并按当前用户角色标注是否允许勾选。 */
    public List<ApiKeyScopeView> availableScopes() {
        UserPrincipal caller = SecurityUtils.currentUser();
        if (caller.isApiKey()) {
            throw BusinessException.forbidden("API Key 不允许查询或管理 API Key");
        }
        Role currentRole = caller.role();
        return Arrays.stream(ApiKeyScope.values())
                .map(s -> new ApiKeyScopeView(
                        s.code(), s.minRole(), s.description(), s.isAllowedForRole(currentRole)))
                .toList();
    }

    /** 列表查询：ADMIN 可查看全部（或按 ownerUserId 筛选），非 ADMIN 仅可见本人名下 Key。 */
    public List<ApiKeyView> list(Long ownerUserId, boolean includeRevoked) {
        UserPrincipal caller = SecurityUtils.currentUser();
        if (caller.isApiKey()) {
            throw BusinessException.forbidden("API Key 不允许查询或管理 API Key");
        }
        List<ApiKey> rows;
        if (caller.isAdmin()) {
            rows = ownerUserId != null
                    ? apiKeyRepository.findByOwnerUserIdOrderByCreatedAtDesc(ownerUserId)
                    : apiKeyRepository.findAllByOrderByCreatedAtDesc();
        } else {
            rows = apiKeyRepository.findByOwnerUserIdOrderByCreatedAtDesc(caller.id());
        }
        return rows.stream()
                .filter(k -> includeRevoked || k.getStatus() == ApiKey.STATUS_ACTIVE)
                .map(ApiKeyView::of)
                .toList();
    }

    /** 创建新 API Key：校验 Scope 不越权、生成 256-bit 随机凭据、仅存哈希并单次回显明文。 */
    @Transactional
    public ApiKeyCreateResponse create(CreateApiKeyRequest request) {
        UserPrincipal caller = SecurityUtils.currentUser();
        if (caller.isApiKey()) {
            throw BusinessException.forbidden("API Key 不允许再签发新的 API Key");
        }
        User owner = userRepository.findById(caller.id())
                .filter(u -> u.getStatus() == 1)
                .orElseThrow(() -> BusinessException.unauthorized("当前用户不存在或已禁用"));

        long activeCount = apiKeyRepository.countByOwnerUserIdAndStatus(owner.getId(), ApiKey.STATUS_ACTIVE);
        if (activeCount >= MAX_ACTIVE_KEYS_PER_USER) {
            throw BusinessException.badRequest("单用户最多同时持有 " + MAX_ACTIVE_KEYS_PER_USER + " 把活跃 API Key");
        }

        Set<ApiKeyScope> scopes = resolveAndValidateScopes(request.scopes(), owner.getRole());
        String keyPrefix = generateUniquePrefix();
        String secretPart = generateSecretPart();
        String plaintext = keyPrefix + "_" + secretPart;
        String hashHex = sha256Hex(plaintext);

        ApiKey entity = new ApiKey();
        entity.setName(request.name().trim());
        entity.setDescription(request.description() == null ? null : request.description().trim());
        entity.setKeyPrefix(keyPrefix);
        entity.setKeyHash(hashHex);
        entity.setScopes(ApiKeyScope.toCsv(scopes));
        entity.setOwnerUserId(owner.getId());
        entity.setOwnerUsername(owner.getUsername());
        entity.setStatus(ApiKey.STATUS_ACTIVE);
        if (request.expiresInDays() != null) {
            entity.setExpiresAt(LocalDateTime.now().plusDays(request.expiresInDays()));
        }
        apiKeyRepository.save(entity);

        auditService.record("API_KEY_CREATE", keyPrefix,
                "name=" + entity.getName() + ",scopes=" + entity.getScopes()
                        + (entity.getExpiresAt() != null ? ",expiresAt=" + entity.getExpiresAt() : ""),
                true);
        return new ApiKeyCreateResponse(ApiKeyView.of(entity), plaintext);
    }

    /** 即时吊销 API Key（属主本人或 ADMIN 可操作，幂等）。 */
    @Transactional
    public ApiKeyView revoke(Long id) {
        UserPrincipal caller = SecurityUtils.currentUser();
        if (caller.isApiKey()) {
            throw BusinessException.forbidden("API Key 不允许管理或吊销 API Key");
        }
        ApiKey key = apiKeyRepository.findById(id)
                .orElseThrow(() -> BusinessException.notFound("API Key 不存在：" + id));
        if (!caller.isAdmin() && !caller.id().equals(key.getOwnerUserId())) {
            throw BusinessException.forbidden("仅管理员或属主本人可吊销该 API Key");
        }
        if (key.getStatus() == ApiKey.STATUS_ACTIVE) {
            key.setStatus(ApiKey.STATUS_REVOKED);
            key.setRevokedAt(LocalDateTime.now());
            key.setRevokedBy(caller.username());
            apiKeyRepository.save(key);
            lastUsedTouchAt.remove(key.getId());
            if (sseHub != null) {
                sseHub.disconnectApiKeyAfterCommit(key.getId(), "api_key_revoked");
            }
            auditService.record("API_KEY_REVOKE", key.getKeyPrefix(),
                    "id=" + key.getId() + ",owner=" + key.getOwnerUsername(), true);
        }
        return ApiKeyView.of(key);
    }

    /**
     * 校验原始 API Key（供 {@code JwtAuthenticationFilter} 调用）：
     * 1) 格式前缀提取；2) 数据库单行查找；3) {@link MessageDigest#isEqual} 常量时间比对；
     * 4) 校验活跃状态、未过期与属主实时状态/角色上限；5) 60 秒节流更新最近使用时间。
     */
    public Optional<UserPrincipal> authenticate(String rawKey, String clientIp) {
        if (!isApiKeyFormat(rawKey)) {
            return Optional.empty();
        }
        String prefix = rawKey.substring(0, KEY_PREFIX_TOTAL_LEN);
        Optional<ApiKey> found = apiKeyRepository.findByKeyPrefix(prefix);
        if (found.isEmpty()) {
            // 仍执行一次哈希，降低无效前缀与有效前缀的时间差
            sha256Bytes(rawKey);
            return Optional.empty();
        }
        ApiKey key = found.get();
        byte[] computedDigest = sha256Bytes(rawKey);
        byte[] storedDigest = decodeHexSafe(key.getKeyHash());
        if (storedDigest == null || !MessageDigest.isEqual(storedDigest, computedDigest)) {
            return Optional.empty();
        }
        if (key.getStatus() != ApiKey.STATUS_ACTIVE) {
            return Optional.empty();
        }
        LocalDateTime now = LocalDateTime.now();
        if (key.getExpiresAt() != null && !key.getExpiresAt().isAfter(now)) {
            return Optional.empty();
        }
        Set<ApiKeyScope> scopes = ApiKeyScope.parseCsv(key.getScopes());
        if (scopes.isEmpty()) {
            return Optional.empty();
        }
        Optional<User> ownerOpt = userRepository.findById(key.getOwnerUserId());
        if (ownerOpt.isEmpty() || ownerOpt.get().getStatus() != 1) {
            return Optional.empty();
        }
        User owner = ownerOpt.get();
        // 属主角色若已被降权至低于该 Key 任一 Scope 门槛，则立即 Fail-Closed
        for (ApiKeyScope scope : scopes) {
            if (!scope.isAllowedForRole(owner.getRole())) {
                return Optional.empty();
            }
        }
        touchLastUsedThrottled(key.getId(), now, clientIp);
        return Optional.of(UserPrincipal.forApiKey(
                owner.getId(), owner.getUsername(), owner.getRole(),
                key.getId(), key.getKeyPrefix(), scopes));
    }

    public static boolean isApiKeyFormat(String raw) {
        if (raw == null || raw.length() < KEY_PREFIX_TOTAL_LEN + 16 || raw.length() > 128) {
            return false;
        }
        return raw.startsWith(KEY_MAGIC_PREFIX)
                && raw.charAt(KEY_PREFIX_TOTAL_LEN) == '_';
    }

    static String sha256Hex(String plaintext) {
        return HexFormat.of().formatHex(sha256Bytes(plaintext));
    }

    static byte[] sha256Bytes(String plaintext) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(plaintext.getBytes(StandardCharsets.UTF_8));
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

    private Set<ApiKeyScope> resolveAndValidateScopes(List<String> rawScopes, Role ownerRole) {
        Set<ApiKeyScope> resolved = new LinkedHashSet<>();
        for (String code : rawScopes) {
            ApiKeyScope scope = ApiKeyScope.fromCode(code)
                    .orElseThrow(() -> BusinessException.badRequest("不支持的权限 Scope：" + code));
            if (!scope.isAllowedForRole(ownerRole)) {
                throw BusinessException.forbidden(
                        "当前角色(" + ownerRole + ")无权签发 Scope：" + scope.code()
                                + "（最低需要 " + scope.minRole() + "）");
            }
            resolved.add(scope);
        }
        if (resolved.isEmpty()) {
            throw BusinessException.badRequest("至少需要提供一个有效权限 Scope");
        }
        return resolved;
    }

    private String generateUniquePrefix() {
        for (int attempt = 0; attempt < 8; attempt++) {
            StringBuilder sb = new StringBuilder(KEY_PREFIX_TOTAL_LEN);
            sb.append(KEY_MAGIC_PREFIX);
            for (int i = 0; i < PREFIX_RANDOM_LEN; i++) {
                sb.append(BASE62[secureRandom.nextInt(BASE62.length)]);
            }
            String candidate = sb.toString();
            if (!apiKeyRepository.existsByKeyPrefix(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("failed to allocate unique API key prefix");
    }

    private String generateSecretPart() {
        byte[] bytes = new byte[SECRET_RANDOM_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void touchLastUsedThrottled(Long keyId, LocalDateTime now, String clientIp) {
        long nowMillis = System.currentTimeMillis();
        Long prev = lastUsedTouchAt.get(keyId);
        if (prev != null && nowMillis - prev < LAST_USED_THROTTLE_MILLIS) {
            return;
        }
        lastUsedTouchAt.put(keyId, nowMillis);
        String ip = clientIp == null ? null : (clientIp.length() <= 64 ? clientIp : clientIp.substring(0, 64));
        try {
            if (requiresNewTx != null) {
                requiresNewTx.executeWithoutResult(status -> apiKeyRepository.touchLastUsed(keyId, now, ip));
            }
        } catch (RuntimeException ignored) {
            // 最近使用时间更新失败绝不阻断已通过鉴权的请求
        }
    }
}
