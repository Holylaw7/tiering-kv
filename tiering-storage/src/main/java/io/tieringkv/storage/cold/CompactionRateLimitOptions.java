package io.tieringkv.storage.cold;

import java.util.Locale;
import java.util.function.Function;

/**
 * 后台 Compaction 写入限速与自适应模式配置解析（Wave 11D ADR-0402 + Stage 3 ADR-0405）。
 *
 * <p>严格覆写优先级：
 * {@code 显式编程构造参数 > CLI > JVM -D > ENV > YAML > Profile 默认 > 全局默认}；
 * 对负数、{@code NaN}、{@code Infinity} 与非法字符串执行严格 Fail-Closed 校验。
 */
public final class CompactionRateLimitOptions {

    public static final String SYSPROP_COMPACTION_RATE_LIMIT_MBPS =
            "tieringkv.storage.compaction-rate-limit-mbps";
    public static final String ENV_COMPACTION_RATE_LIMIT_MBPS =
            "TIERING_COMPACTION_RATE_LIMIT_MBPS";
    public static final String SYSPROP_COMPACTION_RATE_MODE =
            "tieringkv.storage.compaction-rate-mode";
    public static final String ENV_COMPACTION_RATE_MODE =
            "TIERING_COMPACTION_RATE_MODE";
    public static final double DEFAULT_RATE_LIMIT_MBPS = 0.0;
    /** 合理上限（1 TiB/s），防止 double -> long 字节转换溢出。 */
    public static final double MAX_RATE_LIMIT_MBPS = 1_048_576.0;

    public enum CompactionRateMode {
        ADAPTIVE("adaptive"),
        STATIC("static"),
        OFF("off");

        private final String configName;

        CompactionRateMode(String configName) {
            this.configName = configName;
        }

        public String configName() {
            return configName;
        }

        public static CompactionRateMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("storage.compaction-rate-mode must not be blank");
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            return switch (norm) {
                case "adaptive", "auto" -> ADAPTIVE;
                case "static", "fixed" -> STATIC;
                case "off", "none", "disabled", "false", "0" -> OFF;
                default -> throw new IllegalArgumentException(
                        "invalid storage.compaction-rate-mode: " + raw + " (expected adaptive | static | off)");
            };
        }
    }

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

    /**
     * 解析 Compaction 限速模式（ADR-0405 权衡 3 选项 1）：
     * <ol>
     *   <li>若 CLI / {@code -D} / ENV / YAML 显式指定模式，直接解析生效；</li>
     *   <li>否则若显式配置了正数 {@code compaction-rate-limit-mbps > 0}，自动按 {@link CompactionRateMode#STATIC}
     *       运行以 100% 兼容 Wave 11D 固定限速语义；</li>
     *   <li>否则采用 {@code profileDefault}（缺省为 {@link CompactionRateMode#ADAPTIVE}）。</li>
     * </ol>
     */
    public static CompactionRateMode resolveMode(
            String cliOverride,
            String yamlOverride,
            CompactionRateMode profileDefault,
            double resolvedStaticMbps,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_COMPACTION_RATE_MODE),
                envLookup == null ? null : envLookup.apply(ENV_COMPACTION_RATE_MODE),
                yamlOverride);
        if (raw != null) {
            return CompactionRateMode.parse(raw);
        }
        if (resolvedStaticMbps > 0.0) {
            return CompactionRateMode.STATIC;
        }
        return profileDefault == null ? CompactionRateMode.ADAPTIVE : profileDefault;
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

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
