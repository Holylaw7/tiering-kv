package io.tieringkv.transaction.metadata;

import io.tieringkv.cluster.wal.ClusterWalPreallocator;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.zip.CRC32C;

/**
 * 全局事务元数据服务（ADR-0084 + ADR-0350 + Wave 10E ADR-0398 + Wave 11B ADR-0400）：
 * 命令经 Raft 提案 + 本地日志严格 WAL-before-Apply（先 {@code fdatasync} 再改内存状态），
 * 全链路使用 {@link ReentrantLock} 零虚拟线程钉死，支持 Presumed Abort 原子提交决策、
 * 过期孤儿锁原子中止墓碑（防迟到 {@code DECIDE_COMMIT} 脑裂）与批量异步 Finalize。
 *
 * <p>Wave 11B（ADR-0400）：新日志升级为自描述 {@code TKML v2}（8B 魔数头 + 硬件 {@code CRC32C} 逐帧校验 +
 * 渐进物理清零预分配），100% 向前兼容存量 v1 变长日志；重启精确定位 {@code logicalPos}（绝不跳至物理尾零之后），
 * 正常 {@code close()} 精确截断尾零。
 */
public final class TransactionMetadataService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TransactionMetadataService.class);

    public static final int LOG_MAGIC_V2 = 0x544B4D4C; // "TKML"（1,414,221,132 >> MAX_RECORD_BYTES，与 v1 长度域不相交）
    public static final int LOG_VERSION_V2 = 2;
    static final int LOG_HEADER_V2_BYTES = 8;
    private static final int MAX_RECORD_BYTES = 1 << 20;
    private static final int INITIAL_WRITE_BUFFER_BYTES = 16 * 1024;
    private static final int MAX_RETAINED_WRITE_BUFFER_BYTES = 256 * 1024;
    private static final int TXN_STRIPE_COUNT = 256;

    enum LogFormat {
        UNINITIALIZED,
        V1,
        V2
    }

    private record LogScanResult(
            List<TxnMetaCommand> commands,
            LogFormat format,
            long logicalEnd,
            long physicalSize,
            boolean needsTruncateToLogicalEnd) {
    }

    /** 精确字节计数输入流（用于追踪合法逻辑尾偏移与零尾/半帧位置）。 */
    private static final class CountingInputStream extends FilterInputStream {
        private long bytesRead;

        CountingInputStream(InputStream in) {
            super(in);
        }

        long bytesRead() {
            return bytesRead;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b != -1) {
                bytesRead++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                bytesRead += n;
            }
            return n;
        }
    }

    private final Function<byte[], CompletableFuture<Long>> proposer;
    private final Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender;
    private final BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender;
    private final Function<byte[], CompletableFuture<Long>> fusedDecideCommitSender;
    private final ClusterWalPreallocator.PreallocConfig preallocConfig;
    private final TransactionMetadataState state = new TransactionMetadataState();
    private final Path logPath;
    private final FileChannel channel;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final CRC32C reusableCrc32c = new CRC32C();
    private ByteBuffer writeBuffer = ByteBuffer.allocateDirect(INITIAL_WRITE_BUFFER_BYTES);
    private LogFormat logFormat = LogFormat.UNINITIALIZED;
    private long logicalPos;
    private long allocatedSize;
    private final ReentrantLock commitQueueLock = new ReentrantLock();
    private final Condition commitDoneCondition = commitQueueLock.newCondition();
    private final ArrayDeque<LogAppendTicket> pendingAppends = new ArrayDeque<>();
    private final ReentrantLock[] txnStripes = createTxnStripes();
    private boolean flushing;
    private volatile boolean closed;

    private static final class LogAppendTicket {
        final byte[][] frames;
        boolean done;
        Throwable error;

        LogAppendTicket(byte[][] frames) {
            this.frames = frames;
        }
    }

    private static ReentrantLock[] createTxnStripes() {
        ReentrantLock[] stripes = new ReentrantLock[TXN_STRIPE_COUNT];
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new ReentrantLock();
        }
        return stripes;
    }

    private ReentrantLock txnStripe(String txnId) {
        int hash = txnId == null ? 0 : txnId.hashCode();
        return txnStripes[(hash & 0x7fffffff) & (TXN_STRIPE_COUNT - 1)];
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer) throws IOException {
        this(proposer, null, null, null, null, ClusterWalPreallocator.PreallocConfig.defaults(), null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath) throws IOException {
        this(proposer, logPath, null, null, null, ClusterWalPreallocator.PreallocConfig.defaults(), null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath,
            ClusterWalPreallocator.PreallocConfig preallocConfig) throws IOException {
        this(proposer, logPath, null, null, null, preallocConfig, null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath,
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender,
            BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender)
            throws IOException {
        this(proposer, logPath, commitBatchSender, remoteQuerySender, null,
                ClusterWalPreallocator.PreallocConfig.defaults(), null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath,
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender,
            BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender,
            Function<byte[], CompletableFuture<Long>> fusedDecideCommitSender)
            throws IOException {
        this(proposer, logPath, commitBatchSender, remoteQuerySender, fusedDecideCommitSender,
                ClusterWalPreallocator.PreallocConfig.defaults(), null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath,
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender,
            BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender,
            Function<byte[], CompletableFuture<Long>> fusedDecideCommitSender,
            ClusterWalPreallocator.PreallocConfig preallocConfig)
            throws IOException {
        this(proposer, logPath, commitBatchSender, remoteQuerySender, fusedDecideCommitSender,
                preallocConfig, null);
    }

    private TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath,
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender,
            BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender,
            Function<byte[], CompletableFuture<Long>> fusedDecideCommitSender,
            ClusterWalPreallocator.PreallocConfig preallocConfig,
            LogScanResult preScanned)
            throws IOException {
        this.proposer = proposer;
        this.logPath = logPath;
        this.commitBatchSender = commitBatchSender;
        this.remoteQuerySender = remoteQuerySender;
        this.fusedDecideCommitSender = fusedDecideCommitSender;
        this.preallocConfig = Objects.requireNonNull(preallocConfig, "preallocConfig");
        if (logPath == null) {
            this.channel = null;
        } else {
            LogScanResult scan = preScanned != null ? preScanned : scanLog(logPath);
            FileChannel opened = FileChannel.open(logPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                this.logFormat = scan.format();
                this.logicalPos = scan.logicalEnd();
                this.allocatedSize = Math.max(scan.physicalSize(), opened.size());
                if (scan.needsTruncateToLogicalEnd() && this.allocatedSize > this.logicalPos) {
                    opened.truncate(this.logicalPos);
                    opened.force(true);
                    this.allocatedSize = this.logicalPos;
                }
                opened.position(this.logicalPos);
            } catch (IOException | RuntimeException ex) {
                try {
                    opened.close();
                } catch (IOException ignored) {
                    // 清理失败句柄
                }
                throw ex;
            }
            this.channel = opened;
        }
    }

    /** 崩溃恢复：从本地日志重建状态（不重新提案，使用默认/环境变量预分配配置）。 */
    public static TransactionMetadataService recover(
            Path logPath,
            Function<byte[], CompletableFuture<Long>> proposer) throws IOException {
        return recover(logPath, proposer, ClusterWalPreallocator.PreallocConfig.defaults());
    }

    /** 崩溃恢复：单次扫描自描述 {@code TKML v2} 或存量 v1 日志并精确定位 {@code logicalPos}。 */
    public static TransactionMetadataService recover(
            Path logPath,
            Function<byte[], CompletableFuture<Long>> proposer,
            ClusterWalPreallocator.PreallocConfig preallocConfig) throws IOException {
        Objects.requireNonNull(logPath, "logPath");
        Objects.requireNonNull(preallocConfig, "preallocConfig");
        LogScanResult scan = scanLog(logPath);
        TransactionMetadataService service = new TransactionMetadataService(
                proposer, logPath, null, null, null, preallocConfig, scan);
        try {
            for (TxnMetaCommand command : scan.commands()) {
                service.state.apply(command);
            }
        } catch (RuntimeException e) {
            closeQuietly(service);
            throw e;
        }
        return service;
    }

    public ClusterWalPreallocator.PreallocConfig preallocConfig() {
        return preallocConfig;
    }

    /** 当前有效逻辑日志字节位置（测试/观测专用）。 */
    public long logicalPosition() {
        ioLock.lock();
        try {
            return logicalPos;
        } finally {
            ioLock.unlock();
        }
    }

    public TransactionMetadataState state() {
        return state;
    }

    public CompletableFuture<Void> register(
            String txnId, byte[] primary, long startTS,
            Map<String, List<TxnMessages.Mutation>> regionMutations) {
        return propose(TxnMetaCommand.register(txnId, primary, startTS,
                regionMutations));
    }

    public CompletableFuture<Void> prepare(String txnId, long commitTS) {
        return propose(TxnMetaCommand.prepare(txnId, commitTS));
    }

    /**
     * Presumed Abort 原子提交决策（Wave 10E / ADR-0398）：
     * 单次提案持久化完整 {@code primary / startTS / commitTS / regionMutations}，跳过 {@code REGISTER}。
     */
    public CompletableFuture<Void> decideCommit(
            String txnId, byte[] primary, long startTS, long commitTS,
            Map<String, List<TxnMessages.Mutation>> regionMutations) {
        return propose(TxnMetaCommand.decideCommit(
                txnId, primary, startTS, commitTS, regionMutations));
    }

    /** 是否支持与 Metadata/TSO 同址融合的 {@code TXN_METADATA_DECIDE_COMMIT}（省去独立 commitTS RTT）。 */
    public boolean supportsFusedDecideCommit() {
        return fusedDecideCommitSender != null;
    }

    /**
     * 融合 TSO 授时与 Presumed Abort 原子决策落盘（Wave 10E Round 2）：
     * 单次 RPC 在 {@code MetadataRuntime} 上严格于 prewrite 之后分配单调 {@code commitTS} 并
     * 原子 WAL-before-Apply 持久化 {@code PREPARE}，返回权威 {@code commitTS}。
     */
    public CompletableFuture<Long> decideCommitWithTso(
            String txnId, byte[] primary, long startTS,
            Map<String, List<TxnMessages.Mutation>> regionMutations) {
        if (fusedDecideCommitSender == null) {
            throw new IllegalStateException("fused decideCommit sender not configured");
        }
        TxnMetaCommand template = TxnMetaCommand.decideCommit(
                txnId, primary, startTS, 0L, regionMutations);
        validateNotAbortedIfCommitPath(template);
        byte[] payload = TxnMetaCodec.encode(template);
        return fusedDecideCommitSender.apply(payload).thenApply(commitTS -> {
            TxnMetaCommand applied = TxnMetaCommand.decideCommit(
                    txnId, primary, startTS, commitTS, regionMutations)
                    .withDecisionIndex(commitTS);
            ReentrantLock lock = txnStripe(txnId);
            lock.lock();
            try {
                validateNotAbortedIfCommitPath(applied);
                if (channel != null) {
                    appendLog(TxnMetaCodec.encode(applied));
                }
                state.apply(applied);
            } finally {
                lock.unlock();
            }
            return commitTS;
        });
    }

    public CompletableFuture<Void> commit(String txnId, long commitTS) {
        return propose(TxnMetaCommand.commit(txnId, commitTS));
    }

    /** 批量异步 Finalize 提交（Wave 10E / ADR-0398）：远端合批 RPC 或本地单次 GroupCommit 落盘。 */
    public CompletableFuture<Void> commitBatch(List<TxnMetaCodec.CommitBatchEntry> batch) {
        if (batch == null || batch.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        if (commitBatchSender != null) {
            return commitBatchSender.apply(batch).thenRun(() -> {
                long idx = System.currentTimeMillis();
                for (int i = 0; i < batch.size(); i++) {
                    TxnMetaCodec.CommitBatchEntry e = batch.get(i);
                    ReentrantLock lock = txnStripe(e.txnId());
                    lock.lock();
                    try {
                        state.apply(TxnMetaCommand.commit(e.txnId(), e.commitTS())
                                .withDecisionIndex(idx));
                    } finally {
                        lock.unlock();
                    }
                }
            });
        }
        applyLocalCommitBatch(batch);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * 权威查询事务元数据状态（Wave 10E / ADR-0398 红线 1）：
     * {@code abortIfUnknown=true} 时，若权威节点上该事务为 {@code UNKNOWN}，则先原子落盘
     * {@code ROLLED_BACK} 墓碑再返回 {@code ROLLED_BACK}，严防迟到 {@code DECIDE_COMMIT} 脑裂。
     */
    public CompletableFuture<TxnMetaEntry> queryStatus(String txnId, boolean abortIfUnknown) {
        if (remoteQuerySender != null) {
            return remoteQuerySender.apply(txnId, abortIfUnknown);
        }
        return CompletableFuture.completedFuture(
                queryOrAbortUnknownLocal(txnId, abortIfUnknown));
    }

    public CompletableFuture<Void> rollback(String txnId) {
        return propose(TxnMetaCommand.rollback(txnId));
    }

    /** 生命周期状态持久化（ADR-0091）。 */
    public CompletableFuture<Void> recordLifecycle(
            String txnId, long startTS,
            io.tieringkv.transaction.lifecycle.TxnLifecycleState state,
            long expireAtMillis) {
        return propose(TxnMetaCommand.lifecycle(txnId, startTS,
                state.name(), expireAtMillis));
    }

    public Map<String, io.tieringkv.transaction.lifecycle.TxnLifecycleRecord>
            lifecycleSnapshot() {
        return state.lifecycleSnapshot();
    }

    private CompletableFuture<Void> propose(TxnMetaCommand command) {
        validateNotAbortedIfCommitPath(command);
        byte[] payload = TxnMetaCodec.encode(command);
        // ADR-0087 + ADR-0350 + ADR-0398：Raft-first + 严格 WAL-before-Apply（先落盘再改内存状态）
        return proposer.apply(payload).thenAccept(index -> {
            TxnMetaCommand indexed = command.withDecisionIndex(index);
            ReentrantLock lock = txnStripe(command.txnId());
            lock.lock();
            try {
                validateNotAbortedIfCommitPath(indexed);
                if (channel != null) {
                    appendLog(TxnMetaCodec.encode(indexed));
                }
                state.apply(indexed);
            } finally {
                lock.unlock();
            }
        });
    }

    /**
     * 直接应用远端元数据命令（ADR-0093 + ADR-0350 + ADR-0398 红线 1 & 3）：
     * 按 {@code txnId} 分条串行校验，严格先 {@code appendLog}（{@code fdatasync}）落盘，
     * 成功后才更新内存 {@link TransactionMetadataState}，磁盘故障下零幽灵状态。
     */
    public void applyLocal(TxnMetaCommand command) {
        ReentrantLock lock = txnStripe(command.txnId());
        lock.lock();
        try {
            validateNotAbortedIfCommitPath(command);
            TxnMetaCommand indexed = command.withDecisionIndex(System.currentTimeMillis());
            appendLog(TxnMetaCodec.encode(indexed));
            state.apply(indexed);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 批量应用异步 Finalize {@code COMMIT}（Wave 10E / ADR-0398 红线 3 & 4）：
     * 全部条目合并为单次 {@code appendLogBatch} 进入既有 GroupCommit {@code fdatasync}，
     * 落盘成功后批量推进内存终态并触发有界淘汰，全链路零 {@code synchronized}。
     */
    public void applyLocalCommitBatch(List<TxnMetaCodec.CommitBatchEntry> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        long decisionIdx = System.currentTimeMillis();
        int n = batch.size();
        TxnMetaCommand[] commands = new TxnMetaCommand[n];
        byte[][] frames = new byte[n][];
        for (int i = 0; i < n; i++) {
            TxnMetaCodec.CommitBatchEntry entry = batch.get(i);
            TxnMetaCommand cmd = TxnMetaCommand.commit(entry.txnId(), entry.commitTS())
                    .withDecisionIndex(decisionIdx);
            commands[i] = cmd;
            frames[i] = TxnMetaCodec.encode(cmd);
        }
        appendLogBatch(frames);
        for (int i = 0; i < n; i++) {
            TxnMetaCommand cmd = commands[i];
            ReentrantLock lock = txnStripe(cmd.txnId());
            lock.lock();
            try {
                state.apply(cmd);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * 权威元数据查询与过期孤儿锁原子中止墓碑落盘（Wave 10E / ADR-0398 红线 1）：
     * {@code abortIfUnknown=true} 且事务未知时，在同一 {@code txnStripe} 锁内先持久化
     * {@code ROLLED_BACK} 墓碑再返回，与迟到 {@code DECIDE_COMMIT} 严格线性化，绝不脑裂。
     */
    public TxnMetaEntry queryOrAbortUnknownLocal(String txnId, boolean abortIfUnknown) {
        if (!abortIfUnknown) {
            TxnMetaEntry existing = state.get(txnId);
            if (existing != null) {
                return existing;
            }
            if (state.isAborted(txnId)) {
                return abortedEntry(txnId);
            }
            return null;
        }
        ReentrantLock lock = txnStripe(txnId);
        lock.lock();
        try {
            TxnMetaEntry existing = state.get(txnId);
            if (existing != null) {
                return existing;
            }
            if (state.isAborted(txnId)) {
                return abortedEntry(txnId);
            }
            TxnMetaCommand tombstone = TxnMetaCommand.abortTombstone(txnId)
                    .withDecisionIndex(System.currentTimeMillis());
            appendLog(TxnMetaCodec.encode(tombstone));
            state.apply(tombstone);
            TxnMetaEntry created = state.get(txnId);
            return created != null ? created : abortedEntry(txnId);
        } finally {
            lock.unlock();
        }
    }

    private void validateNotAbortedIfCommitPath(TxnMetaCommand command) {
        if (command.type() == TxnMetaCommand.Type.PREPARE
                || (command.type() == TxnMetaCommand.Type.REGISTER
                && !TxnMetaEntry.State.ROLLED_BACK.name().equals(command.lifecycleState()))) {
            if (state.isAborted(command.txnId())) {
                throw new IllegalStateException("txn already aborted: " + command.txnId());
            }
        }
    }

    private static TxnMetaEntry abortedEntry(String txnId) {
        return new TxnMetaEntry(txnId, new byte[0], 0L, 0L, -1L,
                TxnMetaEntry.State.ROLLED_BACK, Map.of());
    }

    /** 从 Raft 已应用命令重建状态（ADR-0087）：索引=命令在日志中的位置。 */
    public static TransactionMetadataService recoverFromRaft(
            List<byte[]> raftCommands,
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath) throws IOException {
        TransactionMetadataService service =
                new TransactionMetadataService(proposer, logPath);
        try {
            for (int i = 0; i < raftCommands.size(); i++) {
                service.state.apply(TxnMetaCodec.decode(raftCommands.get(i))
                        .withDecisionIndex(i));
            }
        } catch (RuntimeException e) {
            closeQuietly(service);
            throw e;
        }
        return service;
    }

    private static void closeQuietly(TransactionMetadataService service) {
        try {
            service.close();
        } catch (IOException ignored) {
            // 恢复失败路径：关闭日志流失败不掩盖原始异常
        }
    }

    private void appendLog(byte[] payload) {
        appendLogBatch(new byte[][]{payload});
    }

    /**
     * Leader-Follower Group Commit（ADR-0350 + ADR-0394 + ADR-0398 + Wave 11B ADR-0400）：
     * 全程使用 {@link ReentrantLock} + {@link Condition}（零虚拟线程钉死），新文件自动采用
     * {@code TKML v2}（硬件 {@code CRC32C} + 物理清零预分配），稳态单次定位写 + {@code fdatasync}
     * 零 {@code i_size} 变更；存量 v1 文件自动保持 v1 紧凑续写零混帧风险。
     */
    private void appendLogBatch(byte[][] frames) {
        if (channel == null || frames.length == 0) {
            return;
        }
        LogAppendTicket ticket = new LogAppendTicket(frames);
        List<LogAppendTicket> batch;
        commitQueueLock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("metadata log append failed",
                        new IOException("metadata log is closed"));
            }
            pendingAppends.addLast(ticket);
            while (!ticket.done && flushing) {
                try {
                    commitDoneCondition.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("metadata log append interrupted", e);
                }
            }
            if (ticket.done) {
                rethrowIfFailed(ticket.error);
                return;
            }
            flushing = true;
            batch = new ArrayList<>(pendingAppends.size());
            while (!pendingAppends.isEmpty()) {
                batch.add(pendingAppends.pollFirst());
            }
        } finally {
            commitQueueLock.unlock();
        }
        Throwable failure = null;
        try {
            ioLock.lock();
            try {
                boolean writingV2Header = (logFormat == LogFormat.UNINITIALIZED && preallocConfig.enabled());
                boolean useV2Frames = writingV2Header || logFormat == LogFormat.V2;
                boolean usePrealloc = useV2Frames && preallocConfig.enabled();

                int totalBytes = writingV2Header ? LOG_HEADER_V2_BYTES : 0;
                int perFrameHeader = useV2Frames ? 8 : 4;
                for (int i = 0; i < batch.size(); i++) {
                    byte[][] ticketFrames = batch.get(i).frames;
                    for (int j = 0; j < ticketFrames.length; j++) {
                        totalBytes += perFrameHeader + ticketFrames[j].length;
                    }
                }
                ByteBuffer buf = ensureWriteBuffer(totalBytes);
                buf.clear();
                if (writingV2Header) {
                    buf.putInt(LOG_MAGIC_V2);
                    buf.putInt(LOG_VERSION_V2);
                }
                for (int i = 0; i < batch.size(); i++) {
                    byte[][] ticketFrames = batch.get(i).frames;
                    for (int j = 0; j < ticketFrames.length; j++) {
                        byte[] p = ticketFrames[j];
                        buf.putInt(p.length);
                        if (useV2Frames) {
                            reusableCrc32c.reset();
                            reusableCrc32c.update(p, 0, p.length);
                            buf.putInt((int) reusableCrc32c.getValue());
                        }
                        buf.put(p);
                    }
                }
                buf.flip();

                long prevPos = logicalPos;
                boolean preallocatedThisWrite = false;
                try {
                    if (usePrealloc) {
                        allocatedSize = ClusterWalPreallocator.ensureCapacity(
                                channel, allocatedSize, prevPos + totalBytes, preallocConfig.maxStepBytes());
                        preallocatedThisWrite = true;
                    }
                    ClusterWalPreallocator.writeFullyAt(channel, buf, prevPos);
                    // ADR-0350 + ADR-0394 + ADR-0400：fdatasync 强制落盘（预分配区间内零 i_size 变更）
                    channel.force(false);
                } catch (IOException io) {
                    if (usePrealloc) {
                        if (preallocatedThisWrite) {
                            ClusterWalPreallocator.zeroRangeBestEffort(channel, prevPos, totalBytes);
                        }
                    } else {
                        rollbackPartialWrite(prevPos);
                    }
                    throw io;
                } finally {
                    if (writeBuffer.capacity() > MAX_RETAINED_WRITE_BUFFER_BYTES) {
                        writeBuffer = ByteBuffer.allocateDirect(INITIAL_WRITE_BUFFER_BYTES);
                    }
                }
                if (writingV2Header) {
                    logFormat = LogFormat.V2;
                } else if (logFormat == LogFormat.UNINITIALIZED) {
                    logFormat = LogFormat.V1;
                }
                logicalPos = prevPos + totalBytes;
                if (logicalPos > allocatedSize) {
                    allocatedSize = logicalPos;
                }
            } finally {
                ioLock.unlock();
            }
        } catch (Throwable t) {
            failure = t;
        } finally {
            commitQueueLock.lock();
            try {
                for (int i = 0; i < batch.size(); i++) {
                    LogAppendTicket t = batch.get(i);
                    t.error = failure;
                    t.done = true;
                }
                flushing = false;
                commitDoneCondition.signalAll();
            } finally {
                commitQueueLock.unlock();
            }
        }
        rethrowIfFailed(failure);
    }

    private ByteBuffer ensureWriteBuffer(int requiredBytes) {
        if (writeBuffer.capacity() < requiredBytes) {
            int nextCap = Math.max(requiredBytes, writeBuffer.capacity() * 2);
            writeBuffer = ByteBuffer.allocateDirect(nextCap);
        }
        return writeBuffer;
    }

    private void rollbackPartialWrite(long prevPos) {
        try {
            channel.truncate(prevPos);
            channel.position(prevPos);
            allocatedSize = prevPos;
        } catch (IOException ignored) {
            // 磁盘已满/只读时截断尽力而为，不掩盖原始 I/O 异常
        }
    }

    private static void rethrowIfFailed(Throwable error) {
        if (error == null) {
            return;
        }
        if (error instanceof Error err) {
            throw err;
        }
        if (error instanceof RuntimeException rt) {
            throw rt;
        }
        throw new IllegalStateException("metadata log append failed", error);
    }

    /**
     * 自描述扫描元数据日志（支持 {@code TKML v2} 硬件 {@code CRC32C} + 存量 v1 向前兼容）：
     * <ul>
     *   <li>存量 v1（首 4B {@code != TKML}）：逐帧读取并容忍尾部物理截断；</li>
     *   <li>{@code TKML v2}：紧凑文件、文件中段、零尾后非零字节均严格 Fail-Closed 抛 {@link IOException}；
     *       仅在未封口预分配崩溃态且失配帧之后至文件尾 100% 全为 {@code 0x00} 时截断回退至 {@code lastGoodOffset} 并打 {@code WARN} 自愈（ADR-0400 细节点 A）。</li>
     * </ul>
     */
    private static LogScanResult scanLog(Path path) throws IOException {
        if (!Files.exists(path)) {
            return new LogScanResult(List.of(), LogFormat.UNINITIALIZED, 0L, 0L, false);
        }
        long fileSize = Files.size(path);
        if (fileSize == 0L) {
            return new LogScanResult(List.of(), LogFormat.UNINITIALIZED, 0L, 0L, false);
        }
        if (fileSize < 4L) {
            return new LogScanResult(List.of(), LogFormat.UNINITIALIZED, 0L, fileSize, true);
        }
        List<TxnMetaCommand> commands = new ArrayList<>();
        try (InputStream raw = Files.newInputStream(path);
             BufferedInputStream buffered = new BufferedInputStream(raw)) {
            buffered.mark(8);
            CountingInputStream counter = new CountingInputStream(buffered);
            DataInputStream in = new DataInputStream(counter);
            int firstInt = in.readInt();
            if (firstInt == LOG_MAGIC_V2) {
                int version;
                try {
                    version = in.readInt();
                } catch (EOFException eof) {
                    throw new IOException("truncated TKML v2 metadata log header: " + path, eof);
                }
                if (version != LOG_VERSION_V2) {
                    throw new IOException("unsupported metadata log version: " + version);
                }
                return scanV2Frames(path, in, counter, fileSize, commands);
            }
            // 存量 v1 变长格式：重置流从 offset=0 解析
            buffered.reset();
            CountingInputStream v1Counter = new CountingInputStream(buffered);
            DataInputStream v1In = new DataInputStream(v1Counter);
            return scanV1Frames(v1In, v1Counter, fileSize, commands);
        }
    }

    private static LogScanResult scanV1Frames(DataInputStream in,
                                              CountingInputStream counter,
                                              long fileSize,
                                              List<TxnMetaCommand> commands) throws IOException {
        long logicalEnd = 0L;
        boolean needsTruncate = false;
        while (true) {
            long frameStart = counter.bytesRead();
            int length;
            try {
                length = in.readInt();
            } catch (EOFException e) {
                if (counter.bytesRead() > frameStart) {
                    needsTruncate = true;
                }
                logicalEnd = frameStart;
                break;
            }
            if (length <= 0 || length > MAX_RECORD_BYTES) {
                throw new IOException("invalid metadata record length: " + length);
            }
            byte[] payload = new byte[length];
            try {
                in.readFully(payload);
            } catch (EOFException e) {
                needsTruncate = true;
                logicalEnd = frameStart;
                break; // 存量 v1 尾部截断容忍
            }
            commands.add(TxnMetaCodec.decode(payload));
            logicalEnd = counter.bytesRead();
        }
        return new LogScanResult(commands, LogFormat.V1, logicalEnd, fileSize, needsTruncate);
    }

    private static LogScanResult scanV2Frames(Path path,
                                              DataInputStream in,
                                              CountingInputStream counter,
                                              long fileSize,
                                              List<TxnMetaCommand> commands) throws IOException {
        long logicalEnd = LOG_HEADER_V2_BYTES;
        boolean needsTruncate = false;
        CRC32C crc = new CRC32C();
        while (true) {
            long frameStart = counter.bytesRead();
            int length;
            try {
                length = in.readInt();
            } catch (EOFException e) {
                if (counter.bytesRead() > frameStart) {
                    needsTruncate = true; // 物理半 int 截断尾容忍
                }
                logicalEnd = frameStart;
                break;
            }
            if (length == 0) {
                if (ClusterWalPreallocator.isRemainingAllZero(in)) {
                    logicalEnd = frameStart;
                    break; // 合法预分配全零尾，保留已分配物理块供续写
                }
                throw new IOException("corrupted metadata log zero-length frame followed by non-zero bytes at offset="
                        + frameStart);
            }
            if (length < 0 || length > MAX_RECORD_BYTES) {
                throw new IOException("invalid metadata record length: " + length);
            }
            int expectedCrc;
            byte[] payload = new byte[length];
            try {
                expectedCrc = in.readInt();
                in.readFully(payload);
            } catch (EOFException e) {
                // 物理尾部半帧截断（兼容 Phase22DiskChaosTest / CoordinatorCrashRecoveryTest）
                needsTruncate = true;
                logicalEnd = frameStart;
                break;
            }
            long frameEnd = counter.bytesRead();
            crc.reset();
            crc.update(payload, 0, payload.length);
            int actualCrc = (int) crc.getValue();
            if (actualCrc != expectedCrc) {
                // ADR-0400 细节点 A：
                // 1) 紧凑文件（frameEnd == fileSize，无预分配零尾）→ 严格 Fail-Closed；
                // 2) 中段损坏（frameEnd < fileSize 且后续含非零字节）→ 严格 Fail-Closed；
                // 3) 仅未封口预分配崩溃态且 frameEnd 之后至文件尾 100% 全为 0x00 → 截断至 frameStart 并打 WARN 自愈
                if (frameEnd < fileSize && ClusterWalPreallocator.isRemainingAllZero(in)) {
                    log.warn("Truncating torn tail frame in unsealed preallocated metadata log {} "
                                    + "at offset={} (frameEnd={}, fileSize={}, expectedCrc={}, actualCrc={})",
                            path.getFileName(), frameStart, frameEnd, fileSize,
                            Integer.toHexString(expectedCrc), Integer.toHexString(actualCrc));
                    needsTruncate = true;
                    logicalEnd = frameStart;
                    break;
                }
                throw new IOException("metadata log frame CRC32C mismatch at offset=" + frameStart
                        + ": expected=" + Integer.toHexString(expectedCrc)
                        + " actual=" + Integer.toHexString(actualCrc));
            }
            try {
                commands.add(TxnMetaCodec.decode(payload));
            } catch (RuntimeException ex) {
                throw new IOException("corrupted metadata log payload at offset=" + frameStart, ex);
            }
            logicalEnd = frameEnd;
        }
        return new LogScanResult(commands, LogFormat.V2, logicalEnd, fileSize, needsTruncate);
    }

    @Override
    public void close() throws IOException {
        commitQueueLock.lock();
        try {
            closed = true;
            while (flushing || !pendingAppends.isEmpty()) {
                try {
                    commitDoneCondition.await(50L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            commitDoneCondition.signalAll();
        } finally {
            commitQueueLock.unlock();
        }
        if (channel != null) {
            ioLock.lock();
            try {
                try {
                    if (channel.isOpen()) {
                        ClusterWalPreallocator.compactAndForce(channel, logicalPos, allocatedSize);
                        allocatedSize = logicalPos;
                    }
                } finally {
                    channel.close();
                }
            } finally {
                ioLock.unlock();
            }
        }
    }
}
