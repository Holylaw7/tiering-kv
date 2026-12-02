package io.tieringkv.storage.snapshot;

import java.util.List;
import java.util.Objects;

/**
 * 真一致物理快照权威清单模型（ADR-0376）：
 * 记录快照唯一 ID、跨层统一 {@code clearEpoch}、分片 WAL 位点向量、屏障耗时、各层统计及全文件 SHA-256。
 */
public record SnapshotManifest(
        int formatVersion,
        String snapshotId,
        long createdAtEpochMillis,
        long clearEpoch,
        int walShardCount,
        List<WalShardPosition> walPositions,
        long barrierDurationMicros,
        long totalDurationMillis,
        int memTableEntries,
        int coldTableCount,
        int coldPendingEntries,
        List<VectorCollectionEntry> vectorCollections,
        List<FileChecksum> files) {

    public static final int FORMAT_VERSION = 1;
    public static final String MANIFEST_FILE_NAME = "snapshot-manifest.json";
    public static final String LATEST_FILE_NAME = "LATEST";
    public static final String TMP_PREFIX = ".tmp-";
    public static final String SNAPSHOT_PREFIX = "snap-";

    public SnapshotManifest {
        Objects.requireNonNull(snapshotId, "snapshotId");
        walPositions = walPositions == null ? List.of() : List.copyOf(walPositions);
        vectorCollections = vectorCollections == null ? List.of() : List.copyOf(vectorCollections);
        files = files == null ? List.of() : List.copyOf(files);
    }

    public record WalShardPosition(int shardId, long sequence, long offset) {
    }

    public record VectorCollectionEntry(String name, int entries, int dim, String file) {
        public VectorCollectionEntry {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(file, "file");
        }
    }

    public record FileChecksum(String path, long sizeBytes, String sha256) {
        public FileChecksum {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(sha256, "sha256");
        }
    }
}
