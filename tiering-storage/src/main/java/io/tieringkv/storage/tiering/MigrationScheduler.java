package io.tieringkv.storage.tiering;

import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.wal.WALManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.function.Consumer;

/**
 * 异步迁移调度器（ADR-0020/0022 / v6.5.1 P0-01）：入队（inFlight 去重）→ worker 执行
 * （冷层 SSTable+Manifest 持久化 fsync → 版本守卫纯物理删热键，严禁写 WAL DELETE）→ SUCCESS；失败重试上限后 FAILED。
 */
public final class MigrationScheduler implements AutoCloseable {

    private final TierWorkerPool pool;
    private final MigrationLog log;
    private final ColdStorageEngine cold;
    private final WALManager wal;
    private final MemTable memTable;
    private final StorageMetrics metrics;
    private final int maxRetries;
    private final long retryBackoffMillis;
    private final int maxPending;
    private final int minWorkers;
    private final int maxWorkers;
    private final Set<ByteBuffer> inFlight = ConcurrentHashMap.newKeySet();
    private final Object stateMonitor = new Object();
    private final Runnable onStateChanged;
    private volatile Consumer<MigrationTask> completionListener;

    public MigrationScheduler(
            TierWorkerPool pool,
            MigrationLog log,
            ColdStorageEngine cold,
            WALManager wal,
            MemTable memTable,
            StorageMetrics metrics,
            int maxRetries,
            long retryBackoffMillis) {
        this(pool, log, cold, wal, memTable, metrics, maxRetries,
                retryBackoffMillis, 0, -1, -1, null);
    }

    /** 增强构造（ADR-0325）：maxPending<=0 表示无限制；maxWorkers<=0
     *  表示不启用动态 worker。 */
    public MigrationScheduler(
            TierWorkerPool pool,
            MigrationLog log,
            ColdStorageEngine cold,
            WALManager wal,
            MemTable memTable,
            StorageMetrics metrics,
            int maxRetries,
            long retryBackoffMillis,
            int maxPending,
            int minWorkers,
            int maxWorkers) {
        this(pool, log, cold, wal, memTable, metrics, maxRetries,
                retryBackoffMillis, maxPending, minWorkers, maxWorkers, null);
    }

    public MigrationScheduler(
            TierWorkerPool pool,
            MigrationLog log,
            ColdStorageEngine cold,
            WALManager wal,
            MemTable memTable,
            StorageMetrics metrics,
            int maxRetries,
            long retryBackoffMillis,
            int maxPending,
            int minWorkers,
            int maxWorkers,
            Runnable onStateChanged) {
        this.pool = pool;
        this.log = log;
        this.cold = cold;
        this.wal = wal;
        this.memTable = memTable;
        this.metrics = metrics;
        this.maxRetries = maxRetries;
        this.retryBackoffMillis = retryBackoffMillis;
        this.maxPending = maxPending;
        this.minWorkers = minWorkers;
        this.maxWorkers = maxWorkers;
        this.onStateChanged = onStateChanged;
    }

    /** 入队迁移任务；同键已排队返回 false；日志失败抛 IllegalStateException。 */
    public boolean submit(MigrationTask task) {
        if (maxPending > 0 && inFlight.size() >= maxPending) {
            return false; // 准入拒绝：调用方背压/重试
        }
        if (!inFlight.add(ByteBuffer.wrap(task.key()))) {
            return false;
        }
        metrics.migrationSubmitted();
        try {
            log.append(task.withStatus(MigrationTask.Status.PENDING));
        } catch (IOException e) {
            inFlight.remove(ByteBuffer.wrap(task.key()));
            metrics.migrationCompleted(false, 0);
            throw new IllegalStateException("migration log append failed", e);
        }
        adjustWorkers();
        pool.execute(() -> run(task));
        return true;
    }

