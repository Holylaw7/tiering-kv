package io.tieringkv.transaction.rpc;

import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.cluster.rpc.TxnRpcHandler;
import io.tieringkv.transaction.participant.TransactionParticipant;

/** 服务端桥接（ADR-0083 + Wave 11A / ADR-0399 二进制安全 TXN_GET 与零克隆封装）：RPC 帧 → TransactionParticipant → 响应帧。 */
public final class TxnParticipantRpcHandler implements TxnRpcHandler {

    private final TransactionParticipant participant;

    public TxnParticipantRpcHandler(TransactionParticipant participant) {
        this.participant = participant;
    }

    @Override
    public RpcFrame handle(RpcFrame request, String groupId, byte[] payload) {
        if (request.type() == RpcMessageType.TXN_GET) {
            return RpcFrame.wrapOwned(request.requestId(),
                    RpcMessageType.TXN_GET_RESPONSE,
                    TxnRpcCodec.encodeRawGetResponse(participant.getRawReadOnly(payload)));
        }
        if (request.type() == RpcMessageType.TXN_SCAN) {
            return RpcFrame.wrapOwned(request.requestId(),
                    RpcMessageType.TXN_SCAN_RESPONSE,
                    TxnRpcCodec.encodeScanResponse(participant.scan()));
        }
        TxnMessages.Response response;
        switch (request.type()) {
            case TXN_PREWRITE -> response = participant.prewrite(
                    TxnRpcCodec.decodePrewrite(payload));
            case TXN_COMMIT -> response = participant.commit(
                    TxnRpcCodec.decodeCommit(payload));
            case TXN_COMMIT_1PC -> response = participant.commit1pc(
                    TxnRpcCodec.decodeCommit1Pc(payload));
            case TXN_ROLLBACK -> response = participant.rollback(
                    TxnRpcCodec.decodeRollback(payload));
            case TXN_HEARTBEAT -> response = participant.heartbeat(
                    TxnRpcCodec.decodeHeartbeat(payload));
            case TXN_CHECK_STATUS -> {
                TxnMessages.CheckStatus check =
                        TxnRpcCodec.decodeCheckStatus(payload);
                response = participant.checkStatus(check.txnId());
            }
            case TXN_RESOLVE_LOCK -> {
                TxnMessages.ResolveLock resolve =
                        TxnRpcCodec.decodeResolveLock(payload);
                response = participant.resolveLock(
                        new TxnMessages.Commit(
                                resolve.txnId(), resolve.startTS(),
                                resolve.commitTS(), resolve.primary(),
                                resolve.mutations()),
                        resolve.rollback());
            }
            case TXN_CHECKPOINT -> response = participant.checkpoint(
                    TxnRpcCodec.decodeCheckpointRequest(payload));
            case TXN_PITR_FLUSH -> response = participant.pitrFlush();
            default -> throw new IllegalArgumentException(
                    "unexpected txn rpc type " + request.type());
        }
        return RpcFrame.wrapOwned(request.requestId(), request.type().responseType(),
                TxnRpcCodec.encodeResponse(response));
    }
}
