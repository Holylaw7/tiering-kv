package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.config.TokenRegistry;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * K3 全局与按租户唯一叶子内存预算账本（S2 + D3-A + 护栏 1）：
 * <ul>
 *   <li>严格位于锁序 {@code ScopeLocks -> NamespaceIndexCatalog.lock -> IndexBudgetManager.lock} 的叶子位置，
 *       内部绝不回调外部方法或获取任何上层锁；</li>
 *   <li>按 7 类字节（{@link BudgetCategory}）精确记账，恒守
 *       {@code sum(categories) == sum(tenants) == totalAccountedBytes <= globalBudgetBytes}；</li>
 *   <li>支持分配前预留（{@link Reservation}）与异常/关闭自动回滚，杜绝 256 MiB 瞬态垃圾堆峰；</li>
 *   <li>支持按租户硬配额（{@code enforceTenantQuota=true} 时租户 A 绝不逐出租户 B 常驻索引）；</li>
 *   <li>护栏 1：{@code EVICTING_PINNED} 状态的段在最后一个 {@code IndexLease.close()} 使 {@code pin -> 0} 前，
 *       其字节继续计入账本，绝不提前释放或重复扣减。</li>
 * </ul>
 */
public final class IndexBudgetManager {

    public enum BudgetCategory {
        HOT("hot"),
        DELTA("delta"),
        SEGMENT("segment"),
        MANIFEST("manifest"),
        TOMBSTONE("tombstone"),
        BUILD("build"),
        LOADING("loading");

        private final String apiName;

        BudgetCategory(String apiName) {
            this.apiName = apiName;
        }

        public String apiName() {
            return apiName;
        }
    }

    /** 按类归集的非负字节拆分视图（零 Map 分配，供提交/释放与 pin 延迟释放快照复用）。 */
    public record BytesBreakdown(
            long hotBytes,
            long deltaBytes,
            long segmentBytes,
            long manifestBytes,
            long tombstoneBytes) {

        public static final BytesBreakdown ZERO = new BytesBreakdown(0L, 0L, 0L, 0L, 0L);

        public BytesBreakdown {
            hotBytes = Math.max(0L, hotBytes);
            deltaBytes = Math.max(0L, deltaBytes);
            segmentBytes = Math.max(0L, segmentBytes);
            manifestBytes = Math.max(0L, manifestBytes);
            tombstoneBytes = Math.max(0L, tombstoneBytes);
        }

        public long totalBytes() {
            return hotBytes + deltaBytes + segmentBytes + manifestBytes + tombstoneBytes;
        }
    }

    /** 预算状态不可变快照（供 `/v1/memory/stats` 与 Prometheus 导出）。 */
    public record Snapshot(
            long globalBudgetBytes,
            long globalAccountedBytes,
            long peakAccountedBytes,
            long tenantQuotaBytes,
            long tenantAccountedBytes,
            boolean enforceTenantQuota,
            Map<BudgetCategory, Long> byCategory,
            long evictionsTotal,
            long budgetRejectionsTotal,
            long pinnedDeferralsTotal,
            int activeReservations) {
    }

    /** 分配前预留句柄：支持原子提交为真实常驻分类，或在 {@code try-with-resources} 退出时幂等回滚。 */
    public final class Reservation implements AutoCloseable {
        private final String tenantId;
        private final BudgetCategory category;
        private final long reservedBytes;
        private final AtomicBoolean active = new AtomicBoolean(true);

        private Reservation(String tenantId, BudgetCategory category, long reservedBytes) {
            this.tenantId = tenantId;
            this.category = category;
            this.reservedBytes = reservedBytes;
        }

        public String tenantId() {
            return tenantId;
        }

        public BudgetCategory category() {
            return category;
        }

        public long reservedBytes() {
            return reservedBytes;
        }

        public boolean isActive() {
            return active.get();
        }

