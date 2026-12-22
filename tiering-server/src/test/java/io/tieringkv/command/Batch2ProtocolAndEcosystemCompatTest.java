package io.tieringkv.command;

import io.tieringkv.ServerVersion;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.pubsub.ConnectionSubscriber;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0404 Batch 2 Step 2 证伪测试：
 * <ul>
 *   <li>HELLO 3（proto 为整数 :3、真实版本号、id/role、SETNAME 生效）；</li>
 *   <li>Pub/Sub 标准 3 元素顶层帧、多频道拆分帧、0 参 UNSUBSCRIBE、实时 EventLoop 异步推送与字节预算；</li>
 *   <li>SET [NX|XX] [EX|PX|EXAT|PXAT|KEEPTTL] [GET] 单 L3 原子条件写与 TK\x00/WRONGTYPE 隔离；</li>
 *   <li>SELECT 0、CLIENT SETNAME/GETNAME/ID/LIST、CONFIG GET appendonly、UNLINK、RENAME（跨分片防死锁+保 TTL）、INCRBYFLOAT、SSCAN、ZSCAN；</li>
 *   <li>SADD 返回新增基数与 SCRIPT LOAD 诚实 Fail-Fast。</li>
 * </ul>
 */
class Batch2ProtocolAndEcosystemCompatTest {

    @TempDir
    Path tempDir;

