package io.tieringkv.storage.pitr;

import io.tieringkv.storage.archive.ArchiveStore;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

/**
 * PITR 隔离恢复请求参数（ADR-0377 / ADR-0378）：
 * 支持本地基线快照目录（{@code baseSnapshotDir}）或直接从 {@link ArchiveStore} 拉取异地基线快照（{@code archivedSnapshotId}，
 * 支持 {@code "LATEST"} 自动选取不晚于目标时刻的最近已提交远端基线）。
 */
public record PitrRecoveryRequest(
        Path baseSnapshotDir,
        String archivedSnapshotId,
        ArchiveStore archiveStore,
        Path targetDataDir,
        PitrTarget target,
        Set<Path> forbiddenOverlapPaths) {

    public static final String LATEST_SNAPSHOT_SELECTOR = "LATEST";

    public PitrRecoveryRequest {
        if (baseSnapshotDir == null && (archivedSnapshotId == null || archivedSnapshotId.isBlank())) {
            throw new IllegalArgumentException("either baseSnapshotDir or archivedSnapshotId must be provided");
        }
        if (baseSnapshotDir != null && archivedSnapshotId != null && !archivedSnapshotId.isBlank()) {
            throw new IllegalArgumentException("baseSnapshotDir and archivedSnapshotId are mutually exclusive");
        }
        Objects.requireNonNull(archiveStore, "archiveStore");
        Objects.requireNonNull(targetDataDir, "targetDataDir");
        Objects.requireNonNull(target, "target");
        forbiddenOverlapPaths = forbiddenOverlapPaths == null ? Set.of() : Set.copyOf(forbiddenOverlapPaths);
    }

    public PitrRecoveryRequest(
            Path baseSnapshotDir,
            ArchiveStore archiveStore,
            Path targetDataDir,
            PitrTarget target,
            Set<Path> forbiddenOverlapPaths) {
        this(Objects.requireNonNull(baseSnapshotDir, "baseSnapshotDir"),
                null, archiveStore, targetDataDir, target, forbiddenOverlapPaths);
    }

    public PitrRecoveryRequest(
            Path baseSnapshotDir,
            ArchiveStore archiveStore,
            Path targetDataDir,
            PitrTarget target) {
        this(baseSnapshotDir, archiveStore, targetDataDir, target, Set.of());
    }

    /** 构造从 {@link ArchiveStore} 拉取异地基线快照的纯异地 PITR 恢复请求。 */
    public static PitrRecoveryRequest fromArchivedSnapshot(
            ArchiveStore archiveStore,
            String archivedSnapshotId,
            Path targetDataDir,
            PitrTarget target,
            Set<Path> forbiddenOverlapPaths) {
        if (archivedSnapshotId == null || archivedSnapshotId.isBlank()) {
            throw new IllegalArgumentException("archivedSnapshotId must not be blank");
        }
        return new PitrRecoveryRequest(
                null, archivedSnapshotId.trim(), archiveStore, targetDataDir, target, forbiddenOverlapPaths);
    }

    public static PitrRecoveryRequest fromArchivedSnapshot(
            ArchiveStore archiveStore,
            String archivedSnapshotId,
            Path targetDataDir,
            PitrTarget target) {
        return fromArchivedSnapshot(archiveStore, archivedSnapshotId, targetDataDir, target, Set.of());
    }
}
