package io.tieringkv.runtime;

import io.tieringkv.cluster.raft.LogEntry;
import io.tieringkv.cluster.raft.log.Durability;
import io.tieringkv.cluster.raft.log.FileRaftLog;
import io.tieringkv.cluster.raft.log.LogSegment;
import io.tieringkv.mvcc.LockTable;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.PrewriteExecutor;
import io.tieringkv.mvcc.SafePoint;
import io.tieringkv.mvcc.Transaction;
import io.tieringkv.mvcc.WriteType;
import io.tieringkv.mvcc.gc.BatchGcExecutor;
import io.tieringkv.mvcc.gc.GcConfig;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.transaction.lifecycle.TransactionLifecycleManager;
import io.tieringkv.transaction.lifecycle.TxnLifecycleState;
import io.tieringkv.transaction.metadata.TransactionMetadataState;
import io.tieringkv.transaction.metadata.TxnMetaCommand;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.participant.TransactionParticipant;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
