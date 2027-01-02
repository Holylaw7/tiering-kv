package io.tieringkv;

import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RuntimeConfigBridge;
import io.tieringkv.config.RuntimeProfile;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.concurrency.hotkey.HotKeyDetector;
import io.tieringkv.concurrency.hotkey.HotKeyPolicy;
import io.tieringkv.concurrency.hotkey.HotKeyReadCache;
import io.tieringkv.concurrency.hotkey.HotKeyStorageEngine;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.extension.ServerExtensionContext;
import io.tieringkv.extension.ServerExtensionLoader;
import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.lifecycle.ShutdownManager;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.memory.CgroupMemoryAutopilot;
import io.tieringkv.memory.CgroupMemoryDetector;
import io.tieringkv.memory.CgroupMemorySnapshot;
import io.tieringkv.memory.MemoryAutopilotMode;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.observability.BackupMetricsRegistry;
import io.tieringkv.observability.ManagementHttpServer;
import io.tieringkv.observability.MultiModelMetricsRegistry;
import io.tieringkv.observability.ObservabilityRegistry;
import io.tieringkv.observability.ServerInfoProvider;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.observability.SstableInfoRenderer;
import io.tieringkv.observability.ReplicationMetricsRegistry;
import io.tieringkv.observability.VectorMetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.storage.ColdReadOptions;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.cache.ARCPolicy;
import io.tieringkv.storage.cache.CacheConfig;
import io.tieringkv.storage.cache.EvictionManager;
import io.tieringkv.storage.cache.EvictionPolicy;
import io.tieringkv.storage.cache.LFUPolicy;
import io.tieringkv.storage.cache.SampledLfuPolicy;
import io.tieringkv.storage.cache.SegmentLFUPolicy;
import io.tieringkv.storage.cache.TrackingStorageEngine;
import io.tieringkv.storage.cold.ColdMigration;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.S3ArchiveStore;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.AdaptiveCompactionRateLimiter;
import io.tieringkv.storage.cold.ColdIoOptions;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.CompactionRateLimitOptions;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.tiering.TieringController;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.tiering.TieringStorageEngine;
import io.tieringkv.storage.tiering.WatermarkManager;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.RecoveryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.memory.MemTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Tiering-KV 入口：默认监听 0.0.0.0:6379。 */
public final class Main {

    public static final String SYSPROP_VECTOR_REHYDRATE_COLD = "tieringkv.vector.rehydrate-cold";
    public static final String ENV_VECTOR_REHYDRATE_COLD = "TIERING_VECTOR_REHYDRATE_COLD";
    public static final String SYSPROP_HTTP_SERVER_NODELAY = "sun.net.httpserver.nodelay";

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    static {
        ensureHttpServerNoDelayDefault();
    }

    private Main() {
    }

    /**
     * 在任意 JDK {@code HttpServer} 类初始化前默认开启 {@code sun.net.httpserver.nodelay=true}，
     * 防止 {@link ManagementHttpServer} 抢先触发 {@code sun.net.httpserver.ServerConfig} 静态初始化将
     * {@code noDelay} 固定为 {@code false}（导致 HTTP/1.1 keep-alive 命中 40 ms TCP Delayed ACK）；
     * 若用户已通过 {@code -D} 显式指定，则严格保留用户值。
     */
    public static void ensureHttpServerNoDelayDefault() {
        if (System.getProperty(SYSPROP_HTTP_SERVER_NODELAY) == null) {
            System.setProperty(SYSPROP_HTTP_SERVER_NODELAY, "true");
        }
    }

