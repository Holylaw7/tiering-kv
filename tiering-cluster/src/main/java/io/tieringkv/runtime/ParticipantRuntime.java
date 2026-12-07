package io.tieringkv.runtime;

import io.tieringkv.cluster.rpc.MultiRaftEndpoint;
import io.tieringkv.mvcc.LockTable;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.WriteType;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.transaction.participant.TransactionParticipant;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnParticipantRpcHandler;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Participant 运行时（ADR-0093 / v6.1.0 A1 + Wave 7A ADR-0386）：
 * 托管 Region 事务参与者、{@code TKVS v2}（含 Safe-TS 与尾部 SHA-256）原子快照落盘/校验恢复，
 * 以及可选 S3/本地不可变快照流式归档。
 */
public final class ParticipantRuntime {

    private static final Logger log = LoggerFactory.getLogger(ParticipantRuntime.class);
    static final int SNAPSHOT_MAGIC = 0x544B5653; // "TKVS"
    static final int SNAPSHOT_VERSION_V1 = 1;
    static final int SNAPSHOT_VERSION_V2 = 2;

    private ParticipantRuntime() {
    }

    public static void start(Map<String, String> options) throws Exception {
        RunningParticipant running = startServer(options);
        log.info("ParticipantRuntime {} region={} listening on {} data={} restored={} archive={}",
                running.nodeId(), running.regionId(), running.boundPort(),
                running.snapshotFile().getParent(), running.restoredEntries(),
                running.archiveStore() == null ? "disabled" : running.archiveStore().backendType());
        Runtime.getRuntime().addShutdownHook(new Thread(running::close));
        new CountDownLatch(1).await();
    }

    /** 可测试启停句柄：启动 Participant RPC 端点，自动加载已有快照并注册 Safe-TS 落盘与归档回调。 */
    public static RunningParticipant startServer(Map<String, String> options) throws Exception {
        String nodeId = TxnRuntimeMain.require(options, "node-id");
        String regionId = TxnRuntimeMain.require(options, "region-id");
        int rpcPort = TxnRuntimeMain.port(options, "rpc-port", 7100);
        String dataDir = options.getOrDefault("data-dir", "/data");
        Path snapshotFile = snapshotPath(Path.of(dataDir), regionId);
        ClusterArchiveConfig archiveConfig = ClusterArchiveConfig.fromOptionsAndEnv(options);
        ArchiveStore archiveStore = archiveConfig.openStore();
        try {
            MvccStorageEngine engine = new MvccStorageEngine(MemTable.create());
            int restored = loadSnapshotIfPresent(snapshotFile, engine);
            TransactionParticipant participant = new TransactionParticipant(
                    regionId, engine, new LockTable(), 60_000, null,
                    snapshot -> writeSnapshotV2Atomically(snapshotFile, regionId, Long.MAX_VALUE, snapshot).entryCount(),
                    (snapshotId, safeTs, snapshot, archiveToS3) ->
                            executeSafeCheckpoint(snapshotFile, regionId, snapshotId, safeTs, snapshot,
                                    archiveToS3, archiveConfig, archiveStore));
            MultiRaftEndpoint endpoint = new MultiRaftEndpoint(nodeId, rpcPort,
                    Map.of(nodeId, new InetSocketAddress("0.0.0.0", rpcPort)));
            endpoint.registerTxnHandler(regionId,
                    new TxnParticipantRpcHandler(participant));
            endpoint.start();
            return new RunningParticipant(
                    nodeId, regionId, endpoint, participant, snapshotFile, restored, archiveStore);
        } catch (Exception ex) {
            if (archiveStore != null) {
                try {
                    archiveStore.close();
                } catch (IOException ignored) {
                    // 清理归档客户端句柄
                }
            }
            throw ex;
        }
    }

    static Path snapshotPath(Path dataDir, String regionId) {
        String safe = regionId.replaceAll("[^a-zA-Z0-9._-]", "_");
        return dataDir.resolve("region-" + safe + "-checkpoint.snap");
    }

