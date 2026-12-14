package io.tieringkv.runtime;

import io.tieringkv.cluster.sharding.HashSlotRouter;
import io.tieringkv.mvcc.LockTable;
import io.tieringkv.mvcc.MvccEntry;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.TimestampOracle;
import io.tieringkv.mvcc.Transaction;
import io.tieringkv.mvcc.TransactionMetricsRegistry;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.memory.BatchWriteRequest;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.Mutation;
import io.tieringkv.transaction.metadata.TransactionMetadataService;
import io.tieringkv.transaction.metadata.TransactionMetadataState;
import io.tieringkv.transaction.metadata.TxnMetaCodec;
import io.tieringkv.transaction.metadata.TxnMetaCommand;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.participant.TransactionParticipant;
import io.tieringkv.transaction.router.AsyncTxnFinalizer;
import io.tieringkv.transaction.router.DistributedTxnRouter;
import io.tieringkv.transaction.router.LocalTxnTransport;
import io.tieringkv.transaction.router.RegionTxnClient;
import io.tieringkv.transaction.router.TxnParticipantClient;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 10E（ADR-0398）跨 Region 2PC Presumed Abort 与有界批量异步 Finalize 全链路证伪测试：
 * <ol>
 *   <li>Presumed Abort 正常提交（0 REGISTER / 1 PREPARE 含全量变更）、冲突回滚（0 ROLLBACK 元数据）与崩溃前滚；</li>
 *   <li>红线 3：{@code TransactionMetadataService.applyLocal()} 严格 WAL-before-Apply，落盘失败零幽灵状态；</li>
 *   <li>红线 1：过期孤儿锁原子落盘 {@code ROLLED_BACK} 墓碑（独立淘汰窗 + 跨重启持久），拦截迟到 {@code DECIDE_COMMIT} 严防脑裂，
 *       以及已落盘 {@code PREPARED} 过期锁幂等前滚不误杀；</li>
 *   <li>红线 2：Async Finalize 发出前崩溃重放 {@code PREPARED(T1)} 绝不覆盖新版本 {@code T2}（含终态窗淘汰后与 MVCC 单调性校验）；</li>
 *   <li>红线 4：{@code AsyncTxnFinalizer} 4 节点真机 TCP 合批、瞬态故障指数退避重试、满队背压退化同步、优雅停机排空与 Participant EROFS 不误入队；</li>
 *   <li>S3 PITR 跨 Region 边界前滚裁决 + 双独立回退开关三级优先级与非法值 Fail-Closed 校验。</li>
 * </ol>
 */
class Wave10EPresumedAbortAndAsyncFinalizeTest {

