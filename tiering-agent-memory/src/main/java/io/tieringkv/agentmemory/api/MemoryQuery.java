package io.tieringkv.agentmemory.api;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Namespace 作用域内过滤 + 混合语义召回查询对象。 */
public final class MemoryQuery {

    private final MemoryScope scope;
    private final float[] queryEmbedding;
    private final int topK;
    private final Set<MemoryKind> kinds;
    private final Map<String, String> metadataEquals;
    private final Set<String> requiredTags;
    private final Double minImportance;
    private final Long sinceMillis;
    private final boolean includeCold;
    private final ScoringWeights weights;
    private final String slotKey;
    private final boolean includeSuperseded;
    private final boolean explain;
    private final Integer maxContextBytes;

    public MemoryQuery(
            MemoryScope scope,
            float[] queryEmbedding,
            int topK,
            Set<MemoryKind> kinds,
            Map<String, String> metadataEquals,
            Set<String> requiredTags,
            Double minImportance,
            Long sinceMillis,
            boolean includeCold,
            ScoringWeights weights) {
        this(scope, queryEmbedding, topK, kinds, metadataEquals, requiredTags,
                minImportance, sinceMillis, includeCold, weights, null, false, false, null);
    }

    public MemoryQuery(
            MemoryScope scope,
            float[] queryEmbedding,
            int topK,
            Set<MemoryKind> kinds,
            Map<String, String> metadataEquals,
            Set<String> requiredTags,
            Double minImportance,
            Long sinceMillis,
            boolean includeCold,
            ScoringWeights weights,
            String slotKey,
            boolean includeSuperseded,
            boolean explain,
            Integer maxContextBytes) {
        this.scope = Objects.requireNonNull(scope, "scope required");
        float[] validated = MemoryLimits.validateEmbedding(queryEmbedding, "query_embedding");
        this.queryEmbedding = Arrays.copyOf(validated, validated.length);
        this.topK = MemoryLimits.validateTopK(topK);
        this.kinds = kinds == null ? null : Set.copyOf(kinds);
        this.metadataEquals = metadataEquals == null ? Map.of() : Map.copyOf(metadataEquals);
        this.requiredTags = MemoryLimits.validateRequiredTags(requiredTags);
        if (minImportance != null) {
            MemoryLimits.validateImportance(minImportance, "min_importance");
        }
        this.minImportance = minImportance;
        this.sinceMillis = sinceMillis;
        this.includeCold = includeCold;
        this.weights = weights == null ? ScoringWeights.PURE_COSINE : weights;
        this.slotKey = MemoryLimits.validateSlotKey(slotKey);
        this.includeSuperseded = includeSuperseded;
        this.explain = explain;
        this.maxContextBytes = MemoryLimits.validateMaxContextBytes(maxContextBytes);
    }

    public MemoryScope scope() {
        return scope;
    }

    public int embeddingDim() {
        return queryEmbedding.length;
    }

    public float queryAt(int idx) {
        return queryEmbedding[idx];
    }

    public float[] queryEmbeddingCopy() {
        return Arrays.copyOf(queryEmbedding, queryEmbedding.length);
    }

    public int topK() {
        return topK;
    }

    public Set<MemoryKind> kinds() {
        return kinds;
    }

    public Map<String, String> metadataEquals() {
        return metadataEquals;
    }

    public Set<String> requiredTags() {
        return requiredTags;
    }

    public Double minImportance() {
        return minImportance;
    }

    public Long sinceMillis() {
        return sinceMillis;
    }

    public boolean includeCold() {
        return includeCold;
    }

    public ScoringWeights weights() {
        return weights;
    }

    public String slotKey() {
        return slotKey;
    }

    public boolean includeSuperseded() {
        return includeSuperseded;
    }

    public boolean explain() {
        return explain;
    }

    public Integer maxContextBytes() {
        return maxContextBytes;
    }
}
