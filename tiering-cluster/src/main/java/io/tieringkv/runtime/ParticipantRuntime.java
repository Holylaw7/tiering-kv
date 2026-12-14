package io.tieringkv.runtime;

import io.tieringkv.cluster.rpc.MultiRaftEndpoint;
import io.tieringkv.cluster.wal.ClusterWalPreallocator;
import io.tieringkv.mvcc.LockRecord;
import io.tieringkv.mvcc.LockTable;
import io.tieringkv.mvcc.MvccGcManager;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.SafePoint;
import io.tieringkv.mvcc.WriteType;
import io.tieringkv.mvcc.gc.BatchGcExecutor;
import io.tieringkv.mvcc.gc.GcConfig;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Participant 运行时（ADR-0093 / v6.1.0 A1 + Wave 7A ADR-0386 + Wave 7B ADR-0387）：
 * 托管 Region 事务参与者、{@code TKVS v2}（含 Safe-TS 与尾部 SHA-256）原子快照落盘/校验恢复、
 * Per-Region CRC32 提交日志（{@link RegionCommitLog}）本地崩溃重放与可选 S3/本地不可变连续归档。
 */
public final class ParticipantRuntime {

    private static final Logger log = LoggerFactory.getLogger(ParticipantRuntime.class);
    static final int SNAPSHOT_MAGIC = 0x544B5653; // "TKVS"
    static final int SNAPSHOT_VERSION_V1 = 1;
    static final int SNAPSHOT_VERSION_V2 = 2;
    private static final long DEFAULT_MVCC_GC_INTERVAL_MS = 5_000L;
    /** HLC 逻辑空间 5 秒安全保留窗（5_000 * 1_000_000），避免回收近期可能被快照读引用的版本。 */
    private static final long MVCC_GC_HLC_RETENTION = 5_000L * 1_000_000L;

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
        Path dataPath = Path.of(dataDir);
        Path snapshotFile = snapshotPath(dataPath, regionId);
        Path commitLogDir = dataPath.resolve("commitlog");
        ClusterArchiveConfig archiveConfig = ClusterArchiveConfig.fromOptionsAndEnv(options);
        ArchiveStore archiveStore = archiveConfig.openStore();
        RegionCommitLog commitLog = null;
        RegionCommitLogArchiver commitLogArchiver = null;
        BatchGcExecutor mvccGcExecutor = null;
        ScheduledExecutorService mvccGcScheduler = null;
        try {
            MvccStorageEngine.VersionChainMode versionChainMode =
                    MvccStorageEngine.resolveVersionChainMode(options, System::getProperty, System::getenv);
            MvccStorageEngine engine = new MvccStorageEngine(MemTable.create(), versionChainMode);
            long snapshotSafeTs = 0L;
            int restored = 0;
            if (Files.isRegularFile(snapshotFile)) {
                LoadedSnapshot loaded = readSnapshot(snapshotFile);
                long restoreTs = (loaded.safeTs() > 0L && loaded.safeTs() < Long.MAX_VALUE)
                        ? loaded.safeTs() : 1L;
                for (Map.Entry<byte[], byte[]> entry : loaded.entries().entrySet()) {
                    engine.putVersion(entry.getKey(), entry.getValue(), restoreTs, restoreTs, WriteType.PUT);
                }
                restored = loaded.entries().size();
                snapshotSafeTs = loaded.safeTs();
            }
            ClusterWalPreallocator.PreallocConfig walPreallocConfig =
                    ClusterWalPreallocator.PreallocConfig.resolve(options, System::getProperty, System::getenv);
            commitLog = RegionCommitLog.open(commitLogDir, regionId, walPreallocConfig);
            int replayedTxns = commitLog.replayAfter(snapshotSafeTs, engine);
            if (replayedTxns > 0) {
                log.info("ParticipantRuntime {} region={} replayed {} committed txns from commitlog after safeTs={}",
                        nodeId, regionId, replayedTxns, snapshotSafeTs);
            }
            if (archiveStore != null) {
                commitLogArchiver = new RegionCommitLogArchiver(commitLog, archiveConfig, archiveStore);
                commitLogArchiver.start();
            }
            final RegionCommitLog activeCommitLog = commitLog;
            final RegionCommitLogArchiver activeArchiver = commitLogArchiver;
            TransactionParticipant participant = new TransactionParticipant(
                    regionId, engine, new LockTable(), 60_000, null,
                    snapshot -> writeSnapshotV2Atomically(snapshotFile, regionId, Long.MAX_VALUE, snapshot).entryCount(),
                    (snapshotId, safeTs, snapshot, archiveToS3) ->
                            executeSafeCheckpoint(snapshotFile, regionId, snapshotId, safeTs, snapshot,
                                    archiveToS3, archiveConfig, archiveStore, activeCommitLog, activeArchiver),
                    (txnId, startTS, commitTS, involvedRegions, mutations) ->
                            activeCommitLog.appendCommitted(txnId, startTS, commitTS, involvedRegions, mutations),
                    () -> executePitrFlush(regionId, activeCommitLog, activeArchiver));
            MultiRaftEndpoint endpoint = new MultiRaftEndpoint(nodeId, rpcPort,
                    Map.of(nodeId, new InetSocketAddress("0.0.0.0", rpcPort)));
            endpoint.registerTxnHandler(regionId,
                    new TxnParticipantRpcHandler(participant));
            endpoint.start();

            long gcIntervalMs = Long.parseLong(options.getOrDefault(
                    "mvcc-gc-interval-ms", Long.toString(DEFAULT_MVCC_GC_INTERVAL_MS)));
            mvccGcExecutor = new BatchGcExecutor(engine, new GcConfig(512, 1, 16L << 20));
            if (gcIntervalMs > 0L) {
                final BatchGcExecutor activeGc = mvccGcExecutor;
                mvccGcScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "participant-mvcc-gc-" + regionId);
                    t.setDaemon(true);
                    return t;
                });
                mvccGcScheduler.scheduleWithFixedDelay(
                        () -> runSafeMvccGcTick(participant, activeGc),
                        gcIntervalMs, gcIntervalMs, TimeUnit.MILLISECONDS);
            }
            return new RunningParticipant(
                    nodeId, regionId, endpoint, participant, snapshotFile, restored,
                    archiveStore, commitLog, commitLogArchiver, mvccGcExecutor, mvccGcScheduler);
        } catch (Exception ex) {
            if (mvccGcScheduler != null) {
                mvccGcScheduler.shutdownNow();
            }
            if (mvccGcExecutor != null) {
                mvccGcExecutor.close();
            }
            if (commitLogArchiver != null) {
                commitLogArchiver.close();
            }
            if (commitLog != null) {
                try {
                    commitLog.close();
                } catch (IOException ignored) {
                    // 清理 commitLog 句柄
                }
            }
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

    /**
     * 安全 MVCC GC 单轮推进（ADR-0394）：
     * 活跃 Safe-TS 快照期间跳过；安全点严格受限于所有活跃锁最小 {@code startTS}
     * 及 HLC 保留窗口，且 {@link BatchGcExecutor} 始终保留每键最新可见版本。
     */
    static long runSafeMvccGcTick(TransactionParticipant participant,
                                  BatchGcExecutor gcExecutor) {
        if (participant == null || gcExecutor == null
                || participant.hasActiveCheckpoint()) {
            return 0L;
        }
        long maxCommitted = participant.maxCommittedTs();
        if (maxCommitted <= 0L) {
            return 0L;
        }
        long minLockTs = Long.MAX_VALUE;
        for (LockRecord lock : participant.locks().snapshot().values()) {
            if (lock.startTS() < minLockTs) {
                minLockTs = lock.startTS();
            }
        }
        long retainedFloor = maxCommitted >= MVCC_GC_HLC_RETENTION
                ? maxCommitted - MVCC_GC_HLC_RETENTION
                : maxCommitted;
        long safeTs = Math.min(minLockTs, retainedFloor);
        if (safeTs <= 0L) {
            return 0L;
        }
        gcExecutor.updateSafePoint(new SafePoint(safeTs));
        MvccGcManager.GcResult res = gcExecutor.gc();
        return res.collectedVersions();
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
            ArchiveStore archiveStore,
            RegionCommitLog commitLog,
            RegionCommitLogArchiver commitLogArchiver) throws IOException {
        long watermarkSeq = commitLog == null ? 0L : commitLog.lastSeq();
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
                    regionId, archiveKey, written.sha256(), written.sizeBytes(), written.entryCount(), watermarkSeq);
            byte[] metaBytes = ClusterSnapshotManifest.regionMetaToJson(regionMeta, snapshotId, safeTs)
                    .getBytes(StandardCharsets.UTF_8);
            String metaKey = ClusterArchiveConfig.snapshotRegionMetaKey(
                    archiveConfig.clusterId(), snapshotId, regionId);
            archiveStore.putObject(metaKey, new ByteArrayInputStream(metaBytes),
                    metaBytes.length, ClusterSnapshotManifest.sha256Hex(metaBytes));
            if (commitLogArchiver != null) {
                commitLogArchiver.flushAndArchiveNow();
            }
        }
        return new TxnMessages.CheckpointReceipt(
                regionId,
                snapshotId == null ? "" : snapshotId,
                safeTs,
                written.entryCount(),
                written.sizeBytes(),
                written.sha256(),
                archiveKey,
                watermarkSeq);
    }

    private static String executePitrFlush(String regionId,
                                           RegionCommitLog commitLog,
                                           RegionCommitLogArchiver archiver) throws IOException {
        if (archiver != null) {
            RegionCommitLogArchiver.FlushResult res = archiver.flushAndArchiveNow();
            return "regionId=" + regionId
                    + "\narchived=" + res.archivedSegments()
                    + "\nmaxCommitTs=" + res.maxArchivedCommitTs();
        }
        if (commitLog != null) {
            RegionCommitLog.SealedSegment sealed = commitLog.rotateAndSeal();
            return "regionId=" + regionId
                    + "\narchived=0"
                    + "\nsealed=" + (sealed == null ? 0 : 1)
                    + "\nmaxCommitTs=" + (sealed == null ? 0L : sealed.maxCommitTs());
        }
        return "regionId=" + regionId + "\narchived=0\nmaxCommitTs=0";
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
        private final RegionCommitLog commitLog;
        private final RegionCommitLogArchiver commitLogArchiver;
        private final BatchGcExecutor mvccGcExecutor;
        private final ScheduledExecutorService mvccGcScheduler;

        RunningParticipant(String nodeId, String regionId, MultiRaftEndpoint endpoint,
                           TransactionParticipant participant, Path snapshotFile,
                           int restoredEntries, ArchiveStore archiveStore,
                           RegionCommitLog commitLog, RegionCommitLogArchiver commitLogArchiver,
                           BatchGcExecutor mvccGcExecutor,
                           ScheduledExecutorService mvccGcScheduler) {
            this.nodeId = nodeId;
            this.regionId = regionId;
            this.endpoint = endpoint;
            this.participant = participant;
            this.snapshotFile = snapshotFile;
            this.restoredEntries = restoredEntries;
            this.archiveStore = archiveStore;
            this.commitLog = commitLog;
            this.commitLogArchiver = commitLogArchiver;
            this.mvccGcExecutor = mvccGcExecutor;
            this.mvccGcScheduler = mvccGcScheduler;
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

        public RegionCommitLog commitLog() {
            return commitLog;
        }

        public RegionCommitLogArchiver commitLogArchiver() {
            return commitLogArchiver;
        }

        @Override
        public void close() {
            if (mvccGcScheduler != null) {
                mvccGcScheduler.shutdownNow();
            }
            if (mvccGcExecutor != null) {
                mvccGcExecutor.close();
            }
            if (commitLogArchiver != null) {
                commitLogArchiver.close();
            }
            try {
                endpoint.close();
            } catch (Exception ignored) {
                // 停机路径尽力释放端口
            }
            if (commitLog != null) {
                try {
                    commitLog.close();
                } catch (Exception ignored) {
                    // 停机路径尽力关闭 commitLog
                }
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
