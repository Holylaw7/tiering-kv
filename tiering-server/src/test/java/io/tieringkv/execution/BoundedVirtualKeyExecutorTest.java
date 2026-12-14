package io.tieringkv.execution;

import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RespCommand;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BoundedVirtualKeyExecutor} 证伪测试（ADR-0394 · Wave 10A）：
 * <ul>
 *   <li>同键严格 FIFO 有序；</li>
 *   <li>跨键并发突破 8 线程且严格受 {@code Semaphore(maxInFlight)} 封顶；</li>
 *   <li>排队超过 {@code maxQueued} 立即返回 {@code false} 实施背压，{@link CommandEngine} 返回 server busy；</li>
 *   <li>单任务抛出异常不阻塞同条带后续任务。</li>
 * </ul>
 */
class BoundedVirtualKeyExecutorTest {

    @Test
    void preservesStrictPerKeyFifoOrdering() throws Exception {
        int count = 200;
        List<Integer> order = Collections.synchronizedList(new ArrayList<>(count));
        CountDownLatch done = new CountDownLatch(count);
        byte[] sameKey = "hot-fifo-key".getBytes(StandardCharsets.UTF_8);

        try (BoundedVirtualKeyExecutor executor =
                     new BoundedVirtualKeyExecutor(64, 32, 512, "fifo-test")) {
            for (int i = 0; i < count; i++) {
                final int idx = i;
                boolean accepted = executor.submit(sameKey, () -> {
                    order.add(idx);
                    done.countDown();
                });
                assertThat(accepted).isTrue();
            }
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(order).hasSize(count);
        for (int i = 0; i < count; i++) {
            assertThat(order.get(i)).isEqualTo(i);
        }
    }

    @Test
    void enforcesHighCrossKeyConcurrencyWithinPermitCeiling() throws Exception {
        int maxInFlight = 24;
        int totalTasks = 48;
        CountDownLatch reachedCeiling = new CountDownLatch(maxInFlight);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch allDone = new CountDownLatch(totalTasks);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger peakConcurrent = new AtomicInteger();

        try (BoundedVirtualKeyExecutor executor =
                     new BoundedVirtualKeyExecutor(256, maxInFlight, 256, "cap-test")) {
            for (int i = 0; i < totalTasks; i++) {
                byte[] distinctKey = ("distinct-key-" + i + "-" + (i * 31)).getBytes(StandardCharsets.UTF_8);
                boolean accepted = executor.submit(distinctKey, () -> {
                    int now = concurrent.incrementAndGet();
                    peakConcurrent.accumulateAndGet(now, Math::max);
                    reachedCeiling.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        concurrent.decrementAndGet();
                        allDone.countDown();
                    }
                });
                assertThat(accepted).isTrue();
            }
            // 至少突破 8 线程旧瓶颈，并达到并发上限
            assertThat(reachedCeiling.await(5, TimeUnit.SECONDS)).isTrue();
            // 稍作等待确认绝不会突破 Semaphore 上限
            Thread.sleep(30L);
            assertThat(peakConcurrent.get()).isGreaterThan(8);
            assertThat(peakConcurrent.get()).isLessThanOrEqualTo(maxInFlight);
            assertThat(executor.activeCount()).isLessThanOrEqualTo(maxInFlight);

            release.countDown();
            assertThat(allDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(executor.activeCount()).isZero();
            assertThat(executor.queuedCount()).isZero();
        }
    }

    @Test
    void rejectsOverflowWithBackpressureAndCommandEngineReturnsServerBusy() throws Exception {
        int maxInFlight = 2;
        int maxQueued = 4;
        CountDownLatch started = new CountDownLatch(maxInFlight);
        CountDownLatch release = new CountDownLatch(1);

        try (MemTable mem = MemTable.create();
             BoundedVirtualKeyExecutor executor =
                     new BoundedVirtualKeyExecutor(16, maxInFlight, maxQueued, "bp-test")) {
            // 先填满 maxQueued 个排队槽（其中 maxInFlight 个正在运行）
            for (int i = 0; i < maxQueued; i++) {
                byte[] key = ("block-k-" + i).getBytes(StandardCharsets.UTF_8);
                boolean accepted = executor.submit(key, () -> {
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                });
                assertThat(accepted).isTrue();
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            // 队列已达上限：直接 submit 必须立即返回 false
            assertThat(executor.submit("overflow-k".getBytes(StandardCharsets.UTF_8), () -> { }))
                    .isFalse();

            // 经 CommandEngine 接入时，超限请求应立即回调 ERR server busy
            CommandEngine engine = new CommandEngine(
                    CommandRegistry.createDefault(), mem, executor, null, null, null);
            CompletableFuture<RespValue> overflowReply = new CompletableFuture<>();
            engine.executeAsync(new RespCommand("get",
                    List.of("overflow-k".getBytes(StandardCharsets.UTF_8))), (val, err) -> {
                if (err != null) {
                    overflowReply.completeExceptionally(err);
                } else {
                    overflowReply.complete(val);
                }
            });
            RespValue reply = overflowReply.get(2, TimeUnit.SECONDS);
            assertThat(reply).isInstanceOf(RespError.class);
            assertThat(((RespError) reply).message()).contains("busy");

            release.countDown();
        }
    }

    @Test
    void uncaughtRuntimeExceptionDoesNotStallSameStripe() throws Exception {
        byte[] key = "err-stripe-key".getBytes(StandardCharsets.UTF_8);
        CountDownLatch secondRan = new CountDownLatch(1);
        try (BoundedVirtualKeyExecutor executor =
                     new BoundedVirtualKeyExecutor(16, 8, 64, "err-test")) {
            assertThat(executor.submit(key, () -> {
                throw new IllegalStateException("boom");
            })).isTrue();
            assertThat(executor.submit(key, secondRan::countDown)).isTrue();
            assertThat(secondRan.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }
}
