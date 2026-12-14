package io.tieringkv.transaction.router;

import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcCodec;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.LongConsumer;

/**
 * Participant RPC 客户端（ADR-0083）：编码/解码 + leader 变更重试。
 */
public final class TxnParticipantClient {

    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MILLIS = 10;

    private final String target;
    private final String regionId;
    private final TxnTransport transport;
    private final LongConsumer onRetry;

    public TxnParticipantClient(String target, String regionId,
                                TxnTransport transport) {
        this(target, regionId, transport, null);
    }

    public TxnParticipantClient(String target, String regionId,
                                TxnTransport transport,
                                LongConsumer onRetry) {
        this.target = target;
        this.regionId = regionId;
        this.transport = transport;
        this.onRetry = onRetry;
    }

    public CompletableFuture<TxnMessages.Response> prewrite(
            TxnMessages.Prewrite request) {
        return call(RpcMessageType.TXN_PREWRITE,
                TxnRpcCodec.encodePrewrite(request));
    }

    public CompletableFuture<TxnMessages.Response> commit(
            TxnMessages.Commit request) {
        return call(RpcMessageType.TXN_COMMIT,
                TxnRpcCodec.encodeCommit(request));
    }

    /** 单 Region 1PC 原子提交 RPC（Wave 10B / ADR-0395）。 */
    public CompletableFuture<TxnMessages.Response> commit1pc(
            TxnMessages.Commit1Pc request) {
        return call(RpcMessageType.TXN_COMMIT_1PC,
                TxnRpcCodec.encodeCommit1Pc(request));
    }

    public CompletableFuture<TxnMessages.Response> rollback(
            TxnMessages.Rollback request) {
        return call(RpcMessageType.TXN_ROLLBACK,
                TxnRpcCodec.encodeRollback(request));
    }

    public CompletableFuture<TxnMessages.Response> heartbeat(
            TxnMessages.Heartbeat request) {
        return call(RpcMessageType.TXN_HEARTBEAT,
                TxnRpcCodec.encodeHeartbeat(request));
    }

    public CompletableFuture<TxnMessages.Response> checkStatus(
            TxnMessages.CheckStatus request) {
        return call(RpcMessageType.TXN_CHECK_STATUS,
                TxnRpcCodec.encodeCheckStatus(request));
    }

    public CompletableFuture<TxnMessages.Response> resolveLock(
            TxnMessages.ResolveLock request) {
        return call(RpcMessageType.TXN_RESOLVE_LOCK,
                TxnRpcCodec.encodeResolveLock(request));
    }

    public CompletableFuture<TxnMessages.Response> get(byte[] key) {
        return call(RpcMessageType.TXN_GET, key.clone());
    }

    /** TXN_SCAN：拉取该 Region 当前已提交存活键值列表。 */
    public CompletableFuture<java.util.List<TxnMessages.ScanEntry>> scan() {
        return transport.call(target, regionId, RpcMessageType.TXN_SCAN, new byte[0])
                .thenApply(frame -> {
                    if (frame.type() == RpcMessageType.ERROR) {
                        throw new IllegalStateException(new String(
                                frame.payload(), java.nio.charset.StandardCharsets.UTF_8));
                    }
                    return TxnRpcCodec.decodeScanResponse(frame.payload());
                });
    }

    /** TXN_CHECKPOINT：触发该 Region 原子落盘快照（兼容旧无参调用）。 */
    public CompletableFuture<TxnMessages.Response> checkpoint() {
        return call(RpcMessageType.TXN_CHECKPOINT, new byte[0]);
    }

    /** TXN_CHECKPOINT（Wave 7A / ADR-0386）：带全局 safeTs 与可选 S3 归档的分布式一致快照。 */
    public CompletableFuture<TxnMessages.Response> checkpoint(TxnMessages.CheckpointRequest request) {
        return call(RpcMessageType.TXN_CHECKPOINT, TxnRpcCodec.encodeCheckpointRequest(request));
    }

    /** TXN_PITR_FLUSH（Wave 7B / ADR-0387）：强制封口并同步归档本 Region 增量 Commit Log。 */
    public CompletableFuture<TxnMessages.Response> pitrFlush() {
        return call(RpcMessageType.TXN_PITR_FLUSH, new byte[0]);
    }

    private CompletableFuture<TxnMessages.Response> call(
            RpcMessageType type, byte[] payload) {
        return callWithRetry(type, payload, 0);
    }

    private CompletableFuture<TxnMessages.Response> callWithRetry(
            RpcMessageType type, byte[] payload, int attempt) {
        return transport.call(target, regionId, type, payload)
                .thenApply(frame -> TxnRpcCodec.decodeResponse(frame.payload()))
                .handle((response, error) -> {
                    if (error == null) {
                        return CompletableFuture.completedFuture(response);
                    }
                    Throwable root = error instanceof CompletionException
                            && error.getCause() != null
                            ? error.getCause() : error;
                    if (attempt < MAX_RETRIES
                            && root instanceof IllegalStateException) {
                        if (onRetry != null) {
                            onRetry.accept(1);
                        }
                        try {
                            Thread.sleep(RETRY_DELAY_MILLIS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return callWithRetry(type, payload, attempt + 1);
                    }
                    return CompletableFuture.<TxnMessages.Response>failedFuture(
                            error);
                }).thenCompose(future -> future);
    }
}
