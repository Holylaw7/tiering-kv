package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.AppendEventResult;
import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.ConsolidateResult;
import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.MemoryStats;
import io.tieringkv.agentmemory.api.MemoryStore;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.SearchHit;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.codec.RecordTlv;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.index.ExactFlatIndex;
import io.tieringkv.agentmemory.index.HybridScorer;
import io.tieringkv.agentmemory.index.IndexBudgetManager;
import io.tieringkv.agentmemory.index.NamespaceIndexBundle;
import io.tieringkv.agentmemory.index.NamespaceIndexCatalog;
import io.tieringkv.agentmemory.store.KvMemoryRepository;
import io.tieringkv.storage.ExpirationMath;
import io.tieringkv.storage.StorageEngine;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * AI Agent Memory MVP-1 核心实现（K1 权威生命周期 + exact K2 + Working + 分桶 Episodic）：
 * <ul>
 *   <li>K1 铁律：写序 {@code WAL/StorageEngine -> ExactFlatIndex}，读命中强制回查权威记录 {@code live/version/TTL}；</li>
 *   <li>防暗坑细则 #2：{@code idempotency_key} 与已删版本追踪均采用严格有界 LRU，严禁无界堆增长；</li>
 *   <li>防暗坑细则 #3：超预算流式降级扫描严格使用 {@code top_k} 有界小顶堆，绝不在堆内攒全量候选。</li>
 * </ul>
 */
public final class DefaultMemoryStore implements MemoryStore {

    private static final int MAX_DELETED_VERSION_ENTRIES = 16_384;
    private static final String DEGRADED_NOTICE = "index budget exceeded; streaming exact fallback";
    private static final String TRUNCATED_NOTICE = "search results truncated";
    private static final String COLD_SKIPPED_NOTICE = "cold segments skipped (include_cold=false)";

    private final AgentMemoryConfig config;
    private final KvMemoryRepository repository;
    private final ScopeLocks scopeLocks;
    private final NamespaceIndexCatalog catalog;
    private final WorkingMemoryOps workingOps;
    private final EpisodicMemoryOps episodicOps;
    private final MemoryConsolidator consolidator;

    // 防暗坑细则 #2：有界 LRU 幂等缓存与已删版本追踪（杜绝无界堆增长）
    private final Map<String, IdempotencyReceipt> idempotencyLru;
    private final Map<String, Long> deletedVersionLru;
    private volatile boolean closed;

    public DefaultMemoryStore(
            StorageEngine storage,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry) {
        this(storage, config, tokenRegistry, System::currentTimeMillis, false);
    }

    public DefaultMemoryStore(
            StorageEngine storage,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry,
            LongSupplier clockMillis) {
        this(storage, config, tokenRegistry, clockMillis, false);
    }

    /** 生产扩展构造入口（R1）：强制要求启动头扫描成功完成后才放行数据面读写与检索。 */
    public static DefaultMemoryStore forExtension(
            StorageEngine storage,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry) {
        return new DefaultMemoryStore(storage, config, tokenRegistry, System::currentTimeMillis, true);
    }

