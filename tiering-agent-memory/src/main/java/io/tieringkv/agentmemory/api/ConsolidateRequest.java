package io.tieringkv.agentmemory.api;

import java.util.Objects;
import java.util.Set;

/**
 * 确定性记忆合并（{@code consolidate}）请求对象（v7.4.0 MVP-2 · S5 / D3）：
 * 在单 namespace 写锁内按 {@code (tenant, agent, session, kind, canonicalText)} 去重合并。
 */
public record ConsolidateRequest(
        MemoryScope scope,
        Set<MemoryKind> kinds,
        boolean dryRun,
        int maxGroups) {

    public static final int DEFAULT_MAX_GROUPS = 256;
    public static final int MIN_MAX_GROUPS = 1;
    public static final int MAX_MAX_GROUPS = 1_000;

    public ConsolidateRequest {
        Objects.requireNonNull(scope, "scope required");
        kinds = (kinds == null || kinds.isEmpty()) ? null : Set.copyOf(kinds);
        if (maxGroups < MIN_MAX_GROUPS || maxGroups > MAX_MAX_GROUPS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "max_groups must be an integer between " + MIN_MAX_GROUPS + " and " + MAX_MAX_GROUPS);
        }
    }

    public static ConsolidateRequest of(MemoryScope scope, boolean dryRun) {
        return new ConsolidateRequest(scope, null, dryRun, DEFAULT_MAX_GROUPS);
    }
}
