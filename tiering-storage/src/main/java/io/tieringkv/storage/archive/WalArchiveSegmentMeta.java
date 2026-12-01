package io.tieringkv.storage.archive;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 不可变已封口 WAL 段归档元数据（ADR-0377）：
 * 伴随对象 {@code wal/shard-XX/%06d.meta.json} 在物理段 {@code .log} 上传完成后最后写入，作为提交哨兵。
 */
public record WalArchiveSegmentMeta(
        int formatVersion,
        int shardCount,
        int shardId,
        long sequence,
        long logicalBytes,
        long recordCount,
        long minTimestampMillis,
        long maxTimestampMillis,
        long minClearEpoch,
        long maxClearEpoch,
        List<Long> clearEpochs,
        String sha256,
        long archivedAtEpochMillis) {

    public static final int FORMAT_VERSION = 1;
    public static final String WAL_PREFIX = "wal/";
    public static final String LOG_SUFFIX = ".log";
    public static final String META_SUFFIX = ".meta.json";

    public WalArchiveSegmentMeta {
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be >= 1");
        }
        if (shardId < 0 || shardId >= shardCount) {
            throw new IllegalArgumentException("invalid shardId " + shardId);
        }
        if (sequence < 1L) {
            throw new IllegalArgumentException("sequence must be >= 1");
        }
        if (logicalBytes < 0L || recordCount < 0L) {
            throw new IllegalArgumentException("logicalBytes and recordCount must be >= 0");
        }
        clearEpochs = clearEpochs == null ? List.of() : List.copyOf(clearEpochs);
        Objects.requireNonNull(sha256, "sha256");
    }

    public static String shardPrefix(int shardId) {
        return String.format(Locale.ROOT, "%sshard-%02d/", WAL_PREFIX, shardId);
    }

    public static String logObjectKey(int shardId, long sequence) {
        return String.format(Locale.ROOT, "%sshard-%02d/%06d%s", WAL_PREFIX, shardId, sequence, LOG_SUFFIX);
    }

    public static String metaObjectKey(int shardId, long sequence) {
        return String.format(Locale.ROOT, "%sshard-%02d/%06d%s", WAL_PREFIX, shardId, sequence, META_SUFFIX);
    }

    public String logObjectKey() {
        return logObjectKey(shardId, sequence);
    }

    public String metaObjectKey() {
        return metaObjectKey(shardId, sequence);
    }
}
