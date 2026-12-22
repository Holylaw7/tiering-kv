package io.tieringkv.storage.wal;

import io.tieringkv.storage.WriteOp;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Stage 3.5（ADR-0406 P1）WAL {@code EVERY_SEC} 异步无阻塞、{@code ENOSPC} Fail-Closed 锁存自愈、
 * 优雅停机全量落盘、{@code ALWAYS} 零退化与零分配 {@code crc32cExclusive} 证伪套件。
 */
class Stage35WalAsyncEverySecFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void everySecForegroundWritesDoNotStallDuringSlowBackgroundFdatasyncAndFlushCleanlyOnShutdown() throws Exception {
        Path walDir = tempDir.resolve("wal-nonblocking-everysec");
        CountDownLatch enteredForce = new CountDownLatch(1);
        CountDownLatch releaseForce = new CountDownLatch(1);
        AtomicBoolean blockFirstForce = new AtomicBoolean(true);

        try (WALManager wal = new WALManager(new WALConfig(
                walDir, 4L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 1, WALConfig.IoMode.NIO, false))) {
            wal.setDiskIoHookForTesting(op -> {
                if ("force".equals(op) && blockFirstForce.compareAndSet(true, false)) {
                    enteredForce.countDown();
                    try {
                        releaseForce.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            byte[] payload = new byte[1024];
            Arrays.fill(payload, (byte) 'A');
            // 先写入一条触发 500ms 后的后台 force
            wal.append(WALEntry.put(System.currentTimeMillis(), keyBytes(0), payload, -1L, 0L));
            assertThat(enteredForce.await(3, TimeUnit.SECONDS))
                    .as("background wal-fsync should enter force() while holding ioLock")
                    .isTrue();

            // 后台 force() 正在持 ioLock 阻塞期间，前台连续写入 200 × 1 KiB（> 3 次 64 KiB stageBuffer 摘离）
            // 绝不可被后台 fdatasync 卡住！
            long[] latNanos = new long[200];
            for (int i = 1; i <= 200; i++) {
                long t0 = System.nanoTime();
                wal.append(WALEntry.put(System.currentTimeMillis(), keyBytes(i), payload, -1L, 0L));
                latNanos[i - 1] = System.nanoTime() - t0;
            }
            releaseForce.countDown();

            Arrays.sort(latNanos);
            double p99Ms = latNanos[197] / 1_000_000.0;
            double maxMs = latNanos[199] / 1_000_000.0;
            assertThat(p99Ms)
                    .as("foreground EVERY_SEC writes must not block behind background fdatasync (p99=%.2fms, max=%.2fms)",
                            p99Ms, maxMs)
                    .isLessThan(15.0);

            // 模拟优雅停机：flushAndForce + close 必须把所有 201 条异步记录 100% 落盘
            wal.flushAndForce();
        }

        // 重开恢复：201 条记录一条不能少
        MemTable recovered = MemTable.create();
        try (WALManager reopened = new WALManager(new WALConfig(
                walDir, 4L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 1, WALConfig.IoMode.NIO, false))) {
            RecoveryManager.RecoveryStats stats = reopened.recover(recovered);
            assertThat(stats.recordsApplied()).isEqualTo(201L);
            for (int i = 0; i <= 200; i++) {
                assertThat(recovered.get(keyBytes(i))).isNotNull().hasSize(1024);
            }
        } finally {
            recovered.close();
        }
    }

    @Test
    void backgroundEnospcLatchesFailClosedForSubsequentWritesAndHealsAfterDiskRecovery() throws Exception {
        Path walDir = tempDir.resolve("wal-bg-enospc-fail-closed");
        byte[] payload = new byte[512];
        Arrays.fill(payload, (byte) 'E');

        try (WALManager wal = new WALManager(new WALConfig(
                walDir, 4L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 1, WALConfig.IoMode.NIO, false))) {
            wal.setDiskIoHookForTesting(op -> {
                throw new IOException("No space left on device");
            });
            // 首写落入 stageBuffer，随后后台刷盘遇 ENOSPC 必须立刻锁存 Fail-Closed
            wal.append(WALEntry.put(System.currentTimeMillis(), keyBytes(1), payload, -1L, 0L));

            long deadline = System.currentTimeMillis() + 3_000L;
            while (wal.totalWriteErrors() == 0L && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertThat(wal.totalWriteErrors()).isGreaterThanOrEqualTo(1L);

            // Redline 2 核心验收：后台 ENOSPC 锁存后，后续前台单写与批写必须立即 Fail-Closed 报错，绝不静默接收丢数！
            assertThatThrownBy(() -> wal.append(WALEntry.put(System.currentTimeMillis(), keyBytes(2), payload, -1L, 0L)))
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("No space left on device");
            assertThatThrownBy(() -> wal.appendBatchAndTrack(0,
                    List.of(WriteOp.put(keyBytes(3), payload, -1L), WriteOp.put(keyBytes(4), payload, -1L)),
                    System.currentTimeMillis()))
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("No space left on device");

            // 磁盘恢复空间后：显式 flushAndForce（或下轮后台重试）成功排空先前滞留块并解除 Fail-Closed
            wal.setDiskIoHookForTesting(null);
            wal.flushAndForce();
            wal.append(WALEntry.put(System.currentTimeMillis(), keyBytes(5), payload, -1L, 0L));
            wal.flushAndForce();
        }

        // 恢复检验：被接收的 k1 与恢复后的 k5 100% 持久化，被 Fail-Closed 拒绝的 k2/k3/k4 绝不出现
        MemTable recovered = MemTable.create();
        try (WALManager reopened = new WALManager(new WALConfig(
                walDir, 4L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 1, WALConfig.IoMode.NIO, false))) {
            reopened.recover(recovered);
            assertThat(recovered.get(keyBytes(1))).isEqualTo(payload);
            assertThat(recovered.get(keyBytes(2))).isNull();
            assertThat(recovered.get(keyBytes(3))).isNull();
            assertThat(recovered.get(keyBytes(4))).isNull();
            assertThat(recovered.get(keyBytes(5))).isEqualTo(payload);
        } finally {
            recovered.close();
        }
    }

    @Test
    void alwaysFsyncPolicyRemainsStrictlySynchronousAndZeroAllocCrcMatchesStandardCrc() throws Exception {
        // 1) 零分配 crc32cExclusive 与标准 crc32c 在堆内/堆外/非零偏移下字节级一致且严格恢复 position/limit
        byte[] raw = new byte[1024];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 31 + 7);
        }
        ByteBuffer direct = ByteBuffer.allocateDirect(1024);
        direct.put(raw);
        direct.position(91);
        direct.limit(987);
        long expected = ChecksumValidator.crc32c(raw, 128, 513);
        long actualDirect = ChecksumValidator.crc32cExclusive(direct, 128, 513);
        assertThat(actualDirect).isEqualTo(expected);
        assertThat(direct.position()).isEqualTo(91);
        assertThat(direct.limit()).isEqualTo(987);

        ByteBuffer heap = ByteBuffer.wrap(raw);
        heap.position(12);
        heap.limit(900);
        assertThat(ChecksumValidator.crc32cExclusive(heap, 128, 513)).isEqualTo(expected);
        assertThat(heap.position()).isEqualTo(12);
        assertThat(heap.limit()).isEqualTo(900);

        // 2) ALWAYS 策略零退化：每次单写与批写严格同步 fdatasync
        Path alwaysDir = tempDir.resolve("wal-always-strict");
        try (WALManager wal = new WALManager(new WALConfig(
                alwaysDir, 4L << 20, WALConfig.FsyncPolicy.ALWAYS, 2, WALConfig.IoMode.NIO, false))) {
            long before = wal.totalFsyncCount();
            wal.append(WALEntry.put(System.currentTimeMillis(), keyBytes(10), "v10".getBytes(StandardCharsets.UTF_8), -1L, 0L));
            assertThat(wal.totalFsyncCount()).isEqualTo(before + 1L);

            List<WriteOp> ops = new ArrayList<>();
            ops.add(WriteOp.put(keyBytes(11), "v11".getBytes(StandardCharsets.UTF_8), -1L));
            ops.add(WriteOp.put(keyBytes(12), "v12".getBytes(StandardCharsets.UTF_8), -1L));
            long tok = wal.appendBatchAndTrack(0, ops, System.currentTimeMillis());
            wal.completeApply(0, tok);
            assertThat(wal.totalFsyncCount()).isEqualTo(before + 2L);
        }
    }

    private static byte[] keyBytes(int idx) {
        return String.format("s35p1:%05d", idx).getBytes(StandardCharsets.UTF_8);
    }
}
