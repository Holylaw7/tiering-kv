package io.tieringkv.agentmemory.api;

import java.util.Optional;

/**
 * AI Agent Memory 核心语义接口（MVP-1）：
 * 统一承载 Working（{@code getAndTouch} 滑窗 TTL）、Episodic（分桶 Stream）与 Semantic（K1+exact K2）。
 */
public interface MemoryStore extends AutoCloseable {

    MemoryRecord put(PutMemory request);

    Optional<MemoryRecord> get(MemoryKey key, boolean includeEmbedding);

    /** Working 滑窗续租：在 namespace 串行锁内严格“只延长不缩短”（IB-4）。 */
    Optional<MemoryRecord> getAndTouch(MemoryKey key, long touchTtlMillis, boolean includeEmbedding);

    boolean delete(MemoryKey key);

    SearchResult search(MemoryQuery query);

    MemoryStats statsForTenant(String tenantId);

    MemoryStats statsForNamespace(MemoryScope namespaceScope);

    AppendEventResult appendEvent(MemoryScope sessionScope, String eventJson, Integer maxEventsPerBucket);

    SessionEventsPage recentEvents(MemoryScope sessionScope, String afterId, int limit);

    @Override
    void close();
}
