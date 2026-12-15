package io.tieringkv.lifecycle;

import io.tieringkv.observability.VectorMetricsRegistry;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 物理快照协调器（N1-B + Wave 4 K3-1 ADR-0376）：
 * 通过实例内互斥协调 {@link ConsistentSnapshotManager} 执行微秒级一致切面与异步原子快照落盘，
 * 为 BGSAVE / LASTSAVE 与 INFO # Persistence 提供单一权威状态源。
 */
public final class PhysicalSnapshotCoordinator implements AutoCloseable {

    @FunctionalInterface
    public interface SnapshotAction {
        void execute() throws IOException;
    }

    public record StatusSnapshot(
            boolean inProgress,
            long lastSaveEpochSeconds,
            String lastStatus,
            String lastError,
            long lastDurationMillis,
            long totalSuccess,
            String lastSnapshotId,
            long lastBarrierMicros,
            long lastClearEpoch) {

        public StatusSnapshot(
                boolean inProgress,
                long lastSaveEpochSeconds,
                String lastStatus,
                String lastError,
                long lastDurationMillis,
                long totalSuccess) {
            this(inProgress, lastSaveEpochSeconds, lastStatus, lastError, lastDurationMillis, totalSuccess,
                    null, 0L, 0L);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(PhysicalSnapshotCoordinator.class);

    private final SnapshotAction action;
    private final ConsistentSnapshotManager snapshotManager;
    private final SnapshotArchiver snapshotArchiver;
    private final AtomicReference<ConsistentSnapshotManager.SnapshotResult> latestResult = new AtomicReference<>();
    private final ExecutorService executor;
    private final AtomicBoolean inProgress = new AtomicBoolean(false);
    private final AtomicLong totalSuccess = new AtomicLong(0);
    private volatile StatusSnapshot state = new StatusSnapshot(false, 0L, "ok", null, 0L, 0L);
    private volatile boolean closed = false;

    public PhysicalSnapshotCoordinator(WALManager wal, MemTable memTable, ColdStorageEngine cold) {
        this(wal, memTable, cold, null, null, null);
    }

    public PhysicalSnapshotCoordinator(
            WALManager wal,
            MemTable memTable,
            ColdStorageEngine cold,
            VectorIndexStore vectorStore,
            Path vectorCheckpointFile,
            VectorMetricsRegistry vectorMetrics) {
        this(resolveDefaultSnapshotDir(wal, vectorCheckpointFile),
                ConsistentSnapshotManager.DEFAULT_MAX_RETAINED_SNAPSHOTS,
                wal,
                memTable,
                cold,
                vectorStore == null ? null : VectorCollectionRegistry.ofDefault(vectorStore),
                vectorCheckpointFile,
                vectorMetrics);
    }

    /** K3-1 完整构造（ADR-0376）：显式注入快照目录、保留上限与共享多集合向量注册表。 */
    public PhysicalSnapshotCoordinator(
            Path snapshotDir,
            int maxRetainedSnapshots,
            WALManager wal,
            MemTable memTable,
            ColdStorageEngine cold,
            VectorCollectionRegistry vectorRegistry,
            Path compatVectorCheckpointFile,
            VectorMetricsRegistry vectorMetrics) {
        this(snapshotDir, maxRetainedSnapshots, wal, memTable, cold, vectorRegistry,
                compatVectorCheckpointFile, vectorMetrics, null);
    }

    /** K3-3 完整构造（ADR-0378）：附带可选基线快照归档器（本地提交成功后异步/容错上传至 ArchiveStore）。 */
    public PhysicalSnapshotCoordinator(
            Path snapshotDir,
            int maxRetainedSnapshots,
            WALManager wal,
            MemTable memTable,
            ColdStorageEngine cold,
            VectorCollectionRegistry vectorRegistry,
            Path compatVectorCheckpointFile,
            VectorMetricsRegistry vectorMetrics,
            SnapshotArchiver snapshotArchiver) {
        ConsistentSnapshotManager manager = createManagerIfConfigured(
                snapshotDir, maxRetainedSnapshots, wal, memTable, cold, vectorRegistry, compatVectorCheckpointFile);
        this.snapshotManager = manager;
        this.snapshotArchiver = snapshotArchiver;
        this.action = buildDefaultAction(
                manager, wal, memTable, cold, vectorRegistry, compatVectorCheckpointFile,
                vectorMetrics, snapshotArchiver, latestResult);
        this.executor = createExecutor();
    }

    public PhysicalSnapshotCoordinator(SnapshotAction action) {
        this.action = Objects.requireNonNull(action, "action");
        this.snapshotManager = null;
        this.snapshotArchiver = null;
        this.executor = createExecutor();
    }

    private static ExecutorService createExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tiering-bgsave");
            t.setDaemon(true);
            return t;
        });
    }

    private static Path resolveDefaultSnapshotDir(WALManager wal, Path vectorCheckpointFile) {
        if (wal != null && wal.directory() != null) {
            Path abs = wal.directory().toAbsolutePath().normalize();
            Path parent = abs.getParent();
            return parent != null ? parent.resolve("snapshots") : abs.resolve("snapshots");
        }
        if (vectorCheckpointFile != null) {
            Path abs = vectorCheckpointFile.toAbsolutePath().normalize();
            Path parent = abs.getParent();
            if (parent != null && parent.getParent() != null) {
                return parent.getParent().resolve("snapshots");
            }
        }
        return null;
    }

    private static ConsistentSnapshotManager createManagerIfConfigured(
            Path snapshotDir,
            int maxRetainedSnapshots,
            WALManager wal,
            MemTable memTable,
            ColdStorageEngine cold,
            VectorCollectionRegistry vectorRegistry,
            Path compatVectorCheckpointFile) {
        if (snapshotDir == null) {
            return null;
        }
        try {
            return new ConsistentSnapshotManager(
                    snapshotDir,
                    wal,
                    memTable,
                    cold,
                    vectorRegistry,
                    compatVectorCheckpointFile,
                    maxRetainedSnapshots,
                    true);
        } catch (IOException ex) {
            throw new UncheckedIOException("failed to initialize ConsistentSnapshotManager at " + snapshotDir, ex);
        }
    }

    private static SnapshotAction buildDefaultAction(
            ConsistentSnapshotManager manager,
            WALManager wal,
            MemTable memTable,
            ColdStorageEngine cold,
            VectorCollectionRegistry vectorRegistry,
            Path vectorCheckpointFile,
            VectorMetricsRegistry vectorMetrics,
            SnapshotArchiver snapshotArchiver,
            AtomicReference<ConsistentSnapshotManager.SnapshotResult> latestResult) {
        return () -> {
            if (manager != null) {
                ConsistentSnapshotManager.SnapshotResult result = manager.createSnapshot();
                latestResult.set(result);
                // 失败隔离（ADR-0378）：本地 snapshots/snap-* 与 LATEST 已原子提交后才归档至 ArchiveStore；
                // 远端抖动绝不回滚或影响本地有效快照，仅记录失败指标并允许补传重试
                if (snapshotArchiver != null) {
                    try {
                        snapshotArchiver.archiveSnapshot(result.snapshotDir());
                    } catch (Exception archiveEx) {
                        log.warn("Snapshot {} committed locally but failed remote archive upload "
                                + "(local snapshot preserved): {}", result.snapshotId(), archiveEx.getMessage());
                    }
                }
                // 单机重启兼容收尾（屏障外）：将冷层 pending 刷入活跃冷目录，不干扰已提交不可变快照；
                // 冷层落盘完成后按已提交快照切面安全裁剪旧封闭 WAL 段（仍受归档水位与并发快照 Pin 保护，v7.2.1）
                if (cold != null) {
                    cold.flushPending();
                }
                if (wal != null && result.manifest() != null && !result.manifest().walPositions().isEmpty()) {
                    List<SnapshotManifest.WalShardPosition> manifestPos = result.manifest().walPositions();
                    List<WALManager.WALPosition> walPositions = new ArrayList<>(manifestPos.size());
                    for (SnapshotManifest.WalShardPosition wp : manifestPos) {
                        walPositions.add(new WALManager.WALPosition(wp.sequence(), wp.offset()));
                    }
                    wal.pruneSegmentsAfterCommittedCheckpoint(
                            result.manifest().clearEpoch(), walPositions);
                }
                if (vectorMetrics != null && vectorRegistry != null
                        && (vectorRegistry.totalVectors() > 0
                        || (vectorCheckpointFile != null && Files.exists(vectorCheckpointFile)))) {
                    vectorMetrics.recordVectorCheckpoint(vectorRegistry.totalVectors());
                }
                return;
            }
            if (wal != null && memTable != null) {
                wal.flushAndForce();
                if (cold != null) {
                    wal.checkpoint(memTable, cold::flushPending);
                } else {
                    wal.checkpoint(memTable);
                }
            } else if (cold != null) {
                cold.flushPending();
            }
            if (vectorRegistry != null && vectorCheckpointFile != null) {
                VectorIndexStore defaultStore = vectorRegistry.collectionIfPresent(
                        VectorCollectionRegistry.DEFAULT_COLLECTION);
                if (defaultStore != null && (defaultStore.size() > 0 || Files.exists(vectorCheckpointFile))) {
                    Path parent = vectorCheckpointFile.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    defaultStore.checkpoint(vectorCheckpointFile);
                    if (vectorMetrics != null) {
                        vectorMetrics.recordVectorCheckpoint(defaultStore.size());
                    }
                }
            }
        };
    }

    /** 底层一致快照管理器（通过自定义 SnapshotAction 构造时为 null）。 */
    public ConsistentSnapshotManager snapshotManager() {
        return snapshotManager;
    }

    /** 可选基线快照异地归档器（关闭快照归档时为 null）。 */
    public SnapshotArchiver snapshotArchiver() {
        return snapshotArchiver;
    }

    /**
     * 异步触发物理快照；若已有任务正在执行或已关闭返回 {@code false}。
     */
    public boolean triggerAsync() {
        if (closed || !inProgress.compareAndSet(false, true)) {
            return false;
        }
        try {
            executor.submit(this::runTask);
            return true;
        } catch (RuntimeException ex) {
            inProgress.set(false);
            throw ex;
        }
    }

    /** 同步执行一次物理快照（单测或工具路径可用），受同一互斥锁保护。 */
    public boolean runSync() throws IOException {
        if (closed || !inProgress.compareAndSet(false, true)) {
            return false;
        }
        long startNanos = System.nanoTime();
        try {
            action.execute();
            recordSuccess(startNanos);
            return true;
        } catch (IOException | RuntimeException ex) {
            recordFailure(startNanos, ex);
            throw ex;
        } finally {
            inProgress.set(false);
        }
    }

    private void runTask() {
        long startNanos = System.nanoTime();
        try {
            action.execute();
            recordSuccess(startNanos);
        } catch (Exception ex) {
            recordFailure(startNanos, ex);
        } finally {
            inProgress.set(false);
        }
    }

    private void recordSuccess(long startNanos) {
        long durationMillis = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        long nowSeconds = System.currentTimeMillis() / 1000L;
        long count = totalSuccess.incrementAndGet();
        ConsistentSnapshotManager.SnapshotResult result = latestResult.get();
        String snapId = result != null ? result.snapshotId() : null;
        long barrierUs = result != null ? result.manifest().barrierDurationMicros() : 0L;
        long clearEpoch = result != null ? result.manifest().clearEpoch() : 0L;
        state = new StatusSnapshot(false, nowSeconds, "ok", null, durationMillis, count,
                snapId, barrierUs, clearEpoch);
    }

    private void recordFailure(long startNanos, Throwable ex) {
        long durationMillis = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        StatusSnapshot prev = state;
        String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        state = new StatusSnapshot(false, prev.lastSaveEpochSeconds(), "err", msg,
                durationMillis, prev.totalSuccess(),
                prev.lastSnapshotId(), prev.lastBarrierMicros(), prev.lastClearEpoch());
    }

    public StatusSnapshot status() {
        StatusSnapshot current = state;
        boolean running = inProgress.get();
        return running == current.inProgress()
                ? current
                : new StatusSnapshot(running, current.lastSaveEpochSeconds(), current.lastStatus(),
                        current.lastError(), current.lastDurationMillis(), current.totalSuccess(),
                        current.lastSnapshotId(), current.lastBarrierMicros(), current.lastClearEpoch());
    }

    @Override
    public void close() {
        closed = true;
        executor.shutdownNow();
    }
}
