package io.tieringkv.operations;

import io.tieringkv.storage.types.ByteArrayKey;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 阻塞命令通知（ADR-0293 + v6.5.1 P1-08 + ADR-0404 B2-P1-3）：push 唤醒等待者；等待在命令执行线程/虚拟线程
 * （事件循环外），不阻塞事件循环，也不占用分片工作线程；支持连接断开即时取消（零 50ms 延迟、零僵尸泄漏）。
 */
public final class BlockingListNotifier {

    private static final Map<ByteArrayKey, Set<Waiter>> WAITERS =
            new ConcurrentHashMap<>();

    private BlockingListNotifier() {
    }

    public static void notifyPush(byte[] key) {
        if (key == null) {
            return;
        }
        Set<Waiter> waiters = WAITERS.get(new ByteArrayKey(key));
        if (waiters != null) {
            for (Waiter waiter : waiters) {
                waiter.signal();
            }
        }
    }

    /** 等待单个键的推送通知；返回是否未被中断（超时同样返回 true 以继续检查）。 */
    public static boolean awaitPush(byte[] key,
                                    long timeoutMillis) {
        return awaitAnyPush(List.of(key), timeoutMillis);
    }

    /** 同时等待任意给定键的推送通知；退出时自动摘除避免内存泄漏。 */
    public static boolean awaitAnyPush(List<byte[]> keys,
                                       long timeoutMillis) {
        return awaitAnyPush(keys, timeoutMillis, null, null);
    }

    /**
     * 可取消多键等待（ADR-0404 B2-P1-3）：连接关闭时立即触发 {@code waiter.signal()} 解除阻塞。
     *
     * @param cancelled          取消探针（返回 true 立即退出）
     * @param registerCancelHook 注册取消回调并返回解绑句柄（可为 null）
     * @return {@code true} 表示正常唤醒或超时，{@code false} 表示已被取消或中断
     */
    public static boolean awaitAnyPush(List<byte[]> keys,
                                       long timeoutMillis,
                                       BooleanSupplier cancelled,
                                       Function<Runnable, Runnable> registerCancelHook) {
        if (keys == null || keys.isEmpty()) {
            return false;
        }
        if (cancelled != null && cancelled.getAsBoolean()) {
            return false;
        }
        Waiter waiter = new Waiter();
        Runnable unregister = registerCancelHook == null
                ? null
                : registerCancelHook.apply(waiter::signal);
        List<ByteArrayKey> wrapped = new ArrayList<>(keys.size());
        try {
            for (byte[] key : keys) {
                ByteArrayKey bk = new ByteArrayKey(key);
                wrapped.add(bk);
                WAITERS.compute(bk, (ignored, existing) -> {
                    Set<Waiter> set = existing != null ? existing : new CopyOnWriteArraySet<>();
                    set.add(waiter);
                    return set;
                });
            }
            if (cancelled != null && cancelled.getAsBoolean()) {
                return false;
            }
            waiter.await(timeoutMillis);
            return cancelled == null || !cancelled.getAsBoolean();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (unregister != null) {
                unregister.run();
            }
            for (ByteArrayKey bk : wrapped) {
                WAITERS.computeIfPresent(bk, (ignored, existing) -> {
                    existing.remove(waiter);
                    return existing.isEmpty() ? null : existing;
                });
            }
        }
    }

    private static final class Waiter {
        private final CountDownLatch latch = new CountDownLatch(1);

        void signal() {
            latch.countDown();
        }

        void await(long timeoutMillis) throws InterruptedException {
            if (timeoutMillis <= 0L) {
                latch.await();
            } else {
                latch.await(timeoutMillis, TimeUnit.MILLISECONDS);
            }
        }
    }
}
