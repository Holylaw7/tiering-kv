package io.tieringkv.transaction.router;

import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcCodec;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongConsumer;

/**
 * Participant RPC 客户端（ADR-0083 + Wave 11A / ADR-0399）：
 * <ul>
 *   <li>单 {@link CompletableFuture} 完成模型（消除每请求 4 层中间 Future 分配）；</li>
 *   <li>非阻塞延迟重试（{@link CompletableFuture#delayedExecutor}），严禁在 Netty EventLoop 上 {@code Thread.sleep}；</li>
 *   <li>二进制安全 {@link #getRaw(byte[])} 直通原始字节并精准拦截 {@link RpcMessageType#ERROR} 帧。</li>
 * </ul>
 */
public final class TxnParticipantClient {

    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MILLIS = 10;
    private static final Executor RETRY_DELAY_EXECUTOR =
            CompletableFuture.delayedExecutor(RETRY_DELAY_MILLIS, TimeUnit.MILLISECONDS);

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

    /** TXN_GET（Wave 11A / ADR-0399）：二进制无损读取原始字节值（空串返回 {@code byte[0]}，不存在返回 {@code null}）。 */
    public CompletableFuture<byte[]> getRaw(byte[] key) {
        return callDecoded(RpcMessageType.TXN_GET, key, TxnRpcCodec::decodeRawGetFrame);
    }

    /** TXN_GET 回调式零 Future 入口（Wave 11A Round 2）：直通 {@link TxnTransport#callAsync}。 */
    public void getRawAsync(byte[] key, BiConsumer<byte[], Throwable> callback) {
        executeAttemptAsync(RpcMessageType.TXN_GET, key, 0, callback);
    }

    /** 兼容旧 UTF-8 响应签名。 */
    public CompletableFuture<TxnMessages.Response> get(byte[] key) {
        return call(RpcMessageType.TXN_GET, key.clone());
    }

    /** TXN_SCAN：拉取该 Region 当前已提交存活键值列表。 */
    public CompletableFuture<java.util.List<TxnMessages.ScanEntry>> scan() {
        return transport.call(target, regionId, RpcMessageType.TXN_SCAN, RpcFrame.EMPTY_BYTES)
                .thenApply(frame -> {
                    if (frame.type() == RpcMessageType.ERROR) {
                        throw new IllegalStateException(
                                frame.payloadUtf8(0, frame.payloadLength()));
                    }
                    return TxnRpcCodec.decodeScanResponse(frame.payload());
                });
    }

    /** TXN_CHECKPOINT：触发该 Region 原子落盘快照（兼容旧无参调用）。 */
    public CompletableFuture<TxnMessages.Response> checkpoint() {
        return call(RpcMessageType.TXN_CHECKPOINT, RpcFrame.EMPTY_BYTES);
    }

    /** TXN_CHECKPOINT（Wave 7A / ADR-0386）：带全局 safeTs 与可选 S3 归档的分布式一致快照。 */
    public CompletableFuture<TxnMessages.Response> checkpoint(TxnMessages.CheckpointRequest request) {
        return call(RpcMessageType.TXN_CHECKPOINT, TxnRpcCodec.encodeCheckpointRequest(request));
    }

    /** TXN_PITR_FLUSH（Wave 7B / ADR-0387）：强制封口并同步归档本 Region 增量 Commit Log。 */
    public CompletableFuture<TxnMessages.Response> pitrFlush() {
        return call(RpcMessageType.TXN_PITR_FLUSH, RpcFrame.EMPTY_BYTES);
    }

    private CompletableFuture<TxnMessages.Response> call(
            RpcMessageType type, byte[] payload) {
        return callDecoded(type, payload, TxnRpcCodec::decodeResponseFrame);
    }

    private <T> CompletableFuture<T> callDecoded(
            RpcMessageType type, byte[] payload, Function<RpcFrame, T> decoder) {
        CompletableFuture<T> result = new CompletableFuture<>();
        executeAttempt(type, payload, decoder, 0, result);
        return result;
    }

    private <T> void executeAttempt(
            RpcMessageType type,
            byte[] payload,
            Function<RpcFrame, T> decoder,
            int attempt,
            CompletableFuture<T> result) {
        CompletableFuture<RpcFrame> callFuture;
        try {
            callFuture = transport.call(target, regionId, type, payload);
        } catch (Throwable syncError) {
            handleAttemptFailure(type, payload, decoder, attempt, syncError, result);
            return;
        }
        callFuture.whenComplete((frame, error) -> {
            if (error != null) {
                handleAttemptFailure(type, payload, decoder, attempt, error, result);
                return;
            }
            try {
                result.complete(decoder.apply(frame));
            } catch (Throwable decodeError) {
                result.completeExceptionally(decodeError);
            }
        });
    }

    private void executeAttemptAsync(
            RpcMessageType type,
            byte[] payload,
            int attempt,
            BiConsumer<byte[], Throwable> callback) {
        try {
            transport.callAsync(target, regionId, type, payload, (frame, error) -> {
                if (error != null) {
                    handleAttemptFailureAsync(type, payload, attempt, error, callback);
                    return;
                }
                byte[] value;
                try {
                    value = TxnRpcCodec.decodeRawGetFrame(frame);
                } catch (Throwable decodeError) {
                    callback.accept(null, decodeError);
                    return;
                }
                callback.accept(value, null);
            });
        } catch (Throwable syncError) {
            handleAttemptFailureAsync(type, payload, attempt, syncError, callback);
        }
    }

    private void handleAttemptFailureAsync(
            RpcMessageType type,
            byte[] payload,
            int attempt,
            Throwable error,
            BiConsumer<byte[], Throwable> callback) {
        Throwable root = error instanceof CompletionException
                && error.getCause() != null
                ? error.getCause() : error;
        if (attempt < MAX_RETRIES && root instanceof IllegalStateException) {
            if (onRetry != null) {
                onRetry.accept(1);
            }
            RETRY_DELAY_EXECUTOR.execute(() ->
                    executeAttemptAsync(type, payload, attempt + 1, callback));
            return;
        }
        callback.accept(null, error);
    }

    private <T> void handleAttemptFailure(
            RpcMessageType type,
            byte[] payload,
            Function<RpcFrame, T> decoder,
            int attempt,
            Throwable error,
            CompletableFuture<T> result) {
        Throwable root = error instanceof CompletionException
                && error.getCause() != null
                ? error.getCause() : error;
        if (attempt < MAX_RETRIES && root instanceof IllegalStateException) {
            if (onRetry != null) {
                onRetry.accept(1);
            }
            RETRY_DELAY_EXECUTOR.execute(() ->
                    executeAttempt(type, payload, decoder, attempt + 1, result));
            return;
        }
        result.completeExceptionally(error);
    }
}
