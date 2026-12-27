package io.tieringkv.agentmemory.api;

/**
 * 租户/命名空间级统计视图（严格对齐 bench-kit {@code GET /v1/memory/stats} 契约）。
 */
public record MemoryStats(
        long records,
        long indexResidentBytes,
        long indexBudgetBytes,
        int namespaces,
        boolean degraded) {
}
