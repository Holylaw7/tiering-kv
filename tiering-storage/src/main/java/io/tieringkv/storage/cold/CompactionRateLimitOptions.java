package io.tieringkv.storage.cold;

import java.util.function.Function;

/**
 * 后台 Compaction 写入限速配置解析（Wave 11D / ADR-0402）。
 *
 * <p>严格覆写优先级：
 * {@code 显式编程构造参数 > CLI (--compaction-rate-limit-mbps) > JVM -D > ENV > YAML > 默认 0（不限速）}；
 * 对负数、{@code NaN}、{@code Infinity} 与非法数字字符串执行严格 Fail-Closed 校验。
 */
public final class CompactionRateLimitOptions {

    public static final String SYSPROP_COMPACTION_RATE_LIMIT_MBPS =
            "tieringkv.storage.compaction-rate-limit-mbps";
    public static final String ENV_COMPACTION_RATE_LIMIT_MBPS =
            "TIERING_COMPACTION_RATE_LIMIT_MBPS";
    public static final double DEFAULT_RATE_LIMIT_MBPS = 0.0;
    /** 合理上限（1 TiB/s），防止 double -> long 字节转换溢出。 */
    public static final double MAX_RATE_LIMIT_MBPS = 1_048_576.0;

    private CompactionRateLimitOptions() {
    }

    /** 解析全局默认（JVM -D > ENV > 默认 0）。 */
    public static double resolveDefaultMbps() {
        return resolveMbps(null, null, System::getProperty, System::getenv);
    }

    /** 完整 5 级优先级解析（CLI > JVM -D > ENV > YAML > 默认 0）。 */
    public static double resolveMbps(
            String cliOverride,
            Double yamlOverride,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_COMPACTION_RATE_LIMIT_MBPS),
                envLookup == null ? null : envLookup.apply(ENV_COMPACTION_RATE_LIMIT_MBPS));
        if (raw != null) {
            return parseMbps(raw);
        }
        if (yamlOverride != null) {
            return validateMbps(yamlOverride);
        }
        return DEFAULT_RATE_LIMIT_MBPS;
    }

    /** 解析字符串形式 MB/s（严格 Fail-Closed）。 */
    public static double parseMbps(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("compaction rate limit mbps must not be blank");
        }
        final double parsed;
        try {
            parsed = Double.parseDouble(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(
                    "invalid storage.compaction-rate-limit-mbps: " + raw, ex);
        }
        return validateMbps(parsed);
    }

    /** 校验 MB/s 数值合法性（0 表示不限速；负数/NaN/Infinity/超上限均拒绝）。 */
    public static double validateMbps(double mbps) {
        if (!Double.isFinite(mbps) || mbps < 0.0 || mbps > MAX_RATE_LIMIT_MBPS) {
            throw new IllegalArgumentException(
                    "storage.compaction-rate-limit-mbps must be finite in [0, "
                            + MAX_RATE_LIMIT_MBPS + "], got: " + mbps);
        }
        return mbps == 0.0 ? 0.0 : mbps;
    }

    /** 将 MB/s 转为每秒字节数（0 返回 0 表示不限速；任意正数至少为 1 B/s）。 */
    public static long mbpsToBytesPerSec(double mbps) {
        double valid = validateMbps(mbps);
        if (valid == 0.0) {
            return 0L;
        }
        return Math.max(1L, Math.round(valid * 1024.0 * 1024.0));
    }

    private static String firstNonBlank(String a, String b, String c) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        if (c != null && !c.isBlank()) {
            return c.trim();
        }
        return null;
    }
}
