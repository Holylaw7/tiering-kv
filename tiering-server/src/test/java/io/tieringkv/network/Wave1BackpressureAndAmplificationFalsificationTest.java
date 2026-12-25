package io.tieringkv.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.HashCommand;
import io.tieringkv.command.MgetCommand;
import io.tieringkv.execution.CommandExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.network.connection.ResponseSequencer;
import io.tieringkv.protocol.FastRespCommand;
import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.types.HashCodec;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 1 Step 1.1（M2-P0-01 / M2-P0-02）证伪与防回归单测：
 * <ul>
 *   <li>M2-P0-01：覆盖内联 GET Path A（inflight==0 可写态）、Path B（inflight&gt;0 入 ResponseSequencer）、
 *       软限暂停 autoRead 滞回恢复、超硬限立即断开及 RespEncodedBuf 幂等零泄漏释放；</li>
 *   <li>M2-P0-02：覆盖 MGET 重复键放大与同构 HMGET 重复字段放大编码前 Fail-Fast 预算校验。</li>
 * </ul>
 */
@Timeout(15)
class Wave1BackpressureAndAmplificationFalsificationTest {

    private static final class HoldableInlineExecutor implements CommandExecutor {
        private final Deque<Runnable> held = new ArrayDeque<>();
        private final byte[] inlineKey;

        HoldableInlineExecutor(byte[] inlineKey) {
            this.inlineKey = inlineKey;
        }

        @Override
        public boolean submit(byte[] key, Runnable task) {
            held.addLast(task);
            return true;
        }

        @Override
        public boolean supportsInlineRead(byte[] key) {
            return Arrays.equals(inlineKey, key);
        }

        void releaseOne() {
            Runnable next = held.pollFirst();
            if (next != null) {
                next.run();
            }
        }

        @Override
        public void close() {
            held.clear();
        }
    }

    @Test
    void m2_p0_01_inlineGetPathBWhenInflightPositiveCountsTowardBudgetAndDisconnects() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        byte[] keyH = "H".getBytes(StandardCharsets.US_ASCII);
        byte[] valH = new byte[200 * 1024];
        Arrays.fill(valH, (byte) 'V');
        mem.put(keyH, valH);

