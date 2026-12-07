package io.tieringkv.runtime;

import io.tieringkv.cluster.sharding.HashSlotRouter;
import io.tieringkv.mvcc.Transaction;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wave 7B 证伪测试（ADR-0387）：
 * <ol>
 *   <li>完整端到端分布式 PITR：Metadata + 2 Region + Gateway（RESP {@code BGSAVE}/{@code CLUSTER.TSO}/{@code CLUSTER.PITR.FLUSH}/{@code INFO pitr}）
 *       → 灾前增量跨 Region 2PC → 灾难误删/污染 → 离线 PITR 恢复 → 洁净集群冷启动 → 100% 精确状态校验；</li>
 *   <li>跨 Region 2PC 边界裁决：有 Metadata 权威决策时前滚补全缺失 Region，无权威决策时 Fail-Closed 全集群排除；</li>
 *   <li>比特级幂等性、非空目录 Fail-Closed 门禁与 ext4 {@code lost+found} 兼容；</li>
 *   <li>归档 {@code .clog}/{@code .snap} 单字节损坏 Fail-Closed 与 CLI 明文密钥红线；</li>
 *   <li>Participant 崩溃重启后本地 {@code RegionCommitLog} 自动重放（消除快照后丢数）。</li>
 * </ol>
 */
class ClusterPitrAdjudicationAndIdempotencyTest {

