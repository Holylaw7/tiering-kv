package io.tieringkv.observability;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.tieringkv.Main;
import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheStatistics;
import io.tieringkv.memory.AllocationTracker;
import io.tieringkv.memory.CgroupMemoryAutopilot;
import io.tieringkv.memory.CgroupMemorySnapshot;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.storage.cold.ColdIoOptions;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.tiering.StorageMetrics;
import io.tieringkv.storage.wal.WALManager;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * 轻量数据面 HTTP 管理端口（M4-C1）：基于 JDK 内置 HttpServer（零三方依赖），
 * 暴露 K8s 探针 {@code /healthz}、{@code /readyz} 与 Prometheus {@code /metrics}。
 */
public final class ManagementHttpServer implements AutoCloseable {

    static {
        // 防止独立构造 ManagementHttpServer 时抢先触发 sun.net.httpserver.ServerConfig 以默认 noDelay=false 初始化；
        // 仅当用户未显式设置 -Dsun.net.httpserver.nodelay 时设为 true。
        Main.ensureHttpServerNoDelayDefault();
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private final MetricsRegistry metrics;
    private final StorageMetrics storageMetrics;
    private final Supplier<CacheStatistics.Snapshot> cacheStats;
    private final ObservabilityRegistry observability;
    private final SlowLog slowLog;
    private final WALManager walManager;
    private final MemoryPool memoryPool;
    private final BlockCache blockCache;
    private final ColdStorageEngine coldStorage;
    private final CgroupMemoryAutopilot memoryAutopilot;
    private final Supplier<String> extraMetricsSupplier;

    public ManagementHttpServer(String host,
                                int port,
                                MetricsRegistry metrics,
                                StorageMetrics storageMetrics,
                                Supplier<CacheStatistics.Snapshot> cacheStats,
                                ObservabilityRegistry observability,
                                SlowLog slowLog) throws IOException {
        this(host, port, metrics, storageMetrics, cacheStats, observability, slowLog, null, null, null, null);
    }

    public ManagementHttpServer(String host,
                                int port,
                                MetricsRegistry metrics,
                                StorageMetrics storageMetrics,
                                Supplier<CacheStatistics.Snapshot> cacheStats,
                                ObservabilityRegistry observability,
                                SlowLog slowLog,
                                WALManager walManager) throws IOException {
        this(host, port, metrics, storageMetrics, cacheStats, observability, slowLog, walManager, null, null, null);
    }

    public ManagementHttpServer(String host,
                                int port,
                                MetricsRegistry metrics,
                                StorageMetrics storageMetrics,
                                Supplier<CacheStatistics.Snapshot> cacheStats,
                                ObservabilityRegistry observability,
                                SlowLog slowLog,
                                WALManager walManager,
                                MemoryPool memoryPool) throws IOException {
        this(host, port, metrics, storageMetrics, cacheStats, observability, slowLog,
                walManager, memoryPool, null, null);
    }

    public ManagementHttpServer(String host,
                                int port,
                                MetricsRegistry metrics,
                                StorageMetrics storageMetrics,
                                Supplier<CacheStatistics.Snapshot> cacheStats,
                                ObservabilityRegistry observability,
                                SlowLog slowLog,
                                WALManager walManager,
                                MemoryPool memoryPool,
                                BlockCache blockCache,
                                ColdStorageEngine coldStorage) throws IOException {
        this(host, port, metrics, storageMetrics, cacheStats, observability, slowLog,
                walManager, memoryPool, blockCache, coldStorage, null);
    }

    public ManagementHttpServer(String host,
                                int port,
                                MetricsRegistry metrics,
                                StorageMetrics storageMetrics,
                                Supplier<CacheStatistics.Snapshot> cacheStats,
                                ObservabilityRegistry observability,
                                SlowLog slowLog,
                                WALManager walManager,
                                MemoryPool memoryPool,
                                BlockCache blockCache,
                                ColdStorageEngine coldStorage,
                                CgroupMemoryAutopilot memoryAutopilot) throws IOException {
        this(host, port, metrics, storageMetrics, cacheStats, observability, slowLog,
                walManager, memoryPool, blockCache, coldStorage, memoryAutopilot, null);
    }

    public ManagementHttpServer(String host,
                                int port,
                                MetricsRegistry metrics,
                                StorageMetrics storageMetrics,
                                Supplier<CacheStatistics.Snapshot> cacheStats,
                                ObservabilityRegistry observability,
                                SlowLog slowLog,
                                WALManager walManager,
                                MemoryPool memoryPool,
                                BlockCache blockCache,
                                ColdStorageEngine coldStorage,
                                CgroupMemoryAutopilot memoryAutopilot,
                                Supplier<String> extraMetricsSupplier) throws IOException {
        this.metrics = metrics;
        this.storageMetrics = storageMetrics;
        this.cacheStats = cacheStats;
        this.observability = observability;
        this.slowLog = slowLog;
        this.walManager = walManager;
        this.memoryPool = memoryPool;
        this.blockCache = blockCache;
        this.coldStorage = coldStorage;
        this.memoryAutopilot = memoryAutopilot;
        this.extraMetricsSupplier = extraMetricsSupplier;
        this.server = HttpServer.create(new InetSocketAddress(host, port), 32);
        this.executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "tiering-mgmt-http");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(executor);
        this.server.createContext("/healthz", this::handleHealth);
        this.server.createContext("/readyz", this::handleReady);
        this.server.createContext("/metrics", this::handleMetrics);
    }

