package io.tieringkv.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RuntimeConfigBridge;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.execution.CommandExecutor;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.storage.ColdReadOptions;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 11C（ADR-0401）控制面零偏差证伪测试：
 * 覆盖 ACL 动态鉴权、MULTI/EXEC/WATCH 事务、SlowLog 记录、OOM 写拒绝、
 * {@code v7.1.0} {@code maxInflightPerConnection} 反压迟滞以及双独立 Kill Switch 优先级。
 */
class Wave11CControlPlaneParityTest {

    @Test
    void aclRequirePassKeyPatternAndDynamicConfigParityOnFastCommands() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        AclPolicy acl = new AclPolicy();
        acl.setUser("u1", List.of("on", ">secret", "~app:*", "+get", "+mset", "+del", "-set"));
        RuntimeConfigBridge bridge = RuntimeConfigBridge.builder()
                .requirePass(acl::requiresAuthForAnonymous, acl::configureRequirePass)
                .build();
        SlowLog slowLog = new SlowLog(0L, 64);
        KeyShardExecutor executor = new KeyShardExecutor(4, "wave11c-acl");
        CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                () -> "", Map.of(), null, null, null, acl, bridge, slowLog, null, null);
        CommandEngine engine = new CommandEngine(registry, mem, executor, null, acl, slowLog);
        TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0, 1000, 0, null, ServerConfig.TlsConfig.disabled(), true),
                engine, new MetricsRegistry());
        server.start();
        try (Socket admin = new Socket("127.0.0.1", server.boundPort());
             Socket user = new Socket("127.0.0.1", server.boundPort())) {
            admin.setSoTimeout(5_000);
            user.setSoTimeout(5_000);

            // 默认免密状态下 SET/GET/MSET/DEL 全部走 FastRespCommand 且均录入 SlowLog(threshold=0)
            assertThat(sendAndRead(admin, "SET", "app:k1", "v1")).isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(admin, "GET", "app:k1"))
                    .isEqualTo(new RespBulkString("v1".getBytes(StandardCharsets.UTF_8)));
            assertThat(sendAndRead(admin, "MSET", "app:k2", "v2", "sys:k3", "v3"))
                    .isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(admin, "DEL", "app:k2")).isEqualTo(new RespInteger(1));
            assertThat(slowLog.len()).isGreaterThanOrEqualTo(4);
            List<String> loggedCmds = slowLog.latest(10).stream()
                    .map(e -> e.arguments().get(0))
                    .toList();
            assertThat(loggedCmds).contains("set", "get", "mset", "del");

            // u1 登录后受命令权限与键前缀严格约束
            assertThat(sendAndRead(user, "AUTH", "u1", "secret")).isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(user, "GET", "app:k1"))
                    .isEqualTo(new RespBulkString("v1".getBytes(StandardCharsets.UTF_8)));
            assertThat(sendAndRead(user, "GET", "sys:k3"))
                    .isInstanceOfSatisfying(RespError.class,
                            err -> assertThat(err.message()).startsWith("NOPERM"));
            assertThat(sendAndRead(user, "SET", "app:k1", "blocked"))
                    .isInstanceOfSatisfying(RespError.class,
                            err -> assertThat(err.message()).startsWith("NOPERM"));
            assertThat(sendAndRead(user, "MSET", "app:ok", "1", "sys:bad", "2"))
                    .isInstanceOfSatisfying(RespError.class,
                            err -> assertThat(err.message()).startsWith("NOPERM"));
            assertThat(sendAndRead(user, "MSET", "app:ok1", "1", "app:ok2", "2"))
                    .isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(user, "DEL", "sys:k3"))
                    .isInstanceOfSatisfying(RespError.class,
                            err -> assertThat(err.message()).startsWith("NOPERM"));

            // 动态开启 requirepass 后，未认证连接发送 FastRespCommand 必须立即被 NOAUTH 拦截
            assertThat(sendAndRead(admin, "CONFIG", "SET", "requirepass", "topsecret"))
                    .isEqualTo(new RespSimpleString("OK"));
            try (Socket anon = new Socket("127.0.0.1", server.boundPort())) {
                anon.setSoTimeout(5_000);
                assertThat(sendAndRead(anon, "GET", "app:k1"))
                        .isInstanceOfSatisfying(RespError.class,
                                err -> assertThat(err.message()).startsWith("NOAUTH"));
                assertThat(sendAndRead(anon, "SET", "app:k1", "x"))
                        .isInstanceOfSatisfying(RespError.class,
                                err -> assertThat(err.message()).startsWith("NOAUTH"));
            }
        } finally {
            server.shutdown();
            executor.close();
        }
    }

    @Test
    void multiExecWatchAndOomWriteRejectionParityOnFastCommands() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        AtomicBoolean oom = new AtomicBoolean(false);
        KeyShardExecutor executor = new KeyShardExecutor(4, "wave11c-txn");
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefault(), mem, executor, oom::get, null, null);
        TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0, 1000, 0, null, ServerConfig.TlsConfig.disabled(), true),
                engine, new MetricsRegistry());
        server.start();
        try (Socket c1 = new Socket("127.0.0.1", server.boundPort());
             Socket c2 = new Socket("127.0.0.1", server.boundPort())) {
            c1.setSoTimeout(5_000);
            c2.setSoTimeout(5_000);

            // MULTI/EXEC 包含全部 4 类 FastRespCommand
            assertThat(sendAndRead(c1, "MULTI")).isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(c1, "SET", "tx:a", "1")).isEqualTo(new RespSimpleString("QUEUED"));
            assertThat(sendAndRead(c1, "MSET", "tx:b", "2", "tx:c", "3")).isEqualTo(new RespSimpleString("QUEUED"));
            assertThat(sendAndRead(c1, "GET", "tx:b")).isEqualTo(new RespSimpleString("QUEUED"));
            assertThat(sendAndRead(c1, "DEL", "tx:c")).isEqualTo(new RespSimpleString("QUEUED"));
            RespValue execResp = sendAndRead(c1, "EXEC");
            assertThat(execResp).isEqualTo(new RespArray(List.of(
                    new RespSimpleString("OK"),
                    new RespSimpleString("OK"),
                    new RespBulkString("2".getBytes(StandardCharsets.UTF_8)),
                    new RespInteger(1))));
            assertThat(sendAndRead(c1, "GET", "tx:c")).isEqualTo(RespNull.BULK_STRING);

            // WATCH 并发冲突返回 *-1
            assertThat(sendAndRead(c1, "WATCH", "tx:a")).isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(c2, "SET", "tx:a", "conflict")).isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(c1, "MULTI")).isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(c1, "SET", "tx:a", "stale")).isEqualTo(new RespSimpleString("QUEUED"));
            assertThat(sendAndRead(c1, "EXEC")).isEqualTo(RespNull.ARRAY);
            assertThat(sendAndRead(c1, "GET", "tx:a"))
                    .isEqualTo(new RespBulkString("conflict".getBytes(StandardCharsets.UTF_8)));

            // OOM 内存压力下：SET / MSET 拒绝，GET / DEL 放行
            oom.set(true);
            assertThat(sendAndRead(c1, "SET", "oom:k", "v"))
                    .isEqualTo(new RespError(CommandEngine.OOM_ERROR));
            assertThat(sendAndRead(c1, "MSET", "oom:k1", "v1", "oom:k2", "v2"))
                    .isEqualTo(new RespError(CommandEngine.OOM_ERROR));
            assertThat(sendAndRead(c1, "GET", "tx:a"))
                    .isEqualTo(new RespBulkString("conflict".getBytes(StandardCharsets.UTF_8)));
            assertThat(sendAndRead(c1, "DEL", "tx:a")).isEqualTo(new RespInteger(1));
        } finally {
            server.shutdown();
            executor.close();
        }
    }

    @Test
    void maxInflightBackpressureHysteresisAppliesEquallyToFastRespCommands() {
        Queue<Runnable> heldTasks = new ArrayDeque<>();
        CommandExecutor manualExecutor = new CommandExecutor() {
            @Override
            public boolean submit(byte[] key, Runnable task) {
                heldTasks.add(task);
                return true;
            }

            @Override
            public void close() {
            }
        };
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        mem.put("k0".getBytes(StandardCharsets.US_ASCII), "v0".getBytes(StandardCharsets.US_ASCII));
        mem.put("k1".getBytes(StandardCharsets.US_ASCII), "v1".getBytes(StandardCharsets.US_ASCII));
        mem.put("k2".getBytes(StandardCharsets.US_ASCII), "v2".getBytes(StandardCharsets.US_ASCII));
        mem.put("k3".getBytes(StandardCharsets.US_ASCII), "v3".getBytes(StandardCharsets.US_ASCII));

        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefault(), mem, manualExecutor, null, null, null);
        CommandHandler handler = new CommandHandler(engine, new MetricsRegistry(), null, null, 4);
        EmbeddedChannel channel = new EmbeddedChannel(new RespDecoder(true), handler);
        try {
            assertThat(channel.config().isAutoRead()).isTrue();
            for (int i = 0; i < 3; i++) {
                channel.writeInbound(Unpooled.copiedBuffer(
                        "*2\r\n$3\r\nGET\r\n$2\r\nk" + i + "\r\n", StandardCharsets.US_ASCII));
            }
            assertThat(heldTasks).hasSize(3);
            assertThat(channel.config().isAutoRead()).isTrue();

            // 第 4 条 FastRespCommand 触发暂停 autoRead
            channel.writeInbound(Unpooled.copiedBuffer(
                    "*2\r\n$3\r\nGET\r\n$2\r\nk3\r\n", StandardCharsets.US_ASCII));
            assertThat(heldTasks).hasSize(4);
            assertThat(channel.config().isAutoRead()).isFalse();

            // 放行 1 条（剩余 3 > 2）：仍保持暂停
            heldTasks.poll().run();
            channel.runPendingTasks();
            assertThat(channel.config().isAutoRead()).isFalse();

            // 放行第 2 条（剩余 2 <= 2）：恢复 autoRead
            heldTasks.poll().run();
            channel.runPendingTasks();
            assertThat(channel.config().isAutoRead()).isTrue();

            while (!heldTasks.isEmpty()) {
                heldTasks.poll().run();
                channel.runPendingTasks();
            }

            List<RespValue> replies = decodeAllOutbound(channel);
            assertThat(replies).containsExactly(
                    new RespBulkString("v0".getBytes(StandardCharsets.US_ASCII)),
                    new RespBulkString("v1".getBytes(StandardCharsets.US_ASCII)),
                    new RespBulkString("v2".getBytes(StandardCharsets.US_ASCII)),
                    new RespBulkString("v3".getBytes(StandardCharsets.US_ASCII)));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void yamlAndKillSwitchesDisableFastCommandAndColdZeroCopyCleanly(@TempDir Path tempDir) throws Exception {
        Path yaml = tempDir.resolve("application.yaml");
        Files.writeString(yaml, """
                server:
                  port: 0
                  resp-fast-command: false
                storage:
                  data-dir: %s
                  cold-zero-copy: false
                """.formatted(tempDir.toString().replace('\\', '/')));
        TieringConfig cfg = TieringConfig.load(yaml);
        assertThat(cfg.server().respFastCommand()).isFalse();
        assertThat(cfg.storage().coldZeroCopy()).isFalse();
        assertThat(cfg.describe())
                .contains("server.resp-fast-command=false")
                .contains("storage.cold-zero-copy=false");

        // 显式验证 ColdReadOptions 优先级 CLI > -D > ENV > YAML > default true
        assertThat(ColdReadOptions.resolveColdZeroCopyEnabled(null, null, k -> null, k -> null)).isTrue();
        assertThat(ColdReadOptions.resolveColdZeroCopyEnabled(null, false, k -> null, k -> null)).isFalse();
        assertThat(ColdReadOptions.resolveColdZeroCopyEnabled(null, true, k -> null, k -> "false")).isFalse();
        assertThat(ColdReadOptions.resolveColdZeroCopyEnabled(null, false, k -> "true", k -> "false")).isTrue();
        assertThat(ColdReadOptions.resolveColdZeroCopyEnabled("false", true, k -> "true", k -> "true")).isFalse();

        // 关闭 FastCommand 的端到端服务端完全等价运行
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        KeyShardExecutor executor = new KeyShardExecutor(2, "wave11c-off");
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefault(), mem, executor, null, null, null, false);
        TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0, 1000, 0, null, ServerConfig.TlsConfig.disabled(), false),
                engine, new MetricsRegistry());
        server.start();
        try (Socket client = new Socket("127.0.0.1", server.boundPort())) {
            client.setSoTimeout(5_000);
            assertThat(sendAndRead(client, "SET", "k", "val")).isEqualTo(new RespSimpleString("OK"));
            assertThat(sendAndRead(client, "GET", "k"))
                    .isEqualTo(new RespBulkString("val".getBytes(StandardCharsets.UTF_8)));
            assertThat(sendAndRead(client, "DEL", "k")).isEqualTo(new RespInteger(1));
        } finally {
            server.shutdown();
            executor.close();
        }
    }

    @Test
    void pipelinedSetFollowedImmediatelyByGetOnKeyShardExecutorPreservesReadYourOwnWrites() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        KeyShardExecutor executor = new KeyShardExecutor(4, "wave11c-ryow");
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefault(), mem, executor, null, null, null, true);
        TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0, 1000, 0, null, ServerConfig.TlsConfig.disabled(), true),
                engine, new MetricsRegistry());
        server.start();
        try (Socket client = new Socket("127.0.0.1", server.boundPort())) {
            client.setTcpNoDelay(true);
            client.setSoTimeout(5_000);
            OutputStream out = client.getOutputStream();
            InputStream in = client.getInputStream();
            EmbeddedChannel decoder = new EmbeddedChannel(new RespDecoder(false));
            byte[] buf = new byte[8192];
            try {
                // 单次 TCP 粘包连发 100 轮 SET k v_i + GET k，严检内联读绝不越过在途写读到旧值
                StringBuilder pipe = new StringBuilder();
                for (int i = 0; i < 100; i++) {
                    String v = "ver-" + i;
                    pipe.append("*3\r\n$3\r\nSET\r\n$4\r\nryow\r\n$")
                            .append(v.length()).append("\r\n").append(v).append("\r\n");
                    pipe.append("*2\r\n$3\r\nGET\r\n$4\r\nryow\r\n");
                }
                out.write(pipe.toString().getBytes(StandardCharsets.US_ASCII));
                out.flush();

                List<RespValue> replies = new ArrayList<>(200);
                while (replies.size() < 200) {
                    int n = in.read(buf);
                    if (n < 0) {
                        throw new IllegalStateException("unexpected EOF");
                    }
                    decoder.writeInbound(Unpooled.copiedBuffer(buf, 0, n));
                    RespValue v;
                    while ((v = decoder.readInbound()) != null) {
                        replies.add(v);
                    }
                }
                for (int i = 0; i < 100; i++) {
                    assertThat(replies.get(i * 2)).isEqualTo(new RespSimpleString("OK"));
                    assertThat(replies.get(i * 2 + 1))
                            .isEqualTo(new RespBulkString(("ver-" + i).getBytes(StandardCharsets.US_ASCII)));
                }
            } finally {
                decoder.finishAndReleaseAll();
            }
        } finally {
            server.shutdown();
            executor.close();
        }
    }

    private static RespValue sendAndRead(Socket socket, String... tokens) throws Exception {
        OutputStream out = socket.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append('*').append(tokens.length).append("\r\n");
        for (String t : tokens) {
            byte[] b = t.getBytes(StandardCharsets.UTF_8);
            sb.append('$').append(b.length).append("\r\n").append(t).append("\r\n");
        }
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();

        EmbeddedChannel decoder = new EmbeddedChannel(new RespDecoder(false));
        InputStream in = socket.getInputStream();
        byte[] buf = new byte[4096];
        try {
            while (true) {
                int n = in.read(buf);
                if (n < 0) {
                    throw new IllegalStateException("unexpected EOF from server");
                }
                decoder.writeInbound(Unpooled.copiedBuffer(buf, 0, n));
                RespValue decoded = decoder.readInbound();
                if (decoded != null) {
                    return decoded;
                }
            }
        } finally {
            decoder.finishAndReleaseAll();
        }
    }

    private static List<RespValue> decodeAllOutbound(EmbeddedChannel channel) {
        EmbeddedChannel decoder = new EmbeddedChannel(new RespDecoder(false));
        List<RespValue> values = new ArrayList<>();
        try {
            ByteBuf out;
            while ((out = channel.readOutbound()) != null) {
                decoder.writeInbound(out);
            }
            RespValue item;
            while ((item = decoder.readInbound()) != null) {
                values.add(item);
            }
            return values;
        } finally {
            decoder.finishAndReleaseAll();
        }
    }
}