    @Test
    void endToEndClusterPitrRestoresExactPreDisasterCrossRegionState(@TempDir Path tmp) throws Exception {
        Path archiveDir = tmp.resolve("archive");
        String clusterId = "pitr-e2e";
        Map<String, String> pitrOpts = Map.of(
                "pitr-enabled", "true",
                "pitr-cluster-id", clusterId,
                "pitr-backend", "local",
                "pitr-local-dir", archiveDir.toString());

        Map<String, String> expectedAtTGood = new LinkedHashMap<>();
        long tGood;

        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(merge(pitrOpts, Map.of(
                "node-id", "meta-1",
                "rpc-port", "0",
                "data-dir", tmp.resolve("meta").toString())));
             ParticipantRuntime.RunningParticipant r1 = ParticipantRuntime.startServer(merge(pitrOpts, Map.of(
                     "node-id", "p1",
                     "region-id", "r1",
                     "rpc-port", "0",
                     "data-dir", tmp.resolve("r1").toString())));
             ParticipantRuntime.RunningParticipant r2 = ParticipantRuntime.startServer(merge(pitrOpts, Map.of(
                     "node-id", "p2",
                     "region-id", "r2",
                     "rpc-port", "0",
                     "data-dir", tmp.resolve("r2").toString())))) {
            String regionsSpec = "r1@127.0.0.1:" + r1.boundPort() + ",r2@127.0.0.1:" + r2.boundPort();
            CoordinatorRuntime.RuntimeCoordinator coordinator = CoordinatorRuntime.RuntimeCoordinator.start(
                    merge(pitrOpts, Map.of(
                            "node-id", "gw-1",
                            "rpc-port", "0",
                            "metadata-node", "127.0.0.1",
                            "metadata-port", String.valueOf(meta.boundPort()),
                            "regions", regionsSpec)));
            try (GatewayRuntime.RunningGateway gw = GatewayRuntime.startServer(coordinator, 0, null)) {
                int port = gw.port();

                // 校验 INFO pitr 观测字段
                String infoPitr = sendResp(port, "INFO", "pitr");
                assertTrue(infoPitr.contains("cluster_pitr_enabled:1"), infoPitr);
                assertTrue(infoPitr.contains("cluster_pitr_backend:local"), infoPitr);
                assertTrue(infoPitr.contains("cluster_pitr_cluster_id:" + clusterId), infoPitr);

                // Batch 1: 跨 r1 & r2 基线写入（包含跨 Region MSET）
                List<String> r1Keys = findKeysForRegion(0, 2, "b1", 4);
                List<String> r2Keys = findKeysForRegion(1, 2, "b1", 4);
                for (int i = 0; i < r1Keys.size(); i++) {
                    assertEquals("OK", sendResp(port, "SET", r1Keys.get(i), "v1-r1-" + i));
                    expectedAtTGood.put(r1Keys.get(i), "v1-r1-" + i);
                }
                for (int i = 0; i < r2Keys.size(); i++) {
                    assertEquals("OK", sendResp(port, "SET", r2Keys.get(i), "v1-r2-" + i));
                    expectedAtTGood.put(r2Keys.get(i), "v1-r2-" + i);
                }
                String msetR1 = findKeysForRegion(0, 2, "mset1", 1).get(0);
                String msetR2 = findKeysForRegion(1, 2, "mset1", 1).get(0);
                assertEquals("OK", sendResp(port, "MSET", msetR1, "cross-1a", msetR2, "cross-1b"));
                expectedAtTGood.put(msetR1, "cross-1a");
                expectedAtTGood.put(msetR2, "cross-1b");

                // 触发一致性 BGSAVE 并等待 cluster-manifest.json 落入归档
                String bgResp = sendResp(port, "BGSAVE");
                assertTrue(bgResp.contains("Background saving started"), bgResp);
                waitForValidManifest(archiveDir, clusterId, 1);

                // Batch 2: 快照后的增量写入、覆写与跨 Region 2PC MSET
                List<String> incR1 = findKeysForRegion(0, 2, "b2", 3);
                List<String> incR2 = findKeysForRegion(1, 2, "b2", 3);
                for (int i = 0; i < incR1.size(); i++) {
                    assertEquals("OK", sendResp(port, "SET", incR1.get(i), "v2-r1-" + i));
                    expectedAtTGood.put(incR1.get(i), "v2-r1-" + i);
                }
                for (int i = 0; i < incR2.size(); i++) {
                    assertEquals("OK", sendResp(port, "SET", incR2.get(i), "v2-r2-" + i));
                    expectedAtTGood.put(incR2.get(i), "v2-r2-" + i);
                }
                // 覆写 Batch 1 中的键并跨 Region 原子提交
                assertEquals("OK", sendResp(port, "MSET",
                        r1Keys.get(0), "v2-updated-r1",
                        r2Keys.get(0), "v2-updated-r2"));
                expectedAtTGood.put(r1Keys.get(0), "v2-updated-r1");
                expectedAtTGood.put(r2Keys.get(0), "v2-updated-r2");

                // 强制封口归档并通过 CLUSTER.TSO 锚定灾前精确时间戳 T_good
                String flush1 = sendResp(port, "CLUSTER.PITR.FLUSH");
                assertTrue(flush1.startsWith("OK "), flush1);
                tGood = Long.parseLong(sendResp(port, "CLUSTER.TSO"));
                assertTrue(tGood > 0L);

                // 注入灾难：误删 + 脏覆盖 + 灾后脏键
                sendResp(port, "DEL", r1Keys.get(1));
                sendResp(port, "DEL", r2Keys.get(1));
                sendResp(port, "DEL", incR1.get(0));
                sendResp(port, "SET", r1Keys.get(0), "CORRUPTED");
                sendResp(port, "SET", msetR2, "CORRUPTED");
                String poisonKey = findKeysForRegion(0, 2, "poison", 1).get(0);
                sendResp(port, "SET", poisonKey, "after-disaster");
                assertEquals("CORRUPTED", sendResp(port, "GET", r1Keys.get(0)));
                assertEquals("after-disaster", sendResp(port, "GET", poisonKey));

                // 再次 FLUSH 确保灾后提交日志也已进入归档（验证 Restorer 严格截断 commitTS > tGood）
                String flush2 = sendResp(port, "CLUSTER.PITR.FLUSH");
                assertTrue(flush2.startsWith("OK "), flush2);
            }
        }

        // 执行离线洁净 PITR 恢复到 tGood
        Path restoredRoot = tmp.resolve("restored-cluster");
        ClusterPitrRestorer.RestoreReport report;
        try (ArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            ClusterPitrRestorer restorer = new ClusterPitrRestorer(store);
            report = restorer.restore(new ClusterPitrRestorer.RestoreRequest(
                    clusterId, tGood, restoredRoot, Map.of(), false));
        }
        assertTrue(report.appliedTxns() >= 7, "expected incremental txns replayed: " + report);
        assertEquals(0, report.rejectedPartialTxns());
        assertEquals(2, report.regions().size());
        assertTrue(Files.isRegularFile(restoredRoot.resolve("restore-receipt.json")));