        HoldableInlineExecutor executor = new HoldableInlineExecutor(keyH);
        MetricsRegistry metrics = new MetricsRegistry();
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem, executor, null, null, null);
        // hardLimit=512KiB, softLimit=128KiB
        CommandHandler handler = new CommandHandler(
                engine, metrics, null, null, 4096,
                512L << 10, 256L << 10, 128L << 10, 60_000L);
        EmbeddedChannel ch = new EmbeddedChannel(handler);
        try {
            // 1) SET a 1 进入异步执行器，保持 inflight == 1
            ch.writeInbound(FastRespCommand.set(
                    "a".getBytes(StandardCharsets.US_ASCII),
                    "1".getBytes(StandardCharsets.US_ASCII)));
            assertThat(ch.isActive()).isTrue();

            // 2) 连续 4 条内联 GET H（每条 200 KiB，第 3 条累计 600 KiB >= 512 KiB hardLimit），走 Path B 进入 ResponseSequencer
            int sent = 0;
            for (int i = 0; i < 4 && ch.isActive(); i++) {
                ch.writeInbound(FastRespCommand.get(keyH));
                sent++;
            }
            ch.runPendingTasks();

            assertThat(sent).isLessThanOrEqualTo(3);
            assertThat(ch.isActive())
                    .as("inline GET path B exceeding hard-limit in ResponseSequencer must disconnect immediately")
                    .isFalse();
            assertThat(metrics.slowClientDisconnects()).isEqualTo(1L);
        } finally {
            executor.releaseOne();
            ch.finishAndReleaseAll();
            mem.close();
        }
    }

    @Test
    void m2_p0_01_inlineGetPathBPausesAutoReadAtSoftLimitAndResumesAfterDrain() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        byte[] keyH = "H".getBytes(StandardCharsets.US_ASCII);
        byte[] valH = new byte[200 * 1024];
        Arrays.fill(valH, (byte) 'S');
        mem.put(keyH, valH);

        HoldableInlineExecutor executor = new HoldableInlineExecutor(keyH);
        MetricsRegistry metrics = new MetricsRegistry();
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem, executor, null, null, null);
        // hardLimit=1MiB, softLimit=128KiB -> 单条 200 KiB 落入 [soft, hard) 触发暂停 autoRead 但不断连
        CommandHandler handler = new CommandHandler(
                engine, metrics, null, null, 4096,
                1024L << 10, 256L << 10, 128L << 10, 60_000L);
        EmbeddedChannel ch = new EmbeddedChannel(handler);
        try {
            ch.writeInbound(FastRespCommand.set(
                    "a".getBytes(StandardCharsets.US_ASCII),
                    "1".getBytes(StandardCharsets.US_ASCII)));
            ch.writeInbound(FastRespCommand.get(keyH));
            ch.runPendingTasks();

            assertThat(ch.isActive()).isTrue();
            assertThat(ch.config().isAutoRead())
                    .as("ResponseSequencer pendingBytes >= softLimit must pause autoRead")
                    .isFalse();

            // 完成前序 SET，sequencer 排出并恢复 autoRead
            executor.releaseOne();
            ch.runPendingTasks();

            assertThat(ch.isActive()).isTrue();
            assertThat(ch.config().isAutoRead())
                    .as("autoRead must resume once ResponseSequencer drains below watermark")
                    .isTrue();
            assertThat(metrics.slowClientDisconnects()).isZero();
            // 读取全部出站缓冲验证 +OK 与 200 KiB bulk 完整送达
            int totalBytes = 0;
            ByteBuf out;
            while ((out = ch.readOutbound()) != null) {
                totalBytes += out.readableBytes();
                out.release();
            }
            assertThat(totalBytes).isGreaterThan(200 * 1024);
        } finally {
            ch.finishAndReleaseAll();
            mem.close();
        }
    }

    @Test
    void m2_p0_01_inlineGetPathAChecksHardLimitEvenWhenChannelRemainsWritable() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        byte[] keyH = "H".getBytes(StandardCharsets.US_ASCII);
        byte[] valH = new byte[200 * 1024];
        Arrays.fill(valH, (byte) 'A');
        mem.put(keyH, valH);

        ChannelOutboundHandlerAdapter stalledSocket = new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(ChannelHandlerContext ctx) {
                // 保持在 outbound buffer 中但高水位极大，使 isWritable() 始终为 true
            }
        };
        HoldableInlineExecutor executor = new HoldableInlineExecutor(keyH);
        MetricsRegistry metrics = new MetricsRegistry();
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem, executor, null, null, null);
        // hardLimit=256KiB，小于 Netty 4 MiB 高水位 -> channel.isWritable() 仍为 true
        CommandHandler handler = new CommandHandler(
                engine, metrics, null, null, 4096,
                256L << 10, 256L << 10, 64L << 10, 60_000L);
        EmbeddedChannel ch = new EmbeddedChannel(stalledSocket, handler);
        try {
            ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(2 << 20, 4 << 20));
            // 直接触发两次 channelRead（尚未触发 channelReadComplete）
            ChannelHandlerContext ctx = ch.pipeline().context(handler);
            handler.channelRead(ctx, FastRespCommand.get(keyH));
            handler.channelRead(ctx, FastRespCommand.get(keyH));
            ch.runPendingTasks();

            assertThat(ch.isActive())
                    .as("inline GET path A must enforce hard-limit even while channel.isWritable() is true")
                    .isFalse();
            assertThat(metrics.slowClientDisconnects()).isEqualTo(1L);
        } finally {
            ch.finishAndReleaseAll();
            mem.close();
        }
    }

    @Test
    void m2_p0_01_sequencerReleaseAllWithRespEncodedBufIsIdempotentAndZeroLeak() {
        ResponseSequencer sequencer = new ResponseSequencer();
        ByteBuf ringBuf = PooledByteBufAllocator.DEFAULT.ioBuffer(64, 64).writeZero(64);
        ByteBuf overflowBuf = PooledByteBufAllocator.DEFAULT.ioBuffer(128, 128).writeZero(128);
        RespEncodedBuf encodedRing = new RespEncodedBuf(ringBuf);
        RespEncodedBuf encodedOverflow = new RespEncodedBuf(overflowBuf);

        sequencer.complete(2L, encodedRing, v -> { });
        sequencer.complete(300L, encodedOverflow, v -> { });

        assertThat(sequencer.pendingCount()).isEqualTo(2);
        assertThat(sequencer.pendingBytes()).isEqualTo(64L + 128L);

        // 连续两次 releaseAll 必须幂等且零 IllegalReferenceCountException、零泄漏
        sequencer.releaseAll();
        sequencer.releaseAll();

        assertThat(sequencer.pendingCount()).isZero();
        assertThat(sequencer.pendingBytes()).isZero();
        assertThat(encodedRing.isReleased()).isTrue();
        assertThat(encodedOverflow.isReleased()).isTrue();
        assertThat(encodedRing.encodedBytes()).isEqualTo(64);
        assertThat(encodedOverflow.encodedBytes()).isEqualTo(128);
        assertThat(ringBuf.refCnt()).isZero();
        assertThat(overflowBuf.refCnt()).isZero();

        // 顺带验证顺序到达不触发异常
        List<RespValue> emitted = new ArrayList<>();
        sequencer.complete(1L, new RespSimpleString("OK"), emitted::add);
        assertThat(emitted).hasSize(1);
    }

    @Test
    void m2_p0_02_mgetRepeatedKeyAmplificationRejectedBeforeEncoding() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        try {
            byte[] key = "big1m".getBytes(StandardCharsets.US_ASCII);
            byte[] val = new byte[1024 * 1024];
            Arrays.fill(val, (byte) 'M');
            mem.put(key, TypedValueCodec.encodeString(val));

            List<byte[]> args = new ArrayList<>(40);
            for (int i = 0; i < 40; i++) {
                args.add(key);
            }
            RespValue res = new MgetCommand().execute(args, mem);
            assertThat(res.getClass())
                    .as("40 x 1 MiB = 40 MiB repeated MGET must fail-fast over 32 MiB multi-bulk cap")
                    .isEqualTo(RespError.class);
            assertThat(((RespError) res).message()).contains("response size limit exceeded");
        } finally {
            mem.close();
        }
    }

    @Test
    void m2_p0_02_hmgetRepeatedFieldAmplificationRejectedBeforeEncoding() {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        try {
            byte[] key = "hbig".getBytes(StandardCharsets.US_ASCII);
            byte[] field = "f1m".getBytes(StandardCharsets.US_ASCII);
            byte[] val = new byte[1024 * 1024];
            Arrays.fill(val, (byte) 'H');
            Map<io.tieringkv.storage.types.ByteArrayKey, byte[]> map = new LinkedHashMap<>();
            map.put(new io.tieringkv.storage.types.ByteArrayKey(field), val);
            mem.put(key, TypedValueCodec.encode(ValueType.HASH, HashCodec.encode(map)));

            List<byte[]> args = new ArrayList<>(41);
            args.add(key);
            for (int i = 0; i < 40; i++) {
                args.add(field);
            }
            RespValue res = new HashCommand("hmget").execute(args, mem);
            assertThat(res.getClass())
                    .as("40 x 1 MiB = 40 MiB repeated HMGET must fail-fast over 32 MiB multi-bulk cap")
                    .isEqualTo(RespError.class);
            assertThat(((RespError) res).message()).contains("response size limit exceeded");
        } finally {
            mem.close();
        }
    }
}