    @Test
    void hello3ReturnsIntegerProtoRealVersionIdRoleAndAppliesSetname() throws Exception {
        MemTable mem = MemTable.create();
        try (KeyShardExecutor exec = new KeyShardExecutor(2, "hello3");
             TieringKvServer server = new TieringKvServer(
                     new ServerConfig("127.0.0.1", 0),
                     new CommandEngine(CommandRegistry.createDefault(), mem, exec),
                     new MetricsRegistry())) {
            server.start();
            try (RespSocket c = new RespSocket(server.boundPort())) {
                Object resp = c.cmd("HELLO", "3", "SETNAME", "app-one");
                assertThat(resp).isInstanceOf(Map.class);
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) resp;
                assertThat(map.get("server")).isEqualTo("tiering-kv");
                assertThat(map.get("version")).isEqualTo(ServerVersion.current());
                assertThat(map.get("version")).isNotEqualTo("3.4.0");
                assertThat(map.get("proto")).isEqualTo(3L);
                assertThat(map.get("mode")).isEqualTo("standalone");
                assertThat(map.get("role")).isEqualTo("master");
                assertThat(map.get("id")).isInstanceOf(Long.class);
                assertThat((Long) map.get("id")).isPositive();

                assertThat(c.cmd("CLIENT", "GETNAME")).isEqualTo("app-one");
                assertThat(c.cmd("CLIENT", "ID")).isEqualTo(map.get("id"));
                Object list = c.cmd("CLIENT", "LIST");
                assertThat(list).isInstanceOf(String.class);
                assertThat((String) list).contains("name=app-one").contains("id=" + map.get("id"));
            }
        }
    }

    @Test
    void subscribeEmitsTopLevel3ElementFramesAndDeliversRealtimeAsyncPush() throws Exception {
        MemTable mem = MemTable.create();
        MetricsRegistry metrics = new MetricsRegistry();
        try (KeyShardExecutor exec = new KeyShardExecutor(4, "pubsub-rt");
             TieringKvServer server = new TieringKvServer(
                     new ServerConfig("127.0.0.1", 0),
                     new CommandEngine(CommandRegistry.createDefault(), mem, exec),
                     metrics)) {
            server.start();
            try (RespSocket sub = new RespSocket(server.boundPort());
                 RespSocket pub = new RespSocket(server.boundPort())) {
                // 多频道订阅必须输出 N 个独立顶层 *3 帧，第 3 元素为本连接累计订阅数
                sub.send("SUBSCRIBE", "b2:ch1", "b2:ch2");
                Object f1 = sub.read();
                Object f2 = sub.read();
                assertThat(f1).isEqualTo(List.of("subscribe", "b2:ch1", 1L));
                assertThat(f2).isEqualTo(List.of("subscribe", "b2:ch2", 2L));

                // 发布后订阅者无需再发送任何命令，必须实时收到异步推送消息
                assertThat(pub.cmd("PUBLISH", "b2:ch1", "hello-rt")).isEqualTo(1L);
                Object pushed = sub.read();
                assertThat(pushed).isEqualTo(List.of("message", "b2:ch1", "hello-rt"));

                // 模式订阅 + 实时推送
                Object pf = sub.cmd("PSUBSCRIBE", "b2:pat:*");
                assertThat(pf).isEqualTo(List.of("psubscribe", "b2:pat:*", 3L));
                assertThat(pub.cmd("PUBLISH", "b2:pat:42", "pat-msg")).isEqualTo(1L);
                Object patPush = sub.read();
                assertThat(patPush).isEqualTo(List.of("message", "b2:pat:42", "pat-msg"));

                // 0 参 UNSUBSCRIBE 退订全部直接频道（剩余 1 个 pattern 订阅）
                sub.send("UNSUBSCRIBE");
                Object u1 = sub.read();
                Object u2 = sub.read();
                assertThat(u1).isInstanceOf(List.class);
                assertThat(u2).isInstanceOf(List.class);
                @SuppressWarnings("unchecked")
                List<Object> ul2 = (List<Object>) u2;
                assertThat(ul2.get(0)).isEqualTo("unsubscribe");
                assertThat(ul2.get(2)).isEqualTo(1L);

                // 0 参 PUNSUBSCRIBE 退订全部模式订阅，归零
                Object pu = sub.cmd("PUNSUBSCRIBE");
                assertThat(pu).isEqualTo(List.of("punsubscribe", "b2:pat:*", 0L));
            }
        }
    }

    @Test
    void setSupportsFullOptionMatrixAtomically() {
        MemTable mem = MemTable.create();
        TestCommandRunner runner = new TestCommandRunner(mem);

        // NX + PX
        assertThat(runner.exec("set", "lock:1", "ownerA", "NX", "PX", "5000"))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(runner.exec("set", "lock:1", "ownerB", "NX", "PX", "5000"))
                .isEqualTo(RespNull.BULK_STRING);
        assertThat(bulkText(runner.exec("get", "lock:1"))).isEqualTo("ownerA");
        long ttl1 = ((RespInteger) runner.exec("pttl", "lock:1")).value();
        assertThat(ttl1).isGreaterThan(0L).isLessThanOrEqualTo(5000L);

        // XX + KEEPTTL + GET
        RespValue prev = runner.exec("set", "lock:1", "ownerB", "XX", "KEEPTTL", "GET");
        assertThat(bulkText(prev)).isEqualTo("ownerA");
        assertThat(bulkText(runner.exec("get", "lock:1"))).isEqualTo("ownerB");
        assertThat(((RespInteger) runner.exec("pttl", "lock:1")).value()).isGreaterThan(0L);

        // XX on absent key -> nil
        assertThat(runner.exec("set", "missing:xx", "v", "XX"))
                .isEqualTo(RespNull.BULK_STRING);
        assertThat(runner.exec("exists", "missing:xx")).isEqualTo(new RespInteger(0));

        // EXAT future / past
        long futureSec = (System.currentTimeMillis() / 1000L) + 60L;
        assertThat(runner.exec("set", "k:exat", "v", "EXAT", Long.toString(futureSec)))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(((RespInteger) runner.exec("ttl", "k:exat")).value()).isGreaterThan(10L);
        assertThat(runner.exec("set", "k:exat", "v2", "EXAT", "1"))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(runner.exec("get", "k:exat")).isEqualTo(RespNull.BULK_STRING);

        // GET on non-string key returns WRONGTYPE without modifying hash
        runner.exec("hset", "h:1", "f", "v");
        RespValue wt = runner.exec("set", "h:1", "oops", "GET");
        assertThat(wt).isInstanceOf(RespError.class);
        assertThat(((RespError) wt).message()).contains("WRONGTYPE");
        assertThat(bulkText(runner.exec("hget", "h:1", "f"))).isEqualTo("v");

        // TK\x00 string payload preserved through SET NX GET
        byte[] tkRaw = new byte[]{'T', 'K', 0, 'x', 'y'};
        assertThat(runner.exec("set", "tk:1", tkRaw, "NX"))
                .isEqualTo(new RespSimpleString("OK"));
        RespValue tkPrev = runner.exec("set", "tk:1", "plain", "GET");
        assertThat(((RespBulkString) tkPrev).bytes()).isEqualTo(tkRaw);

        // Conflicting flags rejected
        assertThat(runner.exec("set", "k", "v", "NX", "XX")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", "10", "PX", "1000")).isInstanceOf(RespError.class);
        assertThat(runner.exec("set", "k", "v", "EX", "0")).isInstanceOf(RespError.class);
    }

    @Test
    void compatCommandsSelectConfigAppendonlyUnlinkRenameIncrByFloatSscanZscan() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        try (WALManager wal = new WALManager(new WALConfig(
                tempDir.resolve("wal"), 4L << 20, WALConfig.FsyncPolicy.NO, 4, WALConfig.IoMode.NIO, false))) {
            WALStorageEngine storage = new WALStorageEngine(wal, mem);
            TestCommandRunner runner = new TestCommandRunner(storage);

            // SELECT
            assertThat(runner.exec("select", "0")).isEqualTo(new RespSimpleString("OK"));
            assertThat(runner.exec("select", "1")).isInstanceOf(RespError.class);
            assertThat(runner.exec("select", "notnum")).isInstanceOf(RespError.class);

            // CONFIG GET appendonly + multi-pattern
            RespArray aof = (RespArray) runner.exec("config", "get", "appendonly");
            assertThat(aof.values()).hasSize(2);
            assertThat(bulkText(aof.values().get(0))).isEqualTo("appendonly");
            assertThat(bulkText(aof.values().get(1))).isEqualTo("yes");
            RespArray multi = (RespArray) runner.exec("config", "get", "appendonly", "maxmemory");
            assertThat(multi.values()).hasSize(4);

            // UNLINK
            runner.exec("set", "u1", "1");
            runner.exec("set", "u2", "2");
            assertThat(runner.exec("unlink", "u1", "u2", "u3")).isEqualTo(new RespInteger(2));
            assertThat(runner.exec("exists", "u1", "u2")).isEqualTo(new RespInteger(0));

            // RENAME preserves TTL and works across shards without deadlock
            runner.exec("set", "src:key", "hello", "PX", "60000");
            assertThat(runner.exec("rename", "src:key", "dst:key")).isEqualTo(new RespSimpleString("OK"));
            assertThat(runner.exec("get", "src:key")).isEqualTo(RespNull.BULK_STRING);
            assertThat(bulkText(runner.exec("get", "dst:key"))).isEqualTo("hello");
            assertThat(((RespInteger) runner.exec("pttl", "dst:key")).value()).isGreaterThan(10_000L);
            assertThat(runner.exec("rename", "nope", "dst2")).isInstanceOf(RespError.class);

            // Cross-shard concurrent opposing RENAME a->b and b->a must never deadlock
            runner.exec("set", "swap:a", "A");
            runner.exec("set", "swap:b", "B");
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch go = new CountDownLatch(1);
                Future<?> f1 = pool.submit(() -> {
                    await(go);
                    for (int i = 0; i < 200; i++) {
                        runner.exec("rename", "swap:a", "swap:b");
                        runner.exec("set", "swap:a", "A" + i);
                    }
                });
                Future<?> f2 = pool.submit(() -> {
                    await(go);
                    for (int i = 0; i < 200; i++) {
                        runner.exec("rename", "swap:b", "swap:a");
                        runner.exec("set", "swap:b", "B" + i);
                    }
                });
                go.countDown();
                f1.get(10, TimeUnit.SECONDS);
                f2.get(10, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }

            // INCRBYFLOAT
            runner.exec("set", "flt", "0.1", "PX", "30000");
            assertThat(bulkText(runner.exec("incrbyfloat", "flt", "0.2"))).isEqualTo("0.3");
            assertThat(((RespInteger) runner.exec("pttl", "flt")).value()).isGreaterThan(1000L);
            assertThat(runner.exec("incrbyfloat", "flt", "nan")).isInstanceOf(RespError.class);
            assertThat(runner.exec("incrbyfloat", "flt", "inf")).isInstanceOf(RespError.class);

            // SSCAN
            runner.exec("sadd", "ss:1", "user:1", "user:2", "other:1");
            Set<String> sscanOut = new HashSet<>();
            String cur = "0";
            do {
                RespArray res = (RespArray) runner.exec("sscan", "ss:1", cur, "MATCH", "user:*", "COUNT", "1");
                cur = bulkText(res.values().get(0));
                for (RespValue v : ((RespArray) res.values().get(1)).values()) {
                    sscanOut.add(bulkText(v));
                }
            } while (!"0".equals(cur));
            assertThat(sscanOut).containsExactlyInAnyOrder("user:1", "user:2");

            // ZSCAN
            runner.exec("zadd", "zs:1", "1.5", "m:1", "2.5", "m:2", "3.5", "x:1");
            Map<String, String> zscanOut = new HashMap<>();
            cur = "0";
            do {
                RespArray res = (RespArray) runner.exec("zscan", "zs:1", cur, "MATCH", "m:*", "COUNT", "1");
                cur = bulkText(res.values().get(0));
                List<RespValue> items = ((RespArray) res.values().get(1)).values();
                for (int i = 0; i + 1 < items.size(); i += 2) {
                    zscanOut.put(bulkText(items.get(i)), bulkText(items.get(i + 1)));
                }
            } while (!"0".equals(cur));
            assertThat(zscanOut).containsEntry("m:1", "1.5").containsEntry("m:2", "2.5").hasSize(2);
        }
    }

    @Test
    void saddReturnsNewlyAddedCountAndScriptLoadFailsFast() {
        TestCommandRunner runner = new TestCommandRunner(MemTable.create());
        assertThat(runner.exec("sadd", "s:cnt", "a", "b")).isEqualTo(new RespInteger(2));
        assertThat(runner.exec("sadd", "s:cnt", "b", "c")).isEqualTo(new RespInteger(1));
        assertThat(runner.exec("sadd", "s:cnt", "a", "c")).isEqualTo(new RespInteger(0));

        RespValue load = runner.exec("script", "load", "return 1");
        assertThat(load).isInstanceOf(RespError.class);
        assertThat(((RespError) load).message()).contains("scripting engine not available");
        RespArray exists = (RespArray) runner.exec("script", "exists", "0".repeat(40));
        assertThat(((RespInteger) exists.values().get(0)).value()).isZero();
        assertThat(runner.exec("script", "flush")).isEqualTo(new RespSimpleString("OK"));
    }

    @Test
    void pubSubByteBudgetCoalescedWakeupAndLinearGlobNoRedos() {
        AtomicLong wakeups = new AtomicLong();
        AtomicLong droppedCallback = new AtomicLong();
        ConnectionSubscriber sub = new ConnectionSubscriber(1024, 1024L);
        sub.setPushListener(wakeups::incrementAndGet);
        sub.setDropListener(droppedCallback::addAndGet);

        byte[] payload = new byte[400];
        for (int i = 0; i < 100; i++) {
            sub.onMessage("ch", payload);
        }
        // 高扇出合并：100 条连续消息仅触发 1 次 EventLoop 唤醒
        assertThat(wakeups.get()).isEqualTo(1L);
        // 1024B 预算下最多容纳 2 条 402B 消息，其余 98 条淘汰并回调丢弃计数
        assertThat(sub.size()).isLessThanOrEqualTo(2);
        assertThat(sub.queuedBytes()).isLessThanOrEqualTo(1024L);
        assertThat(sub.dropped()).isEqualTo(droppedCallback.get()).isGreaterThanOrEqualTo(98L);

        // 清除标志并排空后再次发布应重新唤醒一次
        sub.clearPushScheduled();
        while (sub.poll() != null) {
            // drain
        }
        sub.onMessage("ch", new byte[10]);
        assertThat(wakeups.get()).isEqualTo(2L);

        // PubSubBroker 预编译线性时间 Glob 无 ReDoS
        io.tieringkv.pubsub.PubSubBroker broker = new io.tieringkv.pubsub.PubSubBroker();
        broker.psubscribe("a*a*a*a*a*a*a*a*a*a*a*a*b", (c, m) -> {
        });
        long t0 = System.nanoTime();
        int matched = broker.publish("a".repeat(2000), new byte[1]);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(matched).isZero();
        assertThat(elapsedMs).isLessThan(200L);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String bulkText(RespValue v) {
        return new String(((RespBulkString) v).bytes(), StandardCharsets.UTF_8);
    }

    /** 最小 RESP2/RESP3 客户端解析器，用于真实 TCP 线协议验证。 */
    private static final class RespSocket implements AutoCloseable {
        private final Socket socket;
        private final BufferedInputStream in;
        private final OutputStream out;

        RespSocket(int port) throws IOException {
            this.socket = new Socket("127.0.0.1", port);
            this.socket.setSoTimeout(5_000);
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
        }

        void send(String... parts) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append('*').append(parts.length).append("\r\n");
            for (String p : parts) {
                byte[] b = p.getBytes(StandardCharsets.UTF_8);
                sb.append('$').append(b.length).append("\r\n").append(p).append("\r\n");
            }
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        Object cmd(String... parts) throws IOException {
            send(parts);
            return read();
        }

        Object read() throws IOException {
            String line = readLine();
            char tag = line.charAt(0);
            String rest = line.substring(1);
            return switch (tag) {
                case '+' -> rest;
                case '-' -> "ERR:" + rest;
                case ':' -> Long.parseLong(rest);
                case '_' -> null;
                case '$' -> {
                    int n = Integer.parseInt(rest);
                    if (n < 0) {
                        yield null;
                    }
                    byte[] data = in.readNBytes(n);
                    in.readNBytes(2); // CRLF
                    yield new String(data, StandardCharsets.UTF_8);
                }
                case '*', '>' -> {
                    int n = Integer.parseInt(rest);
                    if (n < 0) {
                        yield null;
                    }
                    List<Object> list = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) {
                        list.add(read());
                    }
                    yield list;
                }
                case '%' -> {
                    int n = Integer.parseInt(rest);
                    Map<String, Object> map = new HashMap<>(n * 2);
                    for (int i = 0; i < n; i++) {
                        Object k = read();
                        Object v = read();
                        map.put(String.valueOf(k), v);
                    }
                    yield map;
                }
                default -> throw new IOException("unsupported RESP tag: " + line);
            };
        }

        private String readLine() throws IOException {
            StringBuilder sb = new StringBuilder();
            int prev = -1;
            while (true) {
                int b = in.read();
                if (b == -1) {
                    throw new EOFException("EOF reading RESP line: " + sb);
                }
                if (b == '\n' && prev == '\r') {
                    sb.setLength(sb.length() - 1);
                    return sb.toString();
                }
                sb.append((char) b);
                prev = b;
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
