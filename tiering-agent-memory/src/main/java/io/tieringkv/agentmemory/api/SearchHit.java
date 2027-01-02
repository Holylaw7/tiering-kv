package io.tieringkv.agentmemory.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 单条语义召回命中结果（默认不含 embedding，snippet 截断状态显式标注）。 */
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
        long updatedAtMillis) {

    public SearchHit {
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
