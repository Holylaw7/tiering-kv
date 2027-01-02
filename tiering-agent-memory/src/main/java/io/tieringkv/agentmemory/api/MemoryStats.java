package io.tieringkv.agentmemory.api;

import io.tieringkv.agentmemory.index.IndexBudgetManager;

/**
 * 租户/命名空间级统计视图（严格兼容既有 5 字段契约，并支持 E3 additive 细粒度观测扩展）。
 */
public record MemoryStats(
        long records,
        long indexResidentBytes,
        long indexBudgetBytes,
        int namespaces,
        boolean degraded,
        Details details) {

    /** 向后兼容 5 参构造（既有调用点与测试 100% 兼容）。 */
    public MemoryStats(
            long records,
            long indexResidentBytes,
            long indexBudgetBytes,
            int namespaces,
            boolean degraded) {
        this(records, indexResidentBytes, indexBudgetBytes, namespaces, degraded, null);
    }

    /** E3 additive 扩展明细（均为真实可计算指标，零虚假占位）。 */
    public record Details(
            String scope,
            String indexMode,
            String indexScanState,
            long asOfMillis,
            IndexBudgetManager.Snapshot budget,
            long streamingFallbacksTotal,
            int loadedNamespaces,
            int trackedNamespaces,
            int residentSegments,
            int coldEvictedNamespaces,
            long tombstoneEntries,
            long consolidateRunsTotal,
            long consolidateMergedTotal,
            long consolidateDeletedTotal) {
    }
}
