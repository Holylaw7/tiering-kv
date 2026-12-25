package io.tieringkv.command;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.types.CodecBounds;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 2 Step 2.3 Red -> Green 证伪单测：
 * 覆盖 CommandRegistry 3 处构造期 off-by-one、M2-P1-03..10、M2-P1-15、M2-P2-02、M2-P2-03。
 */
@Timeout(20)
class Wave2CommandMetadataAndTxnFalsificationTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static List<byte[]> args(String... values) {
        return Arrays.stream(values).map(Wave2CommandMetadataAndTxnFalsificationTest::b).toList();
    }

    private static RespCommand cmd(String name, String... values) {
        return new RespCommand(name, args(values));
    }

    private static String bulk(RespValue v) {
        return new String(((RespBulkString) v).bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void commandRegistryConstructorFixesThreeOffByOneBugs() {
        AclPolicy acl = new AclPolicy();
        CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                () -> "# Server\r\n", Map.of(), null, null, null, acl, null);
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(registry, storage, acl);

            // 1) COMMAND COUNT 必须精确等于 registry.size()（不再少 1）
            RespValue count = engine.execute(cmd("command", "count"));
            assertThat(count).isEqualTo(new RespInteger(registry.size()));

            // 2) ACL CAT admin 必须包含 "acl" 与 "command"，ACL CAT transaction 必须包含 "exec"
            RespValue adminCats = engine.execute(cmd("acl", "cat", "admin"));
            assertThat(adminCats).isInstanceOf(RespArray.class);
            List<String> adminNames = ((RespArray) adminCats).values().stream().map(Wave2CommandMetadataAndTxnFalsificationTest::bulk).toList();
            assertThat(adminNames).contains("acl", "command");
            RespValue txnCats = engine.execute(cmd("acl", "cat", "transaction"));
            List<String> txnNames = ((RespArray) txnCats).values().stream().map(Wave2CommandMetadataAndTxnFalsificationTest::bulk).toList();
            assertThat(txnNames).contains("exec");

            // 3) MULTI/EXEC 内部必须可以执行 COMMAND COUNT
            ConnectionContext ctx = ConnectionContext.enter();
            try {
                assertThat(engine.execute(cmd("multi"))).isEqualTo(new RespSimpleString("OK"));
                assertThat(engine.execute(cmd("command", "count"))).isEqualTo(new RespSimpleString("QUEUED"));
                RespValue execRes = engine.execute(cmd("exec"));
                assertThat(execRes).isInstanceOf(RespArray.class);
                assertThat(((RespArray) execRes).values()).containsExactly(new RespInteger(registry.size()));
            } finally {
                ctx.cleanup();
                ConnectionContext.exit();
            }
        }
    }

    @Test
    void m2_p1_03_and_p2_02_03_aclExtractsRealKeysFiltersCrossKeyReadsAndMarksDangerousAdminCommands() {
        AclPolicy acl = new AclPolicy();
        acl.setUser("scoped", List.of("on", ">pw", "~app:*", "+@all", "-@dangerous"));

        // OBJECT/XGROUP 必须提取 args[1] 真实键而非 args[0] 子命令字面量
        assertThat(acl.authorize("scoped", "object", args("encoding", "app:k1"))).isNull();
        assertThat(acl.authorize("scoped", "object", args("encoding", "secret:k1"))).startsWith("NOPERM");
        assertThat(acl.authorize("scoped", "xgroup", args("create", "app:s1", "g1", "$"))).isNull();
        assertThat(acl.authorize("scoped", "xgroup", args("create", "secret:s1", "g1", "$"))).startsWith("NOPERM");

        // M2-P2-02: XREADGROUP 必须先跳过 GROUP <group> <consumer> 再找 STREAMS，即使 group 名为 "streams"
        assertThat(acl.authorize("scoped", "xreadgroup",
                args("GROUP", "streams", "app:fake", "STREAMS", "secret:s1", ">"))).startsWith("NOPERM");
        assertThat(acl.authorize("scoped", "xreadgroup",
                args("GROUP", "streams", "c1", "STREAMS", "app:s1", ">"))).isNull();

        // M2-P2-03: +@all -@dangerous 必须拦截全部高危管理/探测命令
        for (String dangerous : List.of("slowlog", "info", "bgsave", "lastsave",
                "snapshot.verify", "pitr.window", "pitr.plan", "vector.checkpoint",
                "cluster.tso", "cluster.pitr.flush")) {
            assertThat(acl.authorize("scoped", dangerous, args()))
                    .as("-@dangerous must block %s", dangerous)
                    .startsWith("NOPERM");
        }

        // M2-P1-03 (D4=A): TS.MRANGE 与 VECTOR.LIST 必须按用户键权限过滤结果，不得泄漏 secret:*
        VectorCollectionRegistry vecReg = new VectorCollectionRegistry(4);
        CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                () -> "# Server\r\n", Map.of(), vecReg, null, null, acl, null);
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(registry, storage, acl);
            ConnectionContext adminCtx = ConnectionContext.enter();
            try {
                engine.execute(cmd("ts.add", "app:cpu", "100", "1.5"));
                engine.execute(cmd("ts.add", "secret:salary", "100", "9999.0"));
                engine.execute(cmd("vector.add", "COLLECTION", "app_docs", "v1", "2", "1.0", "0.0"));
                engine.execute(cmd("vector.add", "COLLECTION", "secret_docs", "v2", "2", "0.0", "1.0"));
            } finally {
                adminCtx.cleanup();
                ConnectionContext.exit();
            }

            acl.setUser("scoped_vec", List.of("on", ">pw", "~app*", "+@read"));
            ConnectionContext userCtx = ConnectionContext.enter();
            try {
                userCtx.setAuthenticatedUser("scoped_vec");
                RespValue mrange = engine.execute(cmd("ts.mrange", "-inf", "+inf"));
                assertThat(mrange).isInstanceOf(RespArray.class);
                List<RespValue> series = ((RespArray) mrange).values();
                assertThat(series).hasSize(1);
                RespArray onlySeries = (RespArray) series.get(0);
                assertThat(bulk(onlySeries.values().get(0))).isEqualTo("app:cpu");

                RespValue vlist = engine.execute(cmd("vector.list"));
                assertThat(vlist).isInstanceOf(RespArray.class);
                List<String> colNames = ((RespArray) vlist).values().stream()
                        .map(item -> bulk(((RespArray) item).values().get(0)))
                        .toList();
                assertThat(colNames).containsExactly("app_docs");
            } finally {
                userCtx.cleanup();
                ConnectionContext.exit();
            }
        }
    }

    @Test
    void m2_p1_04_execRollbackCoversAllTouchedKeysAndDisallowsFlushdbInMulti() {
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            ConnectionContext ctx = ConnectionContext.enter();
            try {
                // 1) DEL k1 k2 + error -> k1 与 k2 均恢复
                engine.execute(cmd("set", "k1", "v1"));
                engine.execute(cmd("set", "k2", "v2"));
                engine.execute(cmd("set", "s", "notint"));
                engine.execute(cmd("multi"));
                engine.execute(cmd("del", "k1", "k2"));
                engine.execute(cmd("incr", "s"));
                engine.execute(cmd("exec"));
                assertThat(bulk(engine.execute(cmd("get", "k1")))).isEqualTo("v1");
                assertThat(bulk(engine.execute(cmd("get", "k2")))).isEqualTo("v2");

                // 2) RENAME src dst + error -> src 与原 dst 均恢复
                engine.execute(cmd("set", "src", "alpha"));
                engine.execute(cmd("set", "dst", "beta"));
                engine.execute(cmd("multi"));
                engine.execute(cmd("rename", "src", "dst"));
                engine.execute(cmd("incr", "s"));
                engine.execute(cmd("exec"));
                assertThat(bulk(engine.execute(cmd("get", "src")))).isEqualTo("alpha");
                assertThat(bulk(engine.execute(cmd("get", "dst")))).isEqualTo("beta");

                // 3) LMOVE src dst + error -> src 与 dst 列表均恢复
                engine.execute(cmd("rpush", "lsrc", "a", "b"));
                engine.execute(cmd("rpush", "ldst", "x"));
                engine.execute(cmd("multi"));
                engine.execute(cmd("lmove", "lsrc", "ldst", "LEFT", "RIGHT"));
                engine.execute(cmd("incr", "s"));
                engine.execute(cmd("exec"));
                assertThat(((RespArray) engine.execute(cmd("lrange", "lsrc", "0", "-1"))).values())
                        .extracting(Wave2CommandMetadataAndTxnFalsificationTest::bulk)
                        .containsExactly("a", "b");
                assertThat(((RespArray) engine.execute(cmd("lrange", "ldst", "0", "-1"))).values())
                        .extracting(Wave2CommandMetadataAndTxnFalsificationTest::bulk)
                        .containsExactly("x");

                // 4) FLUSHDB 在 MULTI 中必须被拒绝且不得清空既有数据
                long sizeBefore = ((RespInteger) engine.execute(cmd("dbsize"))).value();
                assertThat(sizeBefore).isGreaterThanOrEqualTo(3L);
                engine.execute(cmd("multi"));
                RespValue flushQueued = engine.execute(cmd("flushdb"));
                assertThat(flushQueued).isInstanceOf(RespError.class);
                RespValue flushExec = engine.execute(cmd("exec"));
                assertThat(flushExec).isInstanceOf(RespError.class);
                assertThat(((RespInteger) engine.execute(cmd("dbsize"))).value()).isEqualTo(sizeBefore);
            } finally {
                ctx.cleanup();
                ConnectionContext.exit();
            }
        }
    }

    @Test
    void m2_p1_05_watchAbortsOnMissingKeyAbaAndCoLocksExecAgainstConcurrentWrites() throws Exception {
        try (MemTable storage = MemTable.create(new MemoryManager(64L << 20));
             KeyShardExecutor executor = new KeyShardExecutor(4, "w2-watch-colock")) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage, executor);

            // Part A: 缺失键 WATCH -> SET -> DEL -> EXEC 必须检测到 ABA 并 abort
            ConnectionContext ctxA = ConnectionContext.enter();
            try {
                assertThat(engine.execute(cmd("watch", "aba:missing"))).isEqualTo(new RespSimpleString("OK"));
                engine.execute(cmd("set", "aba:missing", "v1"));
                engine.execute(cmd("del", "aba:missing"));
                engine.execute(cmd("multi"));
                engine.execute(cmd("set", "aba:out", "should_not_exist"));
                RespValue execRes = engine.execute(cmd("exec"));
                assertThat(execRes)
                        .as("WATCH on missing key followed by SET+DEL must abort EXEC (no ABA)")
                        .isEqualTo(RespNull.ARRAY);
                assertThat(engine.execute(cmd("get", "aba:out"))).isEqualTo(RespNull.BULK_STRING);
            } finally {
                ctxA.cleanup();
                ConnectionContext.exit();
            }

            // Part B: 并发 WATCH/EXEC 与另一连接写入同键，绝不允许出现 B 写落在 versionsMatch 与 INCR 之间导致 c=201
            byte[] pad = new byte[1024 * 1024];
            Arrays.fill(pad, (byte) 'P');
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                for (int round = 0; round < 20; round++) {
                    String cKey = "colock:c:" + round;
                    String padKey = "colock:pad:" + round;
                    engine.execute(cmd("set", cKey, "100"));

                    ConnectionContext txnCtx = new ConnectionContext();
                    ConnectionContext.attach(txnCtx);
                    try {
                        engine.execute(cmd("watch", cKey));
                        engine.execute(cmd("multi"));
                        engine.execute(new RespCommand("set", List.of(b(padKey), pad)));
                        engine.execute(cmd("incr", cKey));
                    } finally {
                        ConnectionContext.detach();
                    }

                    CountDownLatch go = new CountDownLatch(1);
                    Future<RespValue> execFuture = pool.submit(() -> {
                        go.await();
                        ConnectionContext.attach(txnCtx);
                        try {
                            return engine.executeAsync(cmd("exec")).get(5, TimeUnit.SECONDS);
                        } finally {
                            ConnectionContext.detach();
                        }
                    });
                    Future<RespValue> writerFuture = pool.submit(() -> {
                        go.await();
                        return engine.executeAsync(cmd("set", cKey, "200")).get(5, TimeUnit.SECONDS);
                    });
                    go.countDown();
                    execFuture.get(5, TimeUnit.SECONDS);
                    writerFuture.get(5, TimeUnit.SECONDS);
                    txnCtx.cleanup();

                    String finalVal = bulk(engine.execute(cmd("get", cKey)));
                    assertThat(finalVal)
                            .as("concurrent SET c 200 must never interleave between WATCH check and EXEC INCR c")
                            .isNotEqualTo("201");
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void m2_p1_06_multiEnforcesArityUnknownCommandQueueCapAndOomPrecheck() {
        AtomicBoolean oom = new AtomicBoolean(false);
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage,
                    (KeyShardExecutor) null, oom::get, null, null);
            ConnectionContext ctx = ConnectionContext.enter();
            try {
                // 1) 缺参 SET 在入队期立即报错，EXEC 返回 EXECABORT
                engine.execute(cmd("multi"));
                RespValue badArity = engine.execute(cmd("set", "only_key"));
                assertThat(badArity).isInstanceOf(RespError.class);
                engine.execute(cmd("ping"));
                RespValue aborted = engine.execute(cmd("exec"));
                assertThat(aborted).isInstanceOf(RespError.class);
                assertThat(((RespError) aborted).message()).contains("EXECABORT");

                // 2) 未知命令入队期立即报错，EXEC 返回 EXECABORT
                engine.execute(cmd("multi"));
                RespValue unknown = engine.execute(cmd("no.such.cmd", "a"));
                assertThat(unknown).isInstanceOf(RespError.class);
                RespValue aborted2 = engine.execute(cmd("exec"));
                assertThat(aborted2).isInstanceOf(RespError.class);
                assertThat(((RespError) aborted2).message()).contains("EXECABORT");

                // 3) 队列上限：超过 MAX_TXN_QUEUE_ENTRIES 必须拒绝
                engine.execute(cmd("multi"));
                int queued = 0;
                RespValue capErr = null;
                for (int i = 0; i < 2000; i++) {
                    RespValue r = engine.execute(cmd("set", "q:k", "v"));
                    if (r instanceof RespError) {
                        capErr = r;
                        break;
                    }
                    queued++;
                }
                assertThat(capErr)
                        .as("MULTI queue must reject commands beyond entry/byte limit")
                        .isNotNull();
                assertThat(queued).isLessThanOrEqualTo(1024);
                engine.execute(cmd("discard"));

                // 4) 内存压力下：MULTI 内写命令入队前与 EXEC 内均拒绝
                oom.set(true);
                engine.execute(cmd("multi"));
                RespValue oomReply = engine.execute(cmd("set", "oom:k", "v"));
                assertThat(oomReply).isInstanceOf(RespError.class);
                assertThat(((RespError) oomReply).message()).contains("OOM");
                engine.execute(cmd("discard"));
            } finally {
                ctx.cleanup();
                ConnectionContext.exit();
            }
        }
    }

    @Test
    void m2_p1_07_routingAndBarrierCoverMultiKeyAndSubcommandFirstCommands() throws Exception {
        // 使用确定性手动队列执行器，避免 EmbeddedEventLoop.inEventLoop() 跨线程竞态，同时直接证伪串行屏障
        java.util.ArrayDeque<Runnable> submitted = new java.util.ArrayDeque<>();
        io.tieringkv.execution.CommandExecutor manualExecutor = new io.tieringkv.execution.CommandExecutor() {
            @Override
            public boolean submit(byte[] key, Runnable task) {
                submitted.addLast(task);
                return true;
            }

            @Override
            public void close() {
            }
        };
        try (MemTable storage = MemTable.create(new MemoryManager(64L << 20))) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage, manualExecutor,
                    null, null, null);
            MetricsRegistry metrics = new MetricsRegistry();
            EmbeddedChannel channel = new EmbeddedChannel(new CommandHandler(engine, metrics));
            try {
                // 预置 lsrc=[a]
                engine.execute(cmd("rpush", "p07:lsrc", "a"));
                // 同连接流水线：LMOVE p07:lsrc p07:ldst LEFT LEFT 后紧跟 LPUSH p07:ldst b
                // 若 LMOVE 未加串行 barrier，两条命令会同时派发到执行器，LPUSH 可能超车导致 ldst=[a, b]
                channel.writeInbound(respArray("LMOVE", "p07:lsrc", "p07:ldst", "LEFT", "LEFT"));
                channel.writeInbound(respArray("LPUSH", "p07:ldst", "b"));
                channel.flushInbound();

                assertThat(submitted)
                        .as("LMOVE must hold a serial barrier so pipelined LPUSH stays deferred until LMOVE completes")
                        .hasSize(1);
                assertThat(metrics.deferredRequests()).isEqualTo(1L);

                // 完成 LMOVE 后，deferred 中的 LPUSH 才被派发
                submitted.pollFirst().run();
                assertThat(submitted).hasSize(1);
                assertThat(metrics.deferredRequests()).isZero();

                submitted.pollFirst().run();
                StringBuilder out = new StringBuilder();
                ByteBuf buf;
                while ((buf = channel.readOutbound()) != null) {
                    out.append(buf.toString(StandardCharsets.UTF_8));
                    buf.release();
                }
                assertThat(out.toString()).isEqualTo("$1\r\na\r\n:2\r\n");

                List<String> dst = ((RespArray) engine.execute(cmd("lrange", "p07:ldst", "0", "-1")))
                        .values().stream().map(Wave2CommandMetadataAndTxnFalsificationTest::bulk).toList();
                assertThat(dst)
                        .as("pipelined LMOVE followed by LPUSH on dst must execute in causal order [b, a]")
                        .containsExactly("b", "a");
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void m2_p1_08_hashWritesAreAtomicUnderConcurrencyAndPreserveTtl() throws Exception {
        try (MemTable storage = MemTable.create(new MemoryManager(64L << 20))) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);

            // 1) HSET/HDEL 必须保留键 TTL
            engine.execute(cmd("hset", "h:ttl", "f0", "v0"));
            engine.execute(cmd("pexpire", "h:ttl", "60000"));
            engine.execute(cmd("hset", "h:ttl", "f1", "v1"));
            assertThat(((RespInteger) engine.execute(cmd("pttl", "h:ttl"))).value()).isGreaterThan(0L);
            engine.execute(cmd("hdel", "h:ttl", "f0"));
            assertThat(((RespInteger) engine.execute(cmd("pttl", "h:ttl"))).value()).isGreaterThan(0L);

            // 2) 并发 HSET / HSETNX / HDEL 绝不丢更新
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Callable<Void>> hsetTasks = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    final int tid = t;
                    hsetTasks.add(() -> {
                        start.await();
                        for (int i = 0; i < 100; i++) {
                            engine.execute(cmd("hset", "h:conc", "t" + tid + ":f" + i, "val"));
                        }
                        return null;
                    });
                }
                List<Future<Void>> futs = hsetTasks.stream().map(pool::submit).toList();
                start.countDown();
                for (Future<Void> f : futs) {
                    f.get(10, TimeUnit.SECONDS);
                }
                assertThat(((RespInteger) engine.execute(cmd("hlen", "h:conc"))).value())
                        .as("4 concurrent threads x 100 HSET must lose zero fields")
                        .isEqualTo(400L);

                // 并发 HSETNX：4 线程竞争同一批 50 个缺失 field，总共只能产生恰好 50 个 :1
                AtomicInteger ones = new AtomicInteger();
                CountDownLatch nxStart = new CountDownLatch(1);
                List<Future<Void>> nxFuts = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    nxFuts.add(pool.submit(() -> {
                        nxStart.await();
                        for (int i = 0; i < 50; i++) {
                            RespValue r = engine.execute(cmd("hsetnx", "h:nx", "f" + i, "v"));
                            if (r instanceof RespInteger ri && ri.value() == 1L) {
                                ones.incrementAndGet();
                            }
                        }
                        return null;
                    }));
                }
                nxStart.countDown();
                for (Future<Void> f : nxFuts) {
                    f.get(10, TimeUnit.SECONDS);
                }
                assertThat(ones.get())
                        .as("concurrent HSETNX on 50 distinct fields must succeed exactly 50 times")
                        .isEqualTo(50);

                // 并发 HDEL：4 线程各自删 100 个不重叠 field，最终 HLEN 必须为 0
                CountDownLatch delStart = new CountDownLatch(1);
                List<Future<Void>> delFuts = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    final int tid = t;
                    delFuts.add(pool.submit(() -> {
                        delStart.await();
                        for (int i = 0; i < 100; i++) {
                            engine.execute(cmd("hdel", "h:conc", "t" + tid + ":f" + i));
                        }
                        return null;
                    }));
                }
                delStart.countDown();
                for (Future<Void> f : delFuts) {
                    f.get(10, TimeUnit.SECONDS);
                }
                assertThat(((RespInteger) engine.execute(cmd("hlen", "h:conc"))).value())
                        .as("concurrent HDEL of all 400 fields must leave HLEN=0")
                        .isZero();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void m2_p1_09_lmoveRestoresSourceElementWhenDestinationExceedsCollectionLimit() {
        String prev = System.getProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS);
        System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS, "4");
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            engine.execute(cmd("rpush", "lm:src", "keep_me", "tail"));
            engine.execute(cmd("rpush", "lm:dst", "d1", "d2", "d3", "d4"));

            RespValue res = engine.execute(cmd("lmove", "lm:src", "lm:dst", "LEFT", "RIGHT"));
            assertThat(res).isInstanceOf(RespError.class);
            assertThat(((RespError) res).message()).contains("collection size limit exceeded");

            // 源列表元素不得丢失！
            List<String> srcAfter = ((RespArray) engine.execute(cmd("lrange", "lm:src", "0", "-1")))
                    .values().stream().map(Wave2CommandMetadataAndTxnFalsificationTest::bulk).toList();
            assertThat(srcAfter)
                    .as("failed LMOVE due to destination CollectionLimitExceeded must roll back source element")
                    .containsExactly("keep_me", "tail");
        } finally {
            if (prev == null) {
                System.clearProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS);
            } else {
                System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS, prev);
            }
        }
    }

    @Test
    void m2_p1_10_zrangebylexAndZremrangebylexHandleInvertedPlusMinusBoundsCorrectly() {
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            engine.execute(cmd("zadd", "z:lex", "0", "alpha", "0", "beta", "0", "gamma"));

            // ZRANGEBYLEX k + - 必须返回空（绝不能返回全部元素！）
            RespValue inverted = engine.execute(cmd("zrangebylex", "z:lex", "+", "-"));
            assertThat(inverted).isInstanceOf(RespArray.class);
            assertThat(((RespArray) inverted).values()).isEmpty();

            // ZRANGEBYLEX k + [beta 与 ZRANGEBYLEX k [beta - 也必须返回空
            assertThat(((RespArray) engine.execute(cmd("zrangebylex", "z:lex", "+", "[beta"))).values()).isEmpty();
            assertThat(((RespArray) engine.execute(cmd("zrangebylex", "z:lex", "[beta", "-"))).values()).isEmpty();

            // ZREMRANGEBYLEX k + - 必须删除 0 个元素（绝不能清空整张 ZSet！）
            assertThat(engine.execute(cmd("zremrangebylex", "z:lex", "+", "-"))).isEqualTo(new RespInteger(0));
            assertThat(engine.execute(cmd("zcard", "z:lex"))).isEqualTo(new RespInteger(3));

            // 正常方向 ZRANGEBYLEX k - + 仍返回全部 3 个元素
            assertThat(((RespArray) engine.execute(cmd("zrangebylex", "z:lex", "-", "+"))).values()).hasSize(3);
        }
    }

    @Test
    void m2_p1_15_multiModelCodecsEnforceCollectionElementAndByteBounds() {
        String prevElems = System.getProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS);
        String prevBytes = System.getProperty(CodecBounds.SYSPROP_MAX_COLLECTION_BYTES);
        System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS, "16");
        System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_BYTES, "1024");
        try (MemTable storage = MemTable.create()) {
            VectorCollectionRegistry vecReg = new VectorCollectionRegistry(4);
            CommandRegistry registry = CommandRegistry.createDefaultWithVector(() -> "# Server\r\n", Map.of(), vecReg);
            CommandEngine engine = new CommandEngine(registry, storage);

            // 1) JSON 元素数超限（17 > 16）
            String tooManyJson = "[" + String.join(",", java.util.Collections.nCopies(17, "0")) + "]";
            RespValue jsonElemErr = engine.execute(cmd("json.set", "j:elem", "$", tooManyJson));
            assertThat(jsonElemErr).isInstanceOf(RespError.class);
            assertThat(((RespError) jsonElemErr).message()).contains("collection size limit exceeded");

            // 2) JSON 字节数超限（> 1024 B）
            String tooBigJson = "\"" + "a".repeat(1200) + "\"";
            RespValue jsonByteErr = engine.execute(cmd("json.set", "j:bytes", "$", tooBigJson));
            assertThat(jsonByteErr).isInstanceOf(RespError.class);
            assertThat(((RespError) jsonByteErr).message()).contains("collection size limit exceeded");

            // 3) TimeSeries 元素数超限（17 > 16）
            for (int i = 0; i < 16; i++) {
                assertThat(engine.execute(cmd("ts.add", "ts:elem", String.valueOf(i), "1.0")))
                        .isEqualTo(new RespSimpleString("OK"));
            }
            RespValue tsErr = engine.execute(cmd("ts.add", "ts:elem", "16", "1.0"));
            assertThat(tsErr).isInstanceOf(RespError.class);
            assertThat(((RespError) tsErr).message()).contains("collection size limit exceeded");

            // 4) Vector 编码维度超限（17 > 16）
            assertThatThrownBy(() -> MultiModelCodec.encodeVector(new float[17]))
                    .isInstanceOf(CodecBounds.CollectionLimitExceededException.class);
        } finally {
            if (prevElems == null) {
                System.clearProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS);
            } else {
                System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS, prevElems);
            }
            if (prevBytes == null) {
                System.clearProperty(CodecBounds.SYSPROP_MAX_COLLECTION_BYTES);
            } else {
                System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_BYTES, prevBytes);
            }
        }
    }

    private static RespArray respArray(String... tokens) {
        List<RespValue> items = new ArrayList<>(tokens.length);
        for (String t : tokens) {
            items.add(new RespBulkString(b(t)));
        }
        return new RespArray(items);
    }
}
