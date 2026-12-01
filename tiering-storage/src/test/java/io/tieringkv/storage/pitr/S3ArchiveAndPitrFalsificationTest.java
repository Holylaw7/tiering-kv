package io.tieringkv.storage.pitr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.archive.ArchiveConflictException;
import io.tieringkv.storage.archive.S3ArchiveStore;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexFile;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 4 K3-3 存储内核异地容灾证伪测试（ADR-0378）：
 * <ul>
 *   <li>内嵌纯 JDK {@link HttpServer} 实现标准 AWS SigV4 验签、Payload SHA-256 核验与分页 ListObjectsV2；</li>
 *   <li>验证基线快照与多片 WAL 双入 S3 后<strong>彻底删除全部本地目录</strong>，仅凭 S3 经离线 {@link PitrRestoreCli}
 *       恢复到隔离目录并启动新实例数据 100% 一致；</li>
 *   <li>验证大文件流式上传、Put-Once 冲突、429/503 退避重试、半残快照屏蔽与密钥防泄漏红线。</li>
 * </ul>
 */
class S3ArchiveAndPitrFalsificationTest {

    private static final String TEST_ACCESS_KEY = "TKV-TEST-AK-SECRET-001";
    private static final String TEST_SECRET_KEY = "tkv-super-secret-signing-key-9999";
    private static final String TEST_REGION = "us-east-1";
    private static final String TEST_BUCKET = "tiering-pitr-bucket";

    @TempDir
    Path tempDir;

    private MockSigV4S3Server mockS3;

    @BeforeEach
    void startMockS3() throws IOException {
        mockS3 = new MockSigV4S3Server(TEST_ACCESS_KEY, TEST_SECRET_KEY, TEST_REGION, 3);
        mockS3.start();
    }

    @AfterEach
    void stopMockS3() {
        if (mockS3 != null) {
            mockS3.close();
        }
    }

