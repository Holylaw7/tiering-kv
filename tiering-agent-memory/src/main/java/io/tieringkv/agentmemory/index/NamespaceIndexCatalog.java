package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryStats;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.store.KvMemoryRepository;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 全局 Namespace 元数据与 K2/K3 分段内存索引目录（PR #9 R1–R8 + PR #10 S2/S3/S4/S5）：
 * <ul>
 *   <li>严格单向锁序：{@code ScopeLocks -> NamespaceIndexCatalog.lock -> IndexBudgetManager.lock -> SegmentCatalog.lock}；</li>
 *   <li>所有 K1 扫描与段/HNSW 图构建均在锁外执行，并通过 {@link IndexBudgetManager} 先做分配前预留与异常自动回滚；</li>
 *   <li>读路径经 {@link NamespaceIndexBundle.IndexLease} Pin 保护；逐出遇在途读进入 {@code EVICTING_PINNED}，
 *       其字节继续计入账本直至最后一次 {@code lease.close()} 使 {@code pin -> 0} 才释放（护栏 1）；</li>
 *   <li>保留全部 PR #9 不变量：生产强制启动头扫描 Fail-Closed（R1/R2）、单调版本防 ABA（R4）、
 *       读锁代际校验（R5）、超预算代际缓存（R6）、close 二次校验（R7）、按 {@code nsHash} 降级追踪（R8）、
 *       只读 {@code indexLookup} 零 LRU 扰动（Session 3）与空 namespace 零登记回收（P1-01）。</li>
 * </ul>
 */
