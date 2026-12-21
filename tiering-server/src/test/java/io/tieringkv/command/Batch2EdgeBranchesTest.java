package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import io.tieringkv.util.GlobMatcher;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0404 Batch 2 边界分支覆盖测试：
 * 覆盖 {@link GlobMatcher}、{@link SetCommand}、{@link ClientCommand}、
 * {@link IncrByFloatCommand}、{@link SelectCommand}、{@link RenameCommand} 与 {@link CommandLimits} 全部边界分支。
 */
class Batch2EdgeBranchesTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void globMatcherCoversAllSyntaxAndEdgeBranches() {
        assertThatThrownBy(() -> GlobMatcher.compile(null))
                .isInstanceOf(IllegalArgumentException.class);

        GlobMatcher.Compiled star = GlobMatcher.compile("***");
        assertThat(star.pattern()).isEqualTo("***");
        assertThat(star.matches((byte[]) null)).isFalse();
        assertThat(star.matches((String) null)).isFalse();
        assertThat(star.matches(b("anything"))).isTrue();
        assertThat(star.matches("anything")).isTrue();

        assertThat(GlobMatcher.matches((String) null, b("a"))).isFalse();
        assertThat(GlobMatcher.matches("a", (byte[]) null)).isFalse();
        assertThat(GlobMatcher.matches("*", b("xyz"))).isTrue();
        assertThat(GlobMatcher.matches((byte[]) null, b("a"))).isFalse();
        assertThat(GlobMatcher.matches(b("a"), (byte[]) null)).isFalse();
        assertThat(GlobMatcher.matches((String) null, "a")).isFalse();
        assertThat(GlobMatcher.matches("a", (String) null)).isFalse();

        // 同步验证 byte[] 与 String 双路径：?, \转义, 尾随\, 未闭合[, [abc], [^abc], [a-z], 逆序[z-a], 内部转义, 尾随*
        String[][] trueCases = {
                {"a?c", "abc"},
                {"a\\*c", "a*c"},
                {"abc\\", "abc\\"},
                {"[abc", "[abc"},
                {"h[ae]llo", "hallo"},
                {"h[^ae]llo", "hillo"},
                {"h[a-z]llo", "hmllo"},
                {"h[z-a]llo", "hmllo"},
                {"h[\\a-\\z]llo", "hzllo"},
                {"h[\\]]llo", "h]llo"},
                {"a*b*c", "axxxbyyyc"},
                {"abc***", "abc"},
                {"**abc", "zzabc"},
        };
        for (String[] pair : trueCases) {
            GlobMatcher.Compiled c = GlobMatcher.compile(pair[0]);
            assertThat(c.matches(b(pair[1]))).as("byte true %s vs %s", pair[0], pair[1]).isTrue();
            assertThat(c.matches(pair[1])).as("str true %s vs %s", pair[0], pair[1]).isTrue();
        }

