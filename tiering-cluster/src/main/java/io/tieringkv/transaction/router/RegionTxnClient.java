package io.tieringkv.transaction.router;

import io.tieringkv.mvcc.ByteKey;
import io.tieringkv.mvcc.Transaction;
import io.tieringkv.transaction.rpc.TxnMessages;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** 单 Region 事务客户端（ADR-0083）：本 Region 内 mutations 打包。 */
public final class RegionTxnClient {

    private final String regionId;
    private final TxnParticipantClient client;
    private final Predicate<ByteKey> ownsKey;

    public RegionTxnClient(String regionId, TxnParticipantClient client,
                           Predicate<ByteKey> ownsKey) {
        this.regionId = regionId;
        this.client = client;
        this.ownsKey = ownsKey;
    }

    public String regionId() {
        return regionId;
    }

    public boolean owns(ByteKey key) {
        return ownsKey.test(key);
    }

    public CompletableFuture<TxnMessages.Response> prewrite(
            Transaction txn, List<TxnMessages.Mutation> mutations) {
        return client.prewrite(new TxnMessages.Prewrite(txn.txnId(),
                txn.startTS(), txn.primaryKeyOr(firstKey(mutations)),
                mutations));
    }

    public CompletableFuture<TxnMessages.Response> commit(
            Transaction txn, long commitTS,
            List<TxnMessages.Mutation> mutations) {
        return commit(txn, commitTS, mutations, List.of());
    }

    public CompletableFuture<TxnMessages.Response> commit(
            Transaction txn, long commitTS,
            List<TxnMessages.Mutation> mutations,
            List<String> involvedRegions) {
        return client.commit(new TxnMessages.Commit(txn.txnId(),
                txn.startTS(), commitTS, txn.primaryKeyOr(firstKey(mutations)),
                mutations, involvedRegions));
    }

    /** 单 Region 1PC 原子提交（Wave 10B / ADR-0395）。 */
    public CompletableFuture<TxnMessages.Response> commit1pc(
            String txnId, long ts, long regionEpoch,
            List<TxnMessages.Mutation> mutations) {
        return client.commit1pc(new TxnMessages.Commit1Pc(
                txnId, ts, regionEpoch, mutations));
    }

    public CompletableFuture<TxnMessages.Response> rollback(Transaction txn) {
        return client.rollback(new TxnMessages.Rollback(txn.txnId(),
                txn.startTS(), txn.primaryKeyOr(new byte[]{0})));
    }

    /** 恢复路径提交（ADR-0084）：元数据驱动，不依赖 Transaction 对象。 */
    public CompletableFuture<TxnMessages.Response> commit(
            String txnId, long startTS, long commitTS, byte[] primary,
            List<TxnMessages.Mutation> mutations) {
        return commit(txnId, startTS, commitTS, primary, mutations, List.of());
    }

    public CompletableFuture<TxnMessages.Response> commit(
            String txnId, long startTS, long commitTS, byte[] primary,
            List<TxnMessages.Mutation> mutations, List<String> involvedRegions) {
        return client.commit(new TxnMessages.Commit(txnId, startTS,
                commitTS, primary, mutations, involvedRegions));
    }

    /** 恢复路径回滚（ADR-0084）。 */
    public CompletableFuture<TxnMessages.Response> rollback(
            String txnId, long startTS, byte[] primary) {
        return client.rollback(new TxnMessages.Rollback(
                txnId, startTS, primary));
    }

    /** CHECK_TXN_STATUS（ADR-0092）。 */
    public CompletableFuture<TxnMessages.Response> checkStatus(
            String txnId, long startTS) {
        return client.checkStatus(new TxnMessages.CheckStatus(
                txnId, startTS));
    }

    /** RESOLVE_LOCK（ADR-0092）：跨 Region 解析锁。 */
    public CompletableFuture<TxnMessages.Response> resolveLock(
            String txnId, long startTS, long commitTS, byte[] primary,
            List<TxnMessages.Mutation> mutations, boolean rollback) {
        return client.resolveLock(new TxnMessages.ResolveLock(
                txnId, startTS, commitTS, primary, mutations, rollback));
    }

    /** TXN_GET（Wave 11A / ADR-0399）：二进制无损读最新已提交值（空串返回 {@code byte[0]}，不存在返回 {@code null}）。 */
    public CompletableFuture<byte[]> getRaw(byte[] key) {
        return client.getRaw(key);
    }

    /** TXN_GET 回调式零 Future 入口（Wave 11A Round 2）。 */
    public void getRawAsync(byte[] key, BiConsumer<byte[], Throwable> callback) {
        client.getRawAsync(key, callback);
    }

    /** TXN_GET（兼容旧 UTF-8 响应签名）：读最新已提交值（ADR-0093 运行时）。 */
    public CompletableFuture<TxnMessages.Response> get(byte[] key) {
        return client.get(key);
    }

    /** TXN_SCAN：读取该 Region 全部已提交存活键值。 */
    public CompletableFuture<List<TxnMessages.ScanEntry>> scan() {
        return client.scan();
    }

    /** TXN_CHECKPOINT：触发该 Region 持久化快照落盘。 */
    public CompletableFuture<TxnMessages.Response> checkpoint() {
        return client.checkpoint();
    }

    /** TXN_CHECKPOINT（Wave 7A / ADR-0386）：带全局 safeTs 屏障与可选 S3 归档。 */
    public CompletableFuture<TxnMessages.Response> checkpoint(TxnMessages.CheckpointRequest request) {
        return client.checkpoint(request);
    }

    /** TXN_PITR_FLUSH（Wave 7B / ADR-0387）：强制封口并归档增量提交日志。 */
    public CompletableFuture<TxnMessages.Response> pitrFlush() {
        return client.pitrFlush();
    }

    public CompletableFuture<TxnMessages.Response> heartbeat(
            String txnId, long startTS, long ttlMillis) {
        return client.heartbeat(new TxnMessages.Heartbeat(
                txnId, startTS, ttlMillis));
    }

    /** 本 Region 归属的 mutations（写 + 删）。 */
    public List<TxnMessages.Mutation> mutations(Transaction txn) {
        List<TxnMessages.Mutation> mutations = new ArrayList<>();
        for (ByteKey key : txn.writeKeys()) {
            if (ownsKey.test(key)) {
                mutations.add(new TxnMessages.Mutation(key.key(),
                        txn.writeValue(key), false));
            }
        }
        for (ByteKey key : txn.deleteKeys()) {
            if (ownsKey.test(key)) {
                mutations.add(new TxnMessages.Mutation(
                        key.key(), null, true));
            }
        }
        return mutations;
    }

    private static byte[] firstKey(List<TxnMessages.Mutation> mutations) {
        return mutations.isEmpty() ? new byte[]{0}
                : mutations.get(0).key();
    }
}
