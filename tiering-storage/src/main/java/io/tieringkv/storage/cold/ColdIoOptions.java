package io.tieringkv.storage.cold;

import java.util.Locale;
import java.util.function.Function;

/**
 * 冷盘 I/O 模式与 Linux {@code posix_fadvise} 页缓存提示配置解析（Stage 3 / ADR-0405）。
 *
 * <p>严格覆写优先级：
 * {@code 显式编程构造参数 > CLI > JVM -D > ENV > YAML > Profile 预设 > 全局默认 (pread / write_scan)}；
 * 非法枚举字符串严格 Fail-Closed 抛出 {@link IllegalArgumentException}。
 */
public final class ColdIoOptions {

    public static final String SYSPROP_COLD_IO_MODE = "tieringkv.storage.cold-io-mode";
    public static final String ENV_COLD_IO_MODE = "TIERING_COLD_IO_MODE";
    public static final String SYSPROP_COLD_FADVISE = "tieringkv.storage.cold-fadvise";
    public static final String ENV_COLD_FADVISE = "TIERING_COLD_FADVISE";

    public enum ColdIoMode {
        PREAD("pread"),
        MMAP("mmap");

        private final String configName;

        ColdIoMode(String configName) {
            this.configName = configName;
        }

        public String configName() {
            return configName;
        }

        public static ColdIoMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("storage.cold-io-mode must not be blank");
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            return switch (norm) {
                case "pread", "filechannel", "file_channel" -> PREAD;
                case "mmap" -> MMAP;
                default -> throw new IllegalArgumentException(
                        "invalid storage.cold-io-mode: " + raw + " (expected pread | mmap)");
            };
        }
    }

    public enum ColdFadviseMode {
        OFF("off"),
        WRITE_SCAN("write_scan"),
        ALWAYS("always");

        private final String configName;

        ColdFadviseMode(String configName) {
            this.configName = configName;
        }

        public String configName() {
            return configName;
        }

        public static ColdFadviseMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("storage.cold-fadvise must not be blank");
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            return switch (norm) {
                case "off", "none", "false", "0" -> OFF;
                case "write_scan", "write-scan", "writescan" -> WRITE_SCAN;
                case "always", "all", "true", "1" -> ALWAYS;
                default -> throw new IllegalArgumentException(
                        "invalid storage.cold-fadvise: " + raw + " (expected off | write_scan | always)");
            };
        }
    }

    private ColdIoOptions() {
    }

    /** 解析默认冷盘 I/O 模式（JVM -D > ENV > 默认 PREAD）。 */
    public static ColdIoMode resolveDefaultIoMode() {
        return resolveIoMode(null, null, ColdIoMode.PREAD, System::getProperty, System::getenv);
    }

    /** 完整 6 级优先级解析：CLI > JVM -D > ENV > YAML > Profile 默认 > 全局默认 PREAD。 */
    public static ColdIoMode resolveIoMode(
            String cliOverride,
            String yamlOverride,
            ColdIoMode profileDefault,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_COLD_IO_MODE),
                envLookup == null ? null : envLookup.apply(ENV_COLD_IO_MODE),
                yamlOverride);
        if (raw != null) {
            return ColdIoMode.parse(raw);
        }
        return profileDefault == null ? ColdIoMode.PREAD : profileDefault;
    }

    /** 解析默认页缓存提示策略（JVM -D > ENV > 默认 WRITE_SCAN）。 */
    public static ColdFadviseMode resolveDefaultFadviseMode() {
        return resolveFadviseMode(null, null, ColdFadviseMode.WRITE_SCAN, System::getProperty, System::getenv);
    }

    /** 完整 6 级优先级解析：CLI > JVM -D > ENV > YAML > Profile 默认 > 全局默认 WRITE_SCAN。 */
    public static ColdFadviseMode resolveFadviseMode(
            String cliOverride,
            String yamlOverride,
            ColdFadviseMode profileDefault,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_COLD_FADVISE),
                envLookup == null ? null : envLookup.apply(ENV_COLD_FADVISE),
                yamlOverride);
        if (raw != null) {
            return ColdFadviseMode.parse(raw);
        }
        return profileDefault == null ? ColdFadviseMode.WRITE_SCAN : profileDefault;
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
