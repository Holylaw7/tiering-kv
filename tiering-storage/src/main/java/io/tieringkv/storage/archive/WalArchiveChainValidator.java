package io.tieringkv.storage.archive;

import io.tieringkv.storage.snapshot.SnapshotManifest;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 多分片 WAL 归档链严格连续性与完整性校验器（ADR-0377）：
 * <ul>
 *   <li>拒绝目标时间早于基线快照创建时刻；</li>
 *   <li>校验全部分片拓扑一致、基线起始段存在且逻辑长度覆盖 {@code baseOffset}；</li>
 *   <li>校验每分片段序号严格连续无空洞（任意分片缺任意一段抛 {@link WalArchiveGapException}，绝不静默跳过）；</li>
 *   <li>校验每段物理对象存在、字节长度精确匹配且流式 SHA-256 与 {@code .meta.json} 一致。</li>
 * </ul>
 */
public final class WalArchiveChainValidator {

    private static final int STREAM_BUFFER_BYTES = 64 * 1024;

    private WalArchiveChainValidator() {
    }

    public record ValidatedShardChain(
            int shardId,
            long baseSequence,
            long baseOffset,
            List<WalArchiveSegmentMeta> segments) {
        public ValidatedShardChain {
            segments = segments == null ? List.of() : List.copyOf(segments);
        }
    }

    public record ValidatedArchiveChain(
            int shardCount,
            List<ValidatedShardChain> shards,
            long totalSegmentsValidated,
            long totalBytesValidated) {
        public ValidatedArchiveChain {
            shards = shards == null ? List.of() : List.copyOf(shards);
        }
    }

    /**
     * 校验自基线快照至目标截止时间（{@code Long.MAX_VALUE} 表示 {@code LATEST}）的全分片归档链。
     */
    public static ValidatedArchiveChain validate(
            ArchiveStore store,
            SnapshotManifest baseManifest,
            long targetCutoffMillis) throws IOException {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(baseManifest, "baseManifest");

        int shardCount = baseManifest.walShardCount();
        if (shardCount < 1 || baseManifest.walPositions().size() != shardCount) {
            throw new IOException("INVALID_BASE_SNAPSHOT_WAL_POSITIONS: shardCount=" + shardCount
                    + ", positions=" + baseManifest.walPositions().size());
        }
        if (targetCutoffMillis != Long.MAX_VALUE && targetCutoffMillis < baseManifest.createdAtEpochMillis()) {
            throw new IOException("TARGET_BEFORE_BASE_SNAPSHOT: targetTimestampMillis=" + targetCutoffMillis
                    + " < baseSnapshot.createdAtEpochMillis=" + baseManifest.createdAtEpochMillis());
        }

        // 目标时刻与基线快照创建时间完全相等时，无需重放任何 WAL 段
        if (targetCutoffMillis == baseManifest.createdAtEpochMillis()) {
            List<ValidatedShardChain> empty = new ArrayList<>(shardCount);
            for (int i = 0; i < shardCount; i++) {
                SnapshotManifest.WalShardPosition pos = baseManifest.walPositions().get(i);
                empty.add(new ValidatedShardChain(i, pos.sequence(), pos.offset(), List.of()));
            }
            return new ValidatedArchiveChain(shardCount, empty, 0L, 0L);
        }

        List<WalArchiveGapException.GapDetail> gaps = new ArrayList<>();
        List<ValidatedShardChain> shardChains = new ArrayList<>(shardCount);
        List<Integer> idleShardIds = new ArrayList<>();
        boolean anyShardCrossedClearEpoch = false;

        for (int shardId = 0; shardId < shardCount; shardId++) {
            SnapshotManifest.WalShardPosition basePos = baseManifest.walPositions().get(shardId);
            long baseSeq = basePos.sequence();
            long baseOffset = basePos.offset();

            TreeMap<Long, WalArchiveSegmentMeta> bySeq = loadShardMetas(store, shardId, shardCount);
            WalArchiveSegmentMeta baseMeta = bySeq.get(baseSeq);
            if (baseMeta == null) {
                // v6.5.1 P0-03：仅当基线偏移为 0、归档仓自 baseSeq 起无任何后续元对象且无孤儿 .log 对象时，
                // 才视为合法空闲分片（避免要求 WalArchiver 上传空段，同时拦截删除 .meta.json 的篡改场景）
                boolean hasOrphanLog = store.exists(WalArchiveSegmentMeta.logObjectKey(shardId, baseSeq));
                if (baseOffset == 0L && bySeq.tailMap(baseSeq, true).isEmpty() && !hasOrphanLog) {
                    idleShardIds.add(shardId);
                    shardChains.add(new ValidatedShardChain(shardId, baseSeq, 0L, List.of()));
                    continue;
                }
                gaps.add(new WalArchiveGapException.GapDetail(shardId, baseSeq, baseSeq, "MISSING_BASE_SEGMENT"));
                continue;
            }
            if (baseMeta.logicalBytes() < baseOffset) {
                throw new IOException("TRUNCATED_BASE_SEGMENT: shard-" + shardId + " seq=" + baseSeq
                        + " logicalBytes=" + baseMeta.logicalBytes() + " < baseOffset=" + baseOffset);
            }

            List<WalArchiveSegmentMeta> selected = new ArrayList<>();
            long expectedSeq = baseSeq;
            for (Map.Entry<Long, WalArchiveSegmentMeta> entry : bySeq.tailMap(baseSeq, true).entrySet()) {
                long seq = entry.getKey();
                WalArchiveSegmentMeta meta = entry.getValue();
                if (seq > expectedSeq) {
                    gaps.add(new WalArchiveGapException.GapDetail(
                            shardId, expectedSeq, seq - 1L, "MISSING_SEGMENT_SEQUENCE"));
                    expectedSeq = seq;
                }
                if (targetCutoffMillis != Long.MAX_VALUE
                        && seq > baseSeq
                        && meta.recordCount() > 0L
                        && meta.minTimestampMillis() > targetCutoffMillis) {
                    // 已越过目标时间点且此前无任何空洞，可提前结束该分片选取
                    break;
                }
                if (meta.maxClearEpoch() > baseManifest.clearEpoch()) {
                    anyShardCrossedClearEpoch = true;
                }
                selected.add(meta);
                expectedSeq = seq + 1L;
            }
            shardChains.add(new ValidatedShardChain(shardId, baseSeq, baseOffset, selected));
        }

        // 若窗口内其他分片已出现更高 clearEpoch（全分片 FLUSHALL 屏障），则不存在合法空闲分片
        if (anyShardCrossedClearEpoch && !idleShardIds.isEmpty()) {
            for (int idleShard : idleShardIds) {
                SnapshotManifest.WalShardPosition basePos = baseManifest.walPositions().get(idleShard);
                gaps.add(new WalArchiveGapException.GapDetail(
                        idleShard, basePos.sequence(), basePos.sequence(), "MISSING_BASE_SEGMENT"));
            }
        }

        if (!gaps.isEmpty()) {
            throw new WalArchiveGapException(gaps);
        }

        // 先验全量校验每一段物理对象的长度与 SHA-256，任一损坏即 Fail-Closed 拒绝
        long totalSegments = 0L;
        long totalBytes = 0L;
        for (ValidatedShardChain shardChain : shardChains) {
            for (WalArchiveSegmentMeta meta : shardChain.segments()) {
                verifySegmentObjectChecksum(store, meta);
                totalSegments++;
                totalBytes += meta.logicalBytes();
            }
        }
        return new ValidatedArchiveChain(shardCount, shardChains, totalSegments, totalBytes);
    }

