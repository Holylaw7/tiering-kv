package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryStats;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.codec.RecordCodec;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.store.KvMemoryRepository;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-namespace 懒加载索引目录、预算账本与启动轻量头扫描协调器（IB-2 + IB-3 + 防暗坑细则 #1/#3）：
 * <ul>
 *   <li><strong>启动轻量头扫描 + 并发变更对账</strong>：扫描期间的并发 {@code put/delete} 记入 {@code scanDelta}，
 *       扫描收尾在同步锁内原子合并，彻底杜绝冷启并发写入下的 {@code stats.records} ±1 漂移；</li>
 *   <li><strong>严格预算 + LRU 逐出</strong>：任意时刻保证 {@code totalResidentBytes <= indexBudgetBytes}；
 *       单 namespace 自身超过全局预算时拒绝常驻并触发有界流式降级扫描；</li>
 *   <li><strong>精确 TTL 过期计数</strong>：仅对携带 TTL 的记录追踪截止时间戳，非 TTL 记录零额外堆开销。</li>
 * </ul>
 */
public final class NamespaceIndexCatalog implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NamespaceIndexCatalog.class);

    public static final long DEFAULT_SCAN_AWAIT_TIMEOUT_MILLIS = 60_000L;

    private final KvMemoryRepository repository;
    private final AgentMemoryConfig config;
    private final TokenRegistry tokenRegistry;
    private final long scanAwaitTimeoutMillis;

    private final Object lock = new Object();
    private final Map<String, NamespaceState> namespaces = new HashMap<>();
    private final LinkedHashMap<String, LoadedIndex> lruIndexes = new LinkedHashMap<>(32, 0.75f, true);
    private final Map<String, Long> tenantResidentBytes = new HashMap<>();
    private final Set<String> degradedTenants = new HashSet<>();
    private long totalResidentBytes;
    private long evictionsTotal;
    private long fallbackScansTotal;

    // IB-2 防暗坑细则 #1 + AM-P2-03 + AM-P2-10：启动轻量头扫描、并发对账、失败状态与优雅停机标志
    private boolean scanInProgress;
    private Map<String, DeltaMutation> scanDelta;
    private final CountDownLatch startupScanDone = new CountDownLatch(1);
    private final AtomicBoolean scanStarted = new AtomicBoolean(false);
    private volatile boolean scanFailed;
    private volatile boolean closed;
    private volatile Thread scanThread;

    public NamespaceIndexCatalog(
            KvMemoryRepository repository,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry) {
        this(repository, config, tokenRegistry, DEFAULT_SCAN_AWAIT_TIMEOUT_MILLIS);
    }

    public NamespaceIndexCatalog(
            KvMemoryRepository repository,
            AgentMemoryConfig config,
            TokenRegistry tokenRegistry,
            long scanAwaitTimeoutMillis) {
        this.repository = Objects.requireNonNull(repository, "repository required");
        this.config = Objects.requireNonNull(config, "config required");
        this.tokenRegistry = Objects.requireNonNull(tokenRegistry, "tokenRegistry required");
        this.scanAwaitTimeoutMillis = Math.max(1L, scanAwaitTimeoutMillis);
    }

    /** 异步触发启动期轻量头扫描（不阻塞 /v1/healthz 与点查，且不加载任何 float[] 向量）。 */
    public void startBackgroundHeaderScan() {
        if (!scanStarted.compareAndSet(false, true)) {
            return;
        }
        synchronized (lock) {
            scanInProgress = true;
            scanDelta = new HashMap<>();
        }
        Thread t = new Thread(this::runHeaderScan, "agent-memory-header-scan");
        t.setDaemon(true);
        this.scanThread = t;
        t.start();
    }

    /** 同步完成轻量头扫描（单测或直接调用时使用）。 */
    public void runHeaderScanSync() {
        if (!scanStarted.compareAndSet(false, true)) {
            awaitHeaderScan();
            return;
        }
        synchronized (lock) {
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
            if (t instanceof VirtualMachineError vme) {
                throw vme;
            }
            failed = true;
            this.scanFailed = true;
            OpsStructuredLog.warn(log, OpsEventCode.GENERAL, t,
                    "Background startup header scan failed; capacity/dimension checks will fail closed",
                    OpsStructuredLog.KV_MODULE, "agent-memory");
        } finally {
            long now = repository.nowMillis();
            synchronized (lock) {
                // AM-P2-10 & AM-P2-03: 已关闭或扫描失败时跳过部分状态回填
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
                            if (delta.deleted) {
                                sn.liveIds.remove(delta.recordId);
                                sn.expiring.remove(delta.recordId);
                            } else {
                                sn.liveIds.add(delta.recordId);
                                if (delta.expiresAtMillis != MemoryRecord.NO_EXPIRY) {
                                    sn.expiring.put(delta.recordId, delta.expiresAtMillis);
                                } else {
                                    sn.expiring.remove(delta.recordId);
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
                                it.remove();
                            }
                        }
                        NamespaceState state = namespaces.computeIfAbsent(
                                sn.nsHash, k -> new NamespaceState(sn.tenantId, sn.agentId, sn.nsHash));
                        state.liveCount = sn.liveIds.size();
                        if (sn.establishedDim > 0 && state.establishedDim == 0) {
                            state.establishedDim = sn.establishedDim;
                        }
                        state.expiringDeadlines.clear();
                        state.expiringDeadlines.putAll(sn.expiring);
                        state.recomputeEarliestExpiry();
                    }
                    scanInProgress = false;
                }
            }
            startupScanDone.countDown();
            if (!closed && !failed) {
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                OpsStructuredLog.info(log, OpsEventCode.GENERAL,
                        "Agent memory startup header scan finished",
                        OpsStructuredLog.KV_MODULE, "agent-memory",
                        "namespaces", scanned.size(),
                        "elapsedMs", elapsedMs);
            }
        }
    }

    /** 等待启动头扫描完成（AM-P2-03）：超时、中断、异常或已关闭时返回 {@code false}。 */
    public boolean awaitHeaderScan() {
        if (!scanStarted.get()) {
            return !closed;
        }
        try {
            boolean done = startupScanDone.await(scanAwaitTimeoutMillis, TimeUnit.MILLISECONDS);
            return done && !scanFailed && !closed;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Fail-Closed 门禁（AM-P1-03 + AM-P2-03）：写路径维度/容量校验前强制确认启动头扫描已成功完成。 */
    public void requireHeaderScanComplete() {
        if (!awaitHeaderScan()) {
            throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE,
                    "startup header scan did not complete; retry once initialization finishes");
        }
    }

    /** 写入成功后更新目录计数、TTL 账本、维度与（若已加载的）内存索引。 */
    public void onRecordPut(MemoryRecord record, boolean wasNewRecord) {
        onRecordPut(record, wasNewRecord, repository.nowMillis());
    }

    /** 使用调用方统一 {@code nowMillis} 的目录更新（AM-P2-08 精确处理刚被 purge 的续活计数）。 */
    public void onRecordPut(MemoryRecord record, boolean wasNewRecord, long nowMillis) {
        String tenant = record.scope().tenantId();
        String agent = record.scope().agentId();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);
        synchronized (lock) {
            if (closed) {
                return;
            }
            if (scanInProgress && scanDelta != null) {
                scanDelta.put(nsHash + "\0" + record.id(),
                        new DeltaMutation(tenant, agent, nsHash, record.id(), record.expiresAtMillis(), false));
            } else {
                NamespaceState state = namespaces.computeIfAbsent(
                        nsHash, k -> new NamespaceState(tenant, agent, nsHash));
                boolean purgedSelf = state.purgeExpired(nowMillis, record.id());
                if (wasNewRecord || purgedSelf) {
                    state.liveCount++;
                }
                if (record.expiresAtMillis() != MemoryRecord.NO_EXPIRY) {
                    state.expiringDeadlines.put(record.id(), record.expiresAtMillis());
                } else {
                    state.expiringDeadlines.remove(record.id());
                }
                state.recomputeEarliestExpiry();
            }
            if (record.hasEmbedding()) {
                NamespaceState state = namespaces.computeIfAbsent(
                        nsHash, k -> new NamespaceState(tenant, agent, nsHash));
                if (state.establishedDim == 0) {
                    state.establishedDim = record.embeddingDim();
                }
            }
            LoadedIndex loaded = lruIndexes.get(nsHash);
            if (loaded != null) {
                long oldBytes = loaded.residentBytes;
                try {
                    loaded.index.upsert(record, nowMillis);
                    long newBytes = loaded.index.residentBytes();
                    applyBytesDeltaLocked(tenant, loaded, oldBytes, newBytes);
                    evictIfOverBudgetLocked(nsHash);
                    if (totalResidentBytes > config.indexBudgetBytes()) {
                        // 单 namespace 扩张后自身超出全局预算：释放其常驻索引，后续查询走有界流式降级
                        evictNamespaceLocked(nsHash);
                        degradedTenants.add(tenant);
                    }
                } catch (RuntimeException ex) {
                    loaded.index.markDirty();
                    OpsStructuredLog.warn(log, OpsEventCode.GENERAL, ex,
                            "Failed incremental index update; marked dirty for lazy rebuild",
                            OpsStructuredLog.KV_MODULE, "agent-memory",
                            "tenant", tenant,
                            "agent", agent);
                }
            }
        }
    }

    /** 删除成功后更新目录计数、TTL 账本与（若已加载的）内存索引。 */
    public void onRecordDelete(String tenantId, String agentId, String recordId, boolean existed) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        long now = repository.nowMillis();
        synchronized (lock) {
            if (scanInProgress && scanDelta != null) {
                scanDelta.put(nsHash + "\0" + recordId,
                        new DeltaMutation(tenantId, agentId, nsHash, recordId, MemoryRecord.NO_EXPIRY, true));
            } else if (existed) {
                NamespaceState state = namespaces.get(nsHash);
                if (state != null) {
                    state.purgeExpired(now);
                    state.expiringDeadlines.remove(recordId);
                    if (state.liveCount > 0) {
                        state.liveCount--;
                    }
                    state.recomputeEarliestExpiry();
                }
            }
            LoadedIndex loaded = lruIndexes.get(nsHash);
            if (loaded != null) {
                long oldBytes = loaded.residentBytes;
                if (loaded.index.remove(recordId)) {
                    long newBytes = loaded.index.residentBytes();
                    applyBytesDeltaLocked(tenantId, loaded, oldBytes, newBytes);
                }
            }
        }
    }

    /** 查询回查发现索引项 stale/过期时按版本条件惰性清理槽位（调用方必须持有对应 namespace 写锁，AM-P1-02）。 */
    public void removeStaleFromLoadedIndex(String tenantId, String agentId, String recordId, long expectedVersion) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        synchronized (lock) {
            LoadedIndex loaded = lruIndexes.get(nsHash);
            if (loaded != null) {
                long oldBytes = loaded.residentBytes;
                if (loaded.index.removeIfVersionMatches(recordId, expectedVersion)) {
                    applyBytesDeltaLocked(tenantId, loaded, oldBytes, loaded.index.residentBytes());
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
            return state.liveCount;
        }
    }

    /** 若索引已加载且非 dirty 直接返回（刷新 LRU）；否则返回 {@code null} 提示调用方在写锁下按需重建。 */
    public ExactFlatIndex getLoadedIndexIfClean(String nsHash) {
        synchronized (lock) {
            LoadedIndex loaded = lruIndexes.get(nsHash);
            if (loaded == null || loaded.index.isDirty()) {
                return null;
            }
            return loaded.index;
        }
    }

    /**
     * 在调用方持有对应 namespace 写锁前提下，扫描权威 KV 重建该 namespace 的 {@link ExactFlatIndex} 并纳入预算账本。
     *
     * @return 若成功常驻返回索引；若单 namespace 自身已超全局预算则释放并返回 {@code null}（调用方走有界流式降级）
     */
    public ExactFlatIndex buildAndRegisterIndex(String tenantId, String agentId) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        long now = repository.nowMillis();
        ExactFlatIndex rebuilt = new ExactFlatIndex(config.maxRecordsPerNamespace());
        Map<String, Long> rebuiltExpiring = new HashMap<>();
        int[] liveScanned = new int[1];
        int[] foundDim = new int[1];
        boolean[] budgetExceededDuringBuild = new boolean[1];
        String[] mixedDimError = new String[1];
        long globalBudget = config.indexBudgetBytes();

        repository.scanNamespaceRecords(tenantId, agentId, true, record -> {
            liveScanned[0]++;
            if (record.expiresAtMillis() != MemoryRecord.NO_EXPIRY) {
                rebuiltExpiring.put(record.id(), record.expiresAtMillis());
            }
            if (record.hasEmbedding()) {
                if (foundDim[0] == 0) {
                    foundDim[0] = record.embeddingDim();
                }
                if (!budgetExceededDuringBuild[0] && mixedDimError[0] == null) {
                    try {
                        rebuilt.upsert(record, now);
                    } catch (IllegalArgumentException dimEx) {
                        // AM-P1-03: 捕获混合维度异常转为可诊断 409/降级，杜绝未捕获 500
                        mixedDimError[0] = dimEx.getMessage();
                        OpsStructuredLog.warn(log, OpsEventCode.GENERAL, dimEx,
                                "Mixed embedding dimensions encountered during namespace index build",
                                OpsStructuredLog.KV_MODULE, "agent-memory",
                                "tenant", tenantId,
                                "agent", agentId);
                        return;
                    } catch (MemoryException capEx) {
                        // 存储中记录数超出索引容量硬顶时安全退回有界流式降级
                        budgetExceededDuringBuild[0] = true;
                        rebuilt.trimToSize();
                        return;
                    }
                    if (rebuilt.residentBytes() > globalBudget) {
                        // 超出全局预算立即中止构建释放数组，防止大 namespace 构建期 OOM
                        budgetExceededDuringBuild[0] = true;
                        rebuilt.trimToSize();
                    }
                }
            }
        });

        if (mixedDimError[0] != null) {
            synchronized (lock) {
                evictNamespaceLocked(nsHash);
                degradedTenants.add(tenantId);
                fallbackScansTotal++;
            }
            throw new MemoryException(MemoryException.Code.CONFLICT,
                    "mixed embedding dimensions in namespace: " + mixedDimError[0]);
        }

        if (!budgetExceededDuringBuild[0]) {
            rebuilt.trimToSize();
        }
        long builtBytes = budgetExceededDuringBuild[0] ? Long.MAX_VALUE : rebuilt.residentBytes();

        synchronized (lock) {
            NamespaceState state = namespaces.computeIfAbsent(
                    nsHash, k -> new NamespaceState(tenantId, agentId, nsHash));
            if (!scanInProgress) {
                state.liveCount = liveScanned[0];
                state.expiringDeadlines.clear();
                state.expiringDeadlines.putAll(rebuiltExpiring);
                state.recomputeEarliestExpiry();
            }
            if (foundDim[0] > 0) {
                state.establishedDim = foundDim[0];
            }

            if (builtBytes > globalBudget) {
                evictNamespaceLocked(nsHash);
                degradedTenants.add(tenantId);
                fallbackScansTotal++;
                return null;
            }

            // 移除旧实例（若存在）后先按 LRU 腾出足够空间，再登记新索引
            evictNamespaceLocked(nsHash);
            while (totalResidentBytes + builtBytes > globalBudget && !lruIndexes.isEmpty()) {
                String eldestKey = lruIndexes.keySet().iterator().next();
                evictNamespaceLocked(eldestKey);
                evictionsTotal++;
            }
            if (totalResidentBytes + builtBytes > globalBudget) {
                degradedTenants.add(tenantId);
                fallbackScansTotal++;
                return null;
            }
            LoadedIndex entry = new LoadedIndex(tenantId, agentId, nsHash, rebuilt, builtBytes);
            lruIndexes.put(nsHash, entry);
            totalResidentBytes += builtBytes;
            tenantResidentBytes.merge(tenantId, builtBytes, Long::sum);
            degradedTenants.remove(tenantId);
            rebuilt.clearDirty();
            return rebuilt;
        }
    }

    public void recordStreamingFallback(String tenantId) {
        synchronized (lock) {
            fallbackScansTotal++;
            degradedTenants.add(tenantId);
        }
    }

    public MemoryStats statsForTenant(String tenantId) {
        awaitHeaderScan();
        long now = repository.nowMillis();
        synchronized (lock) {
            long records = 0L;
            int activeNamespaces = 0;
            for (NamespaceState state : namespaces.values()) {
                if (!tenantId.equals(state.tenantId)) {
                    continue;
                }
                state.purgeExpired(now);
                if (state.liveCount > 0) {
                    records += state.liveCount;
                    activeNamespaces++;
                }
            }
            long resident = tenantResidentBytes.getOrDefault(tenantId, 0L);
            long budgetShare = tokenRegistry.budgetShareForTenant(tenantId, config.indexBudgetBytes());
            boolean degraded = degradedTenants.contains(tenantId) || totalResidentBytes > config.indexBudgetBytes();
            return new MemoryStats(records, resident, budgetShare, activeNamespaces, degraded);
        }
    }

    public MemoryStats statsForNamespace(String tenantId, String agentId) {
        awaitHeaderScan();
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        long now = repository.nowMillis();
        synchronized (lock) {
            NamespaceState state = namespaces.get(nsHash);
            long records = 0L;
            if (state != null) {
                state.purgeExpired(now);
                records = state.liveCount;
            }
            LoadedIndex loaded = lruIndexes.get(nsHash);
            long resident = loaded == null ? 0L : loaded.residentBytes;
            long budgetShare = tokenRegistry.budgetShareForTenant(tenantId, config.indexBudgetBytes());
            boolean degraded = degradedTenants.contains(tenantId) || totalResidentBytes > config.indexBudgetBytes();
            return new MemoryStats(records, resident, budgetShare, records > 0 ? 1 : 0, degraded);
        }
    }

    public long totalResidentBytes() {
        synchronized (lock) {
            return totalResidentBytes;
        }
    }

    public int loadedNamespaceCount() {
        synchronized (lock) {
            return lruIndexes.size();
        }
    }

    public long evictionsTotal() {
        synchronized (lock) {
            return evictionsTotal;
        }
    }

    public long fallbackScansTotal() {
        synchronized (lock) {
            return fallbackScansTotal;
        }
    }

    public long totalLiveRecordsApprox() {
        long now = repository.nowMillis();
        synchronized (lock) {
            long sum = 0L;
            for (NamespaceState state : namespaces.values()) {
                state.purgeExpired(now);
                sum += state.liveCount;
            }
            return sum;
        }
    }

    private void applyBytesDeltaLocked(String tenantId, LoadedIndex loaded, long oldBytes, long newBytes) {
        long delta = newBytes - oldBytes;
        loaded.residentBytes = newBytes;
        totalResidentBytes = Math.max(0L, totalResidentBytes + delta);
        long updatedTenant = Math.max(0L, tenantResidentBytes.getOrDefault(tenantId, 0L) + delta);
        if (updatedTenant == 0L) {
            tenantResidentBytes.remove(tenantId);
        } else {
            tenantResidentBytes.put(tenantId, updatedTenant);
        }
    }

    private void evictIfOverBudgetLocked(String keepNsHash) {
        long globalBudget = config.indexBudgetBytes();
        if (totalResidentBytes <= globalBudget) {
            return;
        }
        Iterator<Map.Entry<String, LoadedIndex>> it = lruIndexes.entrySet().iterator();
        while (totalResidentBytes > globalBudget && it.hasNext()) {
            Map.Entry<String, LoadedIndex> entry = it.next();
            if (entry.getKey().equals(keepNsHash)) {
                continue;
            }
            LoadedIndex evicted = entry.getValue();
            it.remove();
            subtractResidentLocked(evicted);
            evictionsTotal++;
        }
    }

    private void evictNamespaceLocked(String nsHash) {
        LoadedIndex removed = lruIndexes.remove(nsHash);
        if (removed != null) {
            subtractResidentLocked(removed);
        }
    }

    private void subtractResidentLocked(LoadedIndex removed) {
        totalResidentBytes = Math.max(0L, totalResidentBytes - removed.residentBytes);
        long updatedTenant = Math.max(0L,
                tenantResidentBytes.getOrDefault(removed.tenantId, 0L) - removed.residentBytes);
        if (updatedTenant == 0L) {
            tenantResidentBytes.remove(removed.tenantId);
        } else {
            tenantResidentBytes.put(removed.tenantId, updatedTenant);
        }
    }

    @Override
    public void close() {
        closed = true;
        Thread t = this.scanThread;
        if (t != null && t.isAlive()) {
            t.interrupt();
            try {
                // AM-P2-10: 有界 join 扫描线程，避免 close 后扫描 finally 继续回填或与关库重叠
                t.join(3_000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            lruIndexes.clear();
            tenantResidentBytes.clear();
            namespaces.clear();
            degradedTenants.clear();
            if (scanDelta != null) {
                scanDelta.clear();
                scanDelta = null;
            }
            scanInProgress = false;
            totalResidentBytes = 0L;
        }
        startupScanDone.countDown();
    }

    private static final class NamespaceState {
        final String tenantId;
        final String agentId;
        final String nsHash;
        long liveCount;
        int establishedDim;
        final Map<String, Long> expiringDeadlines = new HashMap<>();
        long earliestExpiryMs = Long.MAX_VALUE;

        NamespaceState(String tenantId, String agentId, String nsHash) {
            this.tenantId = tenantId;
            this.agentId = agentId;
            this.nsHash = nsHash;
        }

        void purgeExpired(long nowMillis) {
            purgeExpired(nowMillis, null);
        }

        /** 清理过期 TTL 项并返回 {@code targetRecordId} 是否在本次清理中被移除（AM-P2-08）。 */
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
                    if (targetRecordId != null && targetRecordId.equals(entry.getKey())) {
                        removedTarget = true;
                    }
                    it.remove();
                    if (liveCount > 0) {
                        liveCount--;
                    }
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

    private static final class LoadedIndex {
        final String tenantId;
        final String agentId;
        final String nsHash;
        final ExactFlatIndex index;
        long residentBytes;

        LoadedIndex(String tenantId, String agentId, String nsHash, ExactFlatIndex index, long residentBytes) {
            this.tenantId = tenantId;
            this.agentId = agentId;
            this.nsHash = nsHash;
            this.index = index;
            this.residentBytes = residentBytes;
        }
    }

    private static final class ScannedNamespace {
        final String tenantId;
        final String agentId;
        final String nsHash;
        int establishedDim;
        final Set<String> liveIds = new HashSet<>();
        final Map<String, Long> expiring = new HashMap<>();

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
            boolean deleted) {
    }
}
