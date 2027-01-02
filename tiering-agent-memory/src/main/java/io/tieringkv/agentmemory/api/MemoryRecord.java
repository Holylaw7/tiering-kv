package io.tieringkv.agentmemory.api;

import io.tieringkv.agentmemory.codec.RecordTlv;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 权威记忆记录（K1 单一事实源）：单条记录以独立二进制载荷存入单个 KV entry。
 */
public final class MemoryRecord {

    public static final long NO_EXPIRY = -1L;

    private final MemoryKey key;
    private final MemoryKind kind;
    private final String text;
    private final float[] embedding;
    private final double embeddingNorm;
    private final Map<String, String> metadata;
    private final double importance;
    private final long createdAtMillis;
    private final long updatedAtMillis;
    private final long expiresAtMillis;
    private final long version;
    private final String idempotencyKey;
    private final List<RecordTlv.Entry> extTlvEntries;
    private final String slotKey;
    private final String supersedesId;
    private final String supersededById;

    public MemoryRecord(
            MemoryKey key,
            MemoryKind kind,
            String text,
            float[] embedding,
            double embeddingNorm,
            Map<String, String> metadata,
            double importance,
            long createdAtMillis,
            long updatedAtMillis,
            long expiresAtMillis,
            long version,
            String idempotencyKey) {
        this(key, kind, text, embedding, embeddingNorm, metadata, importance,
                createdAtMillis, updatedAtMillis, expiresAtMillis, version, idempotencyKey, List.of(), false);
    }

    public MemoryRecord(
            MemoryKey key,
            MemoryKind kind,
            String text,
            float[] embedding,
            double embeddingNorm,
            Map<String, String> metadata,
            double importance,
            long createdAtMillis,
            long updatedAtMillis,
            long expiresAtMillis,
            long version,
            String idempotencyKey,
            List<RecordTlv.Entry> extTlvEntries) {
        this(key, kind, text, embedding, embeddingNorm, metadata, importance,
                createdAtMillis, updatedAtMillis, expiresAtMillis, version, idempotencyKey, extTlvEntries, false);
    }

    /** 内部所有权转移构造（解码器已分配独占数组时零二次拷贝）。 */
    public static MemoryRecord fromOwnedEmbedding(
            MemoryKey key,
            MemoryKind kind,
            String text,
            float[] ownedEmbedding,
            double embeddingNorm,
            Map<String, String> metadata,
            double importance,
            long createdAtMillis,
            long updatedAtMillis,
            long expiresAtMillis,
            long version,
            String idempotencyKey) {
        return new MemoryRecord(
                key, kind, text, ownedEmbedding, embeddingNorm, metadata,
                importance, createdAtMillis, updatedAtMillis, expiresAtMillis, version, idempotencyKey,
                List.of(), true);
    }

    /** 内部所有权转移构造（含保序无损往返 TLV 扩展条目，E1）。 */
    public static MemoryRecord fromOwnedEmbedding(
            MemoryKey key,
            MemoryKind kind,
            String text,
            float[] ownedEmbedding,
            double embeddingNorm,
            Map<String, String> metadata,
            double importance,
            long createdAtMillis,
            long updatedAtMillis,
            long expiresAtMillis,
            long version,
            String idempotencyKey,
            List<RecordTlv.Entry> extTlvEntries) {
        return new MemoryRecord(
                key, kind, text, ownedEmbedding, embeddingNorm, metadata,
                importance, createdAtMillis, updatedAtMillis, expiresAtMillis, version, idempotencyKey,
                extTlvEntries, true);
    }

    private MemoryRecord(
            MemoryKey key,
            MemoryKind kind,
            String text,
            float[] ownedEmbedding,
            double embeddingNorm,
            Map<String, String> metadata,
            double importance,
            long createdAtMillis,
            long updatedAtMillis,
            long expiresAtMillis,
            long version,
            String idempotencyKey,
            List<RecordTlv.Entry> extTlvEntries,
            boolean owned) {
        this.key = Objects.requireNonNull(key, "key required");
        this.kind = Objects.requireNonNull(kind, "kind required");
        this.text = Objects.requireNonNull(text, "text required");
        this.embedding = owned ? ownedEmbedding : (ownedEmbedding == null ? null : ownedEmbedding.clone());
        this.embeddingNorm = embeddingNorm;
        this.metadata = immutableOrderedCopy(metadata);
        this.importance = importance;
        this.createdAtMillis = createdAtMillis;
        this.updatedAtMillis = updatedAtMillis;
        this.expiresAtMillis = expiresAtMillis;
        this.version = version;
        this.idempotencyKey = idempotencyKey;
        this.extTlvEntries = (extTlvEntries == null || extTlvEntries.isEmpty())
                ? List.of() : List.copyOf(extTlvEntries);
        this.slotKey = RecordTlv.extractUtf8Tag(this.extTlvEntries, RecordTlv.TAG_SLOT_KEY);
        this.supersedesId = RecordTlv.extractUtf8Tag(this.extTlvEntries, RecordTlv.TAG_SUPERSEDES_ID);
        this.supersededById = RecordTlv.extractUtf8Tag(this.extTlvEntries, RecordTlv.TAG_SUPERSEDED_BY_ID);
    }

    private static Map<String, String> immutableOrderedCopy(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public MemoryKey key() {
        return key;
    }

    public String id() {
        return key.id();
    }

    public MemoryScope scope() {
        return key.scope();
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

    public int embeddingDim() {
        return embedding == null ? 0 : embedding.length;
    }

    /** 防御拷贝返回向量（外部消费用）。 */
    public float[] embeddingCopy() {
        return embedding == null ? null : Arrays.copyOf(embedding, embedding.length);
    }

    /**
     * 仅供模块内零拷贝写入/索引只读路径按索引访问分量，调用方严禁暴露或修改数组。
     */
    public float embeddingAt(int index) {
        return embedding[index];
    }

    public void copyEmbeddingInto(float[] dest, int destOffset) {
        if (embedding != null) {
            System.arraycopy(embedding, 0, dest, destOffset, embedding.length);
        }
    }

    public double embeddingNorm() {
        return embeddingNorm;
    }

    public Map<String, String> metadata() {
        return metadata;
    }

    public double importance() {
        return importance;
    }

    public long createdAtMillis() {
        return createdAtMillis;
    }

    public long updatedAtMillis() {
        return updatedAtMillis;
    }

    public long expiresAtMillis() {
        return expiresAtMillis;
    }

    public boolean isExpiredAt(long nowMillis) {
        return expiresAtMillis != NO_EXPIRY && expiresAtMillis <= nowMillis;
    }

    public long version() {
        return version;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public boolean hasExtTlv() {
        return !extTlvEntries.isEmpty();
    }

    /** 有序不可变 TLV 扩展条目列表（E1 往返通道；空列表时绝不写 {@code FLAG_HAS_EXT_TLV}）。 */
    public List<RecordTlv.Entry> extTlvEntries() {
        return extTlvEntries;
    }

    public String slotKey() {
        return slotKey;
    }

    public String supersedesId() {
        return supersedesId;
    }

    public String supersededById() {
        return supersededById;
    }

    public boolean isSuperseded() {
        return supersededById != null && !supersededById.isEmpty();
    }
}
