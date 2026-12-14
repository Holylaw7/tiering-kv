package io.tieringkv.runtime;

import io.tieringkv.cluster.raft.LogEntry;
import io.tieringkv.cluster.raft.log.Durability;
import io.tieringkv.cluster.raft.log.FileRaftLog;
import io.tieringkv.cluster.raft.log.LogSegment;
import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.mvcc.LockRecord;
import io.tieringkv.mvcc.LockTable;
import io.tieringkv.mvcc.LockType;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.PrewriteExecutor;
import io.tieringkv.mvcc.SafePoint;
import io.tieringkv.mvcc.TimestampOracle;
import io.tieringkv.mvcc.Transaction;
import io.tieringkv.mvcc.TransactionMetricsRegistry;
import io.tieringkv.mvcc.WriteType;
import io.tieringkv.mvcc.gc.BatchGcExecutor;
import io.tieringkv.mvcc.gc.GcConfig;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.transaction.lifecycle.TransactionLifecycleManager;
import io.tieringkv.transaction.lifecycle.TxnLifecycleState;
import io.tieringkv.transaction.metadata.TransactionMetadataService;
import io.tieringkv.transaction.metadata.TransactionMetadataState;
import io.tieringkv.transaction.metadata.TxnMetaCodec;
import io.tieringkv.transaction.metadata.TxnMetaCommand;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.participant.TransactionParticipant;
import io.tieringkv.transaction.router.DistributedTxnRouter;
import io.tieringkv.transaction.router.LocalTxnTransport;
import io.tieringkv.transaction.router.RegionTxnClient;
import io.tieringkv.transaction.router.TxnParticipantClient;
import io.tieringkv.transaction.router.TxnTransport;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcCodec;
import io.tieringkv.transaction.rpc.TxnRpcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 10A（ADR-0394）核心证伪测试：
 * <ul>
 *   <li>10 万笔连续事务下 Participant / Lifecycle / MetadataState 终态有界淘汰（活跃事务永不误淘汰）；</li>
 *   <li>并发 LOCK 存在时 BatchGcExecutor 必须保留最新已提交可见版本；</li>
 *   <li>ParticipantRuntime 安全 MVCC GC 推进与活跃快照避让；</li>
 *   <li>FileRaftLog.sync() / Durability.SYNC append 不静默吞掉 IOException。</li>
 * </ul>
 */
class Wave10AClusterHardeningTest {