    @Test
    void fullOffHostDisasterRecoveryPurelyFromS3ViaPitrRestoreCli() throws Exception {
        Path activeWal = tempDir.resolve("active-wal");
        Path activeCold = tempDir.resolve("active-cold");
        Path activeSnap = tempDir.resolve("active-snapshots");
        S3ArchiveStore.Config s3Cfg = new S3ArchiveStore.Config(
                mockS3.endpoint(), TEST_REGION, TEST_BUCKET, "prod/cluster-a",
                TEST_ACCESS_KEY, TEST_SECRET_KEY, true, true,
                Duration.ofSeconds(5), Duration.ofSeconds(15), 3, 20L);

        // 红线：Config.toString() 与 locationDescription() 严禁泄露密钥
        assertFalse(s3Cfg.toString().contains(TEST_ACCESS_KEY));
        assertFalse(s3Cfg.toString().contains(TEST_SECRET_KEY));

        long t1AfterPostSnap;
        String archivedSnapId;

        WALConfig walCfg = new WALConfig(activeWal, 256 * 1024L, WALConfig.FsyncPolicy.NO,
                4, WALConfig.IoMode.NIO, false);
        MemTable mem = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (S3ArchiveStore s3Store = new S3ArchiveStore(s3Cfg);
             WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(activeCold))) {

            assertEquals("s3", s3Store.backendType());
            assertFalse(s3Store.locationDescription().contains(TEST_ACCESS_KEY));
            assertFalse(s3Store.locationDescription().contains(TEST_SECRET_KEY));

            VectorIndexStore defaultVec = new VectorIndexStore(6);
            VectorCollectionRegistry registry = VectorCollectionRegistry.ofDefault(defaultVec);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            VectorIndexSyncStorageEngine engine = new VectorIndexSyncStorageEngine(tiered, defaultVec);

            // 1. 写入热层、冷层、路径 A Typed KV 向量与路径 B 多集合向量
            engine.put(bytes("base:cold"), bytes("cold-v0"));
            FlushManager.flush(mem, wal, cold);
            assertFalse(cold.tablesSnapshot().isEmpty());

            engine.put(bytes("base:hot"), bytes("v0"));
            byte[] baseVecVal = MultiModelCodec.encodeVector(new float[]{1.0f, 0.0f, 0.0f});
            engine.put(bytes("vec:base"), baseVecVal);
            registry.put("docs", new Embedding("doc-1", new float[]{0.0f, 1.0f, 0.0f}));

            // 2. 启动 WAL 连续归档器 + 真一致物理快照 + SnapshotArchiver 同步入 S3
            try (WalArchiver walArchiver = new WalArchiver(wal, s3Store, 5_000L, 60L)) {
                ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                        activeSnap, wal, mem, cold, registry, null, 5, true);
                ConsistentSnapshotManager.SnapshotResult snap = snapMgr.createSnapshot();
                archivedSnapId = snap.snapshotId();

                SnapshotArchiver snapArchiver = new SnapshotArchiver(s3Store);
                mockS3.recordedPutKeys.clear();
                SnapshotArchiver.ArchiveSnapshotResult snapUpload = snapArchiver.archiveSnapshot(snap.snapshotDir());
                assertTrue(snapUpload.uploaded());
                assertTrue(snapUpload.filesUploaded() >= 4);
                assertEquals(archivedSnapId, snapArchiver.status().lastArchivedSnapshotId());
                assertEquals(0L, snapArchiver.status().failedAttempts());

                // 严格提交哨兵顺序验证：snapshot-manifest.json 必须是最后上传的 Key！
                assertFalse(mockS3.recordedPutKeys.isEmpty());
                String lastUploadedKey = mockS3.recordedPutKeys.get(mockS3.recordedPutKeys.size() - 1);
                assertTrue(lastUploadedKey.endsWith("/" + archivedSnapId + "/" + SnapshotManifest.MANIFEST_FILE_NAME),
                        "manifest must be uploaded strictly last, got: " + mockS3.recordedPutKeys);

                // 幂等重复归档应跳过
                SnapshotArchiver.ArchiveSnapshotResult dupUpload = snapArchiver.archiveSnapshot(snap.snapshotDir());
                assertFalse(dupUpload.uploaded());

                // 3. 快照后写入 T1 状态（包含热写 + 路径 A 向量更新）
                Thread.sleep(20L);
                engine.put(bytes("post:k1"), bytes("after-snap-1"));
                byte[] vec2 = MultiModelCodec.encodeVector(new float[]{0.5f, 0.5f, 0.0f});
                engine.put(bytes("vec:post"), vec2);
                wal.flushAndForce();
                Thread.sleep(20L);
                t1AfterPostSnap = System.currentTimeMillis();
                Thread.sleep(20L);

                // 4. T2 执行跨 4 分片 FLUSHALL 并写入灾后新键
                engine.clear();
                engine.put(bytes("after:flush"), bytes("survived-latest"));
                wal.flushAndForce();

                // 强制封口全部 4 分片并归档至 S3
                WalArchiver.ArchiveRunStats walStats = walArchiver.archiveNow(true, true);
                assertTrue(walStats.segmentsArchived() >= 4);
            }
        } finally {
            mem.close();
        }

        // 5. 模拟宿主机磁盘彻底损毁：删除本地全部 wal / cold / snapshots 目录！
        deleteRecursively(activeWal);
        deleteRecursively(activeCold);
        deleteRecursively(activeSnap);
        assertFalse(Files.exists(activeWal));
        assertFalse(Files.exists(activeCold));
        assertFalse(Files.exists(activeSnap));

        Map<String, String> cliEnv = Map.of(
                PitrRestoreCli.ENV_S3_ACCESS_KEY, TEST_ACCESS_KEY,
                PitrRestoreCli.ENV_S3_SECRET_KEY, TEST_SECRET_KEY);

        // 6. 离线 CLI --dry-run 预演（零创建 target-dir）
        Path targetT1 = tempDir.resolve("restored-t1");
        ByteArrayOutputStream dryOut = new ByteArrayOutputStream();
        ByteArrayOutputStream dryErr = new ByteArrayOutputStream();
        int dryCode = PitrRestoreCli.execute(new String[]{
                "--archive-type", "s3",
                "--s3-endpoint", mockS3.endpoint(),
                "--s3-bucket", TEST_BUCKET,
                "--s3-region", TEST_REGION,
                "--s3-prefix", "prod/cluster-a",
                "--snapshot-id", "LATEST",
                "--target-ts", Long.toString(t1AfterPostSnap),
                "--dry-run"
        }, new PrintStream(dryOut, true, StandardCharsets.UTF_8),
                new PrintStream(dryErr, true, StandardCharsets.UTF_8), cliEnv);
        assertEquals(0, dryCode, "dry-run stderr=" + dryErr);
        String dryJson = dryOut.toString(StandardCharsets.UTF_8);
        assertTrue(dryJson.contains("\"valid\":true"));
        assertTrue(dryJson.contains("\"snapshotSource\":\"ARCHIVE\""));
        assertTrue(dryJson.contains("\"selectedSnapshotId\":\"" + archivedSnapId + "\""));
        assertFalse(Files.exists(targetT1));

        // 7. 仅凭 S3 归档恢复至 T1（FLUSHALL 之前）并启动全新存储引擎验证 100% 数据一致
        ByteArrayOutputStream t1Out = new ByteArrayOutputStream();
        ByteArrayOutputStream t1Err = new ByteArrayOutputStream();
        int t1Code = PitrRestoreCli.execute(new String[]{
                "--archive-type", "s3",
                "--s3-endpoint", mockS3.endpoint(),
                "--s3-bucket", TEST_BUCKET,
                "--s3-region", TEST_REGION,
                "--s3-prefix", "prod/cluster-a",
                "--snapshot-id", "LATEST",
                "--target-ts", Long.toString(t1AfterPostSnap),
                "--target-dir", targetT1.toString()
        }, new PrintStream(t1Out, true, StandardCharsets.UTF_8),
                new PrintStream(t1Err, true, StandardCharsets.UTF_8), cliEnv);
        assertEquals(0, t1Code, "T1 restore stderr=" + t1Err);
        assertTrue(Files.isRegularFile(targetT1.resolve(PitrRecoveryReport.REPORT_FILE_NAME)));

        MemTable recoveredMemT1 = MemTable.createForTest(() -> t1AfterPostSnap, new MemoryManager(32 * 1024 * 1024));
        try (ColdStorageEngine recoveredCold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(targetT1.resolve("cold")))) {
            CheckpointManager.Checkpoint cp = CheckpointManager.read(targetT1.resolve("wal"));
            assertNotNull(cp);
            for (var e : cp.entries()) {
                recoveredMemT1.put(e.key(), e.value());
            }
            assertEquals("v0", str(recoveredMemT1.get(bytes("base:hot"))));
            assertEquals("after-snap-1", str(recoveredMemT1.get(bytes("post:k1"))));
            assertNull(recoveredMemT1.get(bytes("after:flush")));
            assertEquals("cold-v0", str(recoveredCold.get(bytes("base:cold"))));

            VectorIndexStore recoveredDefaultVec = VectorIndexStore.load(
                    targetT1.resolve("vector").resolve("default.tvif"));
            List<String> vecIds = recoveredDefaultVec.snapshot().stream().map(Embedding::id).toList();
            assertTrue(vecIds.contains("vec:base"));
            assertTrue(vecIds.contains("vec:post"));
            VectorIndexFile.IndexData docsData = VectorIndexFile.read(
                    targetT1.resolve("vector").resolve("docs.tvif"));
            assertEquals(1, docsData.embeddings().size());
        } finally {
            recoveredMemT1.close();
        }

        // 8. 仅凭 S3 归档恢复至 LATEST（跨越 FLUSHALL 屏障）并启动新实例验证
        Path targetLatest = tempDir.resolve("restored-latest");
        ByteArrayOutputStream latOut = new ByteArrayOutputStream();
        ByteArrayOutputStream latErr = new ByteArrayOutputStream();
        int latCode = PitrRestoreCli.execute(new String[]{
                "--archive-type", "s3",
                "--s3-endpoint", mockS3.endpoint(),
                "--s3-bucket", TEST_BUCKET,
                "--s3-region", TEST_REGION,
                "--s3-prefix", "prod/cluster-a",
                "--target-ts", "LATEST",
                "--target-dir", targetLatest.toString()
        }, new PrintStream(latOut, true, StandardCharsets.UTF_8),
                new PrintStream(latErr, true, StandardCharsets.UTF_8), cliEnv);
        assertEquals(0, latCode, "LATEST restore stderr=" + latErr);
        assertTrue(latOut.toString(StandardCharsets.UTF_8).contains("\"clearBarriersCrossed\": 1"));

        MemTable recoveredMemLat = MemTable.create(new MemoryManager(32 * 1024 * 1024));
        try (ColdStorageEngine recoveredCold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(targetLatest.resolve("cold")))) {
            CheckpointManager.Checkpoint cp = CheckpointManager.read(targetLatest.resolve("wal"));
            assertNotNull(cp);
            for (var e : cp.entries()) {
                recoveredMemLat.put(e.key(), e.value());
            }
            assertNull(recoveredMemLat.get(bytes("base:hot")));
            assertNull(recoveredMemLat.get(bytes("post:k1")));
            assertNull(recoveredCold.get(bytes("base:cold")));
            assertEquals("survived-latest", str(recoveredMemLat.get(bytes("after:flush"))));
            // 路径 B 独立多集合保留于基线切面
            VectorIndexFile.IndexData docsData = VectorIndexFile.read(
                    targetLatest.resolve("vector").resolve("docs.tvif"));
            assertEquals(1, docsData.embeddings().size());
        } finally {
            recoveredMemLat.close();
        }
    }

    @Test
    void s3StreamingUploadPutOnceConflictRetryAndIncompleteSnapshotShielding() throws Exception {
        S3ArchiveStore.Config s3Cfg = new S3ArchiveStore.Config(
                mockS3.endpoint(), TEST_REGION, TEST_BUCKET, "verify-edge",
                TEST_ACCESS_KEY, TEST_SECRET_KEY, true, true,
                Duration.ofSeconds(5), Duration.ofSeconds(15), 4, 15L);

        try (S3ArchiveStore s3 = new S3ArchiveStore(s3Cfg)) {
            // 1. 大文件（> 1 MB）流式上传（ofFile）与前缀切片流式上传（putFileSlice）
            Path largeFile = tempDir.resolve("large-sst.bin");
            byte[] largeBytes = new byte[1200 * 1024];
            for (int i = 0; i < largeBytes.length; i++) {
                largeBytes[i] = (byte) ((i * 31) & 0xFF);
            }
            Files.write(largeFile, largeBytes);
            String largeSha = SnapshotVerifier.sha256Hex(largeFile);

            // 注入 2 次 503 + 1 次 429 瞬态故障，验证流式 ofFile 自动退避重试并成功
            mockS3.injectTransientStatuses(503, 503, 429);
            s3.putFile("cold/000001.sst", largeFile, largeSha);
            assertTrue(s3.exists("cold/000001.sst"));

            // 切片流式上传：取前 512 KB（远大于 256 KB 阈值）
            int sliceLen = 512 * 1024;
            String sliceSha = sha256Hex(Arrays.copyOf(largeBytes, sliceLen));
            mockS3.injectTransientStatuses(503);
            s3.putFileSlice("wal/shard-00/000001.log", largeFile, sliceLen, sliceSha);
            try (var in = s3.openObject("wal/shard-00/000001.log")) {
                byte[] downloaded = in.readAllBytes();
                assertEquals(sliceLen, downloaded.length);
                assertEquals(sliceSha, sha256Hex(downloaded));
            }

            // 2. Put-Once 语义：同内容幂等返回，异内容抛 ArchiveConflictException
            s3.putFile("cold/000001.sst", largeFile, largeSha);
            Path tampered = tempDir.resolve("tampered.bin");
            Files.writeString(tampered, "different-content", StandardCharsets.UTF_8);
            String tamperedSha = SnapshotVerifier.sha256Hex(tampered);
            assertThrows(ArchiveConflictException.class, () ->
                    s3.putFile("cold/000001.sst", tampered, tamperedSha));

            // 3. 半残远端快照屏蔽：只上传 checkpoint.bin 而不上传 snapshot-manifest.json
            byte[] partialBytes = "half-uploaded".getBytes(StandardCharsets.UTF_8);
            s3.putObject("snapshots/snap-partial-001/checkpoint.bin",
                    new ByteArrayInputStream(partialBytes), partialBytes.length, sha256Hex(partialBytes));
            assertTrue(SnapshotArchiver.listArchivedSnapshots(s3).isEmpty(),
                    "Incomplete remote snapshot without snapshot-manifest.json must be completely invisible");

            // 4. 分页 ListObjectsV2 验证（mock maxKeys=3，写入 7 个对象强制 3 页翻页）
            for (int i = 0; i < 7; i++) {
                byte[] b = ("item-" + i).getBytes(StandardCharsets.UTF_8);
                s3.putObject("paging/obj-" + i + ".bin", new ByteArrayInputStream(b), b.length, sha256Hex(b));
            }
            List<String> listed = s3.listKeys("paging/");
            assertEquals(7, listed.size());
            assertEquals("paging/obj-0.bin", listed.get(0));
            assertEquals("paging/obj-6.bin", listed.get(6));

            // 5. 幂等删除
            s3.deleteObject("paging/obj-0.bin");
            s3.deleteObject("paging/obj-0.bin");
            assertFalse(s3.exists("paging/obj-0.bin"));
        }
    }

    @Test
    void cliRejectsCredentialFlagsMissingEnvAndNonEmptyTargetDir() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream psOut = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream psErr = new PrintStream(err, true, StandardCharsets.UTF_8);

        // 1. 严禁 CLI 传密钥参数 -> exit 2
        int c1 = PitrRestoreCli.execute(new String[]{
                "--archive-type", "s3", "--s3-access-key", "leaked", "--target-ts", "LATEST", "--dry-run"
        }, psOut, psErr, Map.of());
        assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, c1);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("forbidden"));

        // 2. 缺少 S3 环境变量凭据 -> exit 2
        err.reset();
        int c2 = PitrRestoreCli.execute(new String[]{
                "--archive-type", "s3",
                "--s3-endpoint", mockS3.endpoint(),
                "--s3-bucket", TEST_BUCKET,
                "--target-ts", "LATEST",
                "--dry-run"
        }, psOut, psErr, Map.of());
        assertEquals(PitrRestoreCli.EXIT_BAD_ARGS, c2);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains(PitrRestoreCli.ENV_S3_ACCESS_KEY));

        // 3. 目标目录非空 -> exit 3
        Path nonEmpty = tempDir.resolve("non-empty-target");
        Files.createDirectories(nonEmpty);
        Files.writeString(nonEmpty.resolve("existing.txt"), "do-not-overwrite", StandardCharsets.UTF_8);
        Path localArchive = tempDir.resolve("empty-local-archive");
        err.reset();
        int c3 = PitrRestoreCli.execute(new String[]{
                "--archive-type", "local",
                "--archive-dir", localArchive.toString(),
                "--snapshot-id", "LATEST",
                "--target-ts", "LATEST",
                "--target-dir", nonEmpty.toString()
        }, psOut, psErr, Map.of());
        assertEquals(PitrRestoreCli.EXIT_RECOVERY_FAILED, c3);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("TARGET_DIR_NOT_EMPTY"));
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 纯 JDK 内嵌 S3 SigV4 校验服务端：验证每笔请求的 AWS4-HMAC-SHA256 签名与 Payload SHA-256，
     * 并强制以小页大小（maxKeys=3）验证分页 ListObjectsV2。
     */
    private static final class MockSigV4S3Server implements AutoCloseable {
        private final String expectedAccessKey;
        private final String expectedSecretKey;
        private final String region;
        private final int pageSize;
        private final HttpServer server;
        private final Set<String> buckets = ConcurrentHashMap.newKeySet();
        private final ConcurrentHashMap<String, StoredObject> objects = new ConcurrentHashMap<>();
        private final List<String> recordedPutKeys = new CopyOnWriteArrayList<>();
        private final List<Integer> transientFailures = Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger totalRequests = new AtomicInteger();

        MockSigV4S3Server(String accessKey, String secretKey, String region, int pageSize) throws IOException {
            this.expectedAccessKey = accessKey;
            this.expectedSecretKey = secretKey;
            this.region = region;
            this.pageSize = pageSize;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(Executors.newCachedThreadPool());
            this.server.createContext("/", this::handle);
        }

        void start() {
            server.start();
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void injectTransientStatuses(int... statuses) {
            for (int s : statuses) {
                transientFailures.add(s);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }

        private void handle(HttpExchange ex) throws IOException {
            totalRequests.incrementAndGet();
            try {
                byte[] body = ex.getRequestBody().readAllBytes();
                if (!verifySigV4(ex, body)) {
                    sendBytes(ex, 403, "application/xml", "<Error><Code>SignatureDoesNotMatch</Code></Error>");
                    return;
                }

                Integer injected = null;
                synchronized (transientFailures) {
                    if (!transientFailures.isEmpty() && "PUT".equals(ex.getRequestMethod())) {
                        injected = transientFailures.remove(0);
                    }
                }
                if (injected != null) {
                    sendBytes(ex, injected, "text/plain", "injected transient error");
                    return;
                }

                String rawPath = ex.getRequestURI().getRawPath();
                String trimmed = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
                int slash = trimmed.indexOf('/');
                String bucket = slash < 0 ? trimmed : trimmed.substring(0, slash);
                String key = slash < 0 ? "" : URLDecoder.decode(trimmed.substring(slash + 1), StandardCharsets.UTF_8);

                String method = ex.getRequestMethod();
                if (key.isEmpty()) {
                    handleBucketRequest(ex, method, bucket);
                } else {
                    handleObjectRequest(ex, method, bucket, key, body);
                }
            } catch (Exception e) {
                sendBytes(ex, 500, "text/plain", "mock s3 error: " + e.getMessage());
            } finally {
                ex.close();
            }
        }

        private void handleBucketRequest(HttpExchange ex, String method, String bucket) throws IOException {
            switch (method) {
                case "HEAD" -> {
                    if (buckets.contains(bucket)) {
                        ex.sendResponseHeaders(200, -1);
                    } else {
                        ex.sendResponseHeaders(404, -1);
                    }
                }
                case "PUT" -> {
                    buckets.add(bucket);
                    ex.sendResponseHeaders(200, -1);
                }
                case "GET" -> {
                    if (!buckets.contains(bucket)) {
                        ex.sendResponseHeaders(404, -1);
                        return;
                    }
                    Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
                    String prefix = query.getOrDefault("prefix", "");
                    int startIdx = Integer.parseInt(query.getOrDefault("continuation-token", "0"));
                    String bucketPrefix = bucket + "/";
                    List<String> matching = new ArrayList<>();
                    for (String compositeKey : objects.keySet()) {
                        if (compositeKey.startsWith(bucketPrefix)) {
                            String objKey = compositeKey.substring(bucketPrefix.length());
                            if (objKey.startsWith(prefix)) {
                                matching.add(objKey);
                            }
                        }
                    }
                    Collections.sort(matching);
                    int endIdx = Math.min(matching.size(), startIdx + pageSize);
                    boolean truncated = endIdx < matching.size();
                    StringBuilder xml = new StringBuilder();
                    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListBucketResult>");
                    xml.append("<IsTruncated>").append(truncated).append("</IsTruncated>");
                    if (truncated) {
                        xml.append("<NextContinuationToken>").append(endIdx).append("</NextContinuationToken>");
                    }
                    for (int i = startIdx; i < endIdx; i++) {
                        xml.append("<Contents><Key>").append(escapeXml(matching.get(i))).append("</Key></Contents>");
                    }
                    xml.append("</ListBucketResult>");
                    sendBytes(ex, 200, "application/xml", xml.toString());
                }
                default -> ex.sendResponseHeaders(405, -1);
            }
        }

        private void handleObjectRequest(
                HttpExchange ex, String method, String bucket, String key, byte[] body) throws IOException {
            if (!buckets.contains(bucket)) {
                ex.sendResponseHeaders(404, -1);
                return;
            }
            String composite = bucket + "/" + key;
            switch (method) {
                case "HEAD" -> {
                    StoredObject obj = objects.get(composite);
                    if (obj == null) {
                        ex.sendResponseHeaders(404, -1);
                    } else {
                        if (obj.metaSha256() != null) {
                            ex.getResponseHeaders().set(S3ArchiveStore.HEADER_META_SHA256, obj.metaSha256());
                        }
                        ex.getResponseHeaders().set("Content-Length", Integer.toString(obj.data().length));
                        ex.sendResponseHeaders(200, -1);
                    }
                }
                case "PUT" -> {
                    String metaSha = ex.getRequestHeaders().getFirst(S3ArchiveStore.HEADER_META_SHA256);
                    objects.put(composite, new StoredObject(body, metaSha));
                    recordedPutKeys.add(key);
                    ex.sendResponseHeaders(200, -1);
                }
                case "GET" -> {
                    StoredObject obj = objects.get(composite);
                    if (obj == null) {
                        ex.sendResponseHeaders(404, -1);
                    } else {
                        if (obj.metaSha256() != null) {
                            ex.getResponseHeaders().set(S3ArchiveStore.HEADER_META_SHA256, obj.metaSha256());
                        }
                        ex.sendResponseHeaders(200, obj.data().length);
                        ex.getResponseBody().write(obj.data());
                    }
                }
                case "DELETE" -> {
                    objects.remove(composite);
                    ex.sendResponseHeaders(204, -1);
                }
                default -> ex.sendResponseHeaders(405, -1);
            }
        }

        private boolean verifySigV4(HttpExchange ex, byte[] body) throws Exception {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String amzDate = ex.getRequestHeaders().getFirst(S3ArchiveStore.HEADER_DATE);
            String payloadSha = ex.getRequestHeaders().getFirst(S3ArchiveStore.HEADER_CONTENT_SHA256);
            if (auth == null || amzDate == null || payloadSha == null) {
                return false;
            }
            String actualBodySha = sha256Hex(body);
            if (!actualBodySha.equalsIgnoreCase(payloadSha)) {
                return false;
            }
            // 解析 Authorization: AWS4-HMAC-SHA256 Credential=..., SignedHeaders=..., Signature=...
            if (!auth.startsWith("AWS4-HMAC-SHA256 ")) {
                return false;
            }
            Map<String, String> parts = new LinkedHashMap<>();
            for (String token : auth.substring("AWS4-HMAC-SHA256 ".length()).split(",")) {
                String[] kv = token.trim().split("=", 2);
                if (kv.length == 2) {
                    parts.put(kv[0].trim(), kv[1].trim());
                }
            }
            String credential = parts.get("Credential");
            String signedHeaders = parts.get("SignedHeaders");
            String providedSig = parts.get("Signature");
            if (credential == null || signedHeaders == null || providedSig == null) {
                return false;
            }
            String[] credParts = credential.split("/", 2);
            if (credParts.length != 2 || !expectedAccessKey.equals(credParts[0])) {
                return false;
            }
            String scope = credParts[1];
            String dateStamp = amzDate.substring(0, 8);
            if (!scope.equals(dateStamp + "/" + region + "/s3/aws4_request")) {
                return false;
            }

            StringBuilder canonicalHeaders = new StringBuilder();
            for (String hName : signedHeaders.split(";")) {
                String val = ex.getRequestHeaders().getFirst(hName);
                if (val == null) {
                    return false;
                }
                canonicalHeaders.append(hName).append(':').append(val.trim()).append('\n');
            }
            String canonicalUri = ex.getRequestURI().getRawPath();
            String canonicalQuery = canonicalizeRawQuery(ex.getRequestURI().getRawQuery());
            String canonicalRequest = ex.getRequestMethod() + "\n"
                    + canonicalUri + "\n"
                    + canonicalQuery + "\n"
                    + canonicalHeaders + "\n"
                    + signedHeaders + "\n"
                    + payloadSha;

            String stringToSign = "AWS4-HMAC-SHA256\n"
                    + amzDate + "\n"
                    + scope + "\n"
                    + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
            byte[] kDate = hmac(("AWS4" + expectedSecretKey).getBytes(StandardCharsets.UTF_8), dateStamp);
            byte[] kRegion = hmac(kDate, region);
            byte[] kService = hmac(kRegion, "s3");
            byte[] kSigning = hmac(kService, "aws4_request");
            String expectedSig = HexFormat.of().formatHex(hmac(kSigning, stringToSign));
            return expectedSig.equalsIgnoreCase(providedSig);
        }

        private static byte[] hmac(byte[] key, String data) throws Exception {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        }

        private static String canonicalizeRawQuery(String rawQuery) {
            if (rawQuery == null || rawQuery.isEmpty()) {
                return "";
            }
            TreeMap<String, String> sorted = new TreeMap<>();
            for (String pair : rawQuery.split("&")) {
                String[] kv = pair.split("=", 2);
                sorted.put(kv[0], kv.length > 1 ? kv[1] : "");
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                if (!sb.isEmpty()) {
                    sb.append('&');
                }
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }

        private static Map<String, String> parseQuery(String rawQuery) {
            Map<String, String> out = new LinkedHashMap<>();
            if (rawQuery == null || rawQuery.isEmpty()) {
                return out;
            }
            for (String pair : rawQuery.split("&")) {
                String[] kv = pair.split("=", 2);
                String k = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
                String v = kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "";
                out.put(k, v);
            }
            return out;
        }

        private static String escapeXml(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }

        private static void sendBytes(HttpExchange ex, int status, String contentType, String body) throws IOException {
            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.sendResponseHeaders(status, raw.length);
            ex.getResponseBody().write(raw);
        }

        private record StoredObject(byte[] data, String metaSha256) {
        }
    }
}
