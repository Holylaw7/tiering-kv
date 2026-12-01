package io.tieringkv.storage.archive;

import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.snapshot.SnapshotManifestCodec;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * 真一致物理快照异地归档器（Wave 4 K3-3，ADR-0378）：
 * <ul>
 *   <li>严格沿用提交哨兵顺序：先经 {@link ArchiveStore#putFile} 流式上传快照内全部数据文件，
 *       <strong>最后上传 {@code snapshot-manifest.json}</strong>，杜绝半残远端快照被 PITR 规划器选中；</li>
 *   <li>支持从 {@link ArchiveStore} 枚举已提交快照、只读验真与完整下载至隔离目录，实现宿主机全毁场景下的纯异地 PITR；</li>
 *   <li>内置失败隔离统计与补传能力：远端对象存储抖动绝不影响本地已提交快照，且支持后续补传追平。</li>
 * </ul>
 */
public final class SnapshotArchiver {

    private static final Logger log = LoggerFactory.getLogger(SnapshotArchiver.class);
    public static final String SNAPSHOTS_PREFIX = "snapshots/";
    private static final int COPY_BUFFER_BYTES = 64 * 1024;

    public record ArchiveSnapshotResult(
            String snapshotId,
            boolean uploaded,
            int filesUploaded,
            long bytesUploaded) {
    }

    public record StatusSnapshot(
            boolean enabled,
            long totalArchivedSnapshots,
            long failedAttempts,
            String lastArchivedSnapshotId,
            long lastArchivedEpochSeconds,
            String lastError) {
    }

    private final ArchiveStore store;
    private final Object mutex = new Object();
    private final AtomicLong totalArchivedSnapshots = new AtomicLong();
    private final AtomicLong failedAttempts = new AtomicLong();
    private final AtomicLong lastArchivedEpochSeconds = new AtomicLong();
    private volatile String lastArchivedSnapshotId;
    private volatile String lastError;

    public SnapshotArchiver(ArchiveStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public ArchiveStore store() {
        return store;
    }

    public static String snapshotPrefix(String snapshotId) throws IOException {
        validateSnapshotId(snapshotId);
        return SNAPSHOTS_PREFIX + snapshotId + "/";
    }

    public static String manifestObjectKey(String snapshotId) throws IOException {
        return snapshotPrefix(snapshotId) + SnapshotManifest.MANIFEST_FILE_NAME;
    }

    public static String fileObjectKey(String snapshotId, String relativePath) throws IOException {
        validateRelativePath(relativePath);
        return snapshotPrefix(snapshotId) + relativePath;
    }

    /**
     * 将本地已提交快照目录流式归档至 {@link ArchiveStore}（严格最后上传 {@code snapshot-manifest.json}）。
     */
    public ArchiveSnapshotResult archiveSnapshot(Path localSnapshotDir) throws IOException {
        Objects.requireNonNull(localSnapshotDir, "localSnapshotDir");
        synchronized (mutex) {
            Path root = localSnapshotDir.toAbsolutePath().normalize();
            Path manifestFile = root.resolve(SnapshotManifest.MANIFEST_FILE_NAME);
            if (!Files.isRegularFile(manifestFile)) {
                throw new NoSuchFileException("missing local snapshot manifest: " + manifestFile);
            }
            SnapshotManifest manifest = SnapshotManifestCodec.read(manifestFile);
            String snapshotId = manifest.snapshotId();
            validateSnapshotId(snapshotId);

            try {
                String manifestKey = manifestObjectKey(snapshotId);
                if (store.exists(manifestKey)) {
                    if (lastArchivedSnapshotId == null) {
                        lastArchivedSnapshotId = snapshotId;
                    }
                    lastError = null;
                    return new ArchiveSnapshotResult(snapshotId, false, 0, 0L);
                }

                // 1. 先流式上传所有数据文件（checkpoint.bin / META / cold/* / vector/*），绝不加载进 byte[]
                int filesUploaded = 0;
                long bytesUploaded = 0L;
                for (SnapshotManifest.FileChecksum entry : manifest.files()) {
                    validateRelativePath(entry.path());
                    Path localFile = root.resolve(entry.path()).normalize();
                    if (!localFile.startsWith(root) || !Files.isRegularFile(localFile)) {
                        throw new NoSuchFileException("missing local snapshot file: " + entry.path());
                    }
                    String objKey = fileObjectKey(snapshotId, entry.path());
                    store.putFile(objKey, localFile, entry.sha256());
                    filesUploaded++;
                    bytesUploaded += entry.sizeBytes();
                }

                // 2. 最后上传 snapshot-manifest.json 作为提交哨兵
                String manifestSha = SnapshotVerifier.sha256Hex(manifestFile);
                store.putFile(manifestKey, manifestFile, manifestSha);
                filesUploaded++;
                bytesUploaded += Files.size(manifestFile);

                totalArchivedSnapshots.incrementAndGet();
                lastArchivedSnapshotId = snapshotId;
                lastArchivedEpochSeconds.set(System.currentTimeMillis() / 1000L);
                lastError = null;
                return new ArchiveSnapshotResult(snapshotId, true, filesUploaded, bytesUploaded);
            } catch (IOException | RuntimeException ex) {
                failedAttempts.incrementAndGet();
                lastError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                throw ex;
            }
        }
    }

    /**
     * 补传本地快照根目录下尚未入归档的已提交快照（用于 S3 短暂抖动后的自动/手动追平）。
     */
    public int archivePendingLocalSnapshots(Path localSnapshotRootDir) {
        if (localSnapshotRootDir == null || !Files.isDirectory(localSnapshotRootDir)) {
            return 0;
        }
        List<Path> candidates = new ArrayList<>();
        try (Stream<Path> entries = Files.list(localSnapshotRootDir)) {
            entries.filter(Files::isDirectory).forEach(dir -> {
                Path fn = dir.getFileName();
                if (fn != null
                        && fn.toString().startsWith(SnapshotManifest.SNAPSHOT_PREFIX)
                        && Files.isRegularFile(dir.resolve(SnapshotManifest.MANIFEST_FILE_NAME))) {
                    candidates.add(dir);
                }
            });
        } catch (IOException ex) {
            log.warn("Failed scanning local snapshots for pending archive upload: {}", ex.getMessage());
            return 0;
        }
        candidates.sort(Comparator.comparing(p -> {
            Path fn = p.getFileName();
            return fn == null ? "" : fn.toString();
        }));
        int uploaded = 0;
        for (Path dir : candidates) {
            try {
                ArchiveSnapshotResult res = archiveSnapshot(dir);
                if (res.uploaded()) {
                    uploaded++;
                }
            } catch (Exception ex) {
                log.warn("Pending snapshot archive retry failed for {}: {}", dir.getFileName(), ex.getMessage());
                break;
            }
        }
        return uploaded;
    }

    public StatusSnapshot status() {
        return new StatusSnapshot(
                true,
                totalArchivedSnapshots.get(),
                failedAttempts.get(),
                lastArchivedSnapshotId,
                lastArchivedEpochSeconds.get(),
                lastError);
    }

    /** 判断指定快照是否已在归档中完整提交（以提交哨兵 {@code snapshot-manifest.json} 为准）。 */
    public static boolean isSnapshotArchived(ArchiveStore store, String snapshotId) throws IOException {
        Objects.requireNonNull(store, "store");
        return store.exists(manifestObjectKey(snapshotId));
    }

    /**
     * 按时间/ID 升序列举 {@link ArchiveStore} 中所有已完整提交的基线快照清单；
     * 任何缺少 {@code snapshot-manifest.json} 的半残上传目录将被彻底忽略。
     */
    public static List<SnapshotManifest> listArchivedSnapshots(ArchiveStore store) throws IOException {
        Objects.requireNonNull(store, "store");
        List<String> keys = store.listKeys(SNAPSHOTS_PREFIX);
        List<SnapshotManifest> manifests = new ArrayList<>();
        String sentinelSuffix = "/" + SnapshotManifest.MANIFEST_FILE_NAME;
        for (String key : keys) {
            if (!key.startsWith(SNAPSHOTS_PREFIX) || !key.endsWith(sentinelSuffix)) {
                continue;
            }
            String snapshotId = key.substring(SNAPSHOTS_PREFIX.length(), key.length() - sentinelSuffix.length());
            if (snapshotId.isEmpty() || snapshotId.contains("/")) {
                continue;
            }
            SnapshotManifest manifest = readManifestFromStore(store, snapshotId);
            manifests.add(manifest);
        }
        manifests.sort(Comparator.comparingLong(SnapshotManifest::createdAtEpochMillis)
                .thenComparing(SnapshotManifest::snapshotId));
        return List.copyOf(manifests);
    }

    /** 从归档中读取并解析单个已提交快照的 {@link SnapshotManifest}。 */
    public static SnapshotManifest readManifestFromStore(ArchiveStore store, String snapshotId) throws IOException {
        String key = manifestObjectKey(snapshotId);
        byte[] raw;
        try (InputStream in = store.openObject(key)) {
            raw = in.readAllBytes();
        }
        return SnapshotManifestCodec.decode(new String(raw, StandardCharsets.UTF_8));
    }

    /**
     * 零磁盘写入的只读远端快照元数据校验（供 {@code PITR.PLAN} Dry-Run 使用）：
     * 确认清单合法且清单引用的每个数据文件均存在于 {@link ArchiveStore}。
     */
    public static SnapshotVerifier.VerificationResult verifyArchivedSnapshotMetadata(
            ArchiveStore store, String snapshotId) throws IOException {
        List<String> errors = new ArrayList<>();
        SnapshotManifest manifest;
        try {
            manifest = readManifestFromStore(store, snapshotId);
        } catch (IOException ex) {
            return new SnapshotVerifier.VerificationResult(
                    false, null, List.of("archived snapshot manifest unreadable: " + ex.getMessage()));
        }
        if (manifest.formatVersion() != SnapshotManifest.FORMAT_VERSION) {
            errors.add("unsupported formatVersion: " + manifest.formatVersion());
        }
        if (manifest.walShardCount() != manifest.walPositions().size()) {
            errors.add("walShardCount mismatch in archived manifest");
        }
        for (SnapshotManifest.FileChecksum entry : manifest.files()) {
            String objKey = fileObjectKey(snapshotId, entry.path());
            if (!store.exists(objKey)) {
                errors.add("missing archived snapshot file: " + entry.path());
            }
        }
        return new SnapshotVerifier.VerificationResult(errors.isEmpty(), manifest, errors);
    }

    /**
     * 将远端已提交基线快照完整下载至指定隔离目录，并逐文件校验字节长度、SHA-256 及 {@link SnapshotVerifier}。
     */
    public static SnapshotManifest downloadArchivedSnapshot(
            ArchiveStore store, String snapshotId, Path destinationDir) throws IOException {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(destinationDir, "destinationDir");
        validateSnapshotId(snapshotId);

        Path root = destinationDir.toAbsolutePath().normalize();
        Files.createDirectories(root);

        String manifestKey = manifestObjectKey(snapshotId);
        byte[] manifestBytes;
        try (InputStream in = store.openObject(manifestKey)) {
            manifestBytes = in.readAllBytes();
        }
        SnapshotManifest manifest = SnapshotManifestCodec.decode(new String(manifestBytes, StandardCharsets.UTF_8));
        Files.write(root.resolve(SnapshotManifest.MANIFEST_FILE_NAME), manifestBytes);

        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        for (SnapshotManifest.FileChecksum entry : manifest.files()) {
            validateRelativePath(entry.path());
            Path localFile = root.resolve(entry.path()).normalize();
            if (!localFile.startsWith(root) || localFile.equals(root)) {
                throw new IOException("archived snapshot path escapes destination: " + entry.path());
            }
            Path parent = localFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String objKey = fileObjectKey(snapshotId, entry.path());
            MessageDigest digest = sha256();
            long bytesRead = 0L;
            try (InputStream in = store.openObject(objKey);
                 FileChannel out = FileChannel.open(localFile,
                         StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, n);
                    bytesRead += n;
                    ByteBuffer bb = ByteBuffer.wrap(buffer, 0, n);
                    while (bb.hasRemaining()) {
                        out.write(bb);
                    }
                }
            }
            if (bytesRead != entry.sizeBytes()) {
                throw new IOException("ARCHIVED_SNAPSHOT_SIZE_MISMATCH: " + entry.path()
                        + " expected=" + entry.sizeBytes() + " actual=" + bytesRead);
            }
            String actualSha = HexFormat.of().formatHex(digest.digest());
            if (!actualSha.equalsIgnoreCase(entry.sha256())) {
                throw new IOException("ARCHIVED_SNAPSHOT_CHECKSUM_MISMATCH: " + entry.path()
                        + " expected=" + entry.sha256() + " actual=" + actualSha);
            }
        }

        SnapshotVerifier.VerificationResult verification = SnapshotVerifier.verify(root);
        if (!verification.valid()) {
            throw new IOException("ARCHIVED_SNAPSHOT_INVALID: " + String.join("; ", verification.errors()));
        }
        return manifest;
    }

    private static void validateSnapshotId(String snapshotId) throws IOException {
        if (snapshotId == null || snapshotId.isBlank()
                || snapshotId.contains("/") || snapshotId.contains("\\") || snapshotId.contains("..")) {
            throw new IOException("unsafe snapshotId: " + snapshotId);
        }
    }

    private static void validateRelativePath(String rel) throws IOException {
        if (rel == null || rel.isBlank() || rel.startsWith("/") || rel.endsWith("/")
                || rel.contains("\\") || rel.contains("..") || rel.contains("//")) {
            throw new IOException("unsafe snapshot file relative path: " + rel);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
    }
}
