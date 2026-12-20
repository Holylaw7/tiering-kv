package io.tieringkv.storage.types;

import java.nio.ByteBuffer;

/**
 * 类型化值编码（ADR-0276 + ADR-0403 B1-P0-4）：
 * 普通字符串保持裸字节零开销；复合类型前缀为 {@code TK + typeByte(1..8) + payload}；
 * 用户字符串若以 {@code TK\x00..TK\x08} 开头则透明转义为 {@code TK\x00 + rawBytes}，
 * 读路径自动剥离 3 字节转义头，WAL/SSTable/RPC 二进制格式完全不变。
 */
public final class TypedValueCodec {

    private static final byte MAGIC_0 = 'T';
    private static final byte MAGIC_1 = 'K';
    private static final byte STRING_ESCAPE_BYTE = 0;

    private static final String STRING_ESCAPE_PROP = "tieringkv.codec.string-escape";
    private static final String STRING_ESCAPE_ENV = "TIERING_CODEC_STRING_ESCAPE";

    private static volatile boolean stringEscapeEnabled = resolveStringEscapeEnabled();

    private TypedValueCodec() {
    }

    private static boolean resolveStringEscapeEnabled() {
        String prop = System.getProperty(STRING_ESCAPE_PROP);
        if (prop != null && !prop.isBlank()) {
            return Boolean.parseBoolean(prop.trim());
        }
        String env = System.getenv(STRING_ESCAPE_ENV);
        if (env != null && !env.isBlank()) {
            return Boolean.parseBoolean(env.trim());
        }
        return true;
    }

    public static boolean isStringEscapeEnabled() {
        return stringEscapeEnabled;
    }

    /** 仅限运维切换或测试使用；解码路径始终无条件兼容剥离 {@code TK\x00}。 */
    public static void setStringEscapeEnabled(boolean enabled) {
        stringEscapeEnabled = enabled;
    }

    public static byte[] encode(ValueType type, byte[] payload) {
        if (type == null || type == ValueType.STRING) {
            throw new IllegalArgumentException(
                    "string values are stored raw");
        }
        if (payload == null) {
            throw new IllegalArgumentException(
                    "payload required");
        }
        byte[] result = new byte[payload.length + 3];
        result[0] = MAGIC_0;
        result[1] = MAGIC_1;
        result[2] = typeByte(type);
        System.arraycopy(payload, 0, result, 3, payload.length);
        return result;
    }

    /** 判定原始用户字符串是否与 {@code TK\x00..TK\x08} 内部类型头冲突。 */
    public static boolean needsStringEscape(byte[] raw) {
        return raw != null && raw.length >= 3
                && raw[0] == MAGIC_0 && raw[1] == MAGIC_1
                && raw[2] >= STRING_ESCAPE_BYTE && raw[2] <= 8;
    }

    /** 判定存储值是否带有 {@code TK\x00} 字符串转义头。 */
    public static boolean isEscapedString(byte[] stored) {
        return stored != null && stored.length >= 3
                && stored[0] == MAGIC_0 && stored[1] == MAGIC_1
                && stored[2] == STRING_ESCAPE_BYTE;
    }

    /**
     * 在只读 {@link ByteBuffer} 上按绝对偏移原地校验是否带有 {@code TK\x00} 字符串转义头：
     * 绝不修改 {@code buf} 的 {@code position}/{@code limit} 且零堆分配。
     */
    public static boolean isEscapedString(ByteBuffer buf, int offset, int length) {
        return buf != null && length >= 3
                && buf.get(offset) == MAGIC_0
                && buf.get(offset + 1) == MAGIC_1
                && buf.get(offset + 2) == STRING_ESCAPE_BYTE;
    }

    /**
     * 编码用户字符串：非 {@code TK\x00..TK\x08} 前缀原样返回（零拷贝、零分配）；
     * 命中保留前缀时附加 3 字节 {@code TK\x00} 转义头隔离命名空间。
     */
    public static byte[] encodeString(byte[] raw) {
        if (raw == null || !needsStringEscape(raw) || !stringEscapeEnabled) {
            return raw;
        }
        byte[] escaped = new byte[raw.length + 3];
        escaped[0] = MAGIC_0;
        escaped[1] = MAGIC_1;
        escaped[2] = STRING_ESCAPE_BYTE;
        System.arraycopy(raw, 0, escaped, 3, raw.length);
        return escaped;
    }

    /**
     * 解码字符串：无 {@code TK\x00} 转义头原样返回（零拷贝、零分配）；
     * 有转义头时剥离前 3 字节还原用户原始字节（始终启用以保证读兼容）。
     */
    public static byte[] decodeString(byte[] stored) {
        if (!isEscapedString(stored)) {
            return stored;
        }
        byte[] decoded = new byte[stored.length - 3];
        System.arraycopy(stored, 3, decoded, 0, decoded.length);
        return decoded;
    }

    /** 返回字符串逻辑字节长度（零分配）。 */
    public static int decodedStringLength(byte[] stored) {
        if (stored == null) {
            return 0;
        }
        return isEscapedString(stored) ? stored.length - 3 : stored.length;
    }

    public static boolean isTyped(byte[] value) {
        return value != null && value.length >= 3
                && value[0] == MAGIC_0 && value[1] == MAGIC_1
                && typeOfByte(value[2]) != null;
    }

    /**
     * 在只读 {@link ByteBuffer} 上按绝对偏移原地校验是否携带复合类型前缀（Wave 11C / ADR-0401）：
     * 绝不修改 {@code buf} 的 {@code position}/{@code limit} 且零堆分配。
     */
    public static boolean isTyped(ByteBuffer buf, int offset, int length) {
        return buf != null && length >= 3
                && buf.get(offset) == MAGIC_0
                && buf.get(offset + 1) == MAGIC_1
                && typeOfByte(buf.get(offset + 2)) != null;
    }

    public static ValueType typeOf(byte[] value) {
        return isTyped(value) ? typeOfByte(value[2])
                : ValueType.STRING;
    }

    public static byte[] payload(byte[] value) {
        if (!isTyped(value)) {
            throw new IllegalArgumentException(
                    "value is not typed");
        }
        byte[] payload = new byte[value.length - 3];
        System.arraycopy(value, 3, payload, 0, payload.length);
        return payload;
    }

    public static byte[] encodeInt(int value) {
        return new byte[]{
                (byte) (value >>> 24),
                (byte) (value >>> 16),
                (byte) (value >>> 8),
                (byte) value
        };
    }

    public static int decodeInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xff) << 24)
                | ((bytes[offset + 1] & 0xff) << 16)
                | ((bytes[offset + 2] & 0xff) << 8)
                | (bytes[offset + 3] & 0xff);
    }

    private static byte typeByte(ValueType type) {
        return switch (type) {
            case HASH -> 1;
            case LIST -> 2;
            case SET -> 3;
            case ZSET -> 4;
            case STREAM -> 5;
            case JSON -> 6;
            case TIME_SERIES -> 7;
            case VECTOR -> 8;
            case STRING -> throw new IllegalArgumentException(
                    "string stored raw");
        };
    }

    private static ValueType typeOfByte(byte b) {
        return switch (b) {
            case 1 -> ValueType.HASH;
            case 2 -> ValueType.LIST;
            case 3 -> ValueType.SET;
            case 4 -> ValueType.ZSET;
            case 5 -> ValueType.STREAM;
            case 6 -> ValueType.JSON;
            case 7 -> ValueType.TIME_SERIES;
            case 8 -> ValueType.VECTOR;
            default -> null;
        };
    }
}
