package io.tieringkv.storage.pitr;

import io.tieringkv.storage.archive.ArchiveStore;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

/**
 * PITR 隔离恢复请求参数（ADR-0377）。
 */
public record PitrRecoveryRequest(
        Path baseSnapshotDir,
        ArchiveStore archiveStore,
        Path targetDataDir,
        PitrTarget target,
        Set<Path> forbiddenOverlapPaths) {

    public PitrRecoveryRequest {
        Objects.requireNonNull(baseSnapshotDir, "baseSnapshotDir");
        Objects.requireNonNull(archiveStore, "archiveStore");
        Objects.requireNonNull(targetDataDir, "targetDataDir");
        Objects.requireNonNull(target, "target");
        forbiddenOverlapPaths = forbiddenOverlapPaths == null ? Set.of() : Set.copyOf(forbiddenOverlapPaths);
    }

    public PitrRecoveryRequest(
            Path baseSnapshotDir,
            ArchiveStore archiveStore,
            Path targetDataDir,
            PitrTarget target) {
        this(baseSnapshotDir, archiveStore, targetDataDir, target, Set.of());
    }
}
