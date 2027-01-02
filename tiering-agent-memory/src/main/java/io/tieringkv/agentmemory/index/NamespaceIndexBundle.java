package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单个 namespace 的常驻索引组合句柄（{@code hotDelta} + 不可变 {@code sealedSegments}）与 Pin/租约生命周期（S4 + 护栏 1）：
 * <ul>
 *   <li>读查询通过 {@link #tryPin()} 获取 {@link IndexLease}（{@code AutoCloseable}），防止并发逐出造成撕裂或 NPE；</li>
 *   <li>护栏 1：若逐出发生时仍有在途读（{@code pinCount > 0}），句柄进入 {@code EVICTING_PINNED}，
 *       其已记账字节继续留在 {@link IndexBudgetManager} 中，直到最后一个 {@link IndexLease#close()} 使
 *       {@code pinCount -> 0} 才原子且唯一一次归还预算字节；</li>
 *   <li>释放回调仅获取叶子锁 {@link IndexBudgetManager}，严守全局单向锁序。</li>
 * </ul>
 */
public final class NamespaceIndexBundle {

    private static final long BUNDLE_MANIFEST_BYTES = 64L;

    /** 读查询租约：持有期间保障底层段与热点索引不被提前归还释放。 */
    public static final class IndexLease implements AutoCloseable {
        public static final IndexLease EMPTY = new IndexLease(null, -1L, true);

        private final NamespaceIndexBundle bundle;
        private final long generation;
        private final boolean empty;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private IndexLease(NamespaceIndexBundle bundle, long generation, boolean empty) {
            this.bundle = bundle;
            this.generation = generation;
            this.empty = empty;
        }

        public boolean isEmpty() {
            return empty;
        }

        public long generation() {
            return generation;
        }

        public NamespaceIndexBundle bundle() {
            return bundle;
        }

        @Override
        public void close() {
            if (!empty && bundle != null && closed.compareAndSet(false, true)) {
                bundle.unpin();
            }
        }
    }

    private final String tenantId;
    private final String agentId;
    private final String nsHash;
    private final long generation;
    private final long namespaceGeneration;
    private final IndexMode mode;
    private final ExactFlatIndex hotDelta;
    private final List<MemoryIndexSegment> sealedSegments;
    private final IndexBudgetManager budgetManager;

    private final AtomicInteger pinCount = new AtomicInteger(0);
    private final AtomicBoolean evicted = new AtomicBoolean(false);
    private final AtomicBoolean budgetReleased = new AtomicBoolean(false);
    private volatile boolean dirty;
    private volatile IndexBudgetManager.BytesBreakdown accountedBreakdown;

    public NamespaceIndexBundle(
            String tenantId,
            String agentId,
            String nsHash,
            long generation,
            long namespaceGeneration,
            IndexMode mode,
            ExactFlatIndex hotDelta,
            List<MemoryIndexSegment> sealedSegments,
            IndexBudgetManager budgetManager,
            IndexBudgetManager.BytesBreakdown initialBreakdown) {
        this.tenantId = tenantId;
        this.agentId = agentId;
        this.nsHash = nsHash;
        this.generation = generation;
        this.namespaceGeneration = namespaceGeneration;
        this.mode = mode;
        this.hotDelta = hotDelta;
        this.sealedSegments = sealedSegments == null ? List.of() : List.copyOf(sealedSegments);
        this.budgetManager = budgetManager;
        this.accountedBreakdown = initialBreakdown;
    }

    public String tenantId() {
        return tenantId;
    }

    public String agentId() {
        return agentId;
    }

    public String nsHash() {
        return nsHash;
    }

    public long generation() {
        return generation;
    }

    public long namespaceGeneration() {
        return namespaceGeneration;
    }

    public IndexMode mode() {
        return mode;
    }

    public ExactFlatIndex hotDelta() {
        return hotDelta;
    }

    public List<MemoryIndexSegment> sealedSegments() {
        return sealedSegments;
    }

    public boolean isDirty() {
        return dirty || hotDelta.isDirty();
    }

    public void markDirty() {
        this.dirty = true;
        this.hotDelta.markDirty();
    }

    public boolean isEvicted() {
        return evicted.get();
    }

    public int pinCount() {
        return pinCount.get();
    }

    public IndexBudgetManager.BytesBreakdown accountedBreakdown() {
        return accountedBreakdown;
    }

    public void setAccountedBreakdown(IndexBudgetManager.BytesBreakdown updated) {
        this.accountedBreakdown = updated;
    }

    public long accountedTotalBytes() {
        return accountedBreakdown.totalBytes();
    }

    /** 计算当前精确的 5 类常驻字节拆分。 */
    public IndexBudgetManager.BytesBreakdown computeCurrentBreakdown() {
        long hotBytes = sealedSegments.isEmpty() ? hotDelta.residentBytes() : 0L;
        long deltaBytes = sealedSegments.isEmpty() ? 0L : hotDelta.residentBytes();
        long segBytes = 0L;
        long manifestBytes = BUNDLE_MANIFEST_BYTES;
        long tombBytes = 0L;
        for (MemoryIndexSegment seg : sealedSegments) {
            segBytes += seg.segmentBytes();
            manifestBytes += seg.manifestBytes();
            tombBytes += seg.tombstoneBytes();
        }
        return new IndexBudgetManager.BytesBreakdown(hotBytes, deltaBytes, segBytes, manifestBytes, tombBytes);
    }

    /** 若存在纯 SQ8 段（无 FP32），对过滤或混合权重查询需回退有界流式精确扫描保证 recall=1.0。 */
    public boolean requiresStreamingExactFor(MemoryQuery query) {
        if (sealedSegments.isEmpty()) {
            return false;
        }
        boolean filteredOrHybrid = MemoryIndexSegment.hasNonVectorFilter(query) || !query.weights().isPureCosine();
        if (!filteredOrHybrid) {
            return false;
        }
        for (MemoryIndexSegment seg : sealedSegments) {
            if (seg.requiresStreamingExactForFilteredOrHybrid()) {
                return true;
            }
        }
        return false;
    }

    /** 获取读查询 Pin 租约；若句柄已进入逐出态返回 {@code null}。 */
    public IndexLease tryPin() {
        while (true) {
            if (evicted.get()) {
                return null;
            }
            int current = pinCount.get();
            if (pinCount.compareAndSet(current, current + 1)) {
                if (evicted.get()) {
                    unpin();
                    return null;
                }
                return new IndexLease(this, generation, false);
            }
        }
    }

    /**
     * 标记本句柄已从目录逐出：
     * <ul>
     *   <li>若当前 {@code pinCount == 0}，立即向 {@link IndexBudgetManager} 归还字节；</li>
     *   <li>若当前 {@code pinCount > 0}，进入 {@code EVICTING_PINNED}（记 {@code pinnedDeferral}），
     *       待最后一次 {@link IndexLease#close()} 将 {@code pinCount} 降至 0 时再释放（护栏 1）。</li>
     * </ul>
     */
    public boolean markEvictedAndReleaseIfUnpinned() {
        evicted.set(true);
        if (pinCount.get() == 0) {
            releaseBudgetOnce();
            return true;
        }
        budgetManager.recordPinnedDeferral();
        return false;
    }

    private void unpin() {
        int remaining = pinCount.decrementAndGet();
        if (remaining == 0 && evicted.get()) {
            releaseBudgetOnce();
        }
    }

    private void releaseBudgetOnce() {
        if (budgetReleased.compareAndSet(false, true)) {
            IndexBudgetManager.BytesBreakdown snapshot = this.accountedBreakdown;
            budgetManager.releaseBreakdown(tenantId, snapshot);
        }
    }

    /** 增量写入：先对已封存段中同 id 旧槽位打墓碑，再写入 {@code hotDelta}。 */
    public void upsertRecord(MemoryRecord record, long nowMillis) {
        for (MemoryIndexSegment seg : sealedSegments) {
            seg.markTombstone(record.id());
        }
        hotDelta.upsert(record, nowMillis);
    }

    /** 增量删除：同时清理 {@code hotDelta} 并对已封存段打墓碑。 */
    public boolean removeRecord(String recordId) {
        boolean removed = hotDelta.remove(recordId);
        for (MemoryIndexSegment seg : sealedSegments) {
            if (seg.markTombstone(recordId)) {
                removed = true;
            }
        }
        return removed;
    }

    /** 版本条件 stale 清理（R4）。 */
    public boolean removeIfVersionMatches(String recordId, long expectedVersion) {
        boolean removed = hotDelta.removeIfVersionMatches(recordId, expectedVersion);
        for (MemoryIndexSegment seg : sealedSegments) {
            if (seg.markTombstoneIfVersionMatches(recordId, expectedVersion)) {
                removed = true;
            }
        }
        return removed;
    }

    /** 合并检索 {@code hotDelta} 与全部 {@code sealedSegments}，统一按 {@code score desc, id asc} 归并。 */
    public List<ExactFlatIndex.Candidate> search(MemoryQuery query, long nowMillis, int candidateLimit) {
        if (sealedSegments.isEmpty()) {
            return hotDelta.search(query, nowMillis, candidateLimit);
        }
        PriorityQueue<ExactFlatIndex.Candidate> heap =
                new PriorityQueue<>(candidateLimit + 1, ExactFlatIndex.MIN_HEAP_COMPARATOR);
        if (hotDelta.liveCount() > 0) {
            offerAll(heap, hotDelta.search(query, nowMillis, candidateLimit), candidateLimit);
        }
        for (MemoryIndexSegment seg : sealedSegments) {
            if (seg.liveCount() > 0) {
                offerAll(heap, seg.search(query, nowMillis, candidateLimit), candidateLimit);
            }
        }
        if (heap.isEmpty()) {
            return List.of();
        }
        List<ExactFlatIndex.Candidate> ordered = new ArrayList<>(heap);
        ordered.sort(ExactFlatIndex.DESC_COMPARATOR);
        return ordered;
    }

    private static void offerAll(
            PriorityQueue<ExactFlatIndex.Candidate> heap,
            List<ExactFlatIndex.Candidate> items,
            int limit) {
        for (ExactFlatIndex.Candidate c : items) {
            if (heap.size() < limit) {
                heap.offer(c);
            } else if (ExactFlatIndex.MIN_HEAP_COMPARATOR.compare(c, heap.peek()) > 0) {
                heap.poll();
                heap.offer(c);
            }
        }
    }
}