        public void rollback() {
            if (active.compareAndSet(true, false)) {
                releaseInternal(tenantId, category, reservedBytes);
                activeReservations.decrementAndGet();
            }
        }

        @Override
        public void close() {
            rollback();
        }
    }

    private final Object lock = new Object();
    private final long globalBudgetBytes;
    private final boolean enforceTenantQuota;
    private final TokenRegistry tokenRegistry;
    private final long[] categoryTotals = new long[BudgetCategory.values().length];
    private final Map<String, long[]> tenantCategoryTotals = new HashMap<>();
    private final Map<String, Long> tenantTotals = new HashMap<>();
    private final AtomicInteger activeReservations = new AtomicInteger();

    private long totalAccountedBytes;
    private long peakAccountedBytes;
    private long evictionsTotal;
    private long budgetRejectionsTotal;
    private long pinnedDeferralsTotal;

    public IndexBudgetManager(
            long globalBudgetBytes,
            boolean enforceTenantQuota,
            TokenRegistry tokenRegistry) {
        if (globalBudgetBytes <= 0L) {
            throw new IllegalArgumentException("globalBudgetBytes must be positive");
        }
        this.globalBudgetBytes = globalBudgetBytes;
        this.enforceTenantQuota = enforceTenantQuota;
        this.tokenRegistry = Objects.requireNonNull(tokenRegistry, "tokenRegistry required");
    }

    public long globalBudgetBytes() {
        return globalBudgetBytes;
    }

    public boolean enforceTenantQuota() {
        return enforceTenantQuota;
    }

    public long tenantQuotaBytes(String tenantId) {
        if (!enforceTenantQuota) {
            return globalBudgetBytes;
        }
        return tokenRegistry.budgetShareForTenant(tenantId, globalBudgetBytes);
    }

    /** 尝试分配前预留（不超全局且启用租户硬配额时不超租户配额）；空间不足返回 {@code null}。 */
    public Reservation tryReserve(String tenantId, BudgetCategory category, long bytes) {
        Objects.requireNonNull(tenantId, "tenantId required");
        Objects.requireNonNull(category, "category required");
        long needed = Math.max(0L, bytes);
        synchronized (lock) {
            if (!fitsLocked(tenantId, needed)) {
                return null;
            }
            addLocked(tenantId, category, needed);
            activeReservations.incrementAndGet();
            return new Reservation(tenantId, category, needed);
        }
    }

    /**
     * 将活跃预留原子转换为最终常驻分类字节；若实际字节超出剩余配额则保持预留活跃并返回 {@code false}
     * （调用方可在逐出未 pin 受害者后重试，或在 {@code finally} 中回滚）。
     */
    public boolean tryCommitReservation(Reservation reservation, BytesBreakdown actual) {
        Objects.requireNonNull(reservation, "reservation required");
        Objects.requireNonNull(actual, "actual required");
        synchronized (lock) {
            if (!reservation.active.get()) {
                return false;
            }
            long actualTotal = actual.totalBytes();
            long delta = actualTotal - reservation.reservedBytes;
            if (delta > 0L && !fitsLocked(reservation.tenantId, delta)) {
                return false;
            }
            if (!reservation.active.compareAndSet(true, false)) {
                return false;
            }
            activeReservations.decrementAndGet();
            subtractLocked(reservation.tenantId, reservation.category, reservation.reservedBytes);
            addBreakdownLocked(reservation.tenantId, actual);
            return true;
        }
    }

    /** 在预算范围内增量调整单分类字节（如增量 put 写入 hotDelta 或新增 tombstone）；负增量恒成功。 */
    public boolean tryAdjustDelta(String tenantId, BudgetCategory category, long deltaBytes) {
        Objects.requireNonNull(tenantId, "tenantId required");
        Objects.requireNonNull(category, "category required");
        if (deltaBytes == 0L) {
            return true;
        }
        synchronized (lock) {
            if (deltaBytes < 0L) {
                subtractLocked(tenantId, category, -deltaBytes);
                return true;
            }
            if (!fitsLocked(tenantId, deltaBytes)) {
                return false;
            }
            addLocked(tenantId, category, deltaBytes);
            return true;
        }
    }

