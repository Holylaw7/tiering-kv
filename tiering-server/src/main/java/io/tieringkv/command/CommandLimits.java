package io.tieringkv.command;

/**
 * 命令层可配置安全上限（ADR-0404 权衡 4 + v7.3.3 收口面 1，优先级 JVM -D > ENV > 默认值）。
 */
public final class CommandLimits {

    public static final String SYSPROP_MAX_STRING_BYTES = "tieringkv.limits.max-string-bytes";
    public static final String ENV_MAX_STRING_BYTES = "TIERING_LIMITS_MAX_STRING_BYTES";
    public static final String SYSPROP_MAX_RANDOM_COUNT = "tieringkv.limits.max-random-count";
    public static final String ENV_MAX_RANDOM_COUNT = "TIERING_LIMITS_MAX_RANDOM_COUNT";
    public static final String SYSPROP_MAX_SCAN_COUNT = "tieringkv.limits.max-scan-count";
    public static final String ENV_MAX_SCAN_COUNT = "TIERING_LIMITS_MAX_SCAN_COUNT";
    public static final String SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES =
            "tieringkv.limits.max-multi-bulk-response-bytes";
    public static final String ENV_MAX_MULTI_BULK_RESPONSE_BYTES =
            "TIERING_LIMITS_MAX_MULTI_BULK_RESPONSE_BYTES";

    public static final int DEFAULT_MAX_STRING_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_RANDOM_COUNT = 4_096;
    public static final int DEFAULT_MAX_SCAN_COUNT = 10_000;
    /** 多值读命令（MGET/HMGET/JSON.GET 等）编码前保守响应字节预算上限（默认 32 MiB，防重复键放大 OOM）。 */
    public static final long DEFAULT_MAX_MULTI_BULK_RESPONSE_BYTES = 32L * 1024 * 1024;
    public static final String MULTI_BULK_RESPONSE_LIMIT_ERROR = "ERR response size limit exceeded";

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

    public static long maxMultiBulkResponseBytes() {
        return resolveLong(SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES, ENV_MAX_MULTI_BULK_RESPONSE_BYTES,
                DEFAULT_MAX_MULTI_BULK_RESPONSE_BYTES, 64L * 1024, Integer.MAX_VALUE);
    }

    private static int resolveInt(String propKey,
                                  String envKey,
                                  int defaultValue,
                                  int minValue,
                                  int maxValue) {
        return (int) resolveLong(propKey, envKey, defaultValue, minValue, maxValue);
    }

    private static long resolveLong(String propKey,
                                    String envKey,
                                    long defaultValue,
                                    long minValue,
                                    long maxValue) {
        String raw = System.getProperty(propKey);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(envKey);
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= minValue && parsed <= maxValue) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认
            }
        }
        return defaultValue;
    }
}
