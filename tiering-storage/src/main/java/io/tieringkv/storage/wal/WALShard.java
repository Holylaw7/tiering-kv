package io.tieringkv.storage.wal;

import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.storage.WriteOp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单个 WAL 分片执行单元（v6.5.0 Phase 1/2/3）：
 * <ul>
 *   <li>每个分片独占独立的 {@link SegmentManager}、{@link WALWriter}、{@link ReentrantLock}
 *       与堆外 64 KB 聚合暂存缓冲 {@code stageBuffer}，彻底消除 16 分片锁竞争与微批次高频 syscall 风暴；</li>
 *   <li>{@code NO} / {@code EVERY_SEC} 零堆分配直接编码入 {@code stageBuffer}，满 64 KB、达段上限或后台 500 ms
 *       周期到来时一次性整块直写 {@code FileChannel}（系统调用次数缩减 ~200×，O_DIRECT 零写放大）；</li>
 *   <li>{@code ALWAYS} 绕过暂存缓冲，走分片内自适应自旋 + Group Commit（64 次 onSpinWait 后短退避 50 µs），
 *       同时批量写（{@link #appendBatchAndTrack}）单次合并编码写出 + 单次 fdatasync；</li>
 *   <li>内置 {@link InFlightApplyTracker} 维护无锁在线 Checkpoint 的安全低水位（Low-Watermark）。</li>
 * </ul>
 */
final class WALShard implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(WALShard.class);
    private static final String SYSPROP_ERROR_LOG_INTERVAL_MS = "tieringkv.wal.error-log-interval-ms";
    private static final String ENV_ERROR_LOG_INTERVAL_MS = "TIERING_WAL_ERROR_LOG_INTERVAL_MS";
    private static final long DEFAULT_ERROR_LOG_INTERVAL_MS = 5_000L;
    private static final long UNSET_ERROR_LOG_NANOS = Long.MIN_VALUE;

    private static final int STAGE_BUF_BYTES = 64 * 1024;
    /** 复用已排空的 64 KiB 堆外暂存缓冲池上限（与异步队列上限 1:1 匹配且按需惰性分配，稳态零非池化 DirectByteBuffer 垃圾）。 */
    private static final int MAX_POOLED_STAGE_BUFFERS = 32;
    /** EVERY_SEC/NO 异步待落盘队列有界上限（32 × 64 KiB = 2 MiB/分片），承接 70ms+ 后台段滚动突刺、100% 复用池缓冲。 */
    private static final int MAX_ASYNC_PENDING_CHUNKS = 32;
    /** 空暂存缓冲触发异步跨段滚动时的只读零字节占位哨兵（capacity=0，绝不进入复用池）。 */
    private static final ByteBuffer EMPTY_ROTATE_BUFFER = ByteBuffer.allocate(0).asReadOnlyBuffer();
    private static final int INITIAL_LARGE_BUF_BYTES = 256 * 1024;
    private static final int MAX_RETAINED_LARGE_BUF_BYTES = 2 * 1024 * 1024;
    private static final int MAX_GROUP_BATCH_ENTRIES = 64;
    private static final int MAX_GROUP_BATCH_BYTES = 256 * 1024;
    private static final int FOLLOWER_SPIN_ITERS = 64;
    private static final long FOLLOWER_PARK_NANOS = 50_000L;

    private final int shardId;
    private final WALConfig config;
    private final SegmentManager segments;
    private final WALWriter writer;
    /** L5a 磁盘 I/O 与段文件变更锁（严禁在持 L3 写屏障期间获取；严格位于 L5b shardLock 之前）。 */
    private final ReentrantLock ioLock = new ReentrantLock();
    /** L5b 内存态暂存缓冲、FIFO 切面排空队列与逻辑游标锁（微秒级短临界区，永不执行磁盘 I/O）。 */
    private final ReentrantLock shardLock = new ReentrantLock();
    private final AtomicLong localSequence = new AtomicLong();
    private final ConcurrentLinkedQueue<CommitTicket> commitQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean leaderActive = new AtomicBoolean();
    private final InFlightApplyTracker inFlight = new InFlightApplyTracker();
    private final LongAdder writeBatches = new LongAdder();
    private final LongAdder writeRecords = new LongAdder();
    private final LongAdder logicalBytesWritten = new LongAdder();
    private final LongAdder writeErrors = new LongAdder();
    private final AtomicLong lastErrorLogNanos = new AtomicLong(UNSET_ERROR_LOG_NANOS);
    private final AtomicLong suppressedErrorLogs = new AtomicLong();
    /** 分片独占 64 KB 堆外聚合缓冲（NO/EVERY_SEC 模式消除高频小包 pwrite64 系统调用）。 */
    private ByteBuffer stageBuffer = ByteBuffer.allocateDirect(STAGE_BUF_BYTES).order(ByteOrder.BIG_ENDIAN);
    /** 复用已排空的 64 KB 堆外暂存缓冲池（最多保留 2 块，稳态零堆外分配）。 */
    private final ArrayDeque<ByteBuffer> freeStageBuffers = new ArrayDeque<>(MAX_POOLED_STAGE_BUFFERS);
    /** 切面摘离后的严格 FIFO 待落盘缓冲队列（Wave 5B-2 / P1-07，保障切面后热写绝不超车）。 */
    private final ArrayDeque<PendingStageChunk> pendingFlushes = new ArrayDeque<>();
    /** 逻辑游标：stageBuffer 索引 0 对应的精确目标段号与段内起始偏移（仅受 L5b 保护）。 */
    private long stageBaseSeq;
    private long stageBaseOff;
    private volatile boolean stagePending;
    private volatile boolean pendingCutFlushes;
    /** 后台刷盘 I/O 故障（如 ENOSPC）Fail-Closed 锁存器：非空时立即阻断前台新写入，待落盘自愈后清零。 */
    private volatile IOException latchedBgError;
    private final Runnable asyncWakeup;
    private ByteBuffer largeBuffer = ByteBuffer.allocateDirect(INITIAL_LARGE_BUF_BYTES).order(ByteOrder.BIG_ENDIAN);
    private volatile boolean closed;
    /** 归档安全水位守卫（ADR-0377）：启用后 pruneSegmentsBefore 严禁删除尚未归档的封闭 WAL 段。 */
    private volatile boolean archiveGuardEnabled;
    private final AtomicLong archivedThroughSequence = new AtomicLong();
    private final AtomicLong pendingPruneFloor = new AtomicLong();
    /** 并发物理快照 WAL 段 Pin 下界列表（v7.2.1，仅在 L5b shardLock 内修改，零 I/O）。 */
    private final ArrayList<Long> pinnedMinSequences = new ArrayList<>(2);
    private final LongAdder prunedSegments = new LongAdder();

    WALShard(int shardId, WALConfig shardConfig) throws IOException {
        this(shardId, shardConfig, null);
    }

    WALShard(int shardId, WALConfig shardConfig, IoUringWalSubmitter ioUringSubmitter) throws IOException {
        this(shardId, shardConfig, ioUringSubmitter, null);
    }

    WALShard(
            int shardId,
            WALConfig shardConfig,
            IoUringWalSubmitter ioUringSubmitter,
            WalFsyncLatencyWindow sharedFsyncWindow) throws IOException {
        this(shardId, shardConfig, ioUringSubmitter, sharedFsyncWindow, null);
    }

    WALShard(
            int shardId,
            WALConfig shardConfig,
            IoUringWalSubmitter ioUringSubmitter,
            WalFsyncLatencyWindow sharedFsyncWindow,
            Runnable asyncWakeup) throws IOException {
        this.shardId = shardId;
        this.config = shardConfig;
        this.segments = new SegmentManager(shardConfig, ioUringSubmitter);
        this.writer = new WALWriter(segments, shardConfig.fsyncPolicy(), sharedFsyncWindow);
        this.stageBaseSeq = writer.currentSequence();
        this.stageBaseOff = writer.currentSize();
        this.asyncWakeup = asyncWakeup;
        seedLocalSequenceFromSegments();
    }

    /**
     * v7.3.3 M1-P2-09：重启打开分片时从已有 WAL 段回填历史最大记录版本号，
     * 防止 {@code localSequence} 归零导致重启后同毫秒写入在 {@code ShardedRecoveryManager.isNewer} 中输给旧记录。
     */
    private void seedLocalSequenceFromSegments() {
        try {
            List<Long> segSeqs = segments.listSegments();
            long maxVersion = 0L;
            for (int i = segSeqs.size() - 1; i >= 0; i--) {
                Path segPath = segments.segmentPath(segSeqs.get(i));
                if (!java.nio.file.Files.isRegularFile(segPath) || java.nio.file.Files.size(segPath) == 0L) {
                    continue;
                }
                try (WALReader reader = new WALReader(segPath)) {
                    while (true) {
                        WALEntry entry;
                        try {
                            entry = reader.next();
                        } catch (WalCorruptionException e) {
                            break;
                        }
                        if (entry == null) {
                            break;
                        }
                        if (entry.operation() != WALEntry.Operation.CLEAR_ALL && entry.version() > maxVersion) {
                            maxVersion = entry.version();
                        }
                    }
                } catch (IOException ignored) {
                    // 尽力回填历史序列，单段读取异常不阻断启动
                }
                if (maxVersion > 0L) {
                    break;
                }
            }
            if (maxVersion > 0L) {
                localSequence.accumulateAndGet(maxVersion, Math::max);
            }
        } catch (IOException ignored) {
        }
    }

    void advanceSequenceAtLeast(long minSequence) {
        if (minSequence > 0L) {
            localSequence.accumulateAndGet(minSequence, Math::max);
        }
    }

    long currentLocalSequence() {
        return localSequence.get();
    }

    int shardId() {
        return shardId;
    }

    void lockIo() {
        ioLock.lock();
    }

    void unlockIo() {
        ioLock.unlock();
    }

    void lockShard() {
        shardLock.lock();
    }

    void unlockShard() {
        shardLock.unlock();
    }

    void setDiskIoHook(WALWriter.DiskIoHook hook) {
        writer.setDiskIoHook(hook);
    }

    int pendingCutChunkCount() {
        shardLock.lock();
        try {
            return pendingFlushes.size();
        } finally {
            shardLock.unlock();
        }
    }

    WALConfig.FsyncPolicy fsyncPolicy() {
        return writer.fsyncPolicy();
    }

    void setFsyncPolicy(WALConfig.FsyncPolicy policy) {
        IOException ioErr = null;
        String failedOp = null;
        String errMsg = null;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    throw new WalWriteException("WAL is closed", null);
                }
                try {
                    drainAllPendingAndStageHoldingBothLocks(true);
                } catch (IOException e) {
                    ioErr = e;
                    failedOp = "stage flush";
                    errMsg = "WAL stage flush failed";
                }
                if (ioErr == null) {
                    writer.setFsyncPolicy(policy);
                    if (policy == WALConfig.FsyncPolicy.ALWAYS) {
                        try {
                            writer.force();
                        } catch (IOException e) {
                            ioErr = e;
                            failedOp = "force";
                            errMsg = "WAL force failed";
                        }
                    }
                    if (ioErr == null) {
                        syncStageBaseFromWriterLocked();
                    }
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError(failedOp, ioErr);
            throw new WalWriteException(errMsg, ioErr);
        }
    }

    /** 兼容传统 WALEntry 追加（无 MemTable 跟踪令牌，供直接 WAL 调用方与单测使用）。 */
    void append(WALEntry entry) {
        if (entry.operation() == WALEntry.Operation.CLEAR_ALL) {
            IOException ioErr = null;
            ioLock.lock();
            try {
                shardLock.lock();
                try {
                    appendClearBarrierLocked(entry.version(), entry.timestamp());
                } catch (IOException e) {
                    ioErr = e;
                } finally {
                    shardLock.unlock();
                }
            } finally {
                ioLock.unlock();
            }
            if (ioErr != null) {
                recordWriteError("clear_all barrier", ioErr);
                throw new WalWriteException("WAL clear_all barrier append failed on shard " + shardId, ioErr);
            }
            return;
        }
        long token = appendSingleAndTrack(
                entry.operation(), entry.timestamp(),
                entry.key(), entry.value(), entry.ttlMillis(), false);
        if (token != 0L) {
            completeApply(token);
        }
    }

    /**
     * 零分配单条追加并登记在途应用低水位：调用方完成 MemTable 应用后必须调用 {@link #completeApply(long)}。
     */
    long appendSingleAndTrack(
            WALEntry.Operation op,
            long timestamp,
            byte[] key,
            byte[] value,
            long ttlMillis,
            boolean trackInFlight) {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        if (writer.fsyncPolicy() == WALConfig.FsyncPolicy.ALWAYS) {
            return appendAlwaysGroupCommit(op, timestamp, key, value, ttlMillis, trackInFlight);
        }
        long seq = localSequence.incrementAndGet();
        int needed = WALRecord.encodedSize(key, op == WALEntry.Operation.PUT ? value : null);

        // 快路径：仅持 L5b(shardLock) 写入 stageBuffer；满 64 KiB 或触段上限时在有界配额内 O(1) 异步摘离，
        // 绝不等待后台 37-40ms fdatasync 所持的 L5a(ioLock)；遭遇后台 ENOSPC 锁存故障时立即 Fail-Closed。
        IOException latchedErr = null;
        boolean wakeAsync = false;
        long fastToken = 0L;
        boolean fastHandled = false;
        shardLock.lock();
        try {
            if (closed) {
                throw new WalWriteException("WAL is closed", null);
            }
            IOException bgErr = latchedBgError;
            if (bgErr != null) {
                latchedErr = bgErr;
            } else {
                WALConfig.FsyncPolicy policy = writer.fsyncPolicy();
                if (policy != WALConfig.FsyncPolicy.ALWAYS
                        && needed <= stageBuffer.capacity()
                        && needed <= config.maxSegmentBytes()) {
                    boolean exceedsSegment = (stageBaseOff + stageBuffer.position() + needed) > config.maxSegmentBytes();
                    boolean needDetach = needed > stageBuffer.remaining() || exceedsSegment;
                    if (needDetach && pendingFlushes.size() < MAX_ASYNC_PENDING_CHUNKS) {
                        if (stageBuffer.position() > 0) {
                            detachStageBufferLocked(true, exceedsSegment);
                            wakeAsync = true;
                        } else if (exceedsSegment && stageBaseOff > 0L) {
                            enqueueEmptyRotateLocked();
                            wakeAsync = true;
                        }
                    }
                    if (needed <= stageBuffer.remaining()
                            && (stageBaseOff + stageBuffer.position() + needed) <= config.maxSegmentBytes()) {
                        long logicalOff = stageBaseOff + stageBuffer.position();
                        fastToken = trackInFlight
                                ? inFlight.register(stageBaseSeq, logicalOff)
                                : 0L;
                        WALRecord.encodeInto(op, timestamp, key, value, ttlMillis, seq, stageBuffer);
                        stagePending = true;
                        writeBatches.increment();
                        writeRecords.increment();
                        logicalBytesWritten.add(needed);
                        fastHandled = true;
                    }
                }
            }
        } finally {
            shardLock.unlock();
        }
        if (latchedErr != null) {
            recordWriteError("append (fail-closed)", latchedErr);
            throw new WalWriteException("WAL append rejected after background I/O failure", latchedErr);
        }
        if (fastHandled) {
            if (wakeAsync && asyncWakeup != null) {
                asyncWakeup.run();
            }
            return fastToken;
        }

        // 慢路径：严格遵循 L5a(ioLock) -> L5b(shardLock)，先按 FIFO 排空全部待落盘缓冲再执行本次写入
        IOException ioErr = null;
        ioLock.lock();
        try {
            drainPendingFlushesUnderIoLock();
            shardLock.lock();
            try {
                if (closed) {
                    throw new WalWriteException("WAL is closed", null);
                }
                if (writer.fsyncPolicy() == WALConfig.FsyncPolicy.ALWAYS) {
                    return appendImmediateHoldingBothLocks(op, timestamp, key, value, ttlMillis, seq, needed, trackInFlight);
                }
                return appendStagedSlowHoldingBothLocks(op, timestamp, key, value, ttlMillis, seq, needed, trackInFlight);
            } finally {
                shardLock.unlock();
            }
        } catch (IOException e) {
            ioErr = e;
            latchedBgError = e;
        } finally {
            ioLock.unlock();
        }
        recordWriteError("append", ioErr);
        throw new WalWriteException("WAL append failed", ioErr);
    }

    private long appendStagedSlowHoldingBothLocks(
            WALEntry.Operation op,
            long timestamp,
            byte[] key,
            byte[] value,
            long ttlMillis,
            long seq,
            int needed,
            boolean trackInFlight) throws IOException {
        drainAllPendingHoldingBothLocks();
        if (needed > stageBuffer.capacity()) {
            drainAllPendingAndStageHoldingBothLocks(true);
            return appendImmediateHoldingBothLocks(op, timestamp, key, value, ttlMillis, seq, needed, trackInFlight);
        }
        if (stageBuffer.position() > 0 && (stageBuffer.remaining() < needed
                || (stageBaseOff + stageBuffer.position() + needed) >= config.maxSegmentBytes())) {
            // 先把此前已确认的暂存记录落盘，既保 P0-14 瞬时失败不丢旧记录，又防本次未确认记录泄露落盘
            drainAllPendingAndStageHoldingBothLocks(true);
        }
        long logicalOff = stageBaseOff + stageBuffer.position();
        long token = trackInFlight
                ? inFlight.register(stageBaseSeq, logicalOff)
                : 0L;
        int posBefore = stageBuffer.position();
        WALRecord.encodeInto(op, timestamp, key, value, ttlMillis, seq, stageBuffer);
        stagePending = true;

        boolean hitSegmentLimit = (stageBaseOff + stageBuffer.position()) >= config.maxSegmentBytes();
        if (hitSegmentLimit) {
            stageBuffer.flip();
            boolean written = false;
            try {
                writer.appendBuffer(stageBuffer, false);
                written = true;
                stageBuffer.clear();
                stagePending = false;
                syncStageBaseFromWriterLocked();
                writer.rotateIfNeeded(config.maxSegmentBytes());
                syncStageBaseFromWriterLocked();
                if (writer.fsyncPolicy() == WALConfig.FsyncPolicy.NO) {
                    latchedBgError = null;
                }
            } catch (IOException e) {
                syncStageBaseFromWriterLocked();
                if (!written) {
                    if (posBefore == 0 && stageBuffer.position() == 0) {
                        // 未写入任何字节且仅有本次未确认记录：干净回滚，不残留脏记录
                        stageBuffer.clear();
                        stagePending = false;
                    } else if (stageBuffer.position() == 0) {
                        stageBuffer.clear();
                        stageBuffer.position(posBefore + needed);
                        stagePending = true;
                    } else {
                        stageBuffer.compact();
                        stagePending = stageBuffer.position() > 0;
                    }
                }
                if (token != 0L) {
                    inFlight.complete(token);
                }
                throw e;
            }
        }
        writeBatches.increment();
        writeRecords.increment();
        logicalBytesWritten.add(needed);
        return token;
    }

    private long appendImmediateHoldingBothLocks(
            WALEntry.Operation op,
            long timestamp,
            byte[] key,
            byte[] value,
            long ttlMillis,
            long seq,
            int needed,
            boolean trackInFlight) throws IOException {
        drainAllPendingAndStageHoldingBothLocks(true);
        ByteBuffer buf = acquireLargeBuffer(needed);
        buf.clear();
        WALRecord.encodeInto(op, timestamp, key, value, ttlMillis, seq, buf);
        buf.flip();
        long startSegSeq = writer.currentSequence();
        long startOffset = writer.currentSize();
        long token = trackInFlight
                ? inFlight.register(startSegSeq, startOffset)
                : 0L;
        try {
            writer.appendBuffer(buf, false);
            writer.rotateIfNeeded(config.maxSegmentBytes());
            syncStageBaseFromWriterLocked();
            WALConfig.FsyncPolicy p = writer.fsyncPolicy();
            if (p == WALConfig.FsyncPolicy.ALWAYS || p == WALConfig.FsyncPolicy.NO) {
                latchedBgError = null;
            }
            writeBatches.increment();
            writeRecords.increment();
            logicalBytesWritten.add(needed);
            return token;
        } catch (IOException e) {
            rollbackUnackedAppendBestEffortLocked(startSegSeq, startOffset, e);
            syncStageBaseFromWriterLocked();
            if (token != 0L) {
                inFlight.complete(token);
            }
            throw e;
        }
    }

    /**
     * 同分片零拷贝批量追加（v6.5.0 Phase 2 核心热路径 + Wave 5B-2 L5a/L5b 分离）：
     * <ul>
     *   <li>{@code NO/EVERY_SEC} 快路径：仅持 {@code L5b} 整批编码进 64 KB 堆外缓冲，不等待慢盘 {@code L5a}；</li>
     *   <li>满 64 KB / 触段上限 / {@code ALWAYS}：按 {@code L5a -> L5b} 先严格 FIFO 排空再落盘。</li>
     * </ul>
     */
    long appendBatchAndTrack(List<WriteOp> ops, long nowMillis) {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        int count = ops.size();
        if (count == 0) {
            return 0L;
        }
        if (count == 1) {
            WriteOp single = ops.get(0);
            return appendSingleAndTrack(
                    single.delete() ? WALEntry.Operation.DELETE : WALEntry.Operation.PUT,
                    nowMillis, single.key(), single.value(), single.ttlMillis(), true);
        }
        long totalBytesLong = 0L;
        for (int i = 0; i < count; i++) {
            WriteOp op = ops.get(i);
            totalBytesLong += WALRecord.encodedSize(op.key(), op.delete() ? null : op.value());
        }
        int totalBytes = (int) Math.min(totalBytesLong, Integer.MAX_VALUE);

        // 快路径：仅持 L5b(shardLock) 直接暂存聚合，并在有界队列配额内 O(1) 异步摘离，绝不阻塞于 fdatasync
        IOException latchedErr = null;
        boolean wakeAsync = false;
        long fastToken = 0L;
        boolean fastHandled = false;
        shardLock.lock();
        try {
            if (closed) {
                throw new WalWriteException("WAL is closed", null);
            }
            IOException bgErr = latchedBgError;
            if (bgErr != null) {
                latchedErr = bgErr;
            } else {
                WALConfig.FsyncPolicy policy = writer.fsyncPolicy();
                if (policy != WALConfig.FsyncPolicy.ALWAYS
                        && totalBytes <= stageBuffer.capacity()
                        && totalBytes <= config.maxSegmentBytes()) {
                    boolean exceedsSegment = (stageBaseOff + stageBuffer.position() + totalBytes) > config.maxSegmentBytes();
                    boolean needDetach = totalBytes > stageBuffer.remaining() || exceedsSegment;
                    if (needDetach && pendingFlushes.size() < MAX_ASYNC_PENDING_CHUNKS) {
                        if (stageBuffer.position() > 0) {
                            detachStageBufferLocked(true, exceedsSegment);
                            wakeAsync = true;
                        } else if (exceedsSegment && stageBaseOff > 0L) {
                            enqueueEmptyRotateLocked();
                            wakeAsync = true;
                        }
                    }
                    if (totalBytes <= stageBuffer.remaining()
                            && (stageBaseOff + stageBuffer.position() + totalBytes) <= config.maxSegmentBytes()) {
                        long baseSeq = localSequence.getAndAdd(count);
                        long logicalOff = stageBaseOff + stageBuffer.position();
                        fastToken = inFlight.register(stageBaseSeq, logicalOff);
                        for (int i = 0; i < count; i++) {
                            WriteOp op = ops.get(i);
                            WALRecord.encodeInto(
                                    op.delete() ? WALEntry.Operation.DELETE : WALEntry.Operation.PUT,
                                    nowMillis, op.key(), op.value(), op.ttlMillis(),
                                    baseSeq + i + 1, stageBuffer);
                        }
                        stagePending = true;
                        writeBatches.increment();
                        writeRecords.add(count);
                        logicalBytesWritten.add(totalBytes);
                        fastHandled = true;
                    }
                }
            }
        } finally {
            shardLock.unlock();
        }
        if (latchedErr != null) {
            recordWriteError("batch append (fail-closed)", latchedErr);
            throw new WalWriteException("WAL batch append rejected after background I/O failure", latchedErr);
        }
        if (fastHandled) {
            if (wakeAsync && asyncWakeup != null) {
                asyncWakeup.run();
            }
            return fastToken;
        }

        // 慢路径：L5a(ioLock) -> L5b(shardLock)
        IOException ioErr = null;
        ioLock.lock();
        try {
            drainPendingFlushesUnderIoLock();
            shardLock.lock();
            try {
                if (closed) {
                    throw new WalWriteException("WAL is closed", null);
                }
                drainAllPendingHoldingBothLocks();
                WALConfig.FsyncPolicy policy = writer.fsyncPolicy();
                long baseSeq = localSequence.getAndAdd(count);

                if (policy != WALConfig.FsyncPolicy.ALWAYS && totalBytes <= stageBuffer.capacity()) {
                    if (stageBuffer.position() > 0 && (stageBuffer.remaining() < totalBytes
                            || (stageBaseOff + stageBuffer.position() + totalBytes) >= config.maxSegmentBytes())) {
                        drainAllPendingAndStageHoldingBothLocks(true);
                    }
                    long logicalOff = stageBaseOff + stageBuffer.position();
                    long token = inFlight.register(stageBaseSeq, logicalOff);
                    int posBefore = stageBuffer.position();
                    for (int i = 0; i < count; i++) {
                        WriteOp op = ops.get(i);
                        WALRecord.encodeInto(
                                op.delete() ? WALEntry.Operation.DELETE : WALEntry.Operation.PUT,
                                nowMillis, op.key(), op.value(), op.ttlMillis(),
                                baseSeq + i + 1, stageBuffer);
                    }
                    stagePending = true;

                    boolean hitSegmentLimit = (stageBaseOff + stageBuffer.position()) >= config.maxSegmentBytes();
                    if (hitSegmentLimit) {
                        stageBuffer.flip();
                        boolean written = false;
                        try {
                            writer.appendBuffer(stageBuffer, false);
                            written = true;
                            stageBuffer.clear();
                            stagePending = false;
                            syncStageBaseFromWriterLocked();
                            writer.rotateIfNeeded(config.maxSegmentBytes());
                            syncStageBaseFromWriterLocked();
                            if (policy == WALConfig.FsyncPolicy.NO) {
                                latchedBgError = null;
                            }
                        } catch (IOException e) {
                            syncStageBaseFromWriterLocked();
                            if (!written) {
                                if (posBefore == 0 && stageBuffer.position() == 0) {
                                    stageBuffer.clear();
                                    stagePending = false;
                                } else if (stageBuffer.position() == 0) {
                                    stageBuffer.clear();
                                    stageBuffer.position(posBefore + totalBytes);
                                    stagePending = true;
                                } else {
                                    stageBuffer.compact();
                                    stagePending = stageBuffer.position() > 0;
                                }
                            }
                            inFlight.complete(token);
                            throw e;
                        }
                    }
                    writeBatches.increment();
                    writeRecords.add(count);
                    logicalBytesWritten.add(totalBytes);
                    return token;
                }

                // ALWAYS 或超大批次：先排空暂存，再整批直写 + 单次 fsync（EVERY_SEC/NO 超大批次走 pwrite64 不阻塞 fdatasync）
                drainAllPendingAndStageHoldingBothLocks(true);
                ByteBuffer buf = acquireLargeBuffer(totalBytes);
                buf.clear();
                for (int i = 0; i < count; i++) {
                    WriteOp op = ops.get(i);
                    WALRecord.encodeInto(
                            op.delete() ? WALEntry.Operation.DELETE : WALEntry.Operation.PUT,
                            nowMillis, op.key(), op.value(), op.ttlMillis(),
                            baseSeq + i + 1, buf);
                }
                buf.flip();
                long startSegSeq = writer.currentSequence();
                long startOffset = writer.currentSize();
                long token = inFlight.register(startSegSeq, startOffset);
                try {
                    writer.appendBuffer(buf, false);
                    writer.rotateIfNeeded(config.maxSegmentBytes());
                    syncStageBaseFromWriterLocked();
                    if (policy == WALConfig.FsyncPolicy.ALWAYS || policy == WALConfig.FsyncPolicy.NO) {
                        latchedBgError = null;
                    }
                    writeBatches.increment();
                    writeRecords.add(count);
                    logicalBytesWritten.add(totalBytes);
                    return token;
                } catch (IOException e) {
                    rollbackUnackedAppendBestEffortLocked(startSegSeq, startOffset, e);
                    syncStageBaseFromWriterLocked();
                    inFlight.complete(token);
                    throw e;
                }
            } finally {
                shardLock.unlock();
            }
        } catch (IOException e) {
            ioErr = e;
            latchedBgError = e;
        } finally {
            ioLock.unlock();
        }
        recordWriteError("batch append", ioErr);
        throw new WalWriteException("WAL batch append failed", ioErr);
    }

    /**
     * 在已持有 {@code L5b(shardLock)} 时，以 O(1) 零磁盘 I/O 将当前非空 {@code stageBuffer}
     * 摘离并压入严格 FIFO {@code pendingFlushes} 队列，同时精确推进逻辑游标（含跨段滚动预测）。
     */
    private boolean detachStageBufferLocked(boolean allowRotate) {
        return detachStageBufferLocked(allowRotate, false);
    }

    private boolean detachStageBufferLocked(boolean allowRotate, boolean forceRotate) {
        int bytes = stageBuffer.position();
        if (bytes == 0) {
            stagePending = false;
            return false;
        }
        long expectedSeq = stageBaseSeq;
        long expectedStartOff = stageBaseOff;
        long endOff = expectedStartOff + bytes;
        boolean rotateAfter = allowRotate && (forceRotate || endOff >= config.maxSegmentBytes());

        ByteBuffer detached = stageBuffer;
        detached.flip();
        stageBuffer = borrowStageBufferLocked();
        stagePending = false;

        pendingFlushes.addLast(new PendingStageChunk(detached, expectedSeq, expectedStartOff, bytes, rotateAfter));
        pendingCutFlushes = true;

        if (rotateAfter) {
            stageBaseSeq = expectedSeq + 1L;
            stageBaseOff = 0L;
        } else {
            stageBaseSeq = expectedSeq;
            stageBaseOff = endOff;
        }
        return true;
    }

    /** 暂存缓冲已空但当前段剩余空间不足以容纳下一记录时，压入零字节异步滚动标记，避免前台同步 forceMetadata()。 */
    private void enqueueEmptyRotateLocked() {
        long expectedSeq = stageBaseSeq;
        long expectedStartOff = stageBaseOff;
        pendingFlushes.addLast(new PendingStageChunk(EMPTY_ROTATE_BUFFER, expectedSeq, expectedStartOff, 0, true));
        pendingCutFlushes = true;
        stageBaseSeq = expectedSeq + 1L;
        stageBaseOff = 0L;
    }

    private ByteBuffer borrowStageBufferLocked() {
        ByteBuffer recycled = freeStageBuffers.pollFirst();
        if (recycled != null) {
            recycled.clear();
            return recycled;
        }
        return ByteBuffer.allocateDirect(STAGE_BUF_BYTES).order(ByteOrder.BIG_ENDIAN);
    }

    private void recycleStageBufferLocked(ByteBuffer buffer) {
        if (buffer != null && buffer.capacity() == STAGE_BUF_BYTES && freeStageBuffers.size() < MAX_POOLED_STAGE_BUFFERS) {
            buffer.clear();
            freeStageBuffers.addLast(buffer);
        }
    }

    private void syncStageBaseFromWriterLocked() {
        stageBaseSeq = writer.currentSequence();
        stageBaseOff = writer.currentSize();
    }

    /** 仅在持 {@code L5a(ioLock)} 时执行单个待落盘块的字节级校验落盘与按需滚动（不要求持 {@code L5b}）。 */
    private void writeSinglePendingChunkUnderIoLock(PendingStageChunk chunk) throws IOException {
        if (chunk.buffer.hasRemaining()) {
            if (chunk.buffer.position() == 0) {
                long actualSeq = writer.currentSequence();
                long actualOff = writer.currentSize();
                if (actualSeq != chunk.expectedSeq || actualOff != chunk.expectedStartOff) {
                    throw new IOException("WAL FIFO pending chunk offset mismatch on shard " + shardId
                            + ": expected=(" + chunk.expectedSeq + "," + chunk.expectedStartOff
                            + ") actual=(" + actualSeq + "," + actualOff + ")");
                }
            }
            writer.appendBuffer(chunk.buffer, false);
        }
        if (chunk.rotateAfter && writer.currentSequence() == chunk.expectedSeq) {
            writer.rotateIfNeeded(0L);
        }
    }

    /**
     * 仅持 {@code L5a(ioLock)} 按严格 FIFO 排空全部 {@code pendingFlushes}：
     * 磁盘写与段滚动期间绝不持有 {@code L5b(shardLock)}，保障切面后热写畅通写入新 {@code stageBuffer}。
     */
    private void drainPendingFlushesUnderIoLock() throws IOException {
        while (true) {
            PendingStageChunk head;
            shardLock.lock();
            try {
                head = pendingFlushes.peekFirst();
                if (head == null) {
                    pendingCutFlushes = false;
                    return;
                }
            } finally {
                shardLock.unlock();
            }
            writeSinglePendingChunkUnderIoLock(head);
            shardLock.lock();
            try {
                PendingStageChunk removed = pendingFlushes.pollFirst();
                pendingCutFlushes = !pendingFlushes.isEmpty();
                if (removed != null) {
                    recycleStageBufferLocked(removed.buffer);
                }
            } finally {
                shardLock.unlock();
            }
        }
    }

    /** 在已同时持有 {@code L5a(ioLock)} 与 {@code L5b(shardLock)} 时按 FIFO 排空全部待落盘块。 */
    private void drainAllPendingHoldingBothLocks() throws IOException {
        while (!pendingFlushes.isEmpty()) {
            PendingStageChunk head = pendingFlushes.peekFirst();
            writeSinglePendingChunkUnderIoLock(head);
            pendingFlushes.pollFirst();
            recycleStageBufferLocked(head.buffer);
        }
        pendingCutFlushes = false;
    }

    /** 在已同时持有 {@code L5a(ioLock)} 与 {@code L5b(shardLock)} 时按 FIFO 排空全部待落盘块与当前暂存缓冲。 */
    private void drainAllPendingAndStageHoldingBothLocks(boolean allowRotate) throws IOException {
        drainAllPendingHoldingBothLocks();
        if (stageBuffer.position() > 0) {
            detachStageBufferLocked(allowRotate);
            drainAllPendingHoldingBothLocks();
        }
    }

    /** ALWAYS 策略下的分片内自适应 Leader-Follower Group Commit（短自旋 + 50µs 退避）。 */
    private long appendAlwaysGroupCommit(
            WALEntry.Operation op,
            long timestamp,
            byte[] key,
            byte[] value,
            long ttlMillis,
            boolean trackInFlight) {
        long seq = localSequence.incrementAndGet();
        WALEntry stamped = new WALEntry(op, timestamp, key, value, ttlMillis, seq);
        byte[] encoded = WALRecord.encode(stamped);

        CommitTicket ticket = new CommitTicket(encoded, trackInFlight);
        commitQueue.offer(ticket);
        int spins = 0;
        while (!ticket.done) {
            if (leaderActive.compareAndSet(false, true)) {
                try {
                    drainAndCommitAsLeader();
                } finally {
                    leaderActive.set(false);
                    CommitTicket next = commitQueue.peek();
                    if (next != null) {
                        LockSupport.unpark(next.waiter);
                    }
                }
            } else if (!ticket.done) {
                if (spins < FOLLOWER_SPIN_ITERS) {
                    spins++;
                    Thread.onSpinWait();
                } else {
                    LockSupport.parkNanos(FOLLOWER_PARK_NANOS);
                }
            }
        }
        if (ticket.failure != null) {
            throw ticket.failure;
        }
        return ticket.applyToken;
    }

    private void drainAndCommitAsLeader() {
        List<CommitTicket> batch = new ArrayList<>(16);
        int batchBytes = 0;
        while (batch.size() < MAX_GROUP_BATCH_ENTRIES) {
            CommitTicket next = commitQueue.poll();
            if (next == null) {
                break;
            }
            batch.add(next);
            batchBytes += next.encoded.length;
            if (batchBytes >= MAX_GROUP_BATCH_BYTES) {
                break;
            }
        }
        if (batch.isEmpty()) {
            return;
        }
        WalWriteException error = null;
        IOException ioErr = null;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    error = new WalWriteException("WAL is closed", null);
                } else {
                    long startSegSeq = writer.currentSequence();
                    long startOffset = writer.currentSize();
                    try {
                        drainAllPendingAndStageHoldingBothLocks(true);
                        startSegSeq = writer.currentSequence();
                        startOffset = writer.currentSize();
                        ByteBuffer buf = acquireLargeBuffer(batchBytes);
                        buf.clear();
                        for (int i = 0; i < batch.size(); i++) {
                            CommitTicket t = batch.get(i);
                            if (t.trackInFlight) {
                                t.applyToken = inFlight.register(startSegSeq, startOffset);
                            }
                            buf.put(t.encoded);
                        }
                        buf.flip();
                        writer.appendBuffer(buf);
                        writer.rotateIfNeeded(config.maxSegmentBytes());
                        syncStageBaseFromWriterLocked();
                        latchedBgError = null;
                        writeBatches.increment();
                        writeRecords.add(batch.size());
                        logicalBytesWritten.add(batchBytes);
                    } catch (IOException e) {
                        rollbackUnackedAppendBestEffortLocked(startSegSeq, startOffset, e);
                        syncStageBaseFromWriterLocked();
                        latchedBgError = e;
                        for (int i = 0; i < batch.size(); i++) {
                            long tok = batch.get(i).applyToken;
                            if (tok != 0L) {
                                inFlight.complete(tok);
                                batch.get(i).applyToken = 0L;
                            }
                        }
                        ioErr = e;
                        error = new WalWriteException("WAL append failed", e);
                    }
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
        for (int i = 0; i < batch.size(); i++) {
            CommitTicket t = batch.get(i);
            t.failure = error;
            t.done = true;
            LockSupport.unpark(t.waiter);
        }
        if (ioErr != null) {
            recordWriteError("group commit append", ioErr);
        }
    }

    void completeApply(long token) {
        if (token != 0L) {
            inFlight.complete(token);
        }
    }

    /**
     * 后台即时排空已摘离的 {@code pendingFlushes} 到 OS 页缓存（纯 {@code pwrite64}，不执行 {@code fdatasync}），
     * 及时回收 {@code stageBuffer} 池并把异步落盘 I/O 故障（如 ENOSPC）立即锁存至 {@link #latchedBgError}。
     */
    void drainPendingAsyncQuietly() {
        boolean retryNoLatch = writer.fsyncPolicy() == WALConfig.FsyncPolicy.NO && latchedBgError != null;
        if (closed || (!pendingCutFlushes && !retryNoLatch)) {
            return;
        }
        IOException ioErr = null;
        ioLock.lock();
        try {
            if (closed) {
                return;
            }
            boolean hasPending = pendingCutFlushes;
            boolean noLatch = writer.fsyncPolicy() == WALConfig.FsyncPolicy.NO && latchedBgError != null;
            if (!hasPending && !noLatch) {
                return;
            }
            if (hasPending) {
                drainPendingFlushesUnderIoLock();
            }
            if (writer.fsyncPolicy() == WALConfig.FsyncPolicy.NO) {
                if (!hasPending && noLatch) {
                    writer.forceForHealthCheck();
                }
                latchedBgError = null;
            }
        } catch (IOException e) {
            ioErr = e;
            latchedBgError = e;
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError("background async write", ioErr);
        }
    }

    boolean hasLatchedBackgroundError() {
        return latchedBgError != null;
    }

    /** 仅在存在真实落盘或健康探测 I/O 成功时返回 true，杜绝空 {@code writer.force()} 误清 ENOSPC 锁存（v7.3.3 M1-P1-04）。 */
    private boolean forceOrHealthCheckLocked() throws IOException {
        if (writer.hasPendingWrites()) {
            writer.force();
            return true;
        }
        if (latchedBgError != null) {
            writer.forceForHealthCheck();
            return true;
        }
        return false;
    }

    private void rollbackUnackedAppendBestEffortLocked(long startSegSeq, long startOffset, IOException primary) {
        try {
            writer.rollbackUnackedAppend(startSegSeq, startOffset);
        } catch (IOException rollbackErr) {
            primary.addSuppressed(rollbackErr);
        }
    }

    /** 后台 EVERY_SEC 定时刷盘：仅在 L5a 落盘 fdatasync，不阻塞 L5b 切面捕获或新热写；故障锁存 Fail-Closed 并在真实 I/O 恢复后自愈。 */
    void flushQuietly() {
        if (closed || writer.fsyncPolicy() != WALConfig.FsyncPolicy.EVERY_SEC) {
            return;
        }
        if (!stagePending && !pendingCutFlushes && !writer.hasPendingWrites() && latchedBgError == null) {
            return;
        }
        IOException ioErr = null;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed || writer.fsyncPolicy() != WALConfig.FsyncPolicy.EVERY_SEC) {
                    return;
                }
                detachStageBufferLocked(true);
            } finally {
                shardLock.unlock();
            }
            drainPendingFlushesUnderIoLock();
            if (forceOrHealthCheckLocked()) {
                latchedBgError = null;
            }
        } catch (IOException e) {
            ioErr = e;
            latchedBgError = e;
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError("background flush", ioErr);
        }
    }

    /**
     * Phase 2 屏障外排空切面前缓冲并强制 {@code fdatasync}（Wave 5B-2 / P1-07）：
     * 严格按 FIFO 落盘并按需滚动全部 {@code pendingFlushes} 后强制 {@code fdatasync}，
     * 磁盘 I/O 期间不持 {@code L5b(shardLock)}，不阻塞切面后热写进入新 {@code stageBuffer}。
     */
    void flushPendingCutBuffersAndForce() {
        IOException ioErr = null;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    throw new WalWriteException("WAL is closed", null);
                }
            } finally {
                shardLock.unlock();
            }
            try {
                drainPendingFlushesUnderIoLock();
                writer.force();
            } catch (IOException e) {
                ioErr = e;
            }
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError("cut flush", ioErr);
            throw new WalWriteException("WAL cut flush failed", ioErr);
        }
    }

    void flushAndForce() {
        IOException ioErr = null;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    throw new WalWriteException("WAL is closed", null);
                }
                detachStageBufferLocked(true);
            } finally {
                shardLock.unlock();
            }
            try {
                drainPendingFlushesUnderIoLock();
                if (forceOrHealthCheckLocked()) {
                    latchedBgError = null;
                }
            } catch (IOException e) {
                ioErr = e;
                latchedBgError = e;
            }
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError("force", ioErr);
            throw new WalWriteException("WAL force failed", ioErr);
        }
    }

    void rotate() {
        IOException ioErr = null;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    throw new WalWriteException("WAL is closed", null);
                }
                try {
                    drainAllPendingAndStageHoldingBothLocks(false);
                    writer.rotateIfNeeded(0);
                    syncStageBaseFromWriterLocked();
                    if (writer.fsyncPolicy() == WALConfig.FsyncPolicy.NO) {
                        latchedBgError = null;
                    }
                } catch (IOException e) {
                    syncStageBaseFromWriterLocked();
                    ioErr = e;
                    latchedBgError = e;
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError("rotate", ioErr);
            throw new WalWriteException("WAL rotate failed", ioErr);
        }
    }

    /**
     * 在已持有 {@code L5a(ioLock) -> L5b(shardLock)} 时先按严格 FIFO 排空全部待落盘与暂存记录，
     * 再直写 46B {@code CLEAR_ALL} 屏障并强制执行 {@code fdatasync}（Wave 3C K1 + Wave 5B-2）。
     */
    ShardClearPosition appendClearBarrierLocked(long clearEpoch, long timestamp) throws IOException {
        if (closed) {
            throw new WalWriteException("WAL is closed", null);
        }
        drainAllPendingAndStageHoldingBothLocks(false);
        ByteBuffer buf = acquireLargeBuffer(WALRecord.CLEAR_ALL_RECORD_SIZE);
        buf.clear();
        WALRecord.encodeInto(WALEntry.Operation.CLEAR_ALL, timestamp, null, null, -1L, clearEpoch, buf);
        buf.flip();
        long startSegSeq = writer.currentSequence();
        long startOffset = writer.currentSize();
        try {
            writer.appendBuffer(buf);
            writer.force();
            writer.rotateIfNeeded(config.maxSegmentBytes());
            syncStageBaseFromWriterLocked();
            writeBatches.increment();
            writeRecords.increment();
            logicalBytesWritten.add(WALRecord.CLEAR_ALL_RECORD_SIZE);
            WALManager.WALPosition postPos = new WALManager.WALPosition(
                    writer.currentSequence(), writer.currentSize());
            return new ShardClearPosition(startSegSeq, postPos);
        } catch (IOException e) {
            rollbackUnackedAppendBestEffortLocked(startSegSeq, startOffset, e);
            syncStageBaseFromWriterLocked();
            latchedBgError = e;
            throw e;
        }
    }

    /**
     * 安全删除严格早于 {@code keepFromSequence} 的历史封闭段文件（永不删活跃段与目标段本身；
     * 启用 WAL 归档时强制钳制在 {@code archivedThroughSequence + 1}，ADR-0377；
     * 若存在并发物理快照 Pin，则进一步钳制在最小 Pin 段序号，v7.2.1）。
     */
    int pruneSegmentsBefore(long keepFromSequence) {
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    return 0;
                }
                pendingPruneFloor.accumulateAndGet(keepFromSequence, Math::max);
                long effectiveKeep = effectivePruneBoundaryLocked(keepFromSequence);
                if (effectiveKeep <= 1L) {
                    return 0;
                }
                try {
                    int deleted = segments.deleteSegmentsBefore(effectiveKeep);
                    if (deleted > 0) {
                        prunedSegments.add(deleted);
                    }
                    return deleted;
                } catch (IOException ignored) {
                    return 0;
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
    }

    /** 在 L5b(shardLock) 内计算同时受归档水位与快照 Pin 钳制的安全裁剪上界（严格早于该序号的封闭段可删）。 */
    private long effectivePruneBoundaryLocked(long requestedFloor) {
        long effective = requestedFloor;
        if (archiveGuardEnabled) {
            effective = Math.min(effective, archivedThroughSequence.get() + 1L);
        }
        for (int i = 0; i < pinnedMinSequences.size(); i++) {
            long pinned = pinnedMinSequences.get(i);
            if (pinned < effective) {
                effective = pinned;
            }
        }
        return effective;
    }

    /** 纯内存 Pin 住 {@code >= minSequence} 的 WAL 段（仅持 L5b shardLock，零磁盘 I/O，兼容 P1-07 写屏障）。 */
    void pinSegmentsFrom(long minSequence) {
        long clamped = Math.max(1L, minSequence);
        shardLock.lock();
        try {
            pinnedMinSequences.add(clamped);
        } finally {
            shardLock.unlock();
        }
    }

    /**
     * 释放一次 WAL 段 Pin；当 {@code pruneDeferred == true}（屏障外调用）时顺带补清此前被 Pin 延迟的旧封闭段。
     * 当 {@code pruneDeferred == false}（屏障内异常回滚调用）时仅持 L5b 绝不触碰 L5a I/O 锁。
     */
    void unpinSegments(long minSequence, boolean pruneDeferred) {
        long clamped = Math.max(1L, minSequence);
        if (!pruneDeferred) {
            shardLock.lock();
            try {
                removeOnePinLocked(clamped);
            } finally {
                shardLock.unlock();
            }
            return;
        }
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                removeOnePinLocked(clamped);
                if (!closed) {
                    long floor = pendingPruneFloor.get();
                    if (floor > 1L) {
                        long effectiveKeep = effectivePruneBoundaryLocked(floor);
                        if (effectiveKeep > 1L) {
                            try {
                                int deleted = segments.deleteSegmentsBefore(effectiveKeep);
                                if (deleted > 0) {
                                    prunedSegments.add(deleted);
                                }
                            } catch (IOException ignored) {
                            }
                        }
                    }
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
    }

    private void removeOnePinLocked(long minSequence) {
        for (int i = 0; i < pinnedMinSequences.size(); i++) {
            if (pinnedMinSequences.get(i) == minSequence) {
                pinnedMinSequences.remove(i);
                return;
            }
        }
    }

    long prunedSegments() {
        return prunedSegments.sum();
    }

    /** 启用归档安全水位守卫并登记已持久归档的起始序号（ADR-0377）。 */
    void enableArchiveGuard(long initialArchivedSequence) {
        shardLock.lock();
        try {
            this.archiveGuardEnabled = true;
            if (initialArchivedSequence > 0L) {
                this.archivedThroughSequence.accumulateAndGet(initialArchivedSequence, Math::max);
            }
        } finally {
            shardLock.unlock();
        }
    }

    /** 推进本分片已归档水位，并在存在先前因守卫延迟的裁剪请求时安全补清已归档旧段。 */
    void markArchivedSequence(long sequence) {
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (sequence > 0L) {
                    archivedThroughSequence.accumulateAndGet(sequence, Math::max);
                }
                if (!closed && archiveGuardEnabled) {
                    long floor = pendingPruneFloor.get();
                    if (floor > 1L) {
                        long effectiveKeep = effectivePruneBoundaryLocked(floor);
                        if (effectiveKeep > 1L) {
                            try {
                                int deleted = segments.deleteSegmentsBefore(effectiveKeep);
                                if (deleted > 0) {
                                    prunedSegments.add(deleted);
                                }
                            } catch (IOException ignored) {
                            }
                        }
                    }
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
    }

    long archivedThroughSequence() {
        return archivedThroughSequence.get();
    }

    Path shardDirectory() {
        return config.directory();
    }

    Path segmentPath(long sequence) {
        return segments.segmentPath(sequence);
    }

    /** 返回当前分片磁盘上现存最小段号（含已封口段与活跃段；供 WalArchiver 存量起步锚点使用，ADR-0403 B1-P1-5）。 */
    long minSegmentSequence() throws IOException {
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    return 1L;
                }
                long activeSeq = writer.currentSequence();
                List<Long> all = segments.listSegments();
                if (all.isEmpty()) {
                    return Math.max(1L, activeSeq);
                }
                long min = activeSeq;
                for (Long seq : all) {
                    if (seq < min) {
                        min = seq;
                    }
                }
                return Math.max(1L, min);
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
    }

    /** 列举当前严格早于物理活跃段序号的全部已封口不可变段序号（升序，持 L5a 防与 rotate 竞态）。 */
    List<Long> listSealedSegmentSequences() throws IOException {
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    return List.of();
                }
                long activeSeq = writer.currentSequence();
                List<Long> all = segments.listSegments();
                List<Long> sealed = new ArrayList<>(all.size());
                for (Long seq : all) {
                    if (seq < activeSeq) {
                        sealed.add(seq);
                    }
                }
                return List.copyOf(sealed);
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * 供归档器按 RPO 或显式命令封口活跃段：先按 FIFO 排空全部缓冲，再按需滚动创建下一段。
     *
     * @param includeEmpty 为 false 时仅在当前活跃段已有有效写入字节时滚动
     * @return 是否实际发生了段滚动
     */
    boolean rotateForArchive(boolean includeEmpty) {
        IOException ioErr = null;
        boolean rotated = false;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (closed) {
                    return false;
                }
                try {
                    drainAllPendingAndStageHoldingBothLocks(false);
                    if (!includeEmpty && writer.currentSize() <= 0L) {
                        return false;
                    }
                    writer.rotateIfNeeded(0L);
                    syncStageBaseFromWriterLocked();
                    rotated = true;
                } catch (IOException e) {
                    ioErr = e;
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError("archive rotate", ioErr);
            throw new WalWriteException("WAL archive rotate failed", ioErr);
        }
        return rotated;
    }

    record ShardClearPosition(long clearSegmentSequence, WALManager.WALPosition postPosition) {
    }

    WALManager.WALPosition position() {
        shardLock.lock();
        try {
            return new WALManager.WALPosition(stageBaseSeq, stageBaseOff + stageBuffer.position());
        } finally {
            shardLock.unlock();
        }
    }

    /**
     * Phase 1 零磁盘 I/O 切面捕获（Wave 5B-2 / P1-07）：
     * 仅持 {@code L5b(shardLock)} O(1) 摘离当前 {@code stageBuffer} 入严格 FIFO {@code pendingFlushes}，
     * 精确推进逻辑游标（含跨段滚动预测）并返回安全低水位，严禁触碰 {@code L5a(ioLock)} 或磁盘 I/O。
     */
    WALManager.WALPosition captureCutPositionNoIo() {
        shardLock.lock();
        try {
            if (!closed) {
                detachStageBufferLocked(true);
            }
            return inFlight.lowWatermark(stageBaseSeq, stageBaseOff);
        } finally {
            shardLock.unlock();
        }
    }

    /**
     * 在线 Checkpoint 安全低水位（非写屏障路径，持 {@code L2}，ADR-0403 B1-P1-2）：
     * <ol>
     *   <li>短持 {@code L5b} 摘离 {@code stageBuffer} 到 FIFO 队列后立即释放 {@code L5b}（不阻塞切面后热写）；</li>
     *   <li>仅持 {@code L5a(ioLock)} 排空全部待落盘缓冲并强制 {@code writer.force()}，保证 {@code checkpoint.bin}
     *       记录的偏移 100% 已 {@code fdatasync} 落盘；</li>
     *   <li>短持 {@code L5b} 返回在途未 apply 写的最小起始位点（严格 {@code <= (flushedSeq, flushedOff)}）。</li>
     * </ol>
     */
    WALManager.WALPosition safeCheckpointPosition() {
        IOException ioErr = null;
        WALManager.WALPosition result = null;
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                if (!closed) {
                    detachStageBufferLocked(false);
                }
            } finally {
                shardLock.unlock();
            }
            if (!closed) {
                try {
                    drainPendingFlushesUnderIoLock();
                    writer.force();
                } catch (IOException e) {
                    ioErr = e;
                }
            }
            if (ioErr == null) {
                shardLock.lock();
                try {
                    long curSeq = writer.currentSequence();
                    long curOff = writer.currentSize();
                    result = inFlight.lowWatermark(curSeq, curOff);
                } finally {
                    shardLock.unlock();
                }
            }
        } finally {
            ioLock.unlock();
        }
        if (ioErr != null) {
            recordWriteError("checkpoint force", ioErr);
            throw new WalWriteException("WAL checkpoint force failed", ioErr);
        }
        return result;
    }

    long writeErrors() {
        return writeErrors.sum();
    }

    /** 在持锁外无锁递增 WAL I/O 错误计数并按配置间隔限频输出 ERROR 日志（ADR-0404 B2-P1-12）。 */
    void recordWriteError(String operation, IOException cause) {
        writeErrors.increment();
        long intervalNanos = resolveErrorLogIntervalNanos();
        long now = System.nanoTime();
        long prev = lastErrorLogNanos.get();
        boolean due = prev == UNSET_ERROR_LOG_NANOS
                || intervalNanos <= 0L
                || (now - prev) >= intervalNanos;
        if (due && lastErrorLogNanos.compareAndSet(prev, now)) {
            long suppressed = suppressedErrorLogs.getAndSet(0L);
            String detail = cause == null
                    ? "unknown I/O error"
                    : (cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName());
            boolean isRotate = operation != null && operation.toLowerCase(java.util.Locale.ROOT).contains("rotate");
            OpsStructuredLog.error(LOG,
                    isRotate ? OpsEventCode.STORAGE_WAL_ROTATE_FAIL : OpsEventCode.GENERAL,
                    null,
                    "WAL " + operation + " failed on shard=" + shardId
                            + " (suppressed=" + suppressed + "): " + detail,
                    OpsStructuredLog.KV_MODULE, "wal",
                    OpsStructuredLog.KV_SHARD_ID, shardId,
                    "op", operation,
                    "suppressed", suppressed,
                    "detail", detail);
        } else {
            suppressedErrorLogs.incrementAndGet();
        }
    }

    private static long resolveErrorLogIntervalNanos() {
        String raw = System.getProperty(SYSPROP_ERROR_LOG_INTERVAL_MS);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENV_ERROR_LOG_INTERVAL_MS);
        }
        long millis = DEFAULT_ERROR_LOG_INTERVAL_MS;
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= 0L && parsed <= 3_600_000L) {
                    millis = parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值回退默认 5s 限频窗口
            }
        }
        return millis * 1_000_000L;
    }

    long writeBatches() {
        return writeBatches.sum();
    }

    long writeRecords() {
        return writeRecords.sum();
    }

    long bytesWritten() {
        return logicalBytesWritten.sum();
    }

    long fsyncCount() {
        return writer.fsyncCount();
    }

    long fsyncTotalNanos() {
        return writer.fsyncTotalNanos();
    }

    long fsyncMaxNanos() {
        return writer.fsyncMaxNanos();
    }

    String activeIoBackend() {
        return segments.activeIoBackend();
    }

    boolean isPreallocated() {
        return segments.isPreallocated();
    }

    private ByteBuffer acquireLargeBuffer(int needed) {
        if (largeBuffer.capacity() >= needed) {
            return largeBuffer;
        }
        int target = Math.max(needed, largeBuffer.capacity() * 2);
        ByteBuffer grown = ByteBuffer.allocateDirect(target).order(ByteOrder.BIG_ENDIAN);
        if (target <= MAX_RETAINED_LARGE_BUF_BYTES) {
            largeBuffer = grown;
        }
        return grown;
    }

    @Override
    public void close() throws IOException {
        ioLock.lock();
        try {
            shardLock.lock();
            try {
                IOException flushErr = null;
                if (!closed && (!pendingFlushes.isEmpty() || stageBuffer.position() > 0)) {
                    try {
                        drainAllPendingAndStageHoldingBothLocks(false);
                    } catch (IOException e) {
                        flushErr = e;
                    }
                }
                closed = true;
                try {
                    writer.close();
                } catch (IOException e) {
                    if (flushErr == null) {
                        throw e;
                    }
                    flushErr.addSuppressed(e);
                    throw flushErr;
                }
                if (flushErr != null) {
                    throw flushErr;
                }
            } finally {
                shardLock.unlock();
            }
        } finally {
            ioLock.unlock();
        }
    }

    private static final class PendingStageChunk {
        final ByteBuffer buffer;
        final long expectedSeq;
        final long expectedStartOff;
        final int totalBytes;
        final boolean rotateAfter;

        PendingStageChunk(
                ByteBuffer buffer,
                long expectedSeq,
                long expectedStartOff,
                int totalBytes,
                boolean rotateAfter) {
            this.buffer = buffer;
            this.expectedSeq = expectedSeq;
            this.expectedStartOff = expectedStartOff;
            this.totalBytes = totalBytes;
            this.rotateAfter = rotateAfter;
        }
    }

    private static final class CommitTicket {
        final byte[] encoded;
        final boolean trackInFlight;
        final Thread waiter;
        volatile boolean done;
        volatile WalWriteException failure;
        long applyToken;

        CommitTicket(byte[] encoded, boolean trackInFlight) {
            this.encoded = encoded;
            this.trackInFlight = trackInFlight;
            this.waiter = Thread.currentThread();
        }
    }

    /**
     * 分片内轻量在途应用水位追踪器（严格位于锁层级最末端：keyLock → shardLock → inFlightLock）。
     * 采用紧凑原始数组（常规活跃数 0–2），零对象分配。
     */
    private static final class InFlightApplyTracker {
        private long nextToken = 1L;
        private long[] tokens = new long[8];
        private long[] seqs = new long[8];
        private long[] offsets = new long[8];
        private int count;

        synchronized long register(long seq, long offset) {
            long token = nextToken++;
            if (token == 0L) {
                token = nextToken++;
            }
            if (count == tokens.length) {
                int newCap = tokens.length * 2;
                tokens = java.util.Arrays.copyOf(tokens, newCap);
                seqs = java.util.Arrays.copyOf(seqs, newCap);
                offsets = java.util.Arrays.copyOf(offsets, newCap);
            }
            tokens[count] = token;
            seqs[count] = seq;
            offsets[count] = offset;
            count++;
            return token;
        }

        synchronized void complete(long token) {
            for (int i = count - 1; i >= 0; i--) {
                if (tokens[i] == token) {
                    int last = --count;
                    if (i != last) {
                        tokens[i] = tokens[last];
                        seqs[i] = seqs[last];
                        offsets[i] = offsets[last];
                    }
                    tokens[last] = 0L;
                    return;
                }
            }
        }

        synchronized WALManager.WALPosition lowWatermark(long currentSeq, long currentOffset) {
            if (count == 0) {
                return new WALManager.WALPosition(currentSeq, currentOffset);
            }
            long minSeq = currentSeq;
            long minOff = currentOffset;
            for (int i = 0; i < count; i++) {
                long s = seqs[i];
                long o = offsets[i];
                if (s < minSeq || (s == minSeq && o < minOff)) {
                    minSeq = s;
                    minOff = o;
                }
            }
            return new WALManager.WALPosition(minSeq, minOff);
        }
    }
}