    @Test
    void boundedClusterMapsSurvive100kTransactionsWithoutEvictingActive() {
        int totalTxns = 100_000;

        // 1. TransactionParticipant 终态上限 + 活跃 LOCKED 永不误删
        MvccStorageEngine engine = new MvccStorageEngine(MemTable.create());
        LockTable locks = new LockTable();
        int maxStates = 512;
        TransactionParticipant participant = new TransactionParticipant(
                "r1", engine, locks, 60_000, null, null, null, null, null, maxStates);
        byte[] activeKey = bytes("active-key");
        byte[] hotKey = bytes("hot-key");
        assertThat(participant.prewrite(new TxnMessages.Prewrite(
                "active-txn", 1L, activeKey,
                List.of(new TxnMessages.Mutation(activeKey, bytes("v-active"), false))))
                .succeeded()).isTrue();
        for (int i = 0; i < totalTxns; i++) {
            String txnId = "tx-" + i;
            long ts = 10L + i * 2L;
            byte[] key = bytes("k-" + (i & 1023));
            List<TxnMessages.Mutation> m = List.of(
                    new TxnMessages.Mutation(key, bytes("v-" + i), false));
            assertThat(participant.prewrite(
                    new TxnMessages.Prewrite(txnId, ts, key, m)).succeeded()).isTrue();
            assertThat(participant.commit(
                    new TxnMessages.Commit(txnId, ts, ts + 1L, key, m, List.of("r1"))).succeeded()).isTrue();
        }
        assertThat(participant.trackedStateCount()).isLessThanOrEqualTo(maxStates + 1);
        assertThat(participant.state("active-txn")).isEqualTo(TxnMessages.ParticipantState.LOCKED);
        assertThat(participant.state("tx-" + (totalTxns - 1)))
                .isEqualTo(TxnMessages.ParticipantState.COMMITTED);
        assertThat(participant.state("tx-0")).isNull();
        ((MemTable) engine.underlying()).close();

        // 2. TransactionLifecycleManager 活跃/终态分离 + 100k 终态有界
        int maxLifecycleTerminal = 256;
        TransactionLifecycleManager lifecycle =
                new TransactionLifecycleManager(null, maxLifecycleTerminal);
        lifecycle.begin(new Transaction("active-lc", 1L), 60_000, 300_000);
        for (int i = 0; i < totalTxns; i++) {
            String txnId = "lc-" + i;
            lifecycle.begin(new Transaction(txnId, i + 2L), 60_000, 300_000);
            lifecycle.markCommitted(txnId);
        }
        assertThat(lifecycle.activeCount()).isEqualTo(1);
        assertThat(lifecycle.size()).isLessThanOrEqualTo(maxLifecycleTerminal + 1);
        assertThat(lifecycle.get("active-lc").state()).isEqualTo(TxnLifecycleState.ACTIVE);
        assertThat(lifecycle.get("lc-" + (totalTxns - 1)).state())
                .isEqualTo(TxnLifecycleState.COMMITTED);
        assertThat(lifecycle.get("lc-0")).isNull();

        // 3. TransactionMetadataState 100k 终态有界，未终态 REGISTERED/PREPARED 永不误删
        int maxMetaTerminal = 512;
        TransactionMetadataState metaState = new TransactionMetadataState(maxMetaTerminal);
        metaState.apply(TxnMetaCommand.register("active-reg", activeKey, 1L, Map.of()));
        metaState.apply(TxnMetaCommand.register("active-prep", activeKey, 2L, Map.of()));
        metaState.apply(TxnMetaCommand.prepare("active-prep", 3L));
        for (int i = 0; i < totalTxns; i++) {
            String txnId = "m-" + i;
            long ts = 10L + i * 2L;
            metaState.apply(TxnMetaCommand.register(txnId, hotKey, ts, Map.of()));
            metaState.apply(TxnMetaCommand.prepare(txnId, ts + 1L));
            metaState.apply(TxnMetaCommand.commit(txnId, ts + 1L));
            metaState.apply(TxnMetaCommand.lifecycle(txnId, ts, TxnLifecycleState.COMMITTED.name(), ts + 1000L));
        }
        assertThat(metaState.size()).isLessThanOrEqualTo(maxMetaTerminal + 2);
        assertThat(metaState.lifecycleSnapshot().size()).isLessThanOrEqualTo(maxMetaTerminal);
        assertThat(metaState.get("active-reg").state()).isEqualTo(TxnMetaEntry.State.REGISTERED);
        assertThat(metaState.get("active-prep").state()).isEqualTo(TxnMetaEntry.State.PREPARED);
        assertThat(metaState.get("m-" + (totalTxns - 1)).state())
                .isEqualTo(TxnMetaEntry.State.COMMITTED);
        assertThat(metaState.get("m-0")).isNull();
    }

    @Test
    void batchGcPreservesLatestCommittedUnderConcurrentLock() {
        MemTable mem = MemTable.create();
        MvccStorageEngine engine = new MvccStorageEngine(mem);
        LockTable locks = new LockTable();
        byte[] key = bytes("locked-hot-key");
        engine.putVersion(key, bytes("v1"), 1, 10, WriteType.PUT);
        engine.putVersion(key, bytes("v2"), 2, 20, WriteType.PUT);
        new PrewriteExecutor().prewrite(engine, locks, key, bytes("v3-provisional"),
                false, "txn-live", key, 30, 60_000, System.currentTimeMillis(), java.util.Set.of());

        try (BatchGcExecutor gc = new BatchGcExecutor(engine, GcConfig.DEFAULT)) {
            gc.updateSafePoint(new SafePoint(100));
            long collected = gc.gc().collectedVersions();
            // v1(10) 被回收，但处于活跃 LOCK(30) 之下的最新提交版本 v2(20) 必须保留！
            assertThat(collected).isEqualTo(1L);
            assertThat(engine.latestValue(key)).isEqualTo(bytes("v2"));
            assertThat(engine.versions(key)).hasSize(2);
        } finally {
            mem.close();
        }
    }

