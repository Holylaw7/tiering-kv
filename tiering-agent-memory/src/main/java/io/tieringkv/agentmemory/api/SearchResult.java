package io.tieringkv.agentmemory.api;

import java.util.List;

/** 语义检索结果信封，显式暴露 {@code truncated / degraded / notice}。 */
public record SearchResult(
        List<SearchHit> hits,
        boolean truncated,
        boolean degraded,
        String notice) {

    public SearchResult {
        hits = hits == null ? List.of() : List.copyOf(hits);
    }
}
