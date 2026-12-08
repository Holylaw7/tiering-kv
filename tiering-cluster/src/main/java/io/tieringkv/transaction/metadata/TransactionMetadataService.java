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

/**
 * 全局事务元数据服务（ADR-0084）：命令经 Raft 提案 + 本地日志兜底，
 * 状态机可恢复，Coordinator 崩溃后可续跑。
 */
public final class TransactionMetadataService implements AutoCloseable {

    private static final int INITIAL_WRITE_BUFFER_BYTES = 16 * 1024;
    private static final int MAX_RETAINED_WRITE_BUFFER_BYTES = 256 * 1024;

    private final java.util.function.Function<byte[], CompletableFuture<Long>>
            proposer;
    private final TransactionMetadataState state = new TransactionMetadataState();
    private final Path logPath;
    private final FileChannel channel;
    private final Object ioLock = new Object();
    private ByteBuffer writeBuffer = ByteBuffer.allocate(INITIAL_WRITE_BUFFER_BYTES);
    private final Object commitQueueLock = new Object();
    private final ArrayDeque<LogAppendTicket> pendingAppends = new ArrayDeque<>();
    private boolean flushing;
    private volatile boolean closed;

    private static final class LogAppendTicket {
        final byte[] payload;
        boolean done;
        Throwable error;

        LogAppendTicket(byte[] payload) {
            this.payload = payload;
        }
    }

    public TransactionMetadataService(
            java.util.function.Function<byte[], CompletableFuture<Long>>
                    proposer) throws IOException {
        this(proposer, null);
    }

    public TransactionMetadataService(
            java.util.function.Function<byte[], CompletableFuture<Long>>
                    proposer,
            Path logPath) throws IOException {
        this.proposer = proposer;
        this.logPath = logPath;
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

    public CompletableFuture<Void> commit(String txnId, long commitTS) {
        return propose(TxnMetaCommand.commit(txnId, commitTS));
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
        byte[] payload = TxnMetaCodec.encode(command);
        // ADR-0087：Raft-first —— 提案成功（拿到 decisionIndex）后才 apply
        // 状态并追加本地镜像；失败不产生任何本地状态（无幻影）。
        return proposer.apply(payload).thenAccept(index -> {
            TxnMetaCommand indexed = command.withDecisionIndex(index);
            state.apply(indexed);
            appendLog(TxnMetaCodec.encode(indexed));
        });
    }

    /** 直接应用远端元数据命令（ADR-0093：MetadataRuntime 侧）。 */
    public void applyLocal(TxnMetaCommand command) {
        state.apply(command.withDecisionIndex(
                System.currentTimeMillis()));
        appendLog(TxnMetaCodec.encode(command));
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

    /**
     * Leader-Follower Group Commit（ADR-0350 + v7.0.1 + ADR-0394）：
     * 并发写入合并为单次 {@code FileChannel.write + force(false)}（{@code fdatasync}），
     * 写盘失败时截断回滚半帧并严格向整批调用方传播异常，严守“返回即落盘、ENOSPC 真实失败不静默”语义。
     */
    private void appendLog(byte[] payload) {
        if (channel == null) {
            return;
        }
        LogAppendTicket ticket = new LogAppendTicket(payload);
        synchronized (commitQueueLock) {
            if (closed) {
                throw new IllegalStateException("metadata log append failed",
                        new IOException("metadata log is closed"));
            }
            pendingAppends.addLast(ticket);
            while (!ticket.done && flushing) {
                try {
                    commitQueueLock.wait();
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
        }
        List<LogAppendTicket> batch;
        synchronized (commitQueueLock) {
            batch = new ArrayList<>(pendingAppends.size());
            while (!pendingAppends.isEmpty()) {
                batch.add(pendingAppends.pollFirst());
            }
        }
        Throwable failure = null;
        try {
            synchronized (ioLock) {
                int totalBytes = 0;
                for (int i = 0; i < batch.size(); i++) {
                    totalBytes += 4 + batch.get(i).payload.length;
                }
                ByteBuffer buf = ensureWriteBuffer(totalBytes);
                buf.clear();
                for (int i = 0; i < batch.size(); i++) {
                    byte[] p = batch.get(i).payload;
                    buf.putInt(p.length);
                    buf.put(p);
                }
                buf.flip();
                long prevPos = channel.position();
                try {
                    while (buf.hasRemaining()) {
                        channel.write(buf);
                    }
                    // ADR-0350 + ADR-0394：fdatasync 强制落盘，避免 ext4 delayed allocation 静默吞 ENOSPC，
                    // 同时跳过无关元数据（如 mtime）刷盘。
                    channel.force(false);
                } catch (IOException io) {
                    rollbackPartialWrite(prevPos);
                    throw io;
                } finally {
                    if (writeBuffer.capacity() > MAX_RETAINED_WRITE_BUFFER_BYTES) {
                        writeBuffer = ByteBuffer.allocate(INITIAL_WRITE_BUFFER_BYTES);
                    }
                }
            }
        } catch (Throwable t) {
            failure = t;
        } finally {
            synchronized (commitQueueLock) {
                for (int i = 0; i < batch.size(); i++) {
                    LogAppendTicket t = batch.get(i);
                    t.error = failure;
                    t.done = true;
                }
                flushing = false;
                commitQueueLock.notifyAll();
            }
        }
        rethrowIfFailed(failure);
    }

    private ByteBuffer ensureWriteBuffer(int requiredBytes) {
        if (writeBuffer.capacity() < requiredBytes) {
            int nextCap = Math.max(requiredBytes, writeBuffer.capacity() * 2);
            writeBuffer = ByteBuffer.allocate(nextCap);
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
        synchronized (commitQueueLock) {
            closed = true;
            while (flushing || !pendingAppends.isEmpty()) {
                try {
                    commitQueueLock.wait(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            commitQueueLock.notifyAll();
        }
        if (channel != null) {
            synchronized (ioLock) {
                try {
                    if (channel.isOpen()) {
                        channel.force(true);
                    }
                } finally {
                    channel.close();
                }
            }
        }
    }
}
