package io.tieringkv.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.timeout.IdleStateEvent;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.CommandExecutor;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.protocol.FastRespCommand;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0404 Batch 2 Step 1 服务端背压与断连加固证伪测试（B2-P0-2 + 报告 07 排查）：
 * <ol>
 *   <li>出站通道不可写时立即暂停 {@code autoRead} 并禁止内联 GET 继续倾泻出站缓冲；</li>
 *   <li>慢消费者触发 {@code client-output-buffer-limit} 硬限被服务端主动断连，服务端存活且可服务新请求；</li>
 *   <li>存在在途命令或读暂停时，{@code READER_IDLE} 绝不误杀活跃连接；</li>
 *   <li>{@code 500 x 2KB} 随机二进制流水线连续压测零意外断连。</li>
 * </ol>
 */
class Batch2NetworkBackpressureFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void unwritableChannelPausesAutoReadDefersInlineGetsAndResumesFifo() {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        byte[] key = "big4k".getBytes(StandardCharsets.US_ASCII);
        byte[] val = new byte[4096];
        java.util.Arrays.fill(val, (byte) 'B');
        mem.put(key, val);

        AtomicBoolean holdFlush = new AtomicBoolean(true);
        ChannelOutboundHandlerAdapter stalledSocket = new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(ChannelHandlerContext ctx) {
                if (!holdFlush.get()) {
                    ctx.flush();
                }
            }
        };

        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
        CommandHandler handler = new CommandHandler(
                engine, new MetricsRegistry(), null, null, 4096,
                8L << 20, 4L << 20, 512L << 10, 60_000L);
        EmbeddedChannel ch = new EmbeddedChannel(stalledSocket, handler);
        try {
            // 极低写水位（低 512B / 高 1024B），让首批字节刷盘直接触发 !isWritable()
            ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(512, 1024));
            assertThat(ch.config().isAutoRead()).isTrue();

            // 发送 70 条 4KB 内联 GET：超过 256KiB 字节刷盘阈触发 write -> ChannelOutboundBuffer 超高水位
            for (int i = 0; i < 70; i++) {
                ch.writeInbound(FastRespCommand.get(key));
            }
            assertThat(ch.isWritable()).isFalse();
            assertThat(ch.config().isAutoRead())
                    .as("inline GET flood must pause autoRead via byte flush + writability check")
                    .isFalse();

            // 模拟对端恢复消费：解除 flush 阻塞，所有缓冲与延迟命令必须无损按序完成并恢复 autoRead
            holdFlush.set(false);
            ch.flush();
            ch.runPendingTasks();
            assertThat(ch.isWritable()).isTrue();
            assertThat(ch.config().isAutoRead()).isTrue();

            EmbeddedChannel decoder = new EmbeddedChannel(new RespDecoder());
            int count = 0;
            try {
                ByteBuf out;
                while ((out = ch.readOutbound()) != null) {
                    decoder.writeInbound(out);
                }
                RespValue decoded;
                while ((decoded = decoder.readInbound()) != null) {
                    assertThat(decoded).isInstanceOf(RespBulkString.class);
                    assertThat(((RespBulkString) decoded).bytes()).hasSize(4096);
                    count++;
                }
            } finally {
                decoder.finishAndReleaseAll();
            }
            assertThat(count).isEqualTo(70);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void hardOutputLimitDisconnectsSlowClientAndRecordsMetric() {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        byte[] key = "big64k".getBytes(StandardCharsets.US_ASCII);
        byte[] val = new byte[65_536];
        java.util.Arrays.fill(val, (byte) 'H');
        mem.put(key, val);
        byte[] smallKey = "small32k".getBytes(StandardCharsets.US_ASCII);
        byte[] smallVal = new byte[32_768];
        java.util.Arrays.fill(smallVal, (byte) 'S');
        mem.put(smallKey, smallVal);

        ChannelOutboundHandlerAdapter stalledSocket = new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(ChannelHandlerContext ctx) {
                // 模拟内核发送队列满，所有写出停留在 ChannelOutboundBuffer
            }
        };

        MetricsRegistry metrics = new MetricsRegistry();
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
        // 设定 512 KiB 硬限，触发多帧积压即刻熔断（v7.3.3 D1 / M2-P2-05：单条合法大响应解耦，多帧积压仍立断）
        CommandHandler handler = new CommandHandler(
                engine, metrics, null, null, 4096,
                512L << 10, 256L << 10, 64L << 10, 60_000L);
        EmbeddedChannel ch = new EmbeddedChannel(stalledSocket, handler);
        try {
            ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(16 * 1024, 64 * 1024));
            // 1) 首帧 32 KiB 滞留出站队列形成真实积压（pending > 0）
            ch.writeInbound(new RespArray(List.of(
                    new RespBulkString("GET".getBytes(StandardCharsets.US_ASCII)),
                    new RespBulkString(smallKey))));
            // 2) 后续 10 x 64KiB = 640KiB MGET 响应叠加积压超过 512KiB 硬限 -> 即刻熔断
            List<RespValue> args = new ArrayList<>();
            args.add(new RespBulkString("MGET".getBytes(StandardCharsets.US_ASCII)));
            for (int i = 0; i < 10; i++) {
                args.add(new RespBulkString(key));
            }
            ch.writeInbound(new RespArray(args));
            ch.runPendingTasks();

            assertThat(ch.isActive())
                    .as("slow client exceeding hard output buffer limit with multi-frame backlog must be disconnected")
                    .isFalse();
            assertThat(metrics.slowClientDisconnects()).isEqualTo(1L);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void slowConsumerIsDisconnectedByOutputBufferHardLimitWhileServerStaysHealthy() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(64L << 20));
        byte[] key = "gate:big64k".getBytes(StandardCharsets.US_ASCII);
        byte[] val = new byte[65_536];
        java.util.Arrays.fill(val, (byte) 'X');
        mem.put(key, val);

        MetricsRegistry metrics = new MetricsRegistry();
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
        try (TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0), engine, metrics)) {
            server.start();
            int port = server.boundPort();

            // 构造单条 200 x 64KiB = 12.8 MiB MGET，不读取响应必然突破 8 MiB 硬熔断
            StringBuilder mgetBuilder = new StringBuilder("*201\r\n$4\r\nMGET\r\n");
            for (int i = 0; i < 200; i++) {
                mgetBuilder.append("$11\r\ngate:big64k\r\n");
            }
            byte[] mgetBytes = mgetBuilder.toString().getBytes(StandardCharsets.US_ASCII);

            List<SocketChannel> slowSocks = new ArrayList<>();
            try {
                for (int i = 0; i < 4; i++) {
                    SocketChannel sc = SocketChannel.open(new InetSocketAddress("127.0.0.1", port));
                    sc.socket().setReceiveBufferSize(4096);
                    sc.configureBlocking(false);
                    slowSocks.add(sc);
                }
                long regDeadline = System.currentTimeMillis() + 3_000L;
                while (server.activeConnections() < slowSocks.size()
                        && System.currentTimeMillis() < regDeadline) {
                    Thread.sleep(10);
                }
                assertThat(server.activeConnections()).isEqualTo(slowSocks.size());

                ByteBuffer[] pending = new ByteBuffer[slowSocks.size()];
                for (int i = 0; i < slowSocks.size(); i++) {
                    pending[i] = ByteBuffer.wrap(mgetBytes);
                }
                long deadline = System.currentTimeMillis() + 6_000L;
                while (System.currentTimeMillis() < deadline && metrics.slowClientDisconnects() < slowSocks.size()) {
                    for (int i = 0; i < slowSocks.size(); i++) {
                        SocketChannel sc = slowSocks.get(i);
                        if (!sc.isOpen()) {
                            continue;
                        }
                        if (!pending[i].hasRemaining()) {
                            pending[i] = ByteBuffer.wrap(mgetBytes);
                        }
                        try {
                            sc.write(pending[i]);
                        } catch (Exception broken) {
                            // 对端已被服务端主动切断
                        }
                    }
                    Thread.sleep(20);
                }
                assertThat(metrics.slowClientDisconnects())
                        .as("slow non-reading clients must be actively disconnected by output buffer hard limit")
                        .isGreaterThanOrEqualTo(1L);
                assertThat(server.activeConnections()).isLessThan(slowSocks.size());
            } finally {
                for (SocketChannel sc : slowSocks) {
                    try {
                        sc.close();
                    } catch (Exception ignored) {
                    }
                }
            }

            // 正常客户端仍可立即 PING -> +PONG
            try (Socket healthy = new Socket("127.0.0.1", port)) {
                healthy.setSoTimeout(3_000);
                healthy.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
                healthy.getOutputStream().flush();
                byte[] buf = new byte[7];
                int n = healthy.getInputStream().read(buf);
                assertThat(new String(buf, 0, n, StandardCharsets.US_ASCII)).isEqualTo("+PONG\r\n");
            }
        }
    }

    @Test
    void exceptionCaughtUnwrapsDirectOomAndCountsUnexpectedDisconnects() {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
        MetricsRegistry metrics = new MetricsRegistry();
        EmbeddedChannel ch1 = new EmbeddedChannel(new CommandHandler(engine, metrics));
        try {
            ch1.pipeline().fireExceptionCaught(
                    new DecoderException(new OutOfMemoryError("direct buffer memory")));
            assertThat(ch1.isActive()).isFalse();
            assertThat(metrics.unexpectedDisconnects()).isEqualTo(1L);
        } finally {
            ch1.finishAndReleaseAll();
        }
        EmbeddedChannel ch2 = new EmbeddedChannel(new CommandHandler(engine, metrics));
        try {
            ch2.pipeline().fireExceptionCaught(new IllegalStateException("simulated pipeline boom"));
            assertThat(ch2.isActive()).isFalse();
            assertThat(metrics.unexpectedDisconnects()).isEqualTo(2L);
        } finally {
            ch2.finishAndReleaseAll();
        }
    }

    @Test
    void readerIdleDoesNotCloseConnectionWithInflightCommands() {
        Queue<Runnable> held = new ArrayDeque<>();
        CommandExecutor manual = new CommandExecutor() {
            @Override
            public boolean submit(byte[] key, Runnable task) {
                held.add(task);
                return true;
            }

            @Override
            public void close() {
            }
        };
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem, manual, null, null, null);
        CommandHandler handler = new CommandHandler(engine, new MetricsRegistry());
        EmbeddedChannel ch = new EmbeddedChannel(handler);
        try {
            ch.writeInbound(new RespArray(List.of(
                    new RespBulkString("ECHO".getBytes(StandardCharsets.US_ASCII)),
                    new RespBulkString("slow".getBytes(StandardCharsets.US_ASCII)))));
            assertThat(held).hasSize(1);

            // 在途命令尚未完成时触发 READER_IDLE，严禁误杀连接
            ch.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);
            assertThat(ch.isActive())
                    .as("READER_IDLE must NOT close connection while inflight > 0")
                    .isTrue();

            // 完成后变为空闲，再次触发 READER_IDLE 应正常关闭
            held.poll().run();
            ch.runPendingTasks();
            ch.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);
            assertThat(ch.isActive()).isFalse();
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void pipeline500x2KBRandomBinaryCompletesWithoutUnexpectedDisconnects() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(64L << 20));
        try (WALManager wal = new WALManager(new WALConfig(
                tempDir.resolve("wal"), 8L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 4,
                WALConfig.IoMode.NIO, false));
             KeyShardExecutor executor = new KeyShardExecutor(4, "pipe500");
             TieringKvServer server = new TieringKvServer(
                     new ServerConfig("127.0.0.1", 0, 100, 2, null, ServerConfig.TlsConfig.disabled()),
                     new CommandEngine(CommandRegistry.createDefault(), new WALStorageEngine(wal, mem), executor),
                     new MetricsRegistry())) {
            server.start();
            Random rng = new Random(42L);
            byte[] val = new byte[2048];
            try (Socket s = new Socket("127.0.0.1", server.boundPort())) {
                s.setSoTimeout(15_000);
                OutputStream out = s.getOutputStream();
                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                for (int round = 0; round < 5; round++) {
                    ByteBuf req = Unpooled.buffer(500 * 2120);
                    try {
                        for (int i = 0; i < 500; i++) {
                            rng.nextBytes(val);
                            byte[] key = ("p500:" + round + ":" + i).getBytes(StandardCharsets.US_ASCII);
                            req.writeBytes(("*3\r\n$3\r\nSET\r\n$" + key.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
                            req.writeBytes(key);
                            req.writeBytes(("\r\n$2048\r\n").getBytes(StandardCharsets.US_ASCII));
                            req.writeBytes(val);
                            req.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                        byte[] bytes = new byte[req.readableBytes()];
                        req.readBytes(bytes);
                        out.write(bytes);
                        out.flush();
                    } finally {
                        req.release();
                    }
                    for (int i = 0; i < 500; i++) {
                        String line = readLine(in);
                        assertThat(line).isEqualTo("+OK");
                    }
                }
            }
        }
    }

    private static String readLine(BufferedInputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new java.io.EOFException("unexpected EOF: " + sb);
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
