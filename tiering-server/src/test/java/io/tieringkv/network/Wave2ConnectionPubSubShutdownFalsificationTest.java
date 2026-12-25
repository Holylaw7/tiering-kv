package io.tieringkv.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.PubSubCommand;
import io.tieringkv.command.RespCommand;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.pubsub.ConnectionSubscriber;
import io.tieringkv.pubsub.PubSubBroker;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 2 Step 2.2 Red -> Green 证伪单测（M2-P1-02 / 11 / 12 / 13 / 14 + M2-P2-07）。
 */
@Timeout(15)
class Wave2ConnectionPubSubShutdownFalsificationTest {

    @Test
    void m2_p1_02_scanCursorTableEnforcesTotalByteBudgetAcrossLargeKeys() throws Exception {
        try (MemTable storage = MemTable.create(new MemoryManager(64L << 20))) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            byte[] bigField = new byte[512 * 1024];
            Arrays.fill(bigField, (byte) 'A');
            engine.execute(new RespCommand("hset", List.of(
                    bytes("w2:cur:hash"), bigField, bytes("v"), bytes("Z"), bytes("v"))));

            List<String> cursors = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                RespValue reply = engine.execute(new RespCommand("hscan", List.of(
                        bytes("w2:cur:hash"), bytes("0"), bytes("MATCH"), bytes("no_match"), bytes("COUNT"), bytes("1"))));
                assertThat(reply).isInstanceOf(RespArray.class);
                RespArray arr = (RespArray) reply;
                cursors.add(new String(((io.tieringkv.protocol.RespBulkString) arr.values().get(0)).bytes(),
                        StandardCharsets.UTF_8));
            }
            // 最早的 512 KiB 游标应因总字节预算（默认 1~2 MiB）被淘汰，续扫返回 0 而非无限保留 32×512KiB
            RespValue oldestResume = engine.execute(new RespCommand("hscan", List.of(
                    bytes("w2:cur:hash"), bytes(cursors.get(0)), bytes("COUNT"), bytes("10"))));
            assertThat(oldestResume).isInstanceOf(RespArray.class);
            RespArray oldestArr = (RespArray) oldestResume;
            assertThat(oldestArr.values().get(1)).isInstanceOf(RespArray.class);
            assertThat(((RespArray) oldestArr.values().get(1)).values())
                    .as("oldest huge cursor must have been evicted by ScanCursorTable byte budget")
                    .isEmpty();

