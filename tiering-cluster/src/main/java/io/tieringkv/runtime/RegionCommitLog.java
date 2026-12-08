package io.tieringkv.runtime;

import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.WriteType;
import io.tieringkv.transaction.rpc.TxnMessages;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Per-Region 不可变已提交事务日志（Wave 7B / ADR-0387）：
 * <ul>
 *   <li>段文件 {@code seg-<20d>.clog}，格式 {@code TKCL v1}（头 + CRC32 帧校验记录），落盘即 {@code fsync}；</li>
 *   <li>本地重启时支持从快照 {@code safeTs} 之后按序重放至 {@link MvccStorageEngine}，消除两次快照间崩溃丢数；</li>
 *   <li>支持 {@link #rotateAndSeal()} 原子封口当前活跃段，供 {@link RegionCommitLogArchiver} 上传至不可变对象存储。</li>
 * </ul>
 */
public final class RegionCommitLog implements AutoCloseable {

    static final int MAGIC = 0x544B434C; // "TKCL"
    static final int VERSION = 1;
    private static final int MAX_FRAME_BYTES = 32 * 1024 * 1024;
    private static final long HLC_LOGICAL_MODULO = 1_000_000L;
    private static final int INITIAL_BATCH_BUFFER_BYTES = 32 * 1024;
    private static final int MAX_RETAINED_BATCH_BUFFER_BYTES = 256 * 1024;

    public record CommitRecord(
            long seq,
            String regionId,
            String txnId,
            long startTS,
            long commitTS,
            long wallMillis,
            List<String> involvedRegions,
            List<TxnMessages.Mutation> mutations) {
        public CommitRecord {
            involvedRegions = involvedRegions == null ? List.of() : List.copyOf(involvedRegions);
            mutations = mutations == null ? List.of() : List.copyOf(mutations);
        }
    }

    public record SealedSegment(
            String regionId,
            long segmentSeq,
            Path path,
            int recordCount,
            long minCommitTs,
            long maxCommitTs,
            long minWallMs,
            long maxWallMs,
            long lastSeq,
            long sizeBytes,
            String sha256) {
    }

    private final Path dir;
    private final String regionId;
    private long lastSeq;
    private long nextSegmentSeq;
    private long activeSegmentSeq;
    private Path activePath;
    private FileChannel activeChannel;
    private ByteBuffer batchBuffer = ByteBuffer.allocate(INITIAL_BATCH_BUFFER_BYTES);
    private int activeRecordCount;
    private long activeMinCommitTs;
    private long activeMaxCommitTs;
    private long activeMinWallMs;
    private long activeMaxWallMs;
    private long activeLastSeq;
    private volatile boolean closed;
    private final Object commitQueueLock = new Object();
    private final ArrayDeque<CommitTicket> pendingCommits = new ArrayDeque<>();
    private boolean flushing;

    private static final class CommitTicket {
        final String txnId;
        final long startTS;
        final long commitTS;
        final List<String> involvedRegions;
        final List<TxnMessages.Mutation> mutations;
        CommitRecord result;
        Throwable error;
        boolean done;

        CommitTicket(String txnId,
                     long startTS,
                     long commitTS,
                     List<String> involvedRegions,
                     List<TxnMessages.Mutation> mutations) {
            this.txnId = txnId;
            this.startTS = startTS;
            this.commitTS = commitTS;
            this.involvedRegions = involvedRegions;
            this.mutations = mutations;
        }
    }

    private RegionCommitLog(Path dir, String regionId, long lastSeq, long nextSegmentSeq) {
        this.dir = dir;
        this.regionId = regionId;
        this.lastSeq = lastSeq;
        this.nextSegmentSeq = nextSegmentSeq;
    }

    /** 打开或初始化 Region Commit Log 目录，扫描既有段推进单调 {@code lastSeq} 与 {@code segmentSeq}。 */
    public static RegionCommitLog open(Path dir, String regionId) throws IOException {
        Objects.requireNonNull(dir, "dir");
        Objects.requireNonNull(regionId, "regionId");
        Files.createDirectories(dir);
        List<Path> existing = listSegmentFiles(dir);
        long maxSegSeq = 0L;
        long maxRecordSeq = 0L;
        for (Path seg : existing) {
            long parsedSeq = parseSegmentSeq(seg.getFileName().toString());
            if (parsedSeq > maxSegSeq) {
                maxSegSeq = parsedSeq;
            }
            List<CommitRecord> records = readSegment(seg);
            for (CommitRecord r : records) {
                if (r.seq() > maxRecordSeq) {
                    maxRecordSeq = r.seq();
                }
            }
        }
        return new RegionCommitLog(dir, regionId, maxRecordSeq, maxSegSeq + 1L);
    }

    public Path directory() {
        return dir;
    }

    public String regionId() {
        return regionId;
    }

    public synchronized long lastSeq() {
        return lastSeq;
    }

    /** 当前正在写入的活跃段号（无活跃段时返回 -1）。 */
    public synchronized long activeSegmentSeq() {
        return activeChannel == null ? -1L : activeSegmentSeq;
    }

    /** 追加一条已提交事务记录并经 Leader-Follower Group Commit 批量 {@code fsync} 落盘（v7.0.1）。 */
    public CommitRecord appendCommitted(String txnId,
                                        long startTS,
                                        long commitTS,
                                        List<String> involvedRegions,
                                        List<TxnMessages.Mutation> mutations) throws IOException {
        Objects.requireNonNull(txnId, "txnId");
        List<String> effectiveRegions = (involvedRegions == null || involvedRegions.isEmpty())
                ? List.of(regionId) : List.copyOf(involvedRegions);
        List<TxnMessages.Mutation> effectiveMutations = mutations == null ? List.of() : List.copyOf(mutations);
        CommitTicket ticket = new CommitTicket(txnId, startTS, commitTS, effectiveRegions, effectiveMutations);
        synchronized (commitQueueLock) {
            if (closed) {
                throw new IOException("commit log is closed for region=" + regionId);
            }
            pendingCommits.addLast(ticket);
            while (!ticket.done && flushing) {
                try {
                    commitQueueLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("commit log append interrupted for region=" + regionId, e);
                }
            }
            if (ticket.done) {
                return unwrapTicket(ticket);
            }
            flushing = true;
        }
        List<CommitTicket> batch;
        synchronized (commitQueueLock) {
            batch = new ArrayList<>(pendingCommits.size());
            while (!pendingCommits.isEmpty()) {
                batch.add(pendingCommits.pollFirst());
            }
        }
        Throwable failure = null;
        try {
            flushCommitBatchLocked(batch);
        } catch (Throwable t) {
            failure = t;
        } finally {
            synchronized (commitQueueLock) {
                for (int i = 0; i < batch.size(); i++) {
                    CommitTicket t = batch.get(i);
                    if (failure != null) {
                        t.error = failure;
                    }
                    t.done = true;
                }
                flushing = false;
                commitQueueLock.notifyAll();
            }
        }
        return unwrapTicket(ticket);
    }

    private synchronized void flushCommitBatchLocked(List<CommitTicket> batch) throws IOException {
        if (closed) {
            throw new IOException("commit log is closed for region=" + regionId);
        }
        if (activeChannel == null) {
            openNewActiveSegment();
        }
        int n = batch.size();
        byte[][] payloads = new byte[n][];
        int[] crcs = new int[n];
        long prevLastSeq = lastSeq;
        int totalBytes = 0;
        for (int i = 0; i < n; i++) {
            CommitTicket t = batch.get(i);
            long seq = prevLastSeq + i + 1L;
            long wallMs = t.commitTS >= HLC_LOGICAL_MODULO
                    ? t.commitTS / HLC_LOGICAL_MODULO : System.currentTimeMillis();
            CommitRecord record = new CommitRecord(
                    seq, regionId, t.txnId, t.startTS, t.commitTS, wallMs,
                    t.involvedRegions, t.mutations);
            byte[] payload = encodeRecordPayload(record);
            payloads[i] = payload;
            crcs[i] = crc32(payload);
            totalBytes += 8 + payload.length;
            t.result = record;
        }
        ByteBuffer buf = ensureBatchBuffer(totalBytes);
        buf.clear();
        for (int i = 0; i < n; i++) {
            byte[] payload = payloads[i];
            buf.putInt(payload.length);
            buf.putInt(crcs[i]);
            buf.put(payload);
        }
        buf.flip();
        long prevPos = activeChannel.position();
        try {
            while (buf.hasRemaining()) {
                activeChannel.write(buf);
            }
            // ADR-0394：单次批量 write + fdatasync，严格保 TKCL v1 格式与 ENOSPC Fail-Closed
            activeChannel.force(false);
        } catch (IOException io) {
            try {
                activeChannel.truncate(prevPos);
                activeChannel.position(prevPos);
            } catch (IOException ignored) {
                // 磁盘故障路径尽力截断，不掩盖原始 I/O 异常
            }
            throw io;
        } finally {
            if (batchBuffer.capacity() > MAX_RETAINED_BATCH_BUFFER_BYTES) {
                batchBuffer = ByteBuffer.allocate(INITIAL_BATCH_BUFFER_BYTES);
            }
        }
        lastSeq = prevLastSeq + n;

        for (int i = 0; i < n; i++) {
            CommitRecord record = batch.get(i).result;
            long commitTS = record.commitTS();
            long wallMs = record.wallMillis();
            if (activeRecordCount == 0) {
                activeMinCommitTs = commitTS;
                activeMaxCommitTs = commitTS;
                activeMinWallMs = wallMs;
                activeMaxWallMs = wallMs;
            } else {
                if (commitTS < activeMinCommitTs) {
                    activeMinCommitTs = commitTS;
                }
                if (commitTS > activeMaxCommitTs) {
                    activeMaxCommitTs = commitTS;
                }
                if (wallMs < activeMinWallMs) {
                    activeMinWallMs = wallMs;
                }
                if (wallMs > activeMaxWallMs) {
                    activeMaxWallMs = wallMs;
                }
            }
            activeRecordCount++;
            activeLastSeq = record.seq();
        }
    }

    private ByteBuffer ensureBatchBuffer(int requiredBytes) {
        if (batchBuffer.capacity() < requiredBytes) {
            int nextCap = Math.max(requiredBytes, batchBuffer.capacity() * 2);
            batchBuffer = ByteBuffer.allocate(nextCap);
        }
        return batchBuffer;
    }

    private static CommitRecord unwrapTicket(CommitTicket ticket) throws IOException {
        if (ticket.error != null) {
            if (ticket.error instanceof IOException io) {
                throw io;
            }
            if (ticket.error instanceof Error err) {
                throw err;
            }
            if (ticket.error instanceof RuntimeException rt) {
                throw rt;
            }
            throw new IOException("commit log append failed", ticket.error);
        }
        return ticket.result;
    }

    /** 封口当前活跃段并返回不可变元数据（若无未封口记录返回 {@code null}）。 */
    public synchronized SealedSegment rotateAndSeal() throws IOException {
        if (activeChannel == null || activeRecordCount == 0) {
            return null;
        }
        activeChannel.force(true);
        activeChannel.close();
        Path sealedPath = activePath;
        long segSeq = activeSegmentSeq;
        int count = activeRecordCount;
        long minTs = activeMinCommitTs;
        long maxTs = activeMaxCommitTs;
        long minWall = activeMinWallMs;
        long maxWall = activeMaxWallMs;
        long segLastSeq = activeLastSeq;

        activeChannel = null;
        activePath = null;
        activeSegmentSeq = -1L;
        activeRecordCount = 0;
        activeMinCommitTs = 0L;
        activeMaxCommitTs = 0L;
        activeMinWallMs = 0L;
        activeMaxWallMs = 0L;
        activeLastSeq = 0L;

        long sizeBytes = Files.size(sealedPath);
        String sha256 = sha256FileHex(sealedPath);
        return new SealedSegment(regionId, segSeq, sealedPath, count,
                minTs, maxTs, minWall, maxWall, segLastSeq, sizeBytes, sha256);
    }

    /**
     * 启动崩溃恢复：扫描本目录全部 {@code seg-*.clog}，重放所有 {@code commitTS > minCommitTsExclusive} 的已提交记录。
     */
    public synchronized int replayAfter(long minCommitTsExclusive, MvccStorageEngine engine) throws IOException {
        Objects.requireNonNull(engine, "engine");
        int appliedTxns = 0;
        for (Path seg : listSegmentFiles(dir)) {
            List<CommitRecord> records = readSegment(seg);
            for (CommitRecord record : records) {
                if (record.commitTS() <= minCommitTsExclusive) {
                    continue;
                }
                for (TxnMessages.Mutation m : record.mutations()) {
                    WriteType wt = m.deleted() ? WriteType.DELETE : WriteType.PUT;
                    byte[] val = m.deleted() ? new byte[0] : (m.value() == null ? new byte[0] : m.value());
                    engine.putVersion(m.key(), val, record.startTS(), record.commitTS(), wt);
                }
                appliedTxns++;
            }
        }
        return appliedTxns;
    }

    /** 列出目录下所有已落盘（非当前活跃写中）的段文件。 */
    public synchronized List<Path> listSealedFiles() throws IOException {
        List<Path> all = listSegmentFiles(dir);
        List<Path> sealed = new ArrayList<>(all.size());
        for (Path p : all) {
            if (activePath != null && activePath.equals(p)) {
                continue;
            }
            sealed.add(p);
        }
        return sealed;
    }

    /** 校验并读取单个已封口段文件，生成 {@link SealedSegment} 摘要（用于重启后补传）。 */
    public static SealedSegment inspectSegment(Path file) throws IOException {
        long segSeq = parseSegmentSeq(file.getFileName().toString());
        List<CommitRecord> records = readSegment(file);
        if (records.isEmpty()) {
            return null;
        }
        String regionId = records.get(0).regionId();
        long minTs = Long.MAX_VALUE;
        long maxTs = Long.MIN_VALUE;
        long minWall = Long.MAX_VALUE;
        long maxWall = Long.MIN_VALUE;
        long maxSeq = 0L;
        for (CommitRecord r : records) {
            if (r.commitTS() < minTs) {
                minTs = r.commitTS();
            }
            if (r.commitTS() > maxTs) {
                maxTs = r.commitTS();
            }
            if (r.wallMillis() < minWall) {
                minWall = r.wallMillis();
            }
            if (r.wallMillis() > maxWall) {
                maxWall = r.wallMillis();
            }
            if (r.seq() > maxSeq) {
                maxSeq = r.seq();
            }
        }
        return new SealedSegment(regionId, segSeq, file, records.size(),
                minTs, maxTs, minWall, maxWall, maxSeq,
                Files.size(file), sha256FileHex(file));
    }

    /** 读取并逐帧 CRC32 校验段文件（单字节篡改或截断均 Fail-Closed 抛 {@link IOException}）。 */
    public static List<CommitRecord> readSegment(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return readSegment(in);
        }
    }

    /** 从任意输入流读取并逐帧 CRC32 校验 {@code TKCL v1} 提交日志段。 */
    public static List<CommitRecord> readSegment(InputStream raw) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(raw))) {
            int magic = in.readInt();
            int version = in.readInt();
            if (magic != MAGIC || version != VERSION) {
                throw new IOException("unsupported commit log header: magic="
                        + Integer.toHexString(magic) + " version=" + version);
            }
            in.readLong(); // segmentSeq
            String headerRegionId = in.readUTF();
            List<CommitRecord> records = new ArrayList<>();
            while (true) {
                int payloadLen;
                try {
                    payloadLen = in.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (payloadLen <= 0 || payloadLen > MAX_FRAME_BYTES) {
                    throw new IOException("corrupted commit log frame length: " + payloadLen);
                }
                int expectedCrc;
                byte[] payload = new byte[payloadLen];
                try {
                    expectedCrc = in.readInt();
                    in.readFully(payload);
                } catch (EOFException truncated) {
                    throw new IOException("truncated commit log frame in region=" + headerRegionId, truncated);
                }
                int actualCrc = crc32(payload);
                if (actualCrc != expectedCrc) {
                    throw new IOException("commit log frame CRC32 mismatch in region=" + headerRegionId
                            + ": expected=" + Integer.toHexString(expectedCrc)
                            + " actual=" + Integer.toHexString(actualCrc));
                }
                records.add(decodeRecordPayload(headerRegionId, payload));
            }
            return records;
        }
    }

    public static String segmentFileName(long segmentSeq) {
        return String.format("seg-%020d.clog", segmentSeq);
    }

    public static long parseSegmentSeq(String fileName) {
        if (fileName == null || !fileName.startsWith("seg-") || !fileName.endsWith(".clog")) {
            throw new IllegalArgumentException("invalid commit log file name: " + fileName);
        }
        String digits = fileName.substring(4, fileName.length() - 5);
        return Long.parseLong(digits);
    }

    static List<Path> listSegmentFiles(Path dir) throws IOException {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "seg-*.clog")) {
            for (Path p : stream) {
                if (Files.isRegularFile(p)) {
                    files.add(p);
                }
            }
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return files;
    }

    private void openNewActiveSegment() throws IOException {
        long segSeq = nextSegmentSeq++;
        Path path = dir.resolve(segmentFileName(segSeq));
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(headerBytes)) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeLong(segSeq);
            out.writeUTF(regionId);
            out.flush();
        }
        FileChannel ch = FileChannel.open(path,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING);
        try {
            ByteBuffer buf = ByteBuffer.wrap(headerBytes.toByteArray());
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        } catch (IOException ex) {
            try {
                ch.close();
            } catch (IOException ignored) {
                // 清理失败句柄
            }
            throw ex;
        }
        this.activeSegmentSeq = segSeq;
        this.activePath = path;
        this.activeChannel = ch;
        this.activeRecordCount = 0;
    }

    private static byte[] encodeRecordPayload(CommitRecord r) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeLong(r.seq());
            out.writeUTF(r.txnId());
            out.writeLong(r.startTS());
            out.writeLong(r.commitTS());
            out.writeLong(r.wallMillis());
            out.writeInt(r.involvedRegions().size());
            for (String reg : r.involvedRegions()) {
                out.writeUTF(reg);
            }
            out.writeInt(r.mutations().size());
            for (TxnMessages.Mutation m : r.mutations()) {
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
            out.flush();
        }
        return baos.toByteArray();
    }

    private static CommitRecord decodeRecordPayload(String regionId, byte[] payload) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            long seq = in.readLong();
            String txnId = in.readUTF();
            long startTS = in.readLong();
            long commitTS = in.readLong();
            long wallMillis = in.readLong();
            int regionCount = in.readInt();
            if (regionCount < 0 || regionCount > 1024) {
                throw new IOException("corrupted involvedRegions count: " + regionCount);
            }
            List<String> involved = new ArrayList<>(regionCount);
            for (int i = 0; i < regionCount; i++) {
                involved.add(in.readUTF());
            }
            int mutationCount = in.readInt();
            if (mutationCount < 0 || mutationCount > 1_000_000) {
                throw new IOException("corrupted mutation count: " + mutationCount);
            }
            List<TxnMessages.Mutation> mutations = new ArrayList<>(mutationCount);
            for (int i = 0; i < mutationCount; i++) {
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
            return new CommitRecord(seq, regionId, txnId, startTS, commitTS, wallMillis, involved, mutations);
        }
    }

    static int crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }

    static String sha256FileHex(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        byte[] buf = new byte[8192];
        try (InputStream in = new DigestInputStream(new BufferedInputStream(Files.newInputStream(file)), md)) {
            while (in.read(buf) != -1) {
                // 流式摘要计算
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    @Override
    public void close() throws IOException {
        synchronized (commitQueueLock) {
            closed = true;
            while (flushing || !pendingCommits.isEmpty()) {
                try {
                    commitQueueLock.wait(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            commitQueueLock.notifyAll();
        }
        synchronized (this) {
            closed = true;
            if (activeChannel != null) {
                try {
                    if (activeChannel.isOpen()) {
                        activeChannel.force(true);
                    }
                } finally {
                    activeChannel.close();
                    activeChannel = null;
                    activePath = null;
                }
            }
        }
    }
}
