package io.tieringkv.storage.io;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * 异步去重 Linux {@code posix_fadvise(POSIX_FADV_DONTNEED)} 执行器（Stage 3.5 / ADR-0406）：
 * <ul>
 *   <li>将随机点读热路径（{@code coldFadviseMode == ALWAYS}）中的 {@code open → posix_fadvise → close}
 *       系统调用移出请求线程，前台仅执行 {@code O(1)} 合并投递，避免点读尾延迟抖动；</li>
 *   <li>按文件 {@link Path} 合并去重并原子有界封顶（{@value #MAX_PENDING_FILES}，M1-P2-04 消除 TOCTOU），
 *       防 64 线程高并发风暴；</li>
 *   <li>非 Linux / FFM 未激活环境零线程启动、直接安全降级为 no-op；单守护线程严守 {@code ENOENT} 静默红线。</li>
 * </ul>
 */
public final class ColdFadviseExecutor {

    static final int MAX_PENDING_FILES = 1024;

    record RangeTask(boolean wholeFile, long offset, long length) {
        static RangeTask wholeFile(long estimatedBytes) {
            return new RangeTask(true, 0L, Math.max(0L, estimatedBytes));
        }

        static RangeTask range(long offset, long length) {
            return new RangeTask(false, Math.max(0L, offset), Math.max(0L, length));
        }

        static RangeTask merge(RangeTask prev, RangeTask next) {
            if (next.wholeFile) {
                return next; // 整表清理覆盖任何既有区间或旧整表
            }
            if (prev.wholeFile) {
                return prev; // 已有整表清理任务时不降级为区间清理
            }
            long start = Math.min(prev.offset, next.offset);
            long end = Math.max(safeAdd(prev.offset, prev.length), safeAdd(next.offset, next.length));
            return new RangeTask(false, start, Math.max(0L, end - start));
        }

        private static long safeAdd(long a, long b) {
            long sum = a + b;
            return sum < 0L ? Long.MAX_VALUE : sum;
        }
    }

    private static final ConcurrentHashMap<Path, RangeTask> PENDING = new ConcurrentHashMap<>();
    private static final AtomicInteger PENDING_COUNT = new AtomicInteger();
    private static final AtomicBoolean WORKER_STARTED = new AtomicBoolean();
    private static final AtomicBoolean PARKED = new AtomicBoolean();
    private static final LongAdder ENQUEUED_COUNT = new LongAdder();
    private static final LongAdder EXECUTED_COUNT = new LongAdder();
    private static final AtomicLong LAST_ERROR_COUNT = new AtomicLong();
    private static volatile Thread workerThread;

    private ColdFadviseExecutor() {
    }

    /**
     * 非阻塞投递整表页缓存清理任务；同文件并发投递自动合并去重（保留最新文件大小，且整表优先于区间）。
     *
     * @return 成功接收任务返回 {@code true}；FFM 未激活、参数无效或队列已达有界上限返回 {@code false}
     */
    public static boolean enqueueDontNeedFile(Path path, long estimatedBytes) {
        if (!PosixFadviseNative.isActive() || path == null) {
            return false;
        }
        return enqueueTaskInternal(path, RangeTask.wholeFile(estimatedBytes), true);
    }

    /**
     * 非阻塞投递文件前缀区间 {@code [0, prefixBytes)} 页缓存清理任务。
     * 用于 Autopilot 纯页缓存触顶时的精准卸压，避免误清大表全部热页缓存。
     */
    public static boolean enqueueDontNeedPrefix(Path path, long prefixBytes) {
        return enqueueDontNeedRange(path, 0L, prefixBytes);
    }

    /**
     * 非阻塞投递文件任意区间 {@code [offset, offset + length)} 页缓存清理任务（v7.3.3 M1-P2-04）。
     * 用于 Autopilot 多轮增量卸压时沿最老表平滑推进偏移，避免每次从 0 重复 fadvise 同一前缀。
     */
    public static boolean enqueueDontNeedRange(Path path, long offset, long length) {
        if (!PosixFadviseNative.isActive() || path == null || offset < 0L || length <= 0L) {
            return false;
        }
        return enqueueTaskInternal(path, RangeTask.range(offset, length), true);
    }

    /** 包内可见入口：允许在非 Linux 单测环境验证合并去重、严格容量上限与异步唤醒状态机。 */
    static boolean enqueueInternal(Path path, long encodedBytes, boolean startWorker) {
        if (path == null) {
            return false;
        }
        RangeTask task = encodedBytes < 0L
                ? RangeTask.range(0L, encodedBytes == Long.MIN_VALUE ? Long.MAX_VALUE : -encodedBytes)
                : RangeTask.wholeFile(encodedBytes);
        return enqueueTaskInternal(path, task, startWorker);
    }

    static boolean enqueueRangeInternal(Path path, long offset, long length, boolean startWorker) {
        if (path == null || offset < 0L || length <= 0L) {
            return false;
        }
        return enqueueTaskInternal(path, RangeTask.range(offset, length), startWorker);
    }

    private static boolean enqueueTaskInternal(Path path, RangeTask nextTask, boolean startWorker) {
        if (path == null || nextTask == null) {
            return false;
        }
        // v7.3.3 M1-P2-04：在 ConcurrentHashMap.compute 桶锁内用 CAS 原子申请容量配额，
        // 彻底消除 size() >= MAX_PENDING_FILES 与 merge() 之间的 check-then-act TOCTOU 超限窗口。
        boolean[] accepted = new boolean[1];
        PENDING.compute(path, (k, prev) -> {
            if (prev != null) {
                accepted[0] = true;
                return RangeTask.merge(prev, nextTask);
            }
            while (true) {
                int cur = PENDING_COUNT.get();
                if (cur >= MAX_PENDING_FILES) {
                    return null;
                }
                if (PENDING_COUNT.compareAndSet(cur, cur + 1)) {
                    accepted[0] = true;
                    return nextTask;
                }
            }
        });
        if (!accepted[0]) {
            return false;
        }
        ENQUEUED_COUNT.increment();
        if (startWorker) {
            ensureWorkerStarted();
            if (PARKED.compareAndSet(true, false)) {
                Thread t = workerThread;
                if (t != null) {
                    LockSupport.unpark(t);
                }
            }
        }
        return true;
    }

    public static long enqueuedCount() {
        return ENQUEUED_COUNT.sum();
    }

    public static long executedCount() {
        return EXECUTED_COUNT.sum();
    }

    public static int pendingCount() {
        return PENDING.size();
    }

    static RangeTask peekPendingForTest(Path path) {
        return PENDING.get(path);
    }

    static long lastErrorCount() {
        return LAST_ERROR_COUNT.get();
    }

    private static void ensureWorkerStarted() {
        if (WORKER_STARTED.get()) {
            return;
        }
        if (WORKER_STARTED.compareAndSet(false, true)) {
            Thread t = new Thread(ColdFadviseExecutor::runLoop, "tiering-cold-fadvise");
            t.setDaemon(true);
            workerThread = t;
            t.start();
        }
    }

    private static void runLoop() {
        while (true) {
            if (drainPendingOnce() > 0) {
                continue;
            }
            PARKED.set(true);
            // 全内存屏障双检：杜绝检查空与 park 之间的 lost wakeup
            if (!PENDING.isEmpty()) {
                PARKED.set(false);
                continue;
            }
            LockSupport.park();
            PARKED.set(false);
            if (Thread.interrupted()) {
                // 守护线程不因偶发中断永久退出，继续服务剩余任务
            }
        }
    }

    static int drainPendingOnce() {
        int processed = 0;
        Iterator<Map.Entry<Path, RangeTask>> it = PENDING.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Path, RangeTask> entry = it.next();
            Path path = entry.getKey();
            RangeTask task = PENDING.remove(path);
            if (task != null) {
                PENDING_COUNT.decrementAndGet();
                processed++;
                try {
                    if (task.wholeFile()) {
                        PosixFadviseNative.adviseDontNeedFile(path, task.length());
                    } else {
                        PosixFadviseNative.adviseDontNeedRange(path, task.offset(), task.length());
                    }
                } catch (Throwable ignored) {
                    LAST_ERROR_COUNT.incrementAndGet();
                } finally {
                    EXECUTED_COUNT.increment();
                }
            }
        }
        return processed;
    }
}
