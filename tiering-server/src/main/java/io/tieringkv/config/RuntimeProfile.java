package io.tieringkv.config;

import io.tieringkv.storage.cold.AdaptiveCompactionRateLimiter;
import io.tieringkv.storage.cold.ColdIoOptions;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.CompactionRateLimitOptions;

import java.util.Locale;
import java.util.function.Function;

/**
 * 运行态 Profile 预设（Stage 3 / ADR-0405）：
 * <ul>
 *   <li>{@link #STANDARD}：通用默认平衡预设（{@code pread + write_scan + 64 MiB BlockCache + adaptive 8/20/128 MB/s}）；</li>
 *   <li>{@link #COMPACT}：{@code 1C1G} / 低内存紧凑预设（{@code pread + always fadvise + 32 MiB BlockCache + adaptive 8/16/64 MB/s + 4 WAL 分片 / 16 MiB 段 + 128 MiB MemTable 缺省上限}）；</li>
 *   <li>{@link #PERFORMANCE}：大内存吞吐预设（{@code pread + write_scan + 128 MiB BlockCache + adaptive 16/32/160 MB/s}）。</li>
 * </ul>
 *
 * <p>覆写优先级：{@code CLI --profile > -Dtieringkv.profile > ENV TIERING_PROFILE > STANDARD}；
 * Profile 仅作为缺省预设层，严守 {@code CLI > -D > ENV > YAML 显式键 > Profile 预设 > 内置默认值}。
 */
public enum RuntimeProfile {

    STANDARD(
            "standard",
            ColdIoOptions.ColdIoMode.PREAD,
            ColdIoOptions.ColdFadviseMode.WRITE_SCAN,
            ColdStorageEngine.DEFAULT_COMPACTION_THRESHOLD,
            CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE,
            AdaptiveCompactionRateLimiter.Policy.defaults(),
            ColdStorageEngine.DEFAULT_TOMBSTONE_COMPACTION_RATIO,
            ColdStorageEngine.DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
            64L << 20,
            16,
            64L << 20,
            1L << 30,
            16,
            4L << 20),

    COMPACT(
            "compact",
            ColdIoOptions.ColdIoMode.PREAD,
            ColdIoOptions.ColdFadviseMode.ALWAYS,
            ColdStorageEngine.DEFAULT_COMPACTION_THRESHOLD,
            CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE,
            AdaptiveCompactionRateLimiter.Policy.compact(),
            ColdStorageEngine.DEFAULT_TOMBSTONE_COMPACTION_RATIO,
            ColdStorageEngine.DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
            32L << 20,
            4,
            16L << 20,
            128L << 20,
            4,
            2L << 20),

    PERFORMANCE(
            "performance",
            ColdIoOptions.ColdIoMode.PREAD,
            ColdIoOptions.ColdFadviseMode.WRITE_SCAN,
            ColdStorageEngine.DEFAULT_COMPACTION_THRESHOLD,
            CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE,
            AdaptiveCompactionRateLimiter.Policy.performance(),
            ColdStorageEngine.DEFAULT_TOMBSTONE_COMPACTION_RATIO,
            ColdStorageEngine.DEFAULT_TOMBSTONE_COMPACTION_MIN_COUNT,
            128L << 20,
            16,
            64L << 20,
            1L << 30,
            16,
            8L << 20);

    public static final String SYSPROP_PROFILE = "tieringkv.profile";
    public static final String ENV_PROFILE = "TIERING_PROFILE";

    private final String configName;
    private final ColdIoOptions.ColdIoMode coldIoMode;
    private final ColdIoOptions.ColdFadviseMode coldFadviseMode;
    private final int compactionThreshold;
    private final CompactionRateLimitOptions.CompactionRateMode compactionRateMode;
    private final AdaptiveCompactionRateLimiter.Policy adaptiveRatePolicy;
    private final double tombstoneCompactionRatio;
    private final long tombstoneCompactionMinCount;
    private final long blockCacheMaxBytes;
    private final int walShards;
    private final long walMaxSegmentBytes;
    private final long memoryLimitBytes;
    private final int workerShardCount;
    private final long coldPendingThresholdBytes;

    RuntimeProfile(
            String configName,
            ColdIoOptions.ColdIoMode coldIoMode,
            ColdIoOptions.ColdFadviseMode coldFadviseMode,
            int compactionThreshold,
            CompactionRateLimitOptions.CompactionRateMode compactionRateMode,
            AdaptiveCompactionRateLimiter.Policy adaptiveRatePolicy,
            double tombstoneCompactionRatio,
            long tombstoneCompactionMinCount,
            long blockCacheMaxBytes,
            int walShards,
            long walMaxSegmentBytes,
            long memoryLimitBytes,
            int workerShardCount,
            long coldPendingThresholdBytes) {
        this.configName = configName;
        this.coldIoMode = coldIoMode;
        this.coldFadviseMode = coldFadviseMode;
        this.compactionThreshold = compactionThreshold;
        this.compactionRateMode = compactionRateMode;
        this.adaptiveRatePolicy = adaptiveRatePolicy;
        this.tombstoneCompactionRatio = tombstoneCompactionRatio;
        this.tombstoneCompactionMinCount = tombstoneCompactionMinCount;
        this.blockCacheMaxBytes = blockCacheMaxBytes;
        this.walShards = walShards;
        this.walMaxSegmentBytes = walMaxSegmentBytes;
        this.memoryLimitBytes = memoryLimitBytes;
        this.workerShardCount = workerShardCount;
        this.coldPendingThresholdBytes = coldPendingThresholdBytes;
    }

    public String configName() {
        return configName;
    }

    public ColdIoOptions.ColdIoMode coldIoMode() {
        return coldIoMode;
    }

    public ColdIoOptions.ColdFadviseMode coldFadviseMode() {
        return coldFadviseMode;
    }

    public int compactionThreshold() {
        return compactionThreshold;
    }

    public CompactionRateLimitOptions.CompactionRateMode compactionRateMode() {
        return compactionRateMode;
    }

    public AdaptiveCompactionRateLimiter.Policy adaptiveRatePolicy() {
        return adaptiveRatePolicy;
    }

    public double tombstoneCompactionRatio() {
        return tombstoneCompactionRatio;
    }

    public long tombstoneCompactionMinCount() {
        return tombstoneCompactionMinCount;
    }

    public long blockCacheMaxBytes() {
        return blockCacheMaxBytes;
    }

    public int walShards() {
        return walShards;
    }

    public long walMaxSegmentBytes() {
        return walMaxSegmentBytes;
    }

    public long memoryLimitBytes() {
        return memoryLimitBytes;
    }

    public int workerShardCount() {
        return workerShardCount;
    }

    public long coldPendingThresholdBytes() {
        return coldPendingThresholdBytes;
    }

    /** 严格 Fail-Closed 解析 Profile 名称。 */
    public static RuntimeProfile parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("profile must not be blank (expected standard | compact | performance)");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "standard", "default" -> STANDARD;
            case "compact", "low-memory", "low_memory" -> COMPACT;
            case "performance", "perf" -> PERFORMANCE;
            default -> throw new IllegalArgumentException(
                    "invalid runtime profile: " + raw + " (expected standard | compact | performance)");
        };
    }

    /** 解析生效 Profile：CLI --profile > JVM -Dtieringkv.profile > ENV TIERING_PROFILE > STANDARD。 */
    public static RuntimeProfile resolve(
            String cliOverride,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_PROFILE),
                envLookup == null ? null : envLookup.apply(ENV_PROFILE));
        return raw == null ? STANDARD : parse(raw);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
