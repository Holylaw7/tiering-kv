package io.tieringkv.command;

import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.ColdTombstoneReconciler;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0403 端到端随机操作序列 vs 内存参考模型差分测试（Differential / Property-Based Testing）：
 * 经由真实 {@link CommandEngine}（覆盖 RESP 命令层、TK 命名空间转义、向量同步、分层读写、WAL、
 * Flush、Checkpoint、BGSAVE、FLUSHALL 与多轮模拟崩溃重启），在 1,500 步随机序列下校验状态机
 * 100% 贴合内存参考模型（零丢键、零复活、零损坏、零偏移错位）。
 */
class Batch1TieringStateMachineDifferentialTest {

    private static final int KEY_SPACE = 20;
    private static final int TOTAL_STEPS = 1_500;
    private static final byte[] LONG_TTL_SEC = "120".getBytes(StandardCharsets.UTF_8);

    private record RefEntry(byte[] value, boolean hasTtl) {
    }

    @Test
    void randomizedEndToEndTieringPersistenceAndRecoveryMatchesReferenceModel(@TempDir Path dir)
            throws Exception {
        Path walDir = dir.resolve("wal");
        Path coldDir = dir.resolve("cold");
        Path snapDir = dir.resolve("snap");
        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false);

        Random rng = new Random(0x403_B1_722L);
        Map<String, RefEntry> ref = new HashMap<>();
        String[] keyNames = new String[KEY_SPACE];
        byte[][] keys = new byte[KEY_SPACE][];
        for (int i = 0; i < KEY_SPACE; i++) {
            keyNames[i] = "k-" + i;
            keys[i] = keyNames[i].getBytes(StandardCharsets.UTF_8);
        }

        MemTable mem = MemTable.create();
        WALManager wal = new WALManager(walCfg);
        ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
        VectorIndexStore vecStore = new VectorIndexStore(2);
        WALStorageEngine walEngine = new WALStorageEngine(wal, mem);
        TieringReadStorageEngine tiering = new TieringReadStorageEngine(walEngine, cold);
        VectorIndexSyncStorageEngine synced = new VectorIndexSyncStorageEngine(tiering, vecStore);
        CommandEngine cmd = new CommandEngine(
                CommandRegistry.createDefaultWithVector(() -> "", Map.of(), vecStore), synced);
        ConsistentSnapshotManager snapshotManager = new ConsistentSnapshotManager(
                snapDir, wal, mem, cold, null, null, 3, true);

