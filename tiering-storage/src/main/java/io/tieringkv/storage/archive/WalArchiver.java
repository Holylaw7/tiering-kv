package io.tieringkv.storage.archive;

import io.tieringkv.storage.wal.WALEntry;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 不可变已封口 WAL 段连续归档器（Wave 4 K3-2，ADR-0377）：
 * <ul>
 *   <li>仅归档严格早于当前活跃段号的已封口不可变段；支持按 RPO 周期 {@code archiveTimeoutSeconds} 自动封口非空活跃段；</li>
 *   <li>归档前经 {@link WALReader} 逐条校验 CRC32C 并精准剥离 {@code preallocate=true} 预分配全零尾区，仅上传 {@code [0, logicalBytes)}；</li>
 *   <li>严格先传 {@code .log} 后传 {@code .meta.json}（提交哨兵），完成后才推进 {@link WALManager#markShardArchived(int, long)} 解锁旧段裁剪；</li>
 *   <li>构造期自动对账既有归档水位并开启 {@link WALManager#enableArchiveGuard(long[])}，防止 {@code FLUSHALL} 抢删未归档段。</li>
 * </ul>
 */
public final class WalArchiver implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WalArchiver.class);
    public static final long DEFAULT_POLL_INTERVAL_MILLIS = 5_000L;
    public static final long DEFAULT_ARCHIVE_TIMEOUT_SECONDS = 60L;
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;
    /** 存量库首次归档起步锚点（不以 .meta.json 结尾，避免干扰 PITR 段清单扫描，ADR-0403 B1-P1-5）。 */
    private static final String BASELINE_ANCHOR_FILE = "baseline.json";

    public record ArchiveRunStats(
            int segmentsArchived,
            int segmentsSkippedAlreadyPresent,
            long bytesArchived,
            int shardsRotated) {
    }

    public record StatusSnapshot(
            boolean enabled,
            boolean running,
            long totalArchivedSegments,
            long totalArchivedBytes,
            long failedAttempts,
            long lastArchiveEpochSeconds,
            String lastError,
            long minArchivedSequence) {
    }

    private final WALManager wal;
    private final ArchiveStore store;
    private final long pollIntervalMillis;
    private final long archiveTimeoutMillis;
    private final Object archiveMutex = new Object();
    private final long[] lastRotateMillis;
    private final AtomicLong totalArchivedSegments = new AtomicLong();
    private final AtomicLong totalArchivedBytes = new AtomicLong();
    private final AtomicLong failedAttempts = new AtomicLong();
    private final AtomicLong lastArchiveEpochSeconds = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile String lastError;
    private volatile ScheduledExecutorService scheduler;

    public WalArchiver(WALManager wal, ArchiveStore store) throws IOException {
        this(wal, store, DEFAULT_POLL_INTERVAL_MILLIS, DEFAULT_ARCHIVE_TIMEOUT_SECONDS);
    }

    public WalArchiver(
            WALManager wal,
            ArchiveStore store,
            long pollIntervalMillis,
            long archiveTimeoutSeconds) throws IOException {
        this.wal = Objects.requireNonNull(wal, "wal");
        this.store = Objects.requireNonNull(store, "store");
        this.pollIntervalMillis = Math.max(100L, pollIntervalMillis);
        this.archiveTimeoutMillis = archiveTimeoutSeconds <= 0L ? 0L : archiveTimeoutSeconds * 1000L;
        int shards = wal.shardCount();
        this.lastRotateMillis = new long[shards];
        long now = System.currentTimeMillis();
        for (int i = 0; i < shards; i++) {
            this.lastRotateMillis[i] = now;
        }
        long[] initialWatermarks = detectInitialArchivedWatermarks();
        wal.enableArchiveGuard(initialWatermarks);
    }

    /** 启动后台周期归档线程（幂等）。 */
    public synchronized void start() {
        if (closed.get() || scheduler != null) {
            return;
        }
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tiering-wal-archiver");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(this::runScheduledTick,
                pollIntervalMillis, pollIntervalMillis, TimeUnit.MILLISECONDS);
        this.scheduler = exec;
    }

    /**
     * 立即执行一轮已封口 WAL 段归档。
     *
     * @param forceRotateActive    是否先强制滚动当前活跃段
     * @param includeEmptyOnRotate 强制滚动时是否也封口空活跃段（用于保证全分片连续段链或捕获刚拍完快照的基准段）
     */
    public ArchiveRunStats archiveNow(boolean forceRotateActive, boolean includeEmptyOnRotate) throws IOException {
        synchronized (archiveMutex) {
            if (closed.get()) {
                return new ArchiveRunStats(0, 0, 0L, 0);
            }
            int shards = wal.shardCount();
            long now = System.currentTimeMillis();
            int rotatedCount = 0;
            try {
                for (int shardId = 0; shardId < shards; shardId++) {
                    if (forceRotateActive) {
                        if (wal.rotateShardForArchive(shardId, includeEmptyOnRotate)) {
                            rotatedCount++;
                            lastRotateMillis[shardId] = now;
                        }
                    } else if (archiveTimeoutMillis > 0L
                            && now - lastRotateMillis[shardId] >= archiveTimeoutMillis) {
                        if (wal.rotateShardForArchive(shardId, false)) {
                            rotatedCount++;
                            lastRotateMillis[shardId] = now;
                        }
                    }
                }

                int archived = 0;
                int skipped = 0;
                long bytes = 0L;
                for (int shardId = 0; shardId < shards; shardId++) {
                    List<Long> sealed = wal.listSealedSegments(shardId);
                    long expectedSeq = wal.archivedSequence(shardId) + 1L;
                    for (Long seq : sealed) {
                        if (seq < expectedSeq) {
                            skipped++;
                            continue;
                        }
                        if (seq > expectedSeq) {
                            // v6.5.1 P1-06：检测本地封口段跳号，逐段核验远端归档是否完整，遇真实缺口立即停止推进水位
                            boolean gapDetected = false;
                            while (expectedSeq < seq) {
                                String missingMetaKey = WalArchiveSegmentMeta.metaObjectKey(shardId, expectedSeq);
                                if (store.exists(missingMetaKey)) {
                                    wal.markShardArchived(shardId, expectedSeq);
                                    expectedSeq++;
                                } else {
                                    log.warn("Detected missing sealed WAL segment seq={} before seq={} on shard {}, halting archive advance",
                                            expectedSeq, seq, shardId);
                                    gapDetected = true;
                                    break;
                                }
                            }
                            if (gapDetected) {
                                break;
                            }
                        }
                        String metaKey = WalArchiveSegmentMeta.metaObjectKey(shardId, seq);
                        if (store.exists(metaKey)) {
                            wal.markShardArchived(shardId, seq);
                            expectedSeq = seq + 1L;
                            skipped++;
                            continue;
                        }
                        Path segmentPath = wal.shardSegmentPath(shardId, seq);
                        if (!Files.isRegularFile(segmentPath)) {
                            // v6.5.1 P1-06：缺失封口段时停止该分片扫描，严禁跳过缺口推进后续段归档水位
                            log.warn("Missing sealed WAL segment {} for shard {}, halting archive advance for shard",
                                    segmentPath, shardId);
                            break;
                        }
                        WalArchiveSegmentMeta meta = archiveSingleSealedSegment(shards, shardId, seq, segmentPath);
                        wal.markShardArchived(shardId, seq);
                        expectedSeq = seq + 1L;
                        archived++;
                        bytes += meta.logicalBytes();
                        totalArchivedSegments.incrementAndGet();
                        totalArchivedBytes.addAndGet(meta.logicalBytes());
                    }
                }
                if (archived > 0 || skipped > 0) {
                    lastArchiveEpochSeconds.set(System.currentTimeMillis() / 1000L);
                }
                lastError = null;
                return new ArchiveRunStats(archived, skipped, bytes, rotatedCount);
            } catch (IOException | RuntimeException ex) {
                failedAttempts.incrementAndGet();
                lastError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                throw ex;
            }
        }
    }

    public ArchiveStore store() {
        return store;
    }

    public StatusSnapshot status() {
        int shards = wal.shardCount();
        long minSeq = Long.MAX_VALUE;
        for (int i = 0; i < shards; i++) {
            minSeq = Math.min(minSeq, wal.archivedSequence(i));
        }
        return new StatusSnapshot(
                true,
                scheduler != null && !closed.get(),
                totalArchivedSegments.get(),
                totalArchivedBytes.get(),
                failedAttempts.get(),
                lastArchiveEpochSeconds.get(),
                lastError,
                minSeq == Long.MAX_VALUE ? 0L : minSeq);
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService exec;
        synchronized (this) {
            exec = this.scheduler;
            this.scheduler = null;
        }
        if (exec != null) {
            exec.shutdownNow();
            try {
                exec.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        store.close();
    }

    private void runScheduledTick() {
        if (closed.get()) {
            return;
        }
        try {
            archiveNow(false, false);
        } catch (Exception ex) {
            log.warn("Scheduled WAL archive tick failed: {}", ex.getMessage());
        }
    }

    private WalArchiveSegmentMeta archiveSingleSealedSegment(
            int shardCount, int shardId, long sequence, Path segmentPath) throws IOException {
        SegmentInspection inspection = inspectSealedSegment(segmentPath);
        String sha256 = sha256Bounded(segmentPath, inspection.logicalBytes());
        String logKey = WalArchiveSegmentMeta.logObjectKey(shardId, sequence);

        // 先流式上传不可变物理段 [0, logicalBytes)（S3 后端直走流式切片上传并支持重试）
        store.putFileSlice(logKey, segmentPath, inspection.logicalBytes(), sha256);

        // 最后上传独立元对象 .meta.json 作为提交哨兵
        WalArchiveSegmentMeta meta = new WalArchiveSegmentMeta(
                WalArchiveSegmentMeta.FORMAT_VERSION,
                shardCount,
                shardId,
                sequence,
                inspection.logicalBytes(),
                inspection.recordCount(),
                inspection.minTimestampMillis(),
                inspection.maxTimestampMillis(),
                inspection.minClearEpoch(),
                inspection.maxClearEpoch(),
                inspection.clearEpochs(),
                sha256,
                System.currentTimeMillis());
        WalArchiveMetaCodec.writeToStore(store, meta);
        return meta;
    }

    private long[] detectInitialArchivedWatermarks() throws IOException {
        int shards = wal.shardCount();
        long[] watermarks = new long[shards];
        for (int shardId = 0; shardId < shards; shardId++) {
            String prefix = WalArchiveSegmentMeta.shardPrefix(shardId);
            String baselineKey = prefix + BASELINE_ANCHOR_FILE;
            List<String> keys = store.listKeys(prefix);
            List<Long> seqs = new ArrayList<>();
            boolean hasBaselineKey = false;
            for (String key : keys) {
                if (key.equals(baselineKey)) {
                    hasBaselineKey = true;
                    continue;
                }
                if (key.endsWith(WalArchiveSegmentMeta.META_SUFFIX)) {
                    String fileName = key.substring(prefix.length());
                    String num = fileName.substring(0, fileName.length() - WalArchiveSegmentMeta.META_SUFFIX.length());
                    try {
                        seqs.add(Long.parseLong(num));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            long anchorSeq = 1L;
            if (hasBaselineKey) {
                long parsed = readBaselineSequence(baselineKey);
                if (parsed > 1L) {
                    anchorSeq = parsed;
                }
            } else if (seqs.isEmpty()) {
                // ADR-0403 B1-P1-5：存量库首次开启连续归档且远端为空时，以本地现存最小段号作为锚点起步，
                // 避免旧段已被 checkpoint 裁剪导致 expectedSeq=1 误判缺口永久停摆；
                // 远端非空且无锚点时严格保持 anchorSeq=1 兼容 v6.5.1 P1-06 缺口守卫契约。
                long minLocal = wal.minLocalSegmentSequence(shardId);
                if (minLocal > 1L) {
                    anchorSeq = minLocal;
                    writeBaselineSequence(baselineKey, anchorSeq);
                }
            }
            seqs.sort(Long::compareTo);
            long maxContiguous = anchorSeq - 1L;
            for (Long seq : seqs) {
                if (seq < anchorSeq) {
                    continue;
                }
                // 严格从 anchorSeq 起连续推进水位，缺失前序段时绝不跳跃推进（P1-06）
                if (seq == maxContiguous + 1L) {
                    maxContiguous = seq;
                } else if (seq > maxContiguous + 1L) {
                    break;
                }
            }
            watermarks[shardId] = maxContiguous;
        }
        return watermarks;
    }

    private long readBaselineSequence(String baselineKey) {
        try (InputStream in = store.openObject(baselineKey)) {
            byte[] raw = in.readAllBytes();
            if (raw.length == 0) {
                return 0L;
            }
            String text = new String(raw, StandardCharsets.UTF_8);
            int idx = text.indexOf("\"baselineSequence\"");
            if (idx < 0) {
                return 0L;
            }
            int colon = text.indexOf(':', idx);
            if (colon < 0) {
                return 0L;
            }
            int start = colon + 1;
            while (start < text.length() && !Character.isDigit(text.charAt(start))) {
                start++;
            }
            int end = start;
            while (end < text.length() && Character.isDigit(text.charAt(end))) {
                end++;
            }
            return end > start ? Long.parseLong(text.substring(start, end)) : 0L;
        } catch (Exception ex) {
            log.warn("Failed to parse WAL archive baseline anchor {}: {}", baselineKey, ex.getMessage());
            return 0L;
        }
    }

    private void writeBaselineSequence(String baselineKey, long baselineSequence) throws IOException {
        byte[] payload = ("{\"baselineSequence\":" + baselineSequence + "}\n").getBytes(StandardCharsets.UTF_8);
        String sha256;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            sha256 = HexFormat.of().formatHex(digest.digest(payload));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
        try (InputStream in = new ByteArrayInputStream(payload)) {
            store.putObject(baselineKey, in, payload.length, sha256);
        }
        log.info("Initialized WAL archive baseline anchor {} at segment seq={}", baselineKey, baselineSequence);
    }

    /** 校验封闭 WAL 段全部记录 CRC32C 并计算精确有效长度（剥离预分配全零尾区）。 */
    static SegmentInspection inspectSealedSegment(Path segmentPath) throws IOException {
        long physicalSize = Files.size(segmentPath);
        long recordCount = 0L;
        long minTs = Long.MAX_VALUE;
        long maxTs = 0L;
        TreeSet<Long> clearEpochs = new TreeSet<>();
        long logicalBytes;
        try (WALReader reader = new WALReader(segmentPath, 0L)) {
            WALEntry entry;
            while ((entry = reader.next()) != null) {
                recordCount++;
                long ts = entry.timestamp();
                if (ts < minTs) {
                    minTs = ts;
                }
                if (ts > maxTs) {
                    maxTs = ts;
                }
                if (entry.operation() == WALEntry.Operation.CLEAR_ALL) {
                    clearEpochs.add(entry.version());
                }
            }
            logicalBytes = reader.offset();
            if (!reader.reachedZeroTail() && logicalBytes < physicalSize) {
                throw new IOException("sealed WAL segment has unexpected non-zero trailing bytes at offset "
                        + logicalBytes + " / physicalSize=" + physicalSize + " (" + segmentPath + ")");
            }
        }
        long effectiveMinTs = recordCount == 0L ? 0L : minTs;
        long minClear = clearEpochs.isEmpty() ? 0L : clearEpochs.first();
        long maxClear = clearEpochs.isEmpty() ? 0L : clearEpochs.last();
        return new SegmentInspection(
                logicalBytes, recordCount, effectiveMinTs, maxTs, minClear, maxClear, List.copyOf(clearEpochs));
    }

    private static String sha256Bounded(Path file, long limitBytes) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        try (InputStream in = new BoundedFileInputStream(Files.newInputStream(file), limitBytes)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    record SegmentInspection(
            long logicalBytes,
            long recordCount,
            long minTimestampMillis,
            long maxTimestampMillis,
            long minClearEpoch,
            long maxClearEpoch,
            List<Long> clearEpochs) {
    }
}
