package io.tieringkv.concurrency.hotkey;

import java.util.concurrent.atomic.AtomicLong;

/** 单键访问计数（ADR-0025 / v7.0.1）：同窗无锁原位递增，跨窗同步重置，消除热路径对象分配。 */
final class HotKeyEntry {

    private volatile long window;
    private final AtomicLong count;

    HotKeyEntry(long window, long count) {
        this.window = window;
        this.count = new AtomicLong(count);
    }

    long window() {
        return window;
    }

    long count() {
        return count.get();
    }

    long record(long currentWindow) {
        if (this.window == currentWindow) {
            return count.incrementAndGet();
        }
        return rolloverAndRecord(currentWindow);
    }

    private synchronized long rolloverAndRecord(long currentWindow) {
        if (this.window != currentWindow) {
            this.window = currentWindow;
            count.set(1L);
            return 1L;
        }
        return count.incrementAndGet();
    }
}
