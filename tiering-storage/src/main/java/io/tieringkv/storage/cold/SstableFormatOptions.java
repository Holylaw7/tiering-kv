package io.tieringkv.storage.cold;

import io.tieringkv.storage.cold.filter.KeyFilter;

import java.util.Locale;
import java.util.function.Function;

/**
 * SSTable 落盘格式配置与一键回退开关（ADR-0397 Wave 10D）。
 *
 * <p>严格覆写优先级：
 * {@code 显式编程构造参数 > JVM -D 系统属性 > 环境变量 > YAML > 默认值 (v2 / lz4 / restart=16)}，
 * 确保容器挂载默认 YAML 后注入 {@code TIERING_SSTABLE_FORMAT=v1} 或 {@code -Dtiering.sstable.format=v1}
 * 可无条件生效回退至 v1 写盘。
 */
public record SstableFormatOptions(
        int formatVersion,
        byte bloomFormat,
        byte blockFormat,
        byte compression,
        int restartInterval) {

    public static final int FORMAT_V1 = 1;
    public static final int FORMAT_V2 = 2;

    public static final byte BLOCK_FORMAT_V1 = 1;
    public static final byte BLOCK_FORMAT_V2 = 2;

    public static final byte COMPRESSION_NONE = 0;
    public static final byte COMPRESSION_LZ4 = 1;

    public static final int DEFAULT_RESTART_INTERVAL = 16;
    public static final int MIN_RESTART_INTERVAL = 1;
    public static final int MAX_RESTART_INTERVAL = 255;

    public static final String SYSPROP_FORMAT = "tiering.sstable.format";
    public static final String ENV_FORMAT = "TIERING_SSTABLE_FORMAT";
    public static final String SYSPROP_COMPRESSION = "tiering.sstable.compression";
    public static final String ENV_COMPRESSION = "TIERING_SSTABLE_COMPRESSION";
    public static final String SYSPROP_RESTART_INTERVAL = "tiering.sstable.restart-interval";
    public static final String ENV_RESTART_INTERVAL = "TIERING_SSTABLE_RESTART_INTERVAL";

    public SstableFormatOptions {
        if (formatVersion != FORMAT_V1 && formatVersion != FORMAT_V2) {
            throw new IllegalArgumentException("unsupported sstable formatVersion: " + formatVersion);
        }
        if (bloomFormat != KeyFilter.FORMAT_BLOOM_V1 && bloomFormat != KeyFilter.FORMAT_BLOCKED_BLOOM_V2) {
            throw new IllegalArgumentException("unsupported bloomFormat: " + bloomFormat);
        }
        if (blockFormat != BLOCK_FORMAT_V1 && blockFormat != BLOCK_FORMAT_V2) {
            throw new IllegalArgumentException("unsupported blockFormat: " + blockFormat);
        }
        if (compression != COMPRESSION_NONE && compression != COMPRESSION_LZ4) {
            throw new IllegalArgumentException("unsupported compression: " + compression);
        }
        if (restartInterval < MIN_RESTART_INTERVAL || restartInterval > MAX_RESTART_INTERVAL) {
            throw new IllegalArgumentException(
                    "restartInterval must be in [1, 255], got: " + restartInterval);
        }
        if (formatVersion == FORMAT_V1
                && (bloomFormat != KeyFilter.FORMAT_BLOOM_V1
                || blockFormat != BLOCK_FORMAT_V1
                || compression != COMPRESSION_NONE)) {
            throw new IllegalArgumentException("sstable format v1 requires bloom v1, block v1, and no compression");
        }
        if (blockFormat == BLOCK_FORMAT_V1 && compression != COMPRESSION_NONE) {
            throw new IllegalArgumentException("block format v1 does not support compression");
        }
    }

    public static SstableFormatOptions v1() {
        return new SstableFormatOptions(
                FORMAT_V1, KeyFilter.FORMAT_BLOOM_V1, BLOCK_FORMAT_V1, COMPRESSION_NONE, DEFAULT_RESTART_INTERVAL);
    }

    public static SstableFormatOptions v2() {
        return new SstableFormatOptions(
                FORMAT_V2, KeyFilter.FORMAT_BLOCKED_BLOOM_V2, BLOCK_FORMAT_V2,
                COMPRESSION_LZ4, DEFAULT_RESTART_INTERVAL);
    }

    public static SstableFormatOptions v2(byte compression, int restartInterval) {
        return new SstableFormatOptions(
                FORMAT_V2, KeyFilter.FORMAT_BLOCKED_BLOOM_V2, BLOCK_FORMAT_V2, compression, restartInterval);
    }

    public static SstableFormatOptions of(int formatVersion, byte compression, int restartInterval) {
        if (formatVersion == FORMAT_V1) {
            return v1();
        }
        if (formatVersion == FORMAT_V2) {
            return v2(compression, restartInterval);
        }
        throw new IllegalArgumentException("unsupported sstable formatVersion: " + formatVersion);
    }

    /** 解析全局默认（JVM -D > ENV > 默认 v2 / lz4 / 16）。 */
    public static SstableFormatOptions resolveDefault() {
        return resolveWithYaml(null, null, null);
    }

    /** 解析配置（JVM -D > ENV > YAML > 默认 v2 / lz4 / 16）。 */
    public static SstableFormatOptions resolveWithYaml(
            Integer yamlVersion, String yamlCompression, Integer yamlRestartInterval) {
        return resolve(System::getProperty, System::getenv, yamlVersion, yamlCompression, yamlRestartInterval);
    }

    /** 可注入查询函数的解析入口（供单测精确验证 4 级优先级，零全局环境污染）。 */
    public static SstableFormatOptions resolve(
            Function<String, String> syspropLookup,
            Function<String, String> envLookup,
            Integer yamlVersion,
            String yamlCompression,
            Integer yamlRestartInterval) {
        String rawFormat = firstNonBlank(
                syspropLookup.apply(SYSPROP_FORMAT),
                envLookup.apply(ENV_FORMAT));
        int version = rawFormat != null
                ? parseFormatVersion(rawFormat)
                : (yamlVersion != null ? validateFormatVersion(yamlVersion) : FORMAT_V2);

        String rawCompression = firstNonBlank(
                syspropLookup.apply(SYSPROP_COMPRESSION),
                envLookup.apply(ENV_COMPRESSION),
                yamlCompression);
        byte compression = rawCompression != null ? parseCompression(rawCompression) : COMPRESSION_LZ4;

        String rawRestart = firstNonBlank(
                syspropLookup.apply(SYSPROP_RESTART_INTERVAL),
                envLookup.apply(ENV_RESTART_INTERVAL));
        int restartInterval = rawRestart != null
                ? parseRestartInterval(rawRestart)
                : (yamlRestartInterval != null
                ? validateRestartInterval(yamlRestartInterval) : DEFAULT_RESTART_INTERVAL);

        return of(version, compression, restartInterval);
    }

    public static int parseFormatVersion(String raw) {
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "1", "v1" -> FORMAT_V1;
            case "2", "v2" -> FORMAT_V2;
            default -> throw new IllegalArgumentException("invalid sstable format version: " + raw);
        };
    }

    public static byte parseCompression(String raw) {
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "none", "off", "false", "0" -> COMPRESSION_NONE;
            case "lz4", "1" -> COMPRESSION_LZ4;
            default -> throw new IllegalArgumentException("invalid sstable compression: " + raw);
        };
    }

    public static int parseRestartInterval(String raw) {
        try {
            return validateRestartInterval(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid sstable restart interval: " + raw, ex);
        }
    }

    public static String compressionName(byte compression) {
        return switch (compression) {
            case COMPRESSION_NONE -> "none";
            case COMPRESSION_LZ4 -> "lz4";
            default -> throw new IllegalArgumentException("unsupported compression: " + compression);
        };
    }

    private static int validateFormatVersion(int version) {
        if (version != FORMAT_V1 && version != FORMAT_V2) {
            throw new IllegalArgumentException("invalid sstable format version: " + version);
        }
        return version;
    }

    private static int validateRestartInterval(int restartInterval) {
        if (restartInterval < MIN_RESTART_INTERVAL || restartInterval > MAX_RESTART_INTERVAL) {
            throw new IllegalArgumentException(
                    "sstable restart interval must be in [1, 255], got: " + restartInterval);
        }
        return restartInterval;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
