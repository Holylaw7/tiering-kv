package io.tieringkv.storage.tiering;

import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.ColdTombstoneReconciler;
import io.tieringkv.storage.cold.SSTableMeta;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.wal.WALManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 分层调度控制器（ADR-0020）：统一管理水位、异步 Flush、异步迁移、
 * 背压与指标。
 */
public final class TieringController implements AutoCloseable {

    public record Config(
            WatermarkManager.Config watermarks,
            int flushWorkers,
            int migrationWorkers,
            int maxMigrationRetries,
            long retryBackoffMillis,
            long backpressureTimeoutMillis,
            Path migrationDirectory) {

        public static Config defaults(Path migrationDirectory) {
            return new Config(WatermarkManager.Config.defaults(), 1, 2, 3, 0, 1000,
                    migrationDirectory);
        }
    }

    private final Config config;
    private final MemoryManager memory;
    private final MemTable memTable;
    private final WALManager wal;
    private final ColdStorageEngine cold;
    private final TierWorkerPool flushPool;
    private final TierWorkerPool migrationPool;
    private final TierWorkerPool compactionPool;
    private final AtomicBoolean compactionScheduled = new AtomicBoolean();
    private final StorageMetrics metrics = new StorageMetrics();
    private final WatermarkManager watermark;
    private final FlushScheduler flushScheduler;
    private final MigrationScheduler migrationScheduler;
    private final BackPressureController backpressure;
    /** F3：冷层 gauge 由独立线程刷新，写路径不再复制表清单。 */
    private final StorageGaugeRefresher gaugeRefresher;

    public TieringController(
            Config config,
            MemoryManager memory,
            MemTable memTable,
            WALManager wal,
            ColdStorageEngine cold) throws IOException {
        this.config = config;
        this.memory = memory;
        this.memTable = memTable;
        this.wal = wal;
        this.cold = cold;
        TierWorkerPool createdFlushPool = null;
        TierWorkerPool createdMigrationPool = null;
        TierWorkerPool createdCompactionPool = null;
        FlushScheduler createdFlushScheduler = null;
        MigrationScheduler createdMigrationScheduler = null;
        StorageGaugeRefresher createdGaugeRefresher = null;
        try {
            createdFlushPool = new TierWorkerPool(config.flushWorkers(), "tiering-flush");
            createdMigrationPool = new TierWorkerPool(config.migrationWorkers(), "tiering-migration");
            createdCompactionPool = new TierWorkerPool(1, "tiering-compaction");
            this.flushPool = createdFlushPool;
            this.migrationPool = createdMigrationPool;
            this.compactionPool = createdCompactionPool;
            this.watermark = new WatermarkManager(config.watermarks());
            this.backpressure = new BackPressureController(
                    watermark, memory, memTable::size, metrics::pendingMigrationCount);
            createdFlushScheduler = new FlushScheduler(
                    flushPool, memTable, wal, cold, metrics, null,
                    this::notifyStorageStateChanged);
            this.flushScheduler = createdFlushScheduler;
            createdMigrationScheduler = new MigrationScheduler(
                    migrationPool,
                    new MigrationLog(config.migrationDirectory()),
                    cold, wal, memTable, metrics,
                    config.maxMigrationRetries(), config.retryBackoffMillis(),
                    0, -1, -1, this::notifyStorageStateChanged);
            this.migrationScheduler = createdMigrationScheduler;
            cold.setCompactionListener(this::onCompaction);
            cold.setCompactionThrottledListener(metrics::recordCompactionThrottled);
            cold.setCompactionRateChangeListener(metrics::setCompactionRateLimitMbps);
            cold.setAdaptiveBrakeListener(metrics::recordAdaptiveCompactionBrake);
            cold.setCompactionTrigger(this::scheduleAsyncCompaction);
            if (wal != null) {
                // ALWAYS 下每次写前台同步等待 fsync，全权重触发 25ms/50ms 刹车保护慢盘前台；
                // EVERY_SEC/NO 下 fsync 为后台每秒大段异步刷盘（不阻塞前台写），仅在极端盘卡死（>1000ms）时降速，
                // 避免 1C 突发写入期间单次 250~400ms 的 8 MiB WAL 异步刷盘在 64 样本窗中持续锁死 Compaction 在 8 MB/s。
                cold.setWalFsyncP99NanosSupplier(() -> {
                    long p99 = wal.recentFsyncP99Nanos();
                    return wal.fsyncPolicy() == io.tieringkv.storage.wal.WALConfig.FsyncPolicy.ALWAYS
                            ? p99
                            : (p99 / 40L);
                });
            }
            ColdTombstoneReconciler.installColdExpiryReconciler(memTable, wal, cold);
            if (wal != null) {
                wal.setBeforeCheckpointHook(() -> ColdTombstoneReconciler.reconcileTombstonesAndFlush(memTable, cold));
            }
            metrics.setCompactionRateLimitMbps(cold.compactionRateLimitMbps());
            createdGaugeRefresher = new StorageGaugeRefresher(
                    cold, metrics, flushScheduler::inProgress,
                    () -> metrics.setMemoryGauges(memory.usedBytes(), memory.maxBytes(), memTable.size()),
                    500L);
            this.gaugeRefresher = createdGaugeRefresher;
            this.gaugeRefresher.start();
        } catch (IOException | RuntimeException | Error ex) {
            closeQuietly(createdGaugeRefresher, ex);
            closeQuietly(createdFlushScheduler, ex);
            closeQuietly(createdMigrationScheduler, ex);
            closeQuietly(createdCompactionPool, ex);
            closeQuietly(createdFlushPool, ex);
            closeQuietly(createdMigrationPool, ex);
            throw ex;
        }
    }