    private static TxnMessages.CheckpointReceipt executeSafeCheckpoint(
            Path snapshotFile,
            String regionId,
            String snapshotId,
            long safeTs,
            Map<byte[], byte[]> entries,
            boolean archiveToS3,
            ClusterArchiveConfig archiveConfig,
            ArchiveStore archiveStore) throws IOException {
        SnapshotWriteResult written = writeSnapshotV2Atomically(snapshotFile, regionId, safeTs, entries);
        String archiveKey = "";
        if (archiveToS3) {
            if (archiveStore == null) {
                throw new IOException("region=" + regionId
                        + " received archiveToS3=true but cluster PITR archiveStore is not configured");
            }
            if (snapshotId == null || snapshotId.isBlank()) {
                throw new IOException("archiveToS3 requires non-empty snapshotId");
            }
            archiveKey = ClusterArchiveConfig.snapshotRegionKey(
                    archiveConfig.clusterId(), snapshotId, regionId);
            archiveStore.putFile(archiveKey, snapshotFile, written.sha256());

            ClusterSnapshotManifest.RegionEntry regionMeta = new ClusterSnapshotManifest.RegionEntry(
                    regionId, archiveKey, written.sha256(), written.sizeBytes(), written.entryCount(), 0L);
            byte[] metaBytes = ClusterSnapshotManifest.regionMetaToJson(regionMeta, snapshotId, safeTs)
                    .getBytes(StandardCharsets.UTF_8);
            String metaKey = ClusterArchiveConfig.snapshotRegionMetaKey(
                    archiveConfig.clusterId(), snapshotId, regionId);
            archiveStore.putObject(metaKey, new ByteArrayInputStream(metaBytes),
                    metaBytes.length, ClusterSnapshotManifest.sha256Hex(metaBytes));
        }
        return new TxnMessages.CheckpointReceipt(
                regionId,
                snapshotId == null ? "" : snapshotId,
                safeTs,
                written.entryCount(),
                written.sizeBytes(),
                written.sha256(),
                archiveKey,
                0L);
    }

    /** 兼容旧单测调用入口（写 TKVS v2 并返回条目数）。 */
    static int writeSnapshotAtomically(Path target, Map<byte[], byte[]> entries) throws IOException {
        return writeSnapshotV2Atomically(target, "default", Long.MAX_VALUE, entries).entryCount();
    }

