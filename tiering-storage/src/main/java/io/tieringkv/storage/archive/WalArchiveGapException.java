package io.tieringkv.storage.archive;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

/**
 * WAL 归档链断链异常（ADR-0377）：任意分片缺失基线起段或中间序号段时 Fail-Closed 抛出，列出全部精确缺口。
 */
public final class WalArchiveGapException extends IOException {

    public record GapDetail(int shardId, long fromSequence, long toSequence, String reason) {
    }

    private final List<GapDetail> gaps;

    public WalArchiveGapException(List<GapDetail> gaps) {
        super(formatMessage(gaps));
        this.gaps = gaps == null ? List.of() : List.copyOf(gaps);
    }

    public List<GapDetail> gaps() {
        return gaps;
    }

    private static String formatMessage(List<GapDetail> gaps) {
        if (gaps == null || gaps.isEmpty()) {
            return "WAL archive continuity gap detected";
        }
        String summary = gaps.stream()
                .map(g -> "shard-" + g.shardId() + "[" + g.fromSequence() + ".." + g.toSequence()
                        + ":" + g.reason() + "]")
                .collect(Collectors.joining(", "));
        return "WAL archive continuity gap detected: " + summary;
    }
}
