package io.tieringkv.datamesh;

import io.tieringkv.datamesh.RemoteMaterializationManager.RemoteSnapshot;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;

/** 远端物化状态存储（ADR-0179 + v7.3.3 M5-P2-10）：安全路径校验 + 原子替换落盘 + 有界恢复。 */
public final class RemoteStateStore {

    private static final int MAGIC = 0x54535631; // 'TSV1'
    private static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private static final int MAX_KEY_COUNT = 1_000_000;
    private static final Pattern SAFE_VIEW_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    /** 持久化状态：快照 + 增量 key 值。 */
    public record PersistedState(String viewId, double value,
                                 long count, boolean stale,
                                 long refreshedAtMillis,
                                 Map<String, Double> keys) {

        public PersistedState {
            keys = Map.copyOf(keys);
        }
    }

    private final Path dir;
    private final Path normalizedDir;
    private final ConcurrentHashMap<String, Object> viewLocks = new ConcurrentHashMap<>();

    public RemoteStateStore(Path dir) {
        this.dir = dir;
        this.normalizedDir = dir.toAbsolutePath().normalize();
    }

    public void save(String viewId, RemoteSnapshot snapshot,
                     Map<String, Double> keys) {
        Path target = validatedFile(viewId);
        if (snapshot == null || keys == null) {
            throw new IllegalArgumentException(
                    "snapshot and keys required");
        }
        Object lock = viewLocks.computeIfAbsent(viewId, ignored -> new Object());
        synchronized (lock) {
            try {
                Files.createDirectories(dir);
                byte[] payload = encode(new PersistedState(viewId,
                        snapshot.value(), snapshot.count(),
                        snapshot.stale(), snapshot.refreshedAtMillis(),
                        keys));
                if (payload.length > MAX_PAYLOAD_BYTES) {
                    throw new IllegalArgumentException("state payload exceeds maximum size: " + payload.length);
                }
                Path tmp = Files.createTempFile(dir, viewId + ".", ".state.tmp");
                try {
                    try (DataOutputStream out = new DataOutputStream(
                            new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                        out.writeInt(MAGIC);
                        out.writeInt(payload.length);
                        out.write(payload);
                        CRC32C crc = new CRC32C();
                        crc.update(payload);
                        out.writeInt((int) crc.getValue());
                        out.flush();
                    }
                    try {
                        Files.move(tmp, target,
                                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }
            } catch (IOException e) {
                throw new IllegalStateException(
                        "failed to persist state", e);
            }
        }
    }

    /** 恢复：缺失或损坏返回 empty（调用方回退全量刷新）。 */
    public Optional<PersistedState> load(String viewId) {
        Path target = validatedFile(viewId);
        if (!Files.exists(target)) {
            return Optional.empty();
        }
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(
                        Files.newInputStream(target)))) {
            if (in.readInt() != MAGIC) {
                return Optional.empty();
            }
            int length = in.readInt();
            if (length < 0 || length > MAX_PAYLOAD_BYTES) {
                return Optional.empty();
            }
            byte[] payload = new byte[length];
            in.readFully(payload);
            CRC32C crc = new CRC32C();
            crc.update(payload);
            if (in.readInt() != (int) crc.getValue()) {
                return Optional.empty();
            }
            return Optional.of(decode(payload));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public void delete(String viewId) {
        Path target = validatedFile(viewId);
        Object lock = viewLocks.computeIfAbsent(viewId, ignored -> new Object());
        synchronized (lock) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "failed to delete state", e);
            }
        }
    }

    private Path validatedFile(String viewId) {
        if (viewId == null || viewId.isBlank()) {
            throw new IllegalArgumentException("viewId required");
        }
        if (viewId.contains("..") || !SAFE_VIEW_ID.matcher(viewId).matches()) {
            throw new IllegalArgumentException("invalid viewId: " + viewId);
        }
        Path candidate = normalizedDir.resolve(viewId + ".state").normalize();
        if (!candidate.startsWith(normalizedDir) || candidate.equals(normalizedDir)) {
            throw new IllegalArgumentException("viewId escapes store directory: " + viewId);
        }
        return candidate;
    }

    private static byte[] encode(PersistedState state)
            throws IOException {
        java.io.ByteArrayOutputStream bytes =
                new java.io.ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(state.viewId());
            out.writeDouble(state.value());
            out.writeLong(state.count());
            out.writeBoolean(state.stale());
            out.writeLong(state.refreshedAtMillis());
            out.writeInt(state.keys().size());
            for (Map.Entry<String, Double> entry
                    : state.keys().entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeDouble(entry.getValue());
            }
            out.flush();
        }
        return bytes.toByteArray();
    }

    private static PersistedState decode(byte[] payload)
            throws IOException {
        try (DataInputStream in = new DataInputStream(
                new java.io.ByteArrayInputStream(payload))) {
            String viewId = in.readUTF();
            double value = in.readDouble();
            long count = in.readLong();
            boolean stale = in.readBoolean();
            long refreshedAt = in.readLong();
            int keyCount = in.readInt();
            if (keyCount < 0 || keyCount > MAX_KEY_COUNT) {
                throw new IOException("invalid keyCount: " + keyCount);
            }
            Map<String, Double> keys = new ConcurrentHashMap<>();
            for (int i = 0; i < keyCount; i++) {
                keys.put(in.readUTF(), in.readDouble());
            }
            return new PersistedState(viewId, value, count, stale,
                    refreshedAt, keys);
        }
    }
}
