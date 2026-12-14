package io.tieringkv.transaction.metadata;

import io.tieringkv.transaction.rpc.TxnMessages;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 全局事务元数据服务（ADR-0084 + ADR-0350 + Wave 10E ADR-0398）：
 * 命令经 Raft 提案 + 本地日志严格 WAL-before-Apply（先 {@code fdatasync} 再改内存状态），
 * 全链路使用 {@link ReentrantLock} 零虚拟线程钉死，支持 Presumed Abort 原子提交决策、
 * 过期孤儿锁原子中止墓碑（防迟到 {@code DECIDE_COMMIT} 脑裂）与批量异步 Finalize。
 */
public final class TransactionMetadataService implements AutoCloseable {

    private static final int INITIAL_WRITE_BUFFER_BYTES = 16 * 1024;
    private static final int MAX_RETAINED_WRITE_BUFFER_BYTES = 256 * 1024;
    private static final int TXN_STRIPE_COUNT = 256;

    private final Function<byte[], CompletableFuture<Long>> proposer;
    private final Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender;
    private final BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender;
    private final Function<byte[], CompletableFuture<Long>> fusedDecideCommitSender;
    private final TransactionMetadataState state = new TransactionMetadataState();
    private final Path logPath;
    private final FileChannel channel;
    private final ReentrantLock ioLock = new ReentrantLock();
    private ByteBuffer writeBuffer = ByteBuffer.allocateDirect(INITIAL_WRITE_BUFFER_BYTES);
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
        this(proposer, null, null, null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath) throws IOException {
        this(proposer, logPath, null, null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath,
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender,
            BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender)
            throws IOException {
        this(proposer, logPath, commitBatchSender, remoteQuerySender, null);
    }

    public TransactionMetadataService(
            Function<byte[], CompletableFuture<Long>> proposer,
            Path logPath,
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> commitBatchSender,
            BiFunction<String, Boolean, CompletableFuture<TxnMetaEntry>> remoteQuerySender,
            Function<byte[], CompletableFuture<Long>> fusedDecideCommitSender)
            throws IOException {
        this.proposer = proposer;
        this.logPath = logPath;
        this.commitBatchSender = commitBatchSender;
        this.remoteQuerySender = remoteQuerySender;
        this.fusedDecideCommitSender = fusedDecideCommitSender;
        if (logPath == null) {
            this.channel = null;
        } else {
            FileChannel opened = FileChannel.open(logPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            opened.position(opened.size());
            this.channel = opened;
        }
    }

    /** 崩溃恢复：从本地日志重建状态（不重新提案）。 */
    public static TransactionMetadataService recover(
            Path logPath,
            java.util.function.Function<byte[], CompletableFuture<Long>>
                    proposer) throws IOException {
        TransactionMetadataService service =
                new TransactionMetadataService(proposer, logPath);
        try {
            for (TxnMetaCommand command : readLog(logPath)) {
                service.state.apply(command);
            }
        } catch (IOException e) {
            closeQuietly(service);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(service);
            throw e;
        }
        return service;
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
            java.util.function.Function<byte[], CompletableFuture<Long>>
                    proposer,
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
     * Leader-Follower Group Commit（ADR-0350 + v7.0.1 + ADR-0394 + Wave 10E ADR-0398）：
     * 全程使用 {@link ReentrantLock} + {@link Condition}（零虚拟线程钉死），并发单帧与合批帧合并为单次
     * {@code FileChannel.write + force(false)}（{@code fdatasync}），写盘失败截断回滚半帧并向整批严格传播异常。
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
                int totalBytes = 0;
                for (int i = 0; i < batch.size(); i++) {
                    byte[][] ticketFrames = batch.get(i).frames;
                    for (int j = 0; j < ticketFrames.length; j++) {
                        totalBytes += 4 + ticketFrames[j].length;
                    }
                }
                ByteBuffer buf = ensureWriteBuffer(totalBytes);
                buf.clear();
                for (int i = 0; i < batch.size(); i++) {
                    byte[][] ticketFrames = batch.get(i).frames;
                    for (int j = 0; j < ticketFrames.length; j++) {
                        byte[] p = ticketFrames[j];
                        buf.putInt(p.length);
                        buf.put(p);
                    }
                }
                buf.flip();
                long prevPos = channel.position();
                try {
                    while (buf.hasRemaining()) {
                        channel.write(buf);
                    }
                    // ADR-0350 + ADR-0394：fdatasync 强制落盘，避免 ext4 delayed allocation 静默吞 ENOSPC
                    channel.force(false);
                } catch (IOException io) {
                    rollbackPartialWrite(prevPos);
                    throw io;
                } finally {
                    if (writeBuffer.capacity() > MAX_RETAINED_WRITE_BUFFER_BYTES) {
                        writeBuffer = ByteBuffer.allocateDirect(INITIAL_WRITE_BUFFER_BYTES);
                    }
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

    private static List<TxnMetaCommand> readLog(Path path) throws IOException {
        List<TxnMetaCommand> commands = new ArrayList<>();
        if (!Files.exists(path)) {
            return commands;
        }
        try (InputStream raw = Files.newInputStream(path);
             DataInputStream in = new DataInputStream(
                     new BufferedInputStream(raw))) {
            while (true) {
                int length;
                try {
                    length = in.readInt();
                } catch (EOFException e) {
                    break;
                }
                if (length <= 0 || length > 1 << 20) {
                    throw new IOException("invalid metadata record length");
                }
                byte[] payload = new byte[length];
                try {
                    in.readFully(payload);
                } catch (EOFException e) {
                    break; // 尾部截断容忍
                }
                commands.add(TxnMetaCodec.decode(payload));
            }
        }
        return commands;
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
                        channel.force(true);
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
