package io.tieringkv;

import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.TestCommandRunner;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.operations.BlockingListNotifier;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.pubsub.PubSubBroker;
import io.tieringkv.pubsub.Subscriber;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v6.5.1 Fix Wave B 服务端证伪测试：
 * <ul>
 *   <li>P0-12：{@link TieringConfig#load(Path)} 显式路径缺失/损坏/类型错误一律 Fail-Closed 拒绝启动；</li>
 *   <li>P0-13：{@code VECTOR.*} 拦截路径穿越集合名与同集合混维写入并返回 {@link RespError}；</li>
 *   <li>P1-08：{@link BlockingListNotifier} 与 {@link PubSubBroker} 并发竞态零丢唤醒、零吞订阅、零 NPE。</li>
 * </ul>
 */
class WaveBServerConcurrencyAndSecurityFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void p0_12_tieringConfigLoadFailsClosedOnMissingMalformedAndWrongTypeYaml() throws Exception {
        // 1. 显式指定不存在的文件必须 Fail-Closed，绝不静默退回无口令 defaults()
        Path missing = tempDir.resolve("does-not-exist.yaml");
        assertThatThrownBy(() -> TieringConfig.load(missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does-not-exist.yaml");

        // 2. 语法损坏的 YAML 必须 Fail-Closed
        Path brokenSyntax = tempDir.resolve("broken-syntax.yaml");
        Files.writeString(brokenSyntax, "server:\n  port: [unclosed\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> TieringConfig.load(brokenSyntax))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("parse YAML");

        // 3. 布尔/数值字段拼写或类型错误必须 Fail-Closed（绝不把 tls.enabled: "yes_typo" 静默变成 false）
        Path wrongType = tempDir.resolve("wrong-type.yaml");
        Files.writeString(wrongType, """
                server:
                  tls:
                    enabled: "yes_typo"
                """, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> TieringConfig.load(wrongType))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("server.tls.enabled");

        Path wrongPort = tempDir.resolve("wrong-port.yaml");
        Files.writeString(wrongPort, """
                server:
                  port: "not-a-number"
                """, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> TieringConfig.load(wrongPort))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("server.port");

        // 4. 顶层非 Map 结构必须 Fail-Closed
        Path scalarRoot = tempDir.resolve("scalar.yaml");
        Files.writeString(scalarRoot, "just-a-string\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> TieringConfig.load(scalarRoot))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mapping");

        // 5. loadOptional 仅在默认文件不存在时回退 defaults()；若默认文件存在但损坏仍须 Fail-Closed
        TieringConfig fallback = TieringConfig.loadOptional(missing);
        assertThat(fallback.server().port()).isEqualTo(6379);
        assertThatThrownBy(() -> TieringConfig.loadOptional(brokenSyntax))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void p0_13_vectorCommandsRejectPathTraversalAndMixedDimensionsWithRespError() throws Exception {
        VectorCollectionRegistry registry = new VectorCollectionRegistry(4);
        Path vecDir = tempDir.resolve("vec");
        registry.configureCheckpoint(vecDir);
        TestCommandRunner runner = new TestCommandRunner(
                MemTable.create(),
                CommandRegistry.createDefaultWithVector(() -> "# Server\r\n", Map.of(), registry));

        // 1. 路径穿越集合名在入口返回 RespError，不写入 registry、不落盘
        RespValue traversalAdd = runner.exec("VECTOR.ADD", "COLLECTION", "../../evil", "id1", "2", "1", "0");
        assertThat(traversalAdd).isInstanceOf(RespError.class);
        assertThat(registry.names()).isEmpty();
        assertThat(Files.exists(tempDir.resolve("evil.tvif"))).isFalse();

        assertThat(runner.exec("VECTOR.LEN", "COLLECTION", "../evil")).isInstanceOf(RespError.class);
        assertThat(runner.exec("VECTOR.DROP", "../../evil")).isInstanceOf(RespError.class);
        assertThat(runner.exec("VECTOR.SEARCH", "COLLECTION", "a/b", "2", "1", "0")).isInstanceOf(RespError.class);

        // 2. 同集合混维写入返回 RespError 且保持原有 2 维向量完好
        assertThat(runner.exec("VECTOR.ADD", "COLLECTION", "products", "p1", "2", "1.0", "0.0"))
                .isEqualTo(new RespSimpleString("OK"));
        RespValue mixedDim = runner.exec("VECTOR.ADD", "COLLECTION", "products", "p2", "3", "1.0", "0.0", "0.0");
        assertThat(mixedDim).isInstanceOf(RespError.class);
        assertThat(((RespError) mixedDim).message()).contains("dimension mismatch");
        assertThat(runner.exec("VECTOR.LEN", "COLLECTION", "products")).isEqualTo(new RespInteger(1));
        assertThat(runner.exec("VECTOR.CHECKPOINT", "COLLECTION", "products"))
                .isEqualTo(new RespSimpleString("OK"));
        assertThat(Files.exists(vecDir.resolve("products.tvif"))).isTrue();
    }

    @Test
    void p1_08_blockingListNotifierAndPubSubBrokerHandleHighConcurrencyWithoutLostSignalsOrNpe() throws Exception {
        // 1. BlockingListNotifier 并发等待与唤醒无丢信号/无异常
        byte[] key = "waveb-list-key".getBytes(StandardCharsets.UTF_8);
        ExecutorService exec = Executors.newFixedThreadPool(8);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            CountDownLatch started = new CountDownLatch(4);
            AtomicInteger woke = new AtomicInteger();
            List<Future<?>> waiters = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                waiters.add(exec.submit(() -> {
                    started.countDown();
                    try {
                        for (int round = 0; round < 50; round++) {
                            boolean ok = BlockingListNotifier.awaitPush(key, 200L);
                            assertThat(ok).isTrue();
                            woke.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                }));
            }
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            AtomicBoolean waitersDone = new AtomicBoolean(false);
            Future<?> notifier = exec.submit(() -> {
                while (!waitersDone.get() && failure.get() == null) {
                    BlockingListNotifier.notifyPush(key);
                    java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
                }
            });
            try {
                for (Future<?> f : waiters) {
                    f.get(5, TimeUnit.SECONDS);
                }
            } finally {
                waitersDone.set(true);
            }
            notifier.get(5, TimeUnit.SECONDS);
            assertThat(failure.get()).isNull();
            assertThat(woke.get()).isEqualTo(200);

            // 2. PubSubBroker 并发订阅/退订/unsubscribeAll 绝不吞掉常驻订阅者，也不抛 NPE
            PubSubBroker broker = new PubSubBroker();
            AtomicInteger pinnedReceived = new AtomicInteger();
            Subscriber pinned = (ch, msg) -> pinnedReceived.incrementAndGet();
            broker.subscribe("hot-ch", pinned);
            broker.psubscribe("hot-*", pinned);

            AtomicBoolean stop = new AtomicBoolean(false);
            List<Future<?>> churners = new java.util.ArrayList<>();
            for (int t = 0; t < 4; t++) {
                final int workerId = t;
                churners.add(exec.submit(() -> {
                    Subscriber transientSub = new Subscriber() {
                        @Override
                        public void onMessage(String ch, byte[] msg) {
                            // distinct identity per worker
                            if (workerId < 0) {
                                throw new AssertionError();
                            }
                        }
                    };
                    try {
                        for (int i = 0; i < 2000 && failure.get() == null; i++) {
                            int count = broker.subscribe("hot-ch", transientSub);
                            assertThat(count).isGreaterThanOrEqualTo(1);
                            int pcount = broker.psubscribe("hot-*", transientSub);
                            assertThat(pcount).isGreaterThanOrEqualTo(1);
                            if (i % 3 == 0) {
                                broker.unsubscribeAll(transientSub);
                            } else {
                                broker.unsubscribe("hot-ch", transientSub);
                                broker.punsubscribe("hot-*", transientSub);
                            }
                        }
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    }
                }));
            }
            // 同键另一条高频空/非空翻转通道，专打老代码 subscribe() -> channels.get(ch).size() 的 NPE 窗口
            for (int t = 0; t < 2; t++) {
                final int flipId = t;
                churners.add(exec.submit(() -> {
                    Subscriber s = new Subscriber() {
                        @Override
                        public void onMessage(String ch, byte[] msg) {
                            if (flipId < 0) {
                                throw new AssertionError();
                            }
                        }
                    };
                    try {
                        for (int i = 0; i < 2000 && failure.get() == null; i++) {
                            assertThat(broker.subscribe("flip-ch", s)).isGreaterThanOrEqualTo(1);
                            broker.unsubscribe("flip-ch", s);
                        }
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    }
                }));
            }
            for (Future<?> f : churners) {
                f.get(10, TimeUnit.SECONDS);
            }
            stop.set(true);
            assertThat(failure.get()).isNull();
            assertThat(broker.subscriberCount("hot-ch")).isEqualTo(1);
            assertThat(broker.patternCount("hot-*")).isEqualTo(1);
            assertThat(broker.publish("hot-ch", "ping".getBytes(StandardCharsets.UTF_8))).isEqualTo(2);
            assertThat(pinnedReceived.get()).isEqualTo(2);
        } finally {
            exec.shutdownNow();
        }
    }
}
