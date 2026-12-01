package io.tieringkv.storage.pitr;

import io.tieringkv.storage.archive.WalArchiveGapException;

import java.util.List;
import java.util.Objects;

/**
 * 只读 PITR Dry-Run 恢复计划模型（Wave 4 K3-3，ADR-0378）：
 * 供数据面 {@code PITR.PLAN}、离线 {@code PitrRestoreCli --dry-run} 与控制面预演共同复用，零磁盘写入。
 */
public record PitrPlan(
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
        List<WalArchiveGapException.GapDetail> gaps,
        String error) {

    public PitrPlan {
        targetMode = Objects.requireNonNullElse(targetMode, "");
        vectorScope = Objects.requireNonNullElse(vectorScope, PitrRecoveryReport.VECTOR_SCOPE);
        archiveBackend = Objects.requireNonNullElse(archiveBackend, "");
        archiveLocation = Objects.requireNonNullElse(archiveLocation, "");
        gaps = gaps == null ? List.of() : List.copyOf(gaps);
    }

    public static PitrPlan invalid(
            String selectedSnapshotId,
            String snapshotSource,
            String targetMode,
            long targetTimestampMillis,
            String archiveBackend,
            String archiveLocation,
            List<WalArchiveGapException.GapDetail> gaps,
            String error) {
        return new PitrPlan(
                false,
                selectedSnapshotId,
                snapshotSource,
                targetMode,
                targetTimestampMillis,
                0L,
                0L,
                0L,
                0,
                0,
                0L,
                0L,
                PitrRecoveryReport.VECTOR_SCOPE,
                archiveBackend,
                archiveLocation,
                gaps,
                error);
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        sb.append("\"valid\":").append(valid);
        sb.append(",\"selectedSnapshotId\":").append(nullableJsonString(selectedSnapshotId));
        sb.append(",\"snapshotSource\":").append(nullableJsonString(snapshotSource));
        sb.append(",\"targetMode\":").append(quote(targetMode));
        sb.append(",\"targetTimestampMillis\":").append(targetTimestampMillis);
        sb.append(",\"baseCreatedAtEpochMillis\":").append(baseCreatedAtEpochMillis);
        sb.append(",\"baseClearEpoch\":").append(baseClearEpoch);
        sb.append(",\"estimatedClearEpoch\":").append(estimatedClearEpoch);
        sb.append(",\"clearBarriersCrossed\":").append(clearBarriersCrossed);
        sb.append(",\"shardCount\":").append(shardCount);
        sb.append(",\"segmentsToReplay\":").append(segmentsToReplay);
        sb.append(",\"bytesToReplay\":").append(bytesToReplay);
        sb.append(",\"vectorScope\":").append(quote(vectorScope));
        sb.append(",\"archiveBackend\":").append(quote(archiveBackend));
        sb.append(",\"archiveLocation\":").append(quote(archiveLocation));
        sb.append(",\"gaps\":[");
        for (int i = 0; i < gaps.size(); i++) {
            WalArchiveGapException.GapDetail g = gaps.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"shardId\":").append(g.shardId())
                    .append(",\"fromSequence\":").append(g.fromSequence())
                    .append(",\"toSequence\":").append(g.toSequence())
                    .append(",\"reason\":").append(quote(g.reason())).append('}');
        }
        sb.append(']');
        sb.append(",\"error\":").append(nullableJsonString(error));
        sb.append('}');
        return sb.toString();
    }

    static String nullableJsonString(String value) {
        return value == null ? "null" : quote(value);
    }

    static String quote(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