    public static void main(String[] args) throws Exception {
        ensureHttpServerNoDelayDefault();
        Map<String, String> cli = parseArgs(args);
        String mode = cli.getOrDefault("mode", "standalone");
        if (!"standalone".equals(mode)) {
            for (RuntimeModeLauncher launcher : java.util.ServiceLoader.load(RuntimeModeLauncher.class)) {
                if (launcher.supports(mode)) {
                    launcher.launch(mode, args);
                    return;
                }
            }
            throw new IllegalArgumentException("unsupported --mode: " + mode
                    + " (expected standalone | cluster-node | gateway)");
        }
        // v6.5.1 P0-12 + Stage 3 ADR-0405 + Innovation A ADR-0407：
        // 7 级严格优先级：CLI > -D > ENV > YAML 显式项 > cgroup Autopilot > Profile 预设 > 内置默认值
        RuntimeProfile profile = RuntimeProfile.resolve(
                cli.get("profile"), System::getProperty, System::getenv);
        String explicitConfig = cli.get("config");
        Path defaultConfigPath = Path.of("config/application.yaml");
        Path effectiveConfigPath = explicitConfig != null
                ? Path.of(explicitConfig)
                : (Files.exists(defaultConfigPath) ? defaultConfigPath : null);
        TieringConfig.LoadedConfig loadedConfig = explicitConfig != null
                ? TieringConfig.loadWithMetadata(Path.of(explicitConfig), profile, System::getProperty, System::getenv)
                : TieringConfig.loadOptionalWithMetadata(
                        defaultConfigPath, profile, System::getProperty, System::getenv);
        MemoryAutopilotMode autopilotMode = MemoryAutopilotMode.resolve(
                cli.get("memory-autopilot"),
                loadedConfig.config().memory().autopilotMode(),
                System::getProperty,
                System::getenv);
        CgroupMemoryDetector cgroupDetector = new CgroupMemoryDetector();
        CgroupMemorySnapshot startupCgroup = cgroupDetector.sample();
        TieringConfig config = TieringConfig.applyAutopilot(
                loadedConfig, startupCgroup, autopilotMode, Runtime.getRuntime().maxMemory(), cli);
        try {
            config.validate();
        } catch (RuntimeException ex) {
            OpsStructuredLog.error(log, OpsEventCode.LIFECYCLE_BOOT_GUARD_FAIL, ex,
                    "Tiering-KV startup configuration validation failed");
            throw ex;
        }
        log.info("effective configuration (profile={}, cgroup={} limitBytes={}, autopilot={}): {}",
                profile.configName(),
                startupCgroup.version().label(),
                startupCgroup.effectiveLimitBytes(),
                autopilotMode.configName(),
                config.describe());
        TieringConfig.Server srv = config.server();
        ServerConfig.TlsConfig tlsConfig = srv.tls() != null && srv.tls().enabled()
                ? new ServerConfig.TlsConfig(
                        true,
                        srv.tls().certPath() == null ? null : Path.of(srv.tls().certPath()),
                        srv.tls().keyPath() == null ? null : Path.of(srv.tls().keyPath()),
                        srv.tls().caPath() == null ? null : Path.of(srv.tls().caPath()),
                        srv.tls().requireClientAuth())
                : ServerConfig.TlsConfig.disabled();
        boolean respFastCommand = RespDecoder.resolveFastCommandEnabled(
                cli.get("resp-fast-command"), srv.respFastCommand(), System::getProperty, System::getenv);
        ServerConfig serverConfig = new ServerConfig(
                srv.host(), srv.port(), srv.maxClients(), srv.timeoutSeconds(), srv.password(),
                tlsConfig, respFastCommand);
        MemoryManager memoryManager = new MemoryManager(config.memory().maxBytes());
        MemTable memTable = MemTable.create(memoryManager);
        WALConfig walConfig = new WALConfig(
                Path.of(config.storage().walDir()),
                config.wal().maxSegmentBytes(),
                WALConfig.FsyncPolicy.valueOf(config.wal().fsyncPolicy().trim().toUpperCase(java.util.Locale.ROOT)),
                config.wal().shardCount(),
                WALConfig.IoMode.parse(config.wal().ioMode()),
                config.wal().preallocate());
        WALManager walManager = new WALManager(walConfig);
        CheckpointManager.Checkpoint checkpoint = walManager.loadCheckpoint();
        RecoveryManager.RecoveryStats stats;
        if (checkpoint != null) {
            CheckpointManager.restore(memTable, checkpoint);
            stats = walManager.recoverFrom(memTable, checkpoint);
        } else {
            stats = walManager.recover(memTable);
        }
        log.info("WAL recovery: shards={} backend={} preallocate={} scanned={} applied={} segments={}",
                walManager.shardCount(), walManager.activeIoBackend(), walManager.preallocateEnabled(),
                stats.recordsScanned(), stats.recordsApplied(), stats.segmentsReplayed());
        MemoryPool memoryPool = new MemoryPool();
        long blockCacheMaxBytes = resolveBlockCacheMaxBytes(
                cli.get("block-cache-mb"), config.cache().blockCacheMaxBytes());
        CachePolicy cachePolicy = buildBlockCachePolicy(
                config.cache().blockCacheCapacity(),
                blockCacheMaxBytes,
                cli.containsKey("block-cache-mb"));
        BlockCache blockCache = new BlockCache(cachePolicy, memoryPool);
        IOStatistics ioStats = new IOStatistics();
        ColdIoOptions.ColdIoMode coldIoMode = ColdIoOptions.resolveIoMode(
                cli.get("cold-io-mode"),
                config.storage().coldIoMode(),
                profile.coldIoMode(),
                System::getProperty,
                System::getenv);
        ColdIoOptions.ColdFadviseMode coldFadviseMode = ColdIoOptions.resolveFadviseMode(
                cli.get("cold-fadvise"),
                config.storage().coldFadvise(),
                profile.coldFadviseMode(),
                System::getProperty,
                System::getenv);
        int compactionThreshold = resolveCompactionThreshold(
                cli.get("compaction-threshold"), config.storage().compactionThreshold());
        double compactionRateLimitMbps = CompactionRateLimitOptions.resolveMbps(
                cli.get("compaction-rate-limit-mbps"),
                config.storage().compactionRateLimitMbps(),
                System::getProperty,
                System::getenv);
        CompactionRateLimitOptions.CompactionRateMode compactionRateMode =
                CompactionRateLimitOptions.resolveMode(
                        cli.get("compaction-rate-mode"),
                        config.storage().compactionRateMode(),
                        profile.compactionRateMode(),
                        compactionRateLimitMbps,
                        System::getProperty,
                        System::getenv);
        Path coldDir = Path.of(config.storage().coldDir());
        AdaptiveCompactionRateLimiter.Policy effectiveAdaptivePolicy =
                resolveAdaptiveCompactionPolicy(profile, Runtime.getRuntime().availableProcessors());
        ColdStorageEngine.Config coldCfg = ColdStorageEngine.Config.defaults(coldDir)
                .withFormatOptions(config.storage().sstableFormatOptions())
                .withPendingThresholdBytes(config.storage().coldPendingThresholdBytes())
                .withCompactionThreshold(compactionThreshold)
                .withCompactionRateLimitMbps(compactionRateLimitMbps)
                .withCompactionRateMode(compactionRateMode)
                .withAdaptiveRatePolicy(effectiveAdaptivePolicy)
                .withColdIoMode(coldIoMode)
                .withColdFadviseMode(coldFadviseMode)
                .withTombstoneCompaction(
                        config.storage().tombstoneCompactionRatio(),
                        config.storage().tombstoneCompactionMinCount());
        ColdStorageEngine cold = new ColdStorageEngine(coldCfg, blockCache, ioStats);
        log.info("Cold storage initialized: ioMode={} fadvise={} (ffmActive={}, reason={}) "
                        + "blockCacheCap={} blockCacheMaxBytes={} compactionThreshold={} "
                        + "compactionRateMode={} rateLimitMbps={} tables={} openReaders={}",
                cold.activeColdIoMode().configName(),
                cold.coldFadviseMode().configName(),
                PosixFadviseNative.isActive(),
                PosixFadviseNative.fallbackReason(),
                cachePolicy.capacity(),
                cachePolicy.maxBytes(),
                compactionThreshold,
                cold.compactionRateMode().configName(),
                cold.compactionRateLimitMbps(),
                cold.tablesSnapshot().size(),
                cold.openReaderCount());
        boolean coldReconciled = cold.reconcileClearEpoch(walManager.committedClearEpoch());
        walManager.advanceEpochFloor(cold.clearEpoch());
        if (coldReconciled) {
            log.info("Cold storage reconciled to WAL clearEpoch={}", cold.clearEpoch());
        }
        io.tieringkv.storage.cold.ColdTombstoneReconciler.reconcileAfterRecovery(memTable, cold);
        WatermarkManager.Config watermarks = new WatermarkManager.Config(
                config.tiering().lowWatermark(), config.tiering().highWatermark(),
                config.tiering().criticalWatermark(),
                config.tiering().maxEntryCount(),
                config.tiering().warningQueueTasks(),
                config.tiering().criticalQueueTasks());
        TieringController tiering = new TieringController(
                new TieringController.Config(
                        watermarks,
                        config.workers().flushWorkers(),
                        config.workers().migrationWorkers(),
                        3, 0, config.tiering().backpressureTimeoutMillis(),
                        Path.of(config.storage().migrationDir())),
                memoryManager, memTable, walManager, cold);
        if (stats.clearedByBarrier() || coldReconciled) {
            tiering.migrationScheduler().clearLog();
        }
        tiering.recover();
        CacheConfig cacheConfig = new CacheConfig(
                config.cache().evictionDecayIntervalMillis(),
                CacheConfig.defaults().arcCapacity(),
                config.cache().maxEvictionsPerCycle());
        EvictionPolicy evictionPolicy = createEvictionPolicy(
                config.cache(), memTable, tiering.migrationScheduler(), cacheConfig);
        EvictionManager evictionManager = new EvictionManager(
                memTable,
                memoryManager,
                evictionPolicy,
                new ColdMigration(cold),
                walManager,
                tiering.migrationScheduler(),
                System::currentTimeMillis,
                cacheConfig.maxEvictionsPerCycle());
        WALStorageEngine walStorage = new WALStorageEngine(walManager, memTable);
        HotKeyPolicy hotKeyPolicy = new HotKeyPolicy(
                config.cache().hotKeyWindowMillis(),
                config.cache().hotKeyThreshold(),
                config.cache().maxHotKeys(),
                config.cache().hotKeyCacheTtlMillis());
        HotKeyReadCache hotKeyCache = new HotKeyReadCache(
                new HotKeyDetector(hotKeyPolicy), hotKeyPolicy, walStorage);
        StorageEngine storage = new TrackingStorageEngine(
                new HotKeyStorageEngine(walStorage, hotKeyCache),
                evictionManager);
        int shards = resolveShardCount(
                config.workers().shardCount(),
                Runtime.getRuntime().availableProcessors());
        KeyShardExecutor executor = new KeyShardExecutor(shards, "command-shard", config.wal().batchMaxEntries());
        MetricsRegistry metrics = new MetricsRegistry();
        // M3-B1 + Wave 3C K1 + v6.5.1 P0-02：向量索引冷启动加载 default（优先 default.vidx，回退 default.tvif）
        // 与全部 Path B 命名集合（*.tvif）；若本次恢复触发了 CLEAR_ALL 屏障，跳过陈旧快照由存储全量重建
        Path vectorDir = Path.of(config.vector().indexDir());
        Path vectorCheckpointFile = vectorDir.resolve("default.vidx");
        boolean skipStaleVectorSnapshot = stats.clearedByBarrier() || coldReconciled;
        VectorIndexStore vectorStore = loadDefaultVectorStore(
                vectorDir, vectorCheckpointFile, config.vector().maxLevel(), skipStaleVectorSnapshot);
        ObservabilityRegistry observability = new ObservabilityRegistry(
                new VectorMetricsRegistry(vectorStore),
                new ReplicationMetricsRegistry(),
                new MultiModelMetricsRegistry(),
                new BackupMetricsRegistry());
        boolean coldZeroCopy = ColdReadOptions.resolveColdZeroCopyEnabled(
                cli.get("cold-zero-copy"), config.storage().coldZeroCopy(),
                System::getProperty, System::getenv);
        StorageEngine tieredStorage = new TieringReadStorageEngine(storage, cold, coldZeroCopy);
        Path coldVectorMarker = VectorIndexSyncStorageEngine.coldVectorMarkerPath(coldDir);
        VectorIndexSyncStorageEngine syncStorage = new VectorIndexSyncStorageEngine(
                tieredStorage, vectorStore, observability.vector(), coldVectorMarker);
        String vectorRehydrateMode = resolveVectorRehydrateColdMode(
                cli.get("vector-rehydrate-cold"), System::getProperty, System::getenv);
        int rehydrated = rehydrateVectorsOnStartup(
                vectorRehydrateMode, syncStorage, storage, vectorStore,
                vectorCheckpointFile, vectorDir, coldVectorMarker);
        if (rehydrated > 0) {
            log.info("Vector index rehydrated: entries={} total={} mode={}",
                    rehydrated, vectorStore.size(), vectorRehydrateMode);
        }
        // v6.5.1 P0-11：将背压装饰器置于外侧，确保 BackPressureController.awaitWritable() 永在 L3(keyLock) 之前执行
        StorageEngine commandStorage = new TieringStorageEngine(syncStorage, tiering);
        java.util.concurrent.ScheduledExecutorService vectorCheckpointer = startVectorCheckpointer(
                vectorStore, vectorDir, vectorCheckpointFile, config.vector().checkpointIntervalMillis());
        VectorCollectionRegistry vectorRegistry = initializeVectorRegistry(
                vectorDir, vectorStore, skipStaleVectorSnapshot);
        ArchiveStore archiveStore = null;
        WalArchiver walArchiver = null;
        SnapshotArchiver snapshotArchiver = null;
        if (config.wal().archive() != null && config.wal().archive().enabled()) {
            TieringConfig.Wal.Archive arcCfg = config.wal().archive();
            String arcBackend = arcCfg.backend() == null
                    ? "local"
                    : arcCfg.backend().trim().toLowerCase(java.util.Locale.ROOT);
            if ("s3".equals(arcBackend)) {
                TieringConfig.Wal.Archive.S3 s3 = arcCfg.s3();
                archiveStore = new S3ArchiveStore(new S3ArchiveStore.Config(
                        s3.endpoint(), s3.region(), s3.bucket(), s3.prefix(),
                        s3.accessKey(), s3.secretKey(), s3.pathStyle(), s3.autoCreateBucket(),
                        null, null, 3, 200L));
            } else {
                archiveStore = new LocalFilesystemArchiveStore(Path.of(arcCfg.localDir()));
            }
            walArchiver = new WalArchiver(
                    walManager,
                    archiveStore,
                    arcCfg.pollIntervalMillis(),
                    arcCfg.timeoutSeconds());
            walArchiver.start();
            if (arcCfg.archiveSnapshots()) {
                snapshotArchiver = new SnapshotArchiver(archiveStore);
            }
            log.info("WAL continuous archiving enabled: backend={}, location={}, archiveSnapshots={}, "
                            + "pollMs={}, timeoutSec={}",
                    archiveStore.backendType(),
                    archiveStore.locationDescription(),
                    arcCfg.archiveSnapshots(),
                    arcCfg.pollIntervalMillis(),
                    arcCfg.timeoutSeconds());
        }
        CgroupMemoryAutopilot memoryAutopilot = CgroupMemoryAutopilot.withTargetedFadvise(
                autopilotMode,
                startupCgroup,
                cgroupDetector::sample,
                blockCache,
                memoryPool,
                memoryManager::usedBytes,
                memoryManager::maxBytes,
                tiering.flushScheduler()::scheduleFlush,
                targetBytes -> cold.adviseOldestOpenTablesDontNeedAsync(targetBytes),
                tiering::setExternalMemoryCritical);
        memoryAutopilot.start();
        PhysicalSnapshotCoordinator snapshotCoordinator = new PhysicalSnapshotCoordinator(
                Path.of(config.storage().snapshotDir()),
                config.storage().maxRetainedSnapshots(),
                walManager, memTable, cold, vectorRegistry, vectorCheckpointFile,
                observability.vector(), snapshotArchiver);
        // 可观测性收敛（ADR-0355 + ADR-0407）：INFO 输出 Redis 兼容标准 section 与 cgroup/Autopilot 运行态
        ServerInfoProvider serverInfo = new ServerInfoProvider(
                metrics, memoryManager, commandStorage::size,
                config.server().port(), ServerVersion.current(),
                tiering.metrics(), blockCache.statistics()::snapshot,
                null, snapshotCoordinator, walManager, walArchiver,
                blockCache, cold, memoryAutopilot); // F3：INFO 不触发刷新、不等待刷新，只读最近一次快照
        Map<String, Supplier<String>> infoSections =
                new HashMap<>(observability.infoSections());
        infoSections.putAll(serverInfo.sections());
        // TD-099：SSTable 清单按需读取，不进入全量 INFO
        infoSections.put("sstables", () ->
                SstableInfoRenderer.render(cold.tablesSnapshot()));
        AclPolicy aclPolicy = new AclPolicy();
        if (serverConfig.password() != null && !serverConfig.password().isBlank()) {
            aclPolicy.configureRequirePass(serverConfig.password());
        }
        TieringKvServer.RuntimeOptions serverOptions = new TieringKvServer.RuntimeOptions(
                serverConfig.maxClients(), serverConfig.idleTimeoutSeconds());
        RuntimeConfigBridge runtimeConfig = RuntimeConfigBridge.builder()
                .maxMemory(memoryManager::maxBytes, memoryManager::setMaxBytes)
                .appendFsync(walManager::fsyncPolicy, walManager::setFsyncPolicy)
                .maxClients(serverOptions::maxClients, serverOptions::setMaxClients)
                .timeout(serverOptions::idleTimeoutSeconds, serverOptions::setIdleTimeoutSeconds)
                .requirePass(aclPolicy::requiresAuthForAnonymous, aclPolicy::configureRequirePass)
                .build();
        SlowLog slowLog = new SlowLog(
                config.observability().slowLogThresholdMicros(),
                config.observability().slowLogMaxLen());
        ServerExtensionContext extensionContext = new ServerExtensionContext(
                cli, effectiveConfigPath, config, commandStorage, metrics, System::getProperty, System::getenv);
        ServerExtensionLoader.LoadedExtensions extensions;
        try {
            extensions = ServerExtensionLoader.loadAndInitialize(extensionContext);
            enforceRequestedAgentMemoryLoaded(extensionContext, extensions);
        } catch (Exception ex) {
            OpsStructuredLog.error(log, OpsEventCode.LIFECYCLE_BOOT_GUARD_FAIL, ex,
                    "Tiering-KV extension initialization failed");
            throw ex;
        }
        CommandEngine commandEngine = new CommandEngine(
                CommandRegistry.createDefaultWithRuntime(
                        serverInfo::render, Map.copyOf(infoSections),
                        vectorRegistry,
                        observability.multimodel(), observability.vector(),
                        aclPolicy, runtimeConfig, slowLog, snapshotCoordinator, archiveStore,
                        extensions.additionalCommands()),
                commandStorage, executor, memoryManager::isOverLimit, aclPolicy, slowLog, coldZeroCopy);
        // 必须复用同一个 MetricsRegistry：否则 INFO 读取的实例与服务端
        // 实际埋点的实例不是同一个，qps/连接数会恒为 0（TD-082）
        TieringKvServer server = new TieringKvServer(
                serverConfig,
                commandEngine,
                metrics,
                serverOptions);
        ManagementHttpServer managementHttp = null;
        if (config.observability().managementPort() > 0) {
            managementHttp = new ManagementHttpServer(
                    srv.host(),
                    config.observability().managementPort(),
                    metrics,
                    tiering.metrics(),
                    blockCache.statistics()::snapshot,
                    observability,
                    slowLog,
                    walManager,
                    memoryPool,
                    blockCache,
                    cold,
                    memoryAutopilot,
                    extensions.isEmpty() ? null : extensions::prometheusMetrics);
            managementHttp.start();
            log.info("Tiering-KV management HTTP listening on {} (/healthz, /readyz, /metrics)",
                    managementHttp.boundPort());
        }
        AutoCloseable vectorCloser = () -> {
            if (vectorCheckpointer != null) {
                vectorCheckpointer.shutdownNow();
            }
            if (vectorStore.size() > 0 || java.nio.file.Files.exists(vectorCheckpointFile)) {
                java.nio.file.Files.createDirectories(vectorDir);
                vectorStore.checkpoint(vectorCheckpointFile);
            }
            // v6.5.1 P0-02：优雅停机时同步落盘全部 Path B 命名集合（*.tvif）
            for (String collectionName : vectorRegistry.names()) {
                if (VectorCollectionRegistry.DEFAULT_COLLECTION.equals(collectionName)) {
                    continue;
                }
                VectorIndexStore col = vectorRegistry.collectionIfPresent(collectionName);
                if (col != null && (col.size() > 0
                        || java.nio.file.Files.exists(vectorDir.resolve(collectionName + ".tvif")))) {
                    vectorRegistry.checkpoint(collectionName, vectorDir);
                }
            }
        };
        ShutdownManager shutdownManager = new ShutdownManager(
                server, metrics, walManager, memTable, config.tiering().drainTimeoutMillis(),
                extensions, memoryAutopilot, managementHttp, snapshotCoordinator, walArchiver, vectorCloser,
                executor, tiering, cold, walManager);
        server.start();
        extensions.startAll(extensionContext);
        io.tieringkv.network.tcp.NettyTransportFactory.TransportResolution transport = server.transportResolution();
        if (transport.degraded()) {
            log.info("Tiering-KV listening on {} (io_transport={}, requested={}, degraded=true, reason={})",
                    server.boundPort(), transport.activeName(), transport.requestedMode(), transport.fallbackReason());
        } else {
            log.info("Tiering-KV listening on {} (io_transport={}, requested={})",
                    server.boundPort(), transport.activeName(), transport.requestedMode());
        }
        Runtime.getRuntime().addShutdownHook(new Thread(shutdownManager::shutdown));
        server.awaitTermination();
    }

