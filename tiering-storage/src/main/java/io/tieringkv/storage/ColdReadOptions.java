package io.tieringkv.storage;

import java.util.function.Function;

/**
 * 冷读零拷贝直写响应缓冲 Kill Switch 解析（Wave 11C / ADR-0401）：
 * 严格遵循统一覆写优先级 {@code 显式编程构造 > CLI > JVM -D > ENV > YAML > 默认 true}。
 */
public final class ColdReadOptions {

    public static final String SYSPROP_COLD_ZERO_COPY = "tieringkv.storage.cold-zero-copy";
    public static final String ENV_COLD_ZERO_COPY = "TIERING_COLD_ZERO_COPY";

    private ColdReadOptions() {
    }

    /** 解析全局默认开关：JVM -D > ENV > 默认 true。 */
    public static boolean resolveColdZeroCopyEnabled() {
        return resolveColdZeroCopyEnabled(null, null, System::getProperty, System::getenv);
    }

    /** 完整优先级解析：CLI > JVM -D > ENV > YAML > 默认 true。 */
    public static boolean resolveColdZeroCopyEnabled(
            String cliOverride,
            Boolean yamlOverride,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_COLD_ZERO_COPY),
                envLookup == null ? null : envLookup.apply(ENV_COLD_ZERO_COPY));
        if (raw != null) {
            return !"false".equalsIgnoreCase(raw) && !"0".equals(raw);
        }
        return yamlOverride == null || yamlOverride;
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
