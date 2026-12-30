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
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-namespace 懒加载索引目录、预算账本与启动轻量头扫描协调器（IB-2 + IB-3 + v7.4.0 S1 竞态与长稳收口）：
 * <ul>
 *   <li><strong>R1/R2 Fail-Closed 启动屏障</strong>：生产扩展路径以 {@code requireStartupScan=true} 构造，
 *       启动头扫描成功前全路径 Fail-Closed（503），且 VME/异常均准确置位失败并释放等待者；</li>
 *   <li><strong>R3/R4 精确 TTL 与防 ABA</strong>：{@link #onRecordDelete} 复用调用方统一 {@code nowMillis} 与
 *       {@code purgedSelf} 杜绝双扣；每 namespace 单调最大版本（配合有界卸载版本表与兜底水位）+ 索引代际号杜绝版本 ABA；</li>
 *   <li><strong>R5/R6/R7/R8 并发与生命周期闭环</strong>：返回带代际号的 {@link LoadedIndexHandle} 支持读锁内复核；
 *       缓存超预算代际避免重复构建双扫；全入口检查 {@code closed}；按 {@code nsHash} 细粒度记录降级状态；</li>
 *   <li><strong>Session 3 LRU 读零副作用 + P1-01 空 namespace 零泄漏</strong>：维护只读 {@code indexLookup} 供统计读取不扰动 LRU；
 *       零存活记录不注册空索引且归零即回收 {@code NamespaceState}。</li>
 * </ul>
 */
public final class NamespaceIndexCatalog implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NamespaceIndexCatalog.class);

    public static final long DEFAULT_SCAN_AWAIT_TIMEOUT_MILLIS = 60_000L;
    private static final int MAX_EVICTED_NS_VERSION_ENTRIES = 4_096;

    /** 带单调代际号的索引句柄（R4/R5：支持读锁内复核与代际条件 stale 清理）。 */
    public record LoadedIndexHandle(ExactFlatIndex index, long generation, boolean empty) {
        public static final LoadedIndexHandle EMPTY = new LoadedIndexHandle(null, 0L, true);
    }

    private final KvMemoryRepository repository;
    private final AgentMemoryConfig config;
    private final TokenRegistry tokenRegistry;
    private final long scanAwaitTimeoutMillis;
    private final boolean requireStartupScan;

    private final Object lock = new Object();
    private final Map<String, NamespaceState> namespaces = new HashMap<>();
    private final LinkedHashMap<String, LoadedIndex> lruIndexes = new LinkedHashMap<>(32, 0.75f, true);
    /** 并行只读索引查找表（Session 3：供 statsForNamespace 与代际复核使用，绝不扰动 lruIndexes 访问序）。 */
    private final Map<String, LoadedIndex> indexLookup = new HashMap<>();
    private final Map<String, Long> tenantResidentBytes = new HashMap<>();
    /** 按 nsHash 细粒度记录降级原因（R8：避免同租户另一 namespace 成功掩盖当前降级）。 */
    private final Map<String, DegradedEntry> degradedNamespaces = new HashMap<>();
    /** 有界记录已回收空 namespace 的历史最大版本（R4 + P1-01 兼顾防 ABA 与堆有界）。 */
    private final LinkedHashMap<String, Long> evictedNsMaxVersions = new LinkedHashMap<>(64, 0.75f, true);
    private long evictedOverflowVersionFloor;
    private final AtomicLong nextIndexGeneration = new AtomicLong(1L);
    private long totalResidentBytes;
    private long evictionsTotal;
    private long fallbackScansTotal;

    private boolean scanInProgress;
    private boolean scanCompleted;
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
        this.scanAwaitTimeoutMillis = Math.max(1L, scanAwaitTimeoutMillis);
        this.requireStartupScan = requireStartupScan;
    }

    /** 异步触发启动期轻量头扫描（不阻塞 /v1/healthz，且不加载任何 float[] 向量）。 */
    public void startBackgroundHeaderScan() {
        if (closed || !scanStarted.compareAndSet(false, true)) {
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

    /** 同步完成轻量头扫描（单测或直接调用时使用）。 */
    public void runHeaderScanSync() {
        if (closed) {
            return;
        }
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

    /** 等待启动头扫描完成（R1 + AM-P2-03）：超时、中断、异常、未启且强制要求扫描或已关闭时返回 {@code false}。 */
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

    /** Fail-Closed 门禁（R1 + AM-P1-03 + AM-P2-03）：全部读写/搜索/统计路径前确认启动头扫描成功完成。 */
    public void requireHeaderScanComplete() {
        if (!awaitHeaderScan()) {
            throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE,
                    closed ? "agent memory catalog is closed"
                            : "startup header scan did not complete; retry once initialization finishes");
        }
    }

    /**
     * 分配当前 namespace 严格单调递增版本号（R4：消除 TTL 过期/删除/LRU 淘汰/空 ns 回收后的 version=1 ABA）。
     * 调用方持有对应 namespace 写锁。
     */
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

    /** 写入成功后更新目录计数、TTL 账本、维度与（若已加载的）内存索引。 */
    public void onRecordPut(MemoryRecord record, boolean wasNewRecord) {
        onRecordPut(record, wasNewRecord, repository.nowMillis());
    }

    /** 使用调用方统一 {@code nowMillis} 的目录更新（AM-P2-08 + R4/R6/R7/R8）。 */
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
                        new DeltaMutation(tenant, agent, nsHash, record.id(),
                                record.expiresAtMillis(), record.version(), false));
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
            }
            if (record.hasEmbedding()) {
                NamespaceState state = getOrCreateNamespaceLocked(nsHash, tenant, agent);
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
                        evictNamespaceLocked(nsHash);
                        markDegradedLocked(nsHash, tenant, "index_budget_exceeded");
                        NamespaceState state = namespaces.get(nsHash);
                        if (state != null) {
                            state.overBudgetAtMutationGen = state.mutationGeneration;
                        }
                    }
                } catch (RuntimeException ex) {
                    loaded.index.markDirty();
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

    /** 删除成功后更新目录计数、TTL 账本与（若已加载的）内存索引。 */
    public void onRecordDelete(String tenantId, String agentId, String recordId, boolean existed) {
        onRecordDelete(tenantId, agentId, recordId, existed, repository.nowMillis());
    }

    /** 使用调用方统一 {@code nowMillis} 的删除目录更新（R3 杜绝跨 TTL 双扣 + R7 close 检查 + P1-01 空 ns 回收）。 */
    public void onRecordDelete(String tenantId, String agentId, String recordId, boolean existed, long nowMillis) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        synchronized (lock) {
            if (closed) {
                return;
            }
            if (scanInProgress && scanDelta != null) {
                scanDelta.put(nsHash + "\0" + recordId,
                        new DeltaMutation(tenantId, agentId, nsHash, recordId,
                                MemoryRecord.NO_EXPIRY, 0L, true));
            } else if (existed) {
                NamespaceState state = namespaces.get(nsHash);
                if (state != null) {
                    boolean purgedSelf = state.purgeExpired(nowMillis, recordId);
                    state.expiringDeadlines.remove(recordId);
                    if (!purgedSelf && state.liveCount > 0) {
                        state.liveCount--;
                    }
                    state.mutationGeneration++;
                    state.overBudgetAtMutationGen = -1L;
                    state.recomputeEarliestExpiry();
                }
            }
            LoadedIndex loaded = indexLookup.get(nsHash);
            if (loaded != null) {
                long oldBytes = loaded.residentBytes;
                if (loaded.index.remove(recordId)) {
                    long newBytes = loaded.index.residentBytes();
                    applyBytesDeltaLocked(tenantId, loaded, oldBytes, newBytes);
                }
            }
            pruneIfEmptyLocked(nsHash);
        }
    }

    /** 查询回查发现索引项 stale/过期时按版本条件惰性清理槽位（兼容旧签名）。 */
    public void removeStaleFromLoadedIndex(String tenantId, String agentId, String recordId, long expectedVersion) {
        removeStaleFromLoadedIndex(tenantId, agentId, recordId, expectedVersion, -1L);
    }

    /** 按（索引代际 + 记录版本）双重条件清理 stale 槽位（R4 + R7）。 */
    public void removeStaleFromLoadedIndex(
            String tenantId, String agentId, String recordId, long expectedVersion, long expectedIndexGeneration) {
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        synchronized (lock) {
            if (closed) {
                return;
            }
            LoadedIndex loaded = indexLookup.get(nsHash);
            if (loaded == null) {
                return;
            }
            if (expectedIndexGeneration > 0L && loaded.generation != expectedIndexGeneration) {
                return;
            }
            long oldBytes = loaded.residentBytes;
            if (loaded.index.removeIfVersionMatches(recordId, expectedVersion)) {
                applyBytesDeltaLocked(tenantId, loaded, oldBytes, loaded.index.residentBytes());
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
            long live = state.liveCount;
            pruneIfEmptyLocked(nsHash);
            return live;
        }
    }

    /**
     * R6：若该 namespace 已在当前变更代际下证实超过全局预算，直接跳过重复构建与 256 MiB 垃圾分配。
     */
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

    /**
     * P1-01：启动头扫描完成后若目录中不存在该 namespace，则 O(1) 确认其为空，避免无谓全扫与空条目泄漏。
     */
    public boolean isKnownEmptyNamespace(String nsHash) {
        synchronized (lock) {
            if (closed || !scanCompleted) {
                return false;
            }
            NamespaceState state = namespaces.get(nsHash);
            return state == null && !indexLookup.containsKey(nsHash);
        }
    }

    /** R5：在调用方已持 namespace 读锁内复核此前获取的句柄是否仍为当前有效且非 dirty 实例（不扰动 LRU）。 */
    public boolean isHandleCurrentAndClean(String nsHash, long expectedGeneration) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            LoadedIndex loaded = indexLookup.get(nsHash);
            return loaded != null
                    && loaded.generation == expectedGeneration
                    && !loaded.index.isDirty();
        }
    }

    /** 若索引已加载且非 dirty 直接返回带代际号的句柄（刷新 LRU）；否则返回 {@code null}。 */
    public LoadedIndexHandle getLoadedIndexHandleIfClean(String nsHash) {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            LoadedIndex loaded = lruIndexes.get(nsHash);
            if (loaded == null || loaded.index.isDirty()) {
                return null;
            }
            return new LoadedIndexHandle(loaded.index, loaded.generation, false);
        }
    }

    /** 兼容旧调用点：返回干净索引引用或 {@code null}。 */
    public ExactFlatIndex getLoadedIndexIfClean(String nsHash) {
        LoadedIndexHandle handle = getLoadedIndexHandleIfClean(nsHash);
        return handle == null ? null : handle.index();
    }

    /**
     * 在调用方持有对应 namespace 写锁前提下，扫描权威 KV 重建该 namespace 的 {@link ExactFlatIndex} 并纳入预算账本。
     *
     * @return 成功常驻返回带代际号句柄；零记录返回 {@link LoadedIndexHandle#EMPTY}（不登记空条目，P1-01）；
     *         单 namespace 超全局预算返回 {@code null} 并缓存超预算代际（R6）
     */
    public LoadedIndexHandle buildAndRegisterIndexHandle(String tenantId, String agentId) {
        if (closed) {
            throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE, "agent memory catalog is closed");
        }
        String nsHash = NamespaceKeys.namespaceHash(tenantId, agentId);
        long now = repository.nowMillis();
        ExactFlatIndex rebuilt = new ExactFlatIndex(config.maxRecordsPerNamespace());
        Map<String, Long> rebuiltExpiring = new HashMap<>();
        int[] liveScanned = new int[1];
        int[] foundDim = new int[1];
        long[] maxVerScanned = new long[1];
        boolean[] budgetExceededDuringBuild = new boolean[1];
        String[] mixedDimError = new String[1];
        long globalBudget = config.indexBudgetBytes();

        repository.scanNamespaceRecords(tenantId, agentId, true, record -> {
            liveScanned[0]++;
            if (record.version() > maxVerScanned[0]) {
                maxVerScanned[0] = record.version();
            }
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
                        mixedDimError[0] = dimEx.getMessage();
                        OpsStructuredLog.warn(log, OpsEventCode.GENERAL, dimEx,
                                "Mixed embedding dimensions encountered during namespace index build",
                                OpsStructuredLog.KV_MODULE, "agent-memory",
                                "tenant", tenantId,
                                "agent", agentId);
                        return;
                    } catch (MemoryException capEx) {
                        budgetExceededDuringBuild[0] = true;
                        rebuilt.trimToSize();
                        return;
                    }
                    if (rebuilt.residentBytes() > globalBudget) {
                        budgetExceededDuringBuild[0] = true;
                        rebuilt.trimToSize();
                    }
                }
            }
        });

        if (mixedDimError[0] != null) {
            synchronized (lock) {
                if (!closed) {
                    evictNamespaceLocked(nsHash);
                    markDegradedLocked(nsHash, tenantId, "mixed_dimensions");
                    fallbackScansTotal++;
                }
            }
            throw new MemoryException(MemoryException.Code.CONFLICT,
                    "mixed embedding dimensions in namespace: " + mixedDimError[0]);
        }

        if (!budgetExceededDuringBuild[0]) {
            rebuilt.trimToSize();
        }
        long builtBytes = budgetExceededDuringBuild[0] ? Long.MAX_VALUE : rebuilt.residentBytes();

        synchronized (lock) {
            // R7：锁内二次校验 closed，杜绝并发 close() 后回填注册
            if (closed) {
                throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE, "agent memory catalog is closed");
            }
            // P1-01：空 namespace 绝不登记 NamespaceState 与 0 字节 LoadedIndex
            if (liveScanned[0] == 0) {
                evictNamespaceLocked(nsHash);
                degradedNamespaces.remove(nsHash);
                NamespaceState existing = namespaces.get(nsHash);
                if (existing != null && !scanInProgress) {
                    existing.liveCount = 0;
                    existing.expiringDeadlines.clear();
                    existing.recomputeEarliestExpiry();
                    pruneIfEmptyLocked(nsHash);
                }
                return LoadedIndexHandle.EMPTY;
            }

            NamespaceState state = getOrCreateNamespaceLocked(nsHash, tenantId, agentId);
            if (!scanInProgress) {
                state.liveCount = liveScanned[0];
                state.expiringDeadlines.clear();
                state.expiringDeadlines.putAll(rebuiltExpiring);
                state.recomputeEarliestExpiry();
            }
            if (foundDim[0] > 0) {
                state.establishedDim = foundDim[0];
            }
            if (maxVerScanned[0] > state.maxVersion) {
                state.maxVersion = maxVerScanned[0];
            }

            if (builtBytes > globalBudget) {
                evictNamespaceLocked(nsHash);
                markDegradedLocked(nsHash, tenantId, "index_budget_exceeded");
                state.overBudgetAtMutationGen = state.mutationGeneration;
                fallbackScansTotal++;
                return null;
            }

            evictNamespaceLocked(nsHash);
            while (totalResidentBytes + builtBytes > globalBudget && !lruIndexes.isEmpty()) {
                String eldestKey = lruIndexes.keySet().iterator().next();
                evictNamespaceLocked(eldestKey);
                evictionsTotal++;
            }
            if (totalResidentBytes + builtBytes > globalBudget) {
                markDegradedLocked(nsHash, tenantId, "index_budget_exceeded");
                state.overBudgetAtMutationGen = state.mutationGeneration;
                fallbackScansTotal++;
                return null;
            }
            long gen = nextIndexGeneration.incrementAndGet();
            LoadedIndex entry = new LoadedIndex(tenantId, agentId, nsHash, rebuilt, builtBytes, gen);
            lruIndexes.put(nsHash, entry);
            indexLookup.put(nsHash, entry);
            totalResidentBytes += builtBytes;
            tenantResidentBytes.merge(tenantId, builtBytes, Long::sum);
            // R8：仅清除当前 nsHash 的降级标记，绝不抹除同租户其他 namespace 的降级状态
            degradedNamespaces.remove(nsHash);
            state.overBudgetAtMutationGen = -1L;
            rebuilt.clearDirty();
            return new LoadedIndexHandle(rebuilt, gen, false);
        }
    }

    /** 兼容旧调用点：返回重建索引或 {@code null}。 */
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
                    records += state.liveCount;
                    activeNamespaces++;
                } else if (state.expiringDeadlines.isEmpty()) {
                    String nsHash = mapEntry.getKey();
                    recordEvictedVersionLocked(nsHash, state.maxVersion);
                    it.remove();
                    evictNamespaceLocked(nsHash);
                    degradedNamespaces.remove(nsHash);
                }
            }
            long resident = tenantResidentBytes.getOrDefault(tenantId, 0L);
            long budgetShare = tokenRegistry.budgetShareForTenant(tenantId, config.indexBudgetBytes());
            boolean degraded = hasDegradedNamespaceForTenantLocked(tenantId)
                    || totalResidentBytes > config.indexBudgetBytes();
            return new MemoryStats(records, resident, budgetShare, activeNamespaces, degraded);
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
                records = state.liveCount;
                pruneIfEmptyLocked(nsHash);
            }
            // Session 3：只读查询使用 indexLookup，严禁调用 accessOrder=true 的 lruIndexes.get() 扰动淘汰序
            LoadedIndex loaded = indexLookup.get(nsHash);
            long resident = loaded == null ? 0L : loaded.residentBytes;
            long budgetShare = tokenRegistry.budgetShareForTenant(tenantId, config.indexBudgetBytes());
            boolean degraded = degradedNamespaces.containsKey(nsHash)
                    || totalResidentBytes > config.indexBudgetBytes();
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

    /** 当前目录中追踪的活跃 namespace 元数据条目数（供 P1-01 门禁验证空 ns 回收）。 */
    public int trackedNamespaceCount() {
        synchronized (lock) {
            return namespaces.size();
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
            Iterator<Map.Entry<String, NamespaceState>> it = namespaces.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, NamespaceState> e = it.next();
                NamespaceState state = e.getValue();
                state.purgeExpired(now);
                if (state.liveCount == 0 && state.expiringDeadlines.isEmpty()) {
                    String nsHash = e.getKey();
                    recordEvictedVersionLocked(nsHash, state.maxVersion);
                    it.remove();
                    evictNamespaceLocked(nsHash);
                    degradedNamespaces.remove(nsHash);
                } else {
                    sum += state.liveCount;
                }
            }
            return sum;
        }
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

    private void pruneIfEmptyLocked(String nsHash) {
        NamespaceState state = namespaces.get(nsHash);
        if (state != null && state.liveCount == 0 && state.expiringDeadlines.isEmpty()) {
            recordEvictedVersionLocked(nsHash, state.maxVersion);
            namespaces.remove(nsHash);
            evictNamespaceLocked(nsHash);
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
            indexLookup.remove(entry.getKey());
            subtractResidentLocked(evicted);
            evictionsTotal++;
        }
    }

    private void evictNamespaceLocked(String nsHash) {
        LoadedIndex removed = lruIndexes.remove(nsHash);
        indexLookup.remove(nsHash);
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
                t.join(3_000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            lruIndexes.clear();
            indexLookup.clear();
            tenantResidentBytes.clear();
            namespaces.clear();
            degradedNamespaces.clear();
            evictedNsMaxVersions.clear();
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
        long maxVersion;
        long mutationGeneration;
        long overBudgetAtMutationGen = -1L;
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

        /** 清理过期 TTL 项并返回 {@code targetRecordId} 是否在本次清理中被移除（AM-P2-08 + R3）。 */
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

    private static final class LoadedIndex {
        final String tenantId;
        final String agentId;
        final String nsHash;
        final ExactFlatIndex index;
        final long generation;
        long residentBytes;

        LoadedIndex(String tenantId, String agentId, String nsHash,
                    ExactFlatIndex index, long residentBytes, long generation) {
            this.tenantId = tenantId;
            this.agentId = agentId;
            this.nsHash = nsHash;
            this.index = index;
            this.residentBytes = residentBytes;
            this.generation = generation;
        }
    }

    private record DegradedEntry(String tenantId, String reason) {
    }

    private static final class ScannedNamespace {
        final String tenantId;
        final String agentId;
        final String nsHash;
        int establishedDim;
        long maxVersion;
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
            long version,
            boolean deleted) {
    }
}
