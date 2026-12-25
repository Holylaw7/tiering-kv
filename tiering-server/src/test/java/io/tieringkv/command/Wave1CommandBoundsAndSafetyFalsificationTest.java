package io.tieringkv.command;

import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 1 Step 1.2（M2-P0-03 / M2-P0-04 / M2-P0-05 / M2-P0-06）证伪与防回归单测。
 */
@Timeout(15)
class Wave1CommandBoundsAndSafetyFalsificationTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ==================== M2-P0-03: INCRBYFLOAT ====================

    @Test
    void m2_p0_03_incrByFloatExtremeNegativeExponentRejectedWithoutOom() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        try {
            byte[] key0 = utf8("f0");
            byte[] key1 = utf8("f1");
            mem.put(key0, TypedValueCodec.encodeString(utf8("0")));
            mem.put(key1, TypedValueCodec.encodeString(utf8("1")));

            IncrByFloatCommand cmd = new IncrByFloatCommand();
            // 触发 toPlainString OOM 路径（base=0）
            RespValue r0 = cmd.execute(List.of(key0, utf8("1e-1000000000")), mem);
            assertThat(r0).isInstanceOf(RespError.class);
            assertThat(((RespError) r0).message()).doesNotContain("internal error");
            assertThat(TypedValueCodec.decodeString(mem.get(key0))).isEqualTo(utf8("0"));

            // 触发 base.add(delta) 提前 OOM 路径（base=1）
            RespValue r1 = cmd.execute(List.of(key1, utf8("1e-1000000000")), mem);
            assertThat(r1).isInstanceOf(RespError.class);
            assertThat(((RespError) r1).message()).doesNotContain("internal error");
            assertThat(TypedValueCodec.decodeString(mem.get(key1))).isEqualTo(utf8("1"));
        } finally {
            mem.close();
        }
    }

    @Test
    void m2_p0_03_incrByFloatRejectsExpansionOverMaxStringBytesLimit() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        String prev = System.getProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES);
        try {
            System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, "1024");
            byte[] key = utf8("flimit");
            mem.put(key, TypedValueCodec.encodeString(utf8("0")));

            IncrByFloatCommand cmd = new IncrByFloatCommand();
            RespValue rejected = cmd.execute(List.of(key, utf8("1e-2048")), mem);
            assertThat(rejected).isInstanceOf(RespError.class);
            assertThat(TypedValueCodec.decodeString(mem.get(key))).isEqualTo(utf8("0"));

            // 正常精度仍可正常计算
            RespValue ok = cmd.execute(List.of(key, utf8("1.25")), mem);
            assertThat(ok).isEqualTo(new RespBulkString(utf8("1.25")));
        } finally {
            if (prev == null) {
                System.clearProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES);
            } else {
                System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, prev);
            }
            mem.close();
        }
    }

    // ==================== M2-P0-04: PEXPIREAT Long.MIN_VALUE ====================

    @Test
    void m2_p0_04_pexpireAtLongMinValueMustWriteWalDeleteAndNotResurrectOnReplay(@TempDir Path dir) throws Exception {
        WALConfig cfg = new WALConfig(dir.resolve("wal"), 4L << 20, WALConfig.FsyncPolicy.ALWAYS);
        byte[] key = utf8("k-revive");
        byte[] val = TypedValueCodec.encodeString(utf8("v"));

        try (WALManager wal = new WALManager(cfg);
             MemTable mem = MemTable.create(new MemoryManager(16L << 20))) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            engine.put(key, val);

            ExpireCommand pexpireat = new ExpireCommand("pexpireat", true, 1L);
            RespValue res = pexpireat.execute(List.of(key, utf8(Long.toString(Long.MIN_VALUE))), engine);
            assertThat(res).isEqualTo(new RespInteger(1));
            assertThat(engine.get(key)).isNull();
            wal.flushAndForce();
        }

        // 模拟硬杀重启：仅从 WAL 重放恢复
        try (WALManager wal2 = new WALManager(cfg);
             MemTable recovered = MemTable.create(new MemoryManager(16L << 20))) {
            wal2.recover(recovered);
            assertThat(recovered.get(key))
                    .as("PEXPIREAT Long.MIN_VALUE must write WAL DELETE so key never resurrects on replay")
                    .isNull();
        }
    }

    @Test
    void m2_p0_04_pexpireAtLongMinValueOnColdOnlyKeyMustDeleteImmediately(@TempDir Path dir) throws Exception {
        byte[] key = utf8("k-cold-min");
        byte[] val = TypedValueCodec.encodeString(utf8("cold-v"));
        try (MemTable mem = MemTable.create(new MemoryManager(16L << 20));
             ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(dir.resolve("cold")))) {
            cold.put(KeyValueEntry.live(key, val, System.currentTimeMillis(), StorageEngine.NO_TTL, 1L));
            cold.flushPending();
            assertThat(mem.get(key)).isNull();
            assertThat(cold.get(key)).isEqualTo(val);

            TieringReadStorageEngine tiered = new TieringReadStorageEngine(mem, cold);
            ExpireCommand pexpireat = new ExpireCommand("pexpireat", true, 1L);
            RespValue res = pexpireat.execute(List.of(key, utf8(Long.toString(Long.MIN_VALUE))), tiered);
            assertThat(res).isEqualTo(new RespInteger(1));
            assertThat(tiered.get(key))
                    .as("PEXPIREAT Long.MIN_VALUE on cold-only key must immediately delete instead of underflowing TTL")
                    .isNull();
        }
    }

    @Test
    void m2_p0_04_expireCommandNonAtomicFallbackMustNotUnderflow() {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        try {
            StorageEngine nonAtomic = new StorageEngine() {
                @Override public void put(byte[] k, byte[] v) { mem.put(k, v); }
                @Override public void put(byte[] k, byte[] v, long ttl) { mem.put(k, v, ttl); }
                @Override public byte[] get(byte[] k) { return mem.get(k); }
                @Override public boolean delete(byte[] k) { return mem.delete(k); }
                @Override public boolean exists(byte[] k) { return mem.exists(k); }
                @Override public long size() { return mem.size(); }
                @Override public void clear() { mem.clear(); }
                @Override public StorageIterator iterator() { return mem.iterator(); }
            };
            byte[] key = utf8("k-fallback");
            nonAtomic.put(key, TypedValueCodec.encodeString(utf8("v")));
            ExpireCommand pexpireat = new ExpireCommand("pexpireat", true, 1L);
            RespValue res = pexpireat.execute(List.of(key, utf8(Long.toString(Long.MIN_VALUE))), nonAtomic);
            assertThat(res).isEqualTo(new RespInteger(1));
            assertThat(nonAtomic.get(key))
                    .as("ExpireCommand non-AtomicStringOps fallback must delete on negative absoluteMillis")
                    .isNull();
        } finally {
            mem.close();
        }
    }

    // ==================== M2-P0-05: JSON ..* & ..a explosion ====================

    @Test
    void m2_p0_05_jsonPathRecursiveWildcardAndRecursiveFieldExplosionBounded() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        try {
            JsonCommand jsonSet = new JsonCommand("json.set");
            JsonCommand jsonGet = new JsonCommand("json.get");

            // 1) 30 层嵌套数组 + 10 个 ..*
            String nestedArr = "[".repeat(30) + "0" + "]".repeat(30);
            assertThat(jsonSet.execute(List.of(utf8("jarr"), utf8("$"), utf8(nestedArr)), mem))
                    .isNotInstanceOf(RespError.class);
            RespValue arrRes = jsonGet.execute(
                    List.of(utf8("jarr"), utf8("$" + "..*".repeat(10))), mem);
            assertThat(arrRes).isInstanceOf(RespError.class);
            assertThat(((RespError) arrRes).message()).doesNotContain("internal error");

            // 2) 30 层嵌套对象 + 10 个 ..a（同构 RECURSIVE_FIELD 爆炸）
            String nestedObj = "{\"a\":".repeat(30) + "1" + "}".repeat(30);
            assertThat(jsonSet.execute(List.of(utf8("jobj"), utf8("$"), utf8(nestedObj)), mem))
                    .isNotInstanceOf(RespError.class);
            RespValue objRes = jsonGet.execute(
                    List.of(utf8("jobj"), utf8("$" + "..a".repeat(10))), mem);
            assertThat(objRes).isInstanceOf(RespError.class);
            assertThat(((RespError) objRes).message()).doesNotContain("internal error");
        } finally {
            mem.close();
        }
    }

    @Test
    void m2_p0_05_jsonGetMultiPathResponseBudgetEnforced() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        String prev = System.getProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES);
        try {
            System.setProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES, "65536");
            JsonCommand jsonSet = new JsonCommand("json.set");
            JsonCommand jsonGet = new JsonCommand("json.get");
            String bigJson = "{\"a\":\"" + "x".repeat(30_000) + "\"}";
            assertThat(jsonSet.execute(List.of(utf8("jbig"), utf8("$"), utf8(bigJson)), mem))
                    .isNotInstanceOf(RespError.class);

            // 4 个不同路径重复引用同一个 30 KB 字段 -> 合计 > 64 KiB 预算
            RespValue res = jsonGet.execute(
                    List.of(utf8("jbig"), utf8("$.a"), utf8("$['a']"), utf8("$[\"a\"]"), utf8("$..a")), mem);
            assertThat(res).isInstanceOf(RespError.class);
            assertThat(((RespError) res).message()).contains("response size limit exceeded");
        } finally {
            if (prev == null) {
                System.clearProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES);
            } else {
                System.setProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES, prev);
            }
            mem.close();
        }
    }

    // ==================== M2-P0-06: MULTI + BLPOP 0 + EXEC ====================

    @Test
    void m2_p0_06_multiBlpopZeroExecMustBeNonBlockingAndNotDeadlockShard() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        KeyShardExecutor executor = new KeyShardExecutor(16, "m2p006-test");
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem, executor);
        ConnectionContext ctx = new ConnectionContext();
        try {
            ConnectionContext.attach(ctx);
            try {
                // 1) 空列表：MULTI; BLPOP deadlock-3 0; EXEC 必须立即返回 [nil] 且不阻塞分片
                assertThat(engine.executeAsync(new RespCommand("multi", List.of()))
                        .get(3, TimeUnit.SECONDS)).isNotInstanceOf(RespError.class);
                assertThat(engine.executeAsync(new RespCommand("blpop", List.of(utf8("deadlock-3"), utf8("0"))))
                        .get(3, TimeUnit.SECONDS).toString()).contains("QUEUED");

                RespValue execRes = engine.executeAsync(new RespCommand("exec", List.of()))
                        .get(3, TimeUnit.SECONDS);
                assertThat(execRes).isInstanceOf(RespArray.class);
                RespArray arr = (RespArray) execRes;
                assertThat(arr.values()).hasSize(1);
                assertThat(arr.values().get(0)).isEqualTo(RespNull.ARRAY);

                // 2) 同分片 LPUSH 与后续事务均立即可达
                RespValue pushRes = engine.executeAsync(new RespCommand("lpush", List.of(utf8("deadlock-3"), utf8("v1"))))
                        .get(3, TimeUnit.SECONDS);
                assertThat(pushRes).isEqualTo(new RespInteger(1));

                // 3) 非空列表：MULTI; BLPOP deadlock-3 0; EXEC 应正常弹出 ["deadlock-3", "v1"]
                engine.executeAsync(new RespCommand("multi", List.of())).get(3, TimeUnit.SECONDS);
                engine.executeAsync(new RespCommand("blpop", List.of(utf8("deadlock-3"), utf8("0"))))
                        .get(3, TimeUnit.SECONDS);
                RespValue popExec = engine.executeAsync(new RespCommand("exec", List.of()))
                        .get(3, TimeUnit.SECONDS);
                assertThat(popExec).isInstanceOf(RespArray.class);
                RespValue first = ((RespArray) popExec).values().get(0);
                assertThat(first).isInstanceOf(RespArray.class);
                assertThat(((RespArray) first).values()).containsExactly(
                        new RespBulkString(utf8("deadlock-3")),
                        new RespBulkString(utf8("v1")));
            } finally {
                ConnectionContext.detach();
            }
        } finally {
            ctx.cleanup();
            executor.close();
            mem.close();
        }
    }
}
