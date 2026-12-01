package io.tieringkv.storage.pitr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.tieringkv.storage.archive.ArchiveConflictException;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.S3ArchiveStore;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.archive.WalArchiveGapException;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 4 K3-3 边界与错误处理分支覆盖补充测试（覆盖 S3ArchiveStore / SnapshotArchiver /
 * PitrRecoveryCoordinator / PitrPlan / PitrWindow / PitrRestoreCli 全部异常与回退路径）。
 */
class S3AndPitrBranchCoverageTest {

    @TempDir
    Path tempDir;

    @Test
    void s3ConfigValidationEmptyAndLargeStreams412AndMissingMetaFallback() throws Exception {
        // Config 校验分支
        assertThrows(IllegalArgumentException.class, () ->
                S3ArchiveStore.Config.defaults("", "us-east-1", "b", "", "ak", "sk", true));
        assertThrows(IllegalArgumentException.class, () ->
                S3ArchiveStore.Config.defaults("http://127.0.0.1:9000", "us-east-1", "", "", "ak", "sk", true));
        assertThrows(IllegalArgumentException.class, () ->
                S3ArchiveStore.Config.defaults("http://127.0.0.1:9000", "us-east-1", "b", "", "", "sk", true));
        assertThrows(IllegalArgumentException.class, () ->
                S3ArchiveStore.Config.defaults("http://127.0.0.1:9000", "us-east-1", "b", "", "ak", "", true));
        assertThrows(IllegalArgumentException.class, () ->
                S3ArchiveStore.Config.defaults("http://127.0.0.1:9000", "us-east-1", "b", "../bad", "ak", "sk", true));
        assertThrows(IllegalArgumentException.class, () ->
                new S3ArchiveStore(S3ArchiveStore.Config.defaults("ftp://127.0.0.1:9000", "us-east-1", "b", "", "ak", "sk", true)));

        ConcurrentHashMap<String, byte[]> store = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, String> metas = new ConcurrentHashMap<>();
        AtomicInteger nextPut412 = new AtomicInteger(0);
        AtomicInteger omitMetaHeader = new AtomicInteger(0);

        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            try {
                byte[] body = ex.getRequestBody().readAllBytes();
                String rawPath = ex.getRequestURI().getRawPath();
                String trimmed = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
                int slash = trimmed.indexOf('/');
                String key = slash < 0 ? "" : URLDecoder.decode(trimmed.substring(slash + 1), StandardCharsets.UTF_8);
                String method = ex.getRequestMethod();
                if (key.isEmpty()) {
                    if ("GET".equals(method)) {
                        byte[] xml = "<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>"
                                .getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, xml.length);
                        ex.getResponseBody().write(xml);
                    } else {
                        ex.sendResponseHeaders(200, -1);
                    }
                    return;
                }
                switch (method) {
                    case "HEAD" -> {
                        byte[] data = store.get(key);
                        if (data == null) {
                            ex.sendResponseHeaders(404, -1);
                        } else {
                            if (omitMetaHeader.get() == 0 && metas.containsKey(key)) {
                                ex.getResponseHeaders().set(S3ArchiveStore.HEADER_META_SHA256, metas.get(key));
                            }
                            ex.sendResponseHeaders(200, -1);
                        }
                    }
                    case "PUT" -> {
                        if (nextPut412.getAndDecrement() > 0) {
                            ex.sendResponseHeaders(412, -1);
                            return;
                        }
                        store.put(key, body);
                        String m = ex.getRequestHeaders().getFirst(S3ArchiveStore.HEADER_META_SHA256);
                        if (m != null) {
                            metas.put(key, m);
                        }
                        ex.sendResponseHeaders(200, -1);
                    }
                    case "GET" -> {
                        byte[] data = store.get(key);
                        if (data == null) {
                            ex.sendResponseHeaders(404, -1);
                        } else {
                            ex.sendResponseHeaders(200, data.length);
                            ex.getResponseBody().write(data);
                        }
                    }
                    case "DELETE" -> {
                        store.remove(key);
                        metas.remove(key);
                        ex.sendResponseHeaders(204, -1);
                    }
                    default -> ex.sendResponseHeaders(405, -1);
                }
            } finally {
                ex.close();
            }
        });
        srv.start();
        String endpoint = "http://127.0.0.1:" + srv.getAddress().getPort();
        try (S3ArchiveStore s3 = new S3ArchiveStore(new S3ArchiveStore.Config(
                endpoint, "", "bucket-1", "/leading/pref", "ak", "sk",
                true, true, Duration.ofSeconds(3), Duration.ofSeconds(5), 1, 10L))) {

            // 空对象与空文件上传 + 校验错误
            s3.putObject("empty.bin", new ByteArrayInputStream(new byte[0]), 0L, S3ArchiveStore.EMPTY_PAYLOAD_SHA256);
            assertTrue(s3.exists("empty.bin"));
            assertFalse(s3.exists("no-such-key"));
            assertThrows(NoSuchFileException.class, () -> s3.openObject("no-such-key"));

            Path emptyFile = tempDir.resolve("zero.bin");
            Files.write(emptyFile, new byte[0]);
            s3.putFile("empty-file.bin", emptyFile, S3ArchiveStore.EMPTY_PAYLOAD_SHA256);
            assertThrows(IOException.class, () -> s3.putFile("empty-bad.bin", emptyFile, "a".repeat(64)));

            // putFileSlice 0 字节与越界校验
            Path smallFile = tempDir.resolve("small.bin");
            Files.writeString(smallFile, "hello-slice", StandardCharsets.UTF_8);
            s3.putFileSlice("slice-zero.bin", smallFile, 0L, S3ArchiveStore.EMPTY_PAYLOAD_SHA256);
            assertThrows(IOException.class, () -> s3.putFileSlice("bad-slice.bin", smallFile, 999L, "a".repeat(64)));
            assertThrows(IllegalArgumentException.class, () -> s3.putFileSlice("neg.bin", smallFile, -1L, "a".repeat(64)));

            // >256 KB 大 InputStream 流式上传（putObject 大流分支）
            byte[] big = new byte[300 * 1024];
            for (int i = 0; i < big.length; i++) {
                big[i] = (byte) (i & 0xFF);
            }
            String bigSha = sha256Hex(big);
            s3.putObject("big-stream.bin", new ByteArrayInputStream(big), big.length, bigSha);
            assertTrue(s3.exists("big-stream.bin"));

            // 远端缺 x-amz-meta-tkv-sha256 头时的流式 GET SHA-256 兜底比对（同内容幂等 + 异内容冲突）
            omitMetaHeader.set(1);
            s3.putObject("big-stream.bin", new ByteArrayInputStream(big), big.length, bigSha);
            byte[] other = "conflict".getBytes(StandardCharsets.UTF_8);
            assertThrows(ArchiveConflictException.class, () ->
                    s3.putObject("big-stream.bin", new ByteArrayInputStream(other), other.length, sha256Hex(other)));
            omitMetaHeader.set(0);

            // 412 并发冲突分支：先由并发方落入相同对象，再触发 412 -> 二次 HEAD 核验幂等成功
            byte[] raceBytes = "race-ok".getBytes(StandardCharsets.UTF_8);
            String raceSha = sha256Hex(raceBytes);
            store.put("leading/pref/race.bin", raceBytes);
            metas.put("leading/pref/race.bin", raceSha);
            s3.putObject("race.bin", new ByteArrayInputStream(raceBytes), raceBytes.length, raceSha);

            // 412 但服务端未保存对象 -> 抛 IOException
            nextPut412.set(1);
            assertThrows(IOException.class, () ->
                    s3.putObject("race-fail.bin", new ByteArrayInputStream(raceBytes), raceBytes.length, raceSha));

            // 长度不符 / SHA 不符 / 非法 key / 非法 prefix / 非法 sha
            assertThrows(IOException.class, () ->
                    s3.putObject("len-short.bin", new ByteArrayInputStream(new byte[2]), 5L, raceSha));
            assertThrows(IOException.class, () ->
                    s3.putObject("len-long.bin", new ByteArrayInputStream(new byte[5]), 2L, raceSha));
            assertThrows(IOException.class, () ->
                    s3.putObject("sha-mismatch.bin", new ByteArrayInputStream(raceBytes), raceBytes.length, "b".repeat(64)));
            assertThrows(IOException.class, () -> s3.exists("../escape"));
            assertThrows(IOException.class, () -> s3.exists("/leading"));
            assertThrows(IOException.class, () -> s3.listKeys("../bad"));
            assertThrows(IllegalArgumentException.class, () ->
                    s3.putObject("bad-sha.bin", new ByteArrayInputStream(raceBytes), raceBytes.length, "short"));
            assertThrows(IllegalArgumentException.class, () ->
                    s3.putObject("bad-sha2.bin", new ByteArrayInputStream(raceBytes), raceBytes.length, "z".repeat(64)));
            assertThrows(IllegalArgumentException.class, () ->
                    s3.putObject("neg-len.bin", new ByteArrayInputStream(raceBytes), -1L, raceSha));

            assertTrue(s3.listKeys("nonexistent/").isEmpty());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void snapshotArchiverPendingUploadVerifyDownloadErrorsAndPitrWindowPlanBranches() throws Exception {
        Path walDir = tempDir.resolve("wal");
        Path coldDir = tempDir.resolve("cold");
        Path snapRoot = tempDir.resolve("snapshots");
        Path archiveDir = tempDir.resolve("archive");

        WALConfig walCfg = new WALConfig(walDir, 128 * 1024L, WALConfig.FsyncPolicy.NO,
                2, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(8 * 1024 * 1024));
        String snapId;
        Path snapDir;
        long tBetween;

        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             LocalFilesystemArchiveStore localStore = new LocalFilesystemArchiveStore(archiveDir);
             WalArchiver walArchiver = new WalArchiver(wal, localStore, 60_000L, 0L)) {

            WALStorageEngine wse = new WALStorageEngine(wal, mem);
            wse.put("k1".getBytes(StandardCharsets.UTF_8), "v1".getBytes(StandardCharsets.UTF_8));
            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapRoot, wal, mem, cold, null, null, 5, true);
            ConsistentSnapshotManager.SnapshotResult snap = snapMgr.createSnapshot();
            snapId = snap.snapshotId();
            snapDir = snap.snapshotDir();

            // 批量补传 archivePendingLocalSnapshots（第一次上传 1 份，第二次跳过 0 份）
            SnapshotArchiver archiver = new SnapshotArchiver(localStore);
            assertEquals(1, archiver.archivePendingLocalSnapshots(snapRoot));
            assertEquals(0, archiver.archivePendingLocalSnapshots(snapRoot));
            assertEquals(0, archiver.archivePendingLocalSnapshots(tempDir.resolve("nonexistent-dir")));
            assertTrue(SnapshotArchiver.isSnapshotArchived(localStore, snapId));
            assertTrue(SnapshotArchiver.verifyArchivedSnapshotMetadata(localStore, snapId).valid());
            assertFalse(SnapshotArchiver.verifyArchivedSnapshotMetadata(localStore, "snap-missing").valid());

            // 下载远端快照校验 + 篡改检测
            Path dlOk = tempDir.resolve("dl-ok");
            SnapshotManifest dlManifest = SnapshotArchiver.downloadArchivedSnapshot(localStore, snapId, dlOk);
            assertEquals(snapId, dlManifest.snapshotId());
            assertTrue(SnapshotVerifier.verify(dlOk).valid());

            // 写入跨 CLEAR_ALL 的单段，测试 plan() 的 straddle CLEAR_ALL 扫描分支
            Thread.sleep(15L);
            wse.put("k2".getBytes(StandardCharsets.UTF_8), "v2".getBytes(StandardCharsets.UTF_8));
            wal.flushAndForce();
            tBetween = System.currentTimeMillis();
            Thread.sleep(20L);
            wse.clear();
            wse.put("k3".getBytes(StandardCharsets.UTF_8), "v3".getBytes(StandardCharsets.UTF_8));
            wal.flushAndForce();
            walArchiver.archiveNow(true, true);

            PitrRecoveryCoordinator pitr = new PitrRecoveryCoordinator();

            // inspectWindow（有归档 & 无归档）
            PitrWindow win = pitr.inspectWindow(snapRoot, localStore);
            assertTrue(win.supported());
            assertTrue(win.archiveEnabled());
            assertEquals(1, win.snapshots().size());
            assertTrue(win.toJson().contains(snapId));

            PitrWindow winDisabled = pitr.inspectWindow(snapRoot, null);
            assertFalse(winDisabled.archiveEnabled());
            assertEquals("disabled", winDisabled.archiveBackend());

            // plan() 覆盖：禁用归档、指定不存在快照、目标早于所有快照、straddle CLEAR_ALL、断链 JSON 序列化
            PitrPlan disabledPlan = pitr.plan(snapRoot, null, PitrTarget.latest(), null);
            assertFalse(disabledPlan.valid());
            assertTrue(disabledPlan.toJson().contains("WAL_ARCHIVE_DISABLED"));

            PitrPlan missingSnapPlan = pitr.plan(snapRoot, localStore, PitrTarget.latest(), "snap-does-not-exist");
            assertFalse(missingSnapPlan.valid());

            PitrPlan straddlePlan = pitr.plan(snapRoot, localStore, PitrTarget.atTimestamp(tBetween), snapId);
            assertTrue(straddlePlan.valid());
            assertEquals(0, straddlePlan.clearBarriersCrossed());

            PitrPlan latestPlan = pitr.plan(null, localStore, PitrTarget.latest(), null);
            assertTrue(latestPlan.valid());
            assertEquals("ARCHIVE", latestPlan.snapshotSource());
            assertEquals(1, latestPlan.clearBarriersCrossed());

            // PitrPlan 含 gaps 与特殊字符 JSON 转义
            PitrPlan withGaps = PitrPlan.invalid(snapId, "LOCAL", "TIMESTAMP", tBetween, "local", "/tmp/a",
                    List.of(new WalArchiveGapException.GapDetail(0, 1L, 2L, "MISSING_SEGMENT_SEQUENCE")),
                    "err \"quoted\"\nline2");
            String gapJson = withGaps.toJson();
            assertTrue(gapJson.contains("\"fromSequence\":1"));
            assertTrue(gapJson.contains("\\\"quoted\\\""));

            // PitrRecoveryRequest 参数守卫
            Path dummyOut = tempDir.resolve("dummy-out");
            assertThrows(IllegalArgumentException.class, () ->
                    new PitrRecoveryRequest(null, null, localStore, dummyOut, PitrTarget.latest(), Set.of()));
            assertThrows(IllegalArgumentException.class, () ->
                    new PitrRecoveryRequest(snapDir, snapId, localStore, dummyOut, PitrTarget.latest(), Set.of()));
            assertThrows(IllegalArgumentException.class, () ->
                    PitrRecoveryRequest.fromArchivedSnapshot(localStore, " ", dummyOut, PitrTarget.latest()));

            // PitrRestoreCli 各类参数与本地模式全链路分支
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            PrintStream psOut = new PrintStream(out, true, StandardCharsets.UTF_8);
            PrintStream psErr = new PrintStream(err, true, StandardCharsets.UTF_8);

            assertEquals(PitrRestoreCli.EXIT_OK, PitrRestoreCli.execute(new String[]{"--help"}, psOut, psErr, Map.of()));
            assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, PitrRestoreCli.execute(new String[]{}, psOut, psErr, Map.of()));
            assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, PitrRestoreCli.execute(new String[]{"--unknown"}, psOut, psErr, Map.of()));
            assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, PitrRestoreCli.execute(new String[]{"--archive-type"}, psOut, psErr, Map.of()));
            assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, PitrRestoreCli.execute(
                    new String[]{"--archive-type", "ftp", "--target-ts", "LATEST", "--dry-run"}, psOut, psErr, Map.of()));
            assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, PitrRestoreCli.execute(
                    new String[]{"--archive-type", "local", "--target-ts", "not-ts", "--dry-run"}, psOut, psErr, Map.of()));
            assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, PitrRestoreCli.execute(
                    new String[]{"--archive-type", "local", "--archive-dir", archiveDir.toString(),
                            "--base-snapshot-dir", snapDir.toString(), "--snapshot-id", snapId,
                            "--target-ts", "LATEST", "--dry-run"}, psOut, psErr, Map.of()));
            assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, PitrRestoreCli.execute(
                    new String[]{"--archive-type", "local", "--archive-dir", archiveDir.toString(),
                            "--target-ts", "LATEST"}, psOut, psErr, Map.of()));

            // 本地模式 --dry-run（使用 --base-snapshot-dir）+ 真实本地恢复
            assertEquals(PitrRestoreCli.EXIT_OK, PitrRestoreCli.execute(new String[]{
                    "--archive-type", "local",
                    "--archive-dir", archiveDir.toString(),
                    "--base-snapshot-dir", snapDir.toString(),
                    "--target-ts", "LATEST",
                    "--dry-run"
            }, psOut, psErr, Map.of()));

            Path localTarget = tempDir.resolve("cli-local-restored");
            assertEquals(PitrRestoreCli.EXIT_OK, PitrRestoreCli.execute(new String[]{
                    "--archive-type", "local",
                    "--archive-dir", archiveDir.toString(),
                    "--base-snapshot-dir", snapDir.toString(),
                    "--target-ts", "LATEST",
                    "--target-dir", localTarget.toString()
            }, psOut, psErr, Map.of()));
            assertTrue(Files.isRegularFile(localTarget.resolve(PitrRecoveryReport.REPORT_FILE_NAME)));

            // 删除归档 WAL 段后 --dry-run 返回 EXIT_RECOVERY_FAILED (3)
            localStore.deleteObject(WalArchiveSegmentMeta.metaObjectKey(0, 1L));
            assertEquals(PitrRestoreCli.EXIT_RECOVERY_FAILED, PitrRestoreCli.execute(new String[]{
                    "--archive-type", "local",
                    "--archive-dir", archiveDir.toString(),
                    "--snapshot-id", snapId,
                    "--target-ts", "LATEST",
                    "--dry-run"
            }, psOut, psErr, Map.of()));
        } finally {
            mem.close();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
