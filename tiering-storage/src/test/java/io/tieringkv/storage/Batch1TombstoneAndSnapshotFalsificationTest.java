package io.tieringkv.storage;

import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.memory.TimeSource;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.tiering.TieringController;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALEntry;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Batch 1 (ADR-0403) Step 1 证伪单测：覆盖 B1-P0-1、B1-P0-2、B1-P0-3、B1-P1-1。
 */
class Batch1TombstoneAndSnapshotFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * B1-P0-1: 冷层存旧值 -> DEL 写 WAL 但 cold.pending 未刷盘即崩溃 -> 重启 #1 从 WAL 恢复 tombstone ->
     * 执行 WALManager.checkpoint(memTable) 推进位点并裁剪旧 WAL -> 重启 #2 绝不可复活冷层旧值。
     */
    @Test
    void b1_p0_1_walReplayDeleteTombstoneSurvivesCheckpointAndSecondRestart() throws Exception {
        Path walDir = tempDir.resolve("p01-wal");
        Path coldDir = tempDir.resolve("p01-cold");
        Path migDir = tempDir.resolve("p01-mig");
        byte[] key = bytes("cold-del-key");
        byte[] oldVal = bytes("ancient-cold-value");

        WALConfig walCfg = new WALConfig(walDir, 4096L, WALConfig.FsyncPolicy.ALWAYS, 1, WALConfig.IoMode.NIO, false);

        // 1) 写入冷层 SSTable，并写 WAL DELETE（模拟冷层 pending 在崩溃前未 flushPending）
        try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             WALManager wal = new WALManager(walCfg);
             MemTable mem = MemTable.create()) {
            cold.writeTable(List.of(KeyValueEntry.live(key, oldVal, System.currentTimeMillis(), -1L, 1L)));
            wal.append(WALEntry.delete(System.currentTimeMillis(), key, 2L));
            wal.flushAndForce();
        }

        // 2) 重启 #1：WAL 恢复 tombstone -> 打开冷层与 TieringController -> 写填充数据滚段 + checkpoint 裁剪旧 WAL
        try (WALManager wal = new WALManager(walCfg);
             MemTable mem = MemTable.create();
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             TieringController tiering = new TieringController(
                     TieringController.Config.defaults(migDir), mem.memoryManager(), mem, wal, cold)) {
            wal.recover(mem);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            assertThat(tiered.get(key)).isNull();

            // 写入大量其他键推动 WAL 滚段，使包含 DELETE 的 000001.log 成为旧封闭段
            for (int i = 0; i < 64; i++) {
                tiered.put(bytes("pad-" + i), new byte[256]);
            }
            wal.flushAndForce();
            wal.checkpoint(mem);
        }

        // 3) 重启 #2：加载 checkpoint.bin + 重放剩余 WAL + 打开冷层 -> 已被删键绝不可复活
        try (WALManager wal = new WALManager(walCfg);
             MemTable mem = MemTable.create();
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
            assertThat(cp).isNotNull();
            CheckpointManager.restore(mem, cp);
            wal.recoverFrom(mem, cp);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            assertThat(tiered.get(key)).as("B1-P0-1: cold key must NOT resurrect after checkpoint + 2nd restart")
                    .isNull();
        }
    }

    /**
     * B1-P0-1 (CheckpointManager.restore 变体): checkpoint.bin 含已过期热条目 + 冷层含旧值 -> 重启绝不可复活。
     */
    @Test
    void b1_p0_1_expiredCheckpointEntryDoesNotResurrectColdValue() throws Exception {
        Path walDir = tempDir.resolve("p01-cpexp-wal");
        Path coldDir = tempDir.resolve("p01-cpexp-cold");
        byte[] key = bytes("cp-exp-key");
        long past = System.currentTimeMillis() - 5_000L;

        try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            cold.writeTable(List.of(KeyValueEntry.live(key, bytes("stale-cold"), past - 10_000L, -1L, 1L)));
        }
        // 写入包含已过期热条目的 checkpoint.bin
        KeyValueEntry expiredEntry = new KeyValueEntry(
                key, bytes("new-ttl-val"), past - 2_000L, past - 2_000L, past, 2L, false, 64);
        CheckpointManager.write(walDir, new WALManager.WALPosition(1L, 0L), List.of(expiredEntry));

        WALConfig walCfg = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(walCfg);
             MemTable mem = MemTable.create();
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
            assertThat(cp).isNotNull();
            CheckpointManager.restore(mem, cp);
            wal.recoverFrom(mem, cp);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            assertThat(tiered.get(key)).as("Expired checkpoint entry must mask older cold value")
                    .isNull();
        }
    }

    /**
     * B1-P0-2: ConsistentSnapshotManager.createSnapshot() 在 Step 2.7 覆写 walDir/checkpoint.bin 之前，
     * 必须已将活跃冷层的 pending 墓碑/条目落盘，使在该时刻立即崩溃重启后零冷数据丢失与零冷墓碑复活。
     */
    @Test
    void b1_p0_2_bgsaveFlushesColdPendingBeforeOverwritingCompatCheckpoint() throws Exception {
        Path walDir = tempDir.resolve("p02-wal");
        Path coldDir = tempDir.resolve("p02-cold");
        Path snapDir = tempDir.resolve("p02-snaps");
        byte[] delKey = bytes("bgsave-cold-del");

        WALConfig walCfg = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 1, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(walCfg);
             MemTable mem = MemTable.create();
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            // 先把 delKey 落盘冷层 SSTable
            cold.writeTable(List.of(KeyValueEntry.live(delKey, bytes("old-cold"), System.currentTimeMillis(), -1L, 1L)));

            // 通过分层引擎删除 delKey：冷层墓碑仅在易失 cold.pending 中，尚未 flushPending
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            assertThat(tiered.delete(delKey)).isTrue();

            // 仅调用 ConsistentSnapshotManager.createSnapshot()（不调用 PhysicalSnapshotCoordinator 尾部的 cold.flushPending），
            // 模拟在 Step 2.7 覆写 walDir/checkpoint.bin 后立刻崩溃（例如远程 S3 上传期间断电）
            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapDir, wal, mem, cold, null, null, 3, true);
            snapMgr.createSnapshot();

            // 严禁在关闭前 flushPending —— 模拟 kill -9：直接检查磁盘上的冷目录 + walDir/checkpoint.bin
            // 通过独立新打开的只读/重启实例加载磁盘态，不走 cold.close() 优雅刷盘！
            try (WALManager wal2 = new WALManager(walCfg);
                 MemTable mem2 = MemTable.create();
                 ColdStorageEngine cold2 = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
                CheckpointManager.Checkpoint cp = wal2.loadCheckpoint();
                assertThat(cp).isNotNull();
                CheckpointManager.restore(mem2, cp);
                wal2.recoverFrom(mem2, cp);
                TieringReadStorageEngine tiered2 = new TieringReadStorageEngine(new WALStorageEngine(wal2, mem2), cold2);
                assertThat(tiered2.get(delKey))
                        .as("B1-P0-2: crash immediately after BGSAVE compat checkpoint must NOT resurrect cold tombstone")
                        .isNull();
            }
        }
    }

    /**
     * B1-P0-3: 冷键被 SETEX 覆盖（冷墓碑仅在易失 pending）-> 崩溃重启重放 PUT(ttl) ->
     * 虚拟时钟推进过期并触发 MemTable.activeExpire() -> 绝不可物理删除后回退冷层复活旧值。
     */
    @Test
    void b1_p0_3_ttlOverwriteColdKeyCrashRecoverThenExpireNeverResurrects() throws Exception {
        Path walDir = tempDir.resolve("p03-wal");
        Path coldDir = tempDir.resolve("p03-cold");
        byte[] key = bytes("ttl-over-cold");

        WALConfig walCfg = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 1, WALConfig.IoMode.NIO, false);
        long now = System.currentTimeMillis();

        // 1) 冷层写入永久旧值；WAL 写入带 2000ms TTL 的新值（模拟冷层 pending 未刷即崩溃）
        try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
             WALManager wal = new WALManager(walCfg)) {
            cold.writeTable(List.of(KeyValueEntry.live(key, bytes("stale-cold-v1"), now - 10_000L, -1L, 1L)));
            wal.append(WALEntry.put(now, key, bytes("hot-ttl-v2"), 2_000L, 2L));
            wal.flushAndForce();
        }

        // 2) 重启恢复：时钟初始在 now + 100ms（尚未过期），重放 PUT(ttl) 到 MemTable；随后时钟推进至过期并 activeExpire()
        AtomicLong clock = new AtomicLong(now + 100L);
        TimeSource fakeTime = clock::get;
        try (WALManager wal = new WALManager(walCfg);
             MemTable mem = MemTable.createForTest(fakeTime, new MemoryManager(Long.MAX_VALUE));
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            wal.recover(mem);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(new WALStorageEngine(wal, mem), cold);
            assertThat(tiered.get(key)).isEqualTo(bytes("hot-ttl-v2"));

            // 时钟推进超过 TTL，触发主动过期
            clock.set(now + 5_000L);
            mem.activeExpire();

            assertThat(tiered.get(key))
                    .as("B1-P0-3: expiring a recovered TTL key must NOT resurrect old cold value")
                    .isNull();
            assertThat(tiered.exists(key)).isFalse();
            // 冷层已写入墓碑且热层临时墓碑按版本号清理，确保零热层墓碑内存泄漏
            assertThat(cold.entry(key)).isNull();
            assertThat(mem.getEntry(key)).isNull();
            // 红线 2 验证：即使在已持 L3(keyLock) 同线程重入场景下，activeExpire 绝不自锁
            byte[] reentrantKey = bytes("ttl-reentrant-l3");
            cold.writeTable(List.of(KeyValueEntry.live(reentrantKey, bytes("cold-r"), now, -1L, 10L)));
            mem.put(reentrantKey, bytes("hot-r"), 1_000L);
            clock.set(now + 10_000L);
            wal.withKeyLock(reentrantKey, mem::activeExpire);
            assertThat(tiered.get(reentrantKey)).isNull();
            assertThat(cold.entry(reentrantKey)).isNull();
        }
    }

    /**
     * B1-P1-1: 验证 GETDEL、仅冷键 EXPIRE<=0 与 putInternal(ttl) 在 WAL 写失败（ENOSPC/关闭）时
     * 严守 Fail-Closed 绝不提前删冷层，且正常执行时冷删与 WAL 原子对齐。
     */
    @Test
    void b1_p1_1_coldDeleteStrictlyFollowsWalAndStaysInsideInFlightBoundary() throws Exception {
        Path walDir = tempDir.resolve("p11-wal");
        Path coldDir = tempDir.resolve("p11-cold");
        byte[] kPutTtl = bytes("enospc-put-ttl");
        byte[] kExp = bytes("enospc-expire-hot");
        byte[] kGetDel = bytes("cold-getdel");
        byte[] kColdExp0 = bytes("cold-exp0");

        WALConfig walCfg = new WALConfig(walDir, 64 * 1024L, WALConfig.FsyncPolicy.ALWAYS, 1, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(walCfg);
             MemTable mem = MemTable.create();
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir))) {
            long now = System.currentTimeMillis();
            // 按无符号字典序升序写入冷表：cold-exp0 < cold-getdel < enospc-expire-hot < enospc-put-ttl
            cold.writeTable(List.of(
                    KeyValueEntry.live(kColdExp0, bytes("v-exp0"), now, -1L, 1L),
                    KeyValueEntry.live(kGetDel, bytes("v-getdel"), now, -1L, 2L),
                    KeyValueEntry.live(kExp, bytes("v-exp-old"), now, -1L, 3L),
                    KeyValueEntry.live(kPutTtl, bytes("v-put-old"), now, -1L, 4L)));

            WALStorageEngine walEngine = new WALStorageEngine(wal, mem);
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(walEngine, cold);

            // 正常路径：仅冷键 GETDEL 与 EXPIRE<=0 必须成功删除冷副本并写 WAL DELETE
            assertThat(tiered.getDelete(kGetDel)).isEqualTo(bytes("v-getdel"));
            assertThat(tiered.get(kGetDel)).isNull();
            assertThat(cold.entry(kGetDel)).isNull();

            assertThat(tiered.expireAt(kColdExp0, now - 1000L)).isTrue();
            assertThat(tiered.get(kColdExp0)).isNull();
            assertThat(cold.entry(kColdExp0)).isNull();

            // 故障路径：先写热键 kExp，再关闭 WAL 模拟 WAL 写失败 -> put(ttl) 与 expireAt 不得提前删冷层
            mem.put(kExp, bytes("v-exp-hot"));
            wal.close();

            AtomicBoolean putFailed = new AtomicBoolean(false);
            try {
                tiered.put(kPutTtl, bytes("v-put-new"), 60_000L);
            } catch (RuntimeException expected) {
                putFailed.set(true);
            }
            assertThat(putFailed.get()).isTrue();
            assertThat(cold.entry(kPutTtl))
                    .as("B1-P1-1: failed WAL put(ttl) must NOT have deleted cold entry beforehand")
                    .isNotNull();

            AtomicBoolean expFailed = new AtomicBoolean(false);
            try {
                tiered.expireAt(kExp, System.currentTimeMillis() + 60_000L);
            } catch (RuntimeException expected) {
                expFailed.set(true);
            }
            assertThat(expFailed.get()).isTrue();
            assertThat(cold.entry(kExp))
                    .as("B1-P1-1: failed WAL expireAt must NOT have deleted cold entry beforehand")
                    .isNotNull();
        }
    }
}
