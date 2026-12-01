package io.tieringkv.storage.pitr;

/**
 * PITR 恢复目标定位（ADR-0377）：支持精确历史时间戳（毫秒）或最新可恢复位点。
 */
public record PitrTarget(Mode mode, long targetTimestampMillis) {

    public enum Mode {
        TIMESTAMP,
        LATEST
    }

    public PitrTarget {
        if (mode == null) {
            throw new IllegalArgumentException("mode required");
        }
        if (mode == Mode.TIMESTAMP && targetTimestampMillis <= 0L) {
            throw new IllegalArgumentException("targetTimestampMillis must be positive");
        }
    }

    public static PitrTarget atTimestamp(long epochMillis) {
        return new PitrTarget(Mode.TIMESTAMP, epochMillis);
    }

    public static PitrTarget latest() {
        return new PitrTarget(Mode.LATEST, Long.MAX_VALUE);
    }

    public long effectiveCutoffMillis() {
        return mode == Mode.LATEST ? Long.MAX_VALUE : targetTimestampMillis;
    }
}
