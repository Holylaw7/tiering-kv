package io.tieringkv.storage.types;

/**
 * 复合类型编解码安全边界（ADR-0404 B2-P1-1）：
 * <ul>
 *   <li>解码前校验剩余字节与非负长度、钳制预分配容量，杜绝畸形/损坏载荷触发 OOM、
 *       {@link NegativeArraySizeException} 或 {@link ArrayIndexOutOfBoundsException}；</li>
 *   <li>编码路径校验单集合元素数与编码总字节上限（默认 65,536 元素 / 16 MiB，支持 -D / ENV 覆写）。</li>
 * </ul>
 */
public final class CodecBounds {

    public static final String SYSPROP_MAX_COLLECTION_ELEMENTS = "tieringkv.limits.max-collection-elements";
    public static final String ENV_MAX_COLLECTION_ELEMENTS = "TIERING_LIMITS_MAX_COLLECTION_ELEMENTS";
    public static final String SYSPROP_MAX_COLLECTION_BYTES = "tieringkv.limits.max-collection-bytes";
    public static final String ENV_MAX_COLLECTION_BYTES = "TIERING_LIMITS_MAX_COLLECTION_BYTES";

    public static final int DEFAULT_MAX_COLLECTION_ELEMENTS = 65_536;
    public static final int DEFAULT_MAX_COLLECTION_BYTES = 16 * 1024 * 1024;
    private static final int MAX_PREALLOC_CAPACITY = 1024;

    /** 存储载荷损坏/截断异常（继承 IllegalArgumentException，兼容既有单测且便于命令层转为 RespError）。 */
    public static final class CorruptValueException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public CorruptValueException(String message) {
            super(message);
        }
    }

    /** 单集合写入元素数或字节数超限异常（命令层统一映射为 ERR collection size limit exceeded）。 */
    public static final class CollectionLimitExceededException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public CollectionLimitExceededException(String message) {
            super(message);
        }
    }

    private CodecBounds() {
    }

    public static int maxCollectionElements() {
        return resolveInt(SYSPROP_MAX_COLLECTION_ELEMENTS, ENV_MAX_COLLECTION_ELEMENTS,
                DEFAULT_MAX_COLLECTION_ELEMENTS, 1, 16 * 1024 * 1024);
    }

    public static int maxCollectionBytes() {
        return resolveInt(SYSPROP_MAX_COLLECTION_BYTES, ENV_MAX_COLLECTION_BYTES,
                DEFAULT_MAX_COLLECTION_BYTES, 1024, Integer.MAX_VALUE - 8);
    }

    public static void checkCollectionWriteLimits(int elementCount, int encodedBytes) {
        int maxElems = maxCollectionElements();
        if (elementCount > maxElems) {
            throw new CollectionLimitExceededException(
                    "collection element count " + elementCount + " exceeds limit " + maxElems);
        }
        int maxBytes = maxCollectionBytes();
        if (encodedBytes > maxBytes) {
            throw new CollectionLimitExceededException(
                    "collection encoded size " + encodedBytes + " exceeds limit " + maxBytes);
        }
    }

    public static void requireNotNull(byte[] payload) {
        if (payload == null) {
            throw new CorruptValueException("null payload");
        }
    }

    public static void checkRemaining(byte[] payload, int offset, long needed) {
        requireNotNull(payload);
        if (offset < 0 || needed < 0L || (long) offset + needed > payload.length) {
            throw new CorruptValueException(
                    "truncated payload: offset=" + offset + " needed=" + needed + " length=" + payload.length);
        }
    }

    public static int readInt(byte[] payload, int offset) {
        checkRemaining(payload, offset, 4L);
        return TypedValueCodec.decodeInt(payload, offset);
    }

    public static long readLong(byte[] payload, int offset) {
        checkRemaining(payload, offset, 8L);
        long value = 0L;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (payload[offset + i] & 0xffL);
        }
        return value;
    }

    public static int readCount(byte[] payload, int offset, int minBytesPerElement) {
        int count = readInt(payload, offset);
        if (count < 0) {
            throw new CorruptValueException("negative element count: " + count);
        }
        long remaining = payload.length - ((long) offset + 4L);
        if (minBytesPerElement > 0 && (long) count * minBytesPerElement > remaining) {
            throw new CorruptValueException(
                    "declared element count " + count + " exceeds remaining bytes " + remaining);
        }
        return count;
    }

    public static int initialCapacity(int count) {
        return Math.max(0, Math.min(count, MAX_PREALLOC_CAPACITY));
    }

    public static byte[] readLengthPrefixedBytes(byte[] payload, int offset) {
        int length = readInt(payload, offset);
        if (length < 0) {
            throw new CorruptValueException("negative length prefix: " + length);
        }
        checkRemaining(payload, offset + 4, length);
        byte[] bytes = new byte[length];
        System.arraycopy(payload, offset + 4, bytes, 0, length);
        return bytes;
    }

    private static int resolveInt(String propKey, String envKey, int defaultValue, int minVal, int maxVal) {
        String raw = System.getProperty(propKey);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(envKey);
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= minVal && parsed <= maxVal) {
                    return (int) parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认
            }
        }
        return defaultValue;
    }
}
