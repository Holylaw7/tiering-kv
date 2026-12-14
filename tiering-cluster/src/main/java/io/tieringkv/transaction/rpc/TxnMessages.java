package io.tieringkv.transaction.rpc;

import java.util.List;

/** 分布式事务 RPC 消息（ADR-0083）：请求/响应/状态。 */
public final class TxnMessages {

    private TxnMessages() {
    }

    public enum ParticipantState {
        LOCKED,
        PREPARED,
        COMMITTED,
        ROLLED_BACK
    }

    public enum Status {
        OK,
        ALREADY,
        CONFLICT,
        ERROR,
        STALE_TS_RETRY
    }

    public record Mutation(byte[] key, byte[] value, boolean deleted) {
    }

    /** 分布式 SCAN/DBSIZE 返回条目（二进制键值安全）。 */
    public record ScanEntry(byte[] key, byte[] value) {
    }

    public record Prewrite(String txnId, long startTS, byte[] primary,
                           List<Mutation> mutations) {
    }

    public record Commit(String txnId, long startTS, long commitTS,
                         byte[] primary, List<Mutation> mutations,
                         List<String> involvedRegions) {
        public Commit {
            involvedRegions = involvedRegions == null ? List.of() : List.copyOf(involvedRegions);
        }

        public Commit(String txnId, long startTS, long commitTS,
                      byte[] primary, List<Mutation> mutations) {
            this(txnId, startTS, commitTS, primary, mutations, List.of());
        }
    }

    /** 单 Region 1PC 原子提交请求（Wave 10B / ADR-0395）：预留 regionEpoch 供后续 Multi-Raft 校验。 */
    public record Commit1Pc(String txnId, long ts, long regionEpoch,
                            List<Mutation> mutations) {
        public Commit1Pc {
            mutations = mutations == null ? List.of() : List.copyOf(mutations);
        }
    }

    /** TSO 在途批合响应（Wave 10B / ADR-0395）：严格连续区间 [baseTs, baseTs + count - 1]。 */
    public record TsoBatch(long baseTs, int count) {
    }

    /** 分布式一致快照请求（Wave 7A / ADR-0386）：携带全局 safeTs 与锁排空超时。 */
    public record CheckpointRequest(String snapshotId,
                                    long safeTs,
                                    long lockWaitTimeoutMillis,
                                    boolean archiveToS3) {
        public static CheckpointRequest legacyUnbounded() {
            return new CheckpointRequest("", Long.MAX_VALUE, 0L, false);
        }
    }

    /** 单 Region 快照落盘与归档回执（嵌入 TXN_CHECKPOINT_RESPONSE message 字段）。 */
    public record CheckpointReceipt(String regionId,
                                    String snapshotId,
                                    long safeTs,
                                    int entryCount,
                                    long sizeBytes,
                                    String sha256,
                                    String archiveKey,
                                    long commitLogWatermarkSeq) {
    }

    public record Rollback(String txnId, long startTS, byte[] primary) {
    }

    public record Heartbeat(String txnId, long startTS, long ttlMillis) {
    }

    public record CheckStatus(String txnId, long startTS) {
    }

    public record ResolveLock(String txnId, long startTS, long commitTS,
                              byte[] primary, List<Mutation> mutations,
                              boolean rollback) {
    }

    public record Response(Status status, String message) {

        public boolean succeeded() {
            return status == Status.OK || status == Status.ALREADY;
        }

        public static Response ok() {
            return new Response(Status.OK, "");
        }

        public static Response already() {
            return new Response(Status.ALREADY, "already");
        }

        public static Response conflict(String message) {
            return new Response(Status.CONFLICT, message);
        }

        public static Response error(String message) {
            return new Response(Status.ERROR, message);
        }

        public static Response staleTsRetry(String message) {
            return new Response(Status.STALE_TS_RETRY, message);
        }
    }
}
