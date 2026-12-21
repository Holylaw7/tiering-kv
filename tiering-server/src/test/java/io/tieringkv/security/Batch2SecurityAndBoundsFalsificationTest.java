package io.tieringkv.security;

import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RuntimeConfigBridge;
import io.tieringkv.command.TestCommandRunner;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0404 Batch 2 Step 3 安全鉴权、类型隔离、BLPOP 断连取消、无快照 SCAN 与命令边界证伪测试。
 */
class Batch2SecurityAndBoundsFalsificationTest {

    private static List<byte[]> args(String... values) {
        return Arrays.stream(values).map(s -> s.getBytes(StandardCharsets.UTF_8)).toList();
    }

    @Test
    void aclEvaluatesRulesInOrderAndExtractsAllKeysBinarySafely() {
        AclPolicy acl = new AclPolicy();
        // B2-P1-5 实锤 POC：+config 在 -@admin 之前，后者必须覆盖前者拒绝 CONFIG
        acl.setUser("u1", List.of("on", ">p1", "~app:*", "+get", "+config", "-@admin"));
        assertThat(acl.authorize("u1", "get", args("app:k1"))).isNull();
        assertThat(acl.authorize("u1", "config", args("get", "save"))).startsWith("NOPERM");

        // 交错规则：+@all -@admin +info 允许 info 但拒绝 config；再追加 -@admin 又拒绝 info
        acl.setUser("u2", List.of("on", ">p2", "~*", "+@all", "-@admin", "+info"));
        assertThat(acl.authorize("u2", "info", args())).isNull();
        assertThat(acl.authorize("u2", "config", args("get", "*"))).startsWith("NOPERM");
        acl.setUser("u2", List.of("-@admin"));
        assertThat(acl.authorize("u2", "info", args())).startsWith("NOPERM");

        // B2-P1-4：rename / watch / xread / xreadgroup 全部键必须校验
        acl.setUser("scoped", List.of("on", ">ps", "~app:*", "+@all"));
        assertThat(acl.authorize("scoped", "rename", args("app:a", "other:b"))).startsWith("NOPERM");
        assertThat(acl.authorize("scoped", "rename", args("app:a", "app:b"))).isNull();
        assertThat(acl.authorize("scoped", "watch", args("app:a", "other:b"))).startsWith("NOPERM");
        assertThat(acl.authorize("scoped", "xread", args("STREAMS", "app:s", "other:s", "0", "0")))
                .startsWith("NOPERM");
        assertThat(acl.authorize("scoped", "xread", args("STREAMS", "app:s1", "app:s2", "0", "0")))
                .isNull();
        assertThat(acl.authorize("scoped", "xreadgroup",
                args("GROUP", "g", "c", "STREAMS", "app:s", "other:s", ">", ">")))
                .startsWith("NOPERM");

        // 二进制安全：两个不同的非法 UTF-8 字节序列不得因 U+FFFD 替换而被误判相同
        byte[] pat = new byte[]{'k', ':', (byte) 0x80};
        byte[] keySame = new byte[]{'k', ':', (byte) 0x80};
        byte[] keyDiff = new byte[]{'k', ':', (byte) 0xFF};
        assertThat(io.tieringkv.util.GlobMatcher.matches(pat, keySame)).isTrue();
        assertThat(io.tieringkv.util.GlobMatcher.matches(pat, keyDiff)).isFalse();
    }

