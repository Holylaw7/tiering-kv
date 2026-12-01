package io.tieringkv.command;

import io.tieringkv.config.TieringConfig;
import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.observability.ServerInfoProvider;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 4 K3-3 数据面只读 PITR 命令、ACL 隔离、失败隔离与 S3 配置校验测试（ADR-0378）。
 */
class PitrCommandsAndAclTest {

    @TempDir
    Path tempDir;

    @Test
    void snapshotVerifyPitrWindowAndPitrPlanEndToEnd() throws Exception {
        Path walDir = tempDir.resolve("wal");
        Path coldDir = tempDir.resolve("cold");
        Path snapDir = tempDir.resolve("snapshots");
        Path archiveDir = tempDir.resolve("archive");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO,
                2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(16 * 1024 * 1024));
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver walArchiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {

            SnapshotArchiver snapArchiver = new SnapshotArchiver(archiveStore);
            VectorCollectionRegistry vecReg = VectorCollectionRegistry.ofDefault(new VectorIndexStore(4));
            TieringReadStorageEngine engine = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            try (PhysicalSnapshotCoordinator coordinator = new PhysicalSnapshotCoordinator(
                    snapDir, 5, wal, mem, cold, vecReg, null, null, snapArchiver)) {

                engine.put(bytes("k1"), bytes("v1"));
                assertTrue(coordinator.runSync());
                String snapId = coordinator.status().lastSnapshotId();
                assertNotNull(snapId);
                assertEquals(snapId, snapArchiver.status().lastArchivedSnapshotId());

                Thread.sleep(15L);
                engine.put(bytes("k2"), bytes("v2"));
                wal.flushAndForce();
                long tAfter = System.currentTimeMillis();
                walArchiver.archiveNow(true, true);

                CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                        () -> "# Server\r\n", java.util.Map.of(), vecReg,
                        null, null, new AclPolicy(), null, null, coordinator, archiveStore);

                // 1. SNAPSHOT.VERIFY (缺省 LATEST)
                RespValue verifyResp = registry.find("snapshot.verify").execute(List.of(), engine);
                String verifyJson = asUtf8(verifyResp);
                assertTrue(verifyJson.contains("\"valid\":true"), verifyJson);
                assertTrue(verifyJson.contains("\"snapshotId\":\"" + snapId + "\""), verifyJson);
                assertTrue(verifyJson.contains("\"archivedInStore\":true"), verifyJson);

                // 2. PITR.WINDOW
                RespValue winResp = registry.find("pitr.window").execute(List.of(), engine);
                String winJson = asUtf8(winResp);
                assertTrue(winJson.contains("\"supported\":true"), winJson);
                assertTrue(winJson.contains("\"archiveEnabled\":true"), winJson);
                assertTrue(winJson.contains("\"archiveBackend\":\"local\""), winJson);
                assertTrue(winJson.contains(snapId), winJson);

                // 3. PITR.PLAN (精确时间戳与 LATEST)
                RespValue planResp = registry.find("pitr.plan")
                        .execute(List.of(bytes(Long.toString(tAfter))), engine);
                String planJson = asUtf8(planResp);
                assertTrue(planJson.contains("\"valid\":true"), planJson);
                assertTrue(planJson.contains("\"selectedSnapshotId\":\"" + snapId + "\""), planJson);

                // 4. 模拟断链：删除 shard-00 基准段 .meta.json，验证 PITR.PLAN 返回 valid=false 且含 gaps
                archiveStore.deleteObject(WalArchiveSegmentMeta.metaObjectKey(0, 1L));
                RespValue gapPlanResp = registry.find("pitr.plan")
                        .execute(List.of(bytes("LATEST")), engine);
                String gapJson = asUtf8(gapPlanResp);
                assertTrue(gapJson.contains("\"valid\":false"), gapJson);
                assertTrue(gapJson.contains("\"gaps\":[{"), gapJson);

                // 5. INFO persistence 包含 wal_archive_backend 与 snapshot_archive_* 字段
                ServerInfoProvider info = new ServerInfoProvider(
                        new MetricsRegistry(), new MemoryManager(1024 * 1024), () -> 2L,
                        6379, "6.4.0", null, null, null, coordinator, wal, walArchiver);
                String persistence = info.sections().get("persistence").get();
                assertTrue(persistence.contains("wal_archive_backend:local"));
                assertTrue(persistence.contains("snapshot_archive_enabled:1"));
                assertTrue(persistence.contains("snapshot_archive_total:1"));
                assertTrue(persistence.contains("snapshot_archive_last_id:" + snapId));
            }
        } finally {
            mem.close();
        }
    }

    @Test
    void snapshotArchiveFailureIsIsolatedFromLocalBgsaveAndExposedInInfo() throws Exception {
        Path walDir = tempDir.resolve("iso-wal");
        Path coldDir = tempDir.resolve("iso-cold");
        Path snapDir = tempDir.resolve("iso-snapshots");

        ArchiveStore failingStore = new ArchiveStore() {
            @Override
            public void putObject(String key, InputStream content, long contentLength, String expectedSha256)
                    throws IOException {
                throw new IOException("simulated S3 outage 503");
            }

            @Override
            public InputStream openObject(String key) throws IOException {
                throw new NoSuchFileException(key);
            }

            @Override
            public boolean exists(String key) {
                return false;
            }

            @Override
            public List<String> listKeys(String prefix) {
                return List.of();
            }

            @Override
            public void deleteObject(String key) {
            }
        };

        WALConfig walCfg = new WALConfig(walDir, 128 * 1024L, WALConfig.FsyncPolicy.NO,
                1, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(16 * 1024 * 1024));
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {

            SnapshotArchiver archiver = new SnapshotArchiver(failingStore);
            try (PhysicalSnapshotCoordinator coordinator = new PhysicalSnapshotCoordinator(
                    snapDir, 5, wal, mem, cold, null, null, null, archiver)) {
                mem.put(bytes("safe"), bytes("preserved"));
                // 即使远端 S3 抖动，本地 BGSAVE 仍必须成功且绝不回滚本地有效快照
                assertTrue(coordinator.runSync());
                assertEquals("ok", coordinator.status().lastStatus());
                assertTrue(coordinator.snapshotManager().latestSnapshotDir().isPresent());
                assertTrue(SnapshotVerifier.verify(coordinator.snapshotManager().latestSnapshotDir().get()).valid());

                // 失败计数与错误信息正确记录在 SnapshotArchiver 与 INFO persistence
                assertEquals(1L, archiver.status().failedAttempts());
                assertNotNull(archiver.status().lastError());

                ServerInfoProvider info = new ServerInfoProvider(
                        new MetricsRegistry(), new MemoryManager(1024 * 1024), () -> 1L,
                        6379, "6.4.0", null, null, null, coordinator, wal, null);
                String persistence = info.sections().get("persistence").get();
                assertTrue(persistence.contains("snapshot_archive_failed_total:1"));
                assertTrue(persistence.contains("snapshot_archive_last_error:simulated S3 outage 503"));
            }
        } finally {
            mem.close();
        }
    }

    @Test
    void pitrCommandsRequireAdminAclCategory() {
        AclPolicy acl = new AclPolicy();
        acl.setUser("reader", List.of("on", ">pass1", "~*", "-@all", "+@read"));
        acl.setUser("writer", List.of("on", ">pass2", "~*", "-@all", "+@write"));
        acl.setUser("opsadmin", List.of("on", ">pass3", "~*", "-@all", "+@admin"));

        for (String cmd : List.of("snapshot.verify", "pitr.window", "pitr.plan")) {
            assertNotNull(acl.authorize("reader", cmd, List.of()), "reader must be denied " + cmd);
            assertNotNull(acl.authorize("writer", cmd, List.of()), "writer must be denied " + cmd);
            assertNull(acl.authorize("opsadmin", cmd, List.of()), "opsadmin must be allowed " + cmd);
        }

        // 错误参数拒绝
        PhysicalSnapshotCoordinator noop = new PhysicalSnapshotCoordinator(() -> {});
        PitrCommand planCmd = new PitrCommand("pitr.plan", noop, null);
        assertInstanceOf(RespError.class, planCmd.execute(List.of(bytes("not-a-ts")), null));
        assertInstanceOf(RespError.class, planCmd.execute(List.of(bytes("LATEST"), bytes("../escape")), null));
        noop.close();
    }

    @Test
    void tieringConfigValidatesS3ArchiveAndMasksSecrets() throws Exception {
        Path validYaml = tempDir.resolve("s3-valid.yaml");
        Files.writeString(validYaml, """
                wal:
                  archive:
                    enabled: true
                    backend: s3
                    s3:
                      endpoint: http://rustfs:9000
                      region: us-east-1
                      bucket: tkv-archive
                      prefix: prod/
                      access-key: secret-ak
                      secret-key: secret-sk
                      path-style: true
                """, StandardCharsets.UTF_8);
        TieringConfig cfg = TieringConfig.load(validYaml);
        assertDoesNotThrow(cfg::validate);
        assertTrue(cfg.wal().archive().enabled());
        assertEquals("s3", cfg.wal().archive().backend());
        assertTrue(cfg.wal().archive().archiveSnapshots(), "archive-snapshots must default to true");
        assertFalse(cfg.wal().archive().s3().toString().contains("secret-ak"));
        assertFalse(cfg.wal().archive().s3().toString().contains("secret-sk"));

        Path invalidYaml = tempDir.resolve("s3-missing-bucket.yaml");
        Files.writeString(invalidYaml, """
                wal:
                  archive:
                    enabled: true
                    backend: s3
                    s3:
                      endpoint: http://rustfs:9000
                """, StandardCharsets.UTF_8);
        TieringConfig bad = TieringConfig.load(invalidYaml);
        assertThrows(IllegalArgumentException.class, bad::validate);
    }

    private static String asUtf8(RespValue value) {
        return new String(assertInstanceOf(RespBulkString.class, value).bytes(), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
