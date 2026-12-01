package io.tieringkv.command;

import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.snapshot.SnapshotVerifier;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@code SNAPSHOT.VERIFY [snapshotId]}（Wave 4 K3-3，ADR-0378）：
 * {@code @admin} 严格只读物理快照验真命令——校验本地快照全文件 SHA-256、checkpoint.bin、冷层 MANIFEST、
 * 向量 .tvif CRC32C 及远端归档状态，零写入副作用。
 */
public final class SnapshotVerifyCommand implements Command {

    private final PhysicalSnapshotCoordinator coordinator;
    private final ArchiveStore archiveStore;

    public SnapshotVerifyCommand(PhysicalSnapshotCoordinator coordinator, ArchiveStore archiveStore) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.archiveStore = archiveStore;
    }

    @Override
    public String name() {
        return "snapshot.verify";
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        if (args.size() > 1) {
            return RespError.wrongArity(name());
        }
        ConsistentSnapshotManager manager = coordinator.snapshotManager();
        if (manager == null) {
            return bulk(renderFailure(null, List.of("consistent snapshot manager unavailable")));
        }

        Path targetDir;
        String requestedId = null;
        if (args.isEmpty()) {
            Optional<Path> latest = manager.latestSnapshotDir();
            if (latest.isEmpty()) {
                return bulk(renderFailure(null, List.of("no committed local snapshot found")));
            }
            targetDir = latest.get();
            Path fn = targetDir.getFileName();
            requestedId = fn == null ? null : fn.toString();
        } else {
            requestedId = new String(args.get(0), StandardCharsets.UTF_8).trim();
            if (requestedId.isEmpty() || requestedId.contains("/") || requestedId.contains("\\")
                    || requestedId.contains("..")) {
                return new RespError("ERR invalid snapshotId");
            }
            Path root = manager.snapshotRootDir();
            targetDir = root.resolve(requestedId).normalize();
            if (!targetDir.startsWith(root) || !Files.isDirectory(targetDir)) {
                return bulk(renderFailure(
                        requestedId, List.of("local snapshot not found: " + requestedId)));
            }
        }

        SnapshotVerifier.VerificationResult res = SnapshotVerifier.verify(targetDir);
        SnapshotManifest manifest = res.manifest();
        String snapId = manifest != null ? manifest.snapshotId() : requestedId;
        boolean archivedInStore = false;
        if (archiveStore != null && snapId != null && !snapId.isBlank()) {
            try {
                archivedInStore = SnapshotArchiver.isSnapshotArchived(archiveStore, snapId);
            } catch (Exception ignored) {
                archivedInStore = false;
            }
        }
        return bulk(renderResult(res, snapId, archivedInStore));
    }

    private static RespBulkString bulk(String utf8) {
        return new RespBulkString(utf8.getBytes(StandardCharsets.UTF_8));
    }

    private static String renderFailure(String snapshotId, List<String> errors) {
        return renderResult(new SnapshotVerifier.VerificationResult(false, null, errors), snapshotId, false);
    }

    private static String renderResult(
            SnapshotVerifier.VerificationResult res, String snapId, boolean archivedInStore) {
        SnapshotManifest m = res.manifest();
        StringBuilder sb = new StringBuilder(384);
        sb.append('{');
        sb.append("\"valid\":").append(res.valid());
        sb.append(",\"snapshotId\":").append(snapId == null ? "null" : quote(snapId));
        sb.append(",\"createdAtEpochMillis\":").append(m == null ? 0L : m.createdAtEpochMillis());
        sb.append(",\"clearEpoch\":").append(m == null ? 0L : m.clearEpoch());
        sb.append(",\"walShardCount\":").append(m == null ? 0 : m.walShardCount());
        sb.append(",\"memTableEntries\":").append(m == null ? 0 : m.memTableEntries());
        sb.append(",\"coldTableCount\":").append(m == null ? 0 : m.coldTableCount());
        sb.append(",\"fileCount\":").append(m == null ? 0 : m.files().size());
        sb.append(",\"archivedInStore\":").append(archivedInStore);
        sb.append(",\"errors\":[");
        for (int i = 0; i < res.errors().size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(quote(res.errors().get(i)));
        }
        sb.append("]}");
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
