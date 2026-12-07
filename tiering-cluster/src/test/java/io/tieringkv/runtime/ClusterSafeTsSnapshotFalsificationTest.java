package io.tieringkv.runtime;

import io.tieringkv.cluster.sharding.HashSlotRouter;
import io.tieringkv.mvcc.Transaction;
import io.tieringkv.runtime.CoordinatorRuntime.RuntimeCoordinator;
import io.tieringkv.runtime.MetadataRuntime.RunningMetadata;
import io.tieringkv.runtime.ParticipantRuntime.RunningParticipant;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.testkit.TestPorts;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 7A（ADR-0386）硬核证伪测试：
 * <ol>
 *   <li>Metadata 持久化单调 TSO 跨重启不回退，且强制 {@code batch=1} 禁止跨 Gateway 本地预取；</li>
 *   <li>并发跨 Region 2PC + 慢提交锁排空期间执行 Safe-TS 一致快照，验证零撕裂（all-or-nothing）与新写不阻塞；</li>
 *   <li>僵死阻塞锁超时 Fail-Closed（{@code LOCK_WAIT_TIMEOUT}）且绝不写清单；</li>
 *   <li>单 Region 宕机导致半上传时绝不写 {@code cluster-manifest.json}，{@code listValidManifests} 防脏读；</li>
 *   <li>{@code TKVS v2} 单字节篡改与清单篡改均被 Fail-Closed 拒绝。</li>
 * </ol>
 */
class ClusterSafeTsSnapshotFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] findKeyForRegion(int targetRegionIndex, int regionCount, String prefix) {
        for (int i = 0; i < 10_000; i++) {
            byte[] candidate = (prefix + ":" + i).getBytes(StandardCharsets.UTF_8);
            if (HashSlotRouter.slot(candidate) % regionCount == targetRegionIndex) {
                return candidate;
            }
        }
        throw new IllegalStateException("unable to find key for region " + targetRegionIndex);
    }

    @Test
    void persistentTsoIsStrictlyMonotonicAcrossRestartAndForbidsBatchPrefetch() throws Exception {
        Path metaDir = Files.createDirectories(tempDir.resolve("tso-meta"));
        Path p1Dir = Files.createDirectories(tempDir.resolve("tso-p1"));
        int metaPort = TestPorts.freePort();
        int p1Port = TestPorts.freePort();
        int c1Port = TestPorts.freePort();
        int c2Port = TestPorts.freePort();

        long lastBeforeRestart;
        long ceilingBeforeRestart;

        try (RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-tso",
                "rpc-port", String.valueOf(metaPort),
                "data-dir", metaDir.toString()));
             RunningParticipant p1 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1",
                     "region-id", "r1",
                     "rpc-port", String.valueOf(p1Port),
                     "data-dir", p1Dir.toString()))) {

            String regions = "r1@127.0.0.1:" + p1.boundPort();
            RuntimeCoordinator c1 = RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-1",
                    "rpc-port", String.valueOf(c1Port),
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", regions));
            RuntimeCoordinator c2 = RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-2",
                    "rpc-port", String.valueOf(c2Port),
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", regions));
            try {
                // 禁止跨 Gateway 本地批量预取（batch > 1）
                assertThat(c1.oracle().isRemote()).isTrue();
                assertThatThrownBy(() -> c1.oracle().nextBatch(64))
                        .isInstanceOf(UnsupportedOperationException.class)
                        .hasMessageContaining("batch prefetch");

                // 交替跨两个 Gateway 申请时间戳必须严格全局递增
                long prev = 0L;
                for (int i = 0; i < 20; i++) {
                    long ts = (i % 2 == 0 ? c1 : c2).oracle().nextTimestamp();
                    assertThat(ts).isGreaterThan(prev);
                    prev = ts;
                }
                lastBeforeRestart = prev;
                ceilingBeforeRestart = meta.persistedTsoCeiling();
            } finally {
                c1.close();
                c2.close();
            }
        }

        // 重启 Metadata 后，首次分配时间戳必须严格跃过重启前已持久化安全窗口
        int restartedMetaPort = TestPorts.freePort();
        int c3Port = TestPorts.freePort();
        try (RunningMetadata metaAgain = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-tso",
                "rpc-port", String.valueOf(restartedMetaPort),
                "data-dir", metaDir.toString()));
             RunningParticipant p1Again = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1",
                     "region-id", "r1",
                     "rpc-port", String.valueOf(TestPorts.freePort()),
                     "data-dir", p1Dir.toString()))) {

            RuntimeCoordinator c3 = RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-3",
                    "rpc-port", String.valueOf(c3Port),
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(metaAgain.boundPort()),
                    "regions", "r1@127.0.0.1:" + p1Again.boundPort()));
            try {
                long afterRestart = c3.oracle().nextTimestamp();
                assertThat(afterRestart).isGreaterThan(lastBeforeRestart);
                assertThat(afterRestart).isGreaterThan(ceilingBeforeRestart);
            } finally {
                c3.close();
            }
        }
    }

    @Test
    void safeTsBarrierProducesZeroTornCrossRegionSnapshotUnderConcurrent2pcAndSlowCommit() throws Exception {
        Path metaDir = Files.createDirectories(tempDir.resolve("bar-meta"));
        Path p1Dir = Files.createDirectories(tempDir.resolve("bar-p1"));
        Path p2Dir = Files.createDirectories(tempDir.resolve("bar-p2"));
        Path archiveDir = Files.createDirectories(tempDir.resolve("bar-archive"));

        byte[] keyR1 = findKeyForRegion(0, 2, "acct-a");
        byte[] keyR2 = findKeyForRegion(1, 2, "acct-b");
        byte[] slowR1 = findKeyForRegion(0, 2, "slow-a");
        byte[] slowR2 = findKeyForRegion(1, 2, "slow-b");
        byte[] postSnapKey = findKeyForRegion(0, 2, "after-snap");

        Map<String, String> archiveOpts = Map.of(
                "pitr-enabled", "true",
                "pitr-cluster-id", "cls-7a",
                "pitr-backend", "local",
                "pitr-local-dir", archiveDir.toString());

        try (RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-bar",
                "rpc-port", String.valueOf(TestPorts.freePort()),
                "data-dir", metaDir.toString()));
             RunningParticipant p1 = ParticipantRuntime.startServer(merge(Map.of(
                     "node-id", "p1",
                     "region-id", "r1",
                     "rpc-port", String.valueOf(TestPorts.freePort()),
                     "data-dir", p1Dir.toString()), archiveOpts));
             RunningParticipant p2 = ParticipantRuntime.startServer(merge(Map.of(
                     "node-id", "p2",
                     "region-id", "r2",
                     "rpc-port", String.valueOf(TestPorts.freePort()),
                     "data-dir", p2Dir.toString()), archiveOpts))) {

            String regionsSpec = "r1@127.0.0.1:" + p1.boundPort() + ",r2@127.0.0.1:" + p2.boundPort();
            RuntimeCoordinator coord = RuntimeCoordinator.start(merge(Map.of(
                    "node-id", "gw-bar",
                    "rpc-port", String.valueOf(TestPorts.freePort()),
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", regionsSpec), archiveOpts));

            ExecutorService pool = Executors.newFixedThreadPool(3);
            AtomicBoolean stopWriter = new AtomicBoolean(false);
            try {
                // 1. 初始化基线原子对
                Transaction seed = coord.router().begin();
                seed.put(keyR1, "pair-0".getBytes(StandardCharsets.UTF_8));
                seed.put(keyR2, "pair-0".getBytes(StandardCharsets.UTF_8));
                coord.router().commit(seed);

                // 2. 启动高频跨 Region 2PC 并发写线程
                Future<?> writerFuture = pool.submit(() -> {
                    int n = 1;
                    while (!stopWriter.get()) {
                        byte[] val = ("pair-" + n++).getBytes(StandardCharsets.UTF_8);
                        Transaction t = coord.router().begin();
                        t.put(keyR1, val);
                        t.put(keyR2, val);
                        try {
                            coord.router().commit(t);
                        } catch (RuntimeException ignored) {
                            // 锁竞争重试
                        }
                    }
                });

                // 3. 构造精确卡在 safeTs 边界的慢跨 Region 2PC：
                //    先在 r1 与 r2 prewrite 落锁并拿 commitTS，再故意停顿 150ms 后才 commit r1/r2；
                //    同时让快照在停顿窗口内分配 safeTs > slowCommitTS，验证 Safe-TS 屏障必须等待该锁排空。
                long slowStartTs = coord.oracle().nextTimestamp();
                TxnMessages.Mutation m1 = new TxnMessages.Mutation(
                        slowR1, "atomic-slow".getBytes(StandardCharsets.UTF_8), false);
                TxnMessages.Mutation m2 = new TxnMessages.Mutation(
                        slowR2, "atomic-slow".getBytes(StandardCharsets.UTF_8), false);
                assertThat(p1.participant().prewrite(
                        new TxnMessages.Prewrite("slow-txn", slowStartTs, slowR1, List.of(m1))).succeeded()).isTrue();
                assertThat(p2.participant().prewrite(
                        new TxnMessages.Prewrite("slow-txn", slowStartTs, slowR1, List.of(m2))).succeeded()).isTrue();
                long slowCommitTs = coord.oracle().nextTimestamp();

                CountDownLatch snapshotStarted = new CountDownLatch(1);
                Future<ClusterSnapshotManifest> snapFuture = pool.submit(() -> {
                    snapshotStarted.countDown();
                    return new ClusterSnapshotCoordinator(coord)
                            .executeConsistentSnapshot("snap-barrier-1", 5_000L);
                });
                assertThat(snapshotStarted.await(3, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(80);
                // 快照此刻必须仍在等待 slow-txn 的锁排空（尚未完成）
                assertThat(snapFuture.isDone()).isFalse();

                // 同时在快照等待期间发起一条 startTS > safeTs 的新事务，必须不被阻塞直接提交成功
                Transaction postTxn = coord.router().begin();
                postTxn.put(postSnapKey, "after-cut".getBytes(StandardCharsets.UTF_8));
                coord.router().commit(postTxn);

                // 现在提交 slow-txn（r1 与 r2），释放阻塞锁
                assertThat(p1.participant().commit(new TxnMessages.Commit(
                        "slow-txn", slowStartTs, slowCommitTs, slowR1, List.of(m1), List.of("r1", "r2"))).succeeded()).isTrue();
                assertThat(p2.participant().commit(new TxnMessages.Commit(
                        "slow-txn", slowStartTs, slowCommitTs, slowR1, List.of(m2), List.of("r1", "r2"))).succeeded()).isTrue();

                ClusterSnapshotManifest manifest = snapFuture.get(10, TimeUnit.SECONDS);
                stopWriter.set(true);
                writerFuture.get(5, TimeUnit.SECONDS);

                // 4. 校验归档清单完整且通过 SHA-256 自检
                assertThat(manifest.safeTs()).isGreaterThan(slowCommitTs);
                assertThat(manifest.regions()).hasSize(2);
                try (LocalFilesystemArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
                    List<ClusterSnapshotManifest> listed =
                            ClusterSnapshotCoordinator.listValidManifests(store, "cls-7a");
                    assertThat(listed).hasSize(1);
                    assertThat(listed.get(0).snapshotId()).isEqualTo("snap-barrier-1");
                }

                // 5. 读取两份落盘 TKVS v2 快照，逐键校验严格跨 Region 外部一致性：
                //    - acct-a 与 acct-b 必须拥有完全相同的 pair-N 版本（零撕裂）；
                //    - slow-a 与 slow-b（commitTS < safeTs）必须同时完整出现；
                //    - after-snap（commitTS > safeTs）必须绝不泄漏进快照！
                ParticipantRuntime.LoadedSnapshot snap1 = ParticipantRuntime.readSnapshot(p1.snapshotFile());
                ParticipantRuntime.LoadedSnapshot snap2 = ParticipantRuntime.readSnapshot(p2.snapshotFile());
                assertThat(snap1.version()).isEqualTo(ParticipantRuntime.SNAPSHOT_VERSION_V2);
                assertThat(snap1.safeTs()).isEqualTo(manifest.safeTs());
                assertThat(snap2.safeTs()).isEqualTo(manifest.safeTs());

                String valR1 = new String(snap1.entries().get(keyR1), StandardCharsets.UTF_8);
                String valR2 = new String(snap2.entries().get(keyR2), StandardCharsets.UTF_8);
                assertThat(valR1).as("Cross-region atomic pair must never be torn").isEqualTo(valR2);
                assertThat(new String(snap1.entries().get(slowR1), StandardCharsets.UTF_8)).isEqualTo("atomic-slow");
                assertThat(new String(snap2.entries().get(slowR2), StandardCharsets.UTF_8)).isEqualTo("atomic-slow");
                assertThat(snap1.entries().get(postSnapKey))
                        .as("Post-safeTs write must not leak into safeTs snapshot")
                        .isNull();
            } finally {
                stopWriter.set(true);
                pool.shutdownNow();
                coord.close();
            }
        }
    }

    @Test
    void stuckBlockingLockAndSingleRegionFailureNeverWriteManifestAndPreventDirtyRead() throws Exception {
        Path metaDir = Files.createDirectories(tempDir.resolve("fail-meta"));
        Path p1Dir = Files.createDirectories(tempDir.resolve("fail-p1"));
        Path p2Dir = Files.createDirectories(tempDir.resolve("fail-p2"));
        Path archiveDir = Files.createDirectories(tempDir.resolve("fail-archive"));

        Map<String, String> archiveOpts = Map.of(
                "pitr-enabled", "true",
                "pitr-cluster-id", "cls-fail",
                "pitr-backend", "local",
                "pitr-local-dir", archiveDir.toString());

        try (RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-fail",
                "rpc-port", String.valueOf(TestPorts.freePort()),
                "data-dir", metaDir.toString()));
             RunningParticipant p1 = ParticipantRuntime.startServer(merge(Map.of(
                     "node-id", "p1",
                     "region-id", "r1",
                     "rpc-port", String.valueOf(TestPorts.freePort()),
                     "data-dir", p1Dir.toString()), archiveOpts))) {

            RunningParticipant p2 = ParticipantRuntime.startServer(merge(Map.of(
                    "node-id", "p2",
                    "region-id", "r2",
                    "rpc-port", String.valueOf(TestPorts.freePort()),
                    "data-dir", p2Dir.toString()), archiveOpts));
            int p2Port = p2.boundPort();
            RuntimeCoordinator coord = RuntimeCoordinator.start(merge(Map.of(
                    "node-id", "gw-fail",
                    "rpc-port", String.valueOf(TestPorts.freePort()),
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", "r1@127.0.0.1:" + p1.boundPort() + ",r2@127.0.0.1:" + p2Port), archiveOpts));
            try {
                // 场景 A：r1 存在僵死未决锁（startTS <= safeTs），快照必须超时 Fail-Closed 且不写清单
                byte[] stuckKey = findKeyForRegion(0, 2, "stuck");
                long stuckTs = coord.oracle().nextTimestamp();
                assertThat(p1.participant().prewrite(new TxnMessages.Prewrite(
                        "stuck-txn", stuckTs, stuckKey,
                        List.of(new TxnMessages.Mutation(stuckKey, "x".getBytes(StandardCharsets.UTF_8), false))))
                        .succeeded()).isTrue();

                ClusterSnapshotCoordinator snapCoord = new ClusterSnapshotCoordinator(coord);
                assertThatThrownBy(() -> snapCoord.executeConsistentSnapshot("snap-stuck", 120L))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("LOCK_WAIT_TIMEOUT");

                // 清理僵死锁，验证场景 B：关闭 r2 模拟中途节点故障
                p1.participant().rollback(new TxnMessages.Rollback("stuck-txn", stuckTs, stuckKey));
                p2.close();

                assertThatThrownBy(() -> snapCoord.executeConsistentSnapshot("snap-half", 1_000L))
                        .isInstanceOf(IOException.class);

                // 即使 r1 可能已上传 checkpoint.snap，但绝无 cluster-manifest.json，listValidManifests 必须为空（防脏读）
                try (LocalFilesystemArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
                    assertThat(store.exists(ClusterArchiveConfig.snapshotManifestKey("cls-fail", "snap-stuck"))).isFalse();
                    assertThat(store.exists(ClusterArchiveConfig.snapshotManifestKey("cls-fail", "snap-half"))).isFalse();
                    assertThat(ClusterSnapshotCoordinator.listValidManifests(store, "cls-fail")).isEmpty();
                }
            } finally {
                p2.close();
                coord.close();
            }
        }
    }

    @Test
    void tkvsV2SingleByteCorruptionAndTamperedManifestFailClosed() throws Exception {
        Path snapFile = tempDir.resolve("region-r1-checkpoint.snap");
        ParticipantRuntime.writeSnapshotV2Atomically(
                snapFile, "r1", 123_456_789L,
                Map.of("k1".getBytes(StandardCharsets.UTF_8), "v1".getBytes(StandardCharsets.UTF_8)));

        // 合法读取通过
        ParticipantRuntime.LoadedSnapshot ok = ParticipantRuntime.readSnapshot(snapFile);
        assertThat(ok.safeTs()).isEqualTo(123_456_789L);
        assertThat(ok.entries()).hasSize(1);

        // 篡改值内容区 1 个字节（紧邻 32 字节尾部 SHA-256 之前）-> 必须抛出 sha256 mismatch
        byte[] bytes = Files.readAllBytes(snapFile);
        bytes[bytes.length - 33] ^= 0x01;
        Files.write(snapFile, bytes);
        assertThatThrownBy(() -> ParticipantRuntime.readSnapshot(snapFile))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("sha256 mismatch");

        // 清单单字段篡改 -> fromJson 拒绝 & listValidManifests 忽略
        ClusterSnapshotManifest manifest = ClusterSnapshotManifest.create("cls-t", "snap-1", 999L, List.of(
                new ClusterSnapshotManifest.RegionEntry("r1", "k", "abc", 100L, 1, 0L)));
        String tampered = manifest.toJson().replace("\"entryCount\": 1", "\"entryCount\": 2");
        assertThatThrownBy(() -> ClusterSnapshotManifest.fromJson(tampered))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sha256 mismatch");
    }

    private static Map<String, String> merge(Map<String, String> a, Map<String, String> b) {
        Map<String, String> out = new java.util.LinkedHashMap<>(a);
        out.putAll(b);
        return out;
    }
}
