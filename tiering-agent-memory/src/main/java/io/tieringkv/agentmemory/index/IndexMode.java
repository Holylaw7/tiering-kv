package io.tieringkv.agentmemory.index;

import java.util.Locale;

/**
 * K2 向量检索索引模式（v7.4.0 MVP-2 / D2-A）：
 * <ul>
 *   <li>{@link #EXACT}：默认精确扁平余弦扫描（{@code recall@10 = 1.0}）；</li>
 *   <li>{@link #HNSW_SQ8_RERANK}：ANN 推荐默认档，SQ8 图导航 + FP32 两阶段精确重排（未过滤 {@code recall@10 >= 0.90}，
 *       过滤/混合权重直接走段内 FP32 精确回退）；</li>
 *   <li>{@link #HNSW_SQ8}：纯 SQ8 省内存档（约降 75% 向量常驻内存，过滤/混合权重回退有界流式精确扫描）；</li>
 *   <li>{@link #HNSW}：纯 FP32 分段 HNSW 图。</li>
 * </ul>
 */
public enum IndexMode {

    EXACT("exact", false, false, true),
    HNSW("hnsw", true, false, true),
    HNSW_SQ8("hnsw_sq8", true, true, false),
    HNSW_SQ8_RERANK("hnsw_sq8_rerank", true, true, true);

    private final String configValue;
    private final boolean annEnabled;
    private final boolean usesSq8;
    private final boolean retainsFloat32;

    IndexMode(String configValue, boolean annEnabled, boolean usesSq8, boolean retainsFloat32) {
        this.configValue = configValue;
        this.annEnabled = annEnabled;
        this.usesSq8 = usesSq8;
        this.retainsFloat32 = retainsFloat32;
    }

    public String configValue() {
        return configValue;
    }

    public boolean isAnnEnabled() {
        return annEnabled;
    }

    public boolean usesSq8() {
        return usesSq8;
    }

    public boolean retainsFloat32() {
        return retainsFloat32;
    }

    public static IndexMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return EXACT;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (IndexMode m : values()) {
            if (m.configValue.equals(norm)) {
                return m;
            }
        }
        throw new IllegalArgumentException(
                "agent-memory.index-mode must be one of [exact, hnsw, hnsw_sq8, hnsw_sq8_rerank], got: " + raw);
    }
}
