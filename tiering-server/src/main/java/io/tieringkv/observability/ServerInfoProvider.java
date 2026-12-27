package io.tieringkv.observability;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheStatistics;
import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.memory.CgroupMemoryAutopilot;
import io.tieringkv.memory.CgroupMemorySnapshot;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.NettyTransportFactory;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.ColdIoOptions;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.StorageMetrics;
import io.tieringkv.storage.wal.WALManager;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 服务端 INFO 渲染（ADR-0355）。
 *
 * <p>在既有 {@link MetricsRegistry#infoText()} 的键（connections /
 * active_requests / qps / avg_latency_ms / errors）保持兼容的前提下，
 * 补齐 Redis 兼容的标准 section：server / clients / memory / stats /
 * keyspace，供 Web 控制台解析真实运行态，避免控制台自行猜测指标。
 */
public final class ServerInfoProvider {

    private final MetricsRegistry metrics;
    private final MemoryManager memory;
    private final Supplier<Long> keyCount;
    private final int port;
    private final String version;
    private final long startedAt = System.currentTimeMillis();
    private final String runId = UUID.randomUUID().toString();
    private final StorageMetrics storageMetrics;
    private final Supplier<CacheStatistics.Snapshot> cacheStats;
    private final Runnable refreshGauges;
    private final PhysicalSnapshotCoordinator snapshotCoordinator;
    private final WALManager walManager;
    private final WalArchiver walArchiver;
    private final BlockCache blockCache;
    private final ColdStorageEngine coldStorage;
    private final CgroupMemoryAutopilot memoryAutopilot;

    public ServerInfoProvider(MetricsRegistry metrics,
                              MemoryManager memory,
                              Supplier<Long> keyCount,
                              int port,
                              String version) {
        this(metrics, memory, keyCount, port, version, null, null, null, null);
    }

    /**
     * 带存储分层指标的构造（TD-095）：向 INFO 追加 `# Tiering` 段落，
     * 暴露 MemTable / SSTable / Flush / 迁移 / BlockCache 的真实计数。
     */
    public ServerInfoProvider(MetricsRegistry metrics,
                              MemoryManager memory,
                              Supplier<Long> keyCount,
                              int port,
                              String version,
                              StorageMetrics storageMetrics,
                              Supplier<CacheStatistics.Snapshot> cacheStats,
                              Runnable refreshGauges) {
        this(metrics, memory, keyCount, port, version, storageMetrics, cacheStats, refreshGauges, null);
    }

    /** 完整构造（N1-B）：可额外输出 `# Persistence` 物理快照状态段。 */
    public ServerInfoProvider(MetricsRegistry metrics,
                              MemoryManager memory,
                              Supplier<Long> keyCount,
                              int port,
                              String version,
                              StorageMetrics storageMetrics,
                              Supplier<CacheStatistics.Snapshot> cacheStats,
                              Runnable refreshGauges,
                              PhysicalSnapshotCoordinator snapshotCoordinator) {
        this(metrics, memory, keyCount, port, version, storageMetrics, cacheStats,
                refreshGauges, snapshotCoordinator, null);
    }

    /** v6.5.0 完整构造：在 `# Persistence` 中附加 Sharded WAL 后端、分片与刷盘统计。 */
    public ServerInfoProvider(MetricsRegistry metrics,
                              MemoryManager memory,
                              Supplier<Long> keyCount,
                              int port,
                              String version,
                              StorageMetrics storageMetrics,
                              Supplier<CacheStatistics.Snapshot> cacheStats,
                              Runnable refreshGauges,
                              PhysicalSnapshotCoordinator snapshotCoordinator,
                              WALManager walManager) {
        this(metrics, memory, keyCount, port, version, storageMetrics, cacheStats,
                refreshGauges, snapshotCoordinator, walManager, null);
    }

    /** Wave 4 K3-2 完整构造（ADR-0377）：在 `# Persistence` 中附加 WAL 连续归档状态。 */
    public ServerInfoProvider(MetricsRegistry metrics,
                              MemoryManager memory,
                              Supplier<Long> keyCount,
                              int port,
                              String version,
                              StorageMetrics storageMetrics,
                              Supplier<CacheStatistics.Snapshot> cacheStats,
                              Runnable refreshGauges,
                              PhysicalSnapshotCoordinator snapshotCoordinator,
                              WALManager walManager,
                              WalArchiver walArchiver) {
        this(metrics, memory, keyCount, port, version, storageMetrics, cacheStats,
                refreshGauges, snapshotCoordinator, walManager, walArchiver, null, null);
    }

    /** Stage 3 / ADR-0405 完整构造：补充冷盘 I/O 模式、FFM fadvise、有界 BlockCache 与自适应限速指标。 */
    public ServerInfoProvider(MetricsRegistry metrics,
                              MemoryManager memory,
                              Supplier<Long> keyCount,
                              int port,
                              String version,
                              StorageMetrics storageMetrics,
                              Supplier<CacheStatistics.Snapshot> cacheStats,
                              Runnable refreshGauges,
                              PhysicalSnapshotCoordinator snapshotCoordinator,
                              WALManager walManager,
                              WalArchiver walArchiver,
                              BlockCache blockCache,
                              ColdStorageEngine coldStorage) {
        this(metrics, memory, keyCount, port, version, storageMetrics, cacheStats, refreshGauges,
                snapshotCoordinator, walManager, walArchiver, blockCache, coldStorage, null);
    }

    /** Innovation A / ADR-0407 完整构造：追加 cgroup Autopilot 内存自感知与 BlockCache 有效载荷/碎片率观测。 */
    public ServerInfoProvider(MetricsRegistry metrics,
                              MemoryManager memory,
                              Supplier<Long> keyCount,
                              int port,
                              String version,
                              StorageMetrics storageMetrics,
                              Supplier<CacheStatistics.Snapshot> cacheStats,
                              Runnable refreshGauges,
                              PhysicalSnapshotCoordinator snapshotCoordinator,
                              WALManager walManager,
                              WalArchiver walArchiver,
                              BlockCache blockCache,
                              ColdStorageEngine coldStorage,
                              CgroupMemoryAutopilot memoryAutopilot) {
        if (metrics == null) {
            throw new IllegalArgumentException("metrics required");
        }
        if (keyCount == null) {
            throw new IllegalArgumentException("keyCount required");
        }
        this.metrics = metrics;
        this.memory = memory;
        this.keyCount = keyCount;
        this.port = port;
        this.version = version == null ? "unknown" : version;
        this.storageMetrics = storageMetrics;
        this.cacheStats = cacheStats;
        this.refreshGauges = refreshGauges;
        this.snapshotCoordinator = snapshotCoordinator;
        this.walManager = walManager;
        this.walArchiver = walArchiver;
        this.blockCache = blockCache;
        this.coldStorage = coldStorage;
        this.memoryAutopilot = memoryAutopilot;
    }

    /** 单个 section 的提供者（INFO &lt;section&gt; 使用）。 */
    public Map<String, Supplier<String>> sections() {
        Map<String, Supplier<String>> sections = new LinkedHashMap<>();
        sections.put("server", this::server);
        sections.put("clients", this::clients);
        sections.put("memory", () -> memorySection(prepareSnapshotOrNull()));
        sections.put("stats", this::stats);
        sections.put("keyspace", this::keyspace);
        if (storageMetrics != null) {
            sections.put("tiering", () -> tiering(prepareSnapshotOrNull()));
        }
        if (snapshotCoordinator != null) {
            sections.put("persistence", this::persistence);
        }
        return Map.copyOf(sections);
    }

    /** 全量 INFO 文本（CRLF 分隔，与 Redis 一致）。 */
    public String render() {
        // TD-097：一次渲染只刷新一次 gauge、只取一次快照，避免并发请求互相覆盖共享字段
        StorageMetrics.Snapshot snapshot = prepareSnapshotOrNull();
        return String.join("",
                server(),
                clients(),
                memorySection(snapshot),
                stats(),
                keyspace(),
                storageMetrics == null ? "" : tiering(snapshot),
                snapshotCoordinator == null ? "" : persistence());
    }

    private StorageMetrics.Snapshot prepareSnapshotOrNull() {
        if (storageMetrics == null) {
            return null;
        }
        if (refreshGauges != null) {
            refreshGauges.run();
        }
        return storageMetrics.snapshot();
    }

    private long uptimeSeconds() {
        return Math.max(0, (System.currentTimeMillis() - startedAt) / 1000);
    }

    private String server() {
        long uptime = uptimeSeconds();
        NettyTransportFactory.TransportResolution transport = NettyTransportFactory.resolve();
        StringBuilder sb = new StringBuilder(384);
        sb.append("# Server\r\n")
                .append("redis_version:").append(version).append("\r\n")
                .append("tieringkv_version:").append(version).append("\r\n")
                .append("redis_mode:standalone\r\n")
                .append("os:").append(System.getProperty("os.name", "unknown")).append("\r\n")
                .append("arch_bits:").append(System.getProperty("os.arch", "unknown")).append("\r\n")
                .append("process_id:").append(ProcessHandle.current().pid()).append("\r\n")
                .append("run_id:").append(runId).append("\r\n")
                .append("tcp_port:").append(port).append("\r\n")
                .append("io_transport:").append(transport.activeName()).append("\r\n")
                .append("io_transport_requested:").append(transport.requestedMode()).append("\r\n")
                .append("io_transport_degraded:").append(transport.degraded() ? 1 : 0).append("\r\n");
        if (transport.degraded() && transport.fallbackReason() != null) {
            sb.append("io_transport_fallback_reason:").append(transport.fallbackReason()).append("\r\n");
        }
        sb.append("uptime_in_seconds:").append(uptime).append("\r\n")
                .append("uptime_in_days:").append(uptime / 86_400).append("\r\n")
                .append("jdk_version:").append(System.getProperty("java.version", "unknown")).append("\r\n");
        return sb.toString();
    }

    private String clients() {
        MetricsRegistry.Snapshot snapshot = metrics.snapshot();
        return "# Clients\r\n"
                + "connected_clients:" + snapshot.connections() + "\r\n"
                + "active_requests:" + snapshot.activeRequests() + "\r\n";
    }

    private String memorySection(StorageMetrics.Snapshot snapshot) {
        Runtime runtime = Runtime.getRuntime();
        JvmDualLedgerSnapshot.Snapshot jvm = JvmDualLedgerSnapshot.capture();
        long jvmUsed = jvm.heapUsedBytes();
        long jvmMax = jvm.heapMaxBytes();
        // 与 # Tiering 取自同一快照，保证一次 INFO 内数值时间一致
        long engineUsed = snapshot != null ? snapshot.memoryUsedBytes()
                : (memory == null ? 0 : memory.usedBytes());
        long engineMax = memory == null ? 0 : memory.maxBytes();
        StringBuilder sb = new StringBuilder(640);
        sb.append("# Memory\r\n")
                .append("used_memory:").append(engineUsed).append("\r\n")
                .append("used_memory_human:").append(human(engineUsed)).append("\r\n")
                .append("maxmemory:").append(engineMax).append("\r\n")
                .append("maxmemory_human:").append(human(engineMax)).append("\r\n")
                .append("used_memory_jvm:").append(jvmUsed).append("\r\n")
                .append("used_memory_jvm_human:").append(human(jvmUsed)).append("\r\n")
                .append("jvm_heap_committed_bytes:").append(jvm.heapCommittedBytes()).append("\r\n")
                .append("max_jvm_heap:").append(jvmMax).append("\r\n")
                .append("max_jvm_heap_human:").append(human(jvmMax)).append("\r\n")
                .append("jvm_nonheap_used_bytes:").append(jvm.nonHeapUsedBytes()).append("\r\n")
                .append("jvm_direct_buffer_used_bytes:").append(jvm.directBufferUsedBytes()).append("\r\n")
                .append("jvm_direct_buffer_capacity_bytes:").append(jvm.directBufferCapacityBytes()).append("\r\n")
                .append("jvm_direct_buffer_count:").append(jvm.directBufferCount()).append("\r\n")
                .append("jvm_mapped_buffer_used_bytes:").append(jvm.mappedBufferUsedBytes()).append("\r\n")
                .append("jvm_gc_count_total:").append(jvm.totalGcCount()).append("\r\n")
                .append("jvm_gc_time_ms_total:").append(jvm.totalGcTimeMs()).append("\r\n")
                .append("process_rss_bytes:").append(jvm.processRssBytes()).append("\r\n")
                .append("mem_allocator:jvm-").append(runtime.availableProcessors()).append("cpu\r\n");
        if (blockCache != null) {
            sb.append("block_cache_used_bytes:").append(blockCache.usedBytes()).append("\r\n")
                    .append("block_cache_payload_bytes:").append(blockCache.payloadBytes()).append("\r\n")
                    .append("block_cache_effective_max_bytes:").append(blockCache.effectiveMaxBytes()).append("\r\n")
                    .append("block_cache_fragmentation_ratio:")
                    .append(String.format(Locale.ROOT, "%.4f", blockCache.fragmentationRatio())).append("\r\n");
        }
        if (memoryAutopilot != null) {
            CgroupMemoryAutopilot.Snapshot ap = memoryAutopilot.snapshot();
            CgroupMemorySnapshot cg = ap.cgroup();
            sb.append("cgroup_version:").append(cg.version().label()).append("\r\n")
                    .append("cgroup_memory_limit_bytes:").append(cg.effectiveLimitBytes()).append("\r\n")
                    .append("cgroup_memory_high_bytes:").append(cg.highBytes()).append("\r\n")
                    .append("cgroup_memory_current_bytes:").append(cg.currentBytes()).append("\r\n")
                    .append("cgroup_memory_working_set_bytes:").append(cg.workingSetBytes()).append("\r\n")
                    .append("cgroup_memory_file_bytes:").append(cg.fileBytes()).append("\r\n")
                    .append("memory_autopilot_mode:").append(ap.mode().configName()).append("\r\n")
                    .append("memory_autopilot_active:").append(ap.active() ? 1 : 0).append("\r\n")
                    .append("memory_autopilot_level:").append(ap.level().label()).append("\r\n")
                    .append("memory_autopilot_pressure_ratio:")
                    .append(String.format(Locale.ROOT, "%.4f", ap.pressureRatio())).append("\r\n")
                    .append("memory_autopilot_block_cache_effective_max_bytes:")
                    .append(ap.effectiveBlockCacheMaxBytes()).append("\r\n")
                    .append("memory_autopilot_flush_triggers:").append(ap.flushTriggers()).append("\r\n")
                    .append("memory_autopilot_cache_shrinks:").append(ap.cacheShrinks()).append("\r\n")
                    .append("memory_autopilot_fadvise_triggers:").append(ap.fadviseTriggers()).append("\r\n")
                    .append("memory_autopilot_backpressure_activations:")
                    .append(ap.backpressureActivations()).append("\r\n");
        }
        return sb.toString();
    }

    private String stats() {
        MetricsRegistry.Snapshot snapshot = metrics.snapshot();
        return "# Stats\r\n"
                + "connections:" + snapshot.connections() + "\r\n"
                + "active_requests:" + snapshot.activeRequests() + "\r\n"
                + "qps:" + String.format(Locale.ROOT, "%.1f", snapshot.qps()) + "\r\n"
                + "avg_latency_ms:"
                + String.format(Locale.ROOT, "%.3f", snapshot.avgLatencyMs()) + "\r\n"
                + "latency_p50_ms:" + String.format(Locale.ROOT, "%.3f", snapshot.p50Millis()) + "\r\n"
                + "latency_p95_ms:" + String.format(Locale.ROOT, "%.3f", snapshot.p95Millis()) + "\r\n"
                + "latency_p99_ms:" + String.format(Locale.ROOT, "%.3f", snapshot.p99Millis()) + "\r\n"
                + "latency_max_ms:" + snapshot.maxMillis() + "\r\n"
                + "latency_samples:" + snapshot.latencySamples() + "\r\n"
                + "errors:" + snapshot.errors() + "\r\n"
                + "instantaneous_ops_per_sec:"
                + String.format(Locale.ROOT, "%.1f", snapshot.qps()) + "\r\n"
                + "total_keys:" + keys() + "\r\n";
    }

    /**
     * 存储分层段落（TD-095）：全部来自 StorageMetrics / CacheStatistics，
     * 不推算、不估算，取不到就是 0。
     */
    private String tiering(StorageMetrics.Snapshot snapshot) {
        StorageMetrics.Snapshot effective = snapshot != null ? snapshot : storageMetrics.snapshot();
        CacheStatistics.Snapshot cache = cacheStats == null
                ? new CacheStatistics.Snapshot(0, 0, 0, 0)
                : cacheStats.get();
        long hot = effective.memoryUsedBytes();
        long cold = effective.coldDiskUsage();
        long total = hot + cold;
        double coldShare = total == 0 ? 0 : cold / (double) total;
        long flushTotal = effective.flushCount();
        StringBuilder sb = new StringBuilder(512);
        sb.append("# Tiering\r\n")
                .append("tiering_memtable_used_bytes:").append(hot).append("\r\n")
                .append("tiering_memtable_max_bytes:").append(effective.memoryMaxBytes()).append("\r\n")
                .append("tiering_memtable_entries:").append(effective.memoryEntryCount()).append("\r\n")
                .append("tiering_cold_sstable_count:").append(effective.coldSstableCount()).append("\r\n")
                .append("tiering_cold_disk_usage_bytes:").append(cold).append("\r\n")
                .append("tiering_cold_share:").append(String.format(Locale.ROOT, "%.4f", coldShare)).append("\r\n")
                .append("tiering_hot_keys:").append(effective.memoryEntryCount()).append("\r\n")
                .append("tiering_cold_entries:").append(effective.coldEntryCount()).append("\r\n")
                .append("tiering_cold_pending_entries:").append(effective.coldPendingEntries()).append("\r\n")
                .append("tiering_cold_pending_bytes:").append(effective.coldPendingBytes()).append("\r\n")
                .append("tiering_hot_key_share:").append(String.format(Locale.ROOT, "%.4f", hotKeyShare(effective))).append("\r\n")
                .append("tiering_flush_count:").append(flushTotal).append("\r\n")
                .append("tiering_flush_bytes:").append(effective.flushBytes()).append("\r\n")
                .append("tiering_migration_pending:").append(effective.migrationPending()).append("\r\n")
                .append("tiering_migration_success:").append(effective.migrationSuccess()).append("\r\n")
                .append("tiering_migration_failed:").append(effective.migrationFailed()).append("\r\n")
                .append("tiering_block_cache_hits:").append(cache.hits()).append("\r\n")
                .append("tiering_block_cache_misses:").append(cache.misses()).append("\r\n")
                .append("tiering_block_cache_evictions:").append(cache.evictions()).append("\r\n")
                .append("tiering_compaction_count:").append(effective.compactionCount()).append("\r\n")
                .append("tiering_compaction_input_bytes:").append(effective.compactionInputBytes()).append("\r\n")
                .append("tiering_compaction_output_bytes:").append(effective.compactionOutputBytes()).append("\r\n")
                .append("tiering_compaction_latency_ms:")
                .append(String.format(Locale.ROOT, "%.3f", effective.compactionCount() == 0 ? 0
                        : effective.compactionLatencyNanos() / (double) effective.compactionCount() / 1_000_000.0))
                .append("\r\n")
                .append("tiering_compaction_throttled_ms_total:")
                .append(String.format(Locale.ROOT, "%.3f", effective.compactionThrottledNanos() / 1_000_000.0))
                .append("\r\n")
                .append("tiering_compaction_rate_limit_mbps:")
                .append(String.format(Locale.ROOT, "%.2f", effective.compactionRateLimitMbps()))
                .append("\r\n")
                .append("tiering_compaction_adaptive_brakes:")
                .append(effective.compactionAdaptiveBrakes())
                .append("\r\n")
                .append("tiering_flush_in_progress:").append(effective.flushInProgress()).append("\r\n")
                .append("tiering_compaction_in_progress:").append(effective.compactionInProgress()).append("\r\n")
                .append("tiering_block_cache_hit_rate:")
                .append(String.format(Locale.ROOT, "%.4f", cache.hitRate())).append("\r\n");
        if (blockCache != null) {
            sb.append("tiering_block_cache_used_bytes:").append(blockCache.usedBytes()).append("\r\n")
                    .append("tiering_block_cache_payload_bytes:").append(blockCache.payloadBytes()).append("\r\n")
                    .append("tiering_block_cache_max_bytes:").append(blockCache.maxBytes()).append("\r\n")
                    .append("tiering_block_cache_effective_max_bytes:").append(blockCache.effectiveMaxBytes()).append("\r\n")
                    .append("tiering_block_cache_fragmentation_ratio:")
                    .append(String.format(Locale.ROOT, "%.4f", blockCache.fragmentationRatio())).append("\r\n");
        }
        if (coldStorage != null) {
            boolean fadviseActive = PosixFadviseNative.isActive()
                    && coldStorage.coldFadviseMode() != ColdIoOptions.ColdFadviseMode.OFF;
            sb.append("tiering_cold_io_mode:").append(coldStorage.activeColdIoMode().configName()).append("\r\n")
                    .append("tiering_cold_fadvise_mode:").append(coldStorage.coldFadviseMode().configName()).append("\r\n")
                    .append("tiering_cold_fadvise_active:").append(fadviseActive ? 1 : 0).append("\r\n")
                    .append("tiering_cold_fadvise_calls:").append(PosixFadviseNative.adviseCallsTotal()).append("\r\n")
                    .append("tiering_cold_fadvise_bytes:").append(PosixFadviseNative.adviseBytesTotal()).append("\r\n")
                    .append("tiering_cold_fadvise_errors:").append(PosixFadviseNative.adviseErrorsTotal()).append("\r\n")
                    .append("tiering_compaction_rate_mode:").append(coldStorage.compactionRateMode().configName()).append("\r\n");
        }
        return sb.toString();
    }

    /** 热层键占（热 + 冷表条目）的比例，用于前端键分布条。 */
    private static double hotKeyShare(StorageMetrics.Snapshot snapshot) {
        long hot = snapshot.memoryEntryCount();
        long cold = snapshot.coldEntryCount();
        long total = hot + cold;
        return total == 0 ? 0 : hot / (double) total;
    }

    private String keyspace() {
        long keys = keys();
        if (keys == 0) {
            return "# Keyspace\r\n";
        }
        return "# Keyspace\r\n"
                + "db0:keys=" + keys + ",expires=0,avg_ttl=0\r\n";
    }

    private String persistence() {
        PhysicalSnapshotCoordinator.StatusSnapshot s = snapshotCoordinator.status();
        long durationSeconds = s.lastDurationMillis() / 1000L;
        long timeSec = s.totalSuccess() == 0 && "ok".equals(s.lastStatus()) ? -1L : durationSeconds;
        StringBuilder sb = new StringBuilder("# Persistence\r\n")
                .append("loading:0\r\n")
                .append("rdb_bgsave_in_progress:").append(s.inProgress() ? 1 : 0).append("\r\n")
                .append("rdb_last_save_time:").append(s.lastSaveEpochSeconds()).append("\r\n")
                .append("rdb_last_bgsave_status:").append(s.lastStatus() == null ? "ok" : s.lastStatus()).append("\r\n")
                .append("rdb_last_bgsave_time_sec:").append(timeSec).append("\r\n")
                .append("rdb_last_bgsave_duration_ms:").append(s.lastDurationMillis()).append("\r\n");
        if (s.lastError() != null && !s.lastError().isBlank()) {
            String safeErr = s.lastError().replace('\r', ' ').replace('\n', ' ');
            sb.append("rdb_last_bgsave_error:").append(safeErr).append("\r\n");
        }
        if (s.lastSnapshotId() != null && !s.lastSnapshotId().isBlank()) {
            sb.append("consistent_snapshot_id:").append(s.lastSnapshotId()).append("\r\n");
        }
        sb.append("consistent_snapshot_barrier_us:").append(s.lastBarrierMicros()).append("\r\n")
                .append("consistent_snapshot_clear_epoch:").append(s.lastClearEpoch()).append("\r\n");
        if (walManager != null) {
            long batches = walManager.groupCommitBatches();
            long records = walManager.groupCommitRecords();
            double avgBatch = batches == 0 ? 0.0 : (double) records / batches;
            long ringSubs = walManager.ioUringSubmissionsTotal();
            long ringSqes = walManager.ioUringSqesTotal();
            double ringAvgBatch = ringSubs == 0 ? 0.0 : (double) ringSqes / ringSubs;
            sb.append("wal_shards:").append(walManager.shardCount()).append("\r\n")
                    .append("wal_io_backend:").append(walManager.activeIoBackend()).append("\r\n")
                    .append("wal_io_mode_configured:")
                    .append(walManager.configuredIoMode().name().toLowerCase(Locale.ROOT)).append("\r\n")
                    .append("wal_io_mode_active:").append(walManager.activeIoMode()).append("\r\n")
                    .append("wal_io_fallback_reason:").append(walManager.ioFallbackReason()).append("\r\n")
                    .append("wal_iouring_submissions_total:").append(ringSubs).append("\r\n")
                    .append("wal_iouring_sqes_total:").append(ringSqes).append("\r\n")
                    .append("wal_iouring_avg_batch_size:")
                    .append(String.format(Locale.ROOT, "%.2f", ringAvgBatch)).append("\r\n")
                    .append("wal_iouring_ring_depth:").append(walManager.ioUringRingDepth()).append("\r\n")
                    .append("wal_preallocate:").append(walManager.preallocateEnabled() ? 1 : 0).append("\r\n")
                    .append("wal_fsync_policy:").append(walManager.fsyncPolicy().name()).append("\r\n")
                    .append("wal_write_batches:").append(batches).append("\r\n")
                    .append("wal_write_records:").append(records).append("\r\n")
                    .append("wal_avg_batch_size:").append(String.format(Locale.ROOT, "%.2f", avgBatch)).append("\r\n")
                    .append("wal_bytes_written:").append(walManager.totalBytesWritten()).append("\r\n")
                    .append("wal_fsync_count:").append(walManager.totalFsyncCount()).append("\r\n")
                    .append("wal_fsync_max_ms:")
                    .append(String.format(Locale.ROOT, "%.3f", walManager.maxFsyncNanos() / 1_000_000.0))
                    .append("\r\n")
                    .append("wal_fsync_p99_ms:")
                    .append(String.format(Locale.ROOT, "%.3f", walManager.recentFsyncP99Nanos() / 1_000_000.0))
                    .append("\r\n");
        }
        if (walArchiver != null) {
            WalArchiver.StatusSnapshot ar = walArchiver.status();
            sb.append("wal_archive_enabled:1\r\n")
                    .append("wal_archive_backend:").append(walArchiver.store().backendType()).append("\r\n")
                    .append("wal_archive_location:")
                    .append(walArchiver.store().locationDescription().replace('\r', ' ').replace('\n', ' '))
                    .append("\r\n")
                    .append("wal_archive_running:").append(ar.running() ? 1 : 0).append("\r\n")
                    .append("wal_archive_segments_total:").append(ar.totalArchivedSegments()).append("\r\n")
                    .append("wal_archive_bytes_total:").append(ar.totalArchivedBytes()).append("\r\n")
                    .append("wal_archive_failed_total:").append(ar.failedAttempts()).append("\r\n")
                    .append("wal_archive_last_time:").append(ar.lastArchiveEpochSeconds()).append("\r\n")
                    .append("wal_archive_min_sequence:").append(ar.minArchivedSequence()).append("\r\n");
            if (ar.lastError() != null && !ar.lastError().isBlank()) {
                sb.append("wal_archive_last_error:")
                        .append(ar.lastError().replace('\r', ' ').replace('\n', ' '))
                        .append("\r\n");
            }
        } else {
            sb.append("wal_archive_enabled:0\r\n");
        }
        SnapshotArchiver snapArchiver = snapshotCoordinator.snapshotArchiver();
        if (snapArchiver != null) {
            SnapshotArchiver.StatusSnapshot sa = snapArchiver.status();
            sb.append("snapshot_archive_enabled:1\r\n")
                    .append("snapshot_archive_total:").append(sa.totalArchivedSnapshots()).append("\r\n")
                    .append("snapshot_archive_failed_total:").append(sa.failedAttempts()).append("\r\n")
                    .append("snapshot_archive_last_time:").append(sa.lastArchivedEpochSeconds()).append("\r\n");
            if (sa.lastArchivedSnapshotId() != null && !sa.lastArchivedSnapshotId().isBlank()) {
                sb.append("snapshot_archive_last_id:").append(sa.lastArchivedSnapshotId()).append("\r\n");
            }
            if (sa.lastError() != null && !sa.lastError().isBlank()) {
                sb.append("snapshot_archive_last_error:")
                        .append(sa.lastError().replace('\r', ' ').replace('\n', ' '))
                        .append("\r\n");
            }
        } else {
            sb.append("snapshot_archive_enabled:0\r\n");
        }
        return sb.toString();
    }

    private long keys() {
        Long value = keyCount.get();
        return value == null ? 0 : value;
    }

    /** 人类可读字节数（与 Redis used_memory_human 口径一致）。 */
    static String human(long bytes) {
        double value = bytes;
        String[] units = {"B", "K", "M", "G", "T"};
        int unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format(Locale.ROOT, "%.2f%s", value, units[unit]);
    }
}