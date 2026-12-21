package io.tieringkv.command;

/**
 * 命令层可配置安全上限（ADR-0404 权衡 4，优先级 JVM -D > ENV > 默认值）。
 */
public final class CommandLimits {

    public static final String SYSPROP_MAX_STRING_BYTES = "tieringkv.limits.max-string-bytes";
    public static final String ENV_MAX_STRING_BYTES = "TIERING_LIMITS_MAX_STRING_BYTES";
    public static final String SYSPROP_MAX_RANDOM_COUNT = "tieringkv.limits.max-random-count";
    public static final String ENV_MAX_RANDOM_COUNT = "TIERING_LIMITS_MAX_RANDOM_COUNT";
    public static final String SYSPROP_MAX_SCAN_COUNT = "tieringkv.limits.max-scan-count";
    public static final String ENV_MAX_SCAN_COUNT = "TIERING_LIMITS_MAX_SCAN_COUNT";

    public static final int DEFAULT_MAX_STRING_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_RANDOM_COUNT = 4_096;
    public static final int DEFAULT_MAX_SCAN_COUNT = 10_000;

    private CommandLimits() {
    }

    public static int maxStringBytes() {
        return resolveInt(SYSPROP_MAX_STRING_BYTES, ENV_MAX_STRING_BYTES,
                DEFAULT_MAX_STRING_BYTES, 1024, Integer.MAX_VALUE - 8);
    }

    public static int maxRandomCount() {
        return resolveInt(SYSPROP_MAX_RANDOM_COUNT, ENV_MAX_RANDOM_COUNT,
                DEFAULT_MAX_RANDOM_COUNT, 1, 1_000_000);
    }

    public static int maxScanCount() {
        return resolveInt(SYSPROP_MAX_SCAN_COUNT, ENV_MAX_SCAN_COUNT,
                DEFAULT_MAX_SCAN_COUNT, 1, 1_000_000);
    }

    private static int resolveInt(String propKey,
                                  String envKey,
                                  int defaultValue,
                                  int minValue,
                                  int maxValue) {
        String raw = System.getProperty(propKey);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(envKey);
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= minValue && parsed <= maxValue) {
                    return (int) parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认
            }
        }
        return defaultValue;
    }
}