        try {
            for (int step = 0; step < TOTAL_STEPS; step++) {
                int idx = rng.nextInt(KEY_SPACE);
                String kStr = keyNames[idx];
                byte[] k = keys[idx];
                int op = rng.nextInt(100);

                if (op < 22) {
                    byte[] rawVal = randomPayload(rng, step);
                    boolean withTtl = rng.nextInt(3) == 0;
                    RespValue res = withTtl
                            ? cmd.execute(new RespCommand("set", List.of(k, rawVal, b("EX"), LONG_TTL_SEC)))
                            : cmd.execute(new RespCommand("set", List.of(k, rawVal)));
                    assertThat(res).as("step=%d SET %s", step, kStr).isEqualTo(new RespSimpleString("OK"));
                    ref.put(kStr, new RefEntry(rawVal, withTtl));
                } else if (op < 33) {
                    RespValue res = cmd.execute(new RespCommand("del", List.of(k)));
                    boolean expected = ref.remove(kStr) != null;
                    assertThat(res).as("step=%d DEL %s", step, kStr)
                            .isEqualTo(new RespInteger(expected ? 1 : 0));
                } else if (op < 41) {
                    RespValue res = cmd.execute(new RespCommand("getdel", List.of(k)));
                    RefEntry expected = ref.remove(kStr);
                    assertBulkEquals("step=" + step + " GETDEL " + kStr, res,
                            expected == null ? null : expected.value());
                } else if (op < 49) {
                    RefEntry cur = ref.get(kStr);
                    Long parsed = parseDecimal(cur == null ? null : cur.value());
                    if (cur == null || parsed != null) {
                        long delta = rng.nextInt(11) - 5;
                        RespValue res = cmd.execute(new RespCommand("incrby", List.of(k, b(Long.toString(delta)))));
                        long expected = (parsed == null ? 0L : parsed) + delta;
                        assertThat(res).as("step=%d INCRBY %s", step, kStr).isEqualTo(new RespInteger(expected));
                        ref.put(kStr, new RefEntry(b(Long.toString(expected)), cur != null && cur.hasTtl()));
                    }
                } else if (op < 57) {
                    byte[] suffix = randomSuffix(rng);
                    RespValue res = cmd.execute(new RespCommand("append", List.of(k, suffix)));
                    RefEntry cur = ref.get(kStr);
                    byte[] base = cur == null ? new byte[0] : cur.value();
                    byte[] merged = Arrays.copyOf(base, base.length + suffix.length);
                    System.arraycopy(suffix, 0, merged, base.length, suffix.length);
                    assertThat(res).as("step=%d APPEND %s", step, kStr).isEqualTo(new RespInteger(merged.length));
                    ref.put(kStr, new RefEntry(merged, cur != null && cur.hasTtl()));
                } else if (op < 64) {
                    int offset = rng.nextInt(5);
                    byte[] patch = randomSuffix(rng);
                    RespValue res = cmd.execute(new RespCommand("setrange",
                            List.of(k, b(Integer.toString(offset)), patch)));
                    RefEntry cur = ref.get(kStr);
                    byte[] base = cur == null ? new byte[0] : cur.value();
                    byte[] next = new byte[Math.max(base.length, offset + patch.length)];
                    System.arraycopy(base, 0, next, 0, base.length);
                    System.arraycopy(patch, 0, next, offset, patch.length);
                    assertThat(res).as("step=%d SETRANGE %s", step, kStr).isEqualTo(new RespInteger(next.length));
                    ref.put(kStr, new RefEntry(next, cur != null && cur.hasTtl()));
                } else if (op < 70) {
                    boolean expireNow = rng.nextBoolean();
                    RespValue res = cmd.execute(new RespCommand("expire",
                            List.of(k, expireNow ? b("0") : LONG_TTL_SEC)));
                    RefEntry cur = ref.get(kStr);
                    assertThat(res).as("step=%d EXPIRE(now=%s) %s", step, expireNow, kStr)
                            .isEqualTo(new RespInteger(cur != null ? 1 : 0));
                    if (cur != null) {
                        if (expireNow) {
                            ref.remove(kStr);
                        } else {
                            ref.put(kStr, new RefEntry(cur.value(), true));
                        }
                    }
                } else if (op < 75) {
                    RespValue res = cmd.execute(new RespCommand("persist", List.of(k)));
                    RefEntry cur = ref.get(kStr);
                    boolean expected = cur != null && cur.hasTtl();
                    assertThat(res).as("step=%d PERSIST %s", step, kStr)
                            .isEqualTo(new RespInteger(expected ? 1 : 0));
                    if (expected) {
                        ref.put(kStr, new RefEntry(cur.value(), false));
                    }
                } else if (op < 80) {
                    byte[] rawVal = randomPayload(rng, step);
                    RespValue res = cmd.execute(new RespCommand("setnx", List.of(k, rawVal)));
                    boolean expected = !ref.containsKey(kStr);
                    assertThat(res).as("step=%d SETNX %s", step, kStr)
                            .isEqualTo(new RespInteger(expected ? 1 : 0));
                    if (expected) {
                        ref.put(kStr, new RefEntry(rawVal, false));
                    }
                } else if (op < 84) {
                    byte[] rawVal = randomPayload(rng, step);
                    RespValue res = cmd.execute(new RespCommand("getset", List.of(k, rawVal)));
                    RefEntry old = ref.put(kStr, new RefEntry(rawVal, false));
                    assertBulkEquals("step=" + step + " GETSET " + kStr, res, old == null ? null : old.value());
                } else if (op < 90) {
                    FlushManager.flush(mem, wal, cold);
                } else if (op < 94) {
                    final MemTable curMem = mem;
                    final ColdStorageEngine curCold = cold;
                    wal.checkpoint(curMem, () -> ColdTombstoneReconciler.reconcileTombstonesAndFlush(curMem, curCold));
                } else if (op < 96) {
                    snapshotManager.createSnapshot();
                } else if (op < 98) {
                    // 模拟重启（关闭底层 WAL/冷存，仅凭磁盘 checkpoint + WAL + SSTable 恢复）
                    wal.flushAndForce();
                    wal.close();
                    cold.close();
                    mem.close();

                    mem = MemTable.create();
                    cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
                    wal = new WALManager(walCfg);
                    CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
                    if (cp != null) {
                        CheckpointManager.restore(mem, cp);
                        wal.recoverFrom(mem, cp);
                    } else {
                        wal.recover(mem);
                    }
                    ColdTombstoneReconciler.reconcileAfterRecovery(mem, cold);
                    vecStore = new VectorIndexStore(2);
                    walEngine = new WALStorageEngine(wal, mem);
                    tiering = new TieringReadStorageEngine(walEngine, cold);
                    synced = new VectorIndexSyncStorageEngine(tiering, vecStore);
                    assertThat(synced.rehydrateFromStorage()).isZero();
                    cmd = new CommandEngine(
                            CommandRegistry.createDefaultWithVector(() -> "", Map.of(), vecStore), synced);
                    snapshotManager = new ConsistentSnapshotManager(
                            snapDir, wal, mem, cold, null, null, 3, true);

                    assertFullModelMatches("after restart at step=" + step, cmd, keys, keyNames, ref);
                } else {
                    assertThat(cmd.execute(new RespCommand("flushall", List.of())))
                            .isEqualTo(new RespSimpleString("OK"));
                    ref.clear();
                }

                if (step % 25 == 0) {
                    assertFullModelMatches("step=" + step, cmd, keys, keyNames, ref);
                }
            }

            // 终态冷重启复验
            wal.flushAndForce();
            wal.close();
            cold.close();
            mem.close();
            mem = MemTable.create();
            cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(coldDir));
            wal = new WALManager(walCfg);
            CheckpointManager.Checkpoint cp = wal.loadCheckpoint();
            if (cp != null) {
                CheckpointManager.restore(mem, cp);
                wal.recoverFrom(mem, cp);
            } else {
                wal.recover(mem);
            }
            ColdTombstoneReconciler.reconcileAfterRecovery(mem, cold);
            vecStore = new VectorIndexStore(2);
            walEngine = new WALStorageEngine(wal, mem);
            tiering = new TieringReadStorageEngine(walEngine, cold);
            synced = new VectorIndexSyncStorageEngine(tiering, vecStore);
            assertThat(synced.rehydrateFromStorage()).isZero();
            cmd = new CommandEngine(
                    CommandRegistry.createDefaultWithVector(() -> "", Map.of(), vecStore), synced);
            assertFullModelMatches("final restart", cmd, keys, keyNames, ref);
        } finally {
            wal.close();
            cold.close();
            mem.close();
        }
    }

    private static void assertFullModelMatches(String ctx,
                                               CommandEngine cmd,
                                               byte[][] keys,
                                               String[] keyNames,
                                               Map<String, RefEntry> ref) {
        for (int i = 0; i < keys.length; i++) {
            RefEntry expected = ref.get(keyNames[i]);
            RespValue getRes = cmd.execute(new RespCommand("get", List.of(keys[i])));
            assertBulkEquals(ctx + " GET " + keyNames[i], getRes, expected == null ? null : expected.value());

            RespValue lenRes = cmd.execute(new RespCommand("strlen", List.of(keys[i])));
            assertThat(lenRes).as("%s STRLEN %s", ctx, keyNames[i])
                    .isEqualTo(new RespInteger(expected == null ? 0 : expected.value().length));

            RespValue typeRes = cmd.execute(new RespCommand("type", List.of(keys[i])));
            assertThat(typeRes).as("%s TYPE %s", ctx, keyNames[i])
                    .isEqualTo(new RespSimpleString(expected == null ? "none" : "string"));

            RespValue pttlRes = cmd.execute(new RespCommand("pttl", List.of(keys[i])));
            long pttl = ((RespInteger) pttlRes).value();
            if (expected == null) {
                assertThat(pttl).as("%s PTTL %s", ctx, keyNames[i]).isEqualTo(-2L);
            } else if (expected.hasTtl()) {
                assertThat(pttl).as("%s PTTL %s > 0", ctx, keyNames[i]).isGreaterThan(0L);
            } else {
                assertThat(pttl).as("%s PTTL %s == -1", ctx, keyNames[i]).isEqualTo(-1L);
            }
        }
        assertThat(cmd.execute(new RespCommand("dbsize", List.of())))
                .as("%s DBSIZE", ctx)
                .isEqualTo(new RespInteger(ref.size()));
    }

    private static void assertBulkEquals(String ctx, RespValue actual, byte[] expected) {
        if (expected == null) {
            assertThat(actual).as(ctx).isEqualTo(RespNull.BULK_STRING);
        } else {
            assertThat(actual).as(ctx).isInstanceOf(RespBulkString.class);
            assertThat(((RespBulkString) actual).bytes()).as(ctx).isEqualTo(expected);
        }
    }

    private static byte[] randomPayload(Random rng, int step) {
        int kind = rng.nextInt(4);
        return switch (kind) {
            case 0 -> b(Integer.toString(rng.nextInt(200) - 50));
            case 1 -> new byte[]{'T', 'K', (byte) rng.nextInt(9), 'v', (byte) ('0' + (step % 10))};
            case 2 -> b("val-" + step);
            default -> b("TK");
        };
    }

    private static byte[] randomSuffix(Random rng) {
        return rng.nextBoolean()
                ? new byte[]{(byte) rng.nextInt(9), 'x'}
                : b("!");
    }

    private static Long parseDecimal(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
