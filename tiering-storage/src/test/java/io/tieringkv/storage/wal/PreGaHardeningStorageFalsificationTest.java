package io.tieringkv.storage.wal;

import io.tieringkv.memory.CgroupMemoryAutopilot;
import io.tieringkv.memory.CgroupMemorySnapshot;
import io.tieringkv.memory.MemoryAutopilotMode;
import io.tieringkv.storage.WriteOp;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 发版前 4 项轻量边界加固（storage 侧 3 项）Red -> Green 证伪单测：
 * <ol>
 *   <li>{@code WALShard} {@code forceRotate}：段尾空间不足且 {@code endOff < maxSegmentBytes} 时由后台异步段滚动，
 *       严禁前台线程同步执行 {@code rotate / forceMetadata}（根治 P16 SET P99 = 74 ms）；</li>
 *   <li>{@code ColdStorageEngine.tableSlots} 必须声明为 {@code volatile}，保障 ARM64 弱内存模型安全发布；</li>
 *   <li>{@code FsyncPolicy.NO} 慢路径遇瞬时 {@code ENOSPC} 且 {@code pendingFlushes} 为空后，磁盘恢复时自动自愈解封。</li>
 * </ol>
 */
class PreGaHardeningStorageFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void everySecSegmentBoundaryRotatesAsynchronouslyWithoutForegroundForceOrRotate() throws Exception {
        Path walDir = tempDir.resolve("wal-force-rotate");
        // 小段上限（4 KiB），确保多次跨段边界；每条 ~300 B，段尾必然出现 endOff < 4096 且 endOff + needed > 4096
        WALConfig cfg = new WALConfig(
                walDir, 4096L, WALConfig.FsyncPolicy.EVERY_SEC, 1, WALConfig.IoMode.NIO, false);
        Thread fgThread = Thread.currentThread();
        List<String> fgIoOps = new CopyOnWriteArrayList<>();
        List<String> bgRotates = new CopyOnWriteArrayList<>();

