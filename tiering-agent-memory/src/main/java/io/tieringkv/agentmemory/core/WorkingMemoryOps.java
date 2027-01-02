package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.store.KvMemoryRepository;
import io.tieringkv.storage.ExpirationMath;

import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * Working 记忆滑动 TTL 原子组合操作（IB-4）：
 * 在 namespace 写锁内严格执行<strong>只延长不缩短</strong>——永不过期或现有剩余 TTL 更长时绝不缩短；
 * 触发延长时同步更新 K1 记录的 {@code expiresAtMillis}、{@code updatedAtMillis} 与 KV TTL。
 */
public final class WorkingMemoryOps {

    private final KvMemoryRepository repository;
    private final ScopeLocks scopeLocks;

    public WorkingMemoryOps(KvMemoryRepository repository, ScopeLocks scopeLocks) {
        this.repository = Objects.requireNonNull(repository, "repository required");
        this.scopeLocks = Objects.requireNonNull(scopeLocks, "scopeLocks required");
    }

    public Optional<MemoryRecord> getAndTouch(
            MemoryKey key,
            long touchTtlMillis,
            boolean includeEmbedding,
            BiConsumer<MemoryRecord, Long> onUpdated) {
        MemoryLimits.validateTtlMillis(touchTtlMillis);
        String nsHash = NamespaceKeys.namespaceHash(key.scope().tenantId(), key.scope().agentId());
        return scopeLocks.withWriteLock(nsHash, () -> {
            // AM-P2-08: 读/写/目录回调全程复用同一次 now，杜绝跨 TTL 边界续活导致 liveCount 漂移
            long now = repository.nowMillis();
            Optional<MemoryRecord> existingOpt = repository.getRecord(key, true, now);
            if (existingOpt.isEmpty()) {
                return Optional.empty();
            }
            MemoryRecord existing = existingOpt.get();
            long currentExpires = existing.expiresAtMillis();
            if (currentExpires == MemoryRecord.NO_EXPIRY) {
                return Optional.of(stripEmbeddingIfNeeded(existing, includeEmbedding));
            }
            long candidateExpires = ExpirationMath.saturatingDeadline(now, touchTtlMillis);
            if (candidateExpires <= currentExpires) {
                // 只延长不缩短
                return Optional.of(stripEmbeddingIfNeeded(existing, includeEmbedding));
            }
            long effectiveTtl = ExpirationMath.remainingMillis(candidateExpires, now);
            MemoryRecord updated = MemoryRecord.fromOwnedEmbedding(
                    existing.key(),
                    existing.kind(),
                    existing.text(),
                    existing.embeddingCopy(),
                    existing.embeddingNorm(),
                    existing.metadata(),
                    existing.importance(),
                    existing.createdAtMillis(),
                    now,
                    candidateExpires,
                    existing.version() + 1L,
                    existing.idempotencyKey(),
                    existing.extTlvEntries());
            repository.putRecord(updated, effectiveTtl);
            if (onUpdated != null) {
                onUpdated.accept(updated, now);
            }
            return Optional.of(stripEmbeddingIfNeeded(updated, includeEmbedding));
        });
    }

    private static MemoryRecord stripEmbeddingIfNeeded(MemoryRecord record, boolean includeEmbedding) {
        if (includeEmbedding || !record.hasEmbedding()) {
            return record;
        }
        return MemoryRecord.fromOwnedEmbedding(
                record.key(),
                record.kind(),
                record.text(),
                null,
                record.embeddingNorm(),
                record.metadata(),
                record.importance(),
                record.createdAtMillis(),
                record.updatedAtMillis(),
                record.expiresAtMillis(),
                record.version(),
                record.idempotencyKey(),
                record.extTlvEntries());
    }
}
