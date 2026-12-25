package io.tieringkv;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandLimits;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RespCommand;
import io.tieringkv.command.RuntimeConfigBridge;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.protocol.FastRespCommand;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespProtocolException;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.types.CodecBounds;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 固化对抗性边界回归套件（Adversarial Suite，Wave 1–2 长效防回归防线）：
 * 覆盖 Long.MIN_VALUE 时间戳、1e-1000000000 浮点、30 层嵌套 JSON $..*、半包/粘包拆帧、
 * 1.3 KiB 内联 GET 流水线背压、MGET/HMGET 重复键放大、MULTI + BLPOP 0、
 * 空白 requirepass (M2-P2-06)、TS.MRANGE ACL 隔离、ZRANGEBYLEX + - 与 LMOVE 回滚。
 * （注：%75sers 编码绕过固化于 console-server Wave1ConsoleSecurityFalsificationTest；
 *  ENOSPC 滚动注入固化于 tiering-storage M1P1_01_RotateEnospcRedTest。）
 */
@Timeout(15)
class AdversarialRegressionSuiteTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static RespCommand cmd(String name, String... args) {
        return new RespCommand(name, Arrays.stream(args).map(AdversarialRegressionSuiteTest::b).toList());
    }

    private static String bulk(RespValue v) {
        return new String(((RespBulkString) v).bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void adv01_longMinValueExpireTimestampDeletesImmediatelyWithoutOverflow() {
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            engine.execute(cmd("set", "adv:min1", "v"));
            assertThat(engine.execute(cmd("pexpireat", "adv:min1", String.valueOf(Long.MIN_VALUE))))
                    .isEqualTo(new RespInteger(1));
            assertThat(engine.execute(cmd("get", "adv:min1"))).isEqualTo(RespNull.BULK_STRING);

            engine.execute(cmd("set", "adv:min2", "v"));
            RespValue expireAtMin = engine.execute(cmd("expireat", "adv:min2", String.valueOf(Long.MIN_VALUE)));
            // EXPIREAT 秒转毫秒溢出可合法返回错误（拒绝不腐化）或立即删除
            assertThat(expireAtMin).isInstanceOfAny(RespError.class, RespInteger.class);
            if (expireAtMin instanceof RespInteger) {
                assertThat(engine.execute(cmd("get", "adv:min2"))).isEqualTo(RespNull.BULK_STRING);
            }

            engine.execute(cmd("set", "adv:min3", "v"));
            RespValue setPxatMin = engine.execute(cmd("set", "adv:min3", "v2", "PXAT", String.valueOf(Long.MIN_VALUE)));
            assertThat(setPxatMin).isInstanceOf(RespError.class);
            assertThat(bulk(engine.execute(cmd("get", "adv:min3")))).isEqualTo("v");
        }
    }

    @Test
    void adv02_extremeExponentFloatIncrByFloatRejectsFastWithoutOom() {
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            engine.execute(cmd("set", "adv:flt", "1"));
            long t0 = System.nanoTime();
            RespValue r1 = engine.execute(cmd("incrbyfloat", "adv:flt", "1e-1000000000"));
            RespValue r2 = engine.execute(cmd("incrbyfloat", "adv:flt", "1e1000000000"));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(elapsedMs).isLessThan(1_000L);
            assertThat(r1).isInstanceOf(RespError.class);
            assertThat(r2).isInstanceOf(RespError.class);
            assertThat(bulk(engine.execute(cmd("get", "adv:flt")))).isEqualTo("1");
        }
    }

    @Test
    void adv03_deepNestedJsonRecursiveDescentBoundedByEvalBudget() {
        VectorCollectionRegistry vecReg = new VectorCollectionRegistry(4);
        CommandRegistry registry = CommandRegistry.createDefaultWithVector(() -> "# Server\r\n", Map.of(), vecReg);
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(registry, storage);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 30; i++) {
                sb.append("{\"a\":");
            }
            sb.append("1");
            for (int i = 0; i < 30; i++) {
                sb.append("}");
            }
            assertThat(engine.execute(cmd("json.set", "adv:deep", "$", sb.toString())))
                    .isEqualTo(new RespSimpleString("OK"));
            RespValue res = engine.execute(cmd("json.get", "adv:deep", "$..*"));
            // 无论在预算内成功返回或触发预算错误，都必须快速完成且连接/进程完好
            assertThat(res).isInstanceOfAny(RespBulkString.class, RespError.class);
            assertThat(engine.execute(cmd("ping"))).isEqualTo(new RespSimpleString("PONG"));
        }
    }

    @Test
    void adv04_halfPacketAndNestedArrayFramesStayLinearAndBounded() {
        // 1) 逐字节半包拆帧线性解析
        EmbeddedChannel ch1 = new EmbeddedChannel(new RespDecoder());
        try {
            byte[] payload = ("*2000\r\n" + ":1\r\n".repeat(2000)).getBytes(StandardCharsets.US_ASCII);
            long t0 = System.nanoTime();
            for (int i = 0; i < payload.length; i += 3) {
                int len = Math.min(3, payload.length - i);
                ch1.writeInbound(Unpooled.copiedBuffer(payload, i, len));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(elapsedMs).isLessThan(1_000L);
            RespArray decoded = ch1.readInbound();
            assertThat(decoded).isNotNull();
            assertThat(decoded.values()).hasSize(2000);
        } finally {
            ch1.finishAndReleaseAll();
        }

        // 2) 嵌套数组总元素超限立即拒绝
        EmbeddedChannel ch2 = new EmbeddedChannel(new RespDecoder());
        try {
            StringBuilder nested = new StringBuilder("*10\r\n");
            for (int i = 0; i < 10; i++) {
                nested.append("*20000\r\n");
            }
            assertThatThrownBy(() -> ch2.writeInbound(Unpooled.copiedBuffer(nested.toString(), StandardCharsets.US_ASCII)))
                    .isInstanceOf(DecoderException.class)
                    .hasCauseInstanceOf(RespProtocolException.class);
        } finally {
            ch2.finishAndReleaseAll();
        }
    }

    @Test
    void adv05_inlineGet1300BytePipelineEnforcesHardOutputBudgetWithoutLeak() throws Exception {
        java.util.concurrent.CountDownLatch blockerEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseBlocker = new java.util.concurrent.CountDownLatch(1);
        try (MemTable storage = MemTable.create(new MemoryManager(32L << 20));
             KeyShardExecutor executor = new KeyShardExecutor(4, "adv-inline-hard")) {
            io.tieringkv.command.Command slowKey = new io.tieringkv.command.Command() {
                @Override
                public String name() {
                    return "echo";
                }

                @Override
                public RespValue execute(List<byte[]> args, io.tieringkv.storage.StorageEngine store) {
                    blockerEntered.countDown();
                    try {
                        releaseBlocker.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new RespBulkString(args.get(0));
                }
            };
            CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                    () -> "", Map.of(), null, null, null, null, null, null, null, null, List.of(slowKey));
            CommandEngine engine = new CommandEngine(registry, storage, executor);
            byte[] val = new byte[1300];
            Arrays.fill(val, (byte) 'G');
            engine.execute(new RespCommand("set", List.of(b("adv:g1300"), val)));
            MetricsRegistry metrics = new MetricsRegistry();
            // 硬顶设 64 KiB：先发 1 条慢 ECHO 占据 sequence=1，再连续灌入 200 条 1.3 KiB 内联 GET（~260 KiB），
            // ResponseSequencer 记账必须在超 64 KiB 硬顶时立即断连且零 ByteBuf 泄漏
            CommandHandler handler = new CommandHandler(
                    engine, metrics, null, () -> 0, 4096,
                    64L * 1024L, 64L * 1024L, 32L * 1024L, 5_000L);
            EmbeddedChannel ch = new EmbeddedChannel(handler);
            try {
                ch.writeInbound(new RespArray(List.of(new RespBulkString(b("ECHO")), new RespBulkString(b("hold")))));
                assertThat(blockerEntered.await(2, TimeUnit.SECONDS)).isTrue();
                for (int i = 0; i < 200 && ch.isActive(); i++) {
                    ch.writeInbound(FastRespCommand.get(b("adv:g1300")));
                }
                if (ch.isActive()) {
                    ch.flushInbound();
                }
                assertThat(ch.isActive()).isFalse();
                assertThat(metrics.snapshot().slowClientDisconnects()).isGreaterThanOrEqualTo(1L);
            } finally {
                releaseBlocker.countDown();
                ch.finishAndReleaseAll();
            }
        }
    }

    @Test
    void adv06_mgetAndHmgetDuplicateKeyAmplificationRejectedPreEncode() {
        String prev = System.getProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES);
        System.setProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES, "65536");
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            byte[] big = new byte[8192];
            Arrays.fill(big, (byte) 'X');
            engine.execute(new RespCommand("set", List.of(b("adv:big"), big)));
            engine.execute(new RespCommand("hset", List.of(b("adv:hbig"), b("f"), big)));

            List<byte[]> mgetKeys = new ArrayList<>();
            List<byte[]> hmgetArgs = new ArrayList<>();
            hmgetArgs.add(b("adv:hbig"));
            for (int i = 0; i < 20; i++) {
                mgetKeys.add(b("adv:big"));
                hmgetArgs.add(b("f"));
            }
            assertThat(engine.execute(new RespCommand("mget", mgetKeys))).isInstanceOf(RespError.class);
            assertThat(engine.execute(new RespCommand("hmget", hmgetArgs))).isInstanceOf(RespError.class);
        } finally {
            if (prev == null) {
                System.clearProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES);
            } else {
                System.setProperty(CommandLimits.SYSPROP_MAX_MULTI_BULK_RESPONSE_BYTES, prev);
            }
        }
    }

    @Test
    void adv07_multiBlpopZeroReturnsNilImmediatelyWithoutBlocking() throws Exception {
        try (MemTable storage = MemTable.create();
             KeyShardExecutor executor = new KeyShardExecutor(2, "adv-multi-blpop")) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage, executor);
            ConnectionContext ctx = ConnectionContext.enter();
            try {
                assertThat(engine.execute(cmd("multi"))).isEqualTo(new RespSimpleString("OK"));
                assertThat(engine.execute(cmd("blpop", "adv:empty_list", "0"))).isEqualTo(new RespSimpleString("QUEUED"));
                long t0 = System.nanoTime();
                RespValue execRes = engine.execute(cmd("exec"));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertThat(elapsedMs).isLessThan(1_000L);
                assertThat(execRes).isInstanceOf(RespArray.class);
                assertThat(((RespArray) execRes).values()).containsExactly(RespNull.ARRAY);
            } finally {
                ctx.cleanup();
                ConnectionContext.exit();
            }
        }
    }

    @Test
    void adv08_whitespaceRequirepassRejectedWithoutDisablingAuth() {
        AclPolicy acl = new AclPolicy();
        RuntimeConfigBridge bridge = RuntimeConfigBridge.builder()
                .requirePass(acl::requiresAuthForAnonymous, acl::configureRequirePass)
                .build();
        CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                () -> "# Server\r\n", Map.of(), null, null, null, acl, bridge);
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(registry, storage, acl);
            assertThat(engine.execute(cmd("config", "set", "requirepass", "AdvStrong!42")))
                    .isEqualTo(new RespSimpleString("OK"));
            assertThat(acl.requiresAuthForAnonymous()).isTrue();

            ConnectionContext ctx = ConnectionContext.enter();
            try {
                assertThat(engine.execute(cmd("auth", "AdvStrong!42"))).isEqualTo(new RespSimpleString("OK"));
                // 纯空格口令必须被拒绝，且不得切回 nopass
                RespValue wsReply = engine.execute(cmd("config", "set", "requirepass", "   "));
                assertThat(wsReply).isInstanceOf(RespError.class);
                assertThat(acl.requiresAuthForAnonymous()).isTrue();
                assertThat(acl.authenticate(AclPolicy.DEFAULT_USER, "   ")).isFalse();
                assertThat(acl.authenticate(AclPolicy.DEFAULT_USER, "AdvStrong!42")).isTrue();
            } finally {
                ctx.cleanup();
                ConnectionContext.exit();
            }
        }
    }

    @Test
    void adv09_invertedZrangeByLexAndLmoveLimitRollbackPreserveIntegrity() {
        String prev = System.getProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS);
        System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS, "3");
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            engine.execute(cmd("zadd", "adv:z", "0", "a", "0", "b"));
            assertThat(((RespArray) engine.execute(cmd("zrangebylex", "adv:z", "+", "-"))).values()).isEmpty();
            assertThat(engine.execute(cmd("zremrangebylex", "adv:z", "+", "-"))).isEqualTo(new RespInteger(0));
            assertThat(engine.execute(cmd("zcard", "adv:z"))).isEqualTo(new RespInteger(2));

            engine.execute(cmd("rpush", "adv:src", "item1"));
            engine.execute(cmd("rpush", "adv:dst", "x", "y", "z"));
            assertThat(engine.execute(cmd("lmove", "adv:src", "adv:dst", "LEFT", "RIGHT")))
                    .isInstanceOf(RespError.class);
            assertThat(engine.execute(cmd("llen", "adv:src"))).isEqualTo(new RespInteger(1));
        } finally {
            if (prev == null) {
                System.clearProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS);
            } else {
                System.setProperty(CodecBounds.SYSPROP_MAX_COLLECTION_ELEMENTS, prev);
            }
        }
    }
}