    @Test
    void crossTypeIsolationForMgetGetDelGetSetAndRpoplpush() {
        TestCommandRunner runner = new TestCommandRunner(MemTable.create());
        runner.exec("hset", "h:sec", "f1", "secret_val");
        runner.exec("set", "s:ok", "hello");

        // MGET 遇非 String 返回 nil，严禁泄漏 TK\x01 编码
        RespArray mget = (RespArray) runner.exec("mget", "h:sec", "s:ok");
        assertThat(mget.values().get(0)).isEqualTo(RespNull.BULK_STRING);
        assertThat(((RespBulkString) mget.values().get(1)).bytes())
                .isEqualTo("hello".getBytes(StandardCharsets.UTF_8));

        // GETDEL 遇非 String 返回 WRONGTYPE 且不破坏删除原 Hash
        RespValue gd = runner.exec("getdel", "h:sec");
        assertThat(gd).isInstanceOf(RespError.class);
        assertThat(((RespError) gd).message()).contains("WRONGTYPE");
        assertThat(((RespBulkString) runner.exec("hget", "h:sec", "f1")).bytes())
                .isEqualTo("secret_val".getBytes(StandardCharsets.UTF_8));

        // GETSET 遇非 String 返回 WRONGTYPE 且不覆盖原 Hash
        RespValue gs = runner.exec("getset", "h:sec", "overwrite");
        assertThat(gs).isInstanceOf(RespError.class);
        assertThat(((RespError) gs).message()).contains("WRONGTYPE");
        assertThat(((RespBulkString) runner.exec("hget", "h:sec", "f1")).bytes())
                .isEqualTo("secret_val".getBytes(StandardCharsets.UTF_8));

        // RPOPLPUSH 遇非 List 返回 WRONGTYPE 而非未捕获异常
        RespValue rplp = runner.exec("rpoplpush", "h:sec", "dst:list");
        assertThat(rplp).isInstanceOf(RespError.class);
        assertThat(((RespError) rplp).message()).contains("WRONGTYPE");
    }

    @Test
    void blpopDisconnectDoesNotSwallowSubsequentPushAndPushWakesImmediately() throws Exception {
        MemTable mem = MemTable.create();
        try (KeyShardExecutor exec = new KeyShardExecutor(4, "blpop-cancel");
             TieringKvServer server = new TieringKvServer(
                     new ServerConfig("127.0.0.1", 0),
                     new CommandEngine(CommandRegistry.createDefault(), mem, exec),
                     new MetricsRegistry())) {
            server.start();
            int port = server.boundPort();

            // Client A 发起 BLPOP 5s 后立即 RST 断连
            Socket clientA = new Socket("127.0.0.1", port);
            clientA.setSoLinger(true, 0);
            clientA.getOutputStream().write(encode("BLPOP", "q:cancel", "5"));
            clientA.getOutputStream().flush();
            Thread.sleep(100);
            clientA.close(); // TCP RST
            Thread.sleep(150);

            // Client B 推送元素，等待 250ms 后必须仍在列表中未被僵尸等待者吞掉
            try (Socket clientB = new Socket("127.0.0.1", port)) {
                clientB.setSoTimeout(3_000);
                BufferedInputStream inB = new BufferedInputStream(clientB.getInputStream());
                OutputStream outB = clientB.getOutputStream();
                outB.write(encode("LPUSH", "q:cancel", "item1"));
                outB.flush();
                assertThat(readLine(inB)).isEqualTo(":1");

                Thread.sleep(250);
                outB.write(encode("LLEN", "q:cancel"));
                outB.flush();
                assertThat(readLine(inB)).isEqualTo(":1");

                outB.write(encode("LPOP", "q:cancel"));
                outB.flush();
                assertThat(readLine(inB)).isEqualTo("$5");
                assertThat(readLine(inB)).isEqualTo("item1");
            }
        }
    }