        // 用恢复出的洁净快照目录冷启动一套全新集群并逐键验证 100% 精确状态
        try (MetadataRuntime.RunningMetadata meta2 = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-restored",
                "rpc-port", "0",
                "data-dir", tmp.resolve("meta-restored").toString()));
             ParticipantRuntime.RunningParticipant r1New = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1-restored",
                     "region-id", "r1",
                     "rpc-port", "0",
                     "data-dir", restoredRoot.resolve("r1").toString()));
             ParticipantRuntime.RunningParticipant r2New = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p2-restored",
                     "region-id", "r2",
                     "rpc-port", "0",
                     "data-dir", restoredRoot.resolve("r2").toString()))) {
            String regionsSpec = "r1@127.0.0.1:" + r1New.boundPort() + ",r2@127.0.0.1:" + r2New.boundPort();
            CoordinatorRuntime.RuntimeCoordinator coord2 = CoordinatorRuntime.RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-restored",
                    "rpc-port", "0",
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta2.boundPort()),
                    "regions", regionsSpec));
            try (GatewayRuntime.RunningGateway gw2 = GatewayRuntime.startServer(coord2, 0, null)) {
                int port2 = gw2.port();
                assertEquals(String.valueOf(expectedAtTGood.size()), sendResp(port2, "DBSIZE"));
                for (Map.Entry<String, String> e : expectedAtTGood.entrySet()) {
                    assertEquals(e.getValue(), sendResp(port2, "GET", e.getKey()),
                            "mismatch for key=" + e.getKey());
                }
                String poisonKey = findKeysForRegion(0, 2, "poison", 1).get(0);
                assertNull(sendResp(port2, "GET", poisonKey), "post-disaster key must not exist");
            }
        }
    }

    @Test
    void borderlineCrossRegion2pcAdjudicationForwardReconstructsOrFailsClosed(@TempDir Path tmp) throws Exception {
        Path archiveDir = tmp.resolve("archive");
        String clusterId = "adjudication";
        long baseSafeTs = 1_000_000_000L;
        long targetTs = 5_000_000_000L;

        try (ArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            seedBaseSnapshot(store, tmp.resolve("seed"), clusterId, "snap-base", baseSafeTs,
                    Map.of("r1", Map.of("base1", "v1"), "r2", Map.of("base2", "v2")));

            // r1 归档：包含两笔临界跨 Region 事务（txn-border-ok 有 Metadata 决策，txn-border-orphan 无 Metadata 决策）
            try (RegionCommitLog r1Log = RegionCommitLog.open(tmp.resolve("r1-clog"), "r1")) {
                r1Log.appendCommitted("txn-border-ok", 1_900_000_000L, 2_000_000_000L,
                        List.of("r1", "r2"),
                        List.of(new TxnMessages.Mutation(bytes("k1-ok"), bytes("val1-ok"), false)));
                r1Log.appendCommitted("txn-border-orphan", 2_400_000_000L, 2_500_000_000L,
                        List.of("r1", "r2"),
                        List.of(new TxnMessages.Mutation(bytes("k1-orphan"), bytes("bad-half"), false)));
                try (RegionCommitLogArchiver archiver = new RegionCommitLogArchiver(
                        r1Log, localConfig(clusterId, archiveDir), store)) {
                    archiver.flushAndArchiveNow();
                }
            }

            // r2 归档：仅包含一笔独立单 Region 事务（缺少 txn-border-ok 与 txn-border-orphan）
            try (RegionCommitLog r2Log = RegionCommitLog.open(tmp.resolve("r2-clog"), "r2")) {
                r2Log.appendCommitted("txn-single-r2", 2_550_000_000L, 2_600_000_000L,
                        List.of("r2"),
                        List.of(new TxnMessages.Mutation(bytes("k2-single"), bytes("val2-single"), false)));
                try (RegionCommitLogArchiver archiver = new RegionCommitLogArchiver(
                        r2Log, localConfig(clusterId, archiveDir), store)) {
                    archiver.flushAndArchiveNow();
                }
            }

            // Metadata 决策归档：仅包含 txn-border-ok 的 PREPARED 完整决策（故意不含 txn-border-orphan）
            try (MetadataDecisionArchiver metaArchiver = new MetadataDecisionArchiver(
                    tmp.resolve("meta-arch"), localConfig(clusterId, archiveDir), store)) {
                metaArchiver.recordDecision(new TxnMetaEntry(
                        "txn-border-ok",
                        bytes("k1-ok"),
                        1_900_000_000L,
                        2_000_000_000L,
                        1L,
                        TxnMetaEntry.State.PREPARED,
                        Map.of(
                                "r1", List.of(new TxnMessages.Mutation(bytes("k1-ok"), bytes("val1-ok"), false)),
                                "r2", List.of(new TxnMessages.Mutation(bytes("k2-ok"), bytes("val2-ok"), false)))));
                metaArchiver.flushAndArchiveNow();
            }

            Path out = tmp.resolve("restored");
            ClusterPitrRestorer.RestoreReport report = new ClusterPitrRestorer(store).restore(
                    new ClusterPitrRestorer.RestoreRequest(clusterId, targetTs, out, Map.of(), false));

            assertEquals(1, report.reconstructedTxns(), "txn-border-ok must be forward-reconstructed");
            assertEquals(1, report.rejectedPartialTxns(), "txn-border-orphan must be fail-closed rejected");
            assertEquals(2, report.appliedTxns(), "txn-border-ok + txn-single-r2");

            Map<String, String> r1Restored = readSnapshotStrings(
                    ParticipantRuntime.snapshotPath(out.resolve("r1"), "r1"));
            Map<String, String> r2Restored = readSnapshotStrings(
                    ParticipantRuntime.snapshotPath(out.resolve("r2"), "r2"));

            assertEquals("v1", r1Restored.get("base1"));
            assertEquals("val1-ok", r1Restored.get("k1-ok"));
            assertFalse(r1Restored.containsKey("k1-orphan"), "orphan partial txn must be excluded from r1");

            assertEquals("v2", r2Restored.get("base2"));
            assertEquals("val2-ok", r2Restored.get("k2-ok"), "r2 missing leg must be reconstructed from metadata");
            assertEquals("val2-single", r2Restored.get("k2-single"));
        }
    }

    @Test
    void restoreIsBitForBitIdempotentAndRefusesDirtyDirectoryWithoutForceClean(@TempDir Path tmp) throws Exception {
        Path archiveDir = tmp.resolve("archive");
        String clusterId = "idem";
        long baseSafeTs = 1_000_000_000L;
        long targetTs = 3_000_000_000L;

        try (ArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            seedBaseSnapshot(store, tmp.resolve("seed"), clusterId, "snap-1", baseSafeTs,
                    Map.of("r1", Map.of("a", "1", "b", "2"), "r2", Map.of("c", "3")));

            Path out1 = tmp.resolve("out1");
            Path out2 = tmp.resolve("out2");
            ClusterPitrRestorer restorer = new ClusterPitrRestorer(store);
            ClusterPitrRestorer.RestoreReport rep1 = restorer.restore(
                    new ClusterPitrRestorer.RestoreRequest(clusterId, targetTs, out1, Map.of(), false));
            ClusterPitrRestorer.RestoreReport rep2 = restorer.restore(
                    new ClusterPitrRestorer.RestoreRequest(clusterId, targetTs, out2, Map.of(), false));

            assertEquals(rep1.regions().size(), rep2.regions().size());
            for (int i = 0; i < rep1.regions().size(); i++) {
                assertEquals(rep1.regions().get(i).sha256(), rep2.regions().get(i).sha256(),
                        "restored TKVS v2 snapshots must be bit-for-bit identical");
            }

            // 非空目录默认必须 Fail-Closed 拒绝
            IOException dirtyErr = assertThrows(IOException.class, () -> restorer.restore(
                    new ClusterPitrRestorer.RestoreRequest(clusterId, targetTs, out1, Map.of(), false)));
            assertTrue(dirtyErr.getMessage().contains("not empty"), dirtyErr.getMessage());

            // 仅包含 ext4 lost+found 空目录的全新 PVC 挂载点应放行
            Path pvcR1 = tmp.resolve("pvc-r1");
            Path pvcR2 = tmp.resolve("pvc-r2");
            Files.createDirectories(pvcR1.resolve("lost+found"));
            Files.createDirectories(pvcR2.resolve("lost+found"));
            ClusterPitrRestorer.RestoreReport pvcRep = restorer.restore(
                    new ClusterPitrRestorer.RestoreRequest(
                            clusterId, targetTs, null, Map.of("r1", pvcR1, "r2", pvcR2), false));
            assertEquals(rep1.regions().get(0).sha256(), pvcRep.regions().get(0).sha256());
            assertTrue(Files.isDirectory(pvcR1.resolve("lost+found")));

            // 显式 forceClean=true 可安全清理旧数据并再次产出比特级一致快照
            Path stale = out1.resolve("r1").resolve("stale.tmp");
            Files.writeString(stale, "old-junk", StandardCharsets.UTF_8);
            ClusterPitrRestorer.RestoreReport forcedRep = restorer.restore(
                    new ClusterPitrRestorer.RestoreRequest(clusterId, targetTs, out1, Map.of(), true));
            assertFalse(Files.exists(stale));
            assertEquals(rep1.regions().get(0).sha256(), forcedRep.regions().get(0).sha256());
        }
    }

    @Test
    void corruptedArchivedCommitLogOrSnapshotFailsClosedAndCliRejectsPlaintextSecrets(@TempDir Path tmp)
            throws Exception {
        // 1. CLI 安全红线：严禁命令行传入 S3 密钥
        IllegalArgumentException secretErr = assertThrows(IllegalArgumentException.class, () ->
                ClusterPitrRestoreCli.parseArgs(new String[]{
                        "--backend", "s3", "--s3-secret-key", "leaked", "--target-ts", "100",
                        "--output-dir", tmp.toString()
                }, k -> null));
        assertTrue(secretErr.getMessage().contains("environment variables"), secretErr.getMessage());

        IllegalArgumentException accessErr = assertThrows(IllegalArgumentException.class, () ->
                ClusterPitrRestoreCli.parseArgs(new String[]{
                        "--backend", "s3", "--s3-access-key", "ak", "--target-ts", "100",
                        "--output-dir", tmp.toString()
                }, k -> null));
        assertTrue(accessErr.getMessage().contains("environment variables"), accessErr.getMessage());

        // 校验 --target-time-ms 与多 --region-dir 解析
        ClusterPitrRestoreCli.ParsedArgs parsed = ClusterPitrRestoreCli.parseArgs(new String[]{
                "--cluster-id", "c1",
                "--backend", "local",
                "--local-dir", tmp.resolve("loc").toString(),
                "--target-time-ms", "1700000000000",
                "--region-dir", "r1=" + tmp.resolve("d1"),
                "--region-dir", "r2=" + tmp.resolve("d2"),
                "--force-clean"
        }, k -> null);
        assertEquals(1700000000000L * 1_000_000L + 999_999L, parsed.restoreRequest().targetTs());
        assertEquals(2, parsed.restoreRequest().regionOutputDirs().size());
        assertTrue(parsed.restoreRequest().forceClean());

        // 2. 归档 .clog 单字节损坏必须 Fail-Closed
        Path archive1 = tmp.resolve("archive-corrupt-clog");
        try (ArchiveStore store = new LocalFilesystemArchiveStore(archive1)) {
            seedBaseSnapshot(store, tmp.resolve("seed1"), "c1", "snap-1", 1_000_000_000L,
                    Map.of("r1", Map.of("k", "v")));
            try (RegionCommitLog r1Log = RegionCommitLog.open(tmp.resolve("clog1"), "r1")) {
                r1Log.appendCommitted("txn-1", 1_500_000_000L, 2_000_000_000L,
                        List.of("r1"),
                        List.of(new TxnMessages.Mutation(bytes("k"), bytes("v2"), false)));
                try (RegionCommitLogArchiver archiver = new RegionCommitLogArchiver(
                        r1Log, localConfig("c1", archive1), store)) {
                    archiver.flushAndArchiveNow();
                }
            }
            Path archivedClog = archive1.resolve("clusters/c1/wal/r1/seg-00000000000000000001.clog");
            byte[] data = Files.readAllBytes(archivedClog);
            data[data.length - 1] ^= 0x01;
            Files.write(archivedClog, data);

            IOException err = assertThrows(IOException.class, () -> new ClusterPitrRestorer(store).restore(
                    new ClusterPitrRestorer.RestoreRequest("c1", 3_000_000_000L, tmp.resolve("o1"), Map.of(), false)));
            assertTrue(err.getMessage().contains("sha256") || err.getMessage().contains("CRC32"), err.getMessage());
        }

        // 3. 归档 checkpoint.snap 单字节损坏必须 Fail-Closed
        Path archive2 = tmp.resolve("archive-corrupt-snap");
        try (ArchiveStore store = new LocalFilesystemArchiveStore(archive2)) {
            seedBaseSnapshot(store, tmp.resolve("seed2"), "c2", "snap-1", 1_000_000_000L,
                    Map.of("r1", Map.of("k", "v")));
            Path archivedSnap = archive2.resolve("clusters/c2/snapshots/snap-1/regions/r1/checkpoint.snap");
            byte[] snapBytes = Files.readAllBytes(archivedSnap);
            snapBytes[snapBytes.length - 33] ^= 0x01;
            Files.write(archivedSnap, snapBytes);

            IOException err = assertThrows(IOException.class, () -> new ClusterPitrRestorer(store).restore(
                    new ClusterPitrRestorer.RestoreRequest("c2", 3_000_000_000L, tmp.resolve("o2"), Map.of(), false)));
            assertTrue(err.getMessage().contains("sha256"), err.getMessage());
        }
    }

    @Test
    void participantCrashRecoveryReplaysLocalCommitLogAfterSnapshot(@TempDir Path tmp) throws Exception {
        Path r1Dir = tmp.resolve("r1-crash");
        try (MetadataRuntime.RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-c",
                "rpc-port", "0",
                "data-dir", tmp.resolve("meta-c").toString()))) {
            try (ParticipantRuntime.RunningParticipant r1 = ParticipantRuntime.startServer(Map.of(
                    "node-id", "p1-c",
                    "region-id", "r1",
                    "rpc-port", "0",
                    "data-dir", r1Dir.toString()))) {
                CoordinatorRuntime.RuntimeCoordinator coord = CoordinatorRuntime.RuntimeCoordinator.start(Map.of(
                        "node-id", "coord-c",
                        "rpc-port", "0",
                        "metadata-node", "127.0.0.1",
                        "metadata-port", String.valueOf(meta.boundPort()),
                        "regions", "r1@127.0.0.1:" + r1.boundPort()));
                try {
                    Transaction t1 = coord.router().begin();
                    t1.put(bytes("k-snap"), bytes("v-before-snap"));
                    coord.router().commit(t1);

                    // 执行一次本地一致快照
                    new ClusterSnapshotCoordinator(coord).executeConsistentSnapshot();

                    // 快照后继续提交两笔事务（不触发新快照直接关闭模拟崩溃）
                    Transaction t2 = coord.router().begin();
                    t2.put(bytes("k-snap"), bytes("v-after-snap"));
                    t2.put(bytes("k-new"), bytes("v-new"));
                    coord.router().commit(t2);
                } finally {
                    coord.close();
                }
            }

            // 同目录冷重启 ParticipantRuntime，校验从快照 + 本地 RegionCommitLog 重放恢复完整状态
            try (ParticipantRuntime.RunningParticipant restarted = ParticipantRuntime.startServer(Map.of(
                    "node-id", "p1-c",
                    "region-id", "r1",
                    "rpc-port", "0",
                    "data-dir", r1Dir.toString()))) {
                assertEquals("v-after-snap", restarted.participant().get(bytes("k-snap")).message());
                assertEquals("v-new", restarted.participant().get(bytes("k-new")).message());
            }
        }
    }

    private static void seedBaseSnapshot(ArchiveStore store,
                                         Path workDir,
                                         String clusterId,
                                         String snapshotId,
                                         long safeTs,
                                         Map<String, Map<String, String>> regionData) throws IOException {
        Files.createDirectories(workDir);
        List<ClusterSnapshotManifest.RegionEntry> entries = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> re : regionData.entrySet()) {
            String regionId = re.getKey();
            Map<byte[], byte[]> map = new java.util.TreeMap<>(java.util.Arrays::compareUnsigned);
            for (Map.Entry<String, String> kv : re.getValue().entrySet()) {
                map.put(bytes(kv.getKey()), bytes(kv.getValue()));
            }
            Path snapFile = workDir.resolve("region-" + regionId + ".snap");
            ParticipantRuntime.SnapshotWriteResult written =
                    ParticipantRuntime.writeSnapshotV2Atomically(snapFile, regionId, safeTs, map);
            String snapKey = ClusterArchiveConfig.snapshotRegionKey(clusterId, snapshotId, regionId);
            store.putFile(snapKey, snapFile, written.sha256());
            ClusterSnapshotManifest.RegionEntry regEntry = new ClusterSnapshotManifest.RegionEntry(
                    regionId, snapKey, written.sha256(), written.sizeBytes(), written.entryCount(), 0L);
            byte[] metaBytes = ClusterSnapshotManifest.regionMetaToJson(regEntry, snapshotId, safeTs)
                    .getBytes(StandardCharsets.UTF_8);
            store.putObject(ClusterArchiveConfig.snapshotRegionMetaKey(clusterId, snapshotId, regionId),
                    new ByteArrayInputStream(metaBytes), metaBytes.length,
                    ClusterSnapshotManifest.sha256Hex(metaBytes));
            entries.add(regEntry);
        }
        ClusterSnapshotManifest manifest = ClusterSnapshotManifest.create(clusterId, snapshotId, safeTs, entries);
        byte[] manifestBytes = manifest.toJson().getBytes(StandardCharsets.UTF_8);
        store.putObject(ClusterArchiveConfig.snapshotManifestKey(clusterId, snapshotId),
                new ByteArrayInputStream(manifestBytes), manifestBytes.length,
                ClusterSnapshotManifest.sha256Hex(manifestBytes));
    }

    private static ClusterArchiveConfig localConfig(String clusterId, Path archiveDir) {
        return new ClusterArchiveConfig(
                true, clusterId, "local", archiveDir,
                null, "us-east-1", null, "", true, true, null, null, 15L);
    }

    private static Map<String, String> readSnapshotStrings(Path snapFile) throws IOException {
        ParticipantRuntime.LoadedSnapshot loaded = ParticipantRuntime.readSnapshot(snapFile);
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<byte[], byte[]> e : loaded.entries().entrySet()) {
            result.put(new String(e.getKey(), StandardCharsets.UTF_8),
                    new String(e.getValue(), StandardCharsets.UTF_8));
        }
        return result;
    }

    private static void waitForValidManifest(Path archiveDir, String clusterId, int expectedMin)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        try (ArchiveStore store = new LocalFilesystemArchiveStore(archiveDir)) {
            while (System.currentTimeMillis() < deadline) {
                if (ClusterSnapshotCoordinator.listValidManifests(store, clusterId).size() >= expectedMin) {
                    return;
                }
                Thread.sleep(50L);
            }
            assertTrue(ClusterSnapshotCoordinator.listValidManifests(store, clusterId).size() >= expectedMin,
                    "timed out waiting for cluster-manifest.json in archive");
        }
    }

    private static List<String> findKeysForRegion(int targetIndex, int regionCount, String prefix, int count) {
        List<String> keys = new ArrayList<>(count);
        for (int i = 0; keys.size() < count; i++) {
            String candidate = prefix + ":k" + i;
            if (HashSlotRouter.slot(bytes(candidate)) % regionCount == targetIndex) {
                keys.add(candidate);
            }
        }
        return keys;
    }

    private static Map<String, String> merge(Map<String, String> a, Map<String, String> b) {
        Map<String, String> m = new LinkedHashMap<>(a);
        m.putAll(b);
        return m;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** 最小化原生 RESP2 TCP 请求/解析器（支持 +SimpleString / :Integer / $Bulk / $-1 Null / -Error）。 */
    private static String sendResp(int port, String... args) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            StringBuilder req = new StringBuilder();
            req.append('*').append(args.length).append("\r\n");
            for (String arg : args) {
                byte[] b = arg.getBytes(StandardCharsets.UTF_8);
                req.append('$').append(b.length).append("\r\n");
                out.write(req.toString().getBytes(StandardCharsets.UTF_8));
                req.setLength(0);
                out.write(b);
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.flush();

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            int prefix = in.read();
            if (prefix == -1) {
                throw new IOException("unexpected EOF from gateway");
            }
            String line = readLine(in);
            return switch (prefix) {
                case '+', ':' -> line;
                case '-' -> throw new IOException("RESP error: " + line);
                case '$' -> {
                    int len = Integer.parseInt(line);
                    if (len < 0) {
                        yield null;
                    }
                    byte[] payload = in.readNBytes(len);
                    assertNotNull(payload);
                    if (in.read() != '\r' || in.read() != '\n') {
                        throw new IOException("missing CRLF after bulk payload");
                    }
                    yield new String(payload, StandardCharsets.UTF_8);
                }
                default -> throw new IOException("unsupported RESP prefix: " + (char) prefix);
            };
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        int cur;
        while ((cur = in.read()) != -1) {
            if (prev == '\r' && cur == '\n') {
                sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            sb.append((char) cur);
            prev = cur;
        }
        throw new IOException("unexpected EOF reading RESP line");
    }
}