public final class NamespaceIndexCatalog implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NamespaceIndexCatalog.class);
    public static final long DEFAULT_SCAN_AWAIT_TIMEOUT_MILLIS = 30_000L;
    private static final int MAX_EVICTED_NS_VERSION_ENTRIES = 16_384;
    private static final double REBUILD_TOMBSTONE_THRESHOLD = 0.50;

    /** 兼容既有调用点的句柄视图。 */
    public record LoadedIndexHandle(ExactFlatIndex index, long generation, boolean empty) {
        public static final LoadedIndexHandle EMPTY = new LoadedIndexHandle(null, -1L, true);
    }

    private final KvMemoryRepository repository;
    private final AgentMemoryConfig config;
    private final TokenRegistry tokenRegistry;
    private final long scanAwaitTimeoutMillis;
    private final boolean requireStartupScan;
    private final IndexBudgetManager budgetManager;
    private final SegmentCatalog segmentCatalog;

    private final Object lock = new Object();
    private final Map<String, NamespaceState> namespaces = new HashMap<>();
    /** 仅数据面检索/构建访问，{@code accessOrder=true} 严格维护淘汰顺序。 */
    private final LinkedHashMap<String, NamespaceIndexBundle> lruBundles = new LinkedHashMap<>(64, 0.75f, true);
    /** 只读统计、代际核验与删除/stale 清理专用伴随表，绝不扰动 LRU 淘汰序（Session 3）。 */
    private final Map<String, NamespaceIndexBundle> bundleLookup = new HashMap<>();
    /** R8：按 nsHash 粒度追踪降级原因，杜绝同租户小 namespace 抹除大 namespace 降级态。 */
    private final Map<String, DegradedEntry> degradedNamespaces = new HashMap<>();
    /** R4：有界 LRU 记住已回收空 namespace 的历史最大版本号，防删除/过期后重建回落 version=1 ABA。 */
    private final LinkedHashMap<String, Long> evictedNsMaxVersions = new LinkedHashMap<>(64, 0.75f, true);
    private long evictedOverflowVersionFloor;

    private final AtomicLong nextIndexGeneration = new AtomicLong(0L);
    private final AtomicLong nextSegmentId = new AtomicLong(0L);
    private long fallbackScansTotal;
    private long consolidateRunsTotal;
    private long consolidateMergedTotal;
    private long consolidateDeletedTotal;

    private final AtomicBoolean scanStarted = new AtomicBoolean(false);
    private final CountDownLatch startupScanDone = new CountDownLatch(1);
    private volatile boolean scanFailed;
    private volatile boolean scanCompleted;
    private volatile Thread scanThread;
    private boolean scanInProgress;
    private Map<String, DeltaMutation> scanDelta;
    private volatile boolean closed;

    public NamespaceIndexCatalog(
            KvMemoryRepository repository,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry) {
        this(repository, config, tokenRegistry, DEFAULT_SCAN_AWAIT_TIMEOUT_MILLIS, false);
    }

    public NamespaceIndexCatalog(
            KvMemoryRepository repository,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry,
            long scanAwaitTimeoutMillis) {
        this(repository, config, tokenRegistry, scanAwaitTimeoutMillis, false);
    }

    public NamespaceIndexCatalog(
            KvMemoryRepository repository,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry,
            long scanAwaitTimeoutMillis,
            boolean requireStartupScan) {
        this.repository = Objects.requireNonNull(repository, "repository required");
        this.config = Objects.requireNonNull(config, "config required");
        this.tokenRegistry = Objects.requireNonNull(tokenRegistry, "tokenRegistry required");
        this.scanAwaitTimeoutMillis = Math.max(100L, scanAwaitTimeoutMillis);
        this.requireStartupScan = requireStartupScan;
        this.budgetManager = new IndexBudgetManager(
                config.indexBudgetBytes(), config.enforceTenantQuota(), tokenRegistry);
        this.segmentCatalog = new SegmentCatalog();
    }

    public IndexBudgetManager budgetManager() {
        return budgetManager;
    }

    public SegmentCatalog segmentCatalog() {
        return segmentCatalog;
    }

    /** 异步启动轻量头扫描（IB-2），绝不阻塞节点端口开放。 */
    public void startBackgroundHeaderScan() {
        if (!scanStarted.compareAndSet(false, true)) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                startupScanDone.countDown();
                return;
            }
            scanInProgress = true;
            scanDelta = new HashMap<>();
        }
        Thread t = new Thread(this::runHeaderScan, "agent-memory-header-scan");
        t.setDaemon(true);
        this.scanThread = t;
        t.start();
    }

    /** 同步执行一次轻量头扫描（单测或显式对账使用）。 */
    public void runHeaderScanSync() {
        if (!scanStarted.compareAndSet(false, true)) {
            awaitHeaderScan();
            return;
        }
        synchronized (lock) {
            if (closed) {
                startupScanDone.countDown();
                return;
            }
            scanInProgress = true;
            scanDelta = new HashMap<>();
        }
        runHeaderScan();
    }

    private void runHeaderScan() {
        long startNs = System.nanoTime();
        Map<String, ScannedNamespace> scanned = new HashMap<>();
        boolean failed = false;
        try {
            repository.scanAllRecordHeaders(() -> closed, header -> {
                String nsHash = NamespaceKeys.namespaceHash(header.tenantId(), header.agentId());
                ScannedNamespace sn = scanned.computeIfAbsent(nsHash,
                        k -> new ScannedNamespace(header.tenantId(), header.agentId(), nsHash));
                sn.liveIds.add(header.recordId());
                if (header.version() > sn.maxVersion) {
                    sn.maxVersion = header.version();
                }
                if (header.slotKey() != null) {
                    sn.slottedRecords.put(header.recordId(), new ScannedSlotMeta(header.version(), header.slotKey()));
                }
                if (header.isSuperseded()) {
                    sn.supersededIds.add(header.recordId());
                }
                if (header.supersedesId() != null) {
                    sn.supersededIds.add(header.supersedesId());
                }
                if (header.hasEmbedding() && header.embeddingDim() > 0) {
                    if (sn.establishedDim == 0) {
                        sn.establishedDim = header.embeddingDim();
                    } else if (sn.establishedDim != header.embeddingDim()) {
                        OpsStructuredLog.warn(log, OpsEventCode.GENERAL,
                                "Detected conflicting embedding dimensions during startup header scan",
                                OpsStructuredLog.KV_MODULE, "agent-memory",
                                "tenant", header.tenantId(),
                                "agent", header.agentId(),
                                "expectedDim", sn.establishedDim,
                                "actualDim", header.embeddingDim());
                    }
                }
                if (header.expiresAtMillis() != MemoryRecord.NO_EXPIRY) {
                    sn.expiring.put(header.recordId(), header.expiresAtMillis());
                } else {
                    sn.expiring.remove(header.recordId());
                }
            });
        } catch (Throwable t) {
            failed = true;
            this.scanFailed = true;
            if (t instanceof VirtualMachineError vme) {
                throw vme;
            }
            OpsStructuredLog.warn(log, OpsEventCode.GENERAL, t,
                    "Background startup header scan failed; capacity/dimension checks will fail closed",
                    OpsStructuredLog.KV_MODULE, "agent-memory");
        } finally {
            long now = repository.nowMillis();
            int liveNamespaceCount = 0;
            synchronized (lock) {
                if (closed || failed) {
                    if (scanDelta != null) {
                        scanDelta.clear();
                        scanDelta = null;
                    }
                    scanInProgress = false;
                } else {
                    if (scanDelta != null) {
                        for (DeltaMutation delta : scanDelta.values()) {
                            ScannedNamespace sn = scanned.computeIfAbsent(delta.nsHash,
                                    k -> new ScannedNamespace(delta.tenantId, delta.agentId, delta.nsHash));
                            if (delta.version > sn.maxVersion) {
                                sn.maxVersion = delta.version;
                            }
                            if (delta.deleted) {
                                sn.liveIds.remove(delta.recordId);
                                sn.expiring.remove(delta.recordId);
                                sn.slottedRecords.remove(delta.recordId);
                                sn.supersededIds.remove(delta.recordId);
                            } else {
                                sn.liveIds.add(delta.recordId);
                                if (delta.expiresAtMillis != MemoryRecord.NO_EXPIRY) {
                                    sn.expiring.put(delta.recordId, delta.expiresAtMillis);
                                } else {
                                    sn.expiring.remove(delta.recordId);
                                }
                                if (delta.slotKey != null) {
                                    sn.slottedRecords.put(delta.recordId,
                                            new ScannedSlotMeta(delta.version, delta.slotKey));
                                } else {
                                    sn.slottedRecords.remove(delta.recordId);
                                }
                                if (delta.supersededById != null) {
                                    sn.supersededIds.add(delta.recordId);
                                }
                                if (delta.supersedesId != null) {
                                    sn.supersededIds.add(delta.supersedesId);
                                }
                            }
                        }
                        scanDelta.clear();
                        scanDelta = null;
                    }
                    for (ScannedNamespace sn : scanned.values()) {
                        Iterator<Map.Entry<String, Long>> it = sn.expiring.entrySet().iterator();
                        while (it.hasNext()) {
                            Map.Entry<String, Long> e = it.next();
                            if (e.getValue() <= now) {
                                sn.liveIds.remove(e.getKey());
                                sn.slottedRecords.remove(e.getKey());
                                sn.supersededIds.remove(e.getKey());
                                it.remove();
                            }
                        }
                        if (sn.liveIds.isEmpty() && sn.expiring.isEmpty()) {
                            if (sn.maxVersion > 0L) {
                                recordEvictedVersionLocked(sn.nsHash, sn.maxVersion);
                            }
                            continue;
                        }
                        NamespaceState state = namespaces.computeIfAbsent(
                                sn.nsHash, k -> new NamespaceState(sn.tenantId, sn.agentId, sn.nsHash));
                        state.liveCount = sn.liveIds.size();
                        if (sn.establishedDim > 0 && state.establishedDim == 0) {
                            state.establishedDim = sn.establishedDim;
                        }
                        if (sn.maxVersion > state.maxVersion) {
                            state.maxVersion = sn.maxVersion;
                        }
                        state.expiringDeadlines.clear();
                        state.expiringDeadlines.putAll(sn.expiring);
                        state.recomputeEarliestExpiry();
                        state.rebuildSlotTracking(sn.liveIds, sn.slottedRecords, sn.supersededIds);
                        syncSlotMetaBudgetLocked(state);
                        liveNamespaceCount++;
                    }
                    scanInProgress = false;
                    scanCompleted = true;
                }
            }
            startupScanDone.countDown();
            if (!closed && !failed) {
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                OpsStructuredLog.info(log, OpsEventCode.GENERAL,
                        "Agent memory startup header scan finished",
                        OpsStructuredLog.KV_MODULE, "agent-memory",
                        "namespaces", liveNamespaceCount,
                        "elapsedMs", elapsedMs);
            }
        }
    }

    public boolean awaitHeaderScan() {
        if (closed) {
            return false;
        }
        if (!scanStarted.get()) {
            return !requireStartupScan;
        }
        try {
            boolean done = startupScanDone.await(scanAwaitTimeoutMillis, TimeUnit.MILLISECONDS);
            return done && !scanFailed && !closed;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void requireHeaderScanComplete() {
        if (!awaitHeaderScan()) {
            throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE,
                    closed ? "agent memory catalog is closed"
                            : "startup header scan did not complete; retry once initialization finishes");
        }
    }

    public String indexScanState() {
        if (scanFailed) {
            return "failed";
        }
        if (scanCompleted) {
            return "completed";
        }
        if (scanStarted.get()) {
            return "in_progress";
        }
        return requireStartupScan ? "pending" : "completed";
    }

    public long nextMonotonicVersion(String nsHash, long existingVersion, long deletedVersion) {
        synchronized (lock) {
            long floor = Math.max(existingVersion, deletedVersion);
            NamespaceState state = namespaces.get(nsHash);
            if (state != null) {
                floor = Math.max(floor, state.maxVersion);
            } else {
                Long evictedMax = evictedNsMaxVersions.get(nsHash);
                if (evictedMax != null) {
                    floor = Math.max(floor, evictedMax);
                } else {
                    floor = Math.max(floor, evictedOverflowVersionFloor);
                }
            }
            long next = floor + 1L;
            if (state != null) {
                state.maxVersion = next;
            }
            return next;
        }
    }

    public long currentNamespaceGeneration(String nsHash) {
        synchronized (lock) {
            NamespaceState state = namespaces.get(nsHash);
            return state == null ? 0L : state.namespaceGeneration;
        }
    }

    /**
     * E4：写入带 {@code slot_key} 的记录前在 {@link IndexBudgetManager} 预留增量槽位元数据字节
     * （不足时逐出同租户未 Pin 索引句柄，仍不足则抛 {@code CAPACITY_EXCEEDED} 绝不绕过全局/租户硬预算）。
     */
    public IndexBudgetManager.Reservation reserveSlotMetadataBudget(
            String tenantId,
            String agentId,
            String slotKey,
            String recordId,
            String supersedesId) {
        if (slotKey == null) {
            return null;
        }
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        long needed = NamespaceState.estimateSlotWriteDeltaBytes(slotKey, recordId, supersedesId);
        synchronized (lock) {
            if (closed) {
                throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE, "agent memory catalog is closed");
            }
            NamespaceState state = namespaces.get(nsHash);
            if (state != null && state.recordSlotKey.size() >= config.maxRecordsPerNamespace()
                    && !state.recordSlotKey.containsKey(recordId)) {
                throw new MemoryException(MemoryException.Code.CAPACITY_EXCEEDED,
                        "namespace slot metadata count exceeds limit " + config.maxRecordsPerNamespace());
            }
            IndexBudgetManager.Reservation res = reserveWithEvictionLocked(
                    tenantId, nsHash, IndexBudgetManager.BudgetCategory.MANIFEST, needed);
            if (res == null) {
                budgetManager.recordBudgetRejection();
                throw new MemoryException(MemoryException.Code.CAPACITY_EXCEEDED,
                        "index budget exceeded for slot metadata");
            }
            return res;
        }
    }

    /** 查询某 namespace 下指定 {@code slot_key} 当前存活的活跃头记录 ID（无或已过期返回 {@code null}）。 */
    public String currentSlotHead(String nsHash, String slotKey, long nowMillis) {
        if (slotKey == null) {
            return null;
        }
        synchronized (lock) {
            if (closed) {
                return null;
            }
            NamespaceState state = namespaces.get(nsHash);
            if (state == null) {
                return null;
            }
            state.purgeExpired(nowMillis);
            syncSlotMetaBudgetLocked(state);
            String head = state.slotHeads.get(slotKey);
            pruneIfEmptyLocked(nsHash);
            return head;
        }
    }

    /** 判断某记录是否已被更新的槽位头覆盖（superseded）。 */
    public boolean isSuperseded(String nsHash, String recordId) {
        if (recordId == null) {
            return false;
        }
        synchronized (lock) {
            if (closed) {
                return false;
            }
            NamespaceState state = namespaces.get(nsHash);
            return state != null && state.supersededIds.contains(recordId);
        }
    }

    /** 当 K1 回读发现槽位头已不存在或过期时，清理陈旧头指针并归还预算字节（绝不复活旧版本）。 */
    public void clearSlotHeadIfMatches(String nsHash, String slotKey, String expectedHeadId) {
        if (slotKey == null || expectedHeadId == null) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                return;
            }
            NamespaceState state = namespaces.get(nsHash);
            if (state == null) {
                return;
            }
            if (expectedHeadId.equals(state.slotHeads.get(slotKey))) {
                state.slotHeads.remove(slotKey);
                state.recordSlotKey.remove(expectedHeadId);
                syncSlotMetaBudgetLocked(state);
                pruneIfEmptyLocked(nsHash);
            }
        }
    }

    /** 仅测试与诊断使用：返回指定 namespace 当前由 {@link IndexBudgetManager} 记账的槽位元数据字节。 */
    public long slotMetadataAccountedBytes(String nsHash) {
        synchronized (lock) {
            NamespaceState state = namespaces.get(nsHash);
            return state == null ? 0L : state.accountedSlotMetaBytes;
        }
    }

    public void onRecordPut(MemoryRecord record, boolean wasNewRecord) {
        onRecordPut(record, wasNewRecord, repository.nowMillis(), null);
    }

    public void onRecordPut(MemoryRecord record, boolean wasNewRecord, long nowMillis) {
        onRecordPut(record, wasNewRecord, nowMillis, null);
    }

    public void onRecordPut(
            MemoryRecord record,
            boolean wasNewRecord,
            long nowMillis,
            IndexBudgetManager.Reservation slotReservation) {
        String tenant = record.scope().tenantId();
        String agent = record.scope().agentId();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);
        synchronized (lock) {
            if (slotReservation != null) {
                slotReservation.rollback();
            }
            if (closed) {
                return;
            }
            if (scanInProgress && scanDelta != null) {
                scanDelta.put(nsHash + "\0" + record.id(),
                        new DeltaMutation(tenant, agent, nsHash, record.id(),
                                record.expiresAtMillis(), record.version(), false,
                                record.slotKey(), record.supersedesId(), record.supersededById()));
            } else {
                NamespaceState state = getOrCreateNamespaceLocked(nsHash, tenant, agent);
                boolean purgedSelf = state.purgeExpired(nowMillis, record.id());
                if (wasNewRecord || purgedSelf) {
                    state.liveCount++;
                }
                if (record.version() > state.maxVersion) {
                    state.maxVersion = record.version();
                }
                state.mutationGeneration++;
                state.overBudgetAtMutationGen = -1L;
                if (record.expiresAtMillis() != MemoryRecord.NO_EXPIRY) {
                    state.expiringDeadlines.put(record.id(), record.expiresAtMillis());
                } else {
                    state.expiringDeadlines.remove(record.id());
                }
                state.recomputeEarliestExpiry();
                state.applyRecordSlotMetadata(record);
                syncSlotMetaBudgetLocked(state);
            }
            if (record.hasEmbedding()) {
                NamespaceState state = getOrCreateNamespaceLocked(nsHash, tenant, agent);
                if (state.establishedDim == 0) {
                    state.establishedDim = record.embeddingDim();
                }
            }
            NamespaceIndexBundle bundle = lruBundles.get(nsHash);
            if (bundle != null) {
                IndexBudgetManager.BytesBreakdown oldBreakdown = bundle.accountedBreakdown();
                try {
                    bundle.upsertRecord(record, nowMillis);
                    IndexBudgetManager.BytesBreakdown newBreakdown = bundle.computeCurrentBreakdown();
                    if (!applyBundleBreakdownDeltaLocked(bundle, oldBreakdown, newBreakdown)) {
                        evictBundleLocked(nsHash, true);
                        markDegradedLocked(nsHash, tenant, "index_budget_exceeded");
                        NamespaceState state = namespaces.get(nsHash);
                        if (state != null) {
                            state.overBudgetAtMutationGen = state.mutationGeneration;
                        }
                    } else {
                        if (!bundle.sealedSegments().isEmpty()) {
                            segmentCatalog.updateTombstones(nsHash, bundle.sealedSegments());
                            if (bundle.hotDelta().liveCount() >= config.segmentMaxRecords()
                                    || maxTombstoneRatio(bundle.sealedSegments()) > REBUILD_TOMBSTONE_THRESHOLD) {
                                bundle.markDirty();
                            }
                        }
                    }
                } catch (RuntimeException ex) {
                    bundle.markDirty();
                    markDegradedLocked(nsHash, tenant, "incremental_update_failed");
                    OpsStructuredLog.warn(log, OpsEventCode.GENERAL, ex,
                            "Failed incremental index update; marked dirty for lazy rebuild",
                            OpsStructuredLog.KV_MODULE, "agent-memory",
                            "tenant", tenant,
                            "agent", agent);
                }
            }
        }
    }

    public void onRecordDelete(String tenantId, String agentId, String recordId, boolean existed) {
        onRecordDelete(tenantId, agentId, recordId, existed, repository.nowMillis());
    }

    public void onRecordDelete(String tenantId, String agentId, String recordId, boolean existed, long nowMillis) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        synchronized (lock) {
            if (closed) {
                return;
            }
            if (scanInProgress && scanDelta != null) {
                scanDelta.put(nsHash + "\0" + recordId,
                        new DeltaMutation(tenantId, agentId, nsHash, recordId,
                                MemoryRecord.NO_EXPIRY, 0L, true, null, null, null));
            } else if (existed) {
                NamespaceState state = namespaces.get(nsHash);
                if (state != null) {
                    boolean purgedSelf = state.purgeExpired(nowMillis, recordId);
                    state.expiringDeadlines.remove(recordId);
                    state.removeRecordSlotMetadata(recordId);
                    if (!purgedSelf && state.liveCount > 0) {
                        state.liveCount--;
                    }
                    state.mutationGeneration++;
                    state.overBudgetAtMutationGen = -1L;
                    state.recomputeEarliestExpiry();
                    syncSlotMetaBudgetLocked(state);
                }
            }
            NamespaceIndexBundle bundle = bundleLookup.get(nsHash);
            if (bundle != null) {
                IndexBudgetManager.BytesBreakdown oldBreakdown = bundle.accountedBreakdown();
                if (bundle.removeRecord(recordId)) {
                    IndexBudgetManager.BytesBreakdown newBreakdown = bundle.computeCurrentBreakdown();
                    if (!applyBundleBreakdownDeltaLocked(bundle, oldBreakdown, newBreakdown)) {
                        evictBundleLocked(nsHash, true);
                    } else if (!bundle.sealedSegments().isEmpty()) {
                        segmentCatalog.updateTombstones(nsHash, bundle.sealedSegments());
                        if (maxTombstoneRatio(bundle.sealedSegments()) > REBUILD_TOMBSTONE_THRESHOLD) {
                            bundle.markDirty();
                        }
                    }
                }
            }
            pruneIfEmptyLocked(nsHash);
        }
    }

    /**
     * S5：确定性 consolidate apply 完成后同步目录元数据、递增 {@code namespaceGeneration} 并使旧 K3 段失效。
     */
    public long onConsolidateApplied(
            String tenantId,
            String agentId,
            List<MemoryRecord> mergedWinners,
            List<String> deletedLoserIds,
            long nowMillis) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        synchronized (lock) {
            if (closed) {
                return 0L;
            }
            consolidateRunsTotal++;
            consolidateMergedTotal += deletedLoserIds.size();
            consolidateDeletedTotal += deletedLoserIds.size();

            NamespaceState state = namespaces.get(nsHash);
            if (state == null && !mergedWinners.isEmpty()) {
                state = getOrCreateNamespaceLocked(nsHash, tenantId, agentId);
            }
            long newNsGen = 0L;
            if (state != null) {
                for (String loserId : deletedLoserIds) {
                    boolean purged = state.purgeExpired(nowMillis, loserId);
                    state.expiringDeadlines.remove(loserId);
                    state.removeRecordSlotMetadata(loserId);
                    if (!purged && state.liveCount > 0) {
                        state.liveCount--;
                    }
                }
                for (MemoryRecord winner : mergedWinners) {
                    if (winner.version() > state.maxVersion) {
                        state.maxVersion = winner.version();
                    }
                    if (winner.expiresAtMillis() != MemoryRecord.NO_EXPIRY) {
                        state.expiringDeadlines.put(winner.id(), winner.expiresAtMillis());
                    } else {
                        state.expiringDeadlines.remove(winner.id());
                    }
                    if (winner.hasEmbedding() && state.establishedDim == 0) {
                        state.establishedDim = winner.embeddingDim();
                    }
                    state.applyRecordSlotMetadata(winner);
                }
                state.recomputeEarliestExpiry();
                syncSlotMetaBudgetLocked(state);
                state.namespaceGeneration++;
                state.mutationGeneration++;
                state.overBudgetAtMutationGen = -1L;
                newNsGen = state.namespaceGeneration;
            }

            if (!deletedLoserIds.isEmpty() || !mergedWinners.isEmpty()) {
                // 逐出旧代际常驻句柄（在途读受 Pin 保护，完成后自动归还预算）并失效旧段清单元数据
                evictBundleLocked(nsHash, false);
                segmentCatalog.invalidateForGeneration(nsHash, newNsGen);
            }
            pruneIfEmptyLocked(nsHash);
            return newNsGen;
        }
    }

    public void removeStaleFromLoadedIndex(String tenantId, String agentId, String recordId, long expectedVersion) {
        removeStaleFromLoadedIndex(tenantId, agentId, recordId, expectedVersion, -1L);
    }

    public void removeStaleFromLoadedIndex(
            String tenantId, String agentId, String recordId, long expectedVersion, long expectedIndexGeneration) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        synchronized (lock) {
            if (closed) {
                return;
            }
            NamespaceIndexBundle bundle = bundleLookup.get(nsHash);
            if (bundle == null) {
                return;
            }
            if (expectedIndexGeneration > 0L && bundle.generation() != expectedIndexGeneration) {
                return;
            }
            IndexBudgetManager.BytesBreakdown oldBreakdown = bundle.accountedBreakdown();
            if (bundle.removeIfVersionMatches(recordId, expectedVersion)) {
                IndexBudgetManager.BytesBreakdown newBreakdown = bundle.computeCurrentBreakdown();
                if (!applyBundleBreakdownDeltaLocked(bundle, oldBreakdown, newBreakdown)) {
                    evictBundleLocked(nsHash, true);
                } else if (!bundle.sealedSegments().isEmpty()) {
                    segmentCatalog.updateTombstones(nsHash, bundle.sealedSegments());
                }
            }
        }
    }

    public int establishedDim(String nsHash) {
        synchronized (lock) {
            NamespaceState state = namespaces.get(nsHash);
            return state == null ? 0 : state.establishedDim;
        }
    }

    public long namespaceLiveCount(String nsHash) {
        requireHeaderScanComplete();
        long now = repository.nowMillis();
        synchronized (lock) {
            NamespaceState state = namespaces.get(nsHash);
            if (state == null) {
                return 0L;
            }
            state.purgeExpired(now);
            syncSlotMetaBudgetLocked(state);
            long live = state.liveCount;
            pruneIfEmptyLocked(nsHash);
            return live;
        }
    }

    public boolean isKnownOverBudget(String nsHash) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            NamespaceState state = namespaces.get(nsHash);
            return state != null
                    && state.overBudgetAtMutationGen >= 0L
                    && state.overBudgetAtMutationGen == state.mutationGeneration;
        }
    }

    public boolean isKnownEmptyNamespace(String nsHash) {
        synchronized (lock) {
            if (closed || !scanCompleted) {
                return false;
            }
            NamespaceState state = namespaces.get(nsHash);
            return state == null && !bundleLookup.containsKey(nsHash);
        }
    }

    public boolean isColdEvicted(String nsHash) {
        return segmentCatalog.isColdEvicted(nsHash);
    }

    public boolean isHandleCurrentAndClean(String nsHash, long expectedGeneration) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            NamespaceIndexBundle bundle = bundleLookup.get(nsHash);
            return bundle != null
                    && bundle.generation() == expectedGeneration
                    && !bundle.isDirty()
                    && !bundle.isEvicted();
        }
    }

    /** 获取当前常驻干净句柄的 Pin 租约（刷新 LRU）；未加载或脏则返回 {@code null}。 */
    public NamespaceIndexBundle.IndexLease acquireLoadedLeaseIfClean(String nsHash) {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            NamespaceIndexBundle bundle = lruBundles.get(nsHash);
            if (bundle == null || bundle.isDirty()) {
                return null;
            }
            return bundle.tryPin();
        }
    }

    /** 兼容既有调用点：返回干净句柄（非 Pin 语义，新代码请使用 {@link #acquireLoadedLeaseIfClean}）。 */
    public LoadedIndexHandle getLoadedIndexHandleIfClean(String nsHash) {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            NamespaceIndexBundle bundle = lruBundles.get(nsHash);
            if (bundle == null || bundle.isDirty()) {
                return null;
            }
            return new LoadedIndexHandle(bundle.hotDelta(), bundle.generation(), false);
        }
    }

    public ExactFlatIndex getLoadedIndexIfClean(String nsHash) {
        LoadedIndexHandle handle = getLoadedIndexHandleIfClean(nsHash);
        return handle == null ? null : handle.index();
    }

    /**
     * 显式逐出某常驻 namespace（供 Pin 并发逐出测试与运维排障使用）；返回是否触发了逐出。
     */
    public boolean evictNamespaceIfLoaded(String nsHash) {
        synchronized (lock) {
            return evictBundleLocked(nsHash, true);
        }
    }

    /**
     * S2 + S3 + S4 核心构建入口（调用方持 {@code ScopeLocks.writeLock(nsHash)}）：
     * <ol>
     *   <li>锁内估算最小常驻字节并在 {@link IndexBudgetManager} 分配前预留（{@code BUILD}/{@code LOADING}），
     *       不足时先逐出同租户（或全局）未 pin 受害者，仍不足则立即拒建并缓存超预算代际（零无效 K1 扫描）；</li>
     *   <li>锁外扫描 K1 并按 {@link IndexMode} / {@code segmentMaxRecords} 构建 {@link NamespaceIndexBundle}；</li>
     *   <li>锁内复核 {@code closed}，将预留原子提交为精确 5 类常驻字节，Pin 租约后返回；任何异常/超限均在
     *       {@code finally} 自动回滚预留字节。</li>
     * </ol>
     */
    public NamespaceIndexBundle.IndexLease buildAndRegisterLease(String tenantId, String agentId) {
        if (closed) {
            throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE, "agent memory catalog is closed");
        }
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        IndexMode mode = config.indexMode();
        boolean reloadingCold = segmentCatalog.isColdEvicted(nsHash);
        IndexBudgetManager.BudgetCategory reserveCategory = reloadingCold
                ? IndexBudgetManager.BudgetCategory.LOADING
                : IndexBudgetManager.BudgetCategory.BUILD;

        IndexBudgetManager.Reservation reservation;
        long targetNsGen;
        synchronized (lock) {
            if (closed) {
                throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE, "agent memory catalog is closed");
            }
            // 先释放本 ns 已脏旧句柄腾出自身配额（若仍在读则保留 pin 字节直至读完）
            NamespaceIndexBundle existingDirty = bundleLookup.get(nsHash);
            if (existingDirty != null) {
                evictBundleLocked(nsHash, false);
            }
            NamespaceState state = namespaces.get(nsHash);
            targetNsGen = state == null ? 0L : state.namespaceGeneration;
            long estimatedMinBytes = estimateMinBuildBytes(state, mode);
            reservation = reserveWithEvictionLocked(tenantId, nsHash, reserveCategory, estimatedMinBytes);
            if (reservation == null) {
                budgetManager.recordBudgetRejection();
                markDegradedLocked(nsHash, tenantId, "index_budget_exceeded");
                if (state != null) {
                    state.overBudgetAtMutationGen = state.mutationGeneration;
                }
                fallbackScansTotal++;
                return null;
            }
        }

        // 锁外执行 K1 扫描与段/HNSW 图构建，异常/早退在 try-with-resources 中自动回滚预留
        try (IndexBudgetManager.Reservation res = reservation) {
            long now = repository.nowMillis();
            List<MemoryRecord> withEmbeddings = new ArrayList<>();
            Map<String, Long> rebuiltExpiring = new HashMap<>();
            Set<String> rebuiltLiveIds = new HashSet<>();
            Map<String, ScannedSlotMeta> rebuiltSlotted = new HashMap<>();
            Set<String> rebuiltSuperseded = new HashSet<>();
            int[] liveScanned = new int[1];
            int[] foundDim = new int[1];
            long[] maxVerScanned = new long[1];
            String[] mixedDimError = new String[1];

            repository.scanNamespaceRecords(tenantId, agentId, true, record -> {
                liveScanned[0]++;
                rebuiltLiveIds.add(record.id());
                if (record.version() > maxVerScanned[0]) {
                    maxVerScanned[0] = record.version();
                }
                if (record.slotKey() != null) {
                    rebuiltSlotted.put(record.id(), new ScannedSlotMeta(record.version(), record.slotKey()));
                }
                if (record.isSuperseded()) {
                    rebuiltSuperseded.add(record.id());
                }
                if (record.supersedesId() != null) {
                    rebuiltSuperseded.add(record.supersedesId());
                }
                if (record.expiresAtMillis() != MemoryRecord.NO_EXPIRY) {
                    rebuiltExpiring.put(record.id(), record.expiresAtMillis());
                }
                if (record.hasEmbedding()) {
                    if (foundDim[0] == 0) {
                        foundDim[0] = record.embeddingDim();
                    } else if (foundDim[0] != record.embeddingDim()) {
                        mixedDimError[0] = "embedding length " + record.embeddingDim()
                                + " does not match established dimension " + foundDim[0];
                        OpsStructuredLog.warn(log, OpsEventCode.GENERAL,
                                "Mixed embedding dimensions encountered during namespace index build",
                                OpsStructuredLog.KV_MODULE, "agent-memory",
                                "tenant", tenantId,
                                "agent", agentId);
                        return;
                    }
                    withEmbeddings.add(record);
                }
            });

            if (mixedDimError[0] != null) {
                synchronized (lock) {
                    if (!closed) {
                        evictBundleLocked(nsHash, false);
                        markDegradedLocked(nsHash, tenantId, "mixed_dimensions");
                        fallbackScansTotal++;
                    }
                }
                throw new MemoryException(MemoryException.Code.CONFLICT,
                        "mixed embedding dimensions in namespace: " + mixedDimError[0]);
            }

            if (liveScanned[0] == 0) {
                res.rollback();
                synchronized (lock) {
                    if (closed) {
                        throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE,
                                "agent memory catalog is closed");
                    }
                    evictBundleLocked(nsHash, false);
                    degradedNamespaces.remove(nsHash);
                    NamespaceState existing = namespaces.get(nsHash);
                    if (existing != null && !scanInProgress) {
                        existing.liveCount = 0;
                        existing.expiringDeadlines.clear();
                        existing.recomputeEarliestExpiry();
                        pruneIfEmptyLocked(nsHash);
                    }
                }
                return NamespaceIndexBundle.IndexLease.EMPTY;
            }

            // 在锁外构建 ExactFlatIndex 或不可变 MemoryIndexSegment（含 HNSW/SQ8）
            long effectiveQuota = budgetManager.tenantQuotaBytes(tenantId);
            ExactFlatIndex hotDelta = new ExactFlatIndex(config.maxRecordsPerNamespace());
            List<MemoryIndexSegment> sealedSegments = List.of();
            boolean useSegmented = foundDim[0] > 0
                    && (mode.isAnnEnabled() || withEmbeddings.size() > config.segmentMaxRecords());
            boolean overflowDuringBuild = false;

            if (!useSegmented) {
                for (MemoryRecord rec : withEmbeddings) {
                    try {
                        hotDelta.upsert(rec, now);
                    } catch (MemoryException capEx) {
                        overflowDuringBuild = true;
                        break;
                    }
                    if (hotDelta.residentBytes() > effectiveQuota * 2L) {
                        // 防单超大 namespace 构造期间 OOM，先修剪检查
                        hotDelta.trimToSize();
                        if (hotDelta.residentBytes() > effectiveQuota) {
                            overflowDuringBuild = true;
                            break;
                        }
                    }
                }
                hotDelta.trimToSize();
            } else {
                int segSize = config.segmentMaxRecords();
                List<MemoryIndexSegment> built = new ArrayList<>((withEmbeddings.size() + segSize - 1) / segSize);
                long runningBytes = 0L;
                for (int start = 0; start < withEmbeddings.size(); start += segSize) {
                    int end = Math.min(withEmbeddings.size(), start + segSize);
                    List<MemoryRecord> slice = withEmbeddings.subList(start, end);
                    MemoryIndexSegment seg = MemoryIndexSegment.build(
                            nextSegmentId.incrementAndGet(),
                            targetNsGen,
                            slice,
                            foundDim[0],
                            mode,
                            config.hnswM(),
                            config.hnswEfConstruction(),
                            config.hnswEfSearch(),
                            config.hnswExactThreshold());
                    runningBytes += seg.segmentBytes() + seg.manifestBytes();
                    if (runningBytes > effectiveQuota) {
                        overflowDuringBuild = true;
                        break;
                    }
                    built.add(seg);
                }
                sealedSegments = built;
            }

            long gen = nextIndexGeneration.incrementAndGet();
            NamespaceIndexBundle candidateBundle = new NamespaceIndexBundle(
                    tenantId, agentId, nsHash, gen, targetNsGen, mode,
                    hotDelta, sealedSegments, budgetManager, IndexBudgetManager.BytesBreakdown.ZERO);
            IndexBudgetManager.BytesBreakdown actualBreakdown = candidateBundle.computeCurrentBreakdown();

            synchronized (lock) {
                if (closed) {
                    throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE,
                            "agent memory catalog is closed");
                }
                NamespaceState state = getOrCreateNamespaceLocked(nsHash, tenantId, agentId);
                if (!scanInProgress) {
                    state.liveCount = liveScanned[0];
                    state.expiringDeadlines.clear();
                    state.expiringDeadlines.putAll(rebuiltExpiring);
                    state.recomputeEarliestExpiry();
                    state.rebuildSlotTracking(rebuiltLiveIds, rebuiltSlotted, rebuiltSuperseded);
                    syncSlotMetaBudgetLocked(state);
                }
                if (foundDim[0] > 0) {
                    state.establishedDim = foundDim[0];
                }
                if (maxVerScanned[0] > state.maxVersion) {
                    state.maxVersion = maxVerScanned[0];
                }

                if (overflowDuringBuild || !commitReservationWithEvictionLocked(res, nsHash, actualBreakdown)) {
                    res.rollback();
                    evictBundleLocked(nsHash, false);
                    budgetManager.recordBudgetRejection();
                    markDegradedLocked(nsHash, tenantId, "index_budget_exceeded");
                    state.overBudgetAtMutationGen = state.mutationGeneration;
                    fallbackScansTotal++;
                    return null;
                }

                candidateBundle.setAccountedBreakdown(actualBreakdown);
                hotDelta.clearDirty();
                lruBundles.put(nsHash, candidateBundle);
                bundleLookup.put(nsHash, candidateBundle);
                segmentCatalog.registerResident(nsHash, tenantId, state.namespaceGeneration, sealedSegments);
                degradedNamespaces.remove(nsHash);
                state.overBudgetAtMutationGen = -1L;

                NamespaceIndexBundle.IndexLease lease = candidateBundle.tryPin();
                if (lease == null) {
                    return null;
                }
                return lease;
            }
        }
    }

    /** 兼容既有调用点：构建并返回非 Pin 句柄（立即释放本次临时租约）。 */
    public LoadedIndexHandle buildAndRegisterIndexHandle(String tenantId, String agentId) {
        try (NamespaceIndexBundle.IndexLease lease = buildAndRegisterLease(tenantId, agentId)) {
            if (lease == null) {
                return null;
            }
            if (lease.isEmpty()) {
                return LoadedIndexHandle.EMPTY;
            }
            return new LoadedIndexHandle(lease.bundle().hotDelta(), lease.generation(), false);
        }
    }

    public ExactFlatIndex buildAndRegisterIndex(String tenantId, String agentId) {
        LoadedIndexHandle handle = buildAndRegisterIndexHandle(tenantId, agentId);
        return (handle == null || handle.empty()) ? null : handle.index();
    }

    public void recordStreamingFallback(String tenantId) {
        recordStreamingFallback(tenantId, null);
    }

    public void recordStreamingFallback(String tenantId, String nsHash) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            fallbackScansTotal++;
            if (nsHash != null) {
                markDegradedLocked(nsHash, tenantId, "streaming_fallback");
            }
        }
    }

    public MemoryStats statsForTenant(String tenantId) {
        requireHeaderScanComplete();
        long now = repository.nowMillis();
        synchronized (lock) {
            long records = 0L;
            int activeNamespaces = 0;
            Iterator<Map.Entry<String, NamespaceState>> it = namespaces.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, NamespaceState> mapEntry = it.next();
                NamespaceState state = mapEntry.getValue();
                if (!tenantId.equals(state.tenantId)) {
                    continue;
                }
                state.purgeExpired(now);
                if (state.liveCount > 0) {
                    syncSlotMetaBudgetLocked(state);
                    records += state.liveCount;
                    activeNamespaces++;
                } else if (state.expiringDeadlines.isEmpty()) {
                    String nsHash = mapEntry.getKey();
                    releaseSlotMetaBudgetLocked(state);
                    recordEvictedVersionLocked(nsHash, state.maxVersion);
                    it.remove();
                    evictBundleLocked(nsHash, false);
                    segmentCatalog.removeNamespace(nsHash);
                    degradedNamespaces.remove(nsHash);
                }
            }
            IndexBudgetManager.Snapshot budgetSnap = budgetManager.snapshotForTenant(tenantId);
            SegmentCatalog.Summary segSummary = segmentCatalog.summaryForTenant(tenantId);
            boolean degraded = hasDegradedNamespaceForTenantLocked(tenantId)
                    || budgetSnap.globalAccountedBytes() > config.indexBudgetBytes();
            MemoryStats.Details details = new MemoryStats.Details(
                    "tenant",
                    config.indexMode().configValue(),
                    indexScanState(),
                    now,
                    budgetSnap,
                    fallbackScansTotal,
                    lruBundles.size(),
                    namespaces.size(),
                    segSummary.residentSegments(),
                    segSummary.coldEvictedNamespaces(),
                    segSummary.tombstoneEntries(),
                    consolidateRunsTotal,
                    consolidateMergedTotal,
                    consolidateDeletedTotal);
            return new MemoryStats(
                    records,
                    budgetSnap.tenantAccountedBytes(),
                    budgetSnap.tenantQuotaBytes(),
                    activeNamespaces,
                    degraded,
                    details);
        }
    }

    public MemoryStats statsForNamespace(String tenantId, String agentId) {
        requireHeaderScanComplete();
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        long now = repository.nowMillis();
        synchronized (lock) {
            NamespaceState state = namespaces.get(nsHash);
            long records = 0L;
            if (state != null) {
                state.purgeExpired(now);
                syncSlotMetaBudgetLocked(state);
                records = state.liveCount;
                pruneIfEmptyLocked(nsHash);
            }
            // Session 3：只读查询走 bundleLookup，绝不触碰 accessOrder=true 的 lruBundles
            NamespaceIndexBundle loaded = bundleLookup.get(nsHash);
            long resident = loaded == null ? 0L : loaded.accountedTotalBytes();
            IndexBudgetManager.Snapshot budgetSnap = budgetManager.snapshotForTenant(tenantId);
            SegmentCatalog.Summary segSummary = segmentCatalog.summaryForNamespace(nsHash);
            boolean degraded = degradedNamespaces.containsKey(nsHash)
                    || budgetSnap.globalAccountedBytes() > config.indexBudgetBytes();
            MemoryStats.Details details = new MemoryStats.Details(
                    "namespace",
                    config.indexMode().configValue(),
                    indexScanState(),
                    now,
                    budgetSnap,
                    fallbackScansTotal,
                    lruBundles.size(),
                    namespaces.size(),
                    segSummary.residentSegments(),
                    segSummary.coldEvictedNamespaces(),
                    segSummary.tombstoneEntries(),
                    consolidateRunsTotal,
                    consolidateMergedTotal,
                    consolidateDeletedTotal);
            return new MemoryStats(
                    records,
                    resident,
                    budgetSnap.tenantQuotaBytes(),
                    records > 0 ? 1 : 0,
                    degraded,
                    details);
        }
    }

    public long totalResidentBytes() {
        return budgetManager.totalAccountedBytes();
    }

    public int loadedNamespaceCount() {
        synchronized (lock) {
            return lruBundles.size();
        }
    }

    public int trackedNamespaceCount() {
        synchronized (lock) {
            return namespaces.size();
        }
    }

    public long evictionsTotal() {
        return budgetManager.evictionsTotal();
    }

    public long fallbackScansTotal() {
        synchronized (lock) {
            return fallbackScansTotal;
        }
    }

    public long consolidateRunsTotal() {
        synchronized (lock) {
            return consolidateRunsTotal;
        }
    }

    public long consolidateMergedTotal() {
        synchronized (lock) {
            return consolidateMergedTotal;
        }
    }

    public long consolidateDeletedTotal() {
        synchronized (lock) {
            return consolidateDeletedTotal;
        }
    }

    public long totalLiveRecordsApprox() {
        long now = repository.nowMillis();
        synchronized (lock) {
            long sum = 0L;
            Iterator<Map.Entry<String, NamespaceState>> it = namespaces.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, NamespaceState> e = it.next();
                NamespaceState state = e.getValue();
                state.purgeExpired(now);
                if (state.liveCount == 0 && state.expiringDeadlines.isEmpty()) {
                    String nsHash = e.getKey();
                    releaseSlotMetaBudgetLocked(state);
                    recordEvictedVersionLocked(nsHash, state.maxVersion);
                    it.remove();
                    evictBundleLocked(nsHash, false);
                    segmentCatalog.removeNamespace(nsHash);
                    degradedNamespaces.remove(nsHash);
                } else {
                    syncSlotMetaBudgetLocked(state);
                    sum += state.liveCount;
                }
            }
            return sum;
        }
    }

    // ---------- 内部预算预留、逐出与清理 ----------

    private long estimateMinBuildBytes(NamespaceState state, IndexMode mode) {
        if (state == null || state.liveCount <= 0L || state.establishedDim <= 0) {
            return 64L;
        }
        long n = state.liveCount;
        int dim = state.establishedDim;
        long perVecBytes;
        if (mode == IndexMode.HNSW_SQ8 && n > config.hnswExactThreshold()) {
            perVecBytes = dim + 4L + 56L + 64L;
        } else if (mode == IndexMode.HNSW_SQ8_RERANK && n > config.hnswExactThreshold()) {
            perVecBytes = (long) dim * 4L + dim + 4L + 56L + 64L;
        } else {
            perVecBytes = (long) dim * 4L + 70L + 64L;
        }
        return 64L + n * perVecBytes;
    }

    private IndexBudgetManager.Reservation reserveWithEvictionLocked(
            String tenantId,
            String keepNsHash,
            IndexBudgetManager.BudgetCategory category,
            long neededBytes) {
        IndexBudgetManager.Reservation res = budgetManager.tryReserve(tenantId, category, neededBytes);
        if (res != null) {
            return res;
        }
        if (neededBytes > budgetManager.tenantQuotaBytes(tenantId)
                || neededBytes > budgetManager.globalBudgetBytes()) {
            return null;
        }
        while (evictOneUnpinnedVictimLocked(tenantId, keepNsHash)) {
            res = budgetManager.tryReserve(tenantId, category, neededBytes);
            if (res != null) {
                return res;
            }
        }
        return null;
    }

    private boolean commitReservationWithEvictionLocked(
            IndexBudgetManager.Reservation res,
            String keepNsHash,
            IndexBudgetManager.BytesBreakdown actual) {
        if (budgetManager.tryCommitReservation(res, actual)) {
            return true;
        }
        long actualTotal = actual.totalBytes();
        if (actualTotal > budgetManager.tenantQuotaBytes(res.tenantId())
                || actualTotal > budgetManager.globalBudgetBytes()) {
            return false;
        }
        while (evictOneUnpinnedVictimLocked(res.tenantId(), keepNsHash)) {
            if (budgetManager.tryCommitReservation(res, actual)) {
                return true;
            }
        }
        return false;
    }

    private boolean applyBundleBreakdownDeltaLocked(
            NamespaceIndexBundle bundle,
            IndexBudgetManager.BytesBreakdown oldBreakdown,
            IndexBudgetManager.BytesBreakdown newBreakdown) {
        if (budgetManager.tryReplaceBreakdown(bundle.tenantId(), oldBreakdown, newBreakdown)) {
            bundle.setAccountedBreakdown(newBreakdown);
            return true;
        }
        while (evictOneUnpinnedVictimLocked(bundle.tenantId(), bundle.nsHash())) {
            if (budgetManager.tryReplaceBreakdown(bundle.tenantId(), oldBreakdown, newBreakdown)) {
                bundle.setAccountedBreakdown(newBreakdown);
                return true;
            }
        }
        return false;
    }

    /**
     * 按 LRU 顺序挑选 1 个可立即释放的未 Pin 受害者逐出：
     * <ul>
     *   <li>当启用 {@code enforceTenantQuota=true} 时，仅允许逐出同一 {@code tenantId} 下的其他 namespace，
     *       严守跨租户预算隔离（租户 A 绝不逐出租户 B）；</li>
     *   <li>当 {@code enforceTenantQuota=false} 时，按全局 LRU 顺序逐出。</li>
     * </ul>
     */
    private boolean evictOneUnpinnedVictimLocked(String tenantId, String keepNsHash) {
        boolean tenantOnly = budgetManager.enforceTenantQuota();
        Iterator<Map.Entry<String, NamespaceIndexBundle>> it = lruBundles.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, NamespaceIndexBundle> entry = it.next();
            String key = entry.getKey();
            NamespaceIndexBundle candidate = entry.getValue();
            if (key.equals(keepNsHash)) {
                continue;
            }
            if (tenantOnly && !tenantId.equals(candidate.tenantId())) {
                continue;
            }
            if (candidate.pinCount() > 0) {
                continue;
            }
            it.remove();
            bundleLookup.remove(key);
            candidate.markEvictedAndReleaseIfUnpinned();
            budgetManager.recordEviction();
            segmentCatalog.markEvictedCold(key, candidate.tenantId(), candidate.namespaceGeneration());
            return true;
        }
        return false;
    }

    private boolean evictBundleLocked(String nsHash, boolean markColdAndCountEviction) {
        NamespaceIndexBundle removed = lruBundles.remove(nsHash);
        NamespaceIndexBundle fromLookup = bundleLookup.remove(nsHash);
        NamespaceIndexBundle target = removed != null ? removed : fromLookup;
        if (target == null) {
            return false;
        }
        target.markEvictedAndReleaseIfUnpinned();
        if (markColdAndCountEviction) {
            budgetManager.recordEviction();
            segmentCatalog.markEvictedCold(nsHash, target.tenantId(), target.namespaceGeneration());
        }
        return true;
    }

    private static double maxTombstoneRatio(List<MemoryIndexSegment> segments) {
        double max = 0.0;
        for (MemoryIndexSegment s : segments) {
            max = Math.max(max, s.tombstoneRatio());
        }
        return max;
    }

    private NamespaceState getOrCreateNamespaceLocked(String nsHash, String tenantId, String agentId) {
        NamespaceState existing = namespaces.get(nsHash);
        if (existing != null) {
            return existing;
        }
        NamespaceState created = new NamespaceState(tenantId, agentId, nsHash);
        Long prevMax = evictedNsMaxVersions.remove(nsHash);
        created.maxVersion = prevMax != null ? prevMax : evictedOverflowVersionFloor;
        namespaces.put(nsHash, created);
        return created;
    }

    private void syncSlotMetaBudgetLocked(NamespaceState state) {
        long target = state.computeSlotMetaBytes();
        long delta = target - state.accountedSlotMetaBytes;
        if (delta == 0L) {
            return;
        }
        if (delta < 0L) {
            budgetManager.tryAdjustDelta(state.tenantId, IndexBudgetManager.BudgetCategory.MANIFEST, delta);
            state.accountedSlotMetaBytes = target;
            return;
        }
        if (budgetManager.tryAdjustDelta(state.tenantId, IndexBudgetManager.BudgetCategory.MANIFEST, delta)) {
            state.accountedSlotMetaBytes = target;
            return;
        }
        while (evictOneUnpinnedVictimLocked(state.tenantId, state.nsHash)) {
            if (budgetManager.tryAdjustDelta(state.tenantId, IndexBudgetManager.BudgetCategory.MANIFEST, delta)) {
                state.accountedSlotMetaBytes = target;
                return;
            }
        }
        // 若极端预算下仍无法计入新增量，尝试将已加载的自身索引退化以优先保障槽位元数据记账不越硬上限
        if (evictBundleLocked(state.nsHash, true)
                && budgetManager.tryAdjustDelta(state.tenantId, IndexBudgetManager.BudgetCategory.MANIFEST, delta)) {
            state.accountedSlotMetaBytes = target;
        }
    }

    private void releaseSlotMetaBudgetLocked(NamespaceState state) {
        if (state.accountedSlotMetaBytes > 0L) {
            budgetManager.tryAdjustDelta(
                    state.tenantId, IndexBudgetManager.BudgetCategory.MANIFEST, -state.accountedSlotMetaBytes);
            state.accountedSlotMetaBytes = 0L;
        }
        state.slotHeads.clear();
        state.recordSlotKey.clear();
        state.supersededIds.clear();
    }

    private void pruneIfEmptyLocked(String nsHash) {
        NamespaceState state = namespaces.get(nsHash);
        if (state != null && state.liveCount == 0 && state.expiringDeadlines.isEmpty()) {
            releaseSlotMetaBudgetLocked(state);
            recordEvictedVersionLocked(nsHash, state.maxVersion);
            namespaces.remove(nsHash);
            evictBundleLocked(nsHash, false);
            segmentCatalog.removeNamespace(nsHash);
            degradedNamespaces.remove(nsHash);
        }
    }

    private void recordEvictedVersionLocked(String nsHash, long maxVersion) {
        if (maxVersion <= 0L) {
            return;
        }
        Long prev = evictedNsMaxVersions.get(nsHash);
        long updated = prev == null ? maxVersion : Math.max(prev, maxVersion);
        evictedNsMaxVersions.put(nsHash, updated);
        while (evictedNsMaxVersions.size() > MAX_EVICTED_NS_VERSION_ENTRIES) {
            Iterator<Map.Entry<String, Long>> it = evictedNsMaxVersions.entrySet().iterator();
            Map.Entry<String, Long> eldest = it.next();
            evictedOverflowVersionFloor = Math.max(evictedOverflowVersionFloor, eldest.getValue());
            it.remove();
        }
    }

    private void markDegradedLocked(String nsHash, String tenantId, String reason) {
        degradedNamespaces.put(nsHash, new DegradedEntry(tenantId, reason));
    }

    private boolean hasDegradedNamespaceForTenantLocked(String tenantId) {
        for (DegradedEntry entry : degradedNamespaces.values()) {
            if (tenantId.equals(entry.tenantId)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void close() {
        closed = true;
        Thread t = this.scanThread;
        if (t != null && t.isAlive()) {
            t.interrupt();
            try {
                t.join(3_000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            for (NamespaceIndexBundle b : bundleLookup.values()) {
                b.markEvictedAndReleaseIfUnpinned();
            }
            lruBundles.clear();
            bundleLookup.clear();
            namespaces.clear();
            degradedNamespaces.clear();
            evictedNsMaxVersions.clear();
            segmentCatalog.clear();
            if (scanDelta != null) {
                scanDelta.clear();
                scanDelta = null;
            }
            scanInProgress = false;
            budgetManager.resetOnClose();
        }
        startupScanDone.countDown();
    }

    private static final class NamespaceState {
        private static final long MAP_ENTRY_BYTES = 64L;
        private static final long SET_ENTRY_BYTES = 48L;
        private static final long STRING_OVERHEAD_BYTES = 40L;

        final String tenantId;
        final String agentId;
        final String nsHash;
        long liveCount;
        int establishedDim;
        long maxVersion;
        long namespaceGeneration = 1L;
        long mutationGeneration;
        long overBudgetAtMutationGen = -1L;
        final Map<String, Long> expiringDeadlines = new HashMap<>();
        long earliestExpiryMs = Long.MAX_VALUE;
        /** E4：slotKey -> 当前唯一活跃头记录 ID；受 maxRecordsPerNamespace 约束并计入 IndexBudgetManager.MANIFEST。 */
        final Map<String, String> slotHeads = new HashMap<>();
        /** E4：recordId -> slotKey（仅含槽位记录，便于删/过期 O(1) 反查与释放）。 */
        final Map<String, String> recordSlotKey = new HashMap<>();
        /** E4：已被更新头覆盖的历史链记录 ID 集合。 */
        final Set<String> supersededIds = new HashSet<>();
        long accountedSlotMetaBytes;

        NamespaceState(String tenantId, String agentId, String nsHash) {
            this.tenantId = tenantId;
            this.agentId = agentId;
            this.nsHash = nsHash;
        }

        void applyRecordSlotMetadata(MemoryRecord record) {
            String recId = record.id();
            String sk = record.slotKey();
            String sup = record.supersedesId();
            if (sup != null) {
                supersededIds.add(sup);
                if (sk != null && sup.equals(slotHeads.get(sk))) {
                    slotHeads.remove(sk);
                }
            }
            if (record.isSuperseded()) {
                supersededIds.add(recId);
                if (sk != null) {
                    recordSlotKey.put(recId, sk);
                    if (recId.equals(slotHeads.get(sk))) {
                        slotHeads.remove(sk);
                    }
                }
                return;
            }
            if (sk != null) {
                recordSlotKey.put(recId, sk);
                // 仅当本记录未被标记 superseded 时才提升为活跃头（防 getAndTouch 误复活历史链节点）
                if (!supersededIds.contains(recId)) {
                    slotHeads.put(sk, recId);
                }
            }
        }

        void removeRecordSlotMetadata(String recordId) {
            supersededIds.remove(recordId);
            String sk = recordSlotKey.remove(recordId);
            if (sk != null && recordId.equals(slotHeads.get(sk))) {
                // 删除或过期当前活跃头后绝不回退复活历史 superseded 记录
                slotHeads.remove(sk);
            }
        }

        void rebuildSlotTracking(
                Set<String> liveIds,
                Map<String, ScannedSlotMeta> slottedRecords,
                Set<String> scannedSuperseded) {
            slotHeads.clear();
            recordSlotKey.clear();
            supersededIds.clear();
            for (String supId : scannedSuperseded) {
                if (liveIds.contains(supId)) {
                    supersededIds.add(supId);
                }
            }
            Map<String, Long> headVersions = new HashMap<>();
            for (Map.Entry<String, ScannedSlotMeta> e : slottedRecords.entrySet()) {
                String recId = e.getKey();
                if (!liveIds.contains(recId)) {
                    continue;
                }
                ScannedSlotMeta meta = e.getValue();
                recordSlotKey.put(recId, meta.slotKey);
                if (supersededIds.contains(recId)) {
                    continue;
                }
                Long prevVer = headVersions.get(meta.slotKey);
                String prevId = slotHeads.get(meta.slotKey);
                if (prevVer == null
                        || meta.version > prevVer
                        || (meta.version == prevVer && prevId != null && recId.compareTo(prevId) > 0)) {
                    headVersions.put(meta.slotKey, meta.version);
                    slotHeads.put(meta.slotKey, recId);
                }
            }
        }

        long computeSlotMetaBytes() {
            if (slotHeads.isEmpty() && recordSlotKey.isEmpty() && supersededIds.isEmpty()) {
                return 0L;
            }
            long bytes = 0L;
            for (Map.Entry<String, String> e : slotHeads.entrySet()) {
                bytes += MAP_ENTRY_BYTES + estStr(e.getKey()) + estStr(e.getValue());
            }
            for (Map.Entry<String, String> e : recordSlotKey.entrySet()) {
                bytes += MAP_ENTRY_BYTES + estStr(e.getKey()) + estStr(e.getValue());
            }
            for (String id : supersededIds) {
                bytes += SET_ENTRY_BYTES + estStr(id);
            }
            return bytes;
        }

        static long estimateSlotWriteDeltaBytes(String slotKey, String recordId, String supersedesId) {
            long delta = (MAP_ENTRY_BYTES + estStr(slotKey) + estStr(recordId)) * 2L;
            if (supersedesId != null) {
                delta += SET_ENTRY_BYTES + estStr(supersedesId);
            }
            return delta;
        }

        private static long estStr(String s) {
            return s == null ? 0L : (STRING_OVERHEAD_BYTES + (long) s.length() * 2L);
        }

        void purgeExpired(long nowMillis) {
            purgeExpired(nowMillis, null);
        }

        boolean purgeExpired(long nowMillis, String targetRecordId) {
            if (expiringDeadlines.isEmpty() || nowMillis < earliestExpiryMs) {
                return false;
            }
            boolean removedTarget = false;
            long nextEarliest = Long.MAX_VALUE;
            Iterator<Map.Entry<String, Long>> it = expiringDeadlines.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> entry = it.next();
                long exp = entry.getValue();
                if (exp <= nowMillis) {
                    String expiredId = entry.getKey();
                    if (targetRecordId != null && targetRecordId.equals(expiredId)) {
                        removedTarget = true;
                    }
                    it.remove();
                    removeRecordSlotMetadata(expiredId);
                    if (liveCount > 0) {
                        liveCount--;
                    }
                    mutationGeneration++;
                    overBudgetAtMutationGen = -1L;
                } else if (exp < nextEarliest) {
                    nextEarliest = exp;
                }
            }
            earliestExpiryMs = nextEarliest;
            return removedTarget;
        }

        void recomputeEarliestExpiry() {
            long min = Long.MAX_VALUE;
            for (long exp : expiringDeadlines.values()) {
                if (exp < min) {
                    min = exp;
                }
            }
            earliestExpiryMs = min;
        }
    }

    private record DegradedEntry(String tenantId, String reason) {
    }

    private record ScannedSlotMeta(long version, String slotKey) {
    }

    private static final class ScannedNamespace {
        final String tenantId;
        final String agentId;
        final String nsHash;
        int establishedDim;
        long maxVersion;
        final Set<String> liveIds = new HashSet<>();
        final Map<String, Long> expiring = new HashMap<>();
        final Map<String, ScannedSlotMeta> slottedRecords = new HashMap<>();
        final Set<String> supersededIds = new HashSet<>();

        ScannedNamespace(String tenantId, String agentId, String nsHash) {
            this.tenantId = tenantId;
            this.agentId = agentId;
            this.nsHash = nsHash;
        }
    }

    private record DeltaMutation(
            String tenantId,
            String agentId,
            String nsHash,
            String recordId,
            long expiresAtMillis,
            long version,
            boolean deleted,
            String slotKey,
            String supersedesId,
            String supersededById) {
    }
}
