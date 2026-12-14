package io.tieringkv.transaction.router;

import io.tieringkv.transaction.metadata.TxnMetaCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * 跨 Region 2PC 有界批量异步 Finalize 执行器（Wave 10E / ADR-0398）：
 * <ul>
 *   <li>将参与者均已落盘提交后的 {@code (txnId, commitTS)} 以 O(1) 非阻塞方式入队，脱离客户端 ACK 关键路径；</li>
 *   <li>单后台线程按时间窗（默认 {@code 10 ms}）或满批（默认 {@code 128} 条）聚合成单次
 *       {@code TXN_METADATA_COMMIT_BATCH} RPC，大幅降低 Metadata RPC 与 {@code txn-meta.log} 竞争；</li>
 *   <li>有界队列（默认 {@code 16,384}）超限时退化为调用方同步 Finalize 实施背压，失败按指数退避重试，
 *       优雅停机时有界排空；全程仅使用 {@link ReentrantLock} + {@link Condition}，严守 {@code VirtualThreadPinned = 0}。</li>
 * </ul>
 */
public final class AsyncTxnFinalizer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AsyncTxnFinalizer.class);

    public static final int DEFAULT_MAX_PENDING = 16_384;
    public static final int DEFAULT_MAX_BATCH_SIZE = 128;
    public static final long DEFAULT_FLUSH_INTERVAL_MILLIS = 10L;
    public static final long DEFAULT_INITIAL_RETRY_BACKOFF_MILLIS = 50L;
    public static final long DEFAULT_MAX_RETRY_BACKOFF_MILLIS = 2_000L;
    private static final long BATCH_RPC_TIMEOUT_MILLIS = 5_000L;
    private static final long CLOSE_DRAIN_TIMEOUT_MILLIS = 2_000L;

    public record Stats(
            long enqueued,
            long flushedBatches,
            long flushedEntries,
            long retryCount,
            long syncFallbackCount,
            int pending) {
    }

    private final Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> batchFlusher;
    private final int maxPending;
    private final int maxBatchSize;
    private final long flushIntervalNanos;
    private final long initialRetryBackoffMillis;
    private final long maxRetryBackoffMillis;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition workAvailable = lock.newCondition();
    private final Condition drainedCondition = lock.newCondition();
    private final ArrayDeque<TxnMetaCodec.CommitBatchEntry> queue;
    private boolean inFlight;
    private boolean drainRequested;
    private volatile boolean closed;

    private final AtomicLong enqueuedCount = new AtomicLong();
    private final AtomicLong flushedBatches = new AtomicLong();
    private final AtomicLong flushedEntries = new AtomicLong();
    private final AtomicLong retryCount = new AtomicLong();
    private final AtomicLong syncFallbackCount = new AtomicLong();

    private final Thread worker;

    public AsyncTxnFinalizer(
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> batchFlusher) {
        this(batchFlusher, DEFAULT_MAX_PENDING, DEFAULT_MAX_BATCH_SIZE,
                DEFAULT_FLUSH_INTERVAL_MILLIS, DEFAULT_INITIAL_RETRY_BACKOFF_MILLIS,
                DEFAULT_MAX_RETRY_BACKOFF_MILLIS);
    }

    public AsyncTxnFinalizer(
            Function<List<TxnMetaCodec.CommitBatchEntry>, CompletableFuture<Void>> batchFlusher,
            int maxPending,
            int maxBatchSize,
            long flushIntervalMillis,
            long initialRetryBackoffMillis,
            long maxRetryBackoffMillis) {
        this.batchFlusher = Objects.requireNonNull(batchFlusher, "batchFlusher");
        this.maxPending = Math.max(1, maxPending);
        this.maxBatchSize = Math.max(1, Math.min(TxnMetaCodec.MAX_COMMIT_BATCH_SIZE, maxBatchSize));
        this.flushIntervalNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, flushIntervalMillis));
        this.initialRetryBackoffMillis = Math.max(1L, initialRetryBackoffMillis);
        this.maxRetryBackoffMillis = Math.max(this.initialRetryBackoffMillis, maxRetryBackoffMillis);
        this.queue = new ArrayDeque<>(Math.min(256, this.maxPending));
        this.worker = new Thread(this::runLoop, "txn-async-finalizer");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /**
     * 非阻塞入队待 Finalize 的已提交事务；若队列达到 {@code maxPending} 上限或已关闭，
     * 立即退化为调用线程同步 Finalize，保证内存严格有界。
     */
    public void enqueue(String txnId, long commitTS) {
        TxnMetaCodec.CommitBatchEntry entry = new TxnMetaCodec.CommitBatchEntry(txnId, commitTS);
        boolean fallbackSync = false;
        lock.lock();
        try {
            if (closed || queue.size() >= maxPending) {
                fallbackSync = true;
            } else {
                queue.addLast(entry);
                enqueuedCount.incrementAndGet();
                if (queue.size() == 1 || queue.size() >= maxBatchSize) {
                    workAvailable.signal();
                }
            }
        } finally {
            lock.unlock();
        }
        if (fallbackSync) {
            syncFallbackCount.incrementAndGet();
            try {
                batchFlusher.apply(List.of(entry))
                        .orTimeout(BATCH_RPC_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                        .join();
                flushedBatches.incrementAndGet();
                flushedEntries.incrementAndGet();
            } catch (RuntimeException ex) {
                // 同步兜底失败不影响已提交事务正确性：Metadata 保留 PREPARED 供崩溃恢复幂等补完
                log.debug("Sync fallback finalize failed for txn={}: {}", txnId, ex.getMessage());
            }
        }
    }

    /** 主动触发并有界等待当前队列中所有已入队条目落盘完成（停机排空与单测验证用）。 */
    public boolean flushNow(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        lock.lock();
        try {
            drainRequested = true;
            workAvailable.signalAll();
            while (!queue.isEmpty() || inFlight) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    return false;
                }
                try {
                    drainedCondition.awaitNanos(remaining);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    public Stats stats() {
        int pending;
        lock.lock();
        try {
            pending = queue.size();
        } finally {
            lock.unlock();
        }
        return new Stats(
                enqueuedCount.get(),
                flushedBatches.get(),
                flushedEntries.get(),
                retryCount.get(),
                syncFallbackCount.get(),
                pending);
    }

    private void runLoop() {
        long backoffMs = initialRetryBackoffMillis;
        while (true) {
            List<TxnMetaCodec.CommitBatchEntry> batch = takeBatch();
            if (batch == null) {
                return;
            }
            boolean succeeded = false;
            try {
                batchFlusher.apply(batch)
                        .orTimeout(BATCH_RPC_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                        .join();
                succeeded = true;
                backoffMs = initialRetryBackoffMillis;
                flushedBatches.incrementAndGet();
                flushedEntries.addAndGet(batch.size());
            } catch (RuntimeException ex) {
                retryCount.incrementAndGet();
                log.debug("Async finalize batch (size={}) failed, will retry in {}ms: {}",
                        batch.size(), backoffMs, ex.getMessage());
            }
            lock.lock();
            try {
                inFlight = false;
                if (!succeeded) {
                    // 仅在未关闭时放回队头重试；若已关闭且排空超时则退出由 Metadata PREPARED 兜底
                    if (!closed) {
                        for (int i = batch.size() - 1; i >= 0; i--) {
                            if (queue.size() < maxPending) {
                                queue.addFirst(batch.get(i));
                            }
                        }
                    }
                }
                if (queue.isEmpty()) {
                    drainRequested = false;
                    drainedCondition.signalAll();
                }
                if (!succeeded && !closed) {
                    try {
                        workAvailable.awaitNanos(TimeUnit.MILLISECONDS.toNanos(backoffMs));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    backoffMs = Math.min(maxRetryBackoffMillis, backoffMs * 2L);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private List<TxnMetaCodec.CommitBatchEntry> takeBatch() {
        lock.lock();
        try {
            while (queue.isEmpty()) {
                if (closed) {
                    drainedCondition.signalAll();
                    return null;
                }
                try {
                    workAvailable.await();
                } catch (InterruptedException ie) {
                    if (closed) {
                        drainedCondition.signalAll();
                        return null;
                    }
                }
            }
            if (closed) {
                drainedCondition.signalAll();
                return null;
            }
            // 未满批且未请求立即排空/关闭时，等待短合批时间窗（默认 10ms）吸收并发提交
            if (queue.size() < maxBatchSize && !drainRequested && !closed) {
                long remaining = flushIntervalNanos;
                while (remaining > 0L && queue.size() < maxBatchSize && !drainRequested && !closed) {
                    try {
                        remaining = workAvailable.awaitNanos(remaining);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
            if (closed) {
                drainedCondition.signalAll();
                return null;
            }
            int take = Math.min(maxBatchSize, queue.size());
            List<TxnMetaCodec.CommitBatchEntry> batch = new ArrayList<>(take);
            for (int i = 0; i < take; i++) {
                batch.add(queue.pollFirst());
            }
            inFlight = true;
            return batch;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        flushNow(CLOSE_DRAIN_TIMEOUT_MILLIS);
        lock.lock();
        try {
            closed = true;
            workAvailable.signalAll();
            drainedCondition.signalAll();
        } finally {
            lock.unlock();
        }
        worker.interrupt();
        try {
            worker.join(1_000L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
