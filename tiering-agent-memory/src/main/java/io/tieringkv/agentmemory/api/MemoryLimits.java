package io.tieringkv.agentmemory.api;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** MVP-1 硬性输入/输出护栏常量与统一校验工具。 */
public final class MemoryLimits {

    public static final int MAX_TEXT_CHARS = 8_192;
    public static final int MAX_METADATA_BYTES = 4_096;
    public static final int MAX_METADATA_ENTRIES = 128;
    public static final int MAX_RECORD_TAGS = 64;
    public static final int MAX_REQUIRED_TAGS = 64;
    public static final int MAX_TAG_CHARS = 128;
    public static final int MAX_EMBEDDING_DIM = 4_096;
    public static final int MAX_IDEMPOTENCY_KEY_CHARS = 256;
    public static final int MAX_SLOT_KEY_CHARS = 128;
    public static final int MAX_CONTEXT_BYTES_LIMIT = 1_048_576;
    public static final int DEFAULT_TOP_K = 5;
    public static final int MAX_TOP_K = 20;
    public static final int MAX_BATCH_RECORDS = 500;
    public static final long MAX_TTL_MILLIS = 365L * 24 * 60 * 60 * 1000L;
    public static final int MAX_EVENT_JSON_BYTES = 8 * 1024;
    public static final int DEFAULT_RECENT_EVENTS_LIMIT = 50;
    public static final int MAX_RECENT_EVENTS_LIMIT = 200;

    private MemoryLimits() {
    }

    public static String validateText(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_TEXT_CHARS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "text must be a non-empty string of at most " + MAX_TEXT_CHARS + " characters");
        }
        return text;
    }

    public static double validateImportance(double importance, String field) {
        if (!Double.isFinite(importance) || importance < 0.0 || importance > 1.0) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be a finite number between 0 and 1");
        }
        return importance;
    }

    public static long validateTtlMillis(long ttlMillis) {
        if (ttlMillis < 1L || ttlMillis > MAX_TTL_MILLIS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "ttl_ms must be an integer between 1 and " + MAX_TTL_MILLIS);
        }
        return ttlMillis;
    }

    public static float[] validateEmbedding(float[] embedding, String field) {
        if (embedding == null || embedding.length < 1 || embedding.length > MAX_EMBEDDING_DIM) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must contain between 1 and " + MAX_EMBEDDING_DIM + " finite numbers");
        }
        for (int i = 0; i < embedding.length; i++) {
            if (!Float.isFinite(embedding[i])) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        field + " elements must be finite numbers");
            }
        }
        return embedding;
    }

    public static Map<String, String> validateMetadata(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        if (metadata.size() > MAX_METADATA_ENTRIES) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "metadata exceeds maximum entry count " + MAX_METADATA_ENTRIES);
        }
        long estimatedJsonBytes = 2L;
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || v == null) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "metadata keys and values must be non-null strings");
            }
            estimatedJsonBytes += k.getBytes(StandardCharsets.UTF_8).length
                    + v.getBytes(StandardCharsets.UTF_8).length + 6L;
        }
        if (estimatedJsonBytes > MAX_METADATA_BYTES + 256L) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "metadata must serialize to at most " + MAX_METADATA_BYTES + " UTF-8 bytes");
        }
        String rawTags = metadata.get("tags");
        if (rawTags != null && !rawTags.isBlank()) {
            validateRecordTags(rawTags);
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /** 限制单条记录 metadata.tags 数量与长度（AM-P1-01 + AM-P2-14）。 */
    public static void validateRecordTags(String rawTags) {
        if (rawTags == null || rawTags.isBlank()) {
            return;
        }
        Set<String> unique = new HashSet<>();
        int start = 0;
        int len = rawTags.length();
        while (start <= len) {
            int comma = rawTags.indexOf(',', start);
            String part = comma < 0 ? rawTags.substring(start) : rawTags.substring(start, comma);
            String tag = part.trim();
            if (!tag.isEmpty()) {
                if (tag.length() > MAX_TAG_CHARS) {
                    throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                            "each tag in metadata.tags must be at most " + MAX_TAG_CHARS + " characters");
                }
                unique.add(tag);
                if (unique.size() > MAX_RECORD_TAGS) {
                    throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                            "metadata.tags must contain at most " + MAX_RECORD_TAGS + " unique tags");
                }
            }
            if (comma < 0) {
                break;
            }
            start = comma + 1;
        }
    }

    /** 限制查询 required_tags 数量与单项长度（AM-P2-14）。 */
    public static Set<String> validateRequiredTags(Set<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return Set.of();
        }
        if (tags.size() > MAX_REQUIRED_TAGS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "required_tags must contain at most " + MAX_REQUIRED_TAGS + " tags");
        }
        for (String tag : tags) {
            if (tag == null || tag.isEmpty() || tag.length() > MAX_TAG_CHARS) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "each required_tag must be a non-empty string of at most " + MAX_TAG_CHARS + " characters");
            }
        }
        return Set.copyOf(tags);
    }

    public static String validateIdempotencyKey(String key) {
        if (key == null) {
            return null;
        }
        if (key.length() > MAX_IDEMPOTENCY_KEY_CHARS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "idempotency_key must be a string of at most " + MAX_IDEMPOTENCY_KEY_CHARS + " characters");
        }
        return key;
    }

    /** 校验逻辑槽位键 {@code slot_key}（[A-Za-z0-9._:/-]{1,128}，杜绝控制字符与日志/协议注入）。 */
    public static String validateSlotKey(String slotKey) {
        if (slotKey == null) {
            return null;
        }
        int len = slotKey.length();
        if (len < 1 || len > MAX_SLOT_KEY_CHARS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "slot_key must match [A-Za-z0-9._:/-]{1," + MAX_SLOT_KEY_CHARS + "}");
        }
        for (int i = 0; i < len; i++) {
            char c = slotKey.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == ':' || c == '/' || c == '-';
            if (!ok) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "slot_key must match [A-Za-z0-9._:/-]{1," + MAX_SLOT_KEY_CHARS + "}");
            }
        }
        return slotKey;
    }

    /** 校验上下文文本字节上限 {@code max_context_bytes}（执行期再与 {@code maxSearchResponseBytes} 取最小值）。 */
    public static Integer validateMaxContextBytes(Integer maxContextBytes) {
        if (maxContextBytes == null) {
            return null;
        }
        if (maxContextBytes < 1 || maxContextBytes > MAX_CONTEXT_BYTES_LIMIT) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "max_context_bytes must be an integer between 1 and " + MAX_CONTEXT_BYTES_LIMIT);
        }
        return maxContextBytes;
    }

    public static int validateTopK(int topK) {
        if (topK < 1 || topK > MAX_TOP_K) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "top_k must be an integer between 1 and " + MAX_TOP_K);
        }
        return topK;
    }

    /** 精确 double 精度计算 L2 范数（与 gen_dataset.py float64 保持一致，防极端值溢出）。 */
    public static double computeNorm(float[] values) {
        if (values == null || values.length == 0) {
            return 0.0;
        }
        double sum = 0.0;
        for (float v : values) {
            double d = v;
            sum += d * d;
        }
        if (Double.isFinite(sum)) {
            return Math.sqrt(sum);
        }
        return Double.POSITIVE_INFINITY;
    }
}
