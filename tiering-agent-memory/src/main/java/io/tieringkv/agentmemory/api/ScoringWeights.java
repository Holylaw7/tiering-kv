package io.tieringkv.agentmemory.api;

import io.tieringkv.agentmemory.config.AgentMemoryConfig;

/**
 * 混合打分权重：{@code score = similarityWeight * cos + importanceWeight * importance + recencyWeight * exp(-age / halfLife)}。
 * MVP-1 默认纯余弦（{@code 1.0 / 0.0 / 0.0}），确保与精确余弦真值 100% 对齐（recall@10 = 1.0）。
 */
public record ScoringWeights(
        double similarityWeight,
        double importanceWeight,
        double recencyWeight,
        long recencyHalfLifeMillis) {

    public static final ScoringWeights PURE_COSINE = new ScoringWeights(
            1.0, 0.0, 0.0, AgentMemoryConfig.DEFAULT_RECENCY_HALF_LIFE_MILLIS);

    public ScoringWeights {
        validateWeight(similarityWeight, "sim_weight");
        validateWeight(importanceWeight, "importance_weight");
        validateWeight(recencyWeight, "recency_weight");
        if (similarityWeight + importanceWeight + recencyWeight <= 0.0) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "at least one scoring weight must be positive");
        }
        if (recencyHalfLifeMillis < 1L) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "half_life_ms must be >= 1");
        }
    }

    public boolean isPureCosine() {
        return importanceWeight == 0.0 && recencyWeight == 0.0 && similarityWeight == 1.0;
    }

    private static void validateWeight(double value, String field) {
        if (!Double.isFinite(value) || value < 0.0 || value > 100.0) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be a finite number in [0, 100]");
        }
    }
}