    /**
     * 原子替换某 namespace 句柄已记账的字节拆分（用于增量更新/墓碑变动）；
     * 若净增超出全局或租户配额则返回 {@code false} 且不修改账本。
     */
    public boolean tryReplaceBreakdown(String tenantId, BytesBreakdown oldBreakdown, BytesBreakdown newBreakdown) {
        Objects.requireNonNull(tenantId, "tenantId required");
        Objects.requireNonNull(oldBreakdown, "oldBreakdown required");
        Objects.requireNonNull(newBreakdown, "newBreakdown required");
        synchronized (lock) {
            long delta = newBreakdown.totalBytes() - oldBreakdown.totalBytes();
            if (delta > 0L && !fitsLocked(tenantId, delta)) {
                return false;
            }
            subtractBreakdownLocked(tenantId, oldBreakdown);
            addBreakdownLocked(tenantId, newBreakdown);
            return true;
        }
    }

    /** 释放已记账的整组常驻拆分字节（用于立即逐出、pin 归零延迟释放或关闭清理）。 */
    public void releaseBreakdown(String tenantId, BytesBreakdown breakdown) {
        if (tenantId == null || breakdown == null || breakdown.totalBytes() == 0L) {
            return;
        }
        synchronized (lock) {
            subtractBreakdownLocked(tenantId, breakdown);
        }
    }

    public void recordEviction() {
        synchronized (lock) {
            evictionsTotal++;
        }
    }

    public void recordBudgetRejection() {
        synchronized (lock) {
            budgetRejectionsTotal++;
        }
    }

    public void recordPinnedDeferral() {
        synchronized (lock) {
            pinnedDeferralsTotal++;
        }
    }

    public long totalAccountedBytes() {
        synchronized (lock) {
            return totalAccountedBytes;
        }
    }

    public long peakAccountedBytes() {
        synchronized (lock) {
            return peakAccountedBytes;
        }
    }

    public long tenantAccountedBytes(String tenantId) {
        synchronized (lock) {
            return tenantTotals.getOrDefault(tenantId, 0L);
        }
    }

    public long categoryBytes(BudgetCategory category) {
        synchronized (lock) {
            return categoryTotals[category.ordinal()];
        }
    }

    public long evictionsTotal() {
        synchronized (lock) {
            return evictionsTotal;
        }
    }

    public long budgetRejectionsTotal() {
        synchronized (lock) {
            return budgetRejectionsTotal;
        }
    }

    public long pinnedDeferralsTotal() {
        synchronized (lock) {
            return pinnedDeferralsTotal;
        }
    }

    public int activeReservations() {
        return activeReservations.get();
    }

    public Snapshot snapshotForTenant(String tenantId) {
        long tenantQuota = tenantId == null ? globalBudgetBytes : tenantQuotaBytes(tenantId);
        synchronized (lock) {
            EnumMap<BudgetCategory, Long> cats = new EnumMap<>(BudgetCategory.class);
            for (BudgetCategory c : BudgetCategory.values()) {
                cats.put(c, categoryTotals[c.ordinal()]);
            }
            long tenantUsed = tenantId == null ? totalAccountedBytes : tenantTotals.getOrDefault(tenantId, 0L);
            return new Snapshot(
                    globalBudgetBytes,
                    totalAccountedBytes,
                    peakAccountedBytes,
                    tenantQuota,
                    tenantUsed,
                    enforceTenantQuota,
                    Map.copyOf(cats),
                    evictionsTotal,
                    budgetRejectionsTotal,
                    pinnedDeferralsTotal,
                    activeReservations.get());
        }
    }