    @Test
    void participantSafeMvccGcReclaimsSupersededVersionsAndPreservesLatest() {
        MemTable mem = MemTable.create();
        MvccStorageEngine engine = new MvccStorageEngine(mem);
        LockTable locks = new LockTable();
        TransactionParticipant participant = new TransactionParticipant("r1", engine, locks, 60_000);
        byte[] key = bytes("gc-key");
        for (int i = 1; i <= 40; i++) {
            long ts = i * 10L;
            List<TxnMessages.Mutation> m = List.of(
                    new TxnMessages.Mutation(key, bytes("val-" + i), false));
            assertThat(participant.prewrite(
                    new TxnMessages.Prewrite("t-" + i, ts, key, m)).succeeded()).isTrue();
            assertThat(participant.commit(
                    new TxnMessages.Commit("t-" + i, ts, ts + 1L, key, m, List.of("r1"))).succeeded()).isTrue();
        }
        assertThat(engine.versions(key)).hasSize(40);
        try (BatchGcExecutor gc = new BatchGcExecutor(engine, new GcConfig(64, 1, 8L << 20))) {
            long collected = ParticipantRuntime.runSafeMvccGcTick(participant, gc);
            assertThat(collected).isEqualTo(39L);
            assertThat(engine.versions(key)).hasSize(1);
            assertThat(engine.latestValue(key)).isEqualTo(bytes("val-40"));
        } finally {
            mem.close();
        }
    }

