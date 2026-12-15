package io.tieringkv.cluster.rpc;

import io.tieringkv.cluster.raft.AppendEntriesRequest;
import io.tieringkv.cluster.raft.AppendEntriesResponse;
import io.tieringkv.cluster.raft.InstallSnapshotRequest;
import io.tieringkv.cluster.raft.InstallSnapshotResponse;
import io.tieringkv.cluster.raft.RaftNode;
import io.tieringkv.cluster.raft.TimeoutNowRequest;
import io.tieringkv.cluster.raft.TimeoutNowResponse;
import io.tieringkv.cluster.raft.VoteRequest;
import io.tieringkv.cluster.raft.VoteResponse;
import io.tieringkv.cluster.rpc.security.RpcSecurityConfig;
import io.tieringkv.security.rpc.RpcPermissionGuard;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

/**
 * 多 Raft 共享 RPC 端点（ADR-0058 + Wave 11A / ADR-0399 零克隆信封与混合同步快路径）：
 * 单端口服务多个 Raft 组与事务参与者；请求 payload 前缀 {@code [groupId]}，组间状态隔离。
 */
public final class MultiRaftEndpoint implements AutoCloseable {

    public static final long RPC_TIMEOUT_MILLIS = 3_000;
    public static final long CHECKPOINT_RPC_TIMEOUT_MILLIS = 30_000;
    public static final int RPC_RETRIES = 2;

    private final String selfId;
    private final Map<String, InetSocketAddress> addresses;
    private final RpcServer server;
    private final RpcClient client;
    private final ExecutorService blockingRpcExecutor;
    private final Map<String, RaftNode> localGroups = new ConcurrentHashMap<>();
    private final Map<String, TxnRpcHandler> txnHandlers = new ConcurrentHashMap<>();
    private final Map<String, ProposeHandler> proposeHandlers =
            new ConcurrentHashMap<>();
    private final Map<String, byte[]> groupIdBytesCache = new ConcurrentHashMap<>();
    private final Map<String, byte[]> groupIdPrefixCache = new ConcurrentHashMap<>();
    private volatile GroupIdEntry[] fastGroupIds = new GroupIdEntry[0];
    private volatile RpcPermissionGuard rpcGuard;
    private volatile boolean strictUnauthenticated;

    public MultiRaftEndpoint(String selfId, int port,
                             Map<String, InetSocketAddress> addresses) {
        this(selfId, port, addresses, RpcSecurityConfig.disabled());
    }

