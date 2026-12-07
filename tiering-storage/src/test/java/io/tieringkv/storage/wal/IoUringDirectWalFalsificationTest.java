package io.tieringkv.storage.wal;

import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 2（Wave 9B / ADR-0393）跨分片集中式 {@code O_DIRECT} {@code io_uring} WAL 证伪测试：
 * <ul>
 *   <li>双架构（{@code amd64} / {@code aarch64}）ABI 常量与 errno 分类验证（全平台运行）；</li>
 *   <li>两级探针无感降级验证（模拟 {@code seccomp_eperm} + 真实 Linux {@code tmpfs} {@code fs_direct_unsupported}）；</li>
 *   <li>反永久挂起守卫验证（提交环线程异常退出时必须唤醒全部在途与排队分片写线程）；</li>
 *   <li>真实 Linux {@code ext4} 16 分片并发 {@code ALWAYS}/{@code EVERY_SEC}、跨 4 KiB 尾页续写、
 *       {@code P1-07} 写屏障 FIFO 排空、{@code WalArchiver} 零尾剥离与崩溃恢复全链路验证。</li>
 * </ul>
 */
class IoUringDirectWalFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void dualArchAbiAndErrnoClassificationAreExact() {
        IoUringNative.ArchAbi x86 = IoUringNative.resolveArchAbi("amd64");
        assertThat(x86).isNotNull();
        assertThat(x86.oDirectFlag()).isEqualTo(0x4000);
        assertThat(x86.sysOpenAt()).isEqualTo(257);
        assertThat(x86.sysClose()).isEqualTo(3);

        IoUringNative.ArchAbi arm = IoUringNative.resolveArchAbi("aarch64");
        assertThat(arm).isNotNull();
        assertThat(arm.oDirectFlag()).isEqualTo(0x10000);
        assertThat(arm.sysOpenAt()).isEqualTo(56);
        assertThat(arm.sysClose()).isEqualTo(57);
        assertThat(IoUringNative.resolveArchAbi("arm64")).isEqualTo(arm);
        assertThat(IoUringNative.resolveArchAbi("riscv64")).isNull();
        assertThat(IoUringNative.resolveArchAbi(null)).isNull();

        assertThat(IoUringNative.isLinuxOs("Linux")).isTrue();
        assertThat(IoUringNative.isLinuxOs("Windows 11")).isFalse();
        assertThat(IoUringNative.isLinuxOs(null)).isFalse();

        assertThat(IoUringNative.classifySetupErrno(IoUringNative.ERRNO_ENOSYS)).isEqualTo("kernel_enosys");
        assertThat(IoUringNative.classifySetupErrno(IoUringNative.ERRNO_EPERM)).isEqualTo("seccomp_eperm");
        assertThat(IoUringNative.classifySetupErrno(IoUringNative.ERRNO_EACCES)).isEqualTo("seccomp_eperm");
        assertThat(IoUringNative.classifySetupErrno(IoUringNative.ERRNO_ENOMEM)).isEqualTo("memlock_enomem");
        assertThat(IoUringNative.classifySetupErrno(IoUringNative.ERRNO_EINVAL)).isEqualTo("ring_init_failed");

        assertThat(IoUringNative.isDirectUnsupportedErrno(IoUringNative.ERRNO_EINVAL)).isTrue();
        assertThat(IoUringNative.isDirectUnsupportedErrno(IoUringNative.ERRNO_EOPNOTSUPP)).isTrue();
        assertThat(IoUringNative.isDirectUnsupportedErrno(IoUringNative.ERRNO_ENOMEM)).isFalse();