            // 最新游标仍保留并可正确续扫出 Z=v
            RespValue newestResume = engine.execute(new RespCommand("hscan", List.of(
                    bytes("w2:cur:hash"), bytes(cursors.get(cursors.size() - 1)), bytes("COUNT"), bytes("10"))));
            assertThat(newestResume).isInstanceOf(RespArray.class);
            RespArray newestArr = (RespArray) newestResume;
            assertThat(((RespArray) newestArr.values().get(1)).values()).hasSize(2);
        }
    }

    @Test
    void m2_p1_11_keyShardExecutorCloseDoesNotInterruptActiveWorker() throws Exception {
        KeyShardExecutor executor = new KeyShardExecutor(1, "w2-no-interrupt");
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean sawInterrupt = new AtomicBoolean(false);
        AtomicBoolean completed = new AtomicBoolean(false);
        try {
            executor.submit(bytes("k1"), () -> {
                started.countDown();
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(650L);
                while (System.nanoTime() < end) {
                    if (Thread.currentThread().isInterrupted()) {
                        sawInterrupt.set(true);
                    }
                    Thread.onSpinWait();
                }
                completed.set(true);
            });
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            // 超过旧 500ms join 阈值：修复后 close() 严禁 interrupt 正在执行写盘任务的 worker
            executor.close();
            assertThat(sawInterrupt.get())
                    .as("KeyShardExecutor.close() must not interrupt an active worker executing FileChannel I/O")
                    .isFalse();
            assertThat(completed.get())
                    .as("Active worker task (650ms) must finish cleanly without interruption")
                    .isTrue();
        } finally {
            executor.close();
        }
    }

    @Test
    void m2_p1_12_subscribeAfterContextCleanupMustNotLeakSubscriberInBroker() {
        PubSubBroker broker = new PubSubBroker();
        PubSubCommand subscribeCmd = new PubSubCommand("subscribe", broker);
        PubSubCommand psubscribeCmd = new PubSubCommand("psubscribe", broker);

        ConnectionContext ctx = ConnectionContext.enter();
        try {
            // 模拟 channelInactive 在异步 SUBSCRIBE/PSUBSCRIBE 执行前先完成 cleanup
            ctx.cleanup();
            subscribeCmd.execute(List.of(bytes("w2:race:ch")), null);
            psubscribeCmd.execute(List.of(bytes("w2:race:pat:*")), null);
        } finally {
            ConnectionContext.exit();
        }

        assertThat(broker.publish("w2:race:ch", bytes("ping")))
                .as("closed connection must not leak channel subscriber into PubSubBroker")
                .isZero();
        assertThat(broker.publish("w2:race:pat:1", bytes("ping")))
                .as("closed connection must not leak pattern subscriber into PubSubBroker")
                .isZero();
    }

    @Test
    void m2_p1_13_overBudgetPublishIsDroppedBeforeCloningPayload() {
        // 预算 64 KiB，投递 256 KiB 消息：必须在 clone 之前直接 drop，队列字节为 0，dropped=1
        ConnectionSubscriber subscriber = new ConnectionSubscriber(64, 64 * 1024L);
        byte[] oversized = new byte[256 * 1024];
        subscriber.onMessage("w2:oversized", oversized);
        assertThat(subscriber.size()).isZero();
        assertThat(subscriber.queuedBytes()).isZero();
        assertThat(subscriber.dropped()).isEqualTo(1L);

        // 多个订阅者共享单次 broker 投递且不重复计数已丢弃超预算分配
        PubSubBroker broker = new PubSubBroker();
        List<ConnectionSubscriber> subs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            ConnectionSubscriber s = new ConnectionSubscriber(64, 64 * 1024L);
            subs.add(s);
            broker.subscribe("w2:fanout", s);
        }
        broker.publish("w2:fanout", oversized);
        for (ConnectionSubscriber s : subs) {
            assertThat(s.dropped()).isEqualTo(1L);
            assertThat(s.queuedBytes()).isZero();
        }
    }

    @Test
    void m2_p1_14_pubsubCapsSubscriptionsAndDeduplicatesSingleSubscriberPatternFanout() {
        PubSubBroker broker = new PubSubBroker();
        PubSubCommand subscribeCmd = new PubSubCommand("subscribe", broker);
        PubSubCommand psubscribeCmd = new PubSubCommand("psubscribe", broker);

        ConnectionContext ctx = ConnectionContext.enter();
        try {
            // 1) 单连接超过上限的批量 SUBSCRIBE 必须被拒绝
            List<byte[]> tooManyChannels = new ArrayList<>();
            for (int i = 0; i < 6000; i++) {
                tooManyChannels.add(bytes("w2:ch:" + i));
            }
            RespValue subReply = subscribeCmd.execute(tooManyChannels, null);
            assertThat(subReply)
                    .as("SUBSCRIBE with 6000 channels must be rejected by per-connection cap")
                    .isInstanceOf(RespError.class);

            // 2) 单连接超过上限的批量 PSUBSCRIBE 必须被拒绝
            List<byte[]> tooManyPatterns = new ArrayList<>();
            for (int i = 0; i < 6000; i++) {
                tooManyPatterns.add(bytes("w2:pat:" + i + ":*"));
            }
            RespValue psubReply = psubscribeCmd.execute(tooManyPatterns, null);
            assertThat(psubReply)
                    .as("PSUBSCRIBE with 6000 patterns must be rejected by per-connection pattern cap")
                    .isInstanceOf(RespError.class);

            // 3) 同一订阅者注册多个重叠 pattern 时，单次 PUBLISH 不得对其扇出 N 次重复投递
            psubscribeCmd.execute(List.of(bytes("w2:dup:*"), bytes("w2:dup:a*"), bytes("w2:*")), null);
            int receivers = broker.publish("w2:dup:alpha", bytes("hello"));
            assertThat(receivers)
                    .as("single subscriber matching 3 overlapping patterns must receive at most 1 delivery per PUBLISH")
                    .isEqualTo(1);
            assertThat(ctx.subscriber().size()).isEqualTo(1);
        } finally {
            ctx.cleanup();
            ConnectionContext.exit();
        }
    }

    @Test
    void m2_p2_07_deferredCommandsAreTrackedAndRejectedWhenShutdownBegins() throws Exception {
        MetricsRegistry metrics = new MetricsRegistry();
        CountDownLatch barrierEntered = new CountDownLatch(1);
        CountDownLatch releaseBarrier = new CountDownLatch(1);
        try (MemTable storage = MemTable.create(new MemoryManager(16L << 20));
             KeyShardExecutor executor = new KeyShardExecutor(1, "w2-deferred-shutdown")) {
            io.tieringkv.command.Command blockingBarrier = new io.tieringkv.command.Command() {
                @Override
                public String name() {
                    return "dbsize";
                }

                @Override
                public RespValue execute(List<byte[]> args, io.tieringkv.storage.StorageEngine store) {
                    barrierEntered.countDown();
                    try {
                        releaseBarrier.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new RespInteger(0);
                }
            };
            CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                    () -> "", java.util.Map.of(), null, null, null, null, null, null, null, null,
                    List.of(blockingBarrier));
            CommandEngine engine = new CommandEngine(registry, storage, executor);
            EmbeddedChannel channel = new EmbeddedChannel(new CommandHandler(engine, metrics));
            try {
                // 1) DBSIZE 是串行屏障命令，进入分片线程并阻塞
                channel.writeInbound(new RespArray(List.of(new RespBulkString(bytes("DBSIZE")))));
                assertThat(barrierEntered.await(2, TimeUnit.SECONDS)).isTrue();
                // 2) 后续 PING 因 barrierRunning 落入 deferred 队列
                channel.writeInbound(new RespArray(List.of(new RespBulkString(bytes("PING")))));
                assertThat(metrics.deferredRequests())
                        .as("deferred command must be counted in MetricsRegistry")
                        .isEqualTo(1L);
                // 3) 停机开始，停止接收新请求，再释放屏障
                metrics.stopAccepting();
                releaseBarrier.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                StringBuilder out = new StringBuilder();
                while (System.nanoTime() < deadline && out.indexOf("shutting down") < 0) {
                    channel.runPendingTasks();
                    ByteBuf buf;
                    while ((buf = channel.readOutbound()) != null) {
                        out.append(buf.toString(StandardCharsets.UTF_8));
                        buf.release();
                    }
                    Thread.sleep(10);
                }
                assertThat(out.toString()).contains("-ERR server shutting down");
                assertThat(metrics.deferredRequests()).isZero();
            } finally {
                releaseBarrier.countDown();
                channel.finishAndReleaseAll();
            }
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
