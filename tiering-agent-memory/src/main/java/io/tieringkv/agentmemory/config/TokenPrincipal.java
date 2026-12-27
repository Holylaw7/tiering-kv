package io.tieringkv.agentmemory.config;

import java.util.Objects;
import java.util.Set;

/**
 * 经服务端 Bearer Token 强绑定的调用主体（IB-6）：
 * {@code tenantId} 与允许访问的 {@code agentId} 集合均由服务端决定，调用方请求体严禁覆盖。
 */
public final class TokenPrincipal {

    private final String tenantId;
    private final Set<String> allowedAgents;
    private final boolean wildcardAgents;

    public TokenPrincipal(String tenantId, Set<String> allowedAgents, boolean wildcardAgents) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        this.tenantId = tenantId;
        this.wildcardAgents = wildcardAgents;
        this.allowedAgents = wildcardAgents ? Set.of() : Set.copyOf(Objects.requireNonNull(allowedAgents));
    }

    public static TokenPrincipal allAgents(String tenantId) {
        return new TokenPrincipal(tenantId, Set.of(), true);
    }

    public String tenantId() {
        return tenantId;
    }

    public Set<String> allowedAgents() {
        return allowedAgents;
    }

    public boolean wildcardAgents() {
        return wildcardAgents;
    }

    public boolean allowsAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return false;
        }
        return wildcardAgents || allowedAgents.contains(agentId);
    }
}