    @Test
    void presumedAbortSkipsRegisterAndRollbackAndRecoversAfterDecideCommit(@TempDir Path dir) throws Exception {
        MemTable m1 = MemTable.create();
        MemTable m2 = MemTable.create();
        MvccStorageEngine e1 = new MvccStorageEngine(m1);
        MvccStorageEngine e2 = new MvccStorageEngine(m2);
        LockTable l1 = new LockTable();
        LockTable l2 = new LockTable();
        TransactionParticipant p1 = new TransactionParticipant("r1", e1, l1, 60_000);
        TransactionParticipant p2 = new TransactionParticipant("r2", e2, l2, 60_000);
        RegionTxnClient c1 = new RegionTxnClient("r1",
                new TxnParticipantClient("n1", "r1", new LocalTxnTransport(p1)),
                k -> k.key()[0] == 'a');
        RegionTxnClient c2 = new RegionTxnClient("r2",
                new TxnParticipantClient("n2", "r2", new LocalTxnTransport(p2)),
                k -> k.key()[0] != 'a');

        EnumMap<TxnMetaCommand.Type, AtomicInteger> cmdCounts = new EnumMap<>(TxnMetaCommand.Type.class);
        for (TxnMetaCommand.Type t : TxnMetaCommand.Type.values()) {
            cmdCounts.put(t, new AtomicInteger());
        }
        Path metaLog = dir.resolve("meta-pa.log");
        TimestampOracle oracle = new TimestampOracle();

        try (TransactionMetadataService meta = new TransactionMetadataService(
                payload -> {
                    TxnMetaCommand decoded = TxnMetaCodec.decode(payload);
                    cmdCounts.get(decoded.type()).incrementAndGet();
                    return CompletableFuture.completedFuture(1L);
                }, metaLog);
             AsyncTxnFinalizer finalizer = new AsyncTxnFinalizer(meta::commitBatch, 1024, 32, 5L, 10L, 100L)) {
            DistributedTxnRouter router = new DistributedTxnRouter(
                    oracle, k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), meta, new TransactionMetricsRegistry(),
                    null, 60_000, 300_000, true,
                    DistributedTxnRouter.Txn2PcOptions.wave10eDefault(), finalizer);

            // 1. 正常跨 Region 2PC：0 REGISTER，1 PREPARE（含 r1+r2 全量变更），异步合批 Finalize
            Transaction t1 = router.begin();
            t1.put(bytes("a1"), bytes("va1"));
            t1.put(bytes("b1"), bytes("vb1"));
            router.commit(t1);

            assertThat(cmdCounts.get(TxnMetaCommand.Type.REGISTER).get()).isZero();
            assertThat(cmdCounts.get(TxnMetaCommand.Type.PREPARE).get()).isEqualTo(1);
            assertThat(cmdCounts.get(TxnMetaCommand.Type.ROLLBACK).get()).isZero();
            assertThat(e1.latestValue(bytes("a1"))).isEqualTo(bytes("va1"));
            assertThat(e2.latestValue(bytes("b1"))).isEqualTo(bytes("vb1"));
            assertThat(finalizer.flushNow(3_000L)).isTrue();
            assertThat(meta.state().get(t1.txnId()).state()).isEqualTo(TxnMetaEntry.State.COMMITTED);

            // 2. 冲突回滚：预占 b2 锁使 r2 prewrite 失败 -> r1 已锁回滚，Metadata 0 REGISTER / 0 PREPARE / 0 ROLLBACK
            Transaction blocker = router.begin();
            c2.prewrite(blocker, List.of(new TxnMessages.Mutation(bytes("b2"), bytes("hold"), false))).join();
            Transaction t2 = router.begin();
            t2.put(bytes("a2"), bytes("va2"));
            t2.put(bytes("b2"), bytes("vb2"));
            assertThatThrownBy(() -> router.commit(t2)).isInstanceOf(TxnRpcException.class);
            assertThat(cmdCounts.get(TxnMetaCommand.Type.REGISTER).get()).isZero();
            assertThat(cmdCounts.get(TxnMetaCommand.Type.PREPARE).get()).isEqualTo(1);
            assertThat(cmdCounts.get(TxnMetaCommand.Type.ROLLBACK).get()).isZero();
            assertThat(l1.size()).isZero();
            assertThat(e1.latestValue(bytes("a2"))).isNull();
            c2.rollback(blocker).join();

            // 3. DECIDE_COMMIT 后崩溃恢复：直接调用 decideCommit 落盘后模拟崩溃，重启前滚双边提交
            Transaction t3 = router.begin();
            t3.put(bytes("a3"), bytes("va3"));
            t3.put(bytes("b3"), bytes("vb3"));
            Map<String, List<TxnMessages.Mutation>> t3Muts = Map.of(
                    "r1", List.of(new TxnMessages.Mutation(bytes("a3"), bytes("va3"), false)),
                    "r2", List.of(new TxnMessages.Mutation(bytes("b3"), bytes("vb3"), false)));
            c1.prewrite(t3, t3Muts.get("r1")).join();
            c2.prewrite(t3, t3Muts.get("r2")).join();
            long commitTs3 = oracle.nextTimestamp();
            meta.decideCommit(t3.txnId(), bytes("a3"), t3.startTS(), commitTs3, t3Muts).join();
        }

