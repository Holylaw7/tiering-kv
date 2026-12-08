package io.tieringkv.runtime;

import io.tieringkv.cluster.sharding.HashSlotRouter;
import io.tieringkv.mvcc.LockTable;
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
import io.tieringkv.transaction.participant.TransactionParticipant;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 10B（ADR-0395）全链路证伪测试：
 * <ol>
 *   <li>并发单 Region 1PC × 跨 Region 2PC 同键严格互斥（0 脏写、0 死锁、0 残留锁）；</li>
 *   <li>1PC × 连续 50 次 Safe-TS BGSAVE 极限竞态 + 离线 {@link ClusterPitrRestorer} 100% 零丢数；</li>
 *   <li>Dekker 栅栏 {@code STALE_TS_RETRY} 重试成功 + 最多 3 次有界失败（杜绝无限自旋）；</li>
 *   <li>1PC 与 2PC 同步 WAL-before-Apply：落盘 {@code IOException/ENOSPC} 时内存 MVCC 零幽灵读；</li>
 *   <li>Gateway {@code InFlightTsoBatcher} 高并发严格单调且零本地预取；</li>
 *   <li>一键回退开关 {@code tiering.txn.one-phase-commit} 三级解析与 1PC/2PC 路由精确切换。</li>
 * </ol>
 */
class Wave10BOnePhaseCommitTest {