    public void start() {
        server.start();
    }

    public int boundPort() {
        return server.getAddress().getPort();
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        boolean healthy = metrics == null || metrics.accepting();
        respond(ex, healthy ? 200 : 503, "text/plain; charset=utf-8",
                healthy ? "ok\n" : "shutting_down\n");
    }

    private void handleReady(HttpExchange ex) throws IOException {
        boolean accepting = metrics == null || metrics.accepting();
        boolean walHealthy = walManager == null || !walManager.hasLatchedWriteError();
        boolean ready = accepting && walHealthy;
        respond(ex, ready ? 200 : 503, "text/plain; charset=utf-8",
                ready ? "ready\n" : (walHealthy ? "not_ready\n" : "wal_write_failed\n"));
    }

    private void handleMetrics(HttpExchange ex) throws IOException {
        String body = renderPrometheus();
        respond(ex, 200, "text/plain; version=0.0.4; charset=utf-8", body);
    }

    public String renderPrometheus() {
        StringBuilder sb = new StringBuilder(1024);
        if (metrics != null) {
            MetricsRegistry.Snapshot s = metrics.snapshot();
            gauge(sb, "tieringkv_connections", "Current active RESP connections", s.connections());
            gauge(sb, "tieringkv_active_requests", "Current in-flight RESP commands", s.activeRequests());
            gauge(sb, "tieringkv_qps", "Average commands per second", s.qps());
            counter(sb, "tieringkv_errors_total", "Total RESP errors", s.errors());
            counter(sb, "tieringkv_slow_client_disconnects_total",
                    "Total slow client connections disconnected by output buffer limit",
                    s.slowClientDisconnects());
            counter(sb, "tieringkv_unexpected_disconnects_total",
                    "Total unexpected client disconnects",
                    s.unexpectedDisconnects());
            counter(sb, "tieringkv_pubsub_dropped_messages_total",
                    "Total Pub/Sub messages dropped due to subscriber queue budget",
                    s.pubsubDroppedMessages());
            gauge(sb, "tieringkv_latency_p50_ms", "Command latency p50 in ms", s.p50Millis());
            gauge(sb, "tieringkv_latency_p95_ms", "Command latency p95 in ms", s.p95Millis());
            gauge(sb, "tieringkv_latency_p99_ms", "Command latency p99 in ms", s.p99Millis());
            gauge(sb, "tieringkv_latency_max_ms", "Command latency max in ms", s.maxMillis());
        }
        if (storageMetrics != null) {
            StorageMetrics.Snapshot st = storageMetrics.snapshot();
            gauge(sb, "tieringkv_memory_used_bytes", "Hot tier MemTable used bytes", st.memoryUsedBytes());
            gauge(sb, "tieringkv_memory_max_bytes", "Hot tier MemTable max bytes", st.memoryMaxBytes());
            gauge(sb, "tieringkv_memory_entries", "Hot tier MemTable entries", st.memoryEntryCount());
            gauge(sb, "tieringkv_cold_sstables", "Cold tier SSTable count", st.coldSstableCount());
            gauge(sb, "tieringkv_cold_disk_bytes", "Cold tier disk usage bytes", st.coldDiskUsage());
            gauge(sb, "tieringkv_cold_entries", "Cold tier entry count", st.coldEntryCount());
            counter(sb, "tieringkv_flush_total", "Total MemTable flush operations", st.flushCount());
            counter(sb, "tieringkv_migration_success_total", "Total successful cold migrations", st.migrationSuccess());
            counter(sb, "tieringkv_migration_failed_total", "Total failed cold migrations", st.migrationFailed());
            counter(sb, "tieringkv_compaction_total", "Total SSTable compactions", st.compactionCount());
            counter(sb, "tieringkv_compaction_throttled_ms_total",
                    "Total compaction rate-limiter throttled milliseconds",
                    st.compactionThrottledNanos() / 1_000_000.0);
            gauge(sb, "tieringkv_compaction_rate_limit_mbps",
                    "Configured compaction write rate limit in MB/s (0 = unlimited)",
                    st.compactionRateLimitMbps());
            counter(sb, "tieringkv_compaction_adaptive_brakes_total",
                    "Total adaptive compaction rate-limiter WAL fsync P99 brake events",
                    st.compactionAdaptiveBrakes());
        }
        if (coldStorage != null) {
            sb.append("# HELP tieringkv_cold_io_mode Active cold storage I/O backend indicator\n");
            sb.append("# TYPE tieringkv_cold_io_mode gauge\n");
            sb.append("tieringkv_cold_io_mode{mode=\"")
                    .append(coldStorage.activeColdIoMode().configName())
                    .append("\"} 1\n");
            boolean fadviseActive = PosixFadviseNative.isActive()
                    && coldStorage.coldFadviseMode() != ColdIoOptions.ColdFadviseMode.OFF;
            gauge(sb, "tieringkv_cold_fadvise_active",
                    "Whether Linux FFM posix_fadvise page-cache eviction is active",
                    fadviseActive ? 1L : 0L);
            counter(sb, "tieringkv_cold_fadvise_calls_total",
                    "Total successful posix_fadvise(POSIX_FADV_DONTNEED) calls",
                    PosixFadviseNative.adviseCallsTotal());
            counter(sb, "tieringkv_cold_fadvise_bytes_total",
                    "Cumulative estimated bytes evicted via posix_fadvise(DONTNEED)",
                    PosixFadviseNative.adviseBytesTotal());
            counter(sb, "tieringkv_cold_fadvise_errors_total",
                    "Total non-ENOENT posix_fadvise invocation errors",
                    PosixFadviseNative.adviseErrorsTotal());
        }
        if (memoryPool != null) {
            AllocationTracker.Snapshot alloc = memoryPool.tracker().snapshot();
            counter(sb, "tieringkv_direct_pool_allocated_bytes_total",
                    "Cumulative DirectBufferPool fresh direct bytes allocated",
                    alloc.allocatedBytes());
            gauge(sb, "tieringkv_direct_pool_pooled_bytes",
                    "Current DirectBufferPool cached bytes in size-class buckets",
                    memoryPool.pooledBytes());
            counter(sb, "tieringkv_direct_pool_reuses_total",
                    "Cumulative DirectBufferPool buffer reuse hits",
                    alloc.reuseCount());
        }
        JvmDualLedgerSnapshot.Snapshot jvm = JvmDualLedgerSnapshot.capture();
        gauge(sb, "tieringkv_jvm_heap_used_bytes",
                "JVM heap memory used in bytes (MemoryMXBean)",
                jvm.heapUsedBytes());
        gauge(sb, "tieringkv_jvm_heap_committed_bytes",
                "JVM heap memory committed in bytes (MemoryMXBean)",
                jvm.heapCommittedBytes());
        gauge(sb, "tieringkv_jvm_heap_max_bytes",
                "JVM heap memory max in bytes (MemoryMXBean)",
                jvm.heapMaxBytes());
        gauge(sb, "tieringkv_jvm_nonheap_used_bytes",
                "JVM non-heap memory used in bytes (MemoryMXBean)",
                jvm.nonHeapUsedBytes());
        gauge(sb, "tieringkv_jvm_direct_buffer_used_bytes",
                "JVM direct BufferPoolMXBean memory used in bytes",
                jvm.directBufferUsedBytes());
        gauge(sb, "tieringkv_jvm_direct_buffer_capacity_bytes",
                "JVM direct BufferPoolMXBean total capacity in bytes",
                jvm.directBufferCapacityBytes());
        gauge(sb, "tieringkv_jvm_direct_buffer_count",
                "JVM direct BufferPoolMXBean buffer count",
                jvm.directBufferCount());
        gauge(sb, "tieringkv_jvm_mapped_buffer_used_bytes",
                "JVM mapped BufferPoolMXBean memory used in bytes",
                jvm.mappedBufferUsedBytes());
        if (!jvm.gcStats().isEmpty()) {
            sb.append("# HELP tieringkv_jvm_gc_pause_count_total Cumulative JVM garbage collection count by collector\n");
            sb.append("# TYPE tieringkv_jvm_gc_pause_count_total counter\n");
            for (JvmDualLedgerSnapshot.GcStat gc : jvm.gcStats()) {
                sb.append("tieringkv_jvm_gc_pause_count_total{gc=\"")
                        .append(escapePromLabel(gc.name()))
                        .append("\"} ").append(gc.collectionCount()).append('\n');
            }
            sb.append("# HELP tieringkv_jvm_gc_pause_ms_total Cumulative JVM garbage collection pause time in ms by collector\n");
            sb.append("# TYPE tieringkv_jvm_gc_pause_ms_total counter\n");
            for (JvmDualLedgerSnapshot.GcStat gc : jvm.gcStats()) {
                sb.append("tieringkv_jvm_gc_pause_ms_total{gc=\"")
                        .append(escapePromLabel(gc.name()))
                        .append("\"} ").append(gc.collectionTimeMs()).append('\n');
            }
        }
        gauge(sb, "tieringkv_process_rss_bytes",
                "OS process resident set size (VmRSS) in bytes (-1 if unavailable)",
                jvm.processRssBytes());
        if (cacheStats != null) {
            CacheStatistics.Snapshot c = cacheStats.get();
            counter(sb, "tieringkv_block_cache_hits_total", "BlockCache hits", c.hits());
            counter(sb, "tieringkv_block_cache_misses_total", "BlockCache misses", c.misses());
        }
        if (blockCache != null) {
            gauge(sb, "tieringkv_block_cache_used_bytes",
                    "Current BlockCache direct buffer slot-allocated footprint in bytes",
                    blockCache.usedBytes());
            gauge(sb, "tieringkv_block_cache_payload_bytes",
                    "Current BlockCache effective block payload bytes (excluding pool slot alignment)",
                    blockCache.payloadBytes());
            gauge(sb, "tieringkv_block_cache_max_bytes",
                    "Configured BlockCache hard max byte budget (0 = entry-count bounded only)",
                    blockCache.maxBytes());
            gauge(sb, "tieringkv_block_cache_effective_max_bytes",
                    "Current dynamic BlockCache soft byte budget adjusted by Memory Autopilot",
                    blockCache.effectiveMaxBytes());
            gauge(sb, "tieringkv_block_cache_fragmentation_ratio",
                    "Internal DirectBufferPool slot fragmentation ratio in BlockCache",
                    blockCache.fragmentationRatio());
        }
        if (memoryAutopilot != null) {
            CgroupMemoryAutopilot.Snapshot ap = memoryAutopilot.snapshot();
            CgroupMemorySnapshot cg = ap.cgroup();
            gauge(sb, "tieringkv_cgroup_memory_limit_bytes",
                    "Detected effective cgroup v2/v1 memory limit in bytes (-1 if unlimited/unavailable)",
                    cg.effectiveLimitBytes());
            gauge(sb, "tieringkv_cgroup_memory_current_bytes",
                    "Current cgroup charged memory in bytes (-1 if unavailable)",
                    cg.currentBytes());
            gauge(sb, "tieringkv_cgroup_memory_working_set_bytes",
                    "Current cgroup non-reclaimable working set (current - inactive_file) in bytes",
                    cg.workingSetBytes());
            gauge(sb, "tieringkv_cgroup_memory_file_bytes",
                    "Current cgroup page-cache file bytes (-1 if unavailable)",
                    cg.fileBytes());
            counter(sb, "tieringkv_cgroup_oom_events_total",
                    "Observed cgroup memory OOM / oom_kill event count",
                    cg.oomEvents());
            gauge(sb, "tieringkv_memory_autopilot_active",
                    "Whether cgroup Memory Autopilot runtime control loop is active (1=active, 0=inactive)",
                    ap.active() ? 1L : 0L);
            gauge(sb, "tieringkv_memory_autopilot_level",
                    "Current Memory Autopilot pressure level (-1=disabled, 0=normal, 1=elevated, 2=high, 3=critical)",
                    ap.level().code());
            gauge(sb, "tieringkv_memory_autopilot_pressure_ratio",
                    "Current cgroup working-set pressure ratio (working_set / effective_limit)",
                    ap.pressureRatio());
            sb.append("# HELP tieringkv_memory_autopilot_actions_total Cumulative Memory Autopilot mitigation actions\n");
            sb.append("# TYPE tieringkv_memory_autopilot_actions_total counter\n");
            sb.append("tieringkv_memory_autopilot_actions_total{action=\"flush\"} ")
                    .append(ap.flushTriggers()).append('\n');
            sb.append("tieringkv_memory_autopilot_actions_total{action=\"shrink\"} ")
                    .append(ap.cacheShrinks()).append('\n');
            sb.append("tieringkv_memory_autopilot_actions_total{action=\"fadvise\"} ")
                    .append(ap.fadviseTriggers()).append('\n');
            sb.append("tieringkv_memory_autopilot_actions_total{action=\"backpressure\"} ")
                    .append(ap.backpressureActivations()).append('\n');
        }
        if (slowLog != null) {
            gauge(sb, "tieringkv_slowlog_entries", "Current slowlog buffered entries", slowLog.len());
        }
        if (walManager != null) {
            long batches = walManager.groupCommitBatches();
            long records = walManager.groupCommitRecords();
            double avgBatch = batches == 0 ? 0.0 : (double) records / batches;
            gauge(sb, "tieringkv_wal_shards", "Active WAL shard count", walManager.shardCount());
            sb.append("# HELP tieringkv_wal_io_backend Active WAL I/O backend indicator\n");
            sb.append("# TYPE tieringkv_wal_io_backend gauge\n");
            sb.append("tieringkv_wal_io_backend{backend=\"").append(walManager.activeIoBackend())
                    .append("\",preallocate=\"").append(walManager.preallocateEnabled()).append("\"} 1\n");
            gauge(sb, "tieringkv_wal_iouring_active", "Whether centralized io_uring_direct WAL ring is active",
                    walManager.isIoUringActive() ? 1L : 0L);
            counter(sb, "tieringkv_wal_iouring_submissions_total",
                    "Total io_uring_enter batch submissions from centralized WAL ring",
                    walManager.ioUringSubmissionsTotal());
            counter(sb, "tieringkv_wal_iouring_sqes_total",
                    "Total io_uring SQEs submitted across all WAL shards",
                    walManager.ioUringSqesTotal());
            gauge(sb, "tieringkv_wal_iouring_ring_depth",
                    "Configured SQ/CQ ring depth of centralized WAL io_uring submitter",
                    walManager.ioUringRingDepth());
            counter(sb, "tieringkv_wal_write_batches_total", "Total WAL write batches submitted", batches);
            counter(sb, "tieringkv_wal_write_records_total", "Total WAL records written", records);
            gauge(sb, "tieringkv_wal_avg_batch_size", "Average WAL records per write batch", avgBatch);
            counter(sb, "tieringkv_wal_write_bytes_total", "Total WAL bytes written", walManager.totalBytesWritten());
            counter(sb, "tieringkv_wal_write_errors_total", "Total WAL write/fsync/rotate I/O errors", walManager.totalWriteErrors());
            counter(sb, "tieringkv_wal_fsync_total", "Total WAL fdatasync/fsync invocations", walManager.totalFsyncCount());
            gauge(sb, "tieringkv_wal_fsync_max_ms", "Max WAL fsync duration in ms",
                    walManager.maxFsyncNanos() / 1_000_000.0);
            gauge(sb, "tieringkv_wal_fsync_p99_ms", "Recent 5s sliding-window WAL fsync P99 duration in ms",
                    walManager.recentFsyncP99Nanos() / 1_000_000.0);
        }
        if (observability != null) {
            String extra = observability.prometheusText();
            if (extra != null && !extra.isBlank()) {
                sb.append(extra);
                if (!extra.endsWith("\n")) {
                    sb.append('\n');
                }
            }
        }
        if (extraMetricsSupplier != null) {
            String extMetrics = extraMetricsSupplier.get();
            if (extMetrics != null && !extMetrics.isBlank()) {
                sb.append(extMetrics);
                if (!extMetrics.endsWith("\n")) {
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static void gauge(StringBuilder sb, String name, String help, long val) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" gauge\n");
        sb.append(name).append(' ').append(val).append('\n');
    }

    private static void gauge(StringBuilder sb, String name, String help, double val) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" gauge\n");
        sb.append(name).append(' ').append(String.format(Locale.ROOT, "%.3f", val)).append('\n');
    }

    private static void counter(StringBuilder sb, String name, String help, long val) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" counter\n");
        sb.append(name).append(' ').append(val).append('\n');
    }

    private static void counter(StringBuilder sb, String name, String help, double val) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" counter\n");
        sb.append(name).append(' ').append(String.format(Locale.ROOT, "%.3f", val)).append('\n');
    }

    private static String escapePromLabel(String raw) {
        if (raw == null) {
            return "unknown";
        }
        return raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    private static void respond(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
