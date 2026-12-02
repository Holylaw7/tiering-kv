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

/**
 * 阻塞命令通知（ADR-0293 + v6.5.1 P1-08）：push 唤醒等待者；等待在命令执行线程/虚拟线程
 * （事件循环外），不阻塞事件循环，也不占用分片工作线程。
 *
 * <p>使用 {@link CountDownLatch} 状态守卫消除提前通知丢失与虚假唤醒，
 * 并通过 {@link ConcurrentHashMap#compute} / {@link ConcurrentHashMap#computeIfPresent}
 * 保证等待集合增删与空桶回收的原子性。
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
        if (keys == null || keys.isEmpty()) {
            return false;
        }
        Waiter waiter = new Waiter();
        List<ByteArrayKey> wrapped = new ArrayList<>(keys.size());
        for (byte[] key : keys) {
            ByteArrayKey bk = new ByteArrayKey(key);
            wrapped.add(bk);
            WAITERS.compute(bk, (ignored, existing) -> {
                Set<Waiter> set = existing != null ? existing : new CopyOnWriteArraySet<>();
                set.add(waiter);
                return set;
            });
        }
        try {
            return waiter.await(timeoutMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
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

        boolean await(long timeoutMillis) throws InterruptedException {
            if (timeoutMillis <= 0L) {
                latch.await();
            } else {
                latch.await(timeoutMillis, TimeUnit.MILLISECONDS);
            }
            return true;
        }
    }
}