    private static TreeMap<Long, WalArchiveSegmentMeta> loadShardMetas(
            ArchiveStore store, int shardId, int expectedShardCount) throws IOException {
        String prefix = WalArchiveSegmentMeta.shardPrefix(shardId);
        List<String> keys = store.listKeys(prefix);
        TreeMap<Long, WalArchiveSegmentMeta> bySeq = new TreeMap<>();
        for (String key : keys) {
            if (!key.endsWith(WalArchiveSegmentMeta.META_SUFFIX)) {
                continue;
            }
            WalArchiveSegmentMeta meta = WalArchiveMetaCodec.readFromStore(store, key);
            if (meta.shardCount() != expectedShardCount || meta.shardId() != shardId) {
                throw new IOException("SHARD_COUNT_MISMATCH: key=" + key
                        + " expected shardCount=" + expectedShardCount + "/shardId=" + shardId
                        + " got shardCount=" + meta.shardCount() + "/shardId=" + meta.shardId());
            }
            bySeq.put(meta.sequence(), meta);
        }
        return bySeq;
    }

    private static void verifySegmentObjectChecksum(ArchiveStore store, WalArchiveSegmentMeta meta)
            throws IOException {
        String logKey = meta.logObjectKey();
        if (!store.exists(logKey)) {
            throw new WalArchiveGapException(List.of(new WalArchiveGapException.GapDetail(
                    meta.shardId(), meta.sequence(), meta.sequence(), "MISSING_LOG_OBJECT")));
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        long actualBytes = 0L;
        try (InputStream in = store.openObject(logKey)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
                actualBytes += n;
            }
        }
        if (actualBytes != meta.logicalBytes()) {
            throw new IOException("SEGMENT_SIZE_MISMATCH: " + logKey
                    + " expected=" + meta.logicalBytes() + " actual=" + actualBytes);
        }
        String actualSha = HexFormat.of().formatHex(digest.digest());
        if (!actualSha.equalsIgnoreCase(meta.sha256())) {
            throw new IOException("SEGMENT_CHECKSUM_MISMATCH: " + logKey
                    + " expected=" + meta.sha256() + " actual=" + actualSha);
        }
    }
}