    @Test
    void concurrent1pcAndCrossRegion2pcMutexNoDirtyWriteOrDeadlock(@TempDir Path dir) throws Exception {
        MemTable mem1 = MemTable.create();
        MemTable mem2 = MemTable.create();
        MvccStorageEngine e1 = new MvccStorageEngine(mem1);
        MvccStorageEngine e2 = new MvccStorageEngine(mem2);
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

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try (TransactionMetadataService meta = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), dir.resolve("meta.log"))) {
            TimestampOracle oracle = new TimestampOracle();
            DistributedTxnRouter router = new DistributedTxnRouter(
                    oracle, k -> k.key()[0] == 'a' ? c1 : c2,
                    List.of(c1, c2), meta, new TransactionMetricsRegistry());

            AtomicInteger ok1pc = new AtomicInteger();
            AtomicInteger ok2pc = new AtomicInteger();
            AtomicReference<Throwable> unexpected = new AtomicReference<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();

            // 4 个线程并发执行单 Region 1PC（多键倒序/正序混合，检验防 ABBA 死锁）
            for (int t = 0; t < 4; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 150; i++) {
                            byte[] kA = bytes("a" + (i % 6));
                            byte[] kB = bytes("a" + ((i + 3) % 6));
                            List<TxnMessages.Mutation> batch = (tid & 1) == 0
                                    ? List.of(new TxnMessages.Mutation(kA, bytes("1pc-" + tid + "-" + i), false),
                                    new TxnMessages.Mutation(kB, bytes("1pc-" + tid + "-" + i), false))
                                    : List.of(new TxnMessages.Mutation(kB, bytes("1pc-" + tid + "-" + i), false),
                                    new TxnMessages.Mutation(kA, bytes("1pc-" + tid + "-" + i), false));
                            try {
                                router.commitSingleRegion1pc(c1, batch);
                                ok1pc.incrementAndGet();
                            } catch (TxnRpcException expectedConflict) {
                                // 并发同键写锁/写写冲突属预期行为
                            }
                        }
                    } catch (Throwable ex) {
                        unexpected.compareAndSet(null, ex);
                    }
                }));
            }

            // 4 个线程并发执行跨 r1+r2 的完整 2PC，竞争同一批 a0..a5 键
            for (int t = 0; t < 4; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 100; i++) {
                            Transaction txn = router.begin();
                            txn.put(bytes("a" + (i % 6)), bytes("2pc-" + tid + "-" + i));
                            txn.put(bytes("b" + (i % 6)), bytes("2pc-" + tid + "-" + i));
                            try {
                                router.commit(txn);
                                ok2pc.incrementAndGet();
                            } catch (TxnRpcException expectedConflict) {
                                // 并发同键冲突属预期行为
                            }
                        }
                    } catch (Throwable ex) {
                        unexpected.compareAndSet(null, ex);
                    }
                }));
            }

            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            assertThat(unexpected.get()).isNull();
            assertThat(ok1pc.get()).isGreaterThan(50);
            assertThat(ok2pc.get()).isGreaterThan(20);
            // 严禁残留任何活跃锁
            assertThat(l1.size()).isZero();
            assertThat(l2.size()).isZero();
            for (int i = 0; i < 6; i++) {
                assertThat(e1.latestValue(bytes("a" + i))).isNotNull();
            }
        } finally {
            pool.shutdownNow();
            mem1.close();
            mem2.close();
        }
    }

    @Test
    void onePhaseVs50ConsecutiveSafeTsCheckpointsAndPitrZeroLostWrites(@TempDir Path tmp) throws Exception {
        Path archiveDir = tmp.resolve("archive");
        String clusterId = "wave10b-dekker-pitr";
        Map<String, String> pitrOpts = Map.of(
                "pitr-enabled", "true",
                "pitr-cluster-id", clusterId,
                "pitr-backend", "local",
                "pitr-local-dir", archiveDir.toString());

        Map<String, String> ackedWrites = new ConcurrentHashMap<>();
        long targetTs;

        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(merge(pitrOpts, Map.of(
                "node-id", "meta-dekker",
                "rpc-port", "0",
                "data-dir", tmp.resolve("meta").toString())));
             ParticipantRuntime.RunningParticipant r1 = ParticipantRuntime.startServer(merge(pitrOpts, Map.of(
                     "node-id", "p1-dekker",
                     "region-id", "r1",
                     "rpc-port", "0",
                     "data-dir", tmp.resolve("r1").toString())));
             ParticipantRuntime.RunningParticipant r2 = ParticipantRuntime.startServer(merge(pitrOpts, Map.of(
                     "node-id", "p2-dekker",
                     "region-id", "r2",
                     "rpc-port", "0",
                     "data-dir", tmp.resolve("r2").toString())))) {
            CoordinatorRuntime.RuntimeCoordinator coordinator = CoordinatorRuntime.RuntimeCoordinator.start(
                    merge(pitrOpts, Map.of(
                            "node-id", "gw-dekker",
                            "rpc-port", "0",
                            "metadata-node", "127.0.0.1",
                            "metadata-port", String.valueOf(meta.boundPort()),
                            "regions", "r1@127.0.0.1:" + r1.boundPort()
                                    + ",r2@127.0.0.1:" + r2.boundPort())));
            try {
                CoordinatorStorageEngine storage = new CoordinatorStorageEngine(coordinator);
                assertThat(coordinator.onePhaseCommitEnabled()).isTrue();

                // 先落基线写并完成首轮快照
                storage.put(bytes("seed-0"), bytes("seed-val"));
                ackedWrites.put("seed-0", "seed-val");
                storage.checkpointAll();

                AtomicBoolean stopWriters = new AtomicBoolean(false);
                AtomicReference<Throwable> writerFailure = new AtomicReference<>();
                ExecutorService writers = Executors.newFixedThreadPool(4);
                List<Future<?>> writerFutures = new ArrayList<>();
                for (int w = 0; w < 4; w++) {
                    final int wid = w;
                    writerFutures.add(writers.submit(() -> {
                        int seq = 0;
                        while (!stopWriters.get()) {
                            String key = "dekker-w" + wid + "-" + (seq++);
                            String val = "val-" + wid + "-" + seq;
                            try {
                                storage.put(bytes(key), bytes(val));
                                ackedWrites.put(key, val);
                            } catch (Throwable ex) {
                                writerFailure.compareAndSet(null, ex);
                                break;
                            }
                        }
                    }));
                }

                // 并发连续执行 50 次 Safe-TS 一致快照，制造极限 1PC × Safe-TS 竞态窗口
                for (int i = 0; i < 50; i++) {
                    storage.checkpointAll();
                }

                stopWriters.set(true);
                for (Future<?> f : writerFutures) {
                    f.get(30, TimeUnit.SECONDS);
                }
                writers.shutdownNow();
                assertThat(writerFailure.get()).isNull();
                assertThat(ackedWrites.size()).isGreaterThan(50);
                // 确认所有单键写确实走了 1PC（绕过 MetadataService）
                assertThat(meta.service().state().size()).isZero();
                assertThat(r1.participant().maxCheckpointSafeTs()).isGreaterThan(0L);
                assertThat(r2.participant().maxCheckpointSafeTs()).isGreaterThan(0L);

                // 封口归档并锚定最终 targetTs
                assertThat(coordinator.flushPitrArchives()).startsWith("OK ");
                targetTs = coordinator.oracle().nextTimestamp();
            } finally {
                coordinator.close();
            }
        }

        // 离线 PITR 恢复并逐键核验：所有已确认 1PC 写必须 100% 完整存活，0 丢数！
        Path restoredRoot = tmp.resolve("restored");
        try (ArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            ClusterPitrRestorer restorer = new ClusterPitrRestorer(store);
            ClusterPitrRestorer.RestoreReport report = restorer.restore(
                    new ClusterPitrRestorer.RestoreRequest(
                            clusterId, targetTs, restoredRoot, Map.of(), false));
            assertThat(report.rejectedPartialTxns()).isZero();
        }
        Map<String, String> restoredAll = new LinkedHashMap<>();
        for (String regionId : List.of("r1", "r2")) {
            ParticipantRuntime.LoadedSnapshot snap = ParticipantRuntime.readSnapshot(
                    ParticipantRuntime.snapshotPath(restoredRoot.resolve(regionId), regionId));
            for (Map.Entry<byte[], byte[]> entry : snap.entries().entrySet()) {
                restoredAll.put(
                        new String(entry.getKey(), StandardCharsets.UTF_8),
                        new String(entry.getValue(), StandardCharsets.UTF_8));
            }
        }
        assertThat(restoredAll).containsExactlyInAnyOrderEntriesOf(ackedWrites);
    }

    @Test
    void staleTsRetrySucceedsOnFreshTsAndCapsAtMax3Retries() {
        MemTable mem = MemTable.create();
        try {
            MvccStorageEngine engine = new MvccStorageEngine(mem);
            LockTable locks = new LockTable();
            TransactionParticipant participant = new TransactionParticipant("r1", engine, locks, 60_000);
            // 通过 checkpoint(safeTs=500) 推进 Dekker 栅栏
            assertThat(participant.checkpoint(
                    new TxnMessages.CheckpointRequest("s1", 500L, 1_000L, false)).succeeded()).isTrue();
            assertThat(participant.maxCheckpointSafeTs()).isEqualTo(500L);

            RegionTxnClient client = new RegionTxnClient("r1",
                    new TxnParticipantClient("n1", "r1", new LocalTxnTransport(participant)),
                    k -> true);

            // 1. 前 2 次返回过期 ts (100, 200) → 触发 STALE_TS_RETRY；第 3 次返回 600 > 500 → 成功
            long[] seq = {100L, 200L, 600L};
            AtomicInteger calls = new AtomicInteger();
            TimestampOracle recoveringOracle = TimestampOracle.remote(() -> seq[calls.getAndIncrement()]);
            DistributedTxnRouter router = new DistributedTxnRouter(
                    recoveringOracle, k -> client, List.of(client), null, null);
            router.commitSingleRegion1pc(client,
                    List.of(new TxnMessages.Mutation(bytes("dekker-ok"), bytes("v600"), false)));
            assertThat(calls.get()).isEqualTo(3);
            assertThat(engine.latestValue(bytes("dekker-ok"))).isEqualTo(bytes("v600"));
            assertThat(locks.size()).isZero();

            // 2. 持续返回过期 ts <= 500 → 最多重试 MAX_STALE_TS_RETRIES(3) 次（总计 4 次尝试）后明确报错
            AtomicInteger stuckCalls = new AtomicInteger();
            TimestampOracle stuckOracle = TimestampOracle.remote(() -> 300L + stuckCalls.incrementAndGet());
            DistributedTxnRouter stuckRouter = new DistributedTxnRouter(
                    stuckOracle, k -> client, List.of(client), null, null);
            assertThatThrownBy(() -> stuckRouter.commitSingleRegion1pc(client,
                    List.of(new TxnMessages.Mutation(bytes("dekker-fail"), bytes("v-fail"), false))))
                    .isInstanceOf(TxnRpcException.class)
                    .hasMessageContaining("STALE_TS_RETRY");
            assertThat(stuckCalls.get()).isEqualTo(DistributedTxnRouter.MAX_STALE_TS_RETRIES + 1);
            assertThat(engine.latestValue(bytes("dekker-fail"))).isNull();
            assertThat(locks.size()).isZero();
        } finally {
            mem.close();
        }
    }

    @Test
    void walBeforeApplyPreventsPhantomReadsOnIoExceptionFor1pcAnd2pc() {
        MemTable mem = MemTable.create();
        try {
            MvccStorageEngine engine = new MvccStorageEngine(mem);
            LockTable locks = new LockTable();
            TransactionParticipant.CommitLogListener failingWal =
                    (txnId, startTS, commitTS, involvedRegions, mutations) -> {
                        throw new IOException("ENOSPC: simulated disk full");
                    };
            TransactionParticipant participant = new TransactionParticipant(
                    "r1", engine, locks, 60_000, null, null, null, failingWal, null);

            // 1. 1PC 落盘失败 → 返回 ERROR、MVCC 零幽灵读、锁彻底释放
            TxnMessages.Response res1pc = participant.commit1pc(new TxnMessages.Commit1Pc(
                    "fail-1pc", 100L, 0L,
                    List.of(new TxnMessages.Mutation(bytes("k-1pc"), bytes("phantom"), false))));
            assertThat(res1pc.status()).isEqualTo(TxnMessages.Status.ERROR);
            assertThat(engine.latestValue(bytes("k-1pc"))).isNull();
            assertThat(locks.size()).isZero();
            assertThat(participant.state("fail-1pc")).isNull();

            // 2. 2PC commitLocked 落盘失败 → 同样严格 WAL-before-Apply，MVCC 零幽灵读
            List<TxnMessages.Mutation> m2pc = List.of(
                    new TxnMessages.Mutation(bytes("k-2pc"), bytes("phantom2"), false));
            assertThat(participant.prewrite(
                    new TxnMessages.Prewrite("fail-2pc", 200L, bytes("k-2pc"), m2pc)).succeeded()).isTrue();
            TxnMessages.Response res2pc = participant.commit(
                    new TxnMessages.Commit("fail-2pc", 200L, 201L, bytes("k-2pc"), m2pc, List.of("r1")));
            assertThat(res2pc.status()).isEqualTo(TxnMessages.Status.ERROR);
            assertThat(engine.latestValue(bytes("k-2pc"))).isNull();
            // 锁仍保留供恢复重试，不提前释放
            assertThat(locks.check(bytes("k-2pc"))).isNotNull();
            assertThat(participant.state("fail-2pc")).isEqualTo(TxnMessages.ParticipantState.LOCKED);
        } finally {
            mem.close();
        }
    }

    @Test
    void inFlightTsoBatcherStrictlyMonotonicWithZeroPrefetch(@TempDir Path dir) throws Exception {
        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-tso",
                "rpc-port", "0",
                "data-dir", dir.resolve("meta").toString()))) {
            CoordinatorRuntime.RuntimeCoordinator coordinator = CoordinatorRuntime.RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-tso",
                    "rpc-port", "0",
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", "r1@127.0.0.1:" + meta.boundPort()));
            ExecutorService pool = Executors.newFixedThreadPool(32);
            try {
                int threads = 32;
                int perThread = 50;
                int total = threads * perThread;
                Set<Long> seen = ConcurrentHashMap.newKeySet(total);
                AtomicLong maxSeen = new AtomicLong();
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> futures = new ArrayList<>(threads);
                for (int t = 0; t < threads; t++) {
                    futures.add(pool.submit(() -> {
                        try {
                            start.await();
                            long prev = 0L;
                            for (int i = 0; i < perThread; i++) {
                                long ts = coordinator.oracle().nextTimestamp();
                                assertThat(ts).isGreaterThan(prev);
                                prev = ts;
                                assertThat(seen.add(ts)).isTrue();
                                maxSeen.accumulateAndGet(ts, Math::max);
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }));
                }
                start.countDown();
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
                assertThat(seen).hasSize(total);
                // 零本地预取断言：服务端最后分配时间戳必须精确等于客户端拿到的最大值
                assertThat(meta.lastAllocatedTs()).isEqualTo(maxSeen.get());
            } finally {
                pool.shutdownNow();
                coordinator.close();
            }
        }
    }

    @Test
    void onePhaseKillSwitchControlsFastPathAndPreservesCrossRegion2pc(@TempDir Path dir) throws Exception {
        // 1. 校验三级配置优先级：CLI > ENV > System Property > default(true)
        assertThat(CoordinatorRuntime.resolveOnePhaseCommitEnabled(Map.of(), k -> null, k -> null)).isTrue();
        assertThat(CoordinatorRuntime.resolveOnePhaseCommitEnabled(Map.of(), k -> null, k -> "false")).isFalse();
        assertThat(CoordinatorRuntime.resolveOnePhaseCommitEnabled(Map.of(), k -> "true", k -> "false")).isTrue();
        assertThat(CoordinatorRuntime.resolveOnePhaseCommitEnabled(
                Map.of("one-phase-commit", "false"), k -> "true", k -> "true")).isFalse();

        // 2. 真实运行时检验：开启时单 Region 写绕过 Metadata、跨 Region 批写仍走 2PC；关闭时全部回落 2PC
        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-sw",
                "rpc-port", "0",
                "data-dir", dir.resolve("meta").toString()));
             ParticipantRuntime.RunningParticipant r1 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1-sw",
                     "region-id", "r1",
                     "rpc-port", "0",
                     "data-dir", dir.resolve("r1").toString()));
             ParticipantRuntime.RunningParticipant r2 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p2-sw",
                     "region-id", "r2",
                     "rpc-port", "0",
                     "data-dir", dir.resolve("r2").toString()))) {
            String regions = "r1@127.0.0.1:" + r1.boundPort() + ",r2@127.0.0.1:" + r2.boundPort();
            byte[] kR1 = bytes(findKeyForRegion(0, "sw-r1"));
            byte[] kR1b = bytes(findKeyForRegion(0, "sw-r1b"));
            byte[] kR2 = bytes(findKeyForRegion(1, "sw-r2"));

            // 开启 1PC（默认）
            CoordinatorRuntime.RuntimeCoordinator cOn = CoordinatorRuntime.RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-on",
                    "rpc-port", "0",
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", regions));
            try {
                CoordinatorStorageEngine sOn = new CoordinatorStorageEngine(cOn);
                sOn.put(kR1, bytes("v1"));
                // 同 Region 多键批写也走 1PC
                sOn.applyBatch(new BatchWriteRequest(List.of(
                        Mutation.put(kR1, bytes("v1-b")),
                        Mutation.put(kR1b, bytes("v1b")))));
                assertThat(sOn.get(kR1)).isEqualTo(bytes("v1-b"));
                assertThat(sOn.get(kR1b)).isEqualTo(bytes("v1b"));
                assertThat(meta.service().state().size()).isZero();

                // 跨 Region 批写必须自动走完整 2PC（写 Metadata）
                sOn.applyBatch(new BatchWriteRequest(List.of(
                        Mutation.put(kR1, bytes("v-cross-1")),
                        Mutation.put(kR2, bytes("v-cross-2")))));
                assertThat(meta.service().state().size()).isEqualTo(1);
                assertThat(sOn.get(kR2)).isEqualTo(bytes("v-cross-2"));
            } finally {
                cOn.close();
            }

            // 关闭 1PC 一键回退开关：单键 PUT 自动回落完整 2PC（写 Metadata）
            CoordinatorRuntime.RuntimeCoordinator cOff = CoordinatorRuntime.RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-off",
                    "rpc-port", "0",
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", regions,
                    "one-phase-commit", "false"));
            try {
                assertThat(cOff.onePhaseCommitEnabled()).isFalse();
                CoordinatorStorageEngine sOff = new CoordinatorStorageEngine(cOff);
                sOff.put(kR1, bytes("v-fallback-2pc"));
                assertThat(sOff.get(kR1)).isEqualTo(bytes("v-fallback-2pc"));
                assertThat(meta.service().state().size()).isEqualTo(2);
            } finally {
                cOff.close();
            }
        }
    }

    private static String findKeyForRegion(int targetMod, String prefix) {
        for (int i = 0; i < 10_000; i++) {
            String k = prefix + "-" + i;
            if ((HashSlotRouter.slot(bytes(k)) & 1) == targetMod) {
                return k;
            }
        }
        throw new IllegalStateException("no key found for region " + targetMod);
    }

    private static Map<String, String> merge(Map<String, String> a, Map<String, String> b) {
        Map<String, String> m = new LinkedHashMap<>(a);
        m.putAll(b);
        return Collections.unmodifiableMap(m);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
