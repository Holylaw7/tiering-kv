package io.tieringkv.storage.wal;

import io.tieringkv.storage.WriteOp;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * WAL 管理器（ADR-0014/0016 + v6.5.0 Sharded WAL 路由层）：
 *
 * <p>v6.5.0 架构演进：
 * <ul>
 *   <li>当 {@code config.shardCount() == 1} 时保持原有单目录 {@code 000001.log} 行为，100% 兼容既有单测；</li>
 *   <li>当 {@code config.shardCount() > 1}（生产默认 16）时拆分为 16 路独立 {@link WALShard}，
 *       采用与 {@code ShardRouter} 一致的 FNV-1a 路由，彻底消除跨分片写锁竞争与 {@code futex} 唤醒风暴；</li>
 *   <li>256 桶 {@link ReentrantLock} 键锁支持批量按升序条带无死锁加锁，确保与后台淘汰/迁移严格有序；</li>
 *   <li>在线 {@link #checkpoint(MemTable)} 基于各分片无锁安全低水位向量（{@code VERSION=2}），零 STW 停顿；</li>
 *   <li>恢复期间安全关闭并重开分片句柄，彻底避免跨平台（Windows/Linux）文件截断、旧版迁移与重分片句柄冲突。</li>
 * </ul>
 */
public final class WALManager implements AutoCloseable {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(WALManager.class);
    static final String CLEAR_EPOCH_FILE = "clear.epoch";

    private final WALConfig config;
    private final int shardCount;
    private final IoUringWalSubmitter ioUringSubmitter;
    private final String ioUringFallbackReason;
    private final Object shardsLifecycleLock = new Object();
    private volatile WALShard[] shards;
    /** L1 后台分层任务屏障：FlushManager / MigrationScheduler.runBatch 持读锁，clear() 持写锁；热写路径永不触碰。 */
    private final ReentrantReadWriteLock backgroundTierLock = new ReentrantReadWriteLock();
    private final Object checkpointLock = new Object();
    private final ReentrantLock[] keyLocks = createKeyLocks();
    private final Object flusherLock = new Object();
    private final AtomicLong committedClearEpoch = new AtomicLong(0L);
    private final AtomicLong nextClearEpochFloor = new AtomicLong(0L);
    private volatile WALConfig.FsyncPolicy activeFsyncPolicy;
    private volatile boolean closed;
    private volatile boolean archiveGuardEnabled;
    private volatile WALWriter.DiskIoHook testDiskIoHook;
    /** 可选冷层持久化钩子（v7.2.1）：在采集安全低水位之后、写 checkpoint.bin 之前刷盘冷层 pending。 */
    private volatile IoAction beforeCheckpointHook;
    private final long[] archivedSequences;
    /** 仅在 L2(checkpointLock) 内维护的各分片已落盘 checkpoint (sequence, offset) 二元组下界（ADR-0403 B1-P1-6）。 */
    private final WALPosition[] committedCheckpointPositions;
    private static final long EVERY_SEC_FLUSH_INTERVAL_NANOS = 500_000_000L;
    /** 后台可唤醒异步落盘与 EVERY_SEC 定时 fdatasync 线程（Stage 3.5 / ADR-0406）。 */
    private volatile Thread flusherThread;
    private final AtomicBoolean flusherWakeRequested = new AtomicBoolean();

    public WALManager(WALConfig config) throws IOException {
        this.config = config;
        this.shardCount = config.shardCount();
        this.archivedSequences = new long[this.shardCount];
        this.committedCheckpointPositions = new WALPosition[this.shardCount];
        for (int i = 0; i < this.shardCount; i++) {
            this.committedCheckpointPositions[i] = new WALPosition(0L, 0L);
        }
        this.activeFsyncPolicy = config.fsyncPolicy();
        Files.createDirectories(config.directory());
        if (config.ioMode() == WALConfig.IoMode.IO_URING_DIRECT) {
            IoUringWalSubmitter.ProbeResult probe =
                    IoUringWalSubmitter.tryCreate(config.directory(), this.shardCount);
            this.ioUringSubmitter = probe.submitter();
            this.ioUringFallbackReason = probe.fallbackReason();
        } else {
            this.ioUringSubmitter = null;
            this.ioUringFallbackReason = IoUringWalSubmitter.FALLBACK_NONE;
        }
        try {
            long persistedEpoch = readClearEpochFile(config.directory());
            if (persistedEpoch > 0L) {
                committedClearEpoch.set(persistedEpoch);
                nextClearEpochFloor.set(persistedEpoch);
            }
            if (!hasPendingMigrationOrReshard()) {
                openShardsLocked();
            }
            if (config.fsyncPolicy() == WALConfig.FsyncPolicy.EVERY_SEC
                    || config.fsyncPolicy() == WALConfig.FsyncPolicy.NO) {
                ensureFlusherStarted();
            }
        } catch (IOException | RuntimeException ex) {
            if (this.ioUringSubmitter != null) {
                this.ioUringSubmitter.close();
            }
            throw ex;
        }
    }

    private boolean hasPendingMigrationOrReshard() throws IOException {
        List<java.nio.file.Path> shardDirs = ShardedRecoveryManager.listShardDirectories(config.directory());
        List<Long> rootLogs = RecoveryManager.listSegments(config.directory());
        if (shardCount > 1 && shardDirs.isEmpty() && !rootLogs.isEmpty()) {
            return true; // 旧版单 WAL 待平滑升级为分片 WAL
        }
        if (!shardDirs.isEmpty()) {
            int metaShards = ShardedRecoveryManager.readMetaShardCount(config.directory());
            int existing = metaShards > 0 ? metaShards : shardDirs.size();
            if (existing != shardCount) {
                return true; // wal.shards 发生变更，待归并重分片
            }
        }
        return false;
    }

    private WALShard[] ensureShardsOpen() {
        WALShard[] current = this.shards;
        if (current != null) {
            return current;
        }
        synchronized (shardsLifecycleLock) {
            if (closed) {
                throw new WalWriteException("WAL is closed", null);
            }
            if (this.shards == null) {
                try {
                    openShardsLocked();
                } catch (IOException e) {
                    throw new WalWriteException("failed to open WAL shards", e);
                }
            }
            return this.shards;
        }
    }

    private final WalFsyncLatencyWindow fsyncLatencyWindow = new WalFsyncLatencyWindow();
    private final AtomicLong recoveredVersionFloor = new AtomicLong();

    private void openShardsLocked() throws IOException {
        WALShard[] created = new WALShard[shardCount];
        boolean initFailed = true;
        try {
            if (shardCount > 1) {
                ShardedRecoveryManager.writeMeta(config.directory(), shardCount);
            }
            WALConfig.FsyncPolicy policy = this.activeFsyncPolicy;
            WALConfig.IoMode effectiveIoMode =
                    config.ioMode() == WALConfig.IoMode.IO_URING_DIRECT && this.ioUringSubmitter == null
                            ? WALConfig.IoMode.NIO
                            : config.ioMode();
            long floor = recoveredVersionFloor.get();
            for (int i = 0; i < shardCount; i++) {
                WALConfig shardCfg = config.forShard(i);
                if (shardCfg.fsyncPolicy() != policy || shardCfg.ioMode() != effectiveIoMode) {
                    shardCfg = new WALConfig(shardCfg.directory(), shardCfg.maxSegmentBytes(),
                            policy, 1, effectiveIoMode, shardCfg.preallocateSegments());
                }
                created[i] = new WALShard(i, shardCfg, this.ioUringSubmitter, this.fsyncLatencyWindow,
                        this::wakeupAsyncFlusher);
                if (floor > 0L) {
                    created[i].advanceSequenceAtLeast(floor);
                }
                if (archiveGuardEnabled) {
                    created[i].enableArchiveGuard(archivedSequences[i]);
                }
                WALWriter.DiskIoHook hook = this.testDiskIoHook;
                if (hook != null) {
                    created[i].setDiskIoHook(hook);
                }
            }
            if (shardCount > 1) {
                // v7.3.3 M1-P1-05：在全部 shard-XX 子目录创建完毕后 fsync WAL 根目录以持久化子目录项
                CheckpointManager.fsyncDirectory(config.directory());
            }
            this.shards = created;
            initFailed = false;
        } finally {
            if (initFailed) {
                for (WALShard shard : created) {
                    if (shard != null) {
                        try {
                            shard.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        }
    }

    private void closeShardsLocked() throws IOException {
        WALShard[] current = this.shards;
        if (current == null) {
            return;
        }
        this.shards = null;
        IOException firstError = null;
        for (WALShard shard : current) {
            if (shard != null) {
                try {
                    shard.close();
                } catch (IOException e) {
                    if (firstError == null) {
                        firstError = e;
                    } else {
                        firstError.addSuppressed(e);
                    }
                }
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }

    private void ensureFlusherStarted() {
        synchronized (flusherLock) {
            if (closed || (flusherThread != null && flusherThread.isAlive())) {
                return;
            }
            Thread thread = new Thread(this::runFlusherLoop, "wal-fsync");
            thread.setDaemon(true);
            this.flusherThread = thread;
            thread.start();
        }
    }

    private void wakeupAsyncFlusher() {
        if (closed) {
            return;
        }
        Thread t = this.flusherThread;
        if (t == null) {
            ensureFlusherStarted();
            t = this.flusherThread;
        }
        flusherWakeRequested.set(true);
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    private void runFlusherLoop() {
        long lastSyncNanos = System.nanoTime();
        while (!closed) {
            flusherWakeRequested.set(false);
            drainPendingAsyncAllShards();
            long now = System.nanoTime();
            if (activeFsyncPolicy == WALConfig.FsyncPolicy.EVERY_SEC
                    && (now - lastSyncNanos) >= EVERY_SEC_FLUSH_INTERVAL_NANOS) {
                flushQuietlyAllShards();
                lastSyncNanos = System.nanoTime();
            }
            if (closed || flusherWakeRequested.get()) {
                continue;
            }
            long waitNanos = activeFsyncPolicy == WALConfig.FsyncPolicy.EVERY_SEC
                    ? Math.max(1_000_000L, EVERY_SEC_FLUSH_INTERVAL_NANOS - (System.nanoTime() - lastSyncNanos))
                    : EVERY_SEC_FLUSH_INTERVAL_NANOS;
            LockSupport.parkNanos(waitNanos);
        }
    }

    private void drainPendingAsyncAllShards() {
        if (closed || activeFsyncPolicy == WALConfig.FsyncPolicy.ALWAYS) {
            return;
        }
        WALShard[] current = this.shards;
        if (current == null) {
            return;
        }
        for (WALShard shard : current) {
            if (closed) {
                return;
            }
            try {
                shard.drainPendingAsyncQuietly();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) {
                    throw vme;
                }
                LOG.error("Unexpected failure in background WAL async drain on shard {}", shard.shardId(), t);
            }
        }
    }

    public int shardCount() {
        return shardCount;
    }

    public int routeShard(byte[] key) {
        return WalShardRouter.route(key, shardCount);
    }

    public WALConfig.FsyncPolicy fsyncPolicy() {
        return activeFsyncPolicy;
    }

    /** 运行期切换 WAL fsync 策略（供 CONFIG SET appendfsync 接线）。 */
    public void setFsyncPolicy(WALConfig.FsyncPolicy policy) {
        if (policy == null) {
            throw new IllegalArgumentException("policy required");
        }
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        this.activeFsyncPolicy = policy;
        WALShard[] current = ensureShardsOpen();
        for (WALShard shard : current) {
            shard.setFsyncPolicy(policy);
        }
        if (policy == WALConfig.FsyncPolicy.EVERY_SEC || policy == WALConfig.FsyncPolicy.NO) {
            ensureFlusherStarted();
            wakeupAsyncFlusher();
        }
    }

    /** 后台定时落盘：逐分片独立刷盘，互不阻塞其他分片。 */
    private void flushQuietlyAllShards() {
        if (closed || activeFsyncPolicy != WALConfig.FsyncPolicy.EVERY_SEC) {
            return;
        }
        WALShard[] current = this.shards;
        if (current == null) {
            return;
        }
        for (WALShard shard : current) {
            if (closed) {
                return;
            }
            try {
                shard.flushQuietly();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) {
                    throw vme;
                }
                LOG.error("Unexpected failure in background WAL EVERY_SEC flush on shard {}", shard.shardId(), t);
            }
        }
    }

    /** 追加单条记录（按 key 路由到对应分片 WAL）。 */
    public void append(WALEntry entry) {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        // v7.3.3 M1-P2-08：多分片模式下严禁单分片裸写 CLEAR_ALL（空 key 恒落单分片且不更新 clear.epoch，恢复时会被忽略）
        if (entry != null && entry.operation() == WALEntry.Operation.CLEAR_ALL && shardCount > 1) {
            throw new IllegalArgumentException(
                    "CLEAR_ALL cannot be appended to a single shard when shardCount=" + shardCount
                            + "; use WALStorageEngine.clear() or appendClearBarrierAllShards()");
        }
        int shardId = WalShardRouter.route(entry.key(), shardCount);
        ensureShardsOpen()[shardId].append(entry);
    }

    /** 零分配单条追加并登记在途应用低水位（供 WALStorageEngine 使用）。 */
    long appendSingleAndTrack(
            int shardId,
            WALEntry.Operation op,
            long timestamp,
            byte[] key,
            byte[] value,
            long ttlMillis) {
        return ensureShardsOpen()[shardId].appendSingleAndTrack(op, timestamp, key, value, ttlMillis, true);
    }

    /** 同分片零拷贝批量追加并登记低水位（v6.5.0 Phase 2 核心热路径）。 */
    long appendBatchAndTrack(int shardId, List<WriteOp> ops, long nowMillis) {
        return ensureShardsOpen()[shardId].appendBatchAndTrack(ops, nowMillis);
    }

    void completeApply(int shardId, long applyToken) {
        WALShard[] current = this.shards;
        if (current != null) {
            current[shardId].completeApply(applyToken);
        }
    }

    /** Group Commit / 写批累计提交批次数（用于观测与基准验证）。 */
    public long groupCommitBatches() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long sum = 0;
        for (WALShard shard : current) {
            sum += shard.writeBatches();
        }
        return sum;
    }

    /** Group Commit / 写批累计提交记录条数（用于观测与基准验证）。 */
    public long groupCommitRecords() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long sum = 0;
        for (WALShard shard : current) {
            sum += shard.writeRecords();
        }
        return sum;
    }

    public long totalBytesWritten() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long sum = 0;
        for (WALShard shard : current) {
            sum += shard.bytesWritten();
        }
        return sum;
    }

    /** 累计 WAL 写/刷盘/滚动 I/O 失败次数（ADR-0404 B2-P1-12，供 Prometheus 监控与告警）。 */
    public long totalWriteErrors() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long sum = 0L;
        for (WALShard shard : current) {
            sum += shard.writeErrors();
        }
        return sum;
    }

    public long totalFsyncCount() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long sum = 0;
        for (WALShard shard : current) {
            sum += shard.fsyncCount();
        }
        return sum;
    }

    public long totalFsyncNanos() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long sum = 0;
        for (WALShard shard : current) {
            sum += shard.fsyncTotalNanos();
        }
        return sum;
    }

    public long maxFsyncNanos() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long max = 0;
        for (WALShard shard : current) {
            max = Math.max(max, shard.fsyncMaxNanos());
        }
        return max;
    }

    /** 最近 5s 滑动窗口聚合 WAL fsync P99 耗时（纳秒），供自适应 Compaction 刹车与 /metrics 观测。 */
    public long recentFsyncP99Nanos() {
        return fsyncLatencyWindow.p99Nanos();
    }

    public String activeIoBackend() {
        WALShard[] current = this.shards;
        if (current != null && current.length > 0) {
            return current[0].activeIoBackend();
        }
        return ioUringSubmitter != null ? "io_uring-direct" : "nio";
    }

    public WALConfig.IoMode configuredIoMode() {
        return config.ioMode();
    }

    public String activeIoMode() {
        String backend = activeIoBackend();
        if ("io_uring-direct".equals(backend)) {
            return "io_uring_direct";
        }
        if ("nio-direct".equals(backend)) {
            return "direct";
        }
        return "nio";
    }

    public String ioFallbackReason() {
        if (config.ioMode() == WALConfig.IoMode.IO_URING_DIRECT) {
            return ioUringFallbackReason;
        }
        if (config.ioMode() == WALConfig.IoMode.DIRECT && !"nio-direct".equals(activeIoBackend())) {
            return "fs_direct_unsupported";
        }
        return IoUringWalSubmitter.FALLBACK_NONE;
    }

    public boolean isIoUringActive() {
        return ioUringSubmitter != null && "io_uring-direct".equals(activeIoBackend());
    }

    public long ioUringSubmissionsTotal() {
        return ioUringSubmitter == null ? 0L : ioUringSubmitter.submissionsTotal();
    }

    public long ioUringSqesTotal() {
        return ioUringSubmitter == null ? 0L : ioUringSubmitter.sqesTotal();
    }

    public int ioUringRingDepth() {
        return ioUringSubmitter == null ? 0 : ioUringSubmitter.ringDepth();
    }

    IoUringWalSubmitter ioUringSubmitterForTesting() {
        return ioUringSubmitter;
    }

    public boolean preallocateEnabled() {
        WALShard[] current = this.shards;
        return current != null && current.length > 0 && current[0].isPreallocated();
    }

    public void flushAndForce() {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        for (WALShard shard : ensureShardsOpen()) {
            shard.flushAndForce();
        }
    }

    /**
     * 屏障外排空全部分片的切面前暂存缓冲并强制 {@code fdatasync}（Wave 5B-2 / P1-07）：
     * 仅持 {@code L5a(ioLock)} 执行磁盘落盘，不阻塞切面后热写进入新 {@code stageBuffer}。
     */
    public void flushPendingCutBuffersAndForce() {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        for (WALShard shard : ensureShardsOpen()) {
            shard.flushPendingCutBuffersAndForce();
        }
    }

    void setDiskIoHookForTesting(WALWriter.DiskIoHook hook) {
        this.testDiskIoHook = hook;
        WALShard[] current = this.shards;
        if (current != null) {
            for (WALShard shard : current) {
                shard.setDiskIoHook(hook);
            }
        }
    }

    int totalPendingCutChunksForTesting() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0;
        }
        int total = 0;
        for (WALShard shard : current) {
            total += shard.pendingCutChunkCount();
        }
        return total;
    }

    public void rotate() {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        for (WALShard shard : ensureShardsOpen()) {
            shard.rotate();
        }
    }

    /** 当前写位置（单分片场景返回分片 0 位点）。 */
    public WALPosition position() {
        return ensureShardsOpen()[0].position();
    }

    /**
     * 启用 WAL 归档安全水位守卫（ADR-0377）：阻止 {@code pruneSegmentsBefore} 抢删任何尚未落入 ArchiveStore 的封闭段。
     */
    public void enableArchiveGuard(long[] initialArchivedPerShard) {
        synchronized (shardsLifecycleLock) {
            this.archiveGuardEnabled = true;
            if (initialArchivedPerShard != null) {
                int len = Math.min(shardCount, initialArchivedPerShard.length);
                for (int i = 0; i < len; i++) {
                    archivedSequences[i] = Math.max(archivedSequences[i], initialArchivedPerShard[i]);
                }
            }
            WALShard[] current = this.shards;
            if (current != null) {
                for (int i = 0; i < current.length; i++) {
                    current[i].enableArchiveGuard(archivedSequences[i]);
                }
            }
        }
    }

    /** 推进指定分片的已持久归档段序号水位，并允许安全补清先前被守卫延后的旧段。 */
    public void markShardArchived(int shardId, long sequence) {
        validateShardId(shardId);
        synchronized (shardsLifecycleLock) {
            archivedSequences[shardId] = Math.max(archivedSequences[shardId], sequence);
            WALShard[] current = this.shards;
            if (current != null) {
                current[shardId].markArchivedSequence(sequence);
            }
        }
    }

    public long archivedSequence(int shardId) {
        validateShardId(shardId);
        WALShard[] current = this.shards;
        if (current != null) {
            return current[shardId].archivedThroughSequence();
        }
        synchronized (shardsLifecycleLock) {
            return archivedSequences[shardId];
        }
    }

    /** 返回指定分片当前磁盘上现存最小段号（含已封口段与活跃段，ADR-0403 B1-P1-5）。 */
    public long minLocalSegmentSequence(int shardId) throws IOException {
        validateShardId(shardId);
        return ensureShardsOpen()[shardId].minSegmentSequence();
    }

    /** 返回指定分片当前严格早于活跃段号的全部已封口不可变段序号（升序）。 */
    public List<Long> listSealedSegments(int shardId) throws IOException {
        validateShardId(shardId);
        return ensureShardsOpen()[shardId].listSealedSegmentSequences();
    }

    public Path shardSegmentPath(int shardId, long sequence) {
        validateShardId(shardId);
        return ensureShardsOpen()[shardId].segmentPath(sequence);
    }

    public Path shardDirectory(int shardId) {
        validateShardId(shardId);
        return ensureShardsOpen()[shardId].shardDirectory();
    }

    /** 封口指定分片当前活跃段以供归档（includeEmpty=false 时仅滚动非空活跃段）。 */
    public boolean rotateShardForArchive(int shardId, boolean includeEmpty) {
        validateShardId(shardId);
        if (closed) {
            return false;
        }
        return ensureShardsOpen()[shardId].rotateForArchive(includeEmpty);
    }

    private void validateShardId(int shardId) {
        if (shardId < 0 || shardId >= shardCount) {
            throw new IllegalArgumentException("invalid shardId " + shardId + " for shardCount=" + shardCount);
        }
    }

    /** 返回全部分片当前写位置向量。 */
    public List<WALPosition> shardPositions() {
        WALShard[] current = ensureShardsOpen();
        List<WALPosition> list = new ArrayList<>(shardCount);
        for (WALShard shard : current) {
            list.add(shard.position());
        }
        return list;
    }

    /** 已跨全部分片持久提交的最高 CLEAR_ALL 纪元（用于冷层 Manifest v2 对账）。 */
    public long committedClearEpoch() {
        return committedClearEpoch.get();
    }

    /** 下一次 clear() 分配纪元的单调下界（含恢复扫描到的撕裂未提交纪元与冷层纪元）。 */
    public long nextClearEpochFloor() {
        return nextClearEpochFloor.get();
    }

    /** 由冷层启动对账同步推进纪元下界，确保重启后绝不复用任何历史已提交或已落冷纪元。 */
    public void advanceEpochFloor(long floor) {
        if (floor > 0L) {
            nextClearEpochFloor.accumulateAndGet(floor, Math::max);
        }
    }

    @FunctionalInterface
    public interface IoSupplier<T> {
        T get() throws IOException;
    }

    /** L1 后台读锁：供 FlushManager.flush() 使用，与 clear() 互斥且不影响热路径吞吐。 */
    public <T> T withBackgroundTierReadLock(IoSupplier<T> action) throws IOException {
        backgroundTierLock.readLock().lock();
        try {
            return action.get();
        } finally {
            backgroundTierLock.readLock().unlock();
        }
    }

    /** L1 后台读锁：供 MigrationScheduler.runBatch() 使用。 */
    public void withBackgroundTierReadLock(Runnable action) {
        backgroundTierLock.readLock().lock();
        try {
            action.run();
        } finally {
            backgroundTierLock.readLock().unlock();
        }
    }

    public WALConfig config() {
        return config;
    }

    public Path directory() {
        return config.directory();
    }

    /**
     * 独占清空屏障（严格遵循 7 层无环锁序 L1.writeLock -> L2(checkpointLock) -> L3(keyLocks[0..255])）：
     * 全部三层锁均支持可重入，供 TieringReadStorageEngine 与 WALStorageEngine 共用同一屏障。
     */
    public void runUnderClearBarrier(Runnable action) {
        backgroundTierLock.writeLock().lock();
        try {
            synchronized (checkpointLock) {
                int locked = 0;
                try {
                    for (int i = 0; i < keyLocks.length; i++) {
                        lockKeyStripe(i);
                        locked++;
                    }
                    action.run();
                } finally {
                    for (int i = locked - 1; i >= 0; i--) {
                        unlockKeyStripe(i);
                    }
                }
            }
        } finally {
            backgroundTierLock.writeLock().unlock();
        }
    }

    /**
     * 真一致物理快照切面状态（ADR-0376）：在 {@code L1.W -> L2 -> L3[0..255]} 微秒级屏障内采集。
     */
    public record WalCutState(
            long clearEpoch,
            int shardCount,
            List<WALPosition> shardPositions) {
        public WalCutState {
            shardPositions = List.copyOf(shardPositions);
        }
    }

    /** 在一致切面屏障内执行的纯内存捕获动作（严禁磁盘 I/O 与全表遍历）。 */
    @FunctionalInterface
    public interface ConsistentCutAction<T> {
        T capture(WalCutState walState) throws IOException;
    }

    /** 仅持 L2(checkpointLock) 串行执行动作（供快照兼容刷新 checkpoint.bin / META 与 FlushManager / CLEAR_ALL 互斥）。 */
    @FunctionalInterface
    public interface IoAction {
        void run() throws IOException;
    }

    /**
     * 物理快照 WAL 段 Pin 句柄（v7.2.1）：持有期间阻止 {@code checkpoint()} 与 {@code clearAll()} 裁剪
     * {@code >= minSequences[shard]} 的 WAL 段；释放时安全补清此前因 Pin 延迟的旧封闭段。
     */
    public static final class WalSegmentPin implements AutoCloseable {
        private final WALShard[] pinnedShards;
        private final long[] minSequences;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private WalSegmentPin(WALShard[] pinnedShards, long[] minSequences) {
            this.pinnedShards = pinnedShards;
            this.minSequences = minSequences;
        }

        /** 屏障内异常回滚专用：仅在 L5b(shardLock) 解除 Pin，绝不触碰 L5a I/O 锁。 */
        public void releaseWithoutIo() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            for (int i = 0; i < pinnedShards.length && i < minSequences.length; i++) {
                pinnedShards[i].unpinSegments(minSequences[i], false);
            }
        }

        @Override
        public void close() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            for (int i = 0; i < pinnedShards.length && i < minSequences.length; i++) {
                pinnedShards[i].unpinSegments(minSequences[i], true);
            }
        }
    }

    /**
     * 为并发物理快照纯内存 Pin 住各分片 {@code >= positions[i].sequence()} 的 WAL 段（零磁盘 I/O，仅持 L5b）。
     */
    public WalSegmentPin pinSegmentsFrom(List<WALPosition> positions) {
        WALShard[] current = ensureShardsOpen();
        long[] mins = new long[current.length];
        for (int i = 0; i < current.length; i++) {
            long seq = (positions != null && i < positions.size())
                    ? Math.max(1L, positions.get(i).sequence())
                    : 1L;
            mins[i] = seq;
            current[i].pinSegmentsFrom(seq);
        }
        return new WalSegmentPin(current, mins);
    }

    /** 注册冷层持久化前置钩子（如 {@code cold::flushPending}），保障停机与在线 checkpoint 先刷冷层再裁剪 WAL。 */
    public void setBeforeCheckpointHook(IoAction hook) {
        this.beforeCheckpointHook = hook;
    }

    /** 累计安全裁剪的旧封闭 WAL 段总数（含 checkpoint 与 clearAll 触发）。 */
    public long prunedSegmentsTotal() {
        WALShard[] current = this.shards;
        if (current == null) {
            return 0L;
        }
        long total = 0L;
        for (WALShard shard : current) {
            total += shard.prunedSegments();
        }
        return total;
    }

    public void runUnderCheckpointLock(IoAction action) throws IOException {
        synchronized (checkpointLock) {
            action.run();
        }
    }

    private static boolean isStrictlyNewer(WALPosition a, WALPosition b) {
        return a.sequence() > b.sequence()
                || (a.sequence() == b.sequence() && a.offset() > b.offset());
    }

    private static WALPosition maxPosition(WALPosition a, WALPosition b) {
        return isStrictlyNewer(a, b) ? a : b;
    }

    /**
     * 仅在未发生新 {@code CLEAR_ALL} 且磁盘上尚未落盘更新的 {@code (sequence, offset)} {@code checkpoint.bin}
     * 时执行兼容同步，防止并发物理快照收尾把 {@code walDir/checkpoint.bin} 回退覆盖到较旧位点（v7.2.1 + ADR-0403 B1-P1-6）。
     */
    public boolean syncCompatCheckpointIfNotOlder(
            long expectedClearEpoch,
            List<WALPosition> snapshotPositions,
            IoAction syncAction) throws IOException {
        synchronized (checkpointLock) {
            if (committedClearEpoch.get() != expectedClearEpoch) {
                return false;
            }
            if (snapshotPositions != null && snapshotPositions.size() == shardCount) {
                for (int i = 0; i < shardCount; i++) {
                    if (isStrictlyNewer(committedCheckpointPositions[i], snapshotPositions.get(i))) {
                        return false;
                    }
                }
            }
            syncAction.run();
            if (snapshotPositions != null && snapshotPositions.size() == shardCount) {
                for (int i = 0; i < shardCount; i++) {
                    committedCheckpointPositions[i] = maxPosition(
                            committedCheckpointPositions[i], snapshotPositions.get(i));
                }
            }
            return true;
        }
    }

    /**
     * 在物理快照提交且冷层 {@code flushPending()} 落盘后，安全裁剪严格早于已提交切面段号的旧封闭 WAL 段；
     * 内部仍严格受 {@code ADR-0377} 归档水位、并发快照 Pin 与活跃段保护（v7.2.1）。
     */
    public int pruneSegmentsAfterCommittedCheckpoint(
            long expectedClearEpoch,
            List<WALPosition> committedPositions) {
        if (committedPositions == null || committedPositions.isEmpty()) {
            return 0;
        }
        synchronized (checkpointLock) {
            if (closed || committedClearEpoch.get() != expectedClearEpoch) {
                return 0;
            }
            WALShard[] current = this.shards;
            if (current == null || committedPositions.size() != current.length) {
                return 0;
            }
            int deleted = 0;
            for (int i = 0; i < current.length; i++) {
                WALPosition pos = committedPositions.get(i);
                if (!isStrictlyNewer(pos, committedCheckpointPositions[i])) {
                    deleted += current[i].pruneSegmentsBefore(pos.sequence());
                }
            }
            return deleted;
        }
    }

    /** 带精确写屏障持锁耗时（微秒，仅计 L3[0..255] 热写阻塞区间）的切面捕获结果。 */
    public record ConsistentCutResult<T>(T value, long barrierHoldMicros) {
    }

    /**
     * 在严格无环锁序（{@code L1.W -> L2 -> L3[0..255]}）内采集分片 WAL 精确位点与 {@code clearEpoch}，
     * 并原子执行调用方的内存切面捕获动作（MemTable COW / Cold Pin / Vector COW）。
     */
    public <T> T runUnderConsistentCutBarrier(ConsistentCutAction<T> action) throws IOException {
        return runUnderConsistentCutBarrierTimed(action).value();
    }

    /** 同 {@link #runUnderConsistentCutBarrier}，同时返回精确的 {@code L3[0..255]} 热写阻塞持锁微秒数。 */
    public <T> ConsistentCutResult<T> runUnderConsistentCutBarrierTimed(ConsistentCutAction<T> action)
            throws IOException {
        if (action == null) {
            throw new IllegalArgumentException("action required");
        }
        backgroundTierLock.writeLock().lock();
        try {
            synchronized (checkpointLock) {
                int locked = 0;
                long writeBarrierStartNanos = System.nanoTime();
                T result;
                try {
                    for (int i = 0; i < keyLocks.length; i++) {
                        lockKeyStripe(i);
                        locked++;
                    }
                    WALShard[] current = ensureShardsOpen();
                    List<WALPosition> positions = new ArrayList<>(current.length);
                    for (WALShard shard : current) {
                        positions.add(shard.captureCutPositionNoIo());
                    }
                    WalCutState walState = new WalCutState(
                            committedClearEpoch.get(),
                            shardCount,
                            positions);
                    result = action.capture(walState);
                } finally {
                    for (int i = locked - 1; i >= 0; i--) {
                        unlockKeyStripe(i);
                    }
                }
                long holdMicros = Math.max(0L, (System.nanoTime() - writeBarrierStartNanos) / 1_000L);
                return new ConsistentCutResult<>(result, holdMicros);
            }
        } finally {
            backgroundTierLock.writeLock().unlock();
        }
    }

    private void lockKeyStripe(int index) {
        keyLocks[index].lock();
    }

    private void unlockKeyStripe(int index) {
        keyLocks[index].unlock();
    }

    /**
     * 向全部 S 个 WAL 分片严格升序持有 L5a(ioLock[0..S-1]) -> L5b(shardLock[0..S-1]) 写入 46B {@code CLEAR_ALL(epoch)}
     * 并强制 {@code fdatasync}。若任一分片失败立即抛异常且不更新 {@code committedClearEpoch} / {@code clear.epoch}。
     */
    ClearBarrierCommit appendClearBarrierAllShards(long timestamp) {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        WALShard[] current = ensureShardsOpen();
        int ioLockedCount = 0;
        int shardLockedCount = 0;
        long epoch = 0L;
        long[] clearSeqs = new long[current.length];
        List<WALPosition> postPositions = new ArrayList<>(current.length);
        IOException clearIoErr = null;
        WALShard failedShard = null;
        try {
            for (int i = 0; i < current.length; i++) {
                current[i].lockIo();
                ioLockedCount++;
            }
            for (int i = 0; i < current.length; i++) {
                current[i].lockShard();
                shardLockedCount++;
            }
            if (closed) {
                throw new WalWriteException("WAL is closed", null);
            }
            epoch = nextClearEpochFloor.incrementAndGet();
            for (int i = 0; i < current.length; i++) {
                try {
                    WALShard.ShardClearPosition pos = current[i].appendClearBarrierLocked(epoch, timestamp);
                    clearSeqs[i] = pos.clearSegmentSequence();
                    postPositions.add(pos.postPosition());
                } catch (IOException e) {
                    clearIoErr = e;
                    failedShard = current[i];
                    break;
                }
            }
        } finally {
            for (int i = shardLockedCount - 1; i >= 0; i--) {
                current[i].unlockShard();
            }
            for (int i = ioLockedCount - 1; i >= 0; i--) {
                current[i].unlockIo();
            }
        }
        if (clearIoErr != null) {
            failedShard.recordWriteError("clear_all barrier", clearIoErr);
            throw new WalWriteException("WAL clear_all barrier append failed on shard " + failedShard.shardId(), clearIoErr);
        }
        committedClearEpoch.accumulateAndGet(epoch, Math::max);
        try {
            writeClearEpochFile(config.directory(), epoch);
        } catch (IOException e) {
            if (current.length > 0) {
                current[0].recordWriteError("clear.epoch persist", e);
            }
            throw new WalWriteException("WAL clear.epoch persist failed", e);
        }
        return new ClearBarrierCommit(epoch, clearSeqs, List.copyOf(postPositions));
    }

    /**
     * 在冷层与热层均已完成清空后，收尾更新既有 checkpoint.bin（若已存在）并安全清理严格早于 clearSeq[i] 的封闭旧段。
     */
    void finalizeClearPostStorage(ClearBarrierCommit commit) {
        Path cpFile = config.directory().resolve("checkpoint.bin");
        if (Files.exists(cpFile)) {
            try {
                if (shardCount == 1) {
                    CheckpointManager.write(config.directory(), commit.postPositions().get(0), List.of());
                } else {
                    CheckpointManager.writeSharded(config.directory(), commit.postPositions(), List.of());
                    ShardedRecoveryManager.writeMeta(config.directory(), shardCount);
                }
            } catch (IOException ignored) {
                // CLEAR_ALL(epoch) 已全分片 fdatasync 落盘，旧 checkpoint 恢复时会被屏障自动作废
            }
        }
        WALShard[] current = this.shards;
        if (current != null) {
            long[] clearSeqs = commit.clearSegmentSequences();
            List<WALPosition> postPos = commit.postPositions();
            for (int i = 0; i < current.length && i < clearSeqs.length; i++) {
                if (i < postPos.size()) {
                    committedCheckpointPositions[i] = maxPosition(
                            committedCheckpointPositions[i], postPos.get(i));
                }
                current[i].pruneSegmentsBefore(clearSeqs[i]);
            }
        }
    }

    record ClearBarrierCommit(long epoch, long[] clearSegmentSequences, List<WALPosition> postPositions) {
    }

    static long readClearEpochFile(Path directory) {
        Path file = directory.resolve(CLEAR_EPOCH_FILE);
        if (!Files.exists(file)) {
            return 0L;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.startsWith("clearEpoch=")) {
                    long parsed = Long.parseLong(trimmed.substring("clearEpoch=".length()).trim());
                    return Math.max(0L, parsed);
                }
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    public static void writeClearEpochFile(Path directory, long epoch) throws IOException {
        Files.createDirectories(directory);
        Path tmp = directory.resolve(CLEAR_EPOCH_FILE + ".tmp");
        byte[] bytes = ("clearEpoch=" + epoch + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(tmp,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer src = ByteBuffer.wrap(bytes);
            while (src.hasRemaining()) {
                ch.write(src);
            }
            ch.force(true);
        }
        Path target = directory.resolve(CLEAR_EPOCH_FILE);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        CheckpointManager.fsyncDirectory(directory);
    }

    public RecoveryManager.RecoveryStats recover(MemTable memTable) throws IOException {
        return recoverFrom(memTable, null);
    }

    /** 从指定单位置之后恢复（v1 checkpoint 兼容接口）。 */
    public RecoveryManager.RecoveryStats recoverFrom(
            MemTable memTable, long startSequence, long startOffset) throws IOException {
        CheckpointManager.Checkpoint cp = new CheckpointManager.Checkpoint(
                startSequence, startOffset, List.of());
        return recoverFrom(memTable, cp);
    }

    /**
     * 从 v1 或 v2 Checkpoint 位点向量并行恢复全部 WAL 分片：
     * 恢复前安全关闭活跃句柄以支持无冲突截断/迁移/重分片，恢复后重开分片句柄；
     * 若发生了旧版升级或重分片（ADR-0403 B1-P1-3），严格采用两阶段 Checkpoint-Before-Archive：
     * 先原子落盘新布局 {@code checkpoint.bin}，确认成功后再搬迁旧日志/旧分片目录并写新 {@code META}。
     */
    public RecoveryManager.RecoveryStats recoverFrom(
            MemTable memTable, CheckpointManager.Checkpoint checkpoint) throws IOException {
        RecoveryManager.RecoveryStats stats;
        synchronized (shardsLifecycleLock) {
            boolean migratedOrResharded = hasPendingMigrationOrReshard();
            closeShardsLocked();
            ShardedRecoveryManager.PendingMigrationArchive pendingArchive = null;
            if (shardCount == 1 && ShardedRecoveryManager.listShardDirectories(config.directory()).isEmpty()) {
                long seq = checkpoint == null ? 0L : checkpoint.segmentSequence();
                long off = checkpoint == null ? 0L : checkpoint.offset();
                stats = new RecoveryManager(config).recoverFrom(memTable, seq, off);
            } else {
                ShardedRecoveryManager.DeferredRecoveryResult deferred =
                        new ShardedRecoveryManager(config).recoverFromDeferred(memTable, checkpoint);
                stats = deferred.stats();
                pendingArchive = deferred.pendingArchive();
            }
            long recoveredCommitted = stats.committedClearEpoch();
            long recoveredMaxObserved = stats.maxObservedClearEpoch();
            long prevCommitted = committedClearEpoch.get();
            if (recoveredCommitted > 0L) {
                committedClearEpoch.accumulateAndGet(recoveredCommitted, Math::max);
            }
            long observedFloor = Math.max(recoveredCommitted, recoveredMaxObserved);
            if (observedFloor > 0L) {
                nextClearEpochFloor.accumulateAndGet(observedFloor, Math::max);
            }
            if (recoveredCommitted > prevCommitted) {
                try {
                    writeClearEpochFile(config.directory(), committedClearEpoch.get());
                } catch (IOException ignored) {
                    // 只读文件系统恢复演练下容忍元文件跳过
                }
            }
            if (migratedOrResharded && pendingArchive != null) {
                // Phase 1 提交点：在移动旧 WAL 或覆写 META 之前，先原子持久化新布局 checkpoint.bin
                if (!pendingArchive.checkpointAlreadyCommitted() && memTable != null) {
                    writeMigrationCommitCheckpoint(memTable);
                }
                // Phase 2 收尾：checkpoint.bin 已安全落盘，现在归档旧日志/旧目录并写入新 META
                pendingArchive.commitArchiveAndMeta();
            } else if (checkpoint != null && checkpoint.shardPositions() != null
                    && checkpoint.shardPositions().size() == shardCount) {
                synchronized (checkpointLock) {
                    for (int i = 0; i < shardCount; i++) {
                        committedCheckpointPositions[i] = maxPosition(
                                committedCheckpointPositions[i], checkpoint.shardPositions().get(i));
                    }
                }
            }
            if (checkpoint != null && checkpoint.entries() != null) {
                long cpMaxVer = 0L;
                for (KeyValueEntry entry : checkpoint.entries()) {
                    if (entry != null && entry.version() > cpMaxVer) {
                        cpMaxVer = entry.version();
                    }
                }
                if (cpMaxVer > 0L) {
                    recoveredVersionFloor.accumulateAndGet(cpMaxVer, Math::max);
                }
            }
            openShardsLocked();
        }
        return stats;
    }

    /** 两阶段升级/重分片提交点：执行前置钩子并将完整 MemTable 写入新 shardCount 的初始位点 checkpoint.bin。 */
    private void writeMigrationCommitCheckpoint(MemTable memTable) throws IOException {
        synchronized (checkpointLock) {
            IoAction hook = this.beforeCheckpointHook;
            if (hook != null) {
                hook.run();
            }
            List<KeyValueEntry> entries = new ArrayList<>();
            try (var iterator = memTable.iterator()) {
                while (iterator.hasNext()) {
                    entries.add(iterator.next());
                }
            }
            List<WALPosition> initialPositions = new ArrayList<>(shardCount);
            for (int i = 0; i < shardCount; i++) {
                initialPositions.add(new WALPosition(1L, 0L));
            }
            if (shardCount == 1) {
                CheckpointManager.write(config.directory(), initialPositions.get(0), entries);
            } else {
                CheckpointManager.writeSharded(config.directory(), initialPositions, entries);
            }
            for (int i = 0; i < shardCount; i++) {
                committedCheckpointPositions[i] = maxPosition(
                        committedCheckpointPositions[i], initialPositions.get(i));
            }
        }
    }

    /**
     * 在线 Checkpoint 与旧 WAL 段安全裁剪（ADR-0016 + v6.5.0 低水位向量无 STW + v7.2.1）：
     * 1) 逐分片采集安全低水位（包含在途未 apply 写/冷层删的最小起始位点），无全局锁停顿；
     * 2) 若接线了冷层持久化钩子（{@code cold::flushPending}），先将所有早于低水位的冷层待刷墓碑/条目落盘；
     * 3) 无锁遍历 MemTable 快照并原子写盘 + {@code fsync} {@code checkpoint.bin}（含目录 {@code fsync}）；
     * 4) 仅在前三步全部成功后，安全裁剪严格早于低水位段号的旧封闭段（受归档水位、快照 Pin 与活跃段三重保护）。
     */
    public void checkpoint(MemTable memTable) throws IOException {
        checkpoint(memTable, null);
    }

    /** 同 {@link #checkpoint(MemTable)}，允许调用方显式传入在采集安全低水位之后、写盘之前执行的冷层刷盘钩子。 */
    public void checkpoint(MemTable memTable, IoAction preWriteHook) throws IOException {
        synchronized (checkpointLock) {
            WALShard[] current = ensureShardsOpen();
            List<WALPosition> safePositions = new ArrayList<>(shardCount);
            for (WALShard shard : current) {
                safePositions.add(shard.safeCheckpointPosition());
            }
            IoAction effectiveHook = preWriteHook != null ? preWriteHook : this.beforeCheckpointHook;
            if (effectiveHook != null) {
                effectiveHook.run();
            }
            List<KeyValueEntry> entries = new ArrayList<>();
            try (var iterator = memTable.iterator()) {
                while (iterator.hasNext()) {
                    entries.add(iterator.next());
                }
            }
            if (shardCount == 1) {
                CheckpointManager.write(config.directory(), safePositions.get(0), entries);
            } else {
                CheckpointManager.writeSharded(config.directory(), safePositions, entries);
                ShardedRecoveryManager.writeMeta(config.directory(), shardCount);
            }
            for (int i = 0; i < current.length; i++) {
                WALPosition safePos = safePositions.get(i);
                committedCheckpointPositions[i] = maxPosition(committedCheckpointPositions[i], safePos);
                current[i].pruneSegmentsBefore(safePos.sequence());
            }
        }
    }

    /** 按键分片互斥（256 桶），用于协调热写路径与后台淘汰/迁移的 WAL 顺序。 */
    public <T> T withKeyLock(byte[] key, Supplier<T> action) {
        ReentrantLock lock = keyLocks[WalShardRouter.keyStripe(key)];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public void withKeyLock(byte[] key, Runnable action) {
        ReentrantLock lock = keyLocks[WalShardRouter.keyStripe(key)];
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    /** 查询当前线程是否已持有指定键对应的 L3 键锁（用于禁止在持 L3 锁期间阻塞等待背压，v6.5.1 P0-11）。 */
    public boolean isKeyLockHeldByCurrentThread(byte[] key) {
        if (key == null) {
            return false;
        }
        return keyLocks[WalShardRouter.keyStripe(key)].isHeldByCurrentThread();
    }

    /**
     * 双键按严格升序 L3 条带（0..255）加锁（ADR-0404 RENAME 跨分片无死锁红线）：
     * 同条带仅加锁一次，异条带严格先锁低号再锁高号，与 {@link #withBatchKeyLocks} / {@link #runUnderClearBarrier} 锁序完全一致。
     */
    public <T> T withDualKeyLock(byte[] key1, byte[] key2, Supplier<T> action) {
        int s1 = WalShardRouter.keyStripe(key1);
        int s2 = WalShardRouter.keyStripe(key2);
        if (s1 == s2) {
            ReentrantLock lock = keyLocks[s1];
            lock.lock();
            try {
                return action.get();
            } finally {
                lock.unlock();
            }
        }
        int first = Math.min(s1, s2);
        int second = Math.max(s1, s2);
        ReentrantLock lock1 = keyLocks[first];
        ReentrantLock lock2 = keyLocks[second];
        lock1.lock();
        try {
            lock2.lock();
            try {
                return action.get();
            } finally {
                lock2.unlock();
            }
        } finally {
            lock1.unlock();
        }
    }

    /**
     * 批量按键条带严格升序加锁（DAG 零死锁保证）：
     * 利用 256-bit 位图去重并按 0..255 升序依次加锁；因 16 分片 FNV-1a 与 256 桶同源，
     * 同分片批次至多触及 16 个独占条带，零跨分片竞争、零堆分配。
     */
    long withBatchKeyLocks(List<WriteOp> ops, LongSupplier action) {
        long w0 = 0L, w1 = 0L, w2 = 0L, w3 = 0L;
        for (int i = 0; i < ops.size(); i++) {
            int stripe = WalShardRouter.keyStripe(ops.get(i).key());
            int word = stripe >>> 6;
            long bit = 1L << (stripe & 63);
            switch (word) {
                case 0 -> w0 |= bit;
                case 1 -> w1 |= bit;
                case 2 -> w2 |= bit;
                default -> w3 |= bit;
            }
        }
        lockWord(w0, 0);
        try {
            lockWord(w1, 64);
            try {
                lockWord(w2, 128);
                try {
                    lockWord(w3, 192);
                    try {
                        return action.getAsLong();
                    } finally {
                        unlockWord(w3, 192);
                    }
                } finally {
                    unlockWord(w2, 128);
                }
            } finally {
                unlockWord(w1, 64);
            }
        } finally {
            unlockWord(w0, 0);
        }
    }

    private void lockWord(long mask, int baseIndex) {
        long m = mask;
        while (m != 0L) {
            int bit = Long.numberOfTrailingZeros(m);
            keyLocks[baseIndex + bit].lock();
            m &= (m - 1L);
        }
    }

    private void unlockWord(long mask, int baseIndex) {
        long m = mask;
        while (m != 0L) {
            int bit = Long.numberOfTrailingZeros(m);
            keyLocks[baseIndex + bit].unlock();
            m &= (m - 1L);
        }
    }

    private static ReentrantLock[] createKeyLocks() {
        ReentrantLock[] locks = new ReentrantLock[256];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    /** 是否存在任意分片已锁存后台 I/O 故障（如 ENOSPC），供管理面 {@code /readyz} 感知写不可用（P1-12）。 */
    public boolean hasLatchedWriteError() {
        WALShard[] current = this.shards;
        if (current == null) {
            return false;
        }
        for (WALShard shard : current) {
            if (shard != null && shard.hasLatchedBackgroundError()) {
                return true;
            }
        }
        return false;
    }

    public CheckpointManager.Checkpoint loadCheckpoint() {
        return CheckpointManager.read(config.directory());
    }

    @Override
    public void close() throws IOException {
        closed = true;
        Thread threadToStop;
        synchronized (flusherLock) {
            threadToStop = flusherThread;
            flusherThread = null;
        }
        if (threadToStop != null) {
            // M2-P1-11：仅通过 closed=true + LockSupport.unpark 温和唤醒，严禁调用 interrupt()，
            // 避免正在执行 FileChannel.write/force 的 wal-fsync 触发 ClosedByInterruptException 关闭段句柄
            LockSupport.unpark(threadToStop);
            try {
                threadToStop.join(5_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (threadToStop.isAlive()) {
                LOG.warn("WAL flusher thread {} still active after 5s graceful wait; proceeding to synchronized shard close without interrupt",
                        threadToStop.getName());
            }
        }
        try {
            synchronized (shardsLifecycleLock) {
                closeShardsLocked();
            }
        } finally {
            if (ioUringSubmitter != null) {
                ioUringSubmitter.close();
            }
        }
    }

    public record WALPosition(long sequence, long offset) {
    }
}
