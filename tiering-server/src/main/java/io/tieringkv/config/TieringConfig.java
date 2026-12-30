package io.tieringkv.config;

import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.CgroupMemorySnapshot;
import io.tieringkv.memory.MemoryAutopilotMode;
import io.tieringkv.memory.MemoryBudgetPlanner;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.storage.ColdReadOptions;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.ColdIoOptions;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.CompactionRateLimitOptions;
import io.tieringkv.storage.cold.SstableFormatOptions;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.wal.WALConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** 应用配置（ADR-0034 + M3-B1）：YAML 全量配置化 + 严格参数校验，启动打印脱敏生效配置。 */
public record TieringConfig(
        Server server,
        Workers workers,
        Memory memory,
        Wal wal,
        Cache cache,
        Tiering tiering,
        Gc gc,
        Txn txn,
        Storage storage,
        Vector vector,
        Observability observability) {

    private static final Logger log = LoggerFactory.getLogger(TieringConfig.class);

    public static final String SYSPROP_MEMORY_LIMIT = "tieringkv.memory.limit";
    public static final String ENV_MEMORY_LIMIT = "TIERING_MEMORY_LIMIT";
    public static final String SYSPROP_BLOCK_CACHE_MAX_BYTES = "tieringkv.cache.block-cache-max-bytes";
    public static final String ENV_BLOCK_CACHE_MAX_BYTES = "TIERING_BLOCK_CACHE_MAX_BYTES";
    public static final String SYSPROP_COMPACTION_THRESHOLD = "tieringkv.storage.compaction-threshold";
    public static final String ENV_COMPACTION_THRESHOLD = "TIERING_COMPACTION_THRESHOLD";
    public static final String SYSPROP_TOMBSTONE_COMPACTION_RATIO = "tieringkv.storage.tombstone-compaction-ratio";
    public static final String ENV_TOMBSTONE_COMPACTION_RATIO = "TIERING_TOMBSTONE_COMPACTION_RATIO";
    public static final String SYSPROP_TOMBSTONE_COMPACTION_MIN_COUNT = "tieringkv.storage.tombstone-compaction-min-count";
    public static final String ENV_TOMBSTONE_COMPACTION_MIN_COUNT = "TIERING_TOMBSTONE_COMPACTION_MIN_COUNT";
    public static final int MIN_COMPACTION_THRESHOLD = 2;
    public static final int MAX_COMPACTION_THRESHOLD = 1024;

    public TieringConfig(
            Server server,
            Workers workers,
            Memory memory,
            Wal wal,
            Cache cache,
            Tiering tiering,
            Gc gc,
            Txn txn) {
        this(server, workers, memory, wal, cache, tiering, gc, txn,
                Storage.defaults(), Vector.defaults(), Observability.defaults());
    }

    public TieringConfig(
            Server server,
            Workers workers,
            Memory memory,
            Wal wal,
            Cache cache,
            Tiering tiering,
            Gc gc,
            Txn txn,
            Storage storage,
            Vector vector) {
        this(server, workers, memory, wal, cache, tiering, gc, txn,
                storage, vector, Observability.defaults());
    }

    public record Server(
            String host,
            int port,
            int maxClients,
            int timeoutSeconds,
            String password,
            Tls tls,
            boolean respFastCommand) {
        public Server(String host, int port) {
            this(host, port, 10_000, 0, null, Tls.disabled(), true);
        }

        public Server(String host,
                      int port,
                      int maxClients,
                      int timeoutSeconds,
                      String password,
                      Tls tls) {
            this(host, port, maxClients, timeoutSeconds, password, tls, true);
        }

        public record Tls(
                boolean enabled,
                String certPath,
                String keyPath,
                String caPath,
                boolean requireClientAuth) {
            public static Tls disabled() {
                return new Tls(false, null, null, null, false);
            }
        }
    }

    public record Workers(int shardCount, int flushWorkers, int migrationWorkers) {
    }

    public record Memory(long maxBytes, String autopilotMode) {
        public Memory(long maxBytes) {
            this(maxBytes, MemoryAutopilotMode.AUTO.configName());
        }
    }

    /** 记录各 Autopilot 可调项是否由 -D / ENV / YAML 显式配置，支撑 7 级精确优先级（ADR-0407）。 */
    public record ExplicitOverrides(
            boolean memoryLimit,
            boolean blockCacheMaxBytes,
            boolean blockCacheCapacity,
            boolean walShards,
            boolean walMaxSegmentBytes,
            boolean workerShardCount,
            boolean migrationWorkers,
            boolean coldFadvise,
            boolean coldPendingThresholdBytes) {
        public static ExplicitOverrides none() {
            return new ExplicitOverrides(false, false, false, false, false, false, false, false, false);
        }
    }

    /** 配置加载结果及显式覆写元数据（{@link #load} 保持纯函数无 cgroup 副作用）。 */
    public record LoadedConfig(TieringConfig config, ExplicitOverrides explicit) {
    }

    public record Wal(
            String fsyncPolicy,
            long maxSegmentBytes,
            int shardCount,
            String ioMode,
            boolean preallocate,
            int batchMaxEntries,
            Archive archive) {

        public Wal(String fsyncPolicy, long maxSegmentBytes) {
            this(fsyncPolicy, maxSegmentBytes, 16, "auto", true, 64, Archive.disabled());
        }

        public Wal(
                String fsyncPolicy,
                long maxSegmentBytes,
                int shardCount,
                String ioMode,
                boolean preallocate,
                int batchMaxEntries) {
            this(fsyncPolicy, maxSegmentBytes, shardCount, ioMode, preallocate, batchMaxEntries, Archive.disabled());
        }

        /** WAL 连续归档配置（Wave 4 K3-2 / K3-3，ADR-0377 / ADR-0378）：支持 local 与纯 JDK S3 双后端及快照自动归档。 */
        public record Archive(
                boolean enabled,
                String backend,
                String localDir,
                long pollIntervalMillis,
                long timeoutSeconds,
                boolean archiveSnapshots,
                S3 s3) {

            public Archive(
                    boolean enabled,
                    String localDir,
                    long pollIntervalMillis,
                    long timeoutSeconds) {
                this(enabled, "local", localDir, pollIntervalMillis, timeoutSeconds, true, S3.disabled());
            }

            public static Archive disabled() {
                return new Archive(false, "local", null,
                        WalArchiver.DEFAULT_POLL_INTERVAL_MILLIS,
                        WalArchiver.DEFAULT_ARCHIVE_TIMEOUT_SECONDS,
                        true,
                        S3.disabled());
            }

            public record S3(
                    String endpoint,
                    String region,
                    String bucket,
                    String prefix,
                    String accessKey,
                    String secretKey,
                    boolean pathStyle,
                    boolean autoCreateBucket) {
                public static S3 disabled() {
                    return new S3(null, "us-east-1", null, "", null, null, true, true);
                }

                @Override
                public String toString() {
                    return "S3{endpoint=" + endpoint + ", region=" + region
                            + ", bucket=" + bucket + ", prefix=" + prefix
                            + ", pathStyle=" + pathStyle + ", accessKey=***, secretKey=***}";
                }
            }
        }
    }

    public record Cache(
            int blockCacheCapacity,
            long hotKeyWindowMillis,
            long hotKeyThreshold,
            int maxHotKeys,
            long hotKeyCacheTtlMillis,
            long evictionDecayIntervalMillis,
            int maxEvictionsPerCycle,
            String evictionPolicy,
            int evictionSamples,
            long blockCacheMaxBytes) {
        public Cache(int blockCacheCapacity, long hotKeyWindowMillis, long hotKeyThreshold) {
            this(blockCacheCapacity, hotKeyWindowMillis, hotKeyThreshold,
                    1024, 500, 60_000, 1024, "sampled-lfu", 16,
                    RuntimeProfile.STANDARD.blockCacheMaxBytes());
        }

        public Cache(
                int blockCacheCapacity,
                long hotKeyWindowMillis,
                long hotKeyThreshold,
                int maxHotKeys,
                long hotKeyCacheTtlMillis,
                long evictionDecayIntervalMillis,
                int maxEvictionsPerCycle) {
            this(blockCacheCapacity, hotKeyWindowMillis, hotKeyThreshold,
                    maxHotKeys, hotKeyCacheTtlMillis, evictionDecayIntervalMillis,
                    maxEvictionsPerCycle, "sampled-lfu", 16,
                    RuntimeProfile.STANDARD.blockCacheMaxBytes());
        }

        public Cache(
                int blockCacheCapacity,
                long hotKeyWindowMillis,
                long hotKeyThreshold,
                int maxHotKeys,
                long hotKeyCacheTtlMillis,
                long evictionDecayIntervalMillis,
                int maxEvictionsPerCycle,
                String evictionPolicy,
                int evictionSamples) {
            this(blockCacheCapacity, hotKeyWindowMillis, hotKeyThreshold,
                    maxHotKeys, hotKeyCacheTtlMillis, evictionDecayIntervalMillis,
                    maxEvictionsPerCycle, evictionPolicy, evictionSamples,
                    RuntimeProfile.STANDARD.blockCacheMaxBytes());
        }
    }

    public record Tiering(
            double lowWatermark,
            double highWatermark,
            double criticalWatermark,
            long backpressureTimeoutMillis,
            long drainTimeoutMillis,
            long maxEntryCount,
            long warningQueueTasks,
            long criticalQueueTasks) {
        public Tiering(
                double lowWatermark,
                double highWatermark,
                double criticalWatermark,
                long backpressureTimeoutMillis,
                long drainTimeoutMillis) {
            this(lowWatermark, highWatermark, criticalWatermark,
                    backpressureTimeoutMillis, drainTimeoutMillis,
                    1_000_000L, 5_000L, 10_000L);
        }
    }

    public record Gc(int batchSize, int workerCount, long maxMemoryBytes) {
    }

    public record Txn(long ttlSeconds, long maxDurationSeconds) {
    }

    public record Storage(
            String dataDir,
            String walDir,
            String coldDir,
            String migrationDir,
            String snapshotDir,
            int maxRetainedSnapshots,
            int sstableFormatVersion,
            String sstableCompression,
            int sstableRestartInterval,
            boolean coldZeroCopy,
            double compactionRateLimitMbps,
            String coldIoMode,
            String coldFadvise,
            int compactionThreshold,
            double tombstoneCompactionRatio,
            long tombstoneCompactionMinCount,
            String compactionRateMode,
            long coldPendingThresholdBytes) {

        public Storage(String dataDir, String walDir, String coldDir, String migrationDir) {
            this(dataDir, walDir, coldDir, migrationDir,
                    Path.of((dataDir == null || dataDir.isBlank()) ? "./data" : dataDir)
                            .resolve("snapshots").toString(),
                    ConsistentSnapshotManager.DEFAULT_MAX_RETAINED_SNAPSHOTS,
                    SstableFormatOptions.FORMAT_V2,
                    SstableFormatOptions.compressionName(SstableFormatOptions.COMPRESSION_LZ4),
                    SstableFormatOptions.DEFAULT_RESTART_INTERVAL,
                    true,
                    CompactionRateLimitOptions.DEFAULT_RATE_LIMIT_MBPS,
                    RuntimeProfile.STANDARD.coldIoMode().configName(),
                    RuntimeProfile.STANDARD.coldFadviseMode().configName(),
                    RuntimeProfile.STANDARD.compactionThreshold(),
                    RuntimeProfile.STANDARD.tombstoneCompactionRatio(),
                    RuntimeProfile.STANDARD.tombstoneCompactionMinCount(),
                    RuntimeProfile.STANDARD.compactionRateMode().configName(),
                    RuntimeProfile.STANDARD.coldPendingThresholdBytes());
        }

        public Storage(
                String dataDir,
                String walDir,
                String coldDir,
                String migrationDir,
                String snapshotDir,
                int maxRetainedSnapshots) {
            this(dataDir, walDir, coldDir, migrationDir, snapshotDir, maxRetainedSnapshots,
                    SstableFormatOptions.FORMAT_V2,
                    SstableFormatOptions.compressionName(SstableFormatOptions.COMPRESSION_LZ4),
                    SstableFormatOptions.DEFAULT_RESTART_INTERVAL,
                    true,
                    CompactionRateLimitOptions.DEFAULT_RATE_LIMIT_MBPS,
                    RuntimeProfile.STANDARD.coldIoMode().configName(),
                    RuntimeProfile.STANDARD.coldFadviseMode().configName(),
                    RuntimeProfile.STANDARD.compactionThreshold(),
                    RuntimeProfile.STANDARD.tombstoneCompactionRatio(),
                    RuntimeProfile.STANDARD.tombstoneCompactionMinCount(),
                    RuntimeProfile.STANDARD.compactionRateMode().configName(),
                    RuntimeProfile.STANDARD.coldPendingThresholdBytes());
        }

        public Storage(
                String dataDir,
                String walDir,
                String coldDir,
                String migrationDir,
                String snapshotDir,
                int maxRetainedSnapshots,
                int sstableFormatVersion,
                String sstableCompression,
                int sstableRestartInterval) {
            this(dataDir, walDir, coldDir, migrationDir, snapshotDir, maxRetainedSnapshots,
                    sstableFormatVersion, sstableCompression, sstableRestartInterval, true,
                    CompactionRateLimitOptions.DEFAULT_RATE_LIMIT_MBPS,
                    RuntimeProfile.STANDARD.coldIoMode().configName(),
                    RuntimeProfile.STANDARD.coldFadviseMode().configName(),
                    RuntimeProfile.STANDARD.compactionThreshold(),
                    RuntimeProfile.STANDARD.tombstoneCompactionRatio(),
                    RuntimeProfile.STANDARD.tombstoneCompactionMinCount(),
                    RuntimeProfile.STANDARD.compactionRateMode().configName(),
                    RuntimeProfile.STANDARD.coldPendingThresholdBytes());
        }

        public Storage(
                String dataDir,
                String walDir,
                String coldDir,
                String migrationDir,
                String snapshotDir,
                int maxRetainedSnapshots,
                int sstableFormatVersion,
                String sstableCompression,
                int sstableRestartInterval,
                boolean coldZeroCopy) {
            this(dataDir, walDir, coldDir, migrationDir, snapshotDir, maxRetainedSnapshots,
                    sstableFormatVersion, sstableCompression, sstableRestartInterval, coldZeroCopy,
                    CompactionRateLimitOptions.DEFAULT_RATE_LIMIT_MBPS,
                    RuntimeProfile.STANDARD.coldIoMode().configName(),
                    RuntimeProfile.STANDARD.coldFadviseMode().configName(),
                    RuntimeProfile.STANDARD.compactionThreshold(),
                    RuntimeProfile.STANDARD.tombstoneCompactionRatio(),
                    RuntimeProfile.STANDARD.tombstoneCompactionMinCount(),
                    RuntimeProfile.STANDARD.compactionRateMode().configName(),
                    RuntimeProfile.STANDARD.coldPendingThresholdBytes());
        }

        public Storage(
                String dataDir,
                String walDir,
                String coldDir,
                String migrationDir,
                String snapshotDir,
                int maxRetainedSnapshots,
                int sstableFormatVersion,
                String sstableCompression,
                int sstableRestartInterval,
                boolean coldZeroCopy,
                double compactionRateLimitMbps) {
            this(dataDir, walDir, coldDir, migrationDir, snapshotDir, maxRetainedSnapshots,
                    sstableFormatVersion, sstableCompression, sstableRestartInterval, coldZeroCopy,
                    compactionRateLimitMbps,
                    RuntimeProfile.STANDARD.coldIoMode().configName(),
                    RuntimeProfile.STANDARD.coldFadviseMode().configName(),
                    RuntimeProfile.STANDARD.compactionThreshold(),
                    RuntimeProfile.STANDARD.tombstoneCompactionRatio(),
                    RuntimeProfile.STANDARD.tombstoneCompactionMinCount(),
                    compactionRateLimitMbps > 0.0
                            ? CompactionRateLimitOptions.CompactionRateMode.STATIC.configName()
                            : RuntimeProfile.STANDARD.compactionRateMode().configName(),
                    RuntimeProfile.STANDARD.coldPendingThresholdBytes());
        }

        public SstableFormatOptions sstableFormatOptions() {
            byte comp = SstableFormatOptions.parseCompression(
                    sstableCompression == null ? "lz4" : sstableCompression);
            return SstableFormatOptions.of(sstableFormatVersion, comp, sstableRestartInterval);
        }

        public static Storage defaults() {
            return ofDataDir("./data", RuntimeProfile.STANDARD);
        }

        public static Storage ofDataDir(String dataDir) {
            return ofDataDir(dataDir, RuntimeProfile.STANDARD);
        }

        public static Storage ofDataDir(String dataDir, RuntimeProfile profile) {
            RuntimeProfile effective = profile == null ? RuntimeProfile.STANDARD : profile;
            String base = (dataDir == null || dataDir.isBlank()) ? "./data" : dataDir;
            Path root = Path.of(base);
            return new Storage(
                    base,
                    root.resolve("wal").toString(),
                    root.resolve("cold").toString(),
                    root.resolve("migration").toString(),
                    root.resolve("snapshots").toString(),
                    ConsistentSnapshotManager.DEFAULT_MAX_RETAINED_SNAPSHOTS,
                    SstableFormatOptions.FORMAT_V2,
                    SstableFormatOptions.compressionName(SstableFormatOptions.COMPRESSION_LZ4),
                    SstableFormatOptions.DEFAULT_RESTART_INTERVAL,
                    true,
                    CompactionRateLimitOptions.DEFAULT_RATE_LIMIT_MBPS,
                    effective.coldIoMode().configName(),
                    effective.coldFadviseMode().configName(),
                    effective.compactionThreshold(),
                    effective.tombstoneCompactionRatio(),
                    effective.tombstoneCompactionMinCount(),
                    effective.compactionRateMode().configName(),
                    effective.coldPendingThresholdBytes());
        }
    }

    public record Vector(String indexDir, int maxLevel, long checkpointIntervalMillis) {
        public static Vector defaults() {
            return new Vector(Path.of("./data", "vector").toString(), 6, 60_000L);
        }
    }

    public record Observability(int managementPort, long slowLogThresholdMicros, int slowLogMaxLen) {
        public static Observability defaults() {
            return new Observability(9100, 10_000L, 128);
        }
    }

    public static TieringConfig defaults() {
        return defaults(RuntimeProfile.STANDARD);
    }

    public static TieringConfig defaults(RuntimeProfile profile) {
        RuntimeProfile effective = profile == null ? RuntimeProfile.STANDARD : profile;
        int defaultBlockCacheCapacity = CachePolicy.ofBytes(effective.blockCacheMaxBytes()).capacity();
        return new TieringConfig(
                new Server("0.0.0.0", 6379),
                new Workers(effective.workerShardCount(), 1, 2),
                new Memory(effective.memoryLimitBytes()),
                new Wal("EVERY_SEC", effective.walMaxSegmentBytes(), effective.walShards(),
                        "auto", true, 64, Wal.Archive.disabled()),
                new Cache(defaultBlockCacheCapacity, 1000, 1000, 1024, 500, 60_000, 1024,
                        "sampled-lfu", 16, effective.blockCacheMaxBytes()),
                new Tiering(0.70, 0.85, 0.95, 1000, 5000),
                new Gc(4096, 4, 64L << 20),
                new Txn(60, 300),
                Storage.ofDataDir("./data", effective),
                Vector.defaults(),
                Observability.defaults());
    }

    /** 启动前置校验：拒绝明显非法的监听地址、端口、线程、TLS、水位、内存、WAL 与向量层级配置（v6.5.2 P1-10 + v7.4.0 P0-03）。 */
    public void validate() {
        if (server == null) {
            throw new IllegalArgumentException("server configuration must not be null");
        }
        validateHostLiteral(server.host(), "server.host");
        if (server.port() < 0 || server.port() > 65535) {
            throw new IllegalArgumentException(
                    "server.port must be in [0, 65535], got: " + server.port());
        }
        if (server.maxClients() < 1) {
            throw new IllegalArgumentException("server.max-clients must be >= 1");
        }
        if (server.timeoutSeconds() < 0) {
            throw new IllegalArgumentException("server.timeout-seconds must be >= 0");
        }
        if (server.tls() != null && server.tls().enabled()) {
            if (server.tls().certPath() == null || server.tls().certPath().isBlank()
                    || server.tls().keyPath() == null || server.tls().keyPath().isBlank()) {
                throw new IllegalArgumentException(
                        "server.tls.cert-path and server.tls.key-path required when server.tls.enabled=true");
            }
            if (server.tls().requireClientAuth()
                    && (server.tls().caPath() == null || server.tls().caPath().isBlank())) {
                throw new IllegalArgumentException(
                        "server.tls.ca-path required when server.tls.require-client-auth=true");
            }
        }
        if (workers == null || workers.shardCount() < 1
                || workers.flushWorkers() < 1 || workers.migrationWorkers() < 1) {
            throw new IllegalArgumentException("workers shard/flush/migration counts must all be >= 1");
        }
        if (observability != null
                && (observability.managementPort() < 0 || observability.managementPort() > 65535)) {
            throw new IllegalArgumentException(
                    "observability.management-port must be in [0, 65535], got: " + observability.managementPort());
        }
        if (memory.maxBytes() <= 0) {
            throw new IllegalArgumentException("memory.limit must be positive");
        }
        MemoryAutopilotMode.parse(memory.autopilotMode());
        if (wal.maxSegmentBytes() <= 0) {
            throw new IllegalArgumentException("wal.max-segment-bytes must be positive");
        }
        try {
            WALConfig.FsyncPolicy.valueOf(wal.fsyncPolicy().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid wal.fsync-policy: " + wal.fsyncPolicy(), e);
        }
        if (wal.shardCount() < 1 || wal.shardCount() > WALConfig.MAX_SHARDS
                || (wal.shardCount() & (wal.shardCount() - 1)) != 0) {
            throw new IllegalArgumentException(
                    "wal.shards must be a power of two in [1, " + WALConfig.MAX_SHARDS + "], got: " + wal.shardCount());
        }
        try {
            WALConfig.IoMode.parse(wal.ioMode());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("invalid wal.io-mode: " + wal.ioMode(), e);
        }
        if (wal.batchMaxEntries() < 1) {
            throw new IllegalArgumentException("wal.batch-max-entries must be >= 1");
        }
        if (wal.archive() != null && wal.archive().enabled()) {
            String archiveBackend = wal.archive().backend() == null
                    ? "local"
                    : wal.archive().backend().trim().toLowerCase(Locale.ROOT);
            if ("local".equals(archiveBackend)) {
                if (wal.archive().localDir() == null || wal.archive().localDir().isBlank()) {
                    throw new IllegalArgumentException(
                            "wal.archive.local-dir required when wal.archive.backend=local");
                }
            } else if ("s3".equals(archiveBackend)) {
                Wal.Archive.S3 s3 = wal.archive().s3();
                if (s3 == null || s3.endpoint() == null || s3.endpoint().isBlank()
                        || s3.bucket() == null || s3.bucket().isBlank()) {
                    throw new IllegalArgumentException(
                            "wal.archive.s3.endpoint and wal.archive.s3.bucket required when wal.archive.backend=s3");
                }
                if (s3.accessKey() == null || s3.accessKey().isBlank()
                        || s3.secretKey() == null || s3.secretKey().isBlank()) {
                    throw new IllegalArgumentException(
                            "wal.archive.s3 access-key/secret-key (or TIERING_ARCHIVE_S3_ACCESS_KEY/"
                                    + "TIERING_ARCHIVE_S3_SECRET_KEY) required when wal.archive.backend=s3");
                }
            } else {
                throw new IllegalArgumentException("invalid wal.archive.backend: " + wal.archive().backend());
            }
            if (wal.archive().pollIntervalMillis() < 100L) {
                throw new IllegalArgumentException("wal.archive.poll-interval-ms must be >= 100");
            }
        }
        if (tiering.lowWatermark() <= 0
                || tiering.lowWatermark() >= tiering.highWatermark()
                || tiering.highWatermark() >= tiering.criticalWatermark()
                || tiering.criticalWatermark() > 1.0) {
            throw new IllegalArgumentException("tiering watermarks must satisfy 0 < low < high < critical <= 1.0");
        }
        if (vector.maxLevel() < 1) {
            throw new IllegalArgumentException("vector.max-level must be >= 1");
        }
        if (cache.blockCacheCapacity() < 1 || cache.maxHotKeys() < 1
                || cache.maxEvictionsPerCycle() < 1 || cache.evictionSamples() < 1) {
            throw new IllegalArgumentException("cache capacities must be >= 1");
        }
        if (cache.blockCacheMaxBytes() < 0L) {
            throw new IllegalArgumentException(
                    "cache.block-cache-max-bytes must be >= 0, got: " + cache.blockCacheMaxBytes());
        }
        String policy = cache.evictionPolicy() == null
                ? ""
                : cache.evictionPolicy().trim().toLowerCase(Locale.ROOT);
        if (!policy.equals("sampled-lfu") && !policy.equals("lfu")
                && !policy.equals("segment-lfu") && !policy.equals("arc")) {
            throw new IllegalArgumentException("invalid cache.eviction-policy: " + cache.evictionPolicy());
        }
        if (storage != null) {
            storage.sstableFormatOptions();
            CompactionRateLimitOptions.validateMbps(storage.compactionRateLimitMbps());
            ColdIoOptions.ColdIoMode.parse(storage.coldIoMode());
            ColdIoOptions.ColdFadviseMode.parse(storage.coldFadvise());
            if (storage.compactionThreshold() < MIN_COMPACTION_THRESHOLD
                    || storage.compactionThreshold() > MAX_COMPACTION_THRESHOLD) {
                throw new IllegalArgumentException(
                        "storage.compaction-threshold must be in [" + MIN_COMPACTION_THRESHOLD + ", "
                                + MAX_COMPACTION_THRESHOLD + "], got: " + storage.compactionThreshold());
            }
            if (!Double.isFinite(storage.tombstoneCompactionRatio())
                    || storage.tombstoneCompactionRatio() < 0.0
                    || storage.tombstoneCompactionRatio() > 1.0) {
                throw new IllegalArgumentException(
                        "storage.tombstone-compaction-ratio must be in [0.0, 1.0], got: "
                                + storage.tombstoneCompactionRatio());
            }
            if (storage.tombstoneCompactionMinCount() < 1L) {
                throw new IllegalArgumentException(
                        "storage.tombstone-compaction-min-count must be >= 1, got: "
                                + storage.tombstoneCompactionMinCount());
            }
            CompactionRateLimitOptions.CompactionRateMode.parse(storage.compactionRateMode());
            if (storage.coldPendingThresholdBytes() <= 0L) {
                throw new IllegalArgumentException(
                        "storage.cold-pending-threshold-bytes must be positive, got: "
                                + storage.coldPendingThresholdBytes());
            }
        }
    }

    /**
     * 可选路径加载（用于未显式传入 {@code --config} 时的默认路径探测，v6.5.1 P0-12）：
     * 仅在默认文件不存在时回退 {@link #defaults()}（并尊重 {@code TIERING_PASSWORD} 环境变量）；
     * 一旦文件存在，则走严格 Fail-Closed 加载路径。
     */
    public static TieringConfig loadOptional(Path defaultPath) {
        return loadOptional(defaultPath, RuntimeProfile.STANDARD);
    }

    /** 带 {@link RuntimeProfile} 预设的可选路径加载（Stage 3 / ADR-0405）。 */
    public static TieringConfig loadOptional(Path defaultPath, RuntimeProfile profile) {
        return loadOptional(defaultPath, profile, System::getProperty, System::getenv);
    }

    public static TieringConfig loadOptional(
            Path defaultPath,
            RuntimeProfile profile,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        return loadOptionalWithMetadata(defaultPath, profile, propLookup, envLookup).config();
    }

    /** 可选路径加载并保留字段显式配置元数据（供 Autopilot 严守 7 级优先级，ADR-0407）。 */
    public static LoadedConfig loadOptionalWithMetadata(
            Path defaultPath,
            RuntimeProfile profile,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        if (defaultPath == null || !Files.exists(defaultPath)) {
            return defaultsWithEnvMetadata(profile, propLookup, envLookup);
        }
        return loadWithMetadata(defaultPath, profile, propLookup, envLookup);
    }

    private static LoadedConfig defaultsWithEnvMetadata(
            RuntimeProfile profile,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        RuntimeProfile effective = profile == null ? RuntimeProfile.STANDARD : profile;
        TieringConfig base = defaults(effective);
        Server srv = base.server();
        String envPass = envLookup == null ? null : envLookup.apply("TIERING_PASSWORD");
        boolean fastCmd = RespDecoder.resolveFastCommandEnabled(
                null, srv.respFastCommand(), propLookup, envLookup);
        Server resolvedServer = new Server(
                srv.host(), srv.port(), srv.maxClients(), srv.timeoutSeconds(),
                (envPass == null || envPass.isBlank()) ? srv.password() : envPass,
                srv.tls(), fastCmd);
        SstableFormatOptions sstOpts = resolveSstableFormatFromEnv(propLookup, envLookup);
        Storage st = base.storage();
        boolean coldZeroCopy = ColdReadOptions.resolveColdZeroCopyEnabled(
                null, st.coldZeroCopy(), propLookup, envLookup);
        double compactionRateLimitMbps = CompactionRateLimitOptions.resolveMbps(
                null, st.compactionRateLimitMbps(), propLookup, envLookup);
        ColdIoOptions.ColdIoMode coldIoMode = ColdIoOptions.resolveIoMode(
                null, null, effective.coldIoMode(), propLookup, envLookup);
        boolean coldFadviseExplicit = firstNonBlank(
                propLookup == null ? null : propLookup.apply(ColdIoOptions.SYSPROP_COLD_FADVISE),
                envLookup == null ? null : envLookup.apply(ColdIoOptions.ENV_COLD_FADVISE)) != null;
        ColdIoOptions.ColdFadviseMode coldFadviseMode = ColdIoOptions.resolveFadviseMode(
                null, null, effective.coldFadviseMode(), propLookup, envLookup);
        int compactionThreshold = resolveCompactionThresholdOverride(
                null, st.compactionThreshold(), propLookup, envLookup);
        double tombstoneRatio = resolveTombstoneRatioOverride(
                null, st.tombstoneCompactionRatio(), propLookup, envLookup);
        long tombstoneMinCount = resolveTombstoneMinCountOverride(
                null, st.tombstoneCompactionMinCount(), propLookup, envLookup);
        CompactionRateLimitOptions.CompactionRateMode compactionRateMode = CompactionRateLimitOptions.resolveMode(
                null, null, effective.compactionRateMode(), compactionRateLimitMbps, propLookup, envLookup);
        boolean memoryLimitExplicit = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_MEMORY_LIMIT),
                envLookup == null ? null : envLookup.apply(ENV_MEMORY_LIMIT)) != null;
        long resolvedMemoryLimit = resolveMemoryLimitOverride(
                null, base.memory().maxBytes(), propLookup, envLookup);
        MemoryAutopilotMode autopilotMode = MemoryAutopilotMode.resolve(
                null, base.memory().autopilotMode(), propLookup, envLookup);
        boolean blockCacheMaxExplicit = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_BLOCK_CACHE_MAX_BYTES),
                envLookup == null ? null : envLookup.apply(ENV_BLOCK_CACHE_MAX_BYTES)) != null;
        long blockCacheMaxBytes = resolveBlockCacheMaxBytesOverride(
                null, base.cache().blockCacheMaxBytes(), propLookup, envLookup);
        Cache c = base.cache();
        int blockCacheCap = blockCacheMaxExplicit && blockCacheMaxBytes > 0L
                ? Math.max(c.blockCacheCapacity(), CachePolicy.ofBytes(blockCacheMaxBytes).capacity())
                : c.blockCacheCapacity();
        Cache resolvedCache = new Cache(
                blockCacheCap, c.hotKeyWindowMillis(), c.hotKeyThreshold(),
                c.maxHotKeys(), c.hotKeyCacheTtlMillis(), c.evictionDecayIntervalMillis(),
                c.maxEvictionsPerCycle(), c.evictionPolicy(), c.evictionSamples(),
                blockCacheMaxBytes);
        Storage resolvedStorage = new Storage(
                st.dataDir(), st.walDir(), st.coldDir(), st.migrationDir(),
                st.snapshotDir(), st.maxRetainedSnapshots(),
                sstOpts.formatVersion(),
                SstableFormatOptions.compressionName(sstOpts.compression()),
                sstOpts.restartInterval(),
                coldZeroCopy,
                compactionRateLimitMbps,
                coldIoMode.configName(),
                coldFadviseMode.configName(),
                compactionThreshold,
                tombstoneRatio,
                tombstoneMinCount,
                compactionRateMode.configName(),
                st.coldPendingThresholdBytes());
        TieringConfig cfg = new TieringConfig(
                resolvedServer,
                base.workers(), new Memory(resolvedMemoryLimit, autopilotMode.configName()),
                base.wal(), resolvedCache,
                base.tiering(), base.gc(), base.txn(), resolvedStorage, base.vector(), base.observability());
        ExplicitOverrides explicit = new ExplicitOverrides(
                memoryLimitExplicit, blockCacheMaxExplicit, false,
                false, false, false, false, coldFadviseExplicit, false);
        return new LoadedConfig(cfg, explicit);
    }

    /**
     * 加载显式指定的配置文件（v6.5.1 P0-12 Fail-Closed）：
     * <ul>
     *   <li>仅当 {@code path == null} 时回退 {@link #defaults()}（尊重 {@code TIERING_PASSWORD}）；</li>
     *   <li>只要显式传入路径且文件不存在、不可读、非普通文件或 YAML 语法/类型错误，立即抛异常拒绝启动，绝不静默降级为无口令默认配置。</li>
     * </ul>
     */
    public static TieringConfig load(Path path) {
        return load(path, RuntimeProfile.STANDARD);
    }

    /** 带 {@link RuntimeProfile} 预设的显式配置文件加载（YAML 显式键压过 Profile，JVM -D / ENV 压过 YAML）。 */
    public static TieringConfig load(Path path, RuntimeProfile profile) {
        return load(path, profile, System::getProperty, System::getenv);
    }

    public static TieringConfig load(
            Path path,
            RuntimeProfile profile,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        return loadWithMetadata(path, profile, propLookup, envLookup).config();
    }

    /** 显式加载 YAML 并返回哪些可调字段被 -D / ENV / YAML 显式声明（纯函数、零 cgroup 读取，ADR-0407）。 */
    @SuppressWarnings("unchecked")
    public static LoadedConfig loadWithMetadata(
            Path path,
            RuntimeProfile profile,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        RuntimeProfile effectiveProfile = profile == null ? RuntimeProfile.STANDARD : profile;
        if (path == null) {
            return defaultsWithEnvMetadata(effectiveProfile, propLookup, envLookup);
        }
        if (!Files.exists(path) || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalStateException(
                    "failed to load configuration file '" + path + "': file does not exist or is not readable");
        }
        String rawYaml;
        try {
            rawYaml = Files.readString(path);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "failed to read configuration file '" + path + "': " + e.getMessage(), e);
        }
        Object parsed;
        try {
            parsed = new Yaml().load(rawYaml);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "failed to parse YAML configuration '" + path + "': " + e.getMessage(), e);
        }
        TieringConfig base = defaults(effectiveProfile);
        if (parsed == null) {
            return defaultsWithEnvMetadata(effectiveProfile, propLookup, envLookup);
        }
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            throw new IllegalArgumentException(
                    "invalid YAML configuration '" + path + "': expected top-level mapping");
        }
        Map<String, Object> root = (Map<String, Object>) rawMap;
        Map<String, Object> server = map(root.get("server"), "server");
        Map<String, Object> serverTls = map(server.get("tls"), "server.tls");
        Map<String, Object> workers = map(root.get("worker"), "worker");
        Map<String, Object> memory = map(root.get("memory"), "memory");
        Map<String, Object> wal = map(root.get("wal"), "wal");
        Map<String, Object> cache = map(root.get("cache"), "cache");
        Map<String, Object> tiering = map(root.get("tiering"), "tiering");
        Map<String, Object> gc = map(root.get("gc"), "gc");
        Map<String, Object> txn = map(root.get("txn"), "txn");
        Map<String, Object> storage = map(root.get("storage"), "storage");
        Map<String, Object> vector = map(root.get("vector"), "vector");
        Map<String, Object> obs = map(root.get("observability"), "observability");

        String password = str(server.get("password"), null);
        if (password == null || password.isBlank()) {
            String envPass = envLookup == null ? null : envLookup.apply("TIERING_PASSWORD");
            if (envPass != null && !envPass.isBlank()) {
                password = envPass;
            }
        }

        String dataDir = str(storage.get("data-dir"), base.storage().dataDir());
        Storage defaultPaths = Storage.ofDataDir(dataDir, effectiveProfile);
        Integer yamlFormatVer = parseOptionalFormatVersion(storage.get("sstable-format-version"));
        String yamlComp = str(storage.get("sstable-compression"), null);
        Integer yamlRestart = storage.get("sstable-restart-interval") == null
                ? null
                : num(storage.get("sstable-restart-interval"), SstableFormatOptions.DEFAULT_RESTART_INTERVAL,
                        "storage.sstable-restart-interval");
        // ADR-0397 红线 1：JVM -D > ENV > YAML > 默认值，保障容器紧急回退开关压过默认 YAML
        String overrideFormat = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SstableFormatOptions.SYSPROP_FORMAT),
                envLookup == null ? null : envLookup.apply(SstableFormatOptions.ENV_FORMAT));
        int resolvedSstFormat = overrideFormat != null
                ? SstableFormatOptions.parseFormatVersion(overrideFormat)
                : (yamlFormatVer != null ? yamlFormatVer : defaultPaths.sstableFormatVersion());
        String overrideComp = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SstableFormatOptions.SYSPROP_COMPRESSION),
                envLookup == null ? null : envLookup.apply(SstableFormatOptions.ENV_COMPRESSION));
        String resolvedSstComp = overrideComp != null
                ? overrideComp.trim().toLowerCase(Locale.ROOT)
                : (yamlComp != null ? yamlComp.trim().toLowerCase(Locale.ROOT) : defaultPaths.sstableCompression());
        if (resolvedSstFormat == SstableFormatOptions.FORMAT_V1 && overrideComp == null && yamlComp == null) {
            resolvedSstComp = SstableFormatOptions.compressionName(SstableFormatOptions.COMPRESSION_NONE);
        }
        String overrideRestart = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SstableFormatOptions.SYSPROP_RESTART_INTERVAL),
                envLookup == null ? null : envLookup.apply(SstableFormatOptions.ENV_RESTART_INTERVAL));
        int resolvedSstRestart = overrideRestart != null
                ? SstableFormatOptions.parseRestartInterval(overrideRestart)
                : (yamlRestart != null ? yamlRestart : defaultPaths.sstableRestartInterval());

        Boolean yamlColdZeroCopy = storage.get("cold-zero-copy") == null
                ? null
                : bool(storage.get("cold-zero-copy"), defaultPaths.coldZeroCopy(),
                        "storage.cold-zero-copy");
        boolean resolvedColdZeroCopy = ColdReadOptions.resolveColdZeroCopyEnabled(
                null, yamlColdZeroCopy, propLookup, envLookup);
        Double yamlCompactionRate = storage.get("compaction-rate-limit-mbps") == null
                ? null
                : dbl(storage.get("compaction-rate-limit-mbps"), defaultPaths.compactionRateLimitMbps(),
                        "storage.compaction-rate-limit-mbps");
        double resolvedCompactionRate = CompactionRateLimitOptions.resolveMbps(
                null, yamlCompactionRate, propLookup, envLookup);

        String yamlColdIoMode = str(storage.get("cold-io-mode"), null);
        ColdIoOptions.ColdIoMode resolvedColdIoMode = ColdIoOptions.resolveIoMode(
                null, yamlColdIoMode, effectiveProfile.coldIoMode(), propLookup, envLookup);
        String yamlColdFadvise = str(storage.get("cold-fadvise"), null);
        ColdIoOptions.ColdFadviseMode resolvedColdFadvise = ColdIoOptions.resolveFadviseMode(
                null, yamlColdFadvise, effectiveProfile.coldFadviseMode(), propLookup, envLookup);

        Integer yamlCompactionThreshold = storage.get("compaction-threshold") == null
                ? null
                : num(storage.get("compaction-threshold"), defaultPaths.compactionThreshold(),
                        "storage.compaction-threshold");
        int resolvedCompactionThreshold = resolveCompactionThresholdOverride(
                yamlCompactionThreshold, defaultPaths.compactionThreshold(), propLookup, envLookup);

        Double yamlTombstoneRatio = storage.get("tombstone-compaction-ratio") == null
                ? null
                : dbl(storage.get("tombstone-compaction-ratio"), defaultPaths.tombstoneCompactionRatio(),
                        "storage.tombstone-compaction-ratio");
        double resolvedTombstoneRatio = resolveTombstoneRatioOverride(
                yamlTombstoneRatio, defaultPaths.tombstoneCompactionRatio(), propLookup, envLookup);

        Long yamlTombstoneMinCount = storage.get("tombstone-compaction-min-count") == null
                ? null
                : num(storage.get("tombstone-compaction-min-count"), defaultPaths.tombstoneCompactionMinCount(),
                        "storage.tombstone-compaction-min-count");
        long resolvedTombstoneMinCount = resolveTombstoneMinCountOverride(
                yamlTombstoneMinCount, defaultPaths.tombstoneCompactionMinCount(), propLookup, envLookup);

        String yamlCompactionRateMode = str(storage.get("compaction-rate-mode"), null);
        CompactionRateLimitOptions.CompactionRateMode resolvedCompactionRateMode =
                CompactionRateLimitOptions.resolveMode(
                        null, yamlCompactionRateMode, effectiveProfile.compactionRateMode(),
                        resolvedCompactionRate, propLookup, envLookup);

        long resolvedColdPendingThresholdBytes = num(
                storage.get("cold-pending-threshold-bytes"),
                defaultPaths.coldPendingThresholdBytes(),
                "storage.cold-pending-threshold-bytes");

        Storage resolvedStorage = new Storage(
                dataDir,
                str(storage.get("wal-dir"), defaultPaths.walDir()),
                str(storage.get("cold-dir"), defaultPaths.coldDir()),
                str(storage.get("migration-dir"), defaultPaths.migrationDir()),
                str(storage.get("snapshot-dir"), defaultPaths.snapshotDir()),
                num(storage.get("max-retained-snapshots"), defaultPaths.maxRetainedSnapshots(),
                        "storage.max-retained-snapshots"),
                resolvedSstFormat,
                resolvedSstComp,
                resolvedSstRestart,
                resolvedColdZeroCopy,
                resolvedCompactionRate,
                resolvedColdIoMode.configName(),
                resolvedColdFadvise.configName(),
                resolvedCompactionThreshold,
                resolvedTombstoneRatio,
                resolvedTombstoneMinCount,
                resolvedCompactionRateMode.configName(),
                resolvedColdPendingThresholdBytes);
        Vector resolvedVector = new Vector(
                str(vector.get("index-dir"), Path.of(dataDir, "vector").toString()),
                num(vector.get("max-level"), base.vector().maxLevel(), "vector.max-level"),
                num(vector.get("checkpoint-interval-ms"), base.vector().checkpointIntervalMillis(),
                        "vector.checkpoint-interval-ms"));

        Map<String, Object> walArchive = map(wal.get("archive"), "wal.archive");
        boolean archiveEnabled = bool(walArchive.get("enabled"), base.wal().archive().enabled(),
                "wal.archive.enabled");
        String archiveBackend = str(walArchive.get("backend"), "local").trim().toLowerCase(Locale.ROOT);
        boolean archiveSnapshots = bool(walArchive.get("archive-snapshots"), true,
                "wal.archive.archive-snapshots");
        Map<String, Object> archiveS3Map = map(walArchive.get("s3"), "wal.archive.s3");
        String s3AccessKey = str(archiveS3Map.get("access-key"), null);
        if (s3AccessKey == null || s3AccessKey.isBlank()) {
            s3AccessKey = envLookup == null ? null : envLookup.apply("TIERING_ARCHIVE_S3_ACCESS_KEY");
        }
        String s3SecretKey = str(archiveS3Map.get("secret-key"), null);
        if (s3SecretKey == null || s3SecretKey.isBlank()) {
            s3SecretKey = envLookup == null ? null : envLookup.apply("TIERING_ARCHIVE_S3_SECRET_KEY");
        }
        Wal.Archive.S3 resolvedS3 = new Wal.Archive.S3(
                str(archiveS3Map.get("endpoint"), null),
                str(archiveS3Map.get("region"), "us-east-1"),
                str(archiveS3Map.get("bucket"), null),
                str(archiveS3Map.get("prefix"), ""),
                s3AccessKey,
                s3SecretKey,
                bool(archiveS3Map.get("path-style"), true, "wal.archive.s3.path-style"),
                bool(archiveS3Map.get("auto-create-bucket"), true, "wal.archive.s3.auto-create-bucket"));
        Wal.Archive resolvedArchive = new Wal.Archive(
                archiveEnabled,
                archiveBackend,
                str(walArchive.get("local-dir"),
                        archiveEnabled && "local".equals(archiveBackend)
                                ? Path.of(dataDir, "archive").toString()
                                : null),
                num(walArchive.get("poll-interval-ms"), base.wal().archive().pollIntervalMillis(),
                        "wal.archive.poll-interval-ms"),
                num(walArchive.get("timeout-seconds"), base.wal().archive().timeoutSeconds(),
                        "wal.archive.timeout-seconds"),
                archiveSnapshots,
                resolvedS3);

        Boolean yamlFastCmd = server.get("resp-fast-command") == null
                ? null
                : bool(server.get("resp-fast-command"), base.server().respFastCommand(),
                        "server.resp-fast-command");
        boolean resolvedFastCmd = RespDecoder.resolveFastCommandEnabled(
                null, yamlFastCmd, propLookup, envLookup);

        Long yamlMemoryLimit = memory.get("limit") == null
                ? null
                : num(memory.get("limit"), base.memory().maxBytes(), "memory.limit");
        boolean memoryLimitExplicit = yamlMemoryLimit != null || firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_MEMORY_LIMIT),
                envLookup == null ? null : envLookup.apply(ENV_MEMORY_LIMIT)) != null;
        long resolvedMemoryLimit = resolveMemoryLimitOverride(
                yamlMemoryLimit, base.memory().maxBytes(), propLookup, envLookup);
        String yamlAutopilot = str(memory.get("autopilot"), null);
        MemoryAutopilotMode resolvedAutopilotMode = MemoryAutopilotMode.resolve(
                null, yamlAutopilot, propLookup, envLookup);

        Long yamlBlockCacheMaxBytes = cache.get("block-cache-max-bytes") == null
                ? null
                : num(cache.get("block-cache-max-bytes"), base.cache().blockCacheMaxBytes(),
                        "cache.block-cache-max-bytes");
        boolean blockCacheMaxExplicit = yamlBlockCacheMaxBytes != null || firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_BLOCK_CACHE_MAX_BYTES),
                envLookup == null ? null : envLookup.apply(ENV_BLOCK_CACHE_MAX_BYTES)) != null;
        long resolvedBlockCacheMaxBytes = resolveBlockCacheMaxBytesOverride(
                yamlBlockCacheMaxBytes, base.cache().blockCacheMaxBytes(), propLookup, envLookup);

        boolean blockCacheCapExplicit = cache.get("block-size") != null;
        int resolvedBlockCacheCap = blockCacheCapExplicit
                ? num(cache.get("block-size"), base.cache().blockCacheCapacity(), "cache.block-size")
                : (blockCacheMaxExplicit && resolvedBlockCacheMaxBytes > 0L
                        ? CachePolicy.ofBytes(resolvedBlockCacheMaxBytes).capacity()
                        : base.cache().blockCacheCapacity());

        boolean coldFadviseExplicit = yamlColdFadvise != null || firstNonBlank(
                propLookup == null ? null : propLookup.apply(ColdIoOptions.SYSPROP_COLD_FADVISE),
                envLookup == null ? null : envLookup.apply(ColdIoOptions.ENV_COLD_FADVISE)) != null;

        TieringConfig resolvedConfig = new TieringConfig(
                new Server(
                        str(server.get("host"), base.server().host()),
                        num(server.get("port"), base.server().port(), "server.port"),
                        num(server.get("max-clients"), base.server().maxClients(), "server.max-clients"),
                        num(server.get("timeout-seconds"), base.server().timeoutSeconds(), "server.timeout-seconds"),
                        password,
                        new Server.Tls(
                                bool(serverTls.get("enabled"), base.server().tls().enabled(), "server.tls.enabled"),
                                str(serverTls.get("cert-path"), base.server().tls().certPath()),
                                str(serverTls.get("key-path"), base.server().tls().keyPath()),
                                str(serverTls.get("ca-path"), base.server().tls().caPath()),
                                bool(serverTls.get("require-client-auth"), base.server().tls().requireClientAuth(),
                                        "server.tls.require-client-auth")),
                        resolvedFastCmd),
                new Workers(num(workers.get("shard-count"), base.workers().shardCount(), "worker.shard-count"),
                        num(workers.get("flush-workers"), base.workers().flushWorkers(), "worker.flush-workers"),
                        num(workers.get("migration-workers"), base.workers().migrationWorkers(),
                                "worker.migration-workers")),
                new Memory(resolvedMemoryLimit, resolvedAutopilotMode.configName()),
                new Wal(str(wal.get("fsync-policy"), base.wal().fsyncPolicy()),
                        num(wal.get("max-segment-bytes"), base.wal().maxSegmentBytes(), "wal.max-segment-bytes"),
                        num(wal.get("shards"), base.wal().shardCount(), "wal.shards"),
                        str(wal.get("io-mode"), base.wal().ioMode()),
                        bool(wal.get("preallocate"), base.wal().preallocate(), "wal.preallocate"),
                        num(wal.get("batch-max-entries"), base.wal().batchMaxEntries(), "wal.batch-max-entries"),
                        resolvedArchive),
                new Cache(resolvedBlockCacheCap,
                        num(cache.get("hotkey-window-ms"), base.cache().hotKeyWindowMillis(),
                                "cache.hotkey-window-ms"),
                        num(cache.get("hotkey-threshold"), base.cache().hotKeyThreshold(),
                                "cache.hotkey-threshold"),
                        num(cache.get("max-hot-keys"), base.cache().maxHotKeys(), "cache.max-hot-keys"),
                        num(cache.get("hotkey-cache-ttl-ms"), base.cache().hotKeyCacheTtlMillis(),
                                "cache.hotkey-cache-ttl-ms"),
                        num(cache.get("eviction-decay-interval-ms"), base.cache().evictionDecayIntervalMillis(),
                                "cache.eviction-decay-interval-ms"),
                        num(cache.get("max-evictions-per-cycle"), base.cache().maxEvictionsPerCycle(),
                                "cache.max-evictions-per-cycle"),
                        str(cache.get("eviction-policy"), base.cache().evictionPolicy()),
                        num(cache.get("eviction-samples"), base.cache().evictionSamples(),
                                "cache.eviction-samples"),
                        resolvedBlockCacheMaxBytes),
                new Tiering(dbl(tiering.get("low-watermark"), base.tiering().lowWatermark(),
                                "tiering.low-watermark"),
                        dbl(tiering.get("high-watermark"), base.tiering().highWatermark(),
                                "tiering.high-watermark"),
                        dbl(tiering.get("critical-watermark"), base.tiering().criticalWatermark(),
                                "tiering.critical-watermark"),
                        num(tiering.get("backpressure-timeout-ms"), base.tiering().backpressureTimeoutMillis(),
                                "tiering.backpressure-timeout-ms"),
                        num(tiering.get("drain-timeout-ms"), base.tiering().drainTimeoutMillis(),
                                "tiering.drain-timeout-ms"),
                        num(tiering.get("max-entry-count"), base.tiering().maxEntryCount(),
                                "tiering.max-entry-count"),
                        num(tiering.get("warning-queue-tasks"), base.tiering().warningQueueTasks(),
                                "tiering.warning-queue-tasks"),
                        num(tiering.get("critical-queue-tasks"), base.tiering().criticalQueueTasks(),
                                "tiering.critical-queue-tasks")),
                new Gc(num(gc.get("batch-size"), base.gc().batchSize(), "gc.batch-size"),
                        num(gc.get("worker-count"), base.gc().workerCount(), "gc.worker-count"),
                        num(gc.get("max-memory"), base.gc().maxMemoryBytes(), "gc.max-memory")),
                new Txn(num(txn.get("ttl-seconds"), base.txn().ttlSeconds(), "txn.ttl-seconds"),
                        num(txn.get("max-duration-seconds"), base.txn().maxDurationSeconds(),
                                "txn.max-duration-seconds")),
                resolvedStorage,
                resolvedVector,
                new Observability(
                        num(obs.get("management-port"), base.observability().managementPort(),
                                "observability.management-port"),
                        num(obs.get("slowlog-threshold-micros"), base.observability().slowLogThresholdMicros(),
                                "observability.slowlog-threshold-micros"),
                        num(obs.get("slowlog-max-len"), base.observability().slowLogMaxLen(),
                                "observability.slowlog-max-len")));
        ExplicitOverrides explicit = new ExplicitOverrides(
                memoryLimitExplicit,
                blockCacheMaxExplicit,
                blockCacheCapExplicit,
                wal.get("shards") != null,
                wal.get("max-segment-bytes") != null,
                workers.get("shard-count") != null,
                workers.get("migration-workers") != null,
                coldFadviseExplicit,
                storage.get("cold-pending-threshold-bytes") != null);
        return new LoadedConfig(resolvedConfig, explicit);
    }

    /**
     * 按严格 7 级优先级合并 Autopilot 启动期自动配额（ADR-0407）：
     * {@code CLI 显式参数 > -D > ENV > YAML 显式项 > Autopilot > Profile 默认 > 内置默认值}。
     */
    public static TieringConfig applyAutopilot(
            LoadedConfig loaded,
            CgroupMemorySnapshot cgroup,
            MemoryAutopilotMode effectiveMode,
            long jvmMaxHeapBytes,
            Map<String, String> cli) {
        TieringConfig cfg = loaded.config();
        ExplicitOverrides exp = loaded.explicit() == null ? ExplicitOverrides.none() : loaded.explicit();
        Map<String, String> cliMap = cli == null ? Map.of() : cli;

        Server baseSrv = cfg.server();
        String resolvedHost = cliMap.containsKey("host")
                ? validateHostLiteral(cliMap.get("host"), "--host")
                : baseSrv.host();
        int resolvedPort = cliMap.containsKey("port")
                ? parseCliPort(cliMap.get("port"))
                : baseSrv.port();
        Server resolvedServer = new Server(
                resolvedHost,
                resolvedPort,
                baseSrv.maxClients(),
                baseSrv.timeoutSeconds(),
                baseSrv.password(),
                baseSrv.tls(),
                baseSrv.respFastCommand());

        String cliMemMb = cliMap.get("memory-limit-mb");
        boolean cliMemExplicit = cliMemMb != null && !cliMemMb.isBlank();
        long memoryLimit = cliMemExplicit ? parsePositiveMb(cliMemMb, "--memory-limit-mb") : cfg.memory().maxBytes();

        boolean cliBlockCacheExplicit = cliMap.get("block-cache-mb") != null && !cliMap.get("block-cache-mb").isBlank();
        boolean cliFadviseExplicit = cliMap.get("cold-fadvise") != null && !cliMap.get("cold-fadvise").isBlank();

        long blockCacheMaxBytes = cfg.cache().blockCacheMaxBytes();
        int blockCacheCap = cfg.cache().blockCacheCapacity();
        int walShards = cfg.wal().shardCount();
        long walMaxSeg = cfg.wal().maxSegmentBytes();
        int workerShards = cfg.workers().shardCount();
        int migrationWorkers = cfg.workers().migrationWorkers();
        String coldFadvise = cfg.storage().coldFadvise();
        long coldPending = cfg.storage().coldPendingThresholdBytes();

        MemoryAutopilotMode mode = effectiveMode == null ? MemoryAutopilotMode.AUTO : effectiveMode;
        if (mode != MemoryAutopilotMode.OFF && cgroup != null && cgroup.hasFiniteLimit()) {
            long cgroupLimit = cgroup.effectiveLimitBytes();
            MemoryBudgetPlanner.BudgetPlan plan = MemoryBudgetPlanner.plan(cgroupLimit, jvmMaxHeapBytes);
            if (!cliMemExplicit && !exp.memoryLimit()) {
                memoryLimit = plan.memTableLimitBytes();
            } else if (memoryLimit > cgroupLimit) {
                log.warn("Explicit memory.limit ({} MiB) exceeds detected cgroup limit ({} MiB); "
                                + "runtime Autopilot will still enforce cgroup safety backpressure",
                        memoryLimit >> 20, cgroupLimit >> 20);
            }
            if (!cliBlockCacheExplicit && !exp.blockCacheMaxBytes()) {
                blockCacheMaxBytes = plan.blockCacheMaxBytes();
                if (!exp.blockCacheCapacity()) {
                    blockCacheCap = CachePolicy.ofBytes(blockCacheMaxBytes).capacity();
                }
            }
            if (!exp.walShards()) {
                walShards = plan.walShards();
            }
            if (!exp.walMaxSegmentBytes()) {
                walMaxSeg = plan.walMaxSegmentBytes();
            }
            if (!exp.workerShardCount()) {
                workerShards = plan.workerShardCount();
            }
            if (!exp.migrationWorkers()) {
                migrationWorkers = plan.migrationWorkers();
            }
            if (!cliFadviseExplicit && !exp.coldFadvise() && plan.coldFadviseMode() != null) {
                coldFadvise = plan.coldFadviseMode().configName();
            }
            if (!exp.coldPendingThresholdBytes()) {
                coldPending = plan.coldPendingThresholdBytes();
            }
        }

        Workers w = cfg.workers();
        Wal walCfg = cfg.wal();
        Cache c = cfg.cache();
        Storage s = cfg.storage();
        return new TieringConfig(
                resolvedServer,
                new Workers(workerShards, w.flushWorkers(), migrationWorkers),
                new Memory(memoryLimit, mode.configName()),
                new Wal(walCfg.fsyncPolicy(), walMaxSeg, walShards, walCfg.ioMode(),
                        walCfg.preallocate(), walCfg.batchMaxEntries(), walCfg.archive()),
                new Cache(blockCacheCap, c.hotKeyWindowMillis(), c.hotKeyThreshold(),
                        c.maxHotKeys(), c.hotKeyCacheTtlMillis(), c.evictionDecayIntervalMillis(),
                        c.maxEvictionsPerCycle(), c.evictionPolicy(), c.evictionSamples(),
                        blockCacheMaxBytes),
                cfg.tiering(),
                cfg.gc(),
                cfg.txn(),
                new Storage(s.dataDir(), s.walDir(), s.coldDir(), s.migrationDir(),
                        s.snapshotDir(), s.maxRetainedSnapshots(), s.sstableFormatVersion(),
                        s.sstableCompression(), s.sstableRestartInterval(), s.coldZeroCopy(),
                        s.compactionRateLimitMbps(), s.coldIoMode(), coldFadvise,
                        s.compactionThreshold(), s.tombstoneCompactionRatio(),
                        s.tombstoneCompactionMinCount(), s.compactionRateMode(), coldPending),
                cfg.vector(),
                cfg.observability());
    }

    private static long parsePositiveMb(String raw, String field) {
        long mb = parseLongStrict(raw, field);
        if (mb <= 0L || mb > (Long.MAX_VALUE >> 20)) {
            throw new IllegalArgumentException(field + " must be positive MiB, got: " + raw);
        }
        return mb << 20;
    }

    static String validateHostLiteral(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-blank host/IP");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 253) {
            throw new IllegalArgumentException(field + " exceeds max host length (253): " + trimmed);
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            boolean allowed = (ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '.' || ch == '-' || ch == ':' || ch == '[' || ch == ']';
            if (!allowed) {
                throw new IllegalArgumentException(field + " contains illegal host character: " + raw);
            }
        }
        if (trimmed.chars().allMatch(c -> (c >= '0' && c <= '9') || c == '.')) {
            String[] parts = trimmed.split("\\.", -1);
            if (parts.length != 4) {
                throw new IllegalArgumentException(field + " is not a valid IPv4 address: " + raw);
            }
            for (String p : parts) {
                if (p.isEmpty() || p.length() > 3) {
                    throw new IllegalArgumentException(field + " is not a valid IPv4 address: " + raw);
                }
                int octet = Integer.parseInt(p);
                if (octet < 0 || octet > 255) {
                    throw new IllegalArgumentException(field + " IPv4 octet out of [0, 255]: " + raw);
                }
            }
        }
        return trimmed;
    }

    private static int parseCliPort(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("--port must be an integer in [0, 65535]");
        }
        final int port;
        try {
            port = Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("--port must be an integer in [0, 65535], got: " + raw, ex);
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("--port must be in [0, 65535], got: " + port);
        }
        return port;
    }

    public String describe() {
        return String.format(
                "server.host=%s server.port=%d server.max-clients=%d server.timeout-seconds=%d "
                        + "server.auth=%s server.tls=%s server.resp-fast-command=%s storage.data-dir=%s "
                        + "storage.sstable-format=v%d storage.sstable-compression=%s "
                        + "storage.sstable-restart-interval=%d storage.cold-zero-copy=%s "
                        + "storage.cold-io-mode=%s storage.cold-fadvise=%s "
                        + "storage.compaction-threshold=%d storage.tombstone-compaction-ratio=%.2f "
                        + "storage.compaction-rate-mode=%s "
                        + "storage.compaction-rate-limit-mbps=%.2f vector.index-dir=%s "
                        + "shard-count=%d flush-workers=%d migration-workers=%d "
                        + "memory.limit=%d memory.autopilot=%s wal.fsync=%s wal.shards=%d wal.io-mode=%s wal.preallocate=%s "
                        + "wal.batch-max=%d cache.block-size=%d cache.block-cache-max-bytes=%d "
                        + "cache.eviction-policy=%s cache.eviction-samples=%d "
                        + "hotkey-window=%d hotkey-threshold=%d watermarks=%.2f/%.2f/%.2f "
                        + "backpressure-timeout=%d drain-timeout=%d gc.batch-size=%d "
                        + "gc.worker-count=%d gc.max-memory=%d txn.ttl-seconds=%d "
                        + "txn.max-duration-seconds=%d",
                server().host(), server().port(), server().maxClients(), server().timeoutSeconds(),
                (server().password() != null && !server().password().isBlank()) ? "enabled" : "disabled",
                server().tls().enabled(), server().respFastCommand(), storage().dataDir(),
                storage().sstableFormatVersion(), storage().sstableCompression(),
                storage().sstableRestartInterval(), storage().coldZeroCopy(),
                storage().coldIoMode(), storage().coldFadvise(),
                storage().compactionThreshold(), storage().tombstoneCompactionRatio(),
                storage().compactionRateMode(),
                storage().compactionRateLimitMbps(), vector().indexDir(),
                workers().shardCount(), workers().flushWorkers(), workers().migrationWorkers(),
                memory().maxBytes(), memory().autopilotMode(), wal().fsyncPolicy(), wal().shardCount(), wal().ioMode(),
                wal().preallocate(), wal().batchMaxEntries(), cache().blockCacheCapacity(),
                cache().blockCacheMaxBytes(),
                cache().evictionPolicy(), cache().evictionSamples(),
                cache().hotKeyWindowMillis(), cache().hotKeyThreshold(),
                tiering().lowWatermark(), tiering().highWatermark(), tiering().criticalWatermark(),
                tiering().backpressureTimeoutMillis(), tiering().drainTimeoutMillis(),
                gc().batchSize(), gc().workerCount(), gc().maxMemoryBytes(),
                txn().ttlSeconds(), txn().maxDurationSeconds());
    }

    private static SstableFormatOptions resolveSstableFormatFromEnv(
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String rawFormat = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SstableFormatOptions.SYSPROP_FORMAT),
                envLookup == null ? null : envLookup.apply(SstableFormatOptions.ENV_FORMAT));
        int formatVersion = rawFormat == null
                ? SstableFormatOptions.FORMAT_V2
                : SstableFormatOptions.parseFormatVersion(rawFormat);
        String rawComp = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SstableFormatOptions.SYSPROP_COMPRESSION),
                envLookup == null ? null : envLookup.apply(SstableFormatOptions.ENV_COMPRESSION));
        byte compression = rawComp == null
                ? (formatVersion == SstableFormatOptions.FORMAT_V1
                        ? SstableFormatOptions.COMPRESSION_NONE
                        : SstableFormatOptions.COMPRESSION_LZ4)
                : SstableFormatOptions.parseCompression(rawComp);
        String rawRestart = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SstableFormatOptions.SYSPROP_RESTART_INTERVAL),
                envLookup == null ? null : envLookup.apply(SstableFormatOptions.ENV_RESTART_INTERVAL));
        int restart = rawRestart == null
                ? SstableFormatOptions.DEFAULT_RESTART_INTERVAL
                : SstableFormatOptions.parseRestartInterval(rawRestart);
        return SstableFormatOptions.of(formatVersion, compression, restart);
    }

    private static long resolveMemoryLimitOverride(
            Long yamlValue,
            long fallback,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_MEMORY_LIMIT),
                envLookup == null ? null : envLookup.apply(ENV_MEMORY_LIMIT));
        if (raw != null) {
            return parseLongStrict(raw, "memory.limit");
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static long resolveBlockCacheMaxBytesOverride(
            Long yamlValue,
            long fallback,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_BLOCK_CACHE_MAX_BYTES),
                envLookup == null ? null : envLookup.apply(ENV_BLOCK_CACHE_MAX_BYTES));
        if (raw != null) {
            return parseLongStrict(raw, "cache.block-cache-max-bytes");
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static int resolveCompactionThresholdOverride(
            Integer yamlValue,
            int fallback,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_COMPACTION_THRESHOLD),
                envLookup == null ? null : envLookup.apply(ENV_COMPACTION_THRESHOLD));
        if (raw != null) {
            return parseIntStrict(raw, "storage.compaction-threshold");
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static double resolveTombstoneRatioOverride(
            Double yamlValue,
            double fallback,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_TOMBSTONE_COMPACTION_RATIO),
                envLookup == null ? null : envLookup.apply(ENV_TOMBSTONE_COMPACTION_RATIO));
        if (raw != null) {
            return parseDoubleStrict(raw, "storage.tombstone-compaction-ratio");
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static long resolveTombstoneMinCountOverride(
            Long yamlValue,
            long fallback,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                propLookup == null ? null : propLookup.apply(SYSPROP_TOMBSTONE_COMPACTION_MIN_COUNT),
                envLookup == null ? null : envLookup.apply(ENV_TOMBSTONE_COMPACTION_MIN_COUNT));
        if (raw != null) {
            return parseLongStrict(raw, "storage.tombstone-compaction-min-count");
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static int parseIntStrict(String raw, String field) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid integer for '" + field + "': " + raw, ex);
        }
    }

    private static long parseLongStrict(String raw, String field) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid long for '" + field + "': " + raw, ex);
        }
    }

    private static double parseDoubleStrict(String raw, String field) {
        try {
            double v = Double.parseDouble(raw.trim());
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("non-finite number for '" + field + "': " + raw);
            }
            return v;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid number for '" + field + "': " + raw, ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value, String section) {
        if (value == null) {
            return Map.of();
        }
        if (value instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new IllegalArgumentException("expected YAML mapping for '" + section + "', got: " + value.getClass().getSimpleName());
    }

    private static String str(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    private static int num(Object value, int fallback, String field) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        throw new IllegalArgumentException("expected integer for '" + field + "', got: " + value);
    }

    private static long num(Object value, long fallback, String field) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        throw new IllegalArgumentException("expected long for '" + field + "', got: " + value);
    }

    private static double dbl(Object value, double fallback, String field) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        throw new IllegalArgumentException("expected number for '" + field + "', got: " + value);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static Integer parseOptionalFormatVersion(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            return SstableFormatOptions.parseFormatVersion(s);
        }
        throw new IllegalArgumentException(
                "expected integer or v1/v2 for 'storage.sstable-format-version', got: " + value);
    }

    private static boolean bool(Object value, boolean fallback, String field) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        throw new IllegalArgumentException("expected boolean for '" + field + "', got: " + value);
    }
}