    @Test
    void scanFiltersByAclAndRunsLinearTimeWithoutRedos() {
        MemTable mem = MemTable.create();
        AclPolicy acl = new AclPolicy();
        acl.setUser("uapp", List.of("on", ">pw", "~app:*", "+@read"));
        CommandRegistry reg = CommandRegistry.createDefaultWithRuntime(
                () -> "# Server\r\n", java.util.Map.of(), null, null, null,
                acl, RuntimeConfigBridge.standaloneDefaults());
        CommandEngine engine = new CommandEngine(reg, mem, acl);

        mem.put("app:1".getBytes(StandardCharsets.UTF_8), "v".getBytes(StandardCharsets.UTF_8));
        mem.put("app:2".getBytes(StandardCharsets.UTF_8), "v".getBytes(StandardCharsets.UTF_8));
        mem.put("secret:1".getBytes(StandardCharsets.UTF_8), "v".getBytes(StandardCharsets.UTF_8));

        ConnectionContext ctx = new ConnectionContext();
        ctx.setAuthenticatedUser("uapp");
        ConnectionContext.attach(ctx);
        try {
            Set<String> seen = new HashSet<>();
            String cursor = "0";
            do {
                RespArray res = (RespArray) engine.execute(new io.tieringkv.command.RespCommand(
                        "scan", args(cursor, "COUNT", "1")));
                cursor = new String(((RespBulkString) res.values().get(0)).bytes(), StandardCharsets.UTF_8);
                for (RespValue k : ((RespArray) res.values().get(1)).values()) {
                    seen.add(new String(((RespBulkString) k).bytes(), StandardCharsets.UTF_8));
                }
            } while (!"0".equals(cursor));
            assertThat(seen).containsExactlyInAnyOrder("app:1", "app:2");

            // 奇数尾参 / 未知选项必须报语法错
            assertThat(engine.execute(new io.tieringkv.command.RespCommand(
                    "scan", args("0", "MATCH")))).isInstanceOf(RespError.class);
            assertThat(engine.execute(new io.tieringkv.command.RespCommand(
                    "scan", args("0", "BOGUS", "1")))).isInstanceOf(RespError.class);

            // ReDoS 防护：恶意通配符必须在几十毫秒内线性完成
            mem.put(("app:" + "a".repeat(500)).getBytes(StandardCharsets.UTF_8), "v".getBytes(StandardCharsets.UTF_8));
            long t0 = System.nanoTime();
            engine.execute(new io.tieringkv.command.RespCommand(
                    "scan", args("0", "MATCH", "app:a*a*a*a*a*a*a*a*a*a*b", "COUNT", "100")));
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isLessThan(200L);
        } finally {
            ConnectionContext.detach();
        }
    }

    @Test
    void stringRandomAndPopAllocationBoundsEnforced() {
        TestCommandRunner runner = new TestCommandRunner(MemTable.create());

        // SETRANGE 64 MiB > 16 MiB 默认上限拒绝
        RespValue sr = runner.exec("setrange", "k:sr", "67108864", "x");
        assertThat(sr).isInstanceOf(RespError.class);

        // SETBIT 512 MiB 偏移拒绝
        RespValue sb = runner.exec("setbit", "k:sb", "4294967295", "1");
        assertThat(sb).isInstanceOf(RespError.class);

        // SRANDMEMBER 空集合负 count 返回空数组不抛 IllegalArgumentException
        RespValue emptyRand = runner.exec("srandmember", "empty:set", "-5");
        assertThat(emptyRand).isEqualTo(new RespArray(List.of()));

        // SRANDMEMBER 超限负 count / Long.MIN_VALUE 拒绝
        runner.exec("sadd", "s:lim", "a", "b");
        assertThat(runner.exec("srandmember", "s:lim", "-10000")).isInstanceOf(RespError.class);
        assertThat(runner.exec("srandmember", "s:lim", Long.toString(Long.MIN_VALUE)))
                .isInstanceOf(RespError.class);

        // LPOP / SPOP 超过 Integer.MAX_VALUE 的正数不发生 32 位截断溢出为负数
        runner.exec("rpush", "l:ovf", "x", "y");
        RespValue lpopBig = runner.exec("lpop", "l:ovf", "4294967295"); // (int) == -1!
        assertThat(lpopBig).isInstanceOf(RespArray.class);
        assertThat(((RespArray) lpopBig).values()).hasSize(2);
    }

    private static byte[] encode(String... parts) {
        StringBuilder sb = new StringBuilder();
        sb.append('*').append(parts.length).append("\r\n");
        for (String p : parts) {
            byte[] b = p.getBytes(StandardCharsets.UTF_8);
            sb.append('$').append(b.length).append("\r\n").append(p).append("\r\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String readLine(BufferedInputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new EOFException("EOF");
            }
            if (b == '\n' && prev == '\r') {
                sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            sb.append((char) b);
            prev = b;
        }
    }
}
