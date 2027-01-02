package io.tieringkv.execution;

import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RespCommand;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
            awaitIdle(executor, 2_000L);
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

    @Test
    void rwFifoAllowsConcurrentReadsHoldsWritesAndPreventsWriteStarvation() throws Exception {
        byte[] hotKey = "rw-fifo-hot-key".getBytes(StandardCharsets.UTF_8);
        CountDownLatch writeRan = new CountDownLatch(1);
        CountDownLatch trailingReadRan = new CountDownLatch(1);
        List<String> events = Collections.synchronizedList(new ArrayList<>());

        try (BoundedVirtualKeyExecutor executor =
                     new BoundedVirtualKeyExecutor(64, 32, 256, "rw-fifo")) {
            // 1. 同键双异步读并发直通（均非 -1）
            int s1 = executor.tryAcquireAsyncRead(hotKey);
            int s2 = executor.tryAcquireAsyncRead(hotKey);
            assertThat(s1).isGreaterThanOrEqualTo(0);
            assertThat(s2).isEqualTo(s1);
            assertThat(executor.activeCount()).isEqualTo(2);

            // 2. 写任务在异步读在途时入队，绝不提前执行
            assertThat(executor.submit(hotKey, () -> {
                events.add("WRITE");
                writeRan.countDown();
            })).isTrue();
            assertThat(writeRan.await(40, TimeUnit.MILLISECONDS)).isFalse();

            // 3. 写已排队后新异步读不得插队（防写饥饿），必须返回 -1 回落队列尾部
            assertThat(executor.tryAcquireAsyncRead(hotKey)).isEqualTo(-1);
            assertThat(executor.submit(hotKey, () -> {
                events.add("READ_AFTER_WRITE");
                trailingReadRan.countDown();
            })).isTrue();

            // 4. 释放第一个异步读后仍有第二个在途，写任务仍需等待
            executor.releaseAsyncRead(s1);
            assertThat(writeRan.await(40, TimeUnit.MILLISECONDS)).isFalse();

            // 5. 释放最后一个异步读，立即唤醒写任务并严格按 WRITE -> READ_AFTER_WRITE 执行
            executor.releaseAsyncRead(s2);
            assertThat(writeRan.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(trailingReadRan.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(events).containsExactly("WRITE", "READ_AFTER_WRITE");
            awaitIdle(executor, 2_000L);
            assertThat(executor.activeCount()).isZero();
            assertThat(executor.queuedCount()).isZero();
        }
    }

    @Test
    void asyncGetSyncThrowAndFailedFutureNeverLeakPermitsOrStallStripeWrites() throws Exception {
        byte[] key = "fault-async-key".getBytes(StandardCharsets.UTF_8);
        AtomicInteger callSeq = new AtomicInteger();
        AtomicBoolean writeAllowed = new AtomicBoolean();
        CompletableFuture<byte[]> heldRead = new CompletableFuture<>();

        StorageEngine faultyAsyncStorage = new StorageEngine() {
            @Override
            public void put(byte[] k, byte[] v) {
                writeAllowed.set(true);
            }

            @Override
            public void put(byte[] k, byte[] v, long ttlMillis) {
                writeAllowed.set(true);
            }

            @Override
            public byte[] get(byte[] k) {
                return null;
            }

            @Override
            public boolean delete(byte[] k) {
                return false;
            }

            @Override
            public boolean exists(byte[] k) {
                return false;
            }

            @Override
            public StorageIterator iterator() {
                throw new UnsupportedOperationException();
            }

            @Override
            public long size() {
                return 0;
            }

            @Override
            public boolean supportsAsyncGet() {
                return true;
            }

            @Override
            public CompletableFuture<byte[]> getAsync(byte[] k) {
                int n = callSeq.incrementAndGet();
                if (n <= 100) {
                    throw new IllegalStateException("sync-get-boom-" + n);
                }
                if (n <= 200) {
                    return CompletableFuture.failedFuture(new IllegalStateException("async-get-boom-" + n));
                }
                if (n == 201) {
                    return null;
                }
                if (n == 202) {
                    return heldRead;
                }
                return CompletableFuture.completedFuture("ok".getBytes(StandardCharsets.UTF_8));
            }
        };

        try (BoundedVirtualKeyExecutor executor =
                     new BoundedVirtualKeyExecutor(16, 4, 32, "fault-async")) {
            CommandEngine engine = new CommandEngine(
                    CommandRegistry.createDefault(), faultyAsyncStorage, executor, null, null, null);
            RespCommand getCmd = new RespCommand("get", List.of(key));

            // 100 次同步抛异常 + 100 次异步失败 Future：严格恰好释放一次，绝不耗尽 4 个许可
            for (int i = 0; i < 200; i++) {
                CompletableFuture<Throwable> errFuture = new CompletableFuture<>();
                engine.executeAsync(getCmd, (val, err) -> errFuture.complete(err));
                assertThat(errFuture.get(2, TimeUnit.SECONDS)).isNotNull();
            }
            assertThat(executor.activeCount()).isZero();
            assertThat(executor.queuedCount()).isZero();

            // 第 201 次返回 null Future 同样安全释放并回调 RespNull
            CompletableFuture<RespValue> nullFuture = new CompletableFuture<>();
            engine.executeAsync(getCmd, (val, err) -> nullFuture.complete(val));
            assertThat(nullFuture.get(2, TimeUnit.SECONDS)).isSameAs(RespNull.BULK_STRING);

            // 第 202 次受控失败 Future 在阻塞后续 SET 后异常完成，必须立即唤醒 SET
            CompletableFuture<Throwable> heldErr = new CompletableFuture<>();
            engine.executeAsync(getCmd, (val, err) -> heldErr.complete(err));
            CompletableFuture<RespValue> setReply = new CompletableFuture<>();
            engine.executeAsync(new RespCommand("set",
                    List.of(key, "v".getBytes(StandardCharsets.UTF_8))), (val, err) -> setReply.complete(val));
            assertThat(setReply.isDone()).isFalse();

            heldRead.completeExceptionally(new RuntimeException("peer-killed"));
            assertThat(heldErr.get(2, TimeUnit.SECONDS)).hasMessage("peer-killed");
            assertThat(setReply.get(2, TimeUnit.SECONDS)).isNotNull();
            assertThat(writeAllowed.get()).isTrue();

            // 第 203 次正常返回
            CompletableFuture<RespValue> okReply = new CompletableFuture<>();
            engine.executeAsync(getCmd, (val, err) -> okReply.complete(val));
            assertThat(((RespBulkString) okReply.get(2, TimeUnit.SECONDS)).bytes())
                    .isEqualTo("ok".getBytes(StandardCharsets.UTF_8));
            assertThat(executor.activeCount()).isZero();
            assertThat(executor.queuedCount()).isZero();
        }
    }

    /**
     * 任务回调内部的 {@code latch.countDown()} 发生在 {@code executeWithPermit} 的
     * {@code finally}（递减 {@code activeTasks} / {@code queuedTasks}）之前；
     * 在 2-vCPU CI 环境需短等最后虚拟线程退出 {@code finally} 再做零计数强断言。
     */
    private static void awaitIdle(BoundedVirtualKeyExecutor executor, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while ((executor.activeCount() > 0 || executor.queuedCount() > 0)
                && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
    }
}