    public DefaultMemoryStore(
            StorageEngine storage,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry,
            LongSupplier clockMillis,
            boolean requireStartupScan) {
        this.config = Objects.requireNonNull(config, "config required");
        this.repository = new KvMemoryRepository(storage, clockMillis);
        this.scopeLocks = new ScopeLocks();
        this.catalog = new NamespaceIndexCatalog(
                repository, config, tokenRegistry,
                NamespaceIndexCatalog.DEFAULT_SCAN_AWAIT_TIMEOUT_MILLIS,
                requireStartupScan);
        this.workingOps = new WorkingMemoryOps(repository, scopeLocks);
        this.episodicOps = new EpisodicMemoryOps(repository, scopeLocks, config);

        int maxIdem = Math.max(1, config.maxIdempotencyEntries());
        this.idempotencyLru = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, IdempotencyReceipt> eldest) {
                return size() > maxIdem;
            }
        });
        this.deletedVersionLru = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > MAX_DELETED_VERSION_ENTRIES;
            }
        });
        this.consolidator = new MemoryConsolidator(repository, scopeLocks, catalog, deletedVersionLru);
    }

    public void startBackgroundReconcile() {
        catalog.startBackgroundHeaderScan();
    }

    public void reconcileSync() {
        catalog.runHeaderScanSync();
    }

    public NamespaceIndexCatalog catalog() {
        return catalog;
    }

    @Override
    public MemoryRecord put(PutMemory request) {
        requireOpen();
        Objects.requireNonNull(request, "request required");
        MemoryScope scope = request.scope();
        String tenant = scope.tenantId();
        String agent = scope.agentId();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);

        return scopeLocks.withWriteLock(nsHash, () -> {
            requireOpen();
            // R1 + AM-P1-03 + AM-P2-03: 新建与更新路径均必须在维度与容量校验前完成启动头扫描（Fail-Closed）
            catalog.requireHeaderScanComplete();

            // AM-P2-08: 读/写/目录更新全程复用同一次时钟读，避免跨 TTL 边界漂移
            long now = repository.nowMillis();

            String idemKey = request.idempotencyKey();
            String idemSlotKey = idemKey == null ? null : (nsHash + "\0" + idemKey);
            String fingerprint = idemKey == null ? null : computePutFingerprint(request);

            if (idemSlotKey != null) {
                IdempotencyReceipt prev = idempotencyLru.get(idemSlotKey);
                if (prev != null) {
                    if (!prev.fingerprint.equals(fingerprint)) {
                        throw new MemoryException(MemoryException.Code.CONFLICT,
                                "idempotency_key was already used with a different payload");
                    }
                    Optional<MemoryRecord> existingIdem = repository.getRecord(
                            new MemoryKey(scope.withoutSession(), prev.recordId), false, now);
                    if (existingIdem.isPresent()) {
                        return existingIdem.get();
                    }
                }
            }

            String slotKey = request.slotKey();
            String requestedSupersedes = request.supersedesId();
            String recordId = request.id() != null
                    ? request.id()
                    : ("mem-" + UUID.randomUUID().toString().replace("-", ""));
            MemoryKey lookupKey = new MemoryKey(scope.withoutSession(), recordId);
            float[] emb = request.embeddingCopy();
            int established = catalog.establishedDim(nsHash);
            // 更新路径同步读取已有记录（若目录尚未确立维度则读出既有向量维度），杜绝异维混写
            Optional<MemoryRecord> existingOpt = repository.getRecord(
                    lookupKey, emb != null && established == 0, now);

            if (emb != null) {
                int effectiveDim = established;
                if (effectiveDim == 0 && existingOpt.isPresent() && existingOpt.get().hasEmbedding()) {
                    effectiveDim = existingOpt.get().embeddingDim();
                }
                if (effectiveDim > 0 && emb.length != effectiveDim) {
                    throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                            "embedding length " + emb.length
                                    + " does not match established dimension " + effectiveDim);
                }
            }

            if (existingOpt.isPresent()) {
                MemoryRecord existing = existingOpt.get();
                if (!Objects.equals(existing.scope().sessionId(), scope.sessionId())) {
                    throw new MemoryException(MemoryException.Code.FORBIDDEN,
                            "record id is not available in this scope");
                }
                if (slotKey != null) {
                    throw new MemoryException(MemoryException.Code.CONFLICT,
                            "slot_key writes must create a new record id; cannot overwrite existing record in place");
                }
                if (existing.isSuperseded() || catalog.isSuperseded(nsHash, existing.id())) {
                    throw new MemoryException(MemoryException.Code.CONFLICT,
                            "cannot overwrite a superseded historical record");
                }
            }

            // E4 槽位演化（不可变头链模型）：在写锁内解析当前活跃头、校验 supersedes_id 乐观并发并预留槽位预算
            String effectiveSupersedesId = null;
            MemoryRecord priorHeadToMark = null;
            if (slotKey != null) {
                String currentHeadId = catalog.currentSlotHead(nsHash, slotKey, now);
                if (currentHeadId != null) {
                    Optional<MemoryRecord> headOpt = repository.getRecord(
                            new MemoryKey(scope.withoutSession(), currentHeadId), true, now);
                    if (headOpt.isEmpty() || headOpt.get().isSuperseded()) {
                        catalog.clearSlotHeadIfMatches(nsHash, slotKey, currentHeadId);
                        currentHeadId = null;
                    } else {
                        priorHeadToMark = headOpt.get();
                    }
                }
                if (requestedSupersedes != null) {
                    if (currentHeadId == null || !currentHeadId.equals(requestedSupersedes)) {
                        throw new MemoryException(MemoryException.Code.CONFLICT,
                                "supersedes_id does not match current active head for slot_key");
                    }
                    effectiveSupersedesId = requestedSupersedes;
                } else {
                    effectiveSupersedesId = currentHeadId;
                }
            }

            if (existingOpt.isEmpty() && catalog.namespaceLiveCount(nsHash) >= config.maxRecordsPerNamespace()) {
                throw new MemoryException(MemoryException.Code.CAPACITY_EXCEEDED,
                        "namespace record count exceeds limit " + config.maxRecordsPerNamespace());
            }

            try (IndexBudgetManager.Reservation slotRes = catalog.reserveSlotMetadataBudget(
                    tenant, agent, slotKey, recordId, effectiveSupersedesId)) {
                String delVerKey = nsHash + "\0" + recordId;
                long existingVer = existingOpt.map(MemoryRecord::version).orElse(0L);
                Long prevDeletedVer = existingOpt.isPresent() ? null : deletedVersionLru.remove(delVerKey);
                // R4：基于 namespace 单调版本下界分配，彻底消除 TTL 过期/删除/LRU 淘汰后的 version=1 ABA
                long version = catalog.nextMonotonicVersion(
                        nsHash, existingVer, prevDeletedVer == null ? 0L : prevDeletedVer);
                long createdAt = existingOpt.map(MemoryRecord::createdAtMillis).orElse(now);

                long ttl = request.ttlMillis();
                long expiresAt = ttl == MemoryRecord.NO_EXPIRY
                        ? MemoryRecord.NO_EXPIRY
                        : ExpirationMath.saturatingDeadline(now, ttl);
                double norm = emb == null ? 0.0 : MemoryLimits.computeNorm(emb);

                List<RecordTlv.Entry> extTlv = slotKey != null
                        ? RecordTlv.withIdentityTags(List.of(), slotKey, effectiveSupersedesId, null)
                        : existingOpt.map(MemoryRecord::extTlvEntries).orElse(List.of());

                MemoryRecord toStore = MemoryRecord.fromOwnedEmbedding(
                        new MemoryKey(scope, recordId),
                        request.kind(),
                        request.text(),
                        emb,
                        norm,
                        request.metadata(),
                        request.importance(),
                        createdAt,
                        now,
                        expiresAt,
                        version,
                        idemKey,
                        extTlv);

                // K1 写序铁律：先写新头权威 KV/WAL（崩溃恢复可凭 0x0102 识别旧头已覆盖），再标记旧头 0x0103 并同步索引
                repository.putRecord(toStore, ttl);
                if (priorHeadToMark != null) {
                    List<RecordTlv.Entry> priorMarkedTlv = RecordTlv.withIdentityTags(
                            priorHeadToMark.extTlvEntries(),
                            priorHeadToMark.slotKey() != null ? priorHeadToMark.slotKey() : slotKey,
                            priorHeadToMark.supersedesId(),
                            recordId);
                    long priorNextVersion = catalog.nextMonotonicVersion(nsHash, priorHeadToMark.version(), 0L);
                    long priorRemainingTtl = priorHeadToMark.expiresAtMillis() == MemoryRecord.NO_EXPIRY
                            ? MemoryRecord.NO_EXPIRY
                            : Math.max(1L, ExpirationMath.remainingMillis(priorHeadToMark.expiresAtMillis(), now));
                    MemoryRecord priorMarked = MemoryRecord.fromOwnedEmbedding(
                            priorHeadToMark.key(),
                            priorHeadToMark.kind(),
                            priorHeadToMark.text(),
                            priorHeadToMark.embeddingCopy(),
                            priorHeadToMark.embeddingNorm(),
                            priorHeadToMark.metadata(),
                            priorHeadToMark.importance(),
                            priorHeadToMark.createdAtMillis(),
                            priorHeadToMark.updatedAtMillis(),
                            priorHeadToMark.expiresAtMillis(),
                            priorNextVersion,
                            priorHeadToMark.idempotencyKey(),
                            priorMarkedTlv);
                    repository.putRecord(priorMarked, priorRemainingTtl);
                    catalog.onRecordPut(priorMarked, false, now);
                }
                catalog.onRecordPut(toStore, existingOpt.isEmpty(), now, slotRes);

                if (idemSlotKey != null) {
                    idempotencyLru.put(idemSlotKey, new IdempotencyReceipt(recordId, fingerprint));
                }
                return toStore;
            }
        });
    }

    @Override
    public Optional<MemoryRecord> get(MemoryKey key, boolean includeEmbedding) {
        requireOpen();
        Objects.requireNonNull(key, "key required");
        return repository.getRecord(key, includeEmbedding);
    }

    @Override
    public Optional<MemoryRecord> getAndTouch(MemoryKey key, long touchTtlMillis, boolean includeEmbedding) {
        requireOpen();
        Objects.requireNonNull(key, "key required");
        catalog.requireHeaderScanComplete();
        return workingOps.getAndTouch(key, touchTtlMillis, includeEmbedding,
                (updated, nowMillis) -> catalog.onRecordPut(updated, false, nowMillis));
    }

    @Override
    public boolean delete(MemoryKey key) {
        requireOpen();
        Objects.requireNonNull(key, "key required");
        String tenant = key.scope().tenantId();
        String agent = key.scope().agentId();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);
        return scopeLocks.withWriteLock(nsHash, () -> {
            requireOpen();
            // R1/R2：删除路径同样等待启动头扫描完成，彻底闭合 scan-delta 对账窗口
            catalog.requireHeaderScanComplete();
            // R3：读取与目录删除复用同一 nowMillis，杜绝跨 TTL 边界双扣 liveCount
            long now = repository.nowMillis();
            Optional<MemoryRecord> existing = repository.getRecord(key, false, now);
            if (existing.isEmpty()) {
                return false;
            }
            repository.deleteRecord(key);
            deletedVersionLru.put(nsHash + "\0" + key.id(), existing.get().version());
            catalog.onRecordDelete(tenant, agent, key.id(), true, now);
            return true;
        });
    }

    @Override
    public SearchResult search(MemoryQuery query) {
        requireOpen();
        Objects.requireNonNull(query, "query required");
        catalog.requireHeaderScanComplete();
        String tenant = query.scope().tenantId();
        String agent = query.scope().agentId();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);

        int establishedDim = catalog.establishedDim(nsHash);
        if (establishedDim > 0 && query.embeddingDim() != establishedDim) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "query_embedding length " + query.embeddingDim()
                            + " does not match established dimension " + establishedDim);
        }

        // 含任意 metadataEquals 字段过滤时直接走有界流式精确扫描（不将全量 metadata 常驻堆）
        if (!query.metadataEquals().isEmpty()) {
            return streamingExactSearch(query, false);
        }

        // P1-01：启动扫描已完成且目录确认为空 namespace 时 O(1) 返回空结果
        if (catalog.isKnownEmptyNamespace(nsHash)) {
            return new SearchResult(List.of(), false, false, null);
        }

        // R6：单 namespace 已在当前代际证实超预算，直接走有界流式扫描，避免重复构建双扫
        if (catalog.isKnownOverBudget(nsHash)) {
            if (!query.includeCold()) {
                return new SearchResult(List.of(), false, false, COLD_SKIPPED_NOTICE);
            }
            catalog.recordStreamingFallback(tenant, nsHash);
            return streamingExactSearch(query, true);
        }

        long now = repository.nowMillis();
        int topK = query.topK();
        int overfetch = Math.min(topK + Math.min(10, topK), config.maxRecordsPerNamespace());

        List<ExactFlatIndex.Candidate> candidates = null;
        long searchedIndexGeneration = -1L;
        for (int attempt = 0; attempt < 2; attempt++) {
            NamespaceIndexBundle.IndexLease acquired = catalog.acquireLoadedLeaseIfClean(nsHash);
            if (acquired == null) {
                // K3：include_cold=false 时跳过已被内存预算逐出进入冷态的 namespace，不触发冷重建
                if (!query.includeCold() && catalog.isColdEvicted(nsHash)) {
                    return new SearchResult(List.of(), false, false, COLD_SKIPPED_NOTICE);
                }
                acquired = scopeLocks.withWriteLock(nsHash, () -> {
                    requireOpen();
                    NamespaceIndexBundle.IndexLease again = catalog.acquireLoadedLeaseIfClean(nsHash);
                    if (again != null) {
                        return again;
                    }
                    if (!query.includeCold() && catalog.isColdEvicted(nsHash)) {
                        return null;
                    }
                    if (catalog.isKnownOverBudget(nsHash)) {
                        catalog.recordStreamingFallback(tenant, nsHash);
                        return null;
                    }
                    return catalog.buildAndRegisterLease(tenant, agent);
                });
                if (acquired == null) {
                    if (!query.includeCold() && catalog.isColdEvicted(nsHash)) {
                        return new SearchResult(List.of(), false, false, COLD_SKIPPED_NOTICE);
                    }
                    return streamingExactSearch(query, true);
                }
                if (acquired.isEmpty()) {
                    return new SearchResult(List.of(), false, false, null);
                }
            }

            try (NamespaceIndexBundle.IndexLease lease = acquired) {
                if (lease.bundle().requiresStreamingExactFor(query)) {
                    return streamingExactSearch(query, false);
                }
                try {
                    // R5 + S4：在 Pin 租约保护下获取读锁并复核句柄代际与 dirty 状态
                    candidates = scopeLocks.withReadLock(nsHash, () -> {
                        if (!catalog.isHandleCurrentAndClean(nsHash, lease.generation())) {
                            return null;
                        }
                        return lease.bundle().search(query, now, overfetch);
                    });
                } catch (IllegalArgumentException ex) {
                    throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, ex.getMessage());
                }
                if (candidates != null) {
                    searchedIndexGeneration = lease.generation();
                    break;
                }
            }
        }
        if (candidates == null) {
            if (!query.includeCold()) {
                return new SearchResult(List.of(), false, false, COLD_SKIPPED_NOTICE);
            }
            // 极端高并发连续逐出场景直接降级流式精确扫描，绝不使用陈旧索引
            catalog.recordStreamingFallback(tenant, nsHash);
            return streamingExactSearch(query, true);
        }

        // K1 读命中回查权威记录（放锁后逐条回读校验 live/version/TTL/scope，彻底防过期/已删/旧分复活）
        List<SearchHit> hits = new ArrayList<>(Math.min(topK, candidates.size()));
        List<ExactFlatIndex.Candidate> staleToRemove = null;
        boolean anyTextTruncated = false;
        MemoryScope recheckScope = query.scope();
        for (ExactFlatIndex.Candidate cand : candidates) {
            if (hits.size() >= topK) {
                break;
            }
            Optional<MemoryRecord> liveOpt = repository.getRecord(new MemoryKey(recheckScope, cand.id()), false, now);
            if (liveOpt.isEmpty()) {
                if (staleToRemove == null) {
                    staleToRemove = new ArrayList<>();
                }
                staleToRemove.add(cand);
                continue;
            }
            MemoryRecord live = liveOpt.get();
            // AM-P2-01: 严格核对候选版本与权威记录版本一致，杜绝“新正文 + 旧相似度分数”混拼
            if (live.version() != cand.version()) {
                continue;
            }
            boolean liveSuperseded = live.isSuperseded() || catalog.isSuperseded(nsHash, live.id());
            if (live.isExpiredAt(now) || !matchesNonVectorFilters(live, query, now, liveSuperseded)) {
                if (live.isExpiredAt(now)) {
                    if (staleToRemove == null) {
                        staleToRemove = new ArrayList<>();
                    }
                    staleToRemove.add(cand);
                }
                continue;
            }
            SearchHit hit = toSearchHit(live, cand.score(), cand.similarity(), cand.source(),
                    liveSuperseded, now, query);
            if (hit.textTruncated()) {
                anyTextTruncated = true;
            }
            hits.add(hit);
        }

        // AM-P1-02 + R4: stale 清理严格在 namespace 写锁内按 (id, expectedVersion, indexGeneration) 条件移除
        if (staleToRemove != null && !staleToRemove.isEmpty()) {
            List<ExactFlatIndex.Candidate> toClean = staleToRemove;
            final long cleanupGen = searchedIndexGeneration;
            scopeLocks.withWriteLockVoid(nsHash, () -> {
                for (ExactFlatIndex.Candidate stale : toClean) {
                    catalog.removeStaleFromLoadedIndex(tenant, agent, stale.id(), stale.version(), cleanupGen);
                }
            });
        }

        String notice = anyTextTruncated ? TRUNCATED_NOTICE : null;
        return new SearchResult(hits, anyTextTruncated, false, notice);
    }

    /**
     * 有界流式精确扫描（防暗坑细则 #3）：
     * 严禁在堆内收集全部候选，严格维护容量 {@code top_k} 的小顶堆。
     */
    private SearchResult streamingExactSearch(MemoryQuery query, boolean degradedBudget) {
        String tenant = query.scope().tenantId();
        String agent = query.scope().agentId();
        int topK = query.topK();
        long now = repository.nowMillis();
        double qNorm = HybridScorer.queryNorm(query);
        int qDim = query.embeddingDim();

        PriorityQueue<StreamingHit> heap = new PriorityQueue<>(topK + 1, (a, b) -> {
            int cmp = Double.compare(a.score, b.score);
            if (cmp != 0) {
                return cmp;
            }
            return b.record.id().compareTo(a.record.id());
        });

        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);
        repository.scanNamespaceRecords(tenant, agent, true, rec -> {
            if (!rec.hasEmbedding() || rec.isExpiredAt(now)) {
                return;
            }
            if (rec.embeddingDim() != qDim) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "query_embedding length " + qDim
                                + " does not match established dimension " + rec.embeddingDim());
            }
            boolean recSuperseded = rec.isSuperseded() || catalog.isSuperseded(nsHash, rec.id());
            if (!matchesNonVectorFilters(rec, query, now, recSuperseded)) {
                return;
            }
            float[] vec = rec.embeddingCopy();
            double sim = HybridScorer.cosineFlat(query, qNorm, vec, 0, qDim, rec.embeddingNorm());
            double score = HybridScorer.combinedScore(
                    sim, rec.importance(), rec.updatedAtMillis(), now, query.weights());
            // 释放向量数组引用后再入有界小顶堆，保证堆内仅存最多 topK 条轻记录
            MemoryRecord light = stripEmbedding(rec);
            StreamingHit candidate = new StreamingHit(light, score, sim, recSuperseded);
            if (heap.size() < topK) {
                heap.offer(candidate);
            } else {
                StreamingHit worst = heap.peek();
                int cmp = Double.compare(candidate.score, worst.score);
                if (cmp > 0 || (cmp == 0 && candidate.record.id().compareTo(worst.record.id()) < 0)) {
                    heap.poll();
                    heap.offer(candidate);
                }
            }
        });

        List<StreamingHit> ordered = new ArrayList<>(heap);
        ordered.sort((a, b) -> {
            int cmp = Double.compare(b.score, a.score);
            return cmp != 0 ? cmp : a.record.id().compareTo(b.record.id());
        });

        List<SearchHit> hits = new ArrayList<>(ordered.size());
        boolean anyTextTruncated = false;
        for (StreamingHit sh : ordered) {
            SearchHit hit = toSearchHit(sh.record, sh.score, sh.similarity, "streaming_exact",
                    sh.superseded, now, query);
            if (hit.textTruncated()) {
                anyTextTruncated = true;
            }
            hits.add(hit);
        }
        String notice = buildNotice(degradedBudget, anyTextTruncated);
        return new SearchResult(hits, anyTextTruncated, degradedBudget, notice);
    }

    private boolean matchesNonVectorFilters(
            MemoryRecord rec, MemoryQuery query, long now, boolean isSuperseded) {
        if (rec.isExpiredAt(now)) {
            return false;
        }
        if (!query.includeSuperseded() && isSuperseded) {
            return false;
        }
        if (query.slotKey() != null && !query.slotKey().equals(rec.slotKey())) {
            return false;
        }
        if (query.scope().sessionId() != null
                && !query.scope().sessionId().equals(rec.scope().sessionId())) {
            return false;
        }
        if (query.kinds() != null && !query.kinds().isEmpty() && !query.kinds().contains(rec.kind())) {
            return false;
        }
        if (query.minImportance() != null && rec.importance() < query.minImportance()) {
            return false;
        }
        if (query.sinceMillis() != null && rec.updatedAtMillis() < query.sinceMillis()) {
            return false;
        }
        if (!query.requiredTags().isEmpty()) {
            java.util.Set<String> recTags = ExactFlatIndex.parseTagSet(rec.metadata());
            if (!ExactFlatIndex.containsAllTags(recTags, query.requiredTags())) {
                return false;
            }
        }
        if (!query.metadataEquals().isEmpty()) {
            Map<String, String> meta = rec.metadata();
            for (Map.Entry<String, String> e : query.metadataEquals().entrySet()) {
                if (!e.getValue().equals(meta.get(e.getKey()))) {
                    return false;
                }
            }
        }
        return true;
    }

    private SearchHit toSearchHit(
            MemoryRecord rec,
            double score,
            double similarity,
            String source,
            boolean superseded,
            long nowMillis,
            MemoryQuery query) {
        String text = rec.text();
        int snippetMax = config.snippetMaxChars();
        boolean truncated = text.length() > snippetMax;
        String snippet = truncated ? text.substring(0, snippetMax) : text;
        SearchHit.Explain explain = null;
        if (query.explain()) {
            HybridScorer.ScoreBreakdown bd = HybridScorer.scoreBreakdown(
                    similarity, rec.importance(), rec.updatedAtMillis(), nowMillis, query.weights());
            explain = new SearchHit.Explain(
                    bd.similarity(),
                    bd.similarityTerm(),
                    bd.importanceTerm(),
                    bd.recencyTerm(),
                    bd.totalScore(),
                    source == null ? "exact_index" : source);
        }
        return new SearchHit(
                rec.id(),
                score,
                similarity,
                rec.kind(),
                snippet,
                truncated,
                rec.metadata(),
                rec.importance(),
                rec.createdAtMillis(),
                rec.updatedAtMillis(),
                rec.slotKey(),
                rec.supersedesId(),
                superseded,
                explain);
    }

    private static MemoryRecord stripEmbedding(MemoryRecord rec) {
        if (!rec.hasEmbedding()) {
            return rec;
        }
        return MemoryRecord.fromOwnedEmbedding(
                rec.key(), rec.kind(), rec.text(), null, rec.embeddingNorm(),
                rec.metadata(), rec.importance(), rec.createdAtMillis(),
                rec.updatedAtMillis(), rec.expiresAtMillis(), rec.version(), rec.idempotencyKey(),
                rec.extTlvEntries());
    }

    private static String buildNotice(boolean degraded, boolean truncated) {
        if (degraded && truncated) {
            return DEGRADED_NOTICE + "; " + TRUNCATED_NOTICE;
        }
        if (degraded) {
            return DEGRADED_NOTICE;
        }
        if (truncated) {
            return TRUNCATED_NOTICE;
        }
        return null;
    }

    @Override
    public MemoryStats statsForTenant(String tenantId) {
        requireOpen();
        return catalog.statsForTenant(tenantId);
    }

    @Override
    public MemoryStats statsForNamespace(MemoryScope namespaceScope) {
        requireOpen();
        Objects.requireNonNull(namespaceScope, "namespaceScope required");
        return catalog.statsForNamespace(namespaceScope.tenantId(), namespaceScope.agentId());
    }

    @Override
    public AppendEventResult appendEvent(MemoryScope sessionScope, String eventJson, Integer maxEventsPerBucket) {
        requireOpen();
        return episodicOps.appendEvent(sessionScope, eventJson, maxEventsPerBucket);
    }

    @Override
    public SessionEventsPage recentEvents(MemoryScope sessionScope, String afterId, int limit) {
        requireOpen();
        return episodicOps.recentEvents(sessionScope, afterId, limit);
    }

    @Override
    public ConsolidateResult consolidate(ConsolidateRequest request) {
        requireOpen();
        return consolidator.consolidate(request, this::requireOpen);
    }

    private void requireOpen() {
        if (closed) {
            throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE, "memory store is closed");
        }
    }

    @Override
    public void close() {
        closed = true;
        catalog.close();
        idempotencyLru.clear();
        deletedVersionLru.clear();
    }

    private static String computePutFingerprint(PutMemory req) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updateStr(md, req.scope().tenantId());
            updateStr(md, req.scope().agentId());
            updateStr(md, req.scope().sessionId());
            updateStr(md, req.id());
            updateStr(md, req.slotKey());
            updateStr(md, req.supersedesId());
            md.update(req.kind().code());
            updateStr(md, req.text());
            ByteBuffer num = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
            num.putDouble(req.importance());
            num.putLong(req.ttlMillis());
            md.update(num.array());
            TreeMap<String, String> sortedMeta = new TreeMap<>(req.metadata());
            for (Map.Entry<String, String> e : sortedMeta.entrySet()) {
                updateStr(md, e.getKey());
                updateStr(md, e.getValue());
            }
            float[] emb = req.embeddingCopy();
            if (emb != null) {
                ByteBuffer eb = ByteBuffer.allocate(emb.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                for (float v : emb) {
                    eb.putFloat(v);
                }
                md.update(eb.array());
            }
            byte[] digest = md.digest();
            char[] hex = "0123456789abcdef".toCharArray();
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = hex[v >>> 4];
                out[i * 2 + 1] = hex[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void updateStr(MessageDigest md, String s) {
        if (s == null) {
            md.update((byte) 0);
            return;
        }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        md.update((byte) 1);
        md.update((byte) (b.length >>> 24));
        md.update((byte) (b.length >>> 16));
        md.update((byte) (b.length >>> 8));
        md.update((byte) b.length);
        md.update(b);
    }

    private record IdempotencyReceipt(String recordId, String fingerprint) {
    }

    private record StreamingHit(MemoryRecord record, double score, double similarity, boolean superseded) {
    }
}