    @Test
    void fileRaftLogSyncAndAppendPropagateIoExceptionInsteadOfSwallowing(@TempDir Path dir) throws Exception {
        try (FileRaftLog log = FileRaftLog.open(dir, Durability.SYNC)) {
            log.append(new LogEntry(1, 0, bytes("ok-entry")));
            // 通过关闭底层活动段通道模拟同步落盘 I/O 失败（ADR-0350 Fail-Closed）
            Field segField = FileRaftLog.class.getDeclaredField("segments");
            segField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<LogSegment> segments = (List<LogSegment>) segField.get(log);
            segments.get(segments.size() - 1).close();

            assertThatThrownBy(log::sync)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("raft log sync failed");
            assertThatThrownBy(() -> log.append(new LogEntry(1, 1, bytes("fail-entry"))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("raft log append failed");
        }
    }

    @Test
    void parallelMultiRegion2pcPrewriteCommitAndPartialRollback(@TempDir Path dir) throws Exception {
        MemTable mem1 = MemTable.create();
        MemTable mem2 = MemTable.create();
        MvccStorageEngine e1 = new MvccStorageEngine(mem1);
        MvccStorageEngine e2 = new MvccStorageEngine(mem2);
        LockTable l1 = new LockTable();
        LockTable l2 = new LockTable();
        TransactionParticipant p1 = new TransactionParticipant("r1", e1, l1, 60_000);
        TransactionParticipant p2 = new TransactionParticipant("r2", e2, l2, 60_000);
        LocalTxnTransport local1 = new LocalTxnTransport(p1);
        LocalTxnTransport local2 = new LocalTxnTransport(p2);

        CountDownLatch prewriteBarrier = new CountDownLatch(2);
        CountDownLatch commitBarrier = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try (TransactionMetadataService meta = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), dir.resolve("meta.log"))) {
            TxnTransport asyncBarrierTransport = (target, regionId, type, payload) ->
                    CompletableFuture.supplyAsync(() -> {
                        if (type == RpcMessageType.TXN_PREWRITE && prewriteBarrier.getCount() > 0) {
                            prewriteBarrier.countDown();
                            try {
                                if (!prewriteBarrier.await(3, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("prewrite was NOT parallel across regions");
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(ie);
                            }
                        } else if (type == RpcMessageType.TXN_COMMIT && commitBarrier.getCount() > 0) {
                            commitBarrier.countDown();
                            try {
                                if (!commitBarrier.await(3, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("commit was NOT parallel across regions");
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(ie);
                            }
                        }
                        LocalTxnTransport delegate = "r1".equals(regionId) ? local1 : local2;
                        return delegate.call(target, regionId, type, payload).join();
                    }, pool);

            RegionTxnClient c1 = new RegionTxnClient("r1",
                    new TxnParticipantClient("n1", "r1", asyncBarrierTransport),
                    k -> k.key()[0] == 'a');
            RegionTxnClient c2 = new RegionTxnClient("r2",
                    new TxnParticipantClient("n2", "r2", asyncBarrierTransport),
                    k -> k.key()[0] != 'a');
            DistributedTxnRouter router = new DistributedTxnRouter(
                    new TimestampOracle(),
                    k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), meta, new TransactionMetricsRegistry());

            // 1. 双向栅栏证明 prewrite 与 commit 均跨 Region 真正并行扇出
            Transaction txn = router.begin();
            txn.put(bytes("a1"), bytes("va"));
            txn.put(bytes("b1"), bytes("vb"));
            router.commit(txn);
            assertThat(prewriteBarrier.getCount()).isZero();
            assertThat(commitBarrier.getCount()).isZero();
            assertThat(e1.latestValue(bytes("a1"))).isEqualTo(bytes("va"));
            assertThat(e2.latestValue(bytes("b1"))).isEqualTo(bytes("vb"));

            // 2. 部分 prewrite 冲突（r2 已有锁）→ r1 锁必须被确定性回滚
            assertThat(l2.acquire(bytes("b2"), new LockRecord(
                    bytes("b2"), "holder-txn", bytes("b2"), 1L, 60_000,
                    LockType.WRITE, System.currentTimeMillis()))).isTrue();
            Transaction conflicted = router.begin();
            conflicted.put(bytes("a2"), bytes("va2"));
            conflicted.put(bytes("b2"), bytes("vb2"));
            assertThatThrownBy(() -> router.commit(conflicted))
                    .isInstanceOf(TxnRpcException.class);
            assertThat(l1.size()).isZero();
            assertThat(e1.latestValue(bytes("a2"))).isNull();
        } finally {
            pool.shutdownNow();
            mem1.close();
            mem2.close();
        }
    }

    @Test
    void coordinatorRuntimeSkipsRedundantLifecycleMetadataRpcs(@TempDir Path dir) throws Exception {
        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-1",
                "rpc-port", "0",
                "data-dir", dir.resolve("meta").toString()));
             ParticipantRuntime.RunningParticipant p1 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1",
                     "region-id", "r1",
                     "rpc-port", "0",
                     "data-dir", dir.resolve("p1").toString()))) {
            CoordinatorRuntime.RuntimeCoordinator coordinator =
                    CoordinatorRuntime.RuntimeCoordinator.start(Map.of(
                            "node-id", "gw-1",
                            "rpc-port", "0",
                            "metadata-node", "127.0.0.1",
                            "metadata-port", Integer.toString(meta.boundPort()),
                            "regions", "r1@127.0.0.1:" + p1.boundPort(),
                            "one-phase-commit", "false"));
            try {
                CoordinatorStorageEngine storage = new CoordinatorStorageEngine(coordinator);
                storage.put(bytes("k-no-lc"), bytes("v-ok"));
                assertThat(storage.get(bytes("k-no-lc"))).isEqualTo(bytes("v-ok"));
                // 仅写入 REGISTER/PREPARE/COMMIT，不发送任何冗余 LIFECYCLE RPC
                assertThat(meta.service().state().lifecycleSnapshot()).isEmpty();
                assertThat(meta.service().state().size()).isEqualTo(1);
            } finally {
                coordinator.close();
            }
        }
    }

    @Test
    void codecCachedEnumArraysRoundTripAndRejectInvalid() {
        for (TxnMessages.Status status : TxnMessages.Status.values()) {
            byte[] encoded = TxnRpcCodec.encodeResponse(new TxnMessages.Response(status, "msg-" + status.name()));
            TxnMessages.Response decoded = TxnRpcCodec.decodeResponse(encoded);
            assertThat(decoded.status()).isEqualTo(status);
            assertThat(decoded.message()).isEqualTo("msg-" + status.name());
        }
        TxnMessages.Response invalidResp = TxnRpcCodec.decodeResponse(new byte[]{(byte) 200});
        assertThat(invalidResp.status()).isEqualTo(TxnMessages.Status.ERROR);

        TxnMetaCommand cmd = TxnMetaCommand.register("tx-c", bytes("pk"), 10L, Map.of());
        byte[] encodedCmd = TxnMetaCodec.encode(cmd);
        assertThat(TxnMetaCodec.decode(encodedCmd).type()).isEqualTo(TxnMetaCommand.Type.REGISTER);
        encodedCmd[0] = (byte) 250;
        assertThatThrownBy(() -> TxnMetaCodec.decode(encodedCmd))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fileChannelForceFalsePreservesTkclV1AndMetadataRecovery(@TempDir Path dir) throws Exception {
        Path clogDir = dir.resolve("clog");
        Path metaLog = dir.resolve("txn-meta.log");
        RegionCommitLog.SealedSegment sealed;
        try (RegionCommitLog clog = RegionCommitLog.open(clogDir, "r1")) {
            for (int i = 1; i <= 50; i++) {
                clog.appendCommitted("fc-tx-" + i, i * 10L, i * 10L + 1L,
                        List.of("r1"),
                        List.of(new TxnMessages.Mutation(bytes("k-" + i), bytes("v-" + i), false)));
            }
            sealed = clog.rotateAndSeal();
            assertThat(sealed).isNotNull();
            assertThat(sealed.recordCount()).isEqualTo(50);
            assertThat(sealed.sha256()).hasSize(64);
        }
        // TKCL v1 校验与重放 100% 兼容
        RegionCommitLog.SealedSegment inspected = RegionCommitLog.inspectSegment(sealed.path());
        assertThat(inspected).isNotNull();
        assertThat(inspected.sha256()).isEqualTo(sealed.sha256());
        assertThat(inspected.sizeBytes()).isEqualTo(sealed.sizeBytes());
        MemTable mem = MemTable.create();
        try (RegionCommitLog reopened = RegionCommitLog.open(clogDir, "r1")) {
            MvccStorageEngine engine = new MvccStorageEngine(mem);
            assertThat(reopened.replayAfter(0L, engine)).isEqualTo(50);
            assertThat(engine.latestValue(bytes("k-50"))).isEqualTo(bytes("v-50"));
        } finally {
            mem.close();
        }

        // MetadataService FileChannel force(false) 写盘与恢复 + 关闭后 Fail-Closed
        TransactionMetadataService meta = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), metaLog);
        for (int i = 1; i <= 25; i++) {
            meta.applyLocal(TxnMetaCommand.register("mfc-" + i, bytes("pk-" + i), i * 10L, Map.of()));
            meta.applyLocal(TxnMetaCommand.prepare("mfc-" + i, i * 10L + 1L));
            meta.applyLocal(TxnMetaCommand.commit("mfc-" + i, i * 10L + 1L));
        }
        meta.close();
        assertThatThrownBy(() -> meta.applyLocal(
                TxnMetaCommand.register("after-close", bytes("pk"), 999L, Map.of())))
                .isInstanceOf(IllegalStateException.class);
        try (TransactionMetadataService recovered = TransactionMetadataService.recover(
                metaLog, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(recovered.state().size()).isEqualTo(25);
            assertThat(recovered.state().get("mfc-25").state()).isEqualTo(TxnMetaEntry.State.COMMITTED);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