    /**
     * 原子写入 {@code TKVS v2} 快照：
     * {@code magic(4B) | version=2(4B) | safeTs(8B) | regionId(UTF) | count(4B) | entries... | sha256(32B)}，
     * 落盘后 {@code fsync + ATOMIC_MOVE}，并返回整文件大小与十六进制 SHA-256（供 S3 Put-Once 校验）。
     */
    public static SnapshotWriteResult writeSnapshotV2Atomically(Path target,
                                                                String regionId,
                                                                long safeTs,
                                                                Map<byte[], byte[]> entries) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        MessageDigest payloadDigest = sha256();
        MessageDigest fullFileDigest = sha256();
        try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
             BufferedOutputStream bos = new BufferedOutputStream(fos);
             DigestOutputStream fullOut = new DigestOutputStream(bos, fullFileDigest)) {
            DigestOutputStream bodyOut = new DigestOutputStream(fullOut, payloadDigest);
            DataOutputStream out = new DataOutputStream(bodyOut);
            out.writeInt(SNAPSHOT_MAGIC);
            out.writeInt(SNAPSHOT_VERSION_V2);
            out.writeLong(safeTs);
            out.writeUTF(regionId == null ? "" : regionId);
            out.writeInt(entries.size());
            for (Map.Entry<byte[], byte[]> entry : entries.entrySet()) {
                byte[] key = entry.getKey();
                byte[] val = entry.getValue() == null ? new byte[0] : entry.getValue();
                out.writeInt(key.length);
                out.write(key);
                out.writeInt(val.length);
                out.write(val);
            }
            out.flush();
            byte[] trailer = payloadDigest.digest();
            fullOut.write(trailer);
            fullOut.flush();
            fos.getFD().sync();
        }
        try {
            Files.move(tmp, target,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        long sizeBytes = Files.size(target);
        String fileSha256 = HexFormat.of().formatHex(fullFileDigest.digest());
        return new SnapshotWriteResult(entries.size(), sizeBytes, fileSha256, safeTs);
    }

    /** 加载本地快照（兼容 {@code TKVS v1} 与 {@code TKVS v2}，对 v2 强制校验尾部 32 字节 SHA-256）。 */
    public static int loadSnapshotIfPresent(Path snapshotFile, MvccStorageEngine engine) throws IOException {
        if (!Files.isRegularFile(snapshotFile)) {
            return 0;
        }
        LoadedSnapshot loaded = readSnapshot(snapshotFile);
        long restoreTs = (loaded.safeTs() > 0L && loaded.safeTs() < Long.MAX_VALUE) ? loaded.safeTs() : 1L;
        for (Map.Entry<byte[], byte[]> entry : loaded.entries().entrySet()) {
            engine.putVersion(entry.getKey(), entry.getValue(), restoreTs, restoreTs, WriteType.PUT);
        }
        return loaded.entries().size();
    }

    /** 读取并校验 {@code TKVS v1/v2} 快照内容（v2 强制校验尾部 SHA-256，单字节损坏即抛 IOException）。 */
    public static LoadedSnapshot readSnapshot(Path snapshotFile) throws IOException {
        MessageDigest digest = sha256();
        try (BufferedInputStream raw = new BufferedInputStream(Files.newInputStream(snapshotFile));
             DigestInputStream din = new DigestInputStream(raw, digest);
             DataInputStream in = new DataInputStream(din)) {
            int magic = in.readInt();
            int version = in.readInt();
            if (magic != SNAPSHOT_MAGIC
                    || (version != SNAPSHOT_VERSION_V1 && version != SNAPSHOT_VERSION_V2)) {
                throw new IOException("unsupported participant snapshot header: magic="
                        + Integer.toHexString(magic) + " version=" + version);
            }
            long safeTs = 1L;
            String regionId = "";
            if (version == SNAPSHOT_VERSION_V2) {
                safeTs = in.readLong();
                regionId = in.readUTF();
            }
            int count = in.readInt();
            if (count < 0) {
                throw new IOException("corrupted participant snapshot entry count: " + count);
            }
            Map<byte[], byte[]> entries = new java.util.TreeMap<>(Arrays::compareUnsigned);
            for (int i = 0; i < count; i++) {
                int keyLen = in.readInt();
                if (keyLen < 0) {
                    throw new IOException("corrupted snapshot key length: " + keyLen);
                }
                byte[] key = new byte[keyLen];
                in.readFully(key);
                int valLen = in.readInt();
                if (valLen < 0) {
                    throw new IOException("corrupted snapshot value length: " + valLen);
                }
                byte[] val = new byte[valLen];
                in.readFully(val);
                entries.put(key, val);
            }
            if (version == SNAPSHOT_VERSION_V2) {
                din.on(false);
                byte[] expectedTrailer = digest.digest();
                byte[] actualTrailer = new byte[32];
                in.readFully(actualTrailer);
                if (!MessageDigest.isEqual(expectedTrailer, actualTrailer)) {
                    throw new IOException("participant snapshot sha256 mismatch: " + snapshotFile);
                }
                if (in.read() != -1) {
                    throw new IOException("unexpected trailing bytes in TKVS v2 snapshot: " + snapshotFile);
                }
            }
            return new LoadedSnapshot(version, regionId, safeTs, entries);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public record SnapshotWriteResult(int entryCount, long sizeBytes, String sha256, long safeTs) {
    }

    public record LoadedSnapshot(int version, String regionId, long safeTs, Map<byte[], byte[]> entries) {
    }

    public static final class RunningParticipant implements AutoCloseable {
        private final String nodeId;
        private final String regionId;
        private final MultiRaftEndpoint endpoint;
        private final TransactionParticipant participant;
        private final Path snapshotFile;
        private final int restoredEntries;
        private final ArchiveStore archiveStore;

        RunningParticipant(String nodeId, String regionId, MultiRaftEndpoint endpoint,
                           TransactionParticipant participant, Path snapshotFile,
                           int restoredEntries, ArchiveStore archiveStore) {
            this.nodeId = nodeId;
            this.regionId = regionId;
            this.endpoint = endpoint;
            this.participant = participant;
            this.snapshotFile = snapshotFile;
            this.restoredEntries = restoredEntries;
            this.archiveStore = archiveStore;
        }

        public String nodeId() {
            return nodeId;
        }

        public String regionId() {
            return regionId;
        }

        public int boundPort() {
            return endpoint.boundPort();
        }

        public TransactionParticipant participant() {
            return participant;
        }

        public Path snapshotFile() {
            return snapshotFile;
        }

        public int restoredEntries() {
            return restoredEntries;
        }

        public ArchiveStore archiveStore() {
            return archiveStore;
        }

        @Override
        public void close() {
            try {
                endpoint.close();
            } catch (Exception ignored) {
                // 停机路径尽力释放端口
            }
            if (archiveStore != null) {
                try {
                    archiveStore.close();
                } catch (Exception ignored) {
                    // 停机路径尽力关闭归档客户端
                }
            }
        }
    }
}
