package io.tieringkv.webconsole.web.dto;

import java.time.LocalDateTime;
import java.util.List;

/** PITR 时间点恢复观测、Dry-Run 预演与离线审批计划 DTO（Wave 4 K3-3，ADR-0378）。 */
public final class PitrDtos {

    private PitrDtos() {
    }

    public record PitrSnapshotSummary(
            String snapshotId,
            long createdAtEpochMillis,
            long clearEpoch,
            int walShardCount,
            int memTableEntries,
            int coldTableCount,
            boolean localAvailable,
            boolean archivedInStore) {
    }

    public record PitrWindowView(
            boolean supported,
            boolean archiveEnabled,
            String archiveBackend,
            String archiveLocation,
            long earliestTimestampMillis,
            long latestTimestampMillis,
            String vectorScope,
            List<PitrSnapshotSummary> snapshots) {
    }

    public record SnapshotVerifyView(
            boolean supported,
            boolean valid,
            String snapshotId,
            long createdAtEpochMillis,
            long clearEpoch,
            int walShardCount,
            int memTableEntries,
            int coldTableCount,
            int fileCount,
            boolean archivedInStore,
            List<String> errors) {
    }

    public record PitrGapDetail(
            int shardId,
            long fromSequence,
            long toSequence,
            String reason) {
    }

    public record PitrPreviewRequest(
            Long instanceId,
            String targetMode,
            Long targetTimestampMillis,
            String baseSnapshotId,
            String targetDataDir) {
    }

    public record PitrPreviewView(
            boolean valid,
            String selectedSnapshotId,
            String snapshotSource,
            String targetMode,
            long targetTimestampMillis,
            long baseCreatedAtEpochMillis,
            long baseClearEpoch,
            long estimatedClearEpoch,
            int clearBarriersCrossed,
            int shardCount,
            long segmentsToReplay,
            long bytesToReplay,
            String vectorScope,
            String archiveBackend,
            String archiveLocation,
            List<PitrGapDetail> gaps,
            String error,
            String cliCommand) {
    }

    public record PitrPlanApproveRequest(
            Long instanceId,
            String targetMode,
            Long targetTimestampMillis,
            String baseSnapshotId,
            String targetDataDir,
            String confirmInstanceName,
            String note) {
    }

    public record PitrPlanView(
            Long id,
            Long instanceId,
            String instanceName,
            String baseSnapshotId,
            String targetMode,
            long targetTimestampMillis,
            String targetDataDir,
            String archiveBackend,
            String archiveLocation,
            long segmentsToReplay,
            int clearBarriersCrossed,
            String vectorScope,
            String cliCommand,
            String status,
            String approvedBy,
            String note,
            LocalDateTime createdAt) {
    }
}