    static EvictionPolicy createEvictionPolicy(
            TieringConfig.Cache cacheCfg,
            MemTable memTable,
            io.tieringkv.storage.tiering.MigrationScheduler migrationScheduler,
            CacheConfig cacheConfig) {
        String policy = cacheCfg.evictionPolicy() == null
                ? "sampled-lfu"
                : cacheCfg.evictionPolicy().trim().toLowerCase(java.util.Locale.ROOT);
        return switch (policy) {
            case "lfu" -> new LFUPolicy(cacheConfig.decayIntervalMillis());
            case "segment-lfu" -> new SegmentLFUPolicy();
            case "arc" -> new ARCPolicy(cacheConfig.arcCapacity());
            default -> new SampledLfuPolicy(
                    memTable,
                    cacheConfig.decayIntervalMillis(),
                    cacheCfg.evictionSamples(),
                    System::currentTimeMillis,
                    migrationScheduler == null ? null : key -> !migrationScheduler.contains(key));
        };
    }

    static VectorIndexStore loadDefaultVectorStore(
            Path vectorDir, Path checkpointFile, int maxLevel, boolean skipStaleSnapshot) {
        if (skipStaleSnapshot) {
            return new VectorIndexStore(maxLevel);
        }
        if (checkpointFile != null && java.nio.file.Files.exists(checkpointFile)) {
            return loadOrCreateVectorStore(checkpointFile, maxLevel);
        }
        Path defaultTvif = vectorDir == null ? null
                : vectorDir.resolve(VectorCollectionRegistry.DEFAULT_COLLECTION + ".tvif");
        if (defaultTvif != null && java.nio.file.Files.exists(defaultTvif)) {
            return loadOrCreateVectorStore(defaultTvif, maxLevel);
        }
        return new VectorIndexStore(maxLevel);
    }