        try (WALManager wal = new WALManager(cfg)) {
            wal.setDiskIoHookForTesting(op -> {
                if (Thread.currentThread() == fgThread && ("rotate".equals(op) || "force".equals(op))) {
                    fgIoOps.add(op);
                } else if ("rotate".equals(op)) {
                    bgRotates.add(Thread.currentThread().getName());
                }
            });

            byte[] payload = new byte[256];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) ('A' + (i % 26));
            }
            // 单条路径 + 批量路径合计写入 ~24 KiB（跨越 ~6 个 4 KiB 段边界）
            for (int i = 0; i < 40; i++) {
                byte[] key = ("fg-single-" + i).getBytes(StandardCharsets.UTF_8);
                wal.append(new WALEntry(WALEntry.Operation.PUT, System.currentTimeMillis(), key, payload, -1L, i + 1));
            }
            for (int b = 0; b < 10; b++) {
                List<WriteOp> batch = new ArrayList<>(4);
                for (int j = 0; j < 4; j++) {
                    byte[] key = ("fg-batch-" + b + "-" + j).getBytes(StandardCharsets.UTF_8);
                    batch.add(WriteOp.put(key, payload, -1L));
                }
                long tok = wal.appendBatchAndTrack(0, batch, System.currentTimeMillis());
                wal.completeApply(0, tok);
            }

            // 等待后台 wal-fsync 完成异步滚动落盘
            long deadline = System.currentTimeMillis() + 3_000L;
            while (wal.totalPendingCutChunksForTesting() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            // 移除钩子后再由主线程执行最终 flushAndForce，避免计入关停前刷盘
            wal.setDiskIoHookForTesting(null);
            wal.flushAndForce();
        }

        assertThat(fgIoOps)
                .as("EVERY_SEC foreground thread must NEVER synchronously execute rotate/force at segment boundaries")
                .isEmpty();
        assertThat(bgRotates)
                .as("Segment rotations must occur asynchronously on background wal-fsync thread")
                .isNotEmpty();

        // 完整恢复校验：全部 80 条记录跨多段 100% 无损恢复
        try (MemTable recovered = MemTable.create(new MemoryManager(64L << 20))) {
            try (WALManager wal2 = new WALManager(cfg)) {
                wal2.recover(recovered);
            }
            assertThat(recovered.size()).isEqualTo(80);
            for (int i = 0; i < 40; i++) {
                assertThat(recovered.get(("fg-single-" + i).getBytes(StandardCharsets.UTF_8))).isNotNull();
            }
            for (int b = 0; b < 10; b++) {
                for (int j = 0; j < 4; j++) {
                    assertThat(recovered.get(("fg-batch-" + b + "-" + j).getBytes(StandardCharsets.UTF_8))).isNotNull();
                }
            }
        }
    }

    @Test
    void coldStorageTableSlotsFieldIsVolatileForArm64SafePublication() throws Exception {
        Field field = ColdStorageEngine.class.getDeclaredField("tableSlots");
        assertThat(Modifier.isVolatile(field.getModifiers()))
                .as("ColdStorageEngine.tableSlots must be volatile for lock-free readers on weak memory models (ARM64)")
                .isTrue();
    }

    @Test
    void fsyncPolicyNoSelfHealsAfterSlowPathEnospcWithEmptyPendingFlushes() throws Exception {
        Path walDir = tempDir.resolve("wal-no-enospc-heal");
        WALConfig cfg = new WALConfig(
                walDir, 8L << 20, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        AtomicBoolean injectEnospc = new AtomicBoolean(true);

        try (WALManager wal = new WALManager(cfg)) {
            wal.setDiskIoHookForTesting(op -> {
                if (injectEnospc.get()) {
                    throw new IOException("No space left on device (injected)");
                }
            });

            // 1) 在 pendingFlushes 为空时发送 > 64 KiB 大记录走慢路径触发 ENOSPC
            byte[] largeVal = new byte[80 * 1024];
            assertThatThrownBy(() -> wal.append(new WALEntry(
                    WALEntry.Operation.PUT, System.currentTimeMillis(),
                    "big-fail".getBytes(StandardCharsets.UTF_8), largeVal, -1L, 1L)))
                    .isInstanceOf(WalWriteException.class);
            assertThat(wal.totalPendingCutChunksForTesting()).isZero();

            // 2) 磁盘仍满期间保持 Fail-Closed
            assertThatThrownBy(() -> wal.append(new WALEntry(
                    WALEntry.Operation.PUT, System.currentTimeMillis(),
                    "small-blocked".getBytes(StandardCharsets.UTF_8), "v".getBytes(StandardCharsets.UTF_8), -1L, 2L)))
                    .isInstanceOf(WalWriteException.class);

            // 3) 释放磁盘空间后，后台 flusher 在 <= 2s 内自动探测恢复并解封 FsyncPolicy.NO 分片
            injectEnospc.set(false);
            AtomicReference<Throwable> lastErr = new AtomicReference<>();
            boolean healed = false;
            long deadline = System.currentTimeMillis() + 2_500L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    wal.append(new WALEntry(
                            WALEntry.Operation.PUT, System.currentTimeMillis(),
                            "healed-key".getBytes(StandardCharsets.UTF_8), "ok".getBytes(StandardCharsets.UTF_8), -1L, 3L));
                    healed = true;
                    break;
                } catch (WalWriteException ex) {
                    lastErr.set(ex);
                    Thread.sleep(50L);
                }
            }
            assertThat(healed)
                    .as("FsyncPolicy.NO shard must auto-heal latchedBgError after disk recovery; lastErr=%s", lastErr.get())
                    .isTrue();
            wal.flushAndForce();
        }
    }

    @Test
    void purePageCacheElevatedUsesTargetedReleaseAndWorkingSetUsesFullFadvise() throws Exception {
        long limit = 1024L << 20;
        CgroupMemorySnapshot initial = new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V2, limit, -1L, 400L << 20, 350L << 20,
                300L << 20, 100L << 20, 50L << 20, 0L, 0L, "/sys/fs/cgroup", null);
        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(initial);
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        List<Long> fadviseTargets = new ArrayList<>();

        try (CgroupMemoryAutopilot ap = CgroupMemoryAutopilot.withTargetedFadvise(
                MemoryAutopilotMode.AUTO,
                initial,
                probe::get,
                null,
                null,
                () -> 0L,
                () -> 1L,
                () -> { },
                fadviseTargets::add,
                ignored -> { },
                fakeNanos::get,
                1000L,
                TimeUnit.SECONDS.toNanos(2L),
                TimeUnit.SECONDS.toNanos(5L))) {
            // 1) 纯页缓存触顶（ws=58% < 80%, total=97% >= 95%）-> 传递正数目标字节精准卸压，不传 0 全量洗空
            probe.set(new CgroupMemorySnapshot(
                    CgroupMemorySnapshot.CgroupVersion.V2, limit, -1L, 990L << 20, 595L << 20,
                    200L << 20, 790L << 20, 395L << 20, 0L, 0L, "/sys/fs/cgroup", null));
            assertThat(ap.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.ELEVATED);
            assertThat(fadviseTargets).hasSize(1);
            assertThat(fadviseTargets.get(0)).isGreaterThan(0L).isLessThan(limit / 2L);

            // 2) 10s 后仍在纯页缓存触顶但受 30s 长冷却保护 -> 不重复洗盘
            fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(10L));
            ap.evaluateOnce();
            assertThat(fadviseTargets).hasSize(1);

            // 3) 真实工作集升至 82%（>= 80%）且已过 5s 常规冷却 -> 立即切回 0L（全量 fadvise）兜底防 OOM
            probe.set(new CgroupMemorySnapshot(
                    CgroupMemorySnapshot.CgroupVersion.V2, limit, -1L, 990L << 20, 840L << 20,
                    640L << 20, 350L << 20, 150L << 20, 0L, 0L, "/sys/fs/cgroup", null));
            ap.evaluateOnce();
            assertThat(fadviseTargets).hasSize(2);
            assertThat(fadviseTargets.get(1)).isZero();
        }

        // 覆盖 ColdStorageEngine.adviseOldestOpenTablesDontNeedAsync(targetBytes) 正数/零/空表分支
        Path coldDir = tempDir.resolve("cold-oldest-fadvise");
        try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            assertThat(cold.adviseOldestOpenTablesDontNeedAsync(64L << 20)).isGreaterThanOrEqualTo(0);
            byte[] val = new byte[4096];
            long now = System.currentTimeMillis();
            for (int t = 0; t < 2; t++) {
                List<KeyValueEntry> batch = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    byte[] k = ("k-" + t + "-" + i).getBytes(StandardCharsets.UTF_8);
                    batch.add(new KeyValueEntry(k, val, now, now, -1L, (t * 8L) + i + 1L, false, k.length + val.length));
                }
                cold.writeTable(batch);
            }
            assertThat(cold.adviseOldestOpenTablesDontNeedAsync(1024L)).isGreaterThanOrEqualTo(0);
            assertThat(cold.adviseOldestOpenTablesDontNeedAsync(65536L)).isGreaterThanOrEqualTo(0);
            assertThat(cold.adviseOldestOpenTablesDontNeedAsync(10L << 20)).isGreaterThanOrEqualTo(0);
            assertThat(cold.adviseOldestOpenTablesDontNeedAsync(0L)).isGreaterThanOrEqualTo(0);
        }
    }
}
