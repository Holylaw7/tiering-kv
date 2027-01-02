package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.ScoringWeights;

/**
 * 零分配双精度余弦相似度与混合打分器：
 * <ul>
 *   <li>直接按偏移只读访问扁平 {@code float[]}，绝不 clone 向量数组；</li>
 *   <li>使用 {@code double} 累加并在极端大值溢出时按最大分量安全缩放回退，与 bench-kit 真值口径完全一致。</li>
 * </ul>
 */
public final class HybridScorer {

    private HybridScorer() {
    }

    public static double queryNorm(MemoryQuery query) {
        int dim = query.embeddingDim();
        double sum = 0.0;
        for (int i = 0; i < dim; i++) {
            double v = query.queryAt(i);
            sum += v * v;
        }
        return Double.isFinite(sum) ? Math.sqrt(sum) : Double.POSITIVE_INFINITY;
    }

    /** 扁平数组零拷贝余弦计算：{@code vectors[offset .. offset+dim)} 与 {@code query}。 */
    public static double cosineFlat(
            MemoryQuery query,
            double queryNorm,
            float[] vectors,
            int offset,
            int dim,
            double vecNorm) {
        if (queryNorm == 0.0 || vecNorm == 0.0) {
            return 0.0;
        }
        if (Double.isFinite(queryNorm) && Double.isFinite(vecNorm)) {
            double dot = 0.0;
            for (int i = 0; i < dim; i++) {
                dot += (double) query.queryAt(i) * (double) vectors[offset + i];
            }
            double denom = queryNorm * vecNorm;
            if (Double.isFinite(dot) && Double.isFinite(denom) && denom != 0.0) {
                return dot / denom;
            }
        }
        return cosineScaledFallback(query, vectors, offset, dim);
    }

    private static double cosineScaledFallback(MemoryQuery query, float[] vectors, int offset, int dim) {
        double maxQ = 0.0;
        double maxV = 0.0;
        for (int i = 0; i < dim; i++) {
            double aq = Math.abs((double) query.queryAt(i));
            double av = Math.abs((double) vectors[offset + i]);
            if (aq > maxQ) {
                maxQ = aq;
            }
            if (av > maxV) {
                maxV = av;
            }
        }
        if (maxQ == 0.0 || maxV == 0.0) {
            return 0.0;
        }
        double dot = 0.0;
        double normQ = 0.0;
        double normV = 0.0;
        for (int i = 0; i < dim; i++) {
            double q = query.queryAt(i) / maxQ;
            double v = vectors[offset + i] / maxV;
            dot += q * v;
            normQ += q * q;
            normV += v * v;
        }
        double denom = Math.sqrt(normQ) * Math.sqrt(normV);
        if (!Double.isFinite(denom) || denom == 0.0) {
            return 0.0;
        }
        double res = dot / denom;
        return Double.isFinite(res) ? res : 0.0;
    }

    public record ScoreBreakdown(
            double similarity,
            double similarityTerm,
            double importanceTerm,
            double recencyTerm,
            double totalScore) {
    }

    public static ScoreBreakdown scoreBreakdown(
            double similarity,
            double importance,
            long updatedAtMillis,
            long nowMillis,
            ScoringWeights weights) {
        if (weights == null || weights.isPureCosine()) {
            return new ScoreBreakdown(similarity, similarity, 0.0, 0.0, similarity);
        }
        double simTerm = weights.similarityWeight() * similarity;
        double impTerm = weights.importanceWeight() * importance;
        double recTerm = 0.0;
        if (weights.recencyWeight() > 0.0) {
            long age = Math.max(0L, nowMillis - updatedAtMillis);
            double recency = Math.exp(-((double) age) / (double) weights.recencyHalfLifeMillis());
            recTerm = weights.recencyWeight() * recency;
        }
        double total = simTerm + impTerm + recTerm;
        return new ScoreBreakdown(similarity, simTerm, impTerm, recTerm, total);
    }

    public static double combinedScore(
            double similarity,
            double importance,
            long updatedAtMillis,
            long nowMillis,
            ScoringWeights weights) {
        return scoreBreakdown(similarity, importance, updatedAtMillis, nowMillis, weights).totalScore();
    }
}
