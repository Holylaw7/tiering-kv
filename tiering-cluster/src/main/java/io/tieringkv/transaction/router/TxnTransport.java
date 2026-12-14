package io.tieringkv.transaction.router;

import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;

import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/** 事务传输抽象（ADR-0083 + Wave 11A Round 2 零 Future 回调）：RPC（真实 TCP）与本地（测试直调）。 */
public interface TxnTransport {

    CompletableFuture<RpcFrame> call(String target, String regionId,
                                     RpcMessageType type, byte[] payload);

    /** 回调式零 Future 调用入口，默认委托 {@link #call}。 */
    default void callAsync(String target, String regionId,
                           RpcMessageType type, byte[] payload,
                           BiConsumer<RpcFrame, Throwable> callback) {
        call(target, regionId, type, payload).whenComplete(callback);
    }
}