    public MultiRaftEndpoint(String selfId, int port,
                             Map<String, InetSocketAddress> addresses,
                             RpcSecurityConfig security) {
        this.selfId = selfId;
        this.addresses = Map.copyOf(addresses);
        this.server = new RpcServer(port, security);
        this.client = new RpcClient(security);
        this.blockingRpcExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "raft-rpc-blocking-" + selfId);
            t.setDaemon(true);
            return t;
        });
        this.server.handler(this::handle);
        this.server.asyncHandler(this::handleAsync);
        this.server.fastDispatch(this::dispatchFast);
    }

    public void start() throws InterruptedException {
        server.start();
    }

    public int boundPort() {
        return server.boundPort();
    }

    public String clientTransportName() {
        return client.transportName();
    }

    public String serverTransportName() {
        return server.transportName();
    }

    public Map<String, InetSocketAddress> addresses() {
        return addresses;
    }

    public void register(String groupId, RaftNode node) {
        localGroups.put(groupId, node);
        registerFastGroupId(groupId);
    }

    public void unregister(String groupId) {
        localGroups.remove(groupId);
    }

    /** 注册事务处理器（ADR-0083）：与 Raft 组共用单端口。 */
    public void registerTxnHandler(String groupId, TxnRpcHandler handler) {
        txnHandlers.put(groupId, handler);
        registerFastGroupId(groupId);
    }

    public void unregisterTxnHandler(String groupId) {
        txnHandlers.remove(groupId);
    }

    /** 组提案处理器（ADR-0099）：提案经 leader 本地 propose → 复制 → 提交。 */
    public interface ProposeHandler {
        CompletableFuture<Long> propose(byte[] command);
    }

    public void registerProposeHandler(String groupId,
                                       ProposeHandler handler) {
        proposeHandlers.put(groupId, handler);
        registerFastGroupId(groupId);
    }

    public void unregisterProposeHandler(String groupId) {
        proposeHandlers.remove(groupId);
    }

    /** RPC 帧级令牌校验（ADR-0119）：设置后带令牌帧按权限域授权。 */
    public void setRpcGuard(RpcPermissionGuard guard) {
        this.rpcGuard = guard;
    }

    public void setStrictUnauthenticated(boolean strict) {
        this.strictUnauthenticated = strict;
    }

    public int groupCount() {
        return localGroups.size();
    }

    CompletableFuture<RpcFrame> call(String target, String groupId,
                                     RpcMessageType type, byte[] payload) {
        return callFrame(target, groupId, type, payload);
    }

    /** 事务 RPC 调用（ADR-0083）：供事务客户端跨节点调用 participant。 */
    public CompletableFuture<RpcFrame> callTxn(
            String target, String groupId, RpcMessageType type, byte[] payload) {
        return callFrame(target, groupId, type, payload);
    }

    /** 回调式零 Future 事务 RPC 调用（Wave 11A Round 2）：零信封拼装拷贝 + 零 Future 分配。 */
    public void callTxnAsync(
            String target, String groupId, RpcMessageType type, byte[] payload,
            BiConsumer<RpcFrame, Throwable> callback) {
        InetSocketAddress address = addresses.get(target);
        if (address == null) {
            callback.accept(null, new IllegalArgumentException("unknown peer " + target));
            return;
        }
        RpcFrame frame = RpcFrame.wrapOwnedWithPrefix(RequestId.next().value(), type,
                cachedGroupIdPrefix(groupId), payload);
        boolean blockingIoRpc = type == RpcMessageType.TXN_CHECKPOINT
                || type == RpcMessageType.TXN_PITR_FLUSH;
        long timeoutMillis = blockingIoRpc
                ? CHECKPOINT_RPC_TIMEOUT_MILLIS : RPC_TIMEOUT_MILLIS;
        int retries = (blockingIoRpc || !type.idempotent()) ? 0 : RPC_RETRIES;
        client.callAsync(address, frame, timeoutMillis, retries, callback);
    }

    /** 带令牌调用（ADR-0119）：信封 v1。 */
    public CompletableFuture<RpcFrame> callAuthenticated(
            String target, String groupId, RpcMessageType type,
            byte[] payload, String token) {
        InetSocketAddress address = addresses.get(target);
        if (address == null) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("unknown peer " + target));
        }
        RpcFrame frame = RpcFrame.wrapOwned(RequestId.next().value(), type,
                encodeEnvelopeV1(groupId, payload, token));
        return client.call(address, frame, RPC_TIMEOUT_MILLIS,
                RPC_RETRIES);
    }

    /** 元数据提案 RPC（ADR-0099）：leader 返回决策索引，非 leader 重定向。 */
    public CompletableFuture<Long> callPropose(
            String target, String groupId, byte[] command) {
        return callFrame(target, groupId, RpcMessageType.META_PROPOSE,
                command).thenApply(frame -> {
            if (frame.type() == RpcMessageType.META_PROPOSE_RESPONSE) {
                return MetaRaftRpc.decodeProposeResponse(frame.rawPayload());
            }
            throw new MetaRaftRpc.NotLeaderException(
                    frame.payloadUtf8(0, frame.payloadLength()));
        });
    }

    /** 元数据节点状态 RPC（ADR-0099）：leaderId / state / term。 */
    public CompletableFuture<MetaRaftRpc.MetaRaftStatus> callMetaStatus(
            String target, String groupId) {
        return callFrame(target, groupId, RpcMessageType.META_STATUS,
                RpcFrame.EMPTY_BYTES).thenApply(frame ->
                MetaRaftRpc.decodeStatus(frame.rawPayload()));
    }

    private CompletableFuture<RpcFrame> callFrame(
            String target, String groupId, RpcMessageType type, byte[] payload) {
        InetSocketAddress address = addresses.get(target);
        if (address == null) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("unknown peer " + target));
        }
        RpcFrame frame = RpcFrame.wrapOwnedWithPrefix(RequestId.next().value(), type,
                cachedGroupIdPrefix(groupId), payload);
        boolean blockingIoRpc = type == RpcMessageType.TXN_CHECKPOINT
                || type == RpcMessageType.TXN_PITR_FLUSH;
        long timeoutMillis = blockingIoRpc
                ? CHECKPOINT_RPC_TIMEOUT_MILLIS : RPC_TIMEOUT_MILLIS;
        int retries = (blockingIoRpc || !type.idempotent()) ? 0 : RPC_RETRIES;
        return client.call(address, frame, timeoutMillis, retries);
    }

    private RpcFrame handle(RpcFrame frame) {
        Envelope envelope = decodeEnvelope(frame.rawPayload());
        authorize(frame.type(), envelope);
        TxnRpcHandler txnHandler = txnHandlers.get(envelope.groupId());
        // REPLICATION 复用业务 handler 信封路由（ADR-0321）
        if (txnHandler != null && (frame.type().txn()
                || frame.type() == RpcMessageType.REPLICATION)) {
            return txnHandler.handle(frame, envelope.groupId(),
                    envelope.payload());
        }
        RaftNode node = localGroups.get(envelope.groupId());
        if (node == null) {
            throw new IllegalStateException("no raft group "
                    + envelope.groupId() + " on " + selfId);
        }
        byte[] plain = envelope.payload();
        switch (frame.type()) {
            case APPEND_ENTRIES -> {
                AppendEntriesRequest request =
                        RaftMessageCodec.decodeAppendEntriesRequest(plain);
                AppendEntriesResponse response = node.receive(request);
                return RpcFrame.wrapOwned(frame.requestId(), RpcMessageType.APPEND_ENTRIES_RESPONSE,
                        RaftMessageCodec.encode(response));
            }
            case REQUEST_VOTE -> {
                VoteRequest request = RaftMessageCodec.decodeVoteRequest(plain);
                VoteResponse response = node.receive(request);
                return RpcFrame.wrapOwned(frame.requestId(), RpcMessageType.REQUEST_VOTE_RESPONSE,
                        RaftMessageCodec.encode(response));
            }
            case INSTALL_SNAPSHOT -> {
                InstallSnapshotRequest request =
                        RaftMessageCodec.decodeInstallSnapshotRequest(plain);
                InstallSnapshotResponse response = node.receive(request);
                return RpcFrame.wrapOwned(frame.requestId(), RpcMessageType.INSTALL_SNAPSHOT_RESPONSE,
                        RaftMessageCodec.encode(response));
            }
            case TIMEOUT_NOW -> {
                TimeoutNowRequest request =
                        RaftMessageCodec.decodeTimeoutNowRequest(plain);
                TimeoutNowResponse response = node.receiveTimeoutNow(request);
                return RpcFrame.wrapOwned(frame.requestId(), RpcMessageType.TIMEOUT_NOW_RESPONSE,
                        RaftMessageCodec.encode(response));
            }
            case META_STATUS -> {
                MetaRaftRpc.MetaRaftStatus status =
                        new MetaRaftRpc.MetaRaftStatus(node.leaderId(),
                                node.state().name(), node.currentTerm());
                return RpcFrame.wrapOwned(frame.requestId(),
                        RpcMessageType.META_STATUS_RESPONSE,
                        MetaRaftRpc.encodeStatus(status));
            }
            default -> throw new IllegalArgumentException(
                    "unexpected frame type " + frame.type());
        }
    }

    private static boolean isBlockingIoRpc(RpcMessageType type) {
        return type == RpcMessageType.TXN_CHECKPOINT
                || type == RpcMessageType.TXN_PITR_FLUSH
                || type == RpcMessageType.TXN_METADATA
                || type == RpcMessageType.TXN_METADATA_COMMIT_BATCH
                || type == RpcMessageType.TXN_METADATA_QUERY
                || type == RpcMessageType.TXN_METADATA_DECIDE_COMMIT
                || type == RpcMessageType.TXN_COMMIT
                || type == RpcMessageType.TXN_COMMIT_1PC;
    }

    /**
     * 混合同步/异步分发入口（Wave 11A / ADR-0399）：
     * <ul>
     *   <li>非阻塞 RPC（如 {@code TXN_GET} / {@code TXN_PREWRITE} / {@code TXN_TSO*} / Raft RPC）直接在 EventLoop
     *       同步返回 {@link RpcFrame}，彻底消除每请求 {@link CompletableFuture} 包装分配；</li>
     *   <li>含磁盘 {@code fdatasync} 的写 RPC 仍派发至 {@code blockingRpcExecutor} 喂饱 Group Commit；</li>
     *   <li>{@code META_PROPOSE} 保持异步提案返回 {@link CompletableFuture}。</li>
     * </ul>
     */
    private Object dispatchFast(RpcFrame frame) {
        RpcMessageType type = frame.type();
        if (isBlockingIoRpc(type)) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return handle(frame);
                } catch (RuntimeException e) {
                    return errorFrame(frame, e);
                }
            }, blockingRpcExecutor);
        }
        if (type != RpcMessageType.META_PROPOSE) {
            try {
                return handle(frame);
            } catch (SecurityException e) {
                return errorFrame(frame, e);
            }
        }
        return handleMetaPropose(frame);
    }

    /** 兼容异步入口（ADR-0099 + ADR-0386/0387 + v7.0.1）。 */
    private CompletableFuture<RpcFrame> handleAsync(RpcFrame frame) {
        Object result = dispatchFast(frame);
        if (result instanceof RpcFrame syncFrame) {
            return CompletableFuture.completedFuture(syncFrame);
        }
        @SuppressWarnings("unchecked")
        CompletableFuture<RpcFrame> future = (CompletableFuture<RpcFrame>) result;
        return future;
    }

    private CompletableFuture<RpcFrame> handleMetaPropose(RpcFrame frame) {
        Envelope envelope = decodeEnvelope(frame.rawPayload());
        authorize(frame.type(), envelope);
        ProposeHandler proposeHandler = proposeHandlers.get(
                envelope.groupId());
        if (proposeHandler == null) {
            return CompletableFuture.completedFuture(errorFrame(frame,
                    new IllegalStateException("no propose handler for group "
                            + envelope.groupId())));
        }
        return proposeHandler.propose(envelope.payload())
                .handle((index, error) -> {
                    if (error != null) {
                        return errorFrame(frame, error);
                    }
                    return RpcFrame.wrapOwned(frame.requestId(),
                            RpcMessageType.META_PROPOSE_RESPONSE,
                            MetaRaftRpc.encodeProposeResponse(index));
                });
    }

    private static RpcFrame errorFrame(RpcFrame request, Throwable error) {
        String message = error == null ? "meta rpc failure"
                : error.getMessage() == null
                ? error.getClass().getSimpleName() : error.getMessage();
        return RpcFrame.wrapOwned(request.requestId(), RpcMessageType.ERROR,
                message.getBytes(StandardCharsets.UTF_8));
    }

    private byte[] cachedGroupIdPrefix(String groupId) {
        byte[] cached = groupIdPrefixCache.get(groupId);
        if (cached != null) {
            return cached;
        }
        byte[] id = cachedGroupIdBytes(groupId);
        int idLen = id.length;
        byte[] prefix = new byte[4 + idLen];
        prefix[0] = (byte) (idLen >>> 24);
        prefix[1] = (byte) (idLen >>> 16);
        prefix[2] = (byte) (idLen >>> 8);
        prefix[3] = (byte) idLen;
        System.arraycopy(id, 0, prefix, 4, idLen);
        if (groupIdPrefixCache.size() < 4096) {
            byte[] prev = groupIdPrefixCache.putIfAbsent(groupId, prefix);
            if (prev != null) {
                return prev;
            }
        }
        return prefix;
    }

    private synchronized void registerFastGroupId(String groupId) {
        if (groupId == null) {
            return;
        }
        GroupIdEntry[] current = fastGroupIds;
        for (GroupIdEntry entry : current) {
            if (entry.groupId.equals(groupId)) {
                return;
            }
        }
        if (current.length >= 64) {
            return;
        }
        GroupIdEntry[] next = Arrays.copyOf(current, current.length + 1);
        next[current.length] = new GroupIdEntry(groupId, groupId.getBytes(StandardCharsets.UTF_8));
        fastGroupIds = next;
    }

    private String resolveGroupId(byte[] bytes, int offset, int length) {
        GroupIdEntry[] entries = fastGroupIds;
        for (int i = 0; i < entries.length; i++) {
            byte[] utf8 = entries[i].utf8;
            if (utf8.length == length && Arrays.equals(bytes, offset, offset + length, utf8, 0, length)) {
                return entries[i].groupId;
            }
        }
        return new String(bytes, offset, length, StandardCharsets.UTF_8);
    }

    private record GroupIdEntry(String groupId, byte[] utf8) {
    }

    private byte[] cachedGroupIdBytes(String groupId) {
        byte[] cached = groupIdBytesCache.get(groupId);
        if (cached != null) {
            return cached;
        }
        byte[] encoded = groupId.getBytes(StandardCharsets.UTF_8);
        if (groupIdBytesCache.size() < 4096) {
            byte[] prev = groupIdBytesCache.putIfAbsent(groupId, encoded);
            if (prev != null) {
                return prev;
            }
        }
        return encoded;
    }

    /** 信封 v1（ADR-0119）：0x54 标记 + 可选令牌 + 载荷。 */
    private byte[] encodeEnvelopeV1(String groupId, byte[] payload,
                                    String token) {
        byte[] id = cachedGroupIdBytes(groupId);
        byte[] tokenBytes = token == null ? RpcFrame.EMPTY_BYTES
                : token.getBytes(StandardCharsets.UTF_8);
        int idLen = id.length;
        int tokenLen = tokenBytes.length;
        int payloadLen = payload.length;
        byte[] out = new byte[1 + 4 + idLen + 2 + tokenLen + payloadLen];
        int pos = 0;
        out[pos++] = (byte) 0x54;
        out[pos++] = (byte) (idLen >>> 24);
        out[pos++] = (byte) (idLen >>> 16);
        out[pos++] = (byte) (idLen >>> 8);
        out[pos++] = (byte) idLen;
        System.arraycopy(id, 0, out, pos, idLen);
        pos += idLen;
        out[pos++] = (byte) (tokenLen >>> 8);
        out[pos++] = (byte) tokenLen;
        if (tokenLen > 0) {
            System.arraycopy(tokenBytes, 0, out, pos, tokenLen);
            pos += tokenLen;
        }
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, out, pos, payloadLen);
        }
        return out;
    }

    private Envelope decodeEnvelope(byte[] bytes) {
        if (bytes.length < 4) {
            throw new IllegalArgumentException("truncated rpc envelope: " + bytes.length);
        }
        if (bytes[0] == (byte) 0x54) {
            if (bytes.length < 7) {
                throw new IllegalArgumentException("truncated v1 rpc envelope: " + bytes.length);
            }
            int idLen = readInt(bytes, 1);
            int idEnd = 5 + idLen;
            if (idLen < 0 || idEnd + 2 > bytes.length) {
                throw new IllegalArgumentException("invalid v1 envelope groupId length: " + idLen);
            }
            String groupId = resolveGroupId(bytes, 5, idLen);
            int tokenLen = ((bytes[idEnd] & 0xFF) << 8) | (bytes[idEnd + 1] & 0xFF);
            int tokenStart = idEnd + 2;
            int payloadStart = tokenStart + tokenLen;
            if (payloadStart > bytes.length) {
                throw new IllegalArgumentException("invalid v1 envelope token length: " + tokenLen);
            }
            String token = tokenLen > 0
                    ? new String(bytes, tokenStart, tokenLen, StandardCharsets.UTF_8)
                    : null;
            byte[] payload = payloadStart == bytes.length
                    ? RpcFrame.EMPTY_BYTES
                    : Arrays.copyOfRange(bytes, payloadStart, bytes.length);
            return new Envelope(groupId, payload, token);
        }
        int idLen = readInt(bytes, 0);
        int payloadStart = 4 + idLen;
        if (idLen < 0 || payloadStart > bytes.length) {
            throw new IllegalArgumentException("invalid envelope groupId length: " + idLen);
        }
        String groupId = resolveGroupId(bytes, 4, idLen);
        byte[] payload = payloadStart == bytes.length
                ? RpcFrame.EMPTY_BYTES
                : Arrays.copyOfRange(bytes, payloadStart, bytes.length);
        return new Envelope(groupId, payload, null);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private void authorize(RpcMessageType type, Envelope envelope) {
        if (envelope.token() != null && rpcGuard != null) {
            rpcGuard.require(envelope.token(), type.name());
            return;
        }
        if (strictUnauthenticated && envelope.token() == null) {
            throw new SecurityException(
                    "unauthenticated frame rejected: " + type);
        }
    }

    private record Envelope(String groupId, byte[] payload, String token) {
    }

    @Override
    public void close() {
        blockingRpcExecutor.shutdownNow();
        client.close();
        server.close();
    }
}
