package io.tieringkv.storage.pitr;

import io.tieringkv.storage.snapshot.SnapshotManifest;

import java.util.List;
import java.util.Objects;

/**
 * PITR 恢复审计摘要（ADR-0377）：记录基线快照、目标位点、跨越屏障、回放计数与向量边界声明。
 */
public record PitrRecoveryReport(
        int formatVersion,
        String baseSnapshotId,
        String targetMode,
        long targetTimestampMillis,
        long baseClearEpoch,
        long effectiveClearEpoch,
        int clearBarriersCrossed,
        int shardCount,
        long segmentsValidated,
        long segmentsReplayed,
        long recordsScanned,
        long recordsApplied,
        long recoveredHotKeys,
        int recoveredColdTables,
        String vectorScope,
        List<SnapshotManifest.VectorCollectionEntry> vectorCollections,
        long durationMillis) {

    public static final int FORMAT_VERSION = 1;
    public static final String REPORT_FILE_NAME = "pitr-recovery-report.json";
    public static final String VECTOR_SCOPE = "PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS";

    public PitrRecoveryReport {
        Objects.requireNonNull(baseSnapshotId, "baseSnapshotId");
        Objects.requireNonNull(targetMode, "targetMode");
        Objects.requireNonNull(vectorScope, "vectorScope");
        vectorCollections = vectorCollections == null ? List.of() : List.copyOf(vectorCollections);
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\n");
        sb.append("  \"formatVersion\": ").append(formatVersion).append(",\n");
        sb.append("  \"baseSnapshotId\": ").append(quote(baseSnapshotId)).append(",\n");
        sb.append("  \"targetMode\": ").append(quote(targetMode)).append(",\n");
        sb.append("  \"targetTimestampMillis\": ").append(targetTimestampMillis).append(",\n");
        sb.append("  \"baseClearEpoch\": ").append(baseClearEpoch).append(",\n");
        sb.append("  \"effectiveClearEpoch\": ").append(effectiveClearEpoch).append(",\n");
        sb.append("  \"clearBarriersCrossed\": ").append(clearBarriersCrossed).append(",\n");
        sb.append("  \"shardCount\": ").append(shardCount).append(",\n");
        sb.append("  \"segmentsValidated\": ").append(segmentsValidated).append(",\n");
        sb.append("  \"segmentsReplayed\": ").append(segmentsReplayed).append(",\n");
        sb.append("  \"recordsScanned\": ").append(recordsScanned).append(",\n");
        sb.append("  \"recordsApplied\": ").append(recordsApplied).append(",\n");
        sb.append("  \"recoveredHotKeys\": ").append(recoveredHotKeys).append(",\n");
        sb.append("  \"recoveredColdTables\": ").append(recoveredColdTables).append(",\n");
        sb.append("  \"vectorScope\": ").append(quote(vectorScope)).append(",\n");
        sb.append("  \"vectorCollections\": [");
        for (int i = 0; i < vectorCollections.size(); i++) {
            SnapshotManifest.VectorCollectionEntry v = vectorCollections.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\n    {\"name\": ").append(quote(v.name()))
                    .append(", \"entries\": ").append(v.entries())
                    .append(", \"dim\": ").append(v.dim())
                    .append(", \"file\": ").append(quote(v.file())).append('}');
        }
        if (!vectorCollections.isEmpty()) {
            sb.append("\n  ");
        }
        sb.append("],\n");
        sb.append("  \"durationMillis\": ").append(durationMillis).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