    private static void closeQuietly(AutoCloseable resource, Throwable primary) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception suppressed) {
            primary.addSuppressed(suppressed);
        }
    }

    /** 后台 Flush / 迁移状态变化：立即刷新内存计数、请求冷层 Gauge 刷新，并在脱离 CRITICAL 时即时唤醒背压写线程（v6.5.1 P0-11）。 */
    private void notifyStorageStateChanged() {
        metrics.setMemoryGauges(memory.usedBytes(), memory.maxBytes(), memTable.size());
        StorageGaugeRefresher refresher = this.gaugeRefresher;
        if (refresher != null) {
            refresher.requestRefresh();
        }
        if (backpressure.currentState() != TierState.CRITICAL) {
            backpressure.notifyStateChanged();
        }
    }

    /** Compaction 事件 → StorageMetrics（TD-096）。 */
    private void onCompaction(long inputBytes, long outputBytes, long latencyNanos) {
        metrics.recordCompaction(inputBytes, outputBytes, latencyNanos);
        // F3：合并事件只请求一次后台刷新，不在事件线程里复制表清单
        gaugeRefresher.requestRefresh();
    }

    /** 单飞合批异步触发后台 Compaction（Wave 11D）：彻底脱离 L1/L3/L4 锁与 flushWorkers=1。 */
    private void scheduleAsyncCompaction() {
        if (!compactionScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            compactionPool.execute(() -> {
                compactionScheduled.set(false);
                cold.compactIfNeeded();
            });
        } catch (RuntimeException | Error ex) {
            compactionScheduled.set(false);
            throw ex;
        }
    }

    /** 启动恢复：同步冷热墓碑对账、重放未完成迁移；水位高时立即调度 Flush。 */
    public void recover() throws IOException {
        ColdTombstoneReconciler.reconcileAfterRecovery(memTable, cold);
        migrationScheduler.recoverAndResume();
        if (watermark.isFlushNeeded(memory.usedBytes(), memory.maxBytes(), memTable.size())) {
            flushScheduler.scheduleFlush();
        }
    }

    /**
     * 刷新内存/冷层 gauge（TD-095）：写路径与 INFO 读取都会调用，
     * 保证控制台看到的 MemTable / SSTable 指标是最新的。
     */
    /** gauge 刷新最小间隔（TD-097）：INFO 密集读时避免重复复制表清单。 */
    private static final long REFRESH_MIN_INTERVAL_NANOS = 200_000_000L;
    private final java.util.concurrent.atomic.AtomicLong lastRefreshNanos =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * 刷新内存/冷层 gauge 与后台任务标记。
     *
     * <p>成本边界（TD-097）：只读 3 个 O(1) 计数器 + 复制一次 SSTable 清单
     * （表数量级个位数，持锁时间微秒级），**不做磁盘目录扫描**。
     */
    public void refreshGauges() {
        // 只做 O(1) 的内存 gauge；冷层统计交给 StorageGaugeRefresher
        metrics.setMemoryGauges(memory.usedBytes(), memory.maxBytes(), memTable.size());
        gaugeRefresher.requestRefresh();
        lastRefreshNanos.set(System.nanoTime());
    }

    /** INFO 路径使用的节流刷新：200ms 内重复调用直接返回。 */
    public void refreshGaugesThrottled() {
        long now = System.nanoTime();
        long last = lastRefreshNanos.get();
        if (last != 0 && now - last < REFRESH_MIN_INTERVAL_NANOS) {
            return;
        }
        refreshGauges();
    }

    /** 写路径完成回调：刷新指标、检查水位触发异步 Flush，并在脱离 CRITICAL 时唤醒背压等待线程。 */
    public void onWriteCompleted() {
        // F3：写路径只更新 3 个原子值，不做表清单复制与求和
        metrics.setMemoryGauges(memory.usedBytes(), memory.maxBytes(), memTable.size());
        if (watermark.isFlushNeeded(memory.usedBytes(), memory.maxBytes(), memTable.size())) {
            flushScheduler.scheduleFlush();
        }
        if (backpressure.currentState() != TierState.CRITICAL) {
            backpressure.notifyStateChanged();
        }
    }

    /** 写路径入口：CRITICAL 时触发异步 Flush 兜底并有界等待，超时返回 false。 */
    public boolean awaitWritable() {
        if (backpressure.currentState() == TierState.CRITICAL) {
            flushScheduler.scheduleFlush();
        }
        return backpressure.awaitWritable(config.backpressureTimeoutMillis());
    }

    public TierState currentState() {
        return backpressure.currentState();
    }

    /** 供 cgroup Autopilot 注入/解除容器级内存临界写背压（位于 L3 keyLock 外侧，零死锁）。 */
    public void setExternalMemoryCritical(boolean critical) {
        backpressure.setExternalCritical(critical);
        if (critical) {
            flushScheduler.scheduleFlush();
        }
    }

    public boolean isExternalMemoryCritical() {
        return backpressure.isExternalCritical();
    }

    public StorageMetrics metrics() {
        return metrics;
    }

    public FlushScheduler flushScheduler() {
        return flushScheduler;
    }

    public MigrationScheduler migrationScheduler() {
        return migrationScheduler;
    }

    public TierWorkerPool flushPool() {
        return flushPool;
    }

    public TierWorkerPool migrationPool() {
        return migrationPool;
    }

    public TierWorkerPool compactionPool() {
        return compactionPool;
    }

    /** 供测试/诊断：后台 gauge 刷新器。 */
    public StorageGaugeRefresher gaugeRefresher() {
        return gaugeRefresher;
    }

    @Override
    public void close() throws IOException {
        // 红线 2：先停 compactionPool 并立即触发 rateLimiter.cancel() 唤醒在途合并，再关闭其余后台组件与 cold
        compactionPool.close();
        cold.cancelCompaction();
        IOException firstIo = null;
        RuntimeException firstRt = null;
        for (AutoCloseable resource : new AutoCloseable[]{
                gaugeRefresher, flushScheduler, migrationScheduler, flushPool, migrationPool}) {
            if (resource == null) {
                continue;
            }
            try {
                resource.close();
            } catch (IOException e) {
                if (firstIo == null) {
                    firstIo = e;
                } else {
                    firstIo.addSuppressed(e);
                }
            } catch (RuntimeException e) {
                if (firstRt == null) {
                    firstRt = e;
                } else {
                    firstRt.addSuppressed(e);
                }
            } catch (Exception e) {
                IOException wrapped = new IOException(e);
                if (firstIo == null) {
                    firstIo = wrapped;
                } else {
                    firstIo.addSuppressed(wrapped);
                }
            }
        }
        if (firstIo != null) {
            if (firstRt != null) {
                firstIo.addSuppressed(firstRt);
            }
            throw firstIo;
        }
        if (firstRt != null) {
            throw firstRt;
        }
    }
}