package io.tieringkv.runtime;

import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Metadata 跨 Region 2PC 事务决策连续归档器（Wave 7B / ADR-0387）：
 * <ul>
 *   <li>将 Metadata 已落地的 {@code PREPARED}/{@code COMMITTED} 事务全量决策（含全部 {@code regionMutations}）
 *       封口为 CRC32 校验段 {@code decisions-<20d>.mlog}（格式 {@code TKMD v1}）；</li>
 *   <li>先流式上传 {@code .mlog}，再 Put-Once 写入 {@code .mlog.meta.json}，供 {@link ClusterPitrRestorer}
 *       在恢复边界窗口对半边已归档跨 Region 2PC 事务进行权威前滚补全或 Fail-Closed 裁决。</li>
 * </ul>
 */
public final class MetadataDecisionArchiver implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MetadataDecisionArchiver.class);
    static final int MAGIC = 0x544B4D44; // "TKMD"
    static final int VERSION = 1;
    private static final int MAX_FRAME_BYTES = 32 * 1024 * 1024;
    private static final long DEFAULT_FLUSH_INTERVAL_MILLIS = 1_000L;

    public record DecisionRecord(
            String txnId,
            TxnMetaEntry.State state,
            long startTS,
            long commitTS,
            byte[] primary,
            Map<String, List<TxnMessages.Mutation>> regionMutations) {
        public DecisionRecord {
            Objects.requireNonNull(txnId, "txnId");
            Objects.requireNonNull(state, "state");
            primary = primary == null ? new byte[0] : primary.clone();
            Map<String, List<TxnMessages.Mutation>> copy = new LinkedHashMap<>();
            if (regionMutations != null) {
                for (Map.Entry<String, List<TxnMessages.Mutation>> e : regionMutations.entrySet()) {
                    copy.put(e.getKey(), List.copyOf(e.getValue()));
                }
            }
            regionMutations = Map.copyOf(copy);
        }
    }

    public record DecisionSegmentMeta(
            long segmentSeq,
            String s3Key,
            String sha256,
            long sizeBytes,
            int recordCount,
            long minCommitTs,
            long maxCommitTs) {
    }

    public record FlushResult(int archivedSegments, long maxArchivedCommitTs) {
    }

    private final Path dir;
    private final ClusterArchiveConfig archiveConfig;
    private final ArchiveStore archiveStore;
    private final long flushIntervalMillis;
    private final ScheduledExecutorService scheduler;
    private final List<DecisionRecord> pending = new ArrayList<>();
    private long nextSegmentSeq;
    private long maxArchivedCommitTs;
    private volatile boolean closed;

    public MetadataDecisionArchiver(Path dir,
                                    ClusterArchiveConfig archiveConfig,
                                    ArchiveStore archiveStore) throws IOException {
        this(dir, archiveConfig, archiveStore, DEFAULT_FLUSH_INTERVAL_MILLIS);
    }

    public MetadataDecisionArchiver(Path dir,
                                    ClusterArchiveConfig archiveConfig,
                                    ArchiveStore archiveStore,
                                    long flushIntervalMillis) throws IOException {
        this.dir = Objects.requireNonNull(dir, "dir");
        this.archiveConfig = Objects.requireNonNull(archiveConfig, "archiveConfig");
        this.archiveStore = Objects.requireNonNull(archiveStore, "archiveStore");
        this.flushIntervalMillis = Math.max(100L, flushIntervalMillis);
        Files.createDirectories(dir);
        this.nextSegmentSeq = scanMaxSegmentSeq(dir) + 1L;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "pitr-meta-decision-archiver");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(() -> {
            if (closed) {
                return;
            }
            try {
                flushAndArchiveNow();
            } catch (IOException | RuntimeException ex) {
                log.warn("Periodic metadata decision archive failed: {}", ex.getMessage());
            }
        }, flushIntervalMillis, flushIntervalMillis, TimeUnit.MILLISECONDS);
    }

    /** 记录一条进入 {@code PREPARED}/{@code COMMITTED} 的全局事务决策等待封口归档。 */
    public synchronized void recordDecision(TxnMetaEntry entry) {
        if (entry == null || closed) {
            return;
        }
        if (entry.state() != TxnMetaEntry.State.PREPARED
                && entry.state() != TxnMetaEntry.State.COMMITTED) {
            return;
        }
        pending.add(new DecisionRecord(
                entry.txnId(),
                entry.state(),
                entry.startTS(),
                entry.commitTS(),
                entry.primary(),
                entry.regionMutations()));
    }

    /** 立即将缓冲区内所有决策写入不可变 {@code .mlog} 并按“先数据后元数据”顺序上传至归档存储。 */
    public synchronized FlushResult flushAndArchiveNow() throws IOException {
        if (closed || pending.isEmpty()) {
            return new FlushResult(0, maxArchivedCommitTs);
        }
        List<DecisionRecord> batch = new ArrayList<>(pending);
        long segSeq = nextSegmentSeq++;
        String fileName = decisionFileName(segSeq);
        Path localFile = dir.resolve(fileName);
        writeDecisionSegment(localFile, segSeq, batch);

        long sizeBytes = Files.size(localFile);
        String sha256 = RegionCommitLog.sha256FileHex(localFile);
        long minTs = Long.MAX_VALUE;
        long maxTs = Long.MIN_VALUE;
        for (DecisionRecord d : batch) {
            if (d.commitTS() < minTs) {
                minTs = d.commitTS();
            }
            if (d.commitTS() > maxTs) {
                maxTs = d.commitTS();
            }
        }
        String s3Key = ClusterArchiveConfig.metadataDecisionsPrefix(archiveConfig.clusterId()) + fileName;
        String metaKey = s3Key + ".meta.json";

        // 1. 先流式上传不可变 .mlog 段
        archiveStore.putFile(s3Key, localFile, sha256);

        // 2. 后写入 .meta.json 作为原子提交哨兵
        DecisionSegmentMeta meta = new DecisionSegmentMeta(
                segSeq, s3Key, sha256, sizeBytes, batch.size(), minTs, maxTs);
        byte[] metaBytes = metaToJson(meta).getBytes(StandardCharsets.UTF_8);
        archiveStore.putObject(metaKey, new ByteArrayInputStream(metaBytes),
                metaBytes.length, ClusterSnapshotManifest.sha256Hex(metaBytes));

        pending.clear();
        if (maxTs > maxArchivedCommitTs) {
            maxArchivedCommitTs = maxTs;
        }
        return new FlushResult(1, maxArchivedCommitTs);
    }

    /** 写入 CRC32 校验 {@code TKMD v1} 决策段并立即 {@code fsync}。 */
    public static void writeDecisionSegment(Path target,
                                            long segmentSeq,
                                            List<DecisionRecord> records) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (FileOutputStream fos = new FileOutputStream(target.toFile(), false);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(fos))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeLong(segmentSeq);
            for (DecisionRecord record : records) {
                byte[] payload = encodeDecisionPayload(record);
                out.writeInt(payload.length);
                out.writeInt(RegionCommitLog.crc32(payload));
                out.write(payload);
            }
            out.flush();
            fos.getFD().sync();
        }
    }

    /** 从流中读取并逐帧 CRC32 校验 {@code TKMD v1} 决策段（任何单字节篡改或截断即 Fail-Closed）。 */
    public static List<DecisionRecord> readDecisions(InputStream raw) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(raw))) {
            int magic = in.readInt();
            int version = in.readInt();
            if (magic != MAGIC || version != VERSION) {
                throw new IOException("unsupported metadata decision header: magic="
                        + Integer.toHexString(magic) + " version=" + version);
            }
            in.readLong(); // segmentSeq
            List<DecisionRecord> list = new ArrayList<>();
            while (true) {
                int payloadLen;
                try {
                    payloadLen = in.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (payloadLen <= 0 || payloadLen > MAX_FRAME_BYTES) {
                    throw new IOException("corrupted metadata decision frame length: " + payloadLen);
                }
                int expectedCrc;
                byte[] payload = new byte[payloadLen];
                try {
                    expectedCrc = in.readInt();
                    in.readFully(payload);
                } catch (EOFException truncated) {
                    throw new IOException("truncated metadata decision frame", truncated);
                }
                int actualCrc = RegionCommitLog.crc32(payload);
                if (actualCrc != expectedCrc) {
                    throw new IOException("metadata decision frame CRC32 mismatch");
                }
                list.add(decodeDecisionPayload(payload));
            }
            return list;
        }
    }

    public static String decisionFileName(long segmentSeq) {
        return String.format("decisions-%020d.mlog", segmentSeq);
    }

    public static String metaToJson(DecisionSegmentMeta meta) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n");
        sb.append("  \"segmentSeq\": ").append(meta.segmentSeq()).append(",\n");
        sb.append("  \"s3Key\": \"").append(meta.s3Key().replace("\\", "\\\\").replace("\"", "\\\"")).append("\",\n");
        sb.append("  \"sha256\": \"").append(meta.sha256()).append("\",\n");
        sb.append("  \"sizeBytes\": ").append(meta.sizeBytes()).append(",\n");
        sb.append("  \"recordCount\": ").append(meta.recordCount()).append(",\n");
        sb.append("  \"minCommitTs\": ").append(meta.minCommitTs()).append(",\n");
        sb.append("  \"maxCommitTs\": ").append(meta.maxCommitTs()).append('\n');
        sb.append("}\n");
        return sb.toString();
    }

    public static DecisionSegmentMeta metaFromJson(String json) {
        Map<String, String> m = RegionCommitLogArchiver.parseFlatJson(json);
        return new DecisionSegmentMeta(
                Long.parseLong(require(m, "segmentSeq")),
                require(m, "s3Key"),
                require(m, "sha256"),
                Long.parseLong(require(m, "sizeBytes")),
                Integer.parseInt(require(m, "recordCount")),
                Long.parseLong(require(m, "minCommitTs")),
                Long.parseLong(require(m, "maxCommitTs")));
    }

    private static String require(Map<String, String> m, String key) {
        String v = m.get(key);
        if (v == null) {
            throw new IllegalArgumentException("decision meta missing field: " + key);
        }
        return v;
    }

    private static byte[] encodeDecisionPayload(DecisionRecord d) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeUTF(d.txnId());
            out.writeUTF(d.state().name());
            out.writeLong(d.startTS());
            out.writeLong(d.commitTS());
            out.writeInt(d.primary().length);
            out.write(d.primary());
            out.writeInt(d.regionMutations().size());
            for (Map.Entry<String, List<TxnMessages.Mutation>> entry : d.regionMutations().entrySet()) {
                out.writeUTF(entry.getKey());
                List<TxnMessages.Mutation> mutations = entry.getValue();
                out.writeInt(mutations.size());
                for (TxnMessages.Mutation m : mutations) {
                    out.writeInt(m.key().length);
                    out.write(m.key());
                    if (m.value() == null) {
                        out.writeInt(-1);
                    } else {
                        out.writeInt(m.value().length);
                        out.write(m.value());
                    }
                    out.writeBoolean(m.deleted());
                }
            }
            out.flush();
        }
        return baos.toByteArray();
    }

    private static DecisionRecord decodeDecisionPayload(byte[] payload) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            String txnId = in.readUTF();
            TxnMetaEntry.State state = TxnMetaEntry.State.valueOf(in.readUTF());
            long startTS = in.readLong();
            long commitTS = in.readLong();
            int primaryLen = in.readInt();
            if (primaryLen < 0 || primaryLen > MAX_FRAME_BYTES) {
                throw new IOException("corrupted primary length: " + primaryLen);
            }
            byte[] primary = new byte[primaryLen];
            in.readFully(primary);
            int regionCount = in.readInt();
            if (regionCount < 0 || regionCount > 1024) {
                throw new IOException("corrupted region count: " + regionCount);
            }
            Map<String, List<TxnMessages.Mutation>> regionMutations = new LinkedHashMap<>();
            for (int r = 0; r < regionCount; r++) {
                String regionId = in.readUTF();
                int mutCount = in.readInt();
                if (mutCount < 0 || mutCount > 1_000_000) {
                    throw new IOException("corrupted mutation count: " + mutCount);
                }
                List<TxnMessages.Mutation> mutations = new ArrayList<>(mutCount);
                for (int i = 0; i < mutCount; i++) {
                    int keyLen = in.readInt();
                    if (keyLen < 0 || keyLen > MAX_FRAME_BYTES) {
                        throw new IOException("corrupted mutation key length: " + keyLen);
                    }
                    byte[] key = new byte[keyLen];
                    in.readFully(key);
                    int valLen = in.readInt();
                    byte[] val;
                    if (valLen == -1) {
                        val = null;
                    } else if (valLen < 0 || valLen > MAX_FRAME_BYTES) {
                        throw new IOException("corrupted mutation value length: " + valLen);
                    } else {
                        val = new byte[valLen];
                        in.readFully(val);
                    }
                    boolean deleted = in.readBoolean();
                    mutations.add(new TxnMessages.Mutation(key, val, deleted));
                }
                regionMutations.put(regionId, mutations);
            }
            return new DecisionRecord(txnId, state, startTS, commitTS, primary, regionMutations);
        }
    }

    private static long scanMaxSegmentSeq(Path dir) throws IOException {
        long max = 0L;
        if (!Files.isDirectory(dir)) {
            return 0L;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "decisions-*.mlog")) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                if (name.startsWith("decisions-") && name.endsWith(".mlog")) {
                    try {
                        long seq = Long.parseLong(name.substring("decisions-".length(), name.length() - ".mlog".length()));
                        if (seq > max) {
                            max = seq;
                        }
                    } catch (NumberFormatException ignored) {
                        // 忽略非标准文件名
                    }
                }
            }
        }
        return max;
    }

    @Override
    public void close() {
        closed = true;
        scheduler.shutdownNow();
    }
}