    static VectorCollectionRegistry initializeVectorRegistry(
            Path vectorDir, VectorIndexStore defaultStore, boolean skipStaleSnapshot) {
        VectorCollectionRegistry registry = VectorCollectionRegistry.ofDefault(defaultStore);
        registry.configureCheckpoint(vectorDir);
        if (!skipStaleSnapshot && vectorDir != null && java.nio.file.Files.isDirectory(vectorDir)) {
            try {
                int loaded = registry.loadPersistedCollections(vectorDir);
                if (loaded > 0) {
                    log.info("Vector named collections loaded: count={} dir={}", loaded, vectorDir);
                }
            } catch (Exception ex) {
                log.warn("Failed loading named vector collections from {}: {}", vectorDir, ex.getMessage());
            }
        }
        return registry;
    }

    static VectorIndexStore loadOrCreateVectorStore(Path checkpointFile, int maxLevel) {
        if (checkpointFile != null && java.nio.file.Files.exists(checkpointFile)) {
            try {
                VectorIndexStore loaded = VectorIndexStore.load(checkpointFile);
                log.info("Vector checkpoint loaded: entries={} file={}", loaded.size(), checkpointFile);
                return loaded;
            } catch (Exception ex) {
                log.warn("Vector checkpoint load failed ({}), rebuilding from storage: {}",
                        checkpointFile, ex.getMessage());
            }
        }
        return new VectorIndexStore(maxLevel);
    }

