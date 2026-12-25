package io.tieringkv.storage.io;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 3 M1-P2-04 falsification test:
 * ColdFadviseExecutor enforces MAX_PENDING_FILES atomically under high concurrency without TOCTOU overflow,
 * and merges range tasks cleanly.
 */
class Wave3ColdFadviseP2FalsificationTest {

    @Test
    void m1_p2_04_concurrentEnqueueNeverExceedsMaxPendingFilesAndMergesRanges() throws Exception {
        // Drain any leftover entries first
        ColdFadviseExecutor.drainPendingOnce();
        assertThat(ColdFadviseExecutor.pendingCount()).isZero();

        int threads = 16;
        int perThread = 200; // 3200 distinct paths > MAX_PENDING_FILES (1024)
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger maxObserved = new AtomicInteger();
        AtomicInteger acceptedCount = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < perThread; i++) {
                        Path p = Path.of("m1-p2-04-t" + tid + "-f" + i + ".sst");
                        if (ColdFadviseExecutor.enqueueInternal(p, 4096L, false)) {
                            acceptedCount.incrementAndGet();
                        }
                        int cur = ColdFadviseExecutor.pendingCount();
                        maxObserved.accumulateAndGet(cur, Math::max);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }

            assertThat(acceptedCount.get()).isEqualTo(ColdFadviseExecutor.MAX_PENDING_FILES);
            assertThat(ColdFadviseExecutor.pendingCount()).isEqualTo(ColdFadviseExecutor.MAX_PENDING_FILES);
            assertThat(maxObserved.get()).isLessThanOrEqualTo(ColdFadviseExecutor.MAX_PENDING_FILES);

            // Existing path merge still succeeds even at full capacity
            Path existing = Path.of("m1-p2-04-t0-f0.sst");
            // Ensure we test range merge after draining
            ColdFadviseExecutor.drainPendingOnce();
            assertThat(ColdFadviseExecutor.pendingCount()).isZero();

            assertThat(ColdFadviseExecutor.enqueueRangeInternal(existing, 0L, 65536L, false)).isTrue();
            assertThat(ColdFadviseExecutor.enqueueRangeInternal(existing, 65536L, 65536L, false)).isTrue();
            ColdFadviseExecutor.RangeTask merged = ColdFadviseExecutor.peekPendingForTest(existing);
            assertThat(merged).isNotNull();
            assertThat(merged.wholeFile()).isFalse();
            assertThat(merged.offset()).isZero();
            assertThat(merged.length()).isEqualTo(131072L);

            // Whole-file upgrade supersedes range
            assertThat(ColdFadviseExecutor.enqueueInternal(existing, 524288L, false)).isTrue();
            ColdFadviseExecutor.RangeTask upgraded = ColdFadviseExecutor.peekPendingForTest(existing);
            assertThat(upgraded.wholeFile()).isTrue();
            assertThat(upgraded.length()).isEqualTo(524288L);
        } finally {
            ColdFadviseExecutor.drainPendingOnce();
            pool.shutdownNow();
        }
    }
}