        assertThat(WALConfig.IoMode.parse("io_uring_direct")).isEqualTo(WALConfig.IoMode.IO_URING_DIRECT);
        assertThat(WALConfig.IoMode.parse("io-uring-direct")).isEqualTo(WALConfig.IoMode.IO_URING_DIRECT);
        assertThat(WALConfig.IoMode.parse("AUTO")).isEqualTo(WALConfig.IoMode.AUTO);
        assertThat(WALConfig.IoMode.parse("direct")).isEqualTo(WALConfig.IoMode.DIRECT);
        assertThatThrownBy(() -> WALConfig.IoMode.parse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WALConfig.IoMode.parse("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WALConfig.IoMode.parse("unknown")).isInstanceOf(IllegalArgumentException.class);
        assertThat(IoUringWalSubmitter.computeRingDepth(1)).isEqualTo(64);
        assertThat(IoUringWalSubmitter.computeRingDepth(16)).isEqualTo(64);
        assertThat(IoUringWalSubmitter.computeRingDepth(32)).isEqualTo(128);
        assertThat(IoUringWalSubmitter.computeRingDepth(64)).isEqualTo(256);
    }

    @Test
    void fallsBackSeamlesslyToNioWhenLevel1ProbeRejected() throws Exception {
        Path walDir = tempDir.resolve("fallback-wal");
        IoUringWalSubmitter.testForcedFailureReason = "seccomp_eperm";
        try {
            WALConfig cfg = new WALConfig(
                    walDir, 64 * 1024, WALConfig.FsyncPolicy.ALWAYS,
                    4, WALConfig.IoMode.IO_URING_DIRECT, true);
            try (WALManager wal = new WALManager(cfg)) {
                assertThat(wal.configuredIoMode()).isEqualTo(WALConfig.IoMode.IO_URING_DIRECT);
                assertThat(wal.activeIoMode()).isEqualTo("nio");
                assertThat(wal.activeIoBackend()).isEqualTo("nio");
                assertThat(wal.ioFallbackReason()).isEqualTo("seccomp_eperm");
                assertThat(wal.isIoUringActive()).isFalse();
                assertThat(wal.ioUringRingDepth()).isEqualTo(0);
                assertThat(wal.ioUringSubmissionsTotal()).isEqualTo(0L);
                assertThat(wal.ioUringSqesTotal()).isEqualTo(0L);

                for (int i = 0; i < 40; i++) {
                    wal.append(WALEntry.put(
                            System.currentTimeMillis(),
                            ("fb-k-" + i).getBytes(StandardCharsets.UTF_8),
                            ("fb-v-" + i).getBytes(StandardCharsets.UTF_8),
                            -1L, i + 1L));
                }
            }

            try (MemTable recovered = MemTable.create();
                 WALManager wal2 = new WALManager(new WALConfig(
                         walDir, 64 * 1024, WALConfig.FsyncPolicy.EVERY_SEC,
                         4, WALConfig.IoMode.NIO, false))) {
                wal2.recover(recovered);
                for (int i = 0; i < 40; i++) {
                    byte[] val = recovered.get(("fb-k-" + i).getBytes(StandardCharsets.UTF_8));
                    assertThat(val).isEqualTo(("fb-v-" + i).getBytes(StandardCharsets.UTF_8));
                }
            }
        } finally {
            IoUringWalSubmitter.testForcedFailureReason = null;
        }
    }

    @Test
    void ringThreadFatalCrashUnparksAllWaitersWithoutHang() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch releaseCrash = new CountDownLatch(1);
        try (IoUringWalSubmitter submitter = IoUringWalSubmitter.createForTesting(64, (batch, count) -> {
            entered.countDown();
            releaseCrash.await(5, TimeUnit.SECONDS);
            throw new IllegalStateException("simulated fatal ring error");
        })) {
            assertThat(submitter.ringDepth()).isEqualTo(64);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Future<Throwable>> futures = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    final int fd = i + 10;
                    futures.add(pool.submit(() -> {
                        try {
                            submitter.writeDirect(fd, 4096L, 4096, 0L, true);
                            return null;
                        } catch (Throwable t) {
                            return t;
                        }
                    }));
                }
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                // 留一点窗口让其余线程也入队后触发崩溃
                Thread.sleep(30);
                releaseCrash.countDown();

                for (Future<Throwable> f : futures) {
                    Throwable thrown = f.get(5, TimeUnit.SECONDS);
                    assertThat(thrown).isInstanceOf(IOException.class);
                }
                assertThat(submitter.isRingExitedForTesting()).isTrue();
                assertThat(submitter.submissionsTotal()).isGreaterThanOrEqualTo(1L);
                assertThat(submitter.sqesTotal()).isGreaterThanOrEqualTo(1L);

                // 环线程退出后的后续提交必须立即快速失败，严禁 park
                assertThatThrownBy(() -> submitter.fsync(10, true))
                        .isInstanceOf(IOException.class);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void ringBatchLoopHandlesConcurrentWritesAndCleanClose() throws Exception {
        try (IoUringWalSubmitter submitter = IoUringWalSubmitter.createForTesting(64, (batch, count) -> {
            for (int i = 0; i < count; i++) {
                IoUringWalSubmitter.IoTask task = batch[i];
                task.complete(task.length > 0 ? task.length : 0);
            }
        })) {
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<Void>> futures = new ArrayList<>();
                for (int t = 0; t < 8; t++) {
                    final int fd = t + 1;
                    futures.add(pool.submit(() -> {
                        for (int i = 0; i < 50; i++) {
                            int n = submitter.writeDirect(fd, 4096L, 4096, (long) i * 4096L, true);
                            assertThat(n).isEqualTo(4096);
                        }
                        submitter.fsync(fd, true);
                        return null;
                    }));
                }
                for (Future<Void> f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
                assertThat(submitter.sqesTotal()).isEqualTo(8L * 51L);
                assertThat(submitter.submissionsTotal()).isGreaterThan(0L);
            } finally {
                pool.shutdownNow();
            }
        }

        // 负 errno 结果必须转换为 IOException（写失败 + fsync 失败）且 close() 幂等安全
        try (IoUringWalSubmitter errSubmitter = IoUringWalSubmitter.createForTesting(64, (batch, count) -> {
            for (int i = 0; i < count; i++) {
                batch[i].complete(-IoUringNative.ERRNO_EINVAL);
            }
        })) {
            assertThatThrownBy(() -> errSubmitter.writeDirect(1, 4096L, 4096, 0L, true))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("errno=22");
            assertThatThrownBy(() -> errSubmitter.fsync(1, false))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("errno=22");
            errSubmitter.close(); // 二次 close（try-with-resources 将再调用一次）验证幂等
        }
    }

    @Test
    void level2ProbeRejectsUnsupportedFsAndCleansProbeFile() throws Exception {
        assertThat(IoUringWalSubmitter.isPseudoFsWithoutDirectIo("tmpfs")).isTrue();
        assertThat(IoUringWalSubmitter.isPseudoFsWithoutDirectIo("9p")).isTrue();
        assertThat(IoUringWalSubmitter.isPseudoFsWithoutDirectIo("ext4")).isFalse();
        assertThat(IoUringWalSubmitter.isPseudoFsWithoutDirectIo(null)).isFalse();

        Assumptions.assumeTrue(IoUringNative.isLinuxOs(System.getProperty("os.name")), "Linux only");
        // 仅当宿主机 Level 1 允许 io_uring_setup 时，才会进入 Level 2 证伪
        Path ext4Dir = findRealDirectCapableDir();
        Assumptions.assumeTrue(ext4Dir != null, "Host does not support Level 1 io_uring_setup");
        try {
            // 1) 在 ext4 上通过 Level 2 errno 注入验证 EINVAL -> fs_direct_unsupported + 探针零残留
            IoUringWalSubmitter.testForcedLevel2ProbeErrno = IoUringNative.ERRNO_EINVAL;
            try {
                Path injectedWal = ext4Dir.resolve("einval-wal");
                WALConfig cfg = new WALConfig(
                        injectedWal, 64 * 1024, WALConfig.FsyncPolicy.ALWAYS,
                        4, WALConfig.IoMode.IO_URING_DIRECT, true);
                try (WALManager wal = new WALManager(cfg)) {
                    assertThat(wal.activeIoMode()).isEqualTo("nio");
                    assertThat(wal.ioFallbackReason()).isEqualTo("fs_direct_unsupported");
                    assertThat(wal.isIoUringActive()).isFalse();
                    try (Stream<Path> files = Files.list(injectedWal)) {
                        assertThat(files.map(p -> p.getFileName().toString()))
                                .noneMatch(name -> name.startsWith(".wal-iouring-probe-"));
                    }
                }
            } finally {
                IoUringWalSubmitter.testForcedLevel2ProbeErrno = 0;
            }

            // 2) 若宿主机存在真实 tmpfs(/tmp) 或 9p(target) 挂载点，执行无注入真机证伪
            Path pseudoRoot = null;
            for (Path candidate : List.of(Path.of("/tmp"), Path.of("target").toAbsolutePath())) {
                if (Files.isDirectory(candidate) && Files.isWritable(candidate)
                        && IoUringWalSubmitter.isPseudoFsWithoutDirectIo(Files.getFileStore(candidate).type())) {
                    pseudoRoot = candidate;
                    break;
                }
            }
            if (pseudoRoot != null) {
                Path unsupportedWal = Files.createTempDirectory(pseudoRoot, "tkv-iouring-pseudo-");
                try {
                    WALConfig cfg = new WALConfig(
                            unsupportedWal, 64 * 1024, WALConfig.FsyncPolicy.ALWAYS,
                            4, WALConfig.IoMode.IO_URING_DIRECT, true);
                    try (WALManager wal = new WALManager(cfg)) {
                        assertThat(wal.activeIoMode()).isEqualTo("nio");
                        assertThat(wal.ioFallbackReason()).isEqualTo("fs_direct_unsupported");
                        assertThat(wal.isIoUringActive()).isFalse();
                        try (Stream<Path> files = Files.list(unsupportedWal)) {
                            assertThat(files.map(p -> p.getFileName().toString()))
                                    .noneMatch(name -> name.startsWith(".wal-iouring-probe-"));
                        }
                        wal.append(WALEntry.put(
                                System.currentTimeMillis(),
                                "unsupported-fs-k".getBytes(StandardCharsets.UTF_8),
                                "unsupported-fs-v".getBytes(StandardCharsets.UTF_8),
                                -1L, 1L));
                    }
                } finally {
                    deleteTree(unsupportedWal);
                }
            }
        } finally {
            deleteTree(ext4Dir);
        }
    }

    @Test
    void realExt4SixteenShardIoUringDirectEndToEndBarrierArchiveRecoveryAndFaultUnpark() throws Exception {
        Path baseDir = findRealDirectCapableDir();
        Assumptions.assumeTrue(baseDir != null,
                "Real Linux ext4 + io_uring_setup + O_DIRECT not available on this host/container");
        Path walDir = baseDir.resolve("wal");
        Path archiveDir = baseDir.resolve("archive");
        try {
            Map<String, byte[]> expected = new ConcurrentHashMap<>();
            WALConfig cfg = new WALConfig(
                    walDir, 32 * 1024, WALConfig.FsyncPolicy.ALWAYS,
                    16, WALConfig.IoMode.IO_URING_DIRECT, true);

            try (WALManager wal = new WALManager(cfg)) {
                assertThat(wal.configuredIoMode()).isEqualTo(WALConfig.IoMode.IO_URING_DIRECT);
                assertThat(wal.activeIoMode()).isEqualTo("io_uring_direct");
                assertThat(wal.activeIoBackend()).isEqualTo("io_uring-direct");
                assertThat(wal.ioFallbackReason()).isEqualTo("none");
                assertThat(wal.isIoUringActive()).isTrue();
                assertThat(wal.ioUringRingDepth()).isGreaterThanOrEqualTo(64);

                // 1) 16 线程并发 ALWAYS 写入（混合非对齐长度 + 跨 4 KiB 负载 + 触发多段轮转）
                ExecutorService pool = Executors.newFixedThreadPool(16);
                try {
                    CountDownLatch startGate = new CountDownLatch(1);
                    List<Future<Void>> futures = new ArrayList<>();
                    int[] sizes = {17, 73, 311, 1029, 5003};
                    for (int t = 0; t < 16; t++) {
                        final int tid = t;
                        futures.add(pool.submit(() -> {
                            startGate.await(5, TimeUnit.SECONDS);
                            for (int i = 0; i < 60; i++) {
                                String k = "u16-t" + tid + "-i" + i;
                                byte[] v = new byte[sizes[(tid + i) % sizes.length]];
                                Arrays.fill(v, (byte) ('a' + ((tid + i) % 26)));
                                wal.append(WALEntry.put(
                                        System.currentTimeMillis(),
                                        k.getBytes(StandardCharsets.UTF_8), v, -1L, i + 1L));
                                expected.put(k, v);
                            }
                            return null;
                        }));
                    }
                    startGate.countDown();
                    for (Future<Void> f : futures) {
                        f.get(30, TimeUnit.SECONDS);
                    }
                } finally {
                    pool.shutdownNow();
                }

                // 证明跨分片集中提交环确实发生了多 SQE 批量聚合（sqesTotal > submissionsTotal）
                assertThat(wal.ioUringSubmissionsTotal()).isGreaterThan(0L);
                assertThat(wal.ioUringSqesTotal()).isGreaterThan(wal.ioUringSubmissionsTotal());

                // 2) 切换 EVERY_SEC + 验证 P1-07 L3 零磁盘 I/O 一致切面屏障与 FIFO 排空
                wal.setFsyncPolicy(WALConfig.FsyncPolicy.EVERY_SEC);
                for (int i = 0; i < 64; i++) {
                    String k = "cut-pre-" + i;
                    byte[] v = ("pre-val-" + i).getBytes(StandardCharsets.UTF_8);
                    wal.append(WALEntry.put(
                            System.currentTimeMillis(),
                            k.getBytes(StandardCharsets.UTF_8), v, -1L, i + 1L));
                    expected.put(k, v);
                }
                WALManager.ConsistentCutResult<WALManager.WalCutState> cut =
                        wal.runUnderConsistentCutBarrierTimed(state -> state);
                assertThat(cut.value().shardCount()).isEqualTo(16);
                wal.flushPendingCutBuffersAndForce();
                assertThat(wal.totalPendingCutChunksForTesting()).isEqualTo(0);

                // 3) 强制封口并验证 WalArchiver 对 io_uring_direct 预分配段做 CRC32C 校验与零尾剥离
                for (int s = 0; s < 16; s++) {
                    wal.rotateShardForArchive(s, false);
                }
                try (WalArchiver archiver = new WalArchiver(wal, new LocalFilesystemArchiveStore(archiveDir))) {
                    WalArchiver.ArchiveRunStats arStats = archiver.archiveNow(false, false);
                    assertThat(arStats.segmentsArchived()).isGreaterThanOrEqualTo(16);
                    assertThat(arStats.bytesArchived()).isGreaterThan(0L);
                }
            }

            // 4) 重启重开（验证非对齐 4 KiB 尾页 loadTailPage 无缝续写）
            try (WALManager reopened = new WALManager(cfg)) {
                assertThat(reopened.isIoUringActive()).isTrue();
                for (int i = 0; i < 48; i++) {
                    String k = "reopen-tail-" + i;
                    byte[] v = ("tail-stitch-" + i).getBytes(StandardCharsets.UTF_8);
                    reopened.append(WALEntry.put(
                            System.currentTimeMillis(),
                            k.getBytes(StandardCharsets.UTF_8), v, -1L, i + 1L));
                    expected.put(k, v);
                }
            }

            // 5) 全量崩溃恢复逐键核对字节一致性
            try (MemTable recovered = MemTable.create();
                 WALManager recoveryWal = new WALManager(cfg)) {
                RecoveryManager.RecoveryStats stats = recoveryWal.recover(recovered);
                assertThat(stats.recordsApplied()).isGreaterThanOrEqualTo(expected.size());
                for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
                    byte[] actual = recovered.get(entry.getKey().getBytes(StandardCharsets.UTF_8));
                    assertThat(actual)
                            .as("key=%s", entry.getKey())
                            .isEqualTo(entry.getValue());
                }

                // 6) 真实内核环线程注入致命错误：验证并发分片写入快速失败、绝不挂死
                recoveryWal.ioUringSubmitterForTesting()
                        .injectFatalRingErrorForTesting(new RuntimeException("injected real-ring crash"));
                assertThatThrownBy(() -> recoveryWal.append(WALEntry.put(
                        System.currentTimeMillis(),
                        "crash-probe".getBytes(StandardCharsets.UTF_8),
                        "v".getBytes(StandardCharsets.UTF_8), -1L, 1L)))
                        .isInstanceOf(WalWriteException.class);
            }
        } finally {
            deleteTree(baseDir);
        }
    }

    private static Path findRealDirectCapableDir() {
        if (!IoUringNative.isLinuxOs(System.getProperty("os.name"))) {
            return null;
        }
        List<Path> candidates = List.of(Path.of("/var/tmp"), Path.of(System.getProperty("java.io.tmpdir", "/tmp")));
        for (Path root : candidates) {
            if (!Files.isDirectory(root) || !Files.isWritable(root)) {
                continue;
            }
            Path probeDir = null;
            try {
                probeDir = Files.createTempDirectory(root, "tkv-iouring-ext4-");
                IoUringWalSubmitter.ProbeResult probe = IoUringWalSubmitter.tryCreate(probeDir, 16);
                if (probe.isActive()) {
                    probe.submitter().close();
                    return probeDir;
                }
                deleteTree(probeDir);
            } catch (IOException ignored) {
                if (probeDir != null) {
                    deleteTree(probeDir);
                }
            }
        }
        return null;
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