    /** 关闭清理：将所有活跃字节归零（调用方确保在停止全部并发操作后执行）。 */
    public void resetOnClose() {
        synchronized (lock) {
            for (int i = 0; i < categoryTotals.length; i++) {
                categoryTotals[i] = 0L;
            }
            tenantCategoryTotals.clear();
            tenantTotals.clear();
            totalAccountedBytes = 0L;
        }
    }

    private void releaseInternal(String tenantId, BudgetCategory category, long bytes) {
        if (bytes <= 0L) {
            return;
        }
        synchronized (lock) {
            subtractLocked(tenantId, category, bytes);
        }
    }

    private boolean fitsLocked(String tenantId, long additionalBytes) {
        if (additionalBytes <= 0L) {
            return true;
        }
        if (additionalBytes > globalBudgetBytes - totalAccountedBytes) {
            return false;
        }
        if (enforceTenantQuota) {
            long quota = tokenRegistry.budgetShareForTenant(tenantId, globalBudgetBytes);
            long used = tenantTotals.getOrDefault(tenantId, 0L);
            return additionalBytes <= quota - used;
        }
        return true;
    }

    private void addBreakdownLocked(String tenantId, BytesBreakdown b) {
        addLocked(tenantId, BudgetCategory.HOT, b.hotBytes());
        addLocked(tenantId, BudgetCategory.DELTA, b.deltaBytes());
        addLocked(tenantId, BudgetCategory.SEGMENT, b.segmentBytes());
        addLocked(tenantId, BudgetCategory.MANIFEST, b.manifestBytes());
        addLocked(tenantId, BudgetCategory.TOMBSTONE, b.tombstoneBytes());
    }

    private void subtractBreakdownLocked(String tenantId, BytesBreakdown b) {
        subtractLocked(tenantId, BudgetCategory.HOT, b.hotBytes());
        subtractLocked(tenantId, BudgetCategory.DELTA, b.deltaBytes());
        subtractLocked(tenantId, BudgetCategory.SEGMENT, b.segmentBytes());
        subtractLocked(tenantId, BudgetCategory.MANIFEST, b.manifestBytes());
        subtractLocked(tenantId, BudgetCategory.TOMBSTONE, b.tombstoneBytes());
    }

    private void addLocked(String tenantId, BudgetCategory category, long bytes) {
        if (bytes <= 0L) {
            return;
        }
        int idx = category.ordinal();
        categoryTotals[idx] += bytes;
        long[] tCats = tenantCategoryTotals.computeIfAbsent(
                tenantId, k -> new long[BudgetCategory.values().length]);
        tCats[idx] += bytes;
        long newTenantTotal = tenantTotals.getOrDefault(tenantId, 0L) + bytes;
        tenantTotals.put(tenantId, newTenantTotal);
        totalAccountedBytes += bytes;
        if (totalAccountedBytes > peakAccountedBytes) {
            peakAccountedBytes = totalAccountedBytes;
        }
    }

    private void subtractLocked(String tenantId, BudgetCategory category, long bytes) {
        if (bytes <= 0L) {
            return;
        }
        int idx = category.ordinal();
        long[] tCats = tenantCategoryTotals.get(tenantId);
        long actualSub;
        if (tCats != null) {
            actualSub = Math.min(bytes, tCats[idx]);
            tCats[idx] -= actualSub;
        } else {
            actualSub = Math.min(bytes, categoryTotals[idx]);
        }
        categoryTotals[idx] = Math.max(0L, categoryTotals[idx] - actualSub);
        totalAccountedBytes = Math.max(0L, totalAccountedBytes - actualSub);
        long prevTenant = tenantTotals.getOrDefault(tenantId, 0L);
        long nextTenant = Math.max(0L, prevTenant - actualSub);
        if (nextTenant == 0L) {
            tenantTotals.remove(tenantId);
            tenantCategoryTotals.remove(tenantId);
        } else {
            tenantTotals.put(tenantId, nextTenant);
        }
    }
}
