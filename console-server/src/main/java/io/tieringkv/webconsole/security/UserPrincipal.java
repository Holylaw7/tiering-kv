package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.Role;

import java.util.Set;

/**
 * 认证上下文中的当前主体（支持人类 JWT、HttpOnly 会话 Cookie 与细粒度 API Key）。
 */
public record UserPrincipal(
        Long id,
        String username,
        Role role,
        long tokenVersion,
        AuthMethod authMethod,
        Long apiKeyId,
        String apiKeyPrefix,
        Set<ApiKeyScope> apiKeyScopes) {

    public enum AuthMethod {
        JWT,
        COOKIE,
        API_KEY
    }

    public UserPrincipal {
        authMethod = authMethod == null ? AuthMethod.JWT : authMethod;
        apiKeyScopes = apiKeyScopes == null ? Set.of() : Set.copyOf(apiKeyScopes);
    }

    public UserPrincipal(Long id, String username, Role role) {
        this(id, username, role, 0L, AuthMethod.JWT, null, null, Set.of());
    }

    public UserPrincipal(Long id, String username, Role role, long tokenVersion) {
        this(id, username, role, tokenVersion, AuthMethod.JWT, null, null, Set.of());
    }

    public static UserPrincipal forApiKey(Long ownerId, String ownerUsername, Role ownerRole,
                                          Long apiKeyId, String keyPrefix,
                                          Set<ApiKeyScope> scopes) {
        String auditUsername = "apikey:" + keyPrefix + "(" + ownerUsername + ")";
        return new UserPrincipal(ownerId, auditUsername, ownerRole, 0L,
                AuthMethod.API_KEY, apiKeyId, keyPrefix, scopes);
    }

    public UserPrincipal withAuthMethod(AuthMethod method) {
        return new UserPrincipal(id, username, role, tokenVersion, method,
                apiKeyId, apiKeyPrefix, apiKeyScopes);
    }

    public boolean isAdmin() {
        return role == Role.ADMIN && authMethod != AuthMethod.API_KEY;
    }

    public boolean isApiKey() {
        return authMethod == AuthMethod.API_KEY;
    }

    public boolean isCookieAuth() {
        return authMethod == AuthMethod.COOKIE;
    }
}