    /** 批量迁移（ADR-0325）：冷层一次 writeTable，逐条 WAL/内存删除。 */
    public int submitBatch(List<MigrationTask> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return 0;
        }
        List<MigrationTask> accepted = new ArrayList<>();
        for (MigrationTask task : tasks) {
            if (maxPending > 0
                    && inFlight.size() + accepted.size() >= maxPending) {
                break;
            }
            if (inFlight.add(ByteBuffer.wrap(task.key()))) {
                accepted.add(task);
            }
        }
        if (accepted.isEmpty()) {
            return 0;
        }
        int loggedCount = 0;
        for (MigrationTask task : accepted) {
            metrics.migrationSubmitted();
            try {
                log.append(task.withStatus(MigrationTask.Status.PENDING));
                loggedCount++;
            } catch (IOException e) {
                for (int i = 0; i < accepted.size(); i++) {
                    inFlight.remove(ByteBuffer.wrap(accepted.get(i).key()));
                    if (i <= loggedCount) {
                        metrics.migrationCompleted(false, 0);
                    }
                }
                throw new IllegalStateException(
                        "migration log append failed", e);
            }
        }
        adjustWorkers();
        pool.execute(() -> runBatch(accepted));
        return accepted.size();
    }

    public boolean contains(byte[] key) {
        return inFlight.contains(ByteBuffer.wrap(key));
    }

    public long pendingCount() {
        return metrics.snapshot().migrationPending();
    }

    public void setCompletionListener(Consumer<MigrationTask> listener) {
        this.completionListener = listener;
    }

    /** 清空残留未完成迁移日志（Wave 3C K1：启动阶段由 CLEAR_ALL 屏障触发清空时防止旧任务误匹配）。 */
    public void clearLog() throws IOException {
        log.compact(List.of());
    }

    /** 启动恢复：重放未完成任务（幂等）；返回已恢复（重新入队）的任务。 */
    public List<MigrationTask> recoverAndResume() throws IOException {
        List<MigrationTask> unfinished = log.recover();
        List<MigrationTask> resumed = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (MigrationTask task : unfinished) {
            KeyValueEntry current = memTable.getEntry(task.key());
            if (current == null || current.version() != task.version() || !current.isLive(now)) {
                continue; // 已迁移/已删除：跳过
            }
            MigrationTask hydrated = MigrationTask.pending(current, task.source(), task.target());
            if (submit(hydrated)) {
                resumed.add(hydrated);
            }
        }
        log.compact(resumed);
        return resumed;
    }

    private void run(MigrationTask initial) {
        long startNanos = System.nanoTime();
        boolean success = false;
        MigrationTask finalTask = initial;
        try {
            MigrationTask current = initial;
            int attempts = 0;
            while (true) {
                try {
                    log.append(current.withStatus(MigrationTask.Status.RUNNING));
                    boolean migrated = executeVersionGuarded(current);
                    if (migrated) {
                        finalTask = current.withStatus(MigrationTask.Status.SUCCESS);
                        log.append(finalTask);
                        success = true;
                    } else {
                        // 键在迁移排队期间已被并发覆盖或删除：不覆盖冷层，也不写错序 WAL DELETE
                        finalTask = current.withStatus(MigrationTask.Status.SUCCESS);
                        log.append(finalTask);
                    }
                    break;
                } catch (Exception e) {
                    attempts++;
                    if (attempts > maxRetries) {
                        finalTask = current.withStatus(MigrationTask.Status.FAILED);
                        try {
                            log.append(finalTask);
                        } catch (IOException ignored) {
                            // 日志失败：内存保留，数据安全
                        }
                        break;
                    }
                    current = current.withRetryCount(attempts).withStatus(MigrationTask.Status.RETRY);
                    try {
                        log.append(current);
                    } catch (IOException ignored) {
                    }
                    if (retryBackoffMillis > 0) {
                        try {
                            Thread.sleep(retryBackoffMillis);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        } finally {
            inFlight.remove(ByteBuffer.wrap(initial.key()));
            metrics.migrationCompleted(success, System.nanoTime() - startNanos);
            synchronized (stateMonitor) {
                stateMonitor.notifyAll();
            }
            notifyStateChanged();
            Consumer<MigrationTask> listener = completionListener;
            if (listener != null) {
                listener.accept(finalTask);
            }
        }
    }

    private boolean executeVersionGuarded(MigrationTask task) {
        if (wal == null) {
            java.util.concurrent.atomic.AtomicBoolean result = new java.util.concurrent.atomic.AtomicBoolean();
            cold.withDemotionLock(() -> {
                KeyValueEntry latest = memTable.getEntry(task.key());
                if (latest == null || latest.version() != task.version()
                        || !latest.isLive(System.currentTimeMillis())) {
                    return;
                }
                writeSingleEntryDurable(latest);
                memTable.removePhysicalIfVersion(task.key(), task.version());
                result.set(true);
            });
            return result.get();
        }
        java.util.concurrent.atomic.AtomicBoolean result = new java.util.concurrent.atomic.AtomicBoolean();
        wal.withBackgroundTierReadLock(() -> cold.withDemotionLock(() -> {
            boolean migrated = wal.withKeyLock(task.key(), () -> {
                long now = System.currentTimeMillis();
                KeyValueEntry latest = memTable.getEntry(task.key());
                if (latest == null || latest.version() != task.version() || !latest.isLive(now)) {
                    return false;
                }
                // v6.5.1 P0-01：先将条目 fsync 落盘至冷层 SSTable + Manifest，再纯物理淘汰热键，严禁写用户级 WALEntry.DELETE
                writeSingleEntryDurable(latest);
                memTable.removePhysicalIfVersion(task.key(), task.version());
                return true;
            });
            result.set(migrated);
        }));
        return result.get();
    }

    private void writeSingleEntryDurable(KeyValueEntry latest) {
        try {
            cold.writeTable(List.of(latest));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("cold migration durable write failed", e);
        }
    }

    private void runBatch(List<MigrationTask> tasks) {
        if (wal != null) {
            wal.withBackgroundTierReadLock(() -> cold.withDemotionLock(() -> runBatchInternal(tasks)));
        } else {
            cold.withDemotionLock(() -> runBatchInternal(tasks));
        }
    }

    private void runBatchInternal(List<MigrationTask> tasks) {
        long startNanos = System.nanoTime();
        List<MigrationTask> activeTasks = new ArrayList<>(tasks.size());
        int processed = 0;
        try {
            long now = System.currentTimeMillis();
            List<KeyValueEntry> entries = new ArrayList<>(tasks.size());
            for (MigrationTask task : tasks) {
                KeyValueEntry latest = memTable.getEntry(task.key());
                if (latest != null && latest.version() == task.version() && latest.isLive(now)) {
                    activeTasks.add(task);
                    entries.add(latest);
                } else {
                    inFlight.remove(ByteBuffer.wrap(task.key()));
                    metrics.migrationCompleted(false, 0);
                }
            }
            if (!entries.isEmpty()) {
                // SSTable 要求 key 按无符号字典序升序后一次写表（v6.5.1 P0-04）
                entries.sort(Comparator.comparing(KeyValueEntry::key, io.tieringkv.storage.cold.Keys::compare));
                cold.writeTable(entries);
                long elapsed = (System.nanoTime() - startNanos)
                        / Math.max(1, activeTasks.size());
                for (int i = 0; i < activeTasks.size(); i++) {
                    MigrationTask task = activeTasks.get(i);
                    if (wal != null) {
                        wal.withKeyLock(task.key(), () -> {
                            long ts = System.currentTimeMillis();
                            KeyValueEntry latest = memTable.getEntry(task.key());
                            if (latest != null && latest.version() == task.version()
                                    && latest.isLive(ts)) {
                                // v6.5.1 P0-01：冷表与 Manifest 均已 fsync，仅物理移除热键，绝不写 WALEntry.DELETE
                                memTable.removePhysicalIfVersion(task.key(), task.version());
                            } else if (latest == null || latest.deleted() || !latest.isLive(ts)
                                    || latest.expireTimestamp() >= 0L) {
                                // v6.5.1 P1-03：批量写冷期间并发 DEL / SETEX / 过期，写冷墓碑防止刚落盘旧值复活
                                cold.delete(task.key());
                            }
                        });
                    } else {
                        long ts = System.currentTimeMillis();
                        if (!memTable.removePhysicalIfVersion(task.key(), task.version())) {
                            KeyValueEntry latest = memTable.getEntry(task.key());
                            if (latest == null || latest.deleted() || !latest.isLive(ts)
                                    || latest.expireTimestamp() >= 0L) {
                                cold.delete(task.key());
                            }
                        }
                    }
                    log.append(task.withStatus(MigrationTask.Status.SUCCESS));
                    inFlight.remove(ByteBuffer.wrap(task.key()));
                    metrics.migrationCompleted(true, elapsed);
                    Consumer<MigrationTask> listener = completionListener;
                    if (listener != null) {
                        listener.accept(task.withStatus(MigrationTask.Status.SUCCESS));
                    }
                    processed = i + 1;
                }
            }
        } catch (Exception e) {
            // 批量冷层写失败：仅对未完成任务回退到单任务重试路径（幂等可恢复）
            for (int i = processed; i < activeTasks.size(); i++) {
                MigrationTask task = activeTasks.get(i);
                pool.execute(() -> run(task));
            }
        } finally {
            notifyStateChanged();
            adjustWorkers();
        }
    }

    private void notifyStateChanged() {
        if (onStateChanged != null) {
            onStateChanged.run();
        }
    }

    /** 动态 worker 水位调整（滞回）：pending 高扩、低缩。 */
    private void adjustWorkers() {
        if (maxWorkers <= 0 || minWorkers <= 0) {
            return;
        }
        int pending = inFlight.size();
        int current = pool.workers();
        int target = pending > maxWorkers * 2
                ? maxWorkers
                : pending <= minWorkers ? minWorkers : current;
        if (target != current) {
            pool.adjust(target);
        }
    }

    public Object stateMonitor() {
        return stateMonitor;
    }

    @Override
    public void close() throws IOException {
        log.close();
    }
}
