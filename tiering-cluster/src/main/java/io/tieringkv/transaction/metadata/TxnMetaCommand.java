package io.tieringkv.transaction.metadata;

import io.tieringkv.transaction.rpc.TxnMessages;

import java.util.List;
import java.util.Map;

/** 元数据 Raft 命令（ADR-0084）：REGISTER / PREPARE / COMMIT / ROLLBACK。 */
public record TxnMetaCommand(
        Type type,
        String txnId,
        byte[] primary,
        long startTS,
        long commitTS,
        long decisionIndex,
        String lifecycleState,
        long expireAtMillis,
        Map<String, List<TxnMessages.Mutation>> regionMutations) {

    public enum Type {
        REGISTER,
        PREPARE,
        COMMIT,
        ROLLBACK,
        LIFECYCLE
    }

    public static TxnMetaCommand register(
            String txnId, byte[] primary, long startTS,
            Map<String, List<TxnMessages.Mutation>> regionMutations) {
        return new TxnMetaCommand(Type.REGISTER, txnId, primary, startTS, 0,
                -1, null, -1, regionMutations);
    }

    public static TxnMetaCommand prepare(String txnId, long commitTS) {
        return new TxnMetaCommand(Type.PREPARE, txnId, null, 0, commitTS, -1,
                null, -1, Map.of());
    }

    /**
     * Presumed Abort 原子提交决策（Wave 10E / ADR-0398）：
     * 复用 {@link Type#PREPARE} 一次携带完整 {@code primary / startTS / commitTS / regionMutations}，
     * 省去前置 {@code REGISTER} 落盘且 100% 保持 {@code txn-meta.log} 与 {@code TKMD v1} 字节兼容。
     */
    public static TxnMetaCommand decideCommit(
            String txnId, byte[] primary, long startTS, long commitTS,
            Map<String, List<TxnMessages.Mutation>> regionMutations) {
        return new TxnMetaCommand(Type.PREPARE, txnId, primary, startTS, commitTS,
                -1, null, -1, regionMutations);
    }

    /**
     * Presumed Abort 过期孤儿锁原子中止墓碑（Wave 10E / ADR-0398 红线 1）：
     * 复用 {@link Type#REGISTER} 携带终态 {@code ROLLED_BACK}，在 {@code txn-meta.log} 持久化后
     * 拦截任何迟到 {@code DECIDE_COMMIT(txnId)}，不依赖时钟同步。
     */
    public static TxnMetaCommand abortTombstone(String txnId) {
        return new TxnMetaCommand(Type.REGISTER, txnId, new byte[0], 0, 0, -1,
                TxnMetaEntry.State.ROLLED_BACK.name(), -1, Map.of());
    }

    public static TxnMetaCommand commit(String txnId, long commitTS) {
        return new TxnMetaCommand(Type.COMMIT, txnId, null, 0, commitTS, -1,
                null, -1, Map.of());
    }

    public static TxnMetaCommand rollback(String txnId) {
        return new TxnMetaCommand(Type.ROLLBACK, txnId, null, 0, 0, -1,
                null, -1, Map.of());
    }

    public static TxnMetaCommand lifecycle(String txnId, long startTS,
                                           String lifecycleState,
                                           long expireAtMillis) {
        return new TxnMetaCommand(Type.LIFECYCLE, txnId, null, startTS, 0,
                -1, lifecycleState, expireAtMillis, Map.of());
    }

    /** 携带 Raft 决策索引（ADR-0087）。 */
    public TxnMetaCommand withDecisionIndex(long index) {
        return new TxnMetaCommand(type, txnId, primary, startTS, commitTS,
                index, lifecycleState, expireAtMillis, regionMutations);
    }
}
