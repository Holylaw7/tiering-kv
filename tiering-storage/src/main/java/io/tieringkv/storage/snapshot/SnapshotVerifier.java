package io.tieringkv.storage.snapshot;

import io.tieringkv.storage.cold.Manifest;
import io.tieringkv.storage.cold.SSTableMeta;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.vector.indexfile.VectorIndexFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * 真一致物理快照完整性校验器（ADR-0376）：
 * 校验清单结构、全文件大小与 SHA-256、checkpoint.bin CRC/结构、冷层 MANIFEST 与 SSTable 覆盖、以及向量 .tvif CRC32C。
 */
public final class SnapshotVerifier {

    private static final int STREAM_BUFFER_BYTES = 64 * 1024;

    private SnapshotVerifier() {
    }

    public record VerificationResult(boolean valid, SnapshotManifest manifest, List<String> errors) {
        public VerificationResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    public static VerificationResult verify(Path snapshotDir) {
        List<String> errors = new ArrayList<>();
        if (snapshotDir == null || !Files.isDirectory(snapshotDir)) {
            return new VerificationResult(false, null, List.of("snapshot directory does not exist: " + snapshotDir));
        }
        Path manifestFile = snapshotDir.resolve(SnapshotManifest.MANIFEST_FILE_NAME);
        if (!Files.isRegularFile(manifestFile)) {
            return new VerificationResult(false, null, List.of("missing " + SnapshotManifest.MANIFEST_FILE_NAME));
        }
        SnapshotManifest manifest;
        try {
            manifest = SnapshotManifestCodec.read(manifestFile);
        } catch (IOException ex) {
            return new VerificationResult(false, null, List.of("invalid manifest: " + ex.getMessage()));
        }

        if (manifest.formatVersion() != SnapshotManifest.FORMAT_VERSION) {
            errors.add("unsupported formatVersion: " + manifest.formatVersion());
        }
        if (manifest.walShardCount() != manifest.walPositions().size()) {
            errors.add("walShardCount (" + manifest.walShardCount()
                    + ") != walPositions.size (" + manifest.walPositions().size() + ")");
        }

        Path normalizedRoot = snapshotDir.toAbsolutePath().normalize();
        Set<String> listedPaths = new HashSet<>();
        for (SnapshotManifest.FileChecksum entry : manifest.files()) {
            String rel = entry.path();
            if (rel.isBlank() || rel.startsWith("/") || rel.contains("..") || rel.contains("\\")) {
                errors.add("unsafe relative path in manifest: " + rel);
                continue;
            }
            Path resolved = normalizedRoot.resolve(rel).normalize();
            if (!resolved.startsWith(normalizedRoot)) {
                errors.add("path escapes snapshot root: " + rel);
                continue;
            }
            if (!Files.isRegularFile(resolved)) {
                errors.add("missing snapshot file: " + rel);
                continue;
            }
            listedPaths.add(rel);
            try {
                long actualSize = Files.size(resolved);
                if (actualSize != entry.sizeBytes()) {
                    errors.add("size mismatch for " + rel + ": expected "
                            + entry.sizeBytes() + " got " + actualSize);
                    continue;
                }
                String actualSha = sha256Hex(resolved);
                if (!actualSha.equalsIgnoreCase(entry.sha256())) {
                    errors.add("sha256 mismatch for " + rel + ": expected "
                            + entry.sha256() + " got " + actualSha);
                }
            } catch (IOException ex) {
                errors.add("failed reading " + rel + ": " + ex.getMessage());
            }
        }

        if (manifest.memTableEntries() > 0 && !listedPaths.contains("checkpoint.bin")) {
            errors.add("missing required checkpoint.bin for memTableEntries=" + manifest.memTableEntries());
        }
        if (listedPaths.contains("checkpoint.bin")) {
            CheckpointManager.Checkpoint cp = CheckpointManager.read(snapshotDir);
            if (cp == null) {
                errors.add("checkpoint.bin failed checksum or decode validation");
            } else if (cp.entries().size() != manifest.memTableEntries()) {
                errors.add("checkpoint.bin entry count (" + cp.entries().size()
                        + ") != manifest memTableEntries (" + manifest.memTableEntries() + ")");
            }
        }

        // v6.5.1 P0-06：Manifest 实际文件名为 cold/manifest.bin（非 cold/MANIFEST）
        if (manifest.coldTableCount() > 0 && !listedPaths.contains("cold/manifest.bin")) {
            errors.add("missing required cold/manifest.bin for coldTableCount=" + manifest.coldTableCount());
        }
        if (listedPaths.contains("cold/manifest.bin")) {
            try {
                Path coldDir = snapshotDir.resolve("cold");
                Manifest.ManifestState coldState = Manifest.readState(coldDir);
                if (coldState.clearEpoch() != manifest.clearEpoch()) {
                    errors.add("cold/manifest.bin clearEpoch (" + coldState.clearEpoch()
                            + ") != manifest clearEpoch (" + manifest.clearEpoch() + ")");
                }
                if (coldState.tables().size() != manifest.coldTableCount()) {
                    errors.add("cold/manifest.bin table count (" + coldState.tables().size()
                            + ") != manifest coldTableCount (" + manifest.coldTableCount() + ")");
                }
                for (SSTableMeta meta : coldState.tables()) {
                    String expectedPath = "cold/" + meta.fileName();
                    if (!listedPaths.contains(expectedPath)) {
                        errors.add("cold/manifest.bin references unlisted SSTable: " + expectedPath);
                    }
                }
            } catch (IOException ex) {
                errors.add("cold/manifest.bin decode failed: " + ex.getMessage());
            }
        }

        for (SnapshotManifest.VectorCollectionEntry vec : manifest.vectorCollections()) {
            if (!listedPaths.contains(vec.file())) {
                errors.add("vector collection references unlisted file: " + vec.file());
                continue;
            }
            try {
                VectorIndexFile.IndexData data = VectorIndexFile.read(snapshotDir.resolve(vec.file()));
                if (data.embeddings().size() != vec.entries()) {
                    errors.add("vector file " + vec.file() + " entry count (" + data.embeddings().size()
                            + ") != manifest entries (" + vec.entries() + ")");
                }
            } catch (IOException ex) {
                errors.add("vector file " + vec.file() + " decode failed: " + ex.getMessage());
            }
        }

        return new VerificationResult(errors.isEmpty(), manifest, errors);
    }

    public static String sha256Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
