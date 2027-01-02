package io.tieringkv.agentmemory.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 单条语义召回命中结果（默认不含 embedding，snippet 截断状态显式标注，支持 E4 slot/explain 扩展）。 */
public record SearchHit(
        String id,
        double score,
        double similarity,
        MemoryKind kind,
        String text,
        boolean textTruncated,
        Map<String, String> metadata,
        double importance,
        long createdAtMillis,
        long updatedAtMillis,
        String slotKey,
        String supersedesId,
        boolean superseded,
        Explain explain) {

    /** 向后兼容 10 参构造。 */
    public SearchHit(
            String id,
            double score,
            double similarity,
            MemoryKind kind,
            String text,
            boolean textTruncated,
            Map<String, String> metadata,
            double importance,
            long createdAtMillis,
            long updatedAtMillis) {
        this(id, score, similarity, kind, text, textTruncated, metadata,
                importance, createdAtMillis, updatedAtMillis, null, null, false, null);
    }

    public SearchHit {
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /** E4 可解释评分拆解（零敏感/租户信息，数值严格匹配 {@code HybridScorer.combinedScore}）。 */
    public record Explain(
            double similarity,
            double similarityTerm,
            double importanceTerm,
            double recencyTerm,
            double totalScore,
            String source) {
    }
}