        // 重启恢复：从 txn-meta.log 读回 t3(PREPARED) 并补完双边提交
        try (TransactionMetadataService recovered = TransactionMetadataService.recover(
                metaLog, cmd -> CompletableFuture.completedFuture(1L))) {
            DistributedTxnRouter restarted = new DistributedTxnRouter(
                    oracle, k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), recovered, new TransactionMetricsRegistry());
            DistributedTxnRouter.RecoveryResult res = restarted.recover();
            assertThat(res.committed()).isEqualTo(1);
            assertThat(e1.latestValue(bytes("a3"))).isEqualTo(bytes("va3"));
            assertThat(e2.latestValue(bytes("b3"))).isEqualTo(bytes("vb3"));
            assertThat(recovered.state().pending()).isEmpty();
        } finally {
            m1.close();
            m2.close();
        }
    }

    @Test
    void metadataApplyLocalEnforcesStrictWalBeforeApplyOnDiskFailure(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("wal-before-apply.log");
        TransactionMetadataService svc = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), log);
        // 关闭底层 FileChannel 模拟磁盘不可写/I/O 故障（ADR-0350 + ADR-0398 红线 3）
        svc.close();

        Map<String, List<TxnMessages.Mutation>> muts = Map.of(
                "r1", List.of(new TxnMessages.Mutation(bytes("k1"), bytes("v1"), false)));
        assertThatThrownBy(() -> svc.applyLocal(
                TxnMetaCommand.decideCommit("t-disk-fail", bytes("k1"), 10L, 20L, muts)))
                .isInstanceOf(IllegalStateException.class);
        // 严格 WAL-before-Apply：落盘失败绝不在内存中残留幽灵 PREPARED
        assertThat(svc.state().get("t-disk-fail")).isNull();
        assertThat(svc.state().size()).isZero();

        // 过期锁中止墓碑写盘失败同样绝不在内存中残留幽灵 ROLLED_BACK
        assertThatThrownBy(() -> svc.queryOrAbortUnknownLocal("t-tombstone-fail", true))
                .isInstanceOf(IllegalStateException.class);
        assertThat(svc.state().get("t-tombstone-fail")).isNull();
        assertThat(svc.state().isAborted("t-tombstone-fail")).isFalse();
    }

    @Test
    void lateDecideCommitRejectedAfterExpiredOrphanLockAbortTombstoneAndForwardCommitsPrepared(
            @TempDir Path dir) throws Exception {
        // 1. 独立墓碑表不受正常 COMMITTED 终态淘汰窗驱逐（小窗口=8 压测）
        TransactionMetadataState smallState = new TransactionMetadataState(8, 128);
        smallState.apply(TxnMetaCommand.abortTombstone("t-stalled-coord"));
        for (int i = 0; i < 64; i++) {
            String id = "normal-" + i;
            smallState.apply(TxnMetaCommand.decideCommit(id, bytes("k"), i + 1L, i + 2L,
                    Map.of("r1", List.of(new TxnMessages.Mutation(bytes("k"), bytes("v"), false)))));
            smallState.apply(TxnMetaCommand.commit(id, i + 2L));
        }
        assertThat(smallState.size()).isLessThanOrEqualTo(8);
        assertThat(smallState.isAborted("t-stalled-coord")).isTrue();
        assertThatThrownBy(() -> smallState.apply(TxnMetaCommand.decideCommit(
                "t-stalled-coord", bytes("k"), 1L, 999L,
                Map.of("r1", List.of(new TxnMessages.Mutation(bytes("k"), bytes("bad"), false))))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already aborted");

        // 2. 端到端 Presumed Abort 孤儿锁过期 -> 原子落盘 ROLLED_BACK 墓碑 -> 迟到 DECIDE_COMMIT Fail-Closed 拒绝
        MemTable m1 = MemTable.create();
        MemTable m2 = MemTable.create();
        MvccStorageEngine e1 = new MvccStorageEngine(m1);
        MvccStorageEngine e2 = new MvccStorageEngine(m2);
        LockTable l1 = new LockTable();
        LockTable l2 = new LockTable();
        // 极短 lockTTL=25ms 触发过期孤儿锁自愈
        TransactionParticipant p1 = new TransactionParticipant("r1", e1, l1, 25L);
        TransactionParticipant p2 = new TransactionParticipant("r2", e2, l2, 25L);
        RegionTxnClient c1 = new RegionTxnClient("r1",
                new TxnParticipantClient("n1", "r1", new LocalTxnTransport(p1)),
                k -> k.key()[0] == 'a');
        RegionTxnClient c2 = new RegionTxnClient("r2",
                new TxnParticipantClient("n2", "r2", new LocalTxnTransport(p2)),
                k -> k.key()[0] != 'a');

        Path metaLog = dir.resolve("orphan-tombstone.log");
        TimestampOracle oracle = new TimestampOracle();
        Transaction stalledTxn;
        Map<String, List<TxnMessages.Mutation>> stalledMuts;
        try (TransactionMetadataService meta = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), metaLog)) {
            DistributedTxnRouter router = new DistributedTxnRouter(
                    oracle, k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), meta, new TransactionMetricsRegistry());

            // 模拟卡顿协调器 A：prewrite r1/r2 后在 DECIDE_COMMIT 前停顿超过 lockTTL
            stalledTxn = router.begin();
            stalledTxn.put(bytes("a-orphan"), bytes("stale-a"));
            stalledTxn.put(bytes("b-orphan"), bytes("stale-b"));
            stalledMuts = Map.of(
                    "r1", List.of(new TxnMessages.Mutation(bytes("a-orphan"), bytes("stale-a"), false)),
                    "r2", List.of(new TxnMessages.Mutation(bytes("b-orphan"), bytes("stale-b"), false)));
            assertThat(c1.prewrite(stalledTxn, stalledMuts.get("r1")).join().succeeded()).isTrue();
            assertThat(c2.prewrite(stalledTxn, stalledMuts.get("r2")).join().succeeded()).isTrue();
            Thread.sleep(60L); // 超过 25ms TTL

            // 正常事务 B 冲突命中过期孤儿锁 -> 原子落盘 ROLLED_BACK 墓碑 -> 释放孤儿锁并成功提交！
            Transaction healthyTxn = router.begin();
            healthyTxn.put(bytes("a-orphan"), bytes("winner-a"));
            healthyTxn.put(bytes("b-orphan"), bytes("winner-b"));
            router.commit(healthyTxn);
            assertThat(e1.latestValue(bytes("a-orphan"))).isEqualTo(bytes("winner-a"));
            assertThat(e2.latestValue(bytes("b-orphan"))).isEqualTo(bytes("winner-b"));
            assertThat(meta.state().isAborted(stalledTxn.txnId())).isTrue();

            // 卡顿协调器 A 苏醒再发迟到 DECIDE_COMMIT -> 必须 Fail-Closed 拒绝，严防脑裂！
            long lateCommitTs = oracle.nextTimestamp();
            assertThatThrownBy(() -> meta.decideCommit(
                    stalledTxn.txnId(), bytes("a-orphan"), stalledTxn.startTS(), lateCommitTs, stalledMuts).join())
                    .hasMessageContaining("already aborted");

            // 3. 已落盘 PREPARED 的慢协调器锁过期 -> 绝不误回滚，而是幂等前滚提交！
            Transaction slowCommitted = router.begin();
            slowCommitted.put(bytes("a-slow"), bytes("slow-a"));
            slowCommitted.put(bytes("b-slow"), bytes("slow-b"));
            Map<String, List<TxnMessages.Mutation>> slowMuts = Map.of(
                    "r1", List.of(new TxnMessages.Mutation(bytes("a-slow"), bytes("slow-a"), false)),
                    "r2", List.of(new TxnMessages.Mutation(bytes("b-slow"), bytes("slow-b"), false)));
            assertThat(c1.prewrite(slowCommitted, slowMuts.get("r1")).join().succeeded()).isTrue();
            assertThat(c2.prewrite(slowCommitted, slowMuts.get("r2")).join().succeeded()).isTrue();
            long slowCommitTs = oracle.nextTimestamp();
            meta.decideCommit(slowCommitted.txnId(), bytes("a-slow"),
                    slowCommitted.startTS(), slowCommitTs, slowMuts).join();
            Thread.sleep(60L); // 锁已过 TTL，但权威元数据已为 PREPARED

            assertThat(router.resolveExpiredLock(slowCommitted.txnId(), slowCommitted.startTS())).isTrue();
            assertThat(e1.latestValue(bytes("a-slow"))).isEqualTo(bytes("slow-a"));
            assertThat(e2.latestValue(bytes("b-slow"))).isEqualTo(bytes("slow-b"));
            assertThat(l1.size()).isZero();
            assertThat(l2.size()).isZero();
        }

        // Metadata 重启恢复后，迟到 DECIDE_COMMIT(stalledTxn) 依然被持久化的 ROLLED_BACK 墓碑拦下！
        try (TransactionMetadataService recovered = TransactionMetadataService.recover(
                metaLog, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(recovered.state().isAborted(stalledTxn.txnId())).isTrue();
            long veryLateCommitTs = oracle.nextTimestamp();
            assertThatThrownBy(() -> recovered.applyLocal(TxnMetaCommand.decideCommit(
                    stalledTxn.txnId(), bytes("a-orphan"), stalledTxn.startTS(), veryLateCommitTs, stalledMuts)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already aborted");
        } finally {
            m1.close();
            m2.close();
        }
    }

    @Test
    void asyncFinalizeCrashPreparedReplayDoesNotOverwriteNewerMvccVersion(@TempDir Path dir) throws Exception {
        MemTable m1 = MemTable.create();
        MemTable m2 = MemTable.create();
        MvccStorageEngine e1 = new MvccStorageEngine(m1);
        MvccStorageEngine e2 = new MvccStorageEngine(m2);
        LockTable l1 = new LockTable();
        LockTable l2 = new LockTable();

        AtomicInteger clogWritesR1 = new AtomicInteger();
        AtomicInteger clogWritesR2 = new AtomicInteger();
        // 使用极小 maxTerminalStates=4，逼迫 T1 从 Participant.states 终态窗淘汰，验证无状态缓存下依然严格幂等不覆写新版本！
        TransactionParticipant p1 = new TransactionParticipant(
                "r1", e1, l1, 60_000L, null, null, null,
                (txnId, startTS, commitTS, regions, muts) -> clogWritesR1.incrementAndGet(), null, 4);
        TransactionParticipant p2 = new TransactionParticipant(
                "r2", e2, l2, 60_000L, null, null, null,
                (txnId, startTS, commitTS, regions, muts) -> clogWritesR2.incrementAndGet(), null, 4);
        RegionTxnClient c1 = new RegionTxnClient("r1",
                new TxnParticipantClient("n1", "r1", new LocalTxnTransport(p1)),
                k -> k.key()[0] == 'a');
        RegionTxnClient c2 = new RegionTxnClient("r2",
                new TxnParticipantClient("n2", "r2", new LocalTxnTransport(p2)),
                k -> k.key()[0] != 'a');

        Path metaLog = dir.resolve("replay-idempotent.log");
        TimestampOracle oracle = new TimestampOracle();
        String t1Id;
        int r1WritesBeforeReplay;
        int r2WritesBeforeReplay;

        try (TransactionMetadataService meta = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), metaLog)) {
            // 故意让 AsyncTxnFinalizer 阻断发送（模拟发 COMMIT_BATCH 前 Coordinator 崩溃）
            CountDownLatch blockFlusher = new CountDownLatch(1);
            AsyncTxnFinalizer blockedFinalizer = new AsyncTxnFinalizer(
                    batch -> CompletableFuture.failedFuture(new IOException("simulated crash before finalize")),
                    1024, 64, 5_000L, 5_000L, 5_000L);
            DistributedTxnRouter asyncRouter = new DistributedTxnRouter(
                    oracle, k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), meta, new TransactionMetricsRegistry(),
                    null, 60_000, 300_000, true,
                    DistributedTxnRouter.Txn2PcOptions.wave10eDefault(), blockedFinalizer);

            // 1. T1 跨 r1/r2 落盘提交，但异步 Finalize 尚未发到 Metadata（txn-meta.log 保持 PREPARED）
            Transaction t1 = asyncRouter.begin();
            t1Id = t1.txnId();
            t1.put(bytes("a-key"), bytes("v1-old"));
            t1.put(bytes("b-key"), bytes("v1-old"));
            asyncRouter.commit(t1);
            assertThat(meta.state().get(t1Id).state()).isEqualTo(TxnMetaEntry.State.PREPARED);
            assertThat(e1.latestValue(bytes("a-key"))).isEqualTo(bytes("v1-old"));
            assertThat(e2.latestValue(bytes("b-key"))).isEqualTo(bytes("v1-old"));

            // 2. T2 (commitTs2 > commitTs1) 覆写同一批键，并再跑 8 笔无关事务把 T1 挤出 Participant.states(max=4)
            DistributedTxnRouter syncRouter = new DistributedTxnRouter(
                    oracle, k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), meta, new TransactionMetricsRegistry());
            Transaction t2 = syncRouter.begin();
            t2.put(bytes("a-key"), bytes("v2-newer"));
            t2.put(bytes("b-key"), bytes("v2-newer"));
            syncRouter.commit(t2);
            for (int i = 0; i < 8; i++) {
                Transaction filler = syncRouter.begin();
                filler.put(bytes("a-pad-" + i), bytes("p"));
                filler.put(bytes("b-pad-" + i), bytes("p"));
                syncRouter.commit(filler);
            }
            assertThat(p1.state(t1Id)).isNull(); // 已确认从终态窗淘汰！
            assertThat(p2.state(t1Id)).isNull();
            r1WritesBeforeReplay = clogWritesR1.get();
            r2WritesBeforeReplay = clogWritesR2.get();
            blockFlusher.countDown();
            blockedFinalizer.close();
        }

        // 3. 模拟重启恢复：从 txn-meta.log 读回 PREPARED(T1) 并重放至 r1/r2
        try (TransactionMetadataService recovered = TransactionMetadataService.recover(
                metaLog, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(recovered.state().get(t1Id).state()).isEqualTo(TxnMetaEntry.State.PREPARED);
            DistributedTxnRouter restarted = new DistributedTxnRouter(
                    oracle, k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), recovered, new TransactionMetricsRegistry());
            DistributedTxnRouter.RecoveryResult res = restarted.recover();
            assertThat(res.committed()).isZero(); // 均返回 ALREADY，未做二次提交

            // 红线 2 严审：绝不把旧值 v1-old 覆写回 v2-newer、不重放 RegionCommitLog、MVCC 严格单调！
            assertThat(e1.latestValue(bytes("a-key"))).isEqualTo(bytes("v2-newer"));
            assertThat(e2.latestValue(bytes("b-key"))).isEqualTo(bytes("v2-newer"));
            assertThat(clogWritesR1.get()).isEqualTo(r1WritesBeforeReplay);
            assertThat(clogWritesR2.get()).isEqualTo(r2WritesBeforeReplay);

            List<MvccEntry> versionsA = e1.versions(bytes("a-key"));
            long prevTs = -1L;
            for (MvccEntry entry : versionsA) {
                assertThat(entry.commitTS()).isGreaterThanOrEqualTo(prevTs);
                prevTs = entry.commitTS();
            }
            assertThat(recovered.state().get(t1Id).state()).isEqualTo(TxnMetaEntry.State.COMMITTED);
            assertThat(recovered.state().pending()).isEmpty();
        } finally {
            m1.close();
            m2.close();
        }
    }

    @Test
    void asyncFinalizerCoalescesRetriesBackpressuresDrainsAndRespectsParticipantErofs(@TempDir Path dir)
            throws Exception {
        // 1. 瞬态故障指数退避重试 + 0 丢失
        AtomicInteger attempts = new AtomicInteger();
        List<String> flushedIds = java.util.Collections.synchronizedList(new ArrayList<>());
        try (AsyncTxnFinalizer retryFinalizer = new AsyncTxnFinalizer(batch -> {
            if (attempts.incrementAndGet() <= 3) {
                return CompletableFuture.failedFuture(new IOException("transient EROFS"));
            }
            for (TxnMetaCodec.CommitBatchEntry e : batch) {
                flushedIds.add(e.txnId());
            }
            return CompletableFuture.completedFuture(null);
        }, 64, 16, 5L, 15L, 60L)) {
            for (int i = 0; i < 20; i++) {
                retryFinalizer.enqueue("retry-txn-" + i, 100L + i);
            }
            assertThat(retryFinalizer.flushNow(5_000L)).isTrue();
            AsyncTxnFinalizer.Stats st = retryFinalizer.stats();
            assertThat(st.retryCount()).isGreaterThanOrEqualTo(3L);
            assertThat(flushedIds).hasSize(20);
        }

        // 2. 满队背压退化同步（内存严格有界）
        CountDownLatch releaseFirstBatch = new CountDownLatch(1);
        CountDownLatch firstBatchStarted = new CountDownLatch(1);
        AtomicInteger totalCompleted = new AtomicInteger();
        try (AsyncTxnFinalizer bpFinalizer = new AsyncTxnFinalizer(batch -> {
            if (firstBatchStarted.getCount() > 0) {
                firstBatchStarted.countDown();
                try {
                    releaseFirstBatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            totalCompleted.addAndGet(batch.size());
            return CompletableFuture.completedFuture(null);
        }, 4, 2, 100L, 10L, 50L)) {
            bpFinalizer.enqueue("bp-0", 1L);
            bpFinalizer.enqueue("bp-1", 2L);
            assertThat(firstBatchStarted.await(3, TimeUnit.SECONDS)).isTrue();
            // 再塞入 8 条超过 maxPending=4，超限部分必须退化为同步 finalize，队列绝不越界
            for (int i = 2; i < 10; i++) {
                bpFinalizer.enqueue("bp-" + i, i + 1L);
            }
            assertThat(bpFinalizer.stats().syncFallbackCount()).isGreaterThanOrEqualTo(4L);
            assertThat(bpFinalizer.stats().pending()).isLessThanOrEqualTo(4);
            releaseFirstBatch.countDown();
            assertThat(bpFinalizer.flushNow(3_000L)).isTrue();
            assertThat(totalCompleted.get()).isEqualTo(10);
        }

        // 3. Participant 落盘 EROFS 失败：绝不入队 AsyncTxnFinalizer，Metadata 保留 PREPARED 供恢复补交
        MemTable m1 = MemTable.create();
        MemTable m2 = MemTable.create();
        MvccStorageEngine e1 = new MvccStorageEngine(m1);
        MvccStorageEngine e2 = new MvccStorageEngine(m2);
        LockTable l1 = new LockTable();
        LockTable l2 = new LockTable();
        AtomicBoolean failR1 = new AtomicBoolean(true);
        TransactionParticipant p1 = new TransactionParticipant(
                "r1", e1, l1, 60_000L, null, null, null,
                (txnId, startTS, commitTS, regions, muts) -> {
                    if (failR1.get()) {
                        throw new IOException("EROFS simulated on r1");
                    }
                }, null);
        TransactionParticipant p2 = new TransactionParticipant("r2", e2, l2, 60_000L);
        RegionTxnClient c1 = new RegionTxnClient("r1",
                new TxnParticipantClient("n1", "r1", new LocalTxnTransport(p1)),
                k -> k.key()[0] == 'a');
        RegionTxnClient c2 = new RegionTxnClient("r2",
                new TxnParticipantClient("n2", "r2", new LocalTxnTransport(p2)),
                k -> k.key()[0] != 'a');
        try (TransactionMetadataService meta = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), dir.resolve("erofs-meta.log"));
             AsyncTxnFinalizer finalizer = new AsyncTxnFinalizer(meta::commitBatch)) {
            DistributedTxnRouter router = new DistributedTxnRouter(
                    new TimestampOracle(), k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), meta, new TransactionMetricsRegistry(),
                    null, 60_000, 300_000, true,
                    DistributedTxnRouter.Txn2PcOptions.wave10eDefault(), finalizer);
            Transaction txn = router.begin();
            txn.put(bytes("a-erofs"), bytes("va"));
            txn.put(bytes("b-erofs"), bytes("vb"));
            assertThatThrownBy(() -> router.commit(txn)).isInstanceOf(TxnRpcException.class);
            assertThat(finalizer.stats().enqueued()).isZero();
            assertThat(meta.state().get(txn.txnId()).state()).isEqualTo(TxnMetaEntry.State.PREPARED);
            assertThat(e1.latestValue(bytes("a-erofs"))).isNull(); // WAL-before-Apply 零幽灵读

            failR1.set(false);
            assertThat(router.recover().committed()).isEqualTo(1);
            assertThat(e1.latestValue(bytes("a-erofs"))).isEqualTo(bytes("va"));
            assertThat(e2.latestValue(bytes("b-erofs"))).isEqualTo(bytes("vb"));
            assertThat(meta.state().get(txn.txnId()).state()).isEqualTo(TxnMetaEntry.State.COMMITTED);
        } finally {
            m1.close();
            m2.close();
        }

        // 4. 4 节点真实环回 TCP 并发 200 笔跨 Region MSET：验证合批压缩、零丢失与优雅停机排空
        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-w10e",
                "rpc-port", "0",
                "data-dir", dir.resolve("tcp-meta").toString()));
             ParticipantRuntime.RunningParticipant r1 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1-w10e",
                     "region-id", "r1",
                     "rpc-port", "0",
                     "data-dir", dir.resolve("tcp-r1").toString()));
             ParticipantRuntime.RunningParticipant r2 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p2-w10e",
                     "region-id", "r2",
                     "rpc-port", "0",
                     "data-dir", dir.resolve("tcp-r2").toString()))) {
            CoordinatorRuntime.RuntimeCoordinator coordinator = CoordinatorRuntime.RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-w10e",
                    "rpc-port", "0",
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", "r1@127.0.0.1:" + r1.boundPort()
                            + ",r2@127.0.0.1:" + r2.boundPort()));
            try {
                assertThat(coordinator.twoPcOptions().presumedAbort()).isTrue();
                assertThat(coordinator.twoPcOptions().asyncFinalize()).isTrue();
                assertThat(coordinator.asyncFinalizer()).isNotNull();
                assertThat(coordinator.metadata().supportsFusedDecideCommit()).isTrue();

                // 验证融合 TXN_METADATA_DECIDE_COMMIT 同样严格拦截已落盘的过期孤儿锁中止墓碑（防脑裂）
                TxnMetaEntry aborted = coordinator.metadata().queryStatus("fused-aborted-txn", true).join();
                assertThat(aborted.state()).isEqualTo(TxnMetaEntry.State.ROLLED_BACK);
                assertThatThrownBy(() -> coordinator.metadata().decideCommitWithTso(
                        "fused-aborted-txn", bytes("k1"), 10L,
                        Map.of("r1", List.of(new TxnMessages.Mutation(bytes("k1"), bytes("v"), false)))).join())
                        .hasMessageContaining("already aborted");

                long beforeTso = coordinator.lastTsoAllocated();

                CoordinatorStorageEngine storage = new CoordinatorStorageEngine(coordinator);
                String[] r1Keys = keysForParity("w10e-r1", 0, 200);
                String[] r2Keys = keysForParity("w10e-r2", 1, 200);

                ExecutorService pool = Executors.newFixedThreadPool(8);
                List<Future<?>> futures = new ArrayList<>(200);
                AtomicReference<Throwable> err = new AtomicReference<>();
                for (int i = 0; i < 200; i++) {
                    final int idx = i;
                    futures.add(pool.submit(() -> {
                        try {
                            storage.applyBatch(new BatchWriteRequest(List.of(
                                    Mutation.put(bytes(r1Keys[idx]), bytes("val-r1-" + idx)),
                                    Mutation.put(bytes(r2Keys[idx]), bytes("val-r2-" + idx)))));
                        } catch (Throwable ex) {
                            err.compareAndSet(null, ex);
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
                pool.shutdownNow();
                assertThat(err.get()).isNull();
                for (int i = 0; i < 200; i++) {
                    assertThat(storage.get(bytes(r1Keys[i]))).isEqualTo(bytes("val-r1-" + i));
                    assertThat(storage.get(bytes(r2Keys[i]))).isEqualTo(bytes("val-r2-" + i));
                }
                assertThat(coordinator.asyncFinalizer().flushNow(5_000L)).isTrue();
                AsyncTxnFinalizer.Stats stats = coordinator.asyncFinalizer().stats();
                assertThat(stats.flushedEntries()).isEqualTo(200L);
                assertThat(stats.flushedBatches()).isLessThan(200L); // 真实合批
                assertThat(coordinator.lastTsoAllocated()).isGreaterThan(beforeTso);
                assertThat(meta.service().state().pending()).isEmpty();
            } finally {
                coordinator.close();
            }
        }
    }

    @Test
    void presumedAbortPitrBoundaryForwardReconstructionAndKillSwitchPrecedence(@TempDir Path dir)
            throws Exception {
        // 1. Kill Switch 优先级 CLI > JVM -D > ENV > 默认(true) + 非法值 Fail-Closed
        Map<String, String> empty = Map.of();
        assertThat(CoordinatorRuntime.resolvePresumedAbortEnabled(empty, empty::get, empty::get)).isTrue();
        assertThat(CoordinatorRuntime.resolveAsyncFinalizeEnabled(empty, empty::get, empty::get)).isTrue();

        Map<String, String> envFalse = Map.of(
                "TIERING_TXN_PRESUMED_ABORT", "false",
                "TIERING_TXN_ASYNC_FINALIZE", "false");
        assertThat(CoordinatorRuntime.resolvePresumedAbortEnabled(empty, empty::get, envFalse::get)).isFalse();
        assertThat(CoordinatorRuntime.resolveAsyncFinalizeEnabled(empty, empty::get, envFalse::get)).isFalse();

        Map<String, String> sysTrue = Map.of(
                "tiering.txn.presumed-abort", "true",
                "tiering.txn.async-finalize", "true");
        assertThat(CoordinatorRuntime.resolvePresumedAbortEnabled(empty, sysTrue::get, envFalse::get)).isTrue();
        assertThat(CoordinatorRuntime.resolveAsyncFinalizeEnabled(empty, sysTrue::get, envFalse::get)).isTrue();

        Map<String, String> cliFalse = Map.of(
                "presumed-abort", "false",
                "async-finalize", "false");
        assertThat(CoordinatorRuntime.resolvePresumedAbortEnabled(cliFalse, sysTrue::get, envFalse::get)).isFalse();
        assertThat(CoordinatorRuntime.resolveAsyncFinalizeEnabled(cliFalse, sysTrue::get, envFalse::get)).isFalse();

        assertThatThrownBy(() -> CoordinatorRuntime.resolvePresumedAbortEnabled(
                Map.of("presumed-abort", "maybe"), empty::get, empty::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CoordinatorRuntime.resolveAsyncFinalizeEnabled(
                empty, Map.of("tiering.txn.async-finalize", "123")::get, empty::get))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. Presumed Abort + Async Finalize + S3 PITR 跨 Region 边界前滚重建（零格式破坏）
        Path archiveDir = dir.resolve("pitr-archive");
        String clusterId = "wave10e-pitr";
        Map<String, String> pitrOpts = Map.of(
                "pitr-enabled", "true",
                "pitr-cluster-id", clusterId,
                "pitr-backend", "local",
                "pitr-local-dir", archiveDir.toString());
        String keyR1 = keysForParity("pitr-pa-r1", 0, 1)[0];
        String keyR2 = keysForParity("pitr-pa-r2", 1, 1)[0];
        long targetTs;

        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(merge(pitrOpts, Map.of(
                "node-id", "meta-pitr-10e",
                "rpc-port", "0",
                "data-dir", dir.resolve("pitr-meta").toString())));
             ParticipantRuntime.RunningParticipant r1 = ParticipantRuntime.startServer(merge(pitrOpts, Map.of(
                     "node-id", "p1-pitr-10e",
                     "region-id", "r1",
                     "rpc-port", "0",
                     "data-dir", dir.resolve("pitr-r1").toString())));
             ParticipantRuntime.RunningParticipant r2 = ParticipantRuntime.startServer(merge(pitrOpts, Map.of(
                     "node-id", "p2-pitr-10e",
                     "region-id", "r2",
                     "rpc-port", "0",
                     "data-dir", dir.resolve("pitr-r2").toString())))) {
            CoordinatorRuntime.RuntimeCoordinator coordinator = CoordinatorRuntime.RuntimeCoordinator.start(
                    merge(pitrOpts, Map.of(
                            "node-id", "gw-pitr-10e",
                            "rpc-port", "0",
                            "metadata-node", "127.0.0.1",
                            "metadata-port", String.valueOf(meta.boundPort()),
                            "regions", "r1@127.0.0.1:" + r1.boundPort()
                                    + ",r2@127.0.0.1:" + r2.boundPort())));
            try {
                CoordinatorStorageEngine storage = new CoordinatorStorageEngine(coordinator);
                storage.checkpointAll();
                // 执行跨 Region 2PC（Presumed Abort + Async Finalize）
                storage.applyBatch(new BatchWriteRequest(List.of(
                        Mutation.put(bytes(keyR1), bytes("pa-val-1")),
                        Mutation.put(bytes(keyR2), bytes("pa-val-2")))));
                // 仅归档 Metadata 决策与 r1 CommitLog（模拟 r2 归档滞后，验证 PREPARE 决策足够支撑边界前滚）
                meta.decisionArchiver().flushAndArchiveNow();
                r1.participant().pitrFlush();
                targetTs = coordinator.oracle().nextTimestamp();
            } finally {
                coordinator.close();
            }
        }

        Path restoredDir = dir.resolve("restored");
        try (ArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            ClusterPitrRestorer restorer = new ClusterPitrRestorer(store);
            ClusterPitrRestorer.RestoreReport report = restorer.restore(
                    new ClusterPitrRestorer.RestoreRequest(clusterId, targetTs, restoredDir, Map.of(), true));
            assertThat(report.reconstructedTxns()).isGreaterThanOrEqualTo(1);
            assertThat(report.rejectedPartialTxns()).isZero();
            Map<String, byte[]> r1Data = loadSnapMap(restoredDir.resolve("r1").resolve("region-r1-checkpoint.snap"));
            Map<String, byte[]> r2Data = loadSnapMap(restoredDir.resolve("r2").resolve("region-r2-checkpoint.snap"));
            assertThat(r1Data.get(keyR1)).isEqualTo(bytes("pa-val-1"));
            assertThat(r2Data.get(keyR2)).isEqualTo(bytes("pa-val-2"));
        }
    }

    private static Map<String, byte[]> loadSnapMap(Path snapFile) throws IOException {
        ParticipantRuntime.LoadedSnapshot snap = ParticipantRuntime.readSnapshot(snapFile);
        Map<String, byte[]> map = new LinkedHashMap<>();
        for (Map.Entry<byte[], byte[]> e : snap.entries().entrySet()) {
            map.put(new String(e.getKey(), StandardCharsets.UTF_8), e.getValue());
        }
        return map;
    }

    private static String[] keysForParity(String prefix, int parity, int count) {
        String[] result = new String[count];
        int found = 0;
        for (int i = 0; found < count && i < 1_000_000; i++) {
            String candidate = prefix + "-" + i;
            if ((HashSlotRouter.slot(candidate.getBytes(StandardCharsets.UTF_8)) & 1) == parity) {
                result[found++] = candidate;
            }
        }
        if (found < count) {
            throw new IllegalStateException("unable to find enough keys for parity " + parity);
        }
        return result;
    }

    private static Map<String, String> merge(Map<String, String> base, Map<String, String> extra) {
        Map<String, String> out = new HashMap<>(base);
        out.putAll(extra);
        return out;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
