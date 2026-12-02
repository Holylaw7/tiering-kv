package io.tieringkv.storage.pitr;

import java.util.List;
import java.util.Objects;

/**
 * PITR 可恢复时间窗口与可用基线快照清单（Wave 4 K3-3，ADR-0378）。
 */
public record PitrWindow(
        boolean supported,
        boolean archiveEnabled,
        String archiveBackend,
        String archiveLocation,
        long earliestTimestampMillis,
        long latestTimestampMillis,
        String vectorScope,
        List<SnapshotSummary> snapshots) {

    public record SnapshotSummary(
            String snapshotId,
            long createdAtEpochMillis,
            long clearEpoch,
            int walShardCount,
            int memTableEntries,
            int coldTableCount,
            boolean localAvailable,
            boolean archivedInStore) {
    }

    public PitrWindow {
        archiveBackend = Objects.requireNonNullElse(archiveBackend, "");
        archiveLocation = Objects.requireNonNullElse(archiveLocation, "");
        vectorScope = Objects.requireNonNullElse(vectorScope, PitrRecoveryReport.VECTOR_SCOPE);
        snapshots = snapshots == null ? List.of() : List.copyOf(snapshots);
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        sb.append("\"supported\":").append(supported);
        sb.append(",\"archiveEnabled\":").append(archiveEnabled);
        sb.append(",\"archiveBackend\":").append(PitrPlan.quote(archiveBackend));
        sb.append(",\"archiveLocation\":").append(PitrPlan.quote(archiveLocation));
        sb.append(",\"earliestTimestampMillis\":").append(earliestTimestampMillis);
        sb.append(",\"latestTimestampMillis\":").append(latestTimestampMillis);
        sb.append(",\"vectorScope\":").append(PitrPlan.quote(vectorScope));
        sb.append(",\"snapshots\":[");
        for (int i = 0; i < snapshots.size(); i++) {
            SnapshotSummary s = snapshots.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"snapshotId\":").append(PitrPlan.quote(s.snapshotId()))
                    .append(",\"createdAtEpochMillis\":").append(s.createdAtEpochMillis())
                    .append(",\"clearEpoch\":").append(s.clearEpoch())
                    .append(",\"walShardCount\":").append(s.walShardCount())
                    .append(",\"memTableEntries\":").append(s.memTableEntries())
                    .append(",\"coldTableCount\":").append(s.coldTableCount())
                    .append(",\"localAvailable\":").append(s.localAvailable())
                    .append(",\"archivedInStore\":").append(s.archivedInStore())
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }
}
