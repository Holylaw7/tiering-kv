package io.tieringkv.runtime;

import io.tieringkv.storage.archive.ArchiveStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Per-Region Commit Log 异步与按需连续归档器（Wave 7B / ADR-0387）：
 * 严格遵循 <b>先流式上传 {@code seg-<20d>.clog}，后 Put-Once 写入 {@code seg-<20d>.clog.meta.json}</b> 的顺序，
 * 保证对象存储侧对尚未上传完整的段严格防脏读。
 */
public final class RegionCommitLogArchiver implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RegionCommitLogArchiver.class);
    private static final long DEFAULT_FLUSH_INTERVAL_MILLIS = 1_000L;

    public record SegmentMeta(
            String regionId,
            long segmentSeq,
            String s3Key,
            String sha256,
            long sizeBytes,
            int recordCount,
            long minCommitTs,
            long maxCommitTs,
            long minWallMs,
            long maxWallMs,
            long lastSeq) {
    }

    public record FlushResult(int archivedSegments, long maxArchivedCommitTs) {
    }

    private final RegionCommitLog commitLog;
    private final ClusterArchiveConfig archiveConfig;
    private final ArchiveStore archiveStore;
    private final long flushIntervalMillis;
    private final Set<Long> archivedSeqs = new HashSet<>();
    private final ScheduledExecutorService scheduler;
    private long totalArchivedSegments;
    private long maxArchivedCommitTs;
    private volatile boolean closed;

    public RegionCommitLogArchiver(RegionCommitLog commitLog,
                                   ClusterArchiveConfig archiveConfig,
                                   ArchiveStore archiveStore) {
        this(commitLog, archiveConfig, archiveStore, DEFAULT_FLUSH_INTERVAL_MILLIS);
    }

    public RegionCommitLogArchiver(RegionCommitLog commitLog,
                                   ClusterArchiveConfig archiveConfig,
                                   ArchiveStore archiveStore,
                                   long flushIntervalMillis) {
        this.commitLog = Objects.requireNonNull(commitLog, "commitLog");
        this.archiveConfig = Objects.requireNonNull(archiveConfig, "archiveConfig");
        this.archiveStore = Objects.requireNonNull(archiveStore, "archiveStore");
        this.flushIntervalMillis = Math.max(100L, flushIntervalMillis);
        String regionId = commitLog.regionId();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "pitr-clog-archiver-" + regionId);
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
                log.warn("Periodic commit log archive failed for region={}: {}",
                        commitLog.regionId(), ex.getMessage());
            }
        }, flushIntervalMillis, flushIntervalMillis, TimeUnit.MILLISECONDS);
    }

    /** 立即封口当前活跃段并同步上传全部未归档段（供 {@code TXN_PITR_FLUSH} 与 {@code TXN_CHECKPOINT} 调用）。 */
    public synchronized FlushResult flushAndArchiveNow() throws IOException {
        if (closed) {
            return new FlushResult(0, maxArchivedCommitTs);
        }
        int uploadedNow = 0;
        RegionCommitLog.SealedSegment freshlySealed = commitLog.rotateAndSeal();
        if (freshlySealed != null && !archivedSeqs.contains(freshlySealed.segmentSeq())) {
            uploadSegment(freshlySealed);
            uploadedNow++;
        }
        // 补传重启残留或前次上传失败的已封口本地段
        for (Path sealedFile : commitLog.listSealedFiles()) {
            long seq = RegionCommitLog.parseSegmentSeq(sealedFile.getFileName().toString());
            if (archivedSeqs.contains(seq)) {
                continue;
            }
            RegionCommitLog.SealedSegment inspected = RegionCommitLog.inspectSegment(sealedFile);
            if (inspected == null) {
                archivedSeqs.add(seq);
                continue;
            }
            uploadSegment(inspected);
            uploadedNow++;
        }
        return new FlushResult(uploadedNow, maxArchivedCommitTs);
    }

    public synchronized long totalArchivedSegments() {
        return totalArchivedSegments;
    }

    public synchronized long maxArchivedCommitTs() {
        return maxArchivedCommitTs;
    }

    private void uploadSegment(RegionCommitLog.SealedSegment seg) throws IOException {
        String walKey = ClusterArchiveConfig.regionWalPrefix(
                archiveConfig.clusterId(), seg.regionId())
                + RegionCommitLog.segmentFileName(seg.segmentSeq());
        String metaKey = walKey + ".meta.json";

        // 1. 先流式上传不可变 .clog 段文件（Put-Once 幂等）
        archiveStore.putFile(walKey, seg.path(), seg.sha256());

        // 2. 再写入 .meta.json 作为该段的提交哨兵
        SegmentMeta meta = new SegmentMeta(
                seg.regionId(), seg.segmentSeq(), walKey, seg.sha256(),
                seg.sizeBytes(), seg.recordCount(),
                seg.minCommitTs(), seg.maxCommitTs(),
                seg.minWallMs(), seg.maxWallMs(), seg.lastSeq());
        byte[] metaBytes = segmentMetaToJson(meta).getBytes(StandardCharsets.UTF_8);
        archiveStore.putObject(metaKey, new ByteArrayInputStream(metaBytes),
                metaBytes.length, ClusterSnapshotManifest.sha256Hex(metaBytes));

        archivedSeqs.add(seg.segmentSeq());
        totalArchivedSegments++;
        if (seg.maxCommitTs() > maxArchivedCommitTs) {
            maxArchivedCommitTs = seg.maxCommitTs();
        }
    }

    public static String segmentMetaToJson(SegmentMeta meta) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n");
        sb.append("  \"regionId\": \"").append(escape(meta.regionId())).append("\",\n");
        sb.append("  \"segmentSeq\": ").append(meta.segmentSeq()).append(",\n");
        sb.append("  \"s3Key\": \"").append(escape(meta.s3Key())).append("\",\n");
        sb.append("  \"sha256\": \"").append(escape(meta.sha256())).append("\",\n");
        sb.append("  \"sizeBytes\": ").append(meta.sizeBytes()).append(",\n");
        sb.append("  \"recordCount\": ").append(meta.recordCount()).append(",\n");
        sb.append("  \"minCommitTs\": ").append(meta.minCommitTs()).append(",\n");
        sb.append("  \"maxCommitTs\": ").append(meta.maxCommitTs()).append(",\n");
        sb.append("  \"minWallMs\": ").append(meta.minWallMs()).append(",\n");
        sb.append("  \"maxWallMs\": ").append(meta.maxWallMs()).append(",\n");
        sb.append("  \"lastSeq\": ").append(meta.lastSeq()).append('\n');
        sb.append("}\n");
        return sb.toString();
    }

    public static SegmentMeta segmentMetaFromJson(String json) {
        Map<String, String> m = parseFlatJson(json);
        return new SegmentMeta(
                req(m, "regionId"),
                Long.parseLong(req(m, "segmentSeq")),
                req(m, "s3Key"),
                req(m, "sha256"),
                Long.parseLong(req(m, "sizeBytes")),
                Integer.parseInt(req(m, "recordCount")),
                Long.parseLong(req(m, "minCommitTs")),
                Long.parseLong(req(m, "maxCommitTs")),
                Long.parseLong(req(m, "minWallMs")),
                Long.parseLong(req(m, "maxWallMs")),
                Long.parseLong(req(m, "lastSeq")));
    }

    static Map<String, String> parseFlatJson(String obj) {
        Map<String, String> map = new LinkedHashMap<>();
        int len = obj.length();
        int i = 0;
        while (i < len) {
            int kStart = obj.indexOf('"', i);
            if (kStart < 0) {
                break;
            }
            StringBuilder keyBuf = new StringBuilder();
            int kEnd = readJsonString(obj, kStart + 1, keyBuf);
            int colon = obj.indexOf(':', kEnd);
            if (colon < 0) {
                break;
            }
            int vPos = colon + 1;
            while (vPos < len && Character.isWhitespace(obj.charAt(vPos))) {
                vPos++;
            }
            if (vPos >= len) {
                break;
            }
            if (obj.charAt(vPos) == '"') {
                StringBuilder valBuf = new StringBuilder();
                int vEnd = readJsonString(obj, vPos + 1, valBuf);
                map.put(keyBuf.toString(), valBuf.toString());
                i = vEnd;
            } else {
                int vEnd = vPos;
                while (vEnd < len && obj.charAt(vEnd) != ',' && obj.charAt(vEnd) != '}'
                        && !Character.isWhitespace(obj.charAt(vEnd))) {
                    vEnd++;
                }
                map.put(keyBuf.toString(), obj.substring(vPos, vEnd));
                i = vEnd;
            }
        }
        return map;
    }

    private static int readJsonString(String src, int pos, StringBuilder out) {
        int i = pos;
        while (i < src.length()) {
            char c = src.charAt(i++);
            if (c == '\\' && i < src.length()) {
                out.append(src.charAt(i++));
            } else if (c == '"') {
                return i;
            } else {
                out.append(c);
            }
        }
        throw new IllegalArgumentException("unterminated json string");
    }

    private static String req(Map<String, String> map, String key) {
        String v = map.get(key);
        if (v == null) {
            throw new IllegalArgumentException("segment meta missing field: " + key);
        }
        return v;
    }

    private static String escape(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    @Override
    public void close() {
        closed = true;
        scheduler.shutdownNow();
    }
}