    private static java.util.concurrent.ScheduledExecutorService startVectorCheckpointer(
            VectorIndexStore store, Path dir, Path file, long intervalMillis) {
        if (intervalMillis <= 0) {
            return null;
        }
        java.util.concurrent.ScheduledExecutorService scheduler =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "vector-checkpoint");
                    t.setDaemon(true);
                    return t;
                });
        scheduler.scheduleWithFixedDelay(() -> {
            if (store.size() <= 0) {
                return;
            }
            try {
                java.nio.file.Files.createDirectories(dir);
                store.checkpoint(file);
            } catch (Exception ignored) {
                // 下周期或优雅停机继续重试
            }
        }, intervalMillis, intervalMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
        return scheduler;
    }

    /**
     * 解析 CLI 参数（Stage 3 / ADR-0405）：同时支持 {@code --key=value} 与 {@code --key value} 双形态，
     * 对孤立无值参数或空键/空值执行严格 Fail-Closed 校验。
     */
    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> options = new HashMap<>();
        if (args == null) {
            return options;
        }
        int i = 0;
        while (i < args.length) {
            String arg = args[i];
            if (arg == null || !arg.startsWith("--")) {
                throw new IllegalArgumentException("unexpected CLI argument (expected --key=value or --key value): " + arg);
            }
            String body = arg.substring(2);
            if (body.isEmpty()) {
                throw new IllegalArgumentException("empty CLI option '--'");
            }
            int eq = body.indexOf('=');
            if (eq >= 0) {
                String key = body.substring(0, eq).trim();
                String val = body.substring(eq + 1);
                if (key.isEmpty() || val.isEmpty()) {
                    throw new IllegalArgumentException("invalid CLI option (empty key or value): " + arg);
                }
                options.put(key, val);
                i++;
            } else {
                if (i + 1 >= args.length || args[i + 1] == null || args[i + 1].startsWith("--")) {
                    throw new IllegalArgumentException("missing value for CLI option: " + arg);
                }
                options.put(body.trim(), args[i + 1]);
                i += 2;
            }
        }
        return options;
    }

    static long resolveBlockCacheMaxBytes(String cliBlockCacheMb, long configuredMaxBytes) {
        if (cliBlockCacheMb == null || cliBlockCacheMb.isBlank()) {
            return configuredMaxBytes;
        }
        long mb;
        try {
            mb = Long.parseLong(cliBlockCacheMb.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid --block-cache-mb: " + cliBlockCacheMb, ex);
        }
        if (mb < 0L || mb > (Long.MAX_VALUE >> 20)) {
            throw new IllegalArgumentException("--block-cache-mb must be >= 0, got: " + cliBlockCacheMb);
        }
        return mb << 20;
    }

    static CachePolicy buildBlockCachePolicy(
            int configuredCapacity,
            long maxBytes,
            boolean explicitCliByteBudget) {
        if (maxBytes <= 0L) {
            return CachePolicy.of(configuredCapacity, 0L);
        }
        if (explicitCliByteBudget) {
            int expandedCap = Math.max(configuredCapacity, CachePolicy.ofBytes(maxBytes).capacity());
            return CachePolicy.of(expandedCap, maxBytes);
        }
        // 同时严守 YAML cache.block-size 条目上限与 block-cache-max-bytes 字节上限（取更严格者）
        return new CachePolicy(configuredCapacity, maxBytes);
    }

    /**
     * 计算命令分片执行器线程数（Stage 3 / ADR-0405）：
     * 在 1C/2C 环境下保留最小冷盘与 WAL 分片并发下限 {@code min(configured, 4)}，
     * 避免 1C 下单分片把冷读 pread 与 HDD fsync=ALWAYS 写入全部串行成 QD=1；同时严格不突破 YAML/Profile 配置上限。
     */
    static int resolveShardCount(int configuredShards, int availableProcessors) {
        int configured = Math.max(1, configuredShards);
        int cpus = Math.max(1, availableProcessors);
        int minIoConcurrency = Math.min(configured, 4);
        return Math.min(configured, Math.max(minIoConcurrency, cpus));
    }

    static AdaptiveCompactionRateLimiter.Policy resolveAdaptiveCompactionPolicy(
            RuntimeProfile profile, int availableProcessors) {
        AdaptiveCompactionRateLimiter.Policy base = profile.adaptiveRatePolicy();
        if (Math.max(1, availableProcessors) <= 1) {
            // 1C 容器：前台空闲读时允许最高 64 MB/s 快速消化 L0 积压减少表数；前台冷读活跃时 200ms 内退让至 2 MB/s
            double maxMbps = Math.min(base.maxMbps(), 64.0);
            double baseMbps = Math.min(maxMbps, Math.max(base.baseMbps(), 16.0));
            double minMbps = Math.min(base.minMbps(), 2.0);
            long adjustMs = Math.min(base.adjustIntervalMillis(), 200L);
            return new AdaptiveCompactionRateLimiter.Policy(
                    base.lowWatermark(), base.highWatermark(), base.criticalWatermark(),
                    minMbps, baseMbps, maxMbps,
                    base.walFsyncBrakeMs(), adjustMs);
        }
        return base;
    }

    static int resolveCompactionThreshold(String cliValue, int configuredValue) {
        if (cliValue == null || cliValue.isBlank()) {
            return configuredValue;
        }
        final int parsed;
        try {
            parsed = Integer.parseInt(cliValue.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid --compaction-threshold: " + cliValue, ex);
        }
        if (parsed < TieringConfig.MIN_COMPACTION_THRESHOLD
                || parsed > TieringConfig.MAX_COMPACTION_THRESHOLD) {
            throw new IllegalArgumentException(
                    "--compaction-threshold must be in [" + TieringConfig.MIN_COMPACTION_THRESHOLD
                            + ", " + TieringConfig.MAX_COMPACTION_THRESHOLD + "], got: " + parsed);
        }
        return parsed;
    }

    static String resolveVectorRehydrateColdMode(
            String cliOverride,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = cliOverride;
        if ((raw == null || raw.isBlank()) && propLookup != null) {
            raw = propLookup.apply(SYSPROP_VECTOR_REHYDRATE_COLD);
        }
        if ((raw == null || raw.isBlank()) && envLookup != null) {
            raw = envLookup.apply(ENV_VECTOR_REHYDRATE_COLD);
        }
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "auto", "always", "never" -> norm;
            default -> throw new IllegalArgumentException(
                    "invalid --vector-rehydrate-cold: " + raw + " (expected auto | always | never)");
        };
    }

    static int rehydrateVectorsOnStartup(
            String mode,
            VectorIndexSyncStorageEngine syncStorage,
            StorageEngine hotStorage,
            VectorIndexStore vectorStore,
            Path vectorCheckpointFile,
            Path vectorDir,
            Path coldVectorMarker) {
        if ("never".equals(mode)) {
            return 0;
        }
        if ("always".equals(mode)) {
            return syncStorage.rehydrateFromStorage();
        }
        boolean coldHint = VectorIndexSyncStorageEngine.hasColdVectorMarker(coldVectorMarker)
                || (vectorStore != null && vectorStore.size() > 0)
                || (vectorCheckpointFile != null && Files.exists(vectorCheckpointFile))
                || hasAnyTvifFile(vectorDir);
        if (coldHint) {
            return syncStorage.rehydrateFromStorage();
        }
        int hotRehydrated = syncStorage.rehydrateFromHotOnly(hotStorage);
        if (hotRehydrated > 0) {
            return syncStorage.rehydrateFromStorage();
        }
        return 0;
    }

    /**
     * P1-16 Fail-Loud 守卫：当用户显式开启 {@code agent-memory.enabled=true}（CLI / -D / ENV / YAML），
     * 但当前运行的基础 JAR/镜像 classpath 缺少 {@code tiering-agent-memory} SPI provider 时立即拒绝启动，
     * 杜绝静默无效果。
     */
    static void enforceRequestedAgentMemoryLoaded(
            ServerExtensionContext context,
            ServerExtensionLoader.LoadedExtensions extensions) {
        if (!isAgentMemoryExplicitlyEnabled(context)) {
            return;
        }
        boolean loaded = extensions != null && extensions.activeExtensions().stream()
                .anyMatch(ext -> "tiering-agent-memory".equals(ext.id()));
        if (!loaded) {
            throw new IllegalStateException(
                    "agent-memory.enabled=true was configured, but the tiering-agent-memory extension "
                            + "provider is not present on the classpath; run the tiering-agent-memory shaded JAR");
        }
    }

    static boolean isAgentMemoryExplicitlyEnabled(ServerExtensionContext context) {
        if (context == null) {
            return false;
        }
        Map<String, String> cli = context.cliArgs();
        if (cli != null && cli.containsKey("agent-memory.enabled")) {
            return parseStrictEnabledFlag(cli.get("agent-memory.enabled"), "--agent-memory.enabled");
        }
        String prop = context.sysProps() == null ? null : context.sysProps().apply("tieringkv.agent-memory.enabled");
        if (prop != null && !prop.isBlank()) {
            return parseStrictEnabledFlag(prop, "-Dtieringkv.agent-memory.enabled");
        }
        String env = context.env() == null ? null : context.env().apply("TIERING_AGENT_MEMORY_ENABLED");
        if (env != null && !env.isBlank()) {
            return parseStrictEnabledFlag(env, "TIERING_AGENT_MEMORY_ENABLED");
        }
        Path cfgFile = context.configFile();
        if (cfgFile != null && Files.isRegularFile(cfgFile)) {
            try {
                Object parsed = new org.yaml.snakeyaml.Yaml().load(Files.readString(cfgFile));
                if (parsed instanceof Map<?, ?> root) {
                    Object section = root.get("agent-memory");
                    if (section instanceof Map<?, ?> am) {
                        Object raw = am.get("enabled");
                        if (raw instanceof Boolean b) {
                            return b;
                        }
                        if (raw != null && !raw.toString().isBlank()) {
                            return parseStrictEnabledFlag(raw.toString(), "agent-memory.enabled");
                        }
                    }
                }
            } catch (Exception ignored) {
                // YAML 畸形将由后续校验或扩展自身报错，此处不吞异常伪造启用
            }
        }
        return false;
    }

    private static boolean parseStrictEnabledFlag(String raw, String source) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(source + " must be true or false");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(norm)) {
            return true;
        }
        if ("false".equals(norm)) {
            return false;
        }
        throw new IllegalArgumentException(source + " must be true or false, got: " + raw);
    }

    private static boolean hasAnyTvifFile(Path vectorDir) {
        if (vectorDir == null || !Files.isDirectory(vectorDir)) {
            return false;
        }
        try (Stream<Path> s = Files.list(vectorDir)) {
            return s.anyMatch(p -> p.getFileName().toString().endsWith(".tvif"));
        } catch (Exception ignored) {
            return false;
        }
    }
}