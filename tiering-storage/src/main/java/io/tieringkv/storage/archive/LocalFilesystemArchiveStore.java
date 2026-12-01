package io.tieringkv.storage.archive;

import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.wal.CheckpointManager;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 本地磁盘不可变归档存储后端（ADR-0377）：
 * 通过单对象 {@code .tmp -> force(true) -> ATOMIC_MOVE -> fsyncDirectory} 严格模拟 S3 对象原子可见性，
 * 严禁原地追加或暴露目录重命名语义。
 */
public final class LocalFilesystemArchiveStore implements ArchiveStore {

    private static final int BUFFER_BYTES = 64 * 1024;
    private static final String TMP_SUFFIX = ".tmp";

    private final Path rootDir;

    public LocalFilesystemArchiveStore(Path rootDir) throws IOException {
        this.rootDir = Objects.requireNonNull(rootDir, "rootDir").toAbsolutePath().normalize();
        Files.createDirectories(this.rootDir);
    }

    public Path rootDir() {
        return rootDir;
    }

    @Override
    public void putObject(String key, InputStream content, long contentLength, String expectedSha256)
            throws IOException {
        Objects.requireNonNull(content, "content");
        if (contentLength < 0L) {
            throw new IllegalArgumentException("contentLength must be non-negative: " + contentLength);
        }
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            throw new IllegalArgumentException("expectedSha256 required");
        }
        Path target = resolveValidatedPath(key);
        if (Files.isRegularFile(target)) {
            String existingSha = SnapshotVerifier.sha256Hex(target);
            if (existingSha.equalsIgnoreCase(expectedSha256)) {
                return;
            }
            throw new ArchiveConflictException("archive object already exists with conflicting sha256 for key="
                    + key + " (existing=" + existingSha + ", expected=" + expectedSha256 + ")");
        }

        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path fileName = target.getFileName();
        Path tmp = target.resolveSibling((fileName == null ? "obj" : fileName.toString())
                + "." + UUID.randomUUID() + TMP_SUFFIX);

        MessageDigest digest = sha256();
        byte[] buffer = new byte[BUFFER_BYTES];
        long totalRead = 0L;
        boolean moved = false;
        try {
            try (FileChannel out = FileChannel.open(tmp,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                int n;
                while ((n = content.read(buffer)) != -1) {
                    digest.update(buffer, 0, n);
                    totalRead += n;
                    ByteBuffer bb = ByteBuffer.wrap(buffer, 0, n);
                    while (bb.hasRemaining()) {
                        out.write(bb);
                    }
                }
                out.force(true);
            }
            if (totalRead != contentLength) {
                throw new IOException("archive putObject length mismatch for key=" + key
                        + ": expected " + contentLength + " bytes, read " + totalRead);
            }
            String actualSha = HexFormat.of().formatHex(digest.digest());
            if (!actualSha.equalsIgnoreCase(expectedSha256)) {
                throw new IOException("archive putObject sha256 mismatch for key=" + key
                        + ": expected " + expectedSha256 + ", actual " + actualSha);
            }
            if (Files.isRegularFile(target)) {
                String existingSha = SnapshotVerifier.sha256Hex(target);
                if (existingSha.equalsIgnoreCase(expectedSha256)) {
                    return;
                }
                throw new ArchiveConflictException("concurrent archive object conflict for key=" + key);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            if (parent != null) {
                CheckpointManager.fsyncDirectory(parent);
            }
        } finally {
            if (!moved) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    @Override
    public InputStream openObject(String key) throws IOException {
        Path target = resolveValidatedPath(key);
        if (!Files.isRegularFile(target)) {
            throw new NoSuchFileException("archive object not found: " + key);
        }
        return Files.newInputStream(target);
    }

    @Override
    public boolean exists(String key) throws IOException {
        Path target = resolveValidatedPath(key);
        return Files.isRegularFile(target);
    }

    @Override
    public List<String> listKeys(String prefix) throws IOException {
        String normalizedPrefix = normalizePrefix(prefix);
        if (!Files.isDirectory(rootDir)) {
            return List.of();
        }
        List<String> keys = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(rootDir)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String rel = rootDir.relativize(file).toString().replace('\\', '/');
                if (rel.endsWith(TMP_SUFFIX)) {
                    return;
                }
                if (rel.startsWith(normalizedPrefix)) {
                    keys.add(rel);
                }
            });
        }
        keys.sort(Comparator.naturalOrder());
        return List.copyOf(keys);
    }

    @Override
    public void deleteObject(String key) throws IOException {
        Path target = resolveValidatedPath(key);
        Files.deleteIfExists(target);
    }

    @Override
    public String backendType() {
        return "local";
    }

    @Override
    public String locationDescription() {
        return rootDir.toString();
    }

    private Path resolveValidatedPath(String key) throws IOException {
        if (key == null || key.isBlank()) {
            throw new IOException("archive object key must not be blank");
        }
        if (key.startsWith("/") || key.endsWith("/") || key.contains("\\") || key.contains("..")
                || key.contains("//")) {
            throw new IOException("unsafe archive object key: " + key);
        }
        Path resolved = rootDir.resolve(key).normalize();
        if (!resolved.startsWith(rootDir) || resolved.equals(rootDir)) {
            throw new IOException("archive object key escapes root: " + key);
        }
        return resolved;
    }

    private static String normalizePrefix(String prefix) throws IOException {
        if (prefix == null || prefix.isEmpty()) {
            return "";
        }
        if (prefix.startsWith("/") || prefix.contains("\\") || prefix.contains("..")) {
            throw new IOException("unsafe archive prefix: " + prefix);
        }
        return prefix;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
    }
}