        String[][] falseCases = {
                {"a?c", "ac"},
                {"a\\*c", "axc"},
                {"abc\\", "abx"},
                {"[abc", "xabc"},
                {"h[ae]llo", "hillo"},
                {"h[^ae]llo", "hallo"},
                {"h[a-c]llo", "hzllo"},
                {"h[\\a-\\c]llo", "hzllo"},
                {"h[\\]]llo", "hxllo"},
                {"a*b*c", "axxxbyyy"},
                {"abc", "abcd"},
                {"a*a*a*a*b", "aaaaaaaaaaaaaaaaaaaa"},
                {"[a-b", "a-b"},
                {"[^a", "a"},
        };
        for (String[] pair : falseCases) {
            GlobMatcher.Compiled c = GlobMatcher.compile(pair[0]);
            assertThat(c.matches(b(pair[1]))).as("byte false %s vs %s", pair[0], pair[1]).isFalse();
            assertThat(c.matches(pair[1])).as("str false %s vs %s", pair[0], pair[1]).isFalse();
        }
    }

    @Test
    void setCommandCoversAllOptionsErrorsAndFallbackStorage() {
        TestCommandRunner runner = new TestCommandRunner(MemTable.create());
        assertThat(runner.exec("set", "onlyKey")).isInstanceOf(RespError.class);

        // 选项冲突与非法 TTL
        assertThat(runner.exec("set", "k", "v", "NX", "XX")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "XX", "NX")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", "10", "PX", "10")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "PX", "10", "KEEPTTL")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "KEEPTTL", "EX", "10")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "PX")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EXAT")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "PXAT")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", "0")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "PX", "-5")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", "abc")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "PX", "abc")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", Long.toString(Long.MAX_VALUE))).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "BOGUS")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", "10", "EXAT", "9999999999")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", "10", "PXAT", "9999999999999")).isInstanceOf(RespError.class);

        // EXAT / PXAT 未来与过去时间戳（过去即删除）
        long futureSec = (System.currentTimeMillis() / 1000L) + 120L;
        assertThat(runner.exec("set", "k:exat", "v1", "EXAT", Long.toString(futureSec)))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(runner.exec("set", "k:exat", "v2", "EXAT", "1"))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(runner.exec("get", "k:exat")).isEqualTo(RespNull.BULK_STRING);

        long futureMs = System.currentTimeMillis() + 60_000L;
        assertThat(runner.exec("set", "k:pxat", "v1", "PXAT", Long.toString(futureMs)))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(runner.exec("set", "k:pxat", "v2", "PXAT", "1"))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(runner.exec("get", "k:pxat")).isEqualTo(RespNull.BULK_STRING);

        // GET 遇非 String 返回 WRONGTYPE
        runner.exec("hset", "h:setget", "f", "v");
        assertThat(((RespError) runner.exec("set", "h:setget", "str", "GET")).message())
                .contains("WRONGTYPE");

        // 非 AtomicStringOps 回退路径覆盖
        StorageEngine plain = new PlainMapStorage();
        SetCommand setCmd = new SetCommand();
        assertThat(setCmd.execute(List.of(b("p1"), b("v1"), b("NX"), b("GET")), plain))
                .isEqualTo(RespNull.BULK_STRING);
        assertThat(setCmd.execute(List.of(b("p1"), b("v2"), b("NX")), plain))
                .isEqualTo(RespNull.BULK_STRING);
        assertThat(setCmd.execute(List.of(b("p1"), b("v2"), b("NX"), b("GET")), plain))
                .isEqualTo(new RespBulkString(b("v1")));
        assertThat(setCmd.execute(List.of(b("p2"), b("v2"), b("XX"), b("GET")), plain))
                .isEqualTo(RespNull.BULK_STRING);
        assertThat(setCmd.execute(List.of(b("p1"), b("v3"), b("XX"), b("KEEPTTL"), b("GET")), plain))
                .isEqualTo(new RespBulkString(b("v1")));
        assertThat(setCmd.execute(List.of(b("p1"), b("v4"), b("PXAT"), b("1"), b("GET")), plain))
                .isEqualTo(new RespBulkString(b("v3")));
        assertThat(plain.get(b("p1"))).isNull();
        plain.put(b("ph"), TypedValueCodec.encode(ValueType.HASH, new byte[]{0, 0, 0, 0}));
        assertThat(setCmd.execute(List.of(b("ph"), b("v"), b("GET")), plain))
                .isInstanceOf(RespError.class);
    }

    @Test
    void clientIncrByFloatSelectRenameAndLimitsCoverAllEdgeBranches() {
        TestCommandRunner runner = new TestCommandRunner(MemTable.create());

        // CLIENT 子命令与错误参数
        assertThat(runner.exec("client")).isInstanceOf(RespError.class);
        assertThat(runner.exec("client", "setname")).isInstanceOf(RespError.class);
        assertThat(runner.exec("client", "getname", "extra")).isInstanceOf(RespError.class);
        assertThat(runner.exec("client", "id", "extra")).isInstanceOf(RespError.class);
        assertThat(runner.exec("client", "list", "extra")).isInstanceOf(RespError.class);
        assertThat(runner.exec("client", "setname", "bad name")).isInstanceOf(RespError.class);
        assertThat(runner.exec("client", "id")).isEqualTo(new RespInteger(0L));

        ConnectionContext ctx = ConnectionContext.enter();
        try {
            ctx.registerActive("127.0.0.1:43210");
            ctx.setLastCommandName("ping");
            assertThat(runner.exec("client", "setname", "worker-1")).isEqualTo(new RespSimpleString("OK"));
            assertThat(runner.exec("client", "getname")).isEqualTo(new RespBulkString(b("worker-1")));
            assertThat(((RespInteger) runner.exec("client", "id")).value()).isEqualTo(ctx.id());
            RespBulkString list = (RespBulkString) runner.exec("client", "list");
            assertThat(new String(list.bytes(), StandardCharsets.UTF_8))
                    .contains("name=worker-1", "addr=127.0.0.1:43210", "cmd=ping");
            // 清空名字
            assertThat(runner.exec("client", "setname", "")).isEqualTo(new RespSimpleString("OK"));
            assertThat(runner.exec("client", "getname")).isEqualTo(RespNull.BULK_STRING);
        } finally {
            ctx.cleanup();
            ConnectionContext.exit();
        }

        // INCRBYFLOAT 边界
        assertThat(runner.exec("incrbyfloat", "k")).isInstanceOf(RespError.class);
        assertThat(runner.exec("incrbyfloat", "k", "NaN")).isInstanceOf(RespError.class);
        assertThat(runner.exec("incrbyfloat", "k", "Infinity")).isInstanceOf(RespError.class);
        assertThat(runner.exec("incrbyfloat", "k", " 1.5")).isInstanceOf(RespError.class);
        assertThat(runner.exec("incrbyfloat", "k", "")).isInstanceOf(RespError.class);
        assertThat(runner.exec("incrbyfloat", "f1", "1.5")).isEqualTo(new RespBulkString(b("1.5")));
        assertThat(runner.exec("incrbyfloat", "f1", "-1.5")).isEqualTo(new RespBulkString(b("0")));
        assertThat(runner.exec("incrbyfloat", "f1", "2.00")).isEqualTo(new RespBulkString(b("2")));
        runner.exec("set", "f:bad", "not_a_float");
        assertThat(runner.exec("incrbyfloat", "f:bad", "1")).isInstanceOf(RespError.class);
        runner.exec("set", "f:huge", "1e308");
        assertThat(runner.exec("incrbyfloat", "f:huge", "1e308")).isInstanceOf(RespError.class);
        runner.exec("hset", "f:hash", "a", "b");
        assertThat(((RespError) runner.exec("incrbyfloat", "f:hash", "1")).message()).contains("WRONGTYPE");

        // SELECT 边界
        assertThat(runner.exec("select")).isInstanceOf(RespError.class);
        assertThat(runner.exec("select", "abc")).isInstanceOf(RespError.class);
        assertThat(runner.exec("select", "-1")).isInstanceOf(RespError.class);
        assertThat(runner.exec("select", "0")).isEqualTo(new RespSimpleString("OK"));
        assertThat(runner.exec("select", "1")).isInstanceOf(RespError.class);

        // RENAME 边界及非 AtomicStringOps 回退
        assertThat(runner.exec("rename", "only")).isInstanceOf(RespError.class);
        assertThat(runner.exec("rename", "missing:a", "missing:b")).isInstanceOf(RespError.class);
        runner.exec("set", "same:k", "v");
        assertThat(runner.exec("rename", "same:k", "same:k")).isEqualTo(new RespSimpleString("OK"));
        StorageEngine plain = new PlainMapStorage();
        RenameCommand renameCmd = new RenameCommand();
        assertThat(renameCmd.execute(List.of(b("a"), b("b")), plain)).isInstanceOf(RespError.class);
        plain.put(b("a"), b("va"));
        assertThat(renameCmd.execute(List.of(b("a"), b("a")), plain)).isEqualTo(new RespSimpleString("OK"));
        assertThat(renameCmd.execute(List.of(b("a"), b("b")), plain)).isEqualTo(new RespSimpleString("OK"));
        assertThat(plain.get(b("a"))).isNull();
        assertThat(plain.get(b("b"))).isEqualTo(b("va"));

        // CommandLimits -D 覆写与非法值安全回退
        String prevStr = System.getProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES);
        try {
            System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, "65536");
            assertThat(CommandLimits.maxStringBytes()).isEqualTo(65536);
            System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, "not-a-num");
            assertThat(CommandLimits.maxStringBytes()).isEqualTo(CommandLimits.DEFAULT_MAX_STRING_BYTES);
            System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, "1"); // 低于下限回退默认
            assertThat(CommandLimits.maxStringBytes()).isEqualTo(CommandLimits.DEFAULT_MAX_STRING_BYTES);
        } finally {
            if (prevStr == null) {
                System.clearProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES);
            } else {
                System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, prevStr);
            }
        }

        // SCAN / HSCAN / SSCAN / ZSCAN 负游标与非法 COUNT
        assertThat(runner.exec("scan", "-1")).isInstanceOf(RespError.class);
        assertThat(runner.exec("scan", "0", "COUNT", "abc")).isInstanceOf(RespError.class);
        assertThat(runner.exec("hscan", "hk", "-1")).isInstanceOf(RespError.class);
        assertThat(runner.exec("sscan", "sk", "-1")).isInstanceOf(RespError.class);
        assertThat(runner.exec("zscan", "zk", "-1")).isInstanceOf(RespError.class);
        // APPEND 超限拒绝
        System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, "1024");
        try {
            runner.exec("set", "app:lim", "a".repeat(800));
            assertThat(runner.exec("append", "app:lim", "b".repeat(400))).isInstanceOf(RespError.class);
        } finally {
            if (prevStr == null) {
                System.clearProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES);
            } else {
                System.setProperty(CommandLimits.SYSPROP_MAX_STRING_BYTES, prevStr);
            }
        }
    }

    private static final class PlainMapStorage implements StorageEngine {
        private final Map<String, byte[]> map = new HashMap<>();

        @Override
        public void put(byte[] key, byte[] value) {
            map.put(new String(key, StandardCharsets.ISO_8859_1), value);
        }

        @Override
        public void put(byte[] key, byte[] value, long ttlMillis) {
            put(key, value);
        }

        @Override
        public byte[] get(byte[] key) {
            return map.get(new String(key, StandardCharsets.ISO_8859_1));
        }

        @Override
        public boolean delete(byte[] key) {
            return map.remove(new String(key, StandardCharsets.ISO_8859_1)) != null;
        }

        @Override
        public boolean exists(byte[] key) {
            return map.containsKey(new String(key, StandardCharsets.ISO_8859_1));
        }

        @Override
        public StorageIterator iterator() {
            return new StorageIterator() {
                @Override
                public boolean hasNext() {
                    return false;
                }

                @Override
                public KeyValueEntry next() {
                    throw new NoSuchElementException();
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public long size() {
            return map.size();
        }
    }
}
