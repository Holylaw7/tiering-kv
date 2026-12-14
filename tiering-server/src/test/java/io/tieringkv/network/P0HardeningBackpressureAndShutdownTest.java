package io.tieringkv.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.CommandExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v7.1.0 P0 收口加固证伪测试：
 * <ol>
 *   <li>{@link CommandHandler} 单连接流水线在途上限 + Netty {@code autoRead} 高低水位平滑反压（零丢命令、严守 FIFO）；</li>
 *   <li>{@link TieringKvServer#shutdown(long)} 在活跃连接与 EventLoop 提前异常终止场景下的有界退出，绝不永久卡死。</li>
 * </ol>
 */
class P0HardeningBackpressureAndShutdownTest {

    @Test
    void commandHandlerPausesAndResumesAutoReadWithHysteresisWithoutDroppingCommands() {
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
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefault(), mem, manualExecutor, null, null, null);
        CommandHandler handler = new CommandHandler(engine, new MetricsRegistry(), null, null, 4);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            assertThat(channel.config().isAutoRead()).isTrue();
            // 发送 3 条未触顶：保持 autoRead = true
            for (int i = 0; i < 3; i++) {
                channel.writeInbound(echoCommand("msg-" + i));
            }
            assertThat(heldTasks).hasSize(3);
            assertThat(channel.config().isAutoRead()).isTrue();

            // 第 4 条触及 maxInflight=4：立即关闭 autoRead 实施背压
            channel.writeInbound(echoCommand("msg-3"));
            assertThat(heldTasks).hasSize(4);
            assertThat(channel.config().isAutoRead()).isFalse();

            // 完成第 1 条（剩余 3 > 4/2=2）：迟滞区间内维持 autoRead = false 防止抖动
            heldTasks.poll().run();
            channel.runPendingTasks();
            assertThat(channel.config().isAutoRead()).isFalse();

            // 完成第 2 条（剩余 2 <= 4/2=2）：平滑恢复 autoRead = true
            heldTasks.poll().run();
            channel.runPendingTasks();
            assertThat(channel.config().isAutoRead()).isTrue();

            // 排空剩余 2 条并校验全部 4 条响应严格 FIFO 零丢失
            while (!heldTasks.isEmpty()) {
                heldTasks.poll().run();
                channel.runPendingTasks();
            }

            List<String> decoded = decodeAllOutboundStrings(channel);
            assertThat(decoded).containsExactly("msg-0", "msg-1", "msg-2", "msg-3");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void tieringKvServerShutdownRemainsBoundedEvenWhenWorkerEventLoopTerminatedPrematurely()
            throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
        TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0), engine, new MetricsRegistry());
        server.start();
        try (Socket client = new Socket("127.0.0.1", server.boundPort())) {
            client.setSoTimeout(3_000);
            client.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
            byte[] pong = new byte[7];
            int n = client.getInputStream().read(pong);
            assertThat(n).isGreaterThan(0);

            // 模拟 OOM 等极端异常导致 workerGroup 提前终止，随后执行 shutdown 必须有界完成且释放 shutdownLatch
            Field workerField = TieringKvServer.class.getDeclaredField("workerGroup");
            workerField.setAccessible(true);
            EventLoopGroup workerGroup = (EventLoopGroup) workerField.get(server);
            workerGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).await(2, TimeUnit.SECONDS);

            long t0 = System.nanoTime();
            server.shutdown(1_000L);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(elapsedMs).isLessThan(4_000L);

            // awaitTermination 应立即返回（shutdownLatch 已 countDown）
            Thread awaiter = new Thread(() -> {
                try {
                    server.awaitTermination();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaiter.start();
            awaiter.join(1_000L);
            assertThat(awaiter.isAlive()).isFalse();
        }
    }

    private static RespArray echoCommand(String msg) {
        return new RespArray(List.of(
                new RespBulkString("ECHO".getBytes(StandardCharsets.US_ASCII)),
                new RespBulkString(msg.getBytes(StandardCharsets.US_ASCII))));
    }

    private static List<String> decodeAllOutboundStrings(EmbeddedChannel channel) {
        EmbeddedChannel decoder = new EmbeddedChannel(new RespDecoder());
        List<String> values = new ArrayList<>();
        try {
            ByteBuf out;
            while ((out = channel.readOutbound()) != null) {
                decoder.writeInbound(out);
            }
            Object msg;
            while ((msg = decoder.readInbound()) != null) {
                if (msg instanceof RespBulkString bulk) {
                    values.add(new String(bulk.bytes(), StandardCharsets.US_ASCII));
                } else if (msg instanceof RespValue rv) {
                    values.add(rv.toString());
                }
            }
            return values;
        } finally {
            decoder.finishAndReleaseAll();
        }
    }
}
