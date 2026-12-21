package io.tieringkv.storage.io;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * 异步去重 Linux {@code posix_fadvise(POSIX_FADV_DONTNEED)} 执行器（Stage 3.5 / ADR-0406）：
 * <ul>
 *   <li>将随机点读热路径（{@code coldFadviseMode == ALWAYS}）中的 {@code open → posix_fadvise → close}
 *       系统调用移出请求线程，前台仅执行 {@code O(1)} 合并投递，避免点读尾延迟抖动；</li>
 *   <li>按文件 {@link Path} 合并去重并有界封顶（{@value #MAX_PENDING_FILES}），防 64 线程高并发风暴；</li>
 *   <li>非 Linux / FFM 未激活环境零线程启动、直接安全降级为 no-op；单守护线程严守 {@code ENOENT} 静默红线。</li>
 * </ul>
 */
public final class ColdFadviseExecutor {

    static final int MAX_PENDING_FILES = 1024;

    private static final ConcurrentHashMap<Path, Long> PENDING = new ConcurrentHashMap<>();
    private static final AtomicBoolean WORKER_STARTED = new AtomicBoolean();
    private static final AtomicBoolean PARKED = new AtomicBoolean();
    private static final LongAdder ENQUEUED_COUNT = new LongAdder();
    private static final LongAdder EXECUTED_COUNT = new LongAdder();
    private static final AtomicLong LAST_ERROR_COUNT = new AtomicLong();
    private static volatile Thread workerThread;

    private ColdFadviseExecutor() {
    }

    /**
     * 非阻塞投递整表页缓存清理任务；同文件并发投递自动合并去重（保留最新文件大小）。
     *
     * @return 成功接收任务返回 {@code true}；FFM 未激活、参数无效或队列已达有界上限返回 {@code false}
     */
    public static boolean enqueueDontNeedFile(Path path, long estimatedBytes) {
        if (!PosixFadviseNative.isActive() || path == null) {
            return false;
        }
        return enqueueInternal(path, Math.max(0L, estimatedBytes), true);
    }

    /** 包内可见入口：允许在非 Linux 单测环境验证合并去重与异步唤醒状态机。 */
    static boolean enqueueInternal(Path path, long estimatedBytes, boolean startWorker) {
        if (path == null) {
            return false;
        }
        if (PENDING.size() >= MAX_PENDING_FILES && !PENDING.containsKey(path)) {
            return false;
        }
        PENDING.put(path, estimatedBytes);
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
        Iterator<Map.Entry<Path, Long>> it = PENDING.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Path, Long> entry = it.next();
            Path path = entry.getKey();
            Long bytes = PENDING.remove(path);
            if (bytes != null) {
                processed++;
                try {
                    PosixFadviseNative.adviseDontNeedFile(path, bytes);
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
