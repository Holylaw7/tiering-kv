package io.tieringkv.agentmemory.api;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/** 写入/更新一条记忆的入参对象（{@code id == null} 时由服务端自动生成）。 */
public final class PutMemory {

    private final MemoryScope scope;
    private final String id;
    private final MemoryKind kind;
    private final String text;
    private final float[] embedding;
    private final Map<String, String> metadata;
    private final double importance;
    private final long ttlMillis;
    private final String idempotencyKey;
    private final String slotKey;
    private final String supersedesId;

    public PutMemory(
            MemoryScope scope,
            String id,
            MemoryKind kind,
            String text,
            float[] embedding,
            Map<String, String> metadata,
            double importance,
            long ttlMillis,
            String idempotencyKey) {
        this(scope, id, kind, text, embedding, metadata, importance, ttlMillis, idempotencyKey, null, null);
    }

    public PutMemory(
            MemoryScope scope,
            String id,
            MemoryKind kind,
            String text,
            float[] embedding,
            Map<String, String> metadata,
            double importance,
            long ttlMillis,
            String idempotencyKey,
            String slotKey,
            String supersedesId) {
        this.scope = Objects.requireNonNull(scope, "scope required");
        if (id != null) {
            MemoryKey.validateRecordId(id);
        }
        this.id = id;
        this.kind = Objects.requireNonNull(kind, "kind required");
        this.text = MemoryLimits.validateText(text);
        this.embedding = embedding == null ? null
                : Arrays.copyOf(MemoryLimits.validateEmbedding(embedding, "embedding"), embedding.length);
        this.metadata = MemoryLimits.validateMetadata(metadata);
        this.importance = MemoryLimits.validateImportance(importance, "importance");
        if (ttlMillis != MemoryRecord.NO_EXPIRY) {
            MemoryLimits.validateTtlMillis(ttlMillis);
        }
        this.ttlMillis = ttlMillis;
        this.idempotencyKey = MemoryLimits.validateIdempotencyKey(idempotencyKey);
        this.slotKey = MemoryLimits.validateSlotKey(slotKey);
        if (supersedesId != null) {
            try {
                MemoryKey.validateRecordId(supersedesId);
            } catch (IllegalArgumentException ex) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "supersedes_id must match [A-Za-z0-9._:-]{1,128}");
            }
            if (this.slotKey == null) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "supersedes_id requires slot_key");
            }
            if (id != null && id.equals(supersedesId)) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "id must not equal supersedes_id");
            }
        }
        this.supersedesId = supersedesId;
    }

    public MemoryScope scope() {
        return scope;
    }

    public String id() {
        return id;
    }

    public MemoryKind kind() {
        return kind;
    }

    public String text() {
        return text;
    }

    public boolean hasEmbedding() {
        return embedding != null && embedding.length > 0;
    }

    public float[] embeddingCopy() {
        return embedding == null ? null : Arrays.copyOf(embedding, embedding.length);
    }

    public Map<String, String> metadata() {
        return metadata;
    }

    public double importance() {
        return importance;
    }

    public long ttlMillis() {
        return ttlMillis;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public String slotKey() {
        return slotKey;
    }

    public String supersedesId() {
        return supersedesId;
    }
}
