package io.tieringkv.agentmemory.api;

import java.util.List;

/**
 * 确定性 {@code consolidate} 执行结果（支持 {@code dry_run=true} 零写预览与幂等 apply）。
 */
public record ConsolidateResult(
        boolean dryRun,
        int scannedRecords,
        int duplicateGroups,
        int mergedRecords,
        int deletedRecords,
        long namespaceGeneration,
        List<MergedGroup> groups) {

    public ConsolidateResult {
        groups = groups == null ? List.of() : List.copyOf(groups);
    }

    public record MergedGroup(
            String winnerId,
            List<String> loserIds,
            MemoryKind kind,
            String sessionId,
            long winnerVersion,
            double mergedImportance) {

        public MergedGroup {
            loserIds = loserIds == null ? List.of() : List.copyOf(loserIds);
        }
    }
}
