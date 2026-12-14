package io.tieringkv.mvcc.gc;

import io.tieringkv.mvcc.ByteKey;
import io.tieringkv.mvcc.MvccEntry;
import io.tieringkv.mvcc.MvccGcManager;
import io.tieringkv.mvcc.MvccMetricsRegistry;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.SafePoint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 批量 GC 执行器（ADR-0078）：扫描 → 分组 → 规划（保留最新且
 * commitTS >= safePoint，跳过 LOCK）→ 并行批量删除。
 * 旧版单版本删除路径吞吐仅 19–29MB/s，本实现目标 >100MB/s。
 */
public final class BatchGcExecutor implements AutoCloseable {

    private final MvccStorageEngine engine;
    private final GcConfig config;
    private final MvccMetricsRegistry metrics;
    private final ExecutorService workers;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile SafePoint safePoint = SafePoint.NONE;

    public BatchGcExecutor(MvccStorageEngine engine, GcConfig config) {
        this(engine, config, null);
    }

    public BatchGcExecutor(MvccStorageEngine engine, GcConfig config,
                           MvccMetricsRegistry metrics) {
        this.engine = engine;
        this.config = config;
        this.metrics = metrics;
        this.workers = Executors.newFixedThreadPool(config.workerCount(), r -> {
            Thread thread = new Thread(r, "mvcc-gc-worker");
            thread.setDaemon(true);
            return thread;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "mvcc-gc-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void updateSafePoint(SafePoint point) {
        this.safePoint = point;
    }

    public SafePoint safePoint() {
        return safePoint;
    }

    /** 执行一轮批量 GC；返回 (回收版本数, 回收字节数)。 */
    public MvccGcManager.GcResult gc() {
        // Wave 11B（ADR-0400）：直扫不可变版本链规划（单版本键 O(1) 零分配跳过），
        // 避免 engine.versionGroups() 每键物化升序列表
        final SafePoint currentSafePoint = this.safePoint;
        final long maxMemBytes = config.maxMemoryBytes();
        final long[] stats = new long[3]; // [0]=collected, [1]=bytes, [2]=plannedBytes
        @SuppressWarnings("unchecked")
        final Map<ByteKey, List<MvccEntry>>[] batchHolder = new Map[]{new HashMap<>()};
        engine.collectGarbageCandidates(currentSafePoint, (key, doomed) -> {
            long keyBytes = 0L;
            for (int i = 0; i < doomed.size(); i++) {
                MvccEntry v = doomed.get(i);
                keyBytes += entryBytes(v.keyBytes(), v.valueBytes());
            }
            batchHolder[0].put(key, doomed);
            stats[2] += keyBytes;
            if (stats[2] >= maxMemBytes) {
                MvccGcManager.GcResult result = executeGroups(batchHolder[0]);
                stats[0] += result.collectedVersions();
                stats[1] += result.collectedBytes();
                batchHolder[0] = new HashMap<>();
                stats[2] = 0L;
            }
        });
        if (!batchHolder[0].isEmpty()) {
            MvccGcManager.GcResult result = executeGroups(batchHolder[0]);
            stats[0] += result.collectedVersions();
            stats[1] += result.collectedBytes();
        }
        long collected = stats[0];
        long bytes = stats[1];
        if (metrics != null) {
            metrics.recordGc(collected, bytes);
            metrics.setVersions(engine.versionCount());
            metrics.setSafePoint(currentSafePoint.timestamp());
        }
        return new MvccGcManager.GcResult(collected, bytes);
    }

    public void startScheduled(long intervalMillis) {
        if (running.compareAndSet(false, true)) {
            scheduler.scheduleWithFixedDelay(() -> {
                if (safePoint != SafePoint.NONE) {
                    gc();
                }
            }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        }
    }

    private MvccGcManager.GcResult executeGroups(
            Map<ByteKey, List<MvccEntry>> planned) {
        long collected = executeParallel(planned);
        long bytes = 0;
        for (List<MvccEntry> versions : planned.values()) {
            for (MvccEntry version : versions) {
                bytes += entryBytes(version.keyBytes(), version.valueBytes());
            }
        }
        return new MvccGcManager.GcResult(collected, bytes);
    }

    private long executeParallel(Map<ByteKey, List<MvccEntry>> planned) {
        if (planned.isEmpty()) {
            return 0;
        }
        List<Map.Entry<ByteKey, List<MvccEntry>>> entries =
                new ArrayList<>(planned.entrySet());
        int parallel = Math.min(config.workerCount(), entries.size());
        if (parallel <= 1) {
            return engine.deleteGcVersionGroups(planned);
        }
        int chunk = (entries.size() + parallel - 1) / parallel;
        List<CompletableFuture<Long>> futures = new ArrayList<>(parallel);
        for (int i = 0; i < parallel; i++) {
            int from = i * chunk;
            int to = Math.min(from + chunk, entries.size());
            Map<ByteKey, List<MvccEntry>> partition = new HashMap<>();
            for (int j = from; j < to; j++) {
                partition.put(entries.get(j).getKey(), entries.get(j).getValue());
            }
            futures.add(CompletableFuture.supplyAsync(
                    () -> {
                        long removed = 0;
                        List<Map.Entry<ByteKey, List<MvccEntry>>> batchEntries =
                                new ArrayList<>(partition.entrySet());
                        for (int j = 0; j < batchEntries.size();
                             j += config.batchSize()) {
                            Map<ByteKey, List<MvccEntry>> batch = new HashMap<>();
                            for (int k = j; k < Math.min(
                                    j + config.batchSize(), batchEntries.size());
                                 k++) {
                                batch.put(batchEntries.get(k).getKey(),
                                        batchEntries.get(k).getValue());
                            }
                            removed += engine.deleteGcVersionGroups(batch);
                        }
                        return removed;
                    }, workers));
        }
        long removed = 0;
        for (CompletableFuture<Long> future : futures) {
            removed += future.join();
        }
        return removed;
    }

    private static long entryBytes(byte[] key, byte[] value) {
        return key.length + (value == null ? 0 : value.length);
    }

    @Override
    public void close() {
        running.set(false);
        scheduler.shutdownNow();
        workers.shutdownNow();
    }
}
