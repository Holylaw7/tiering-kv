package io.tieringkv.webconsole.security;

import java.time.Duration;

/**
 * 登录防爆破计数存储抽象（O3-A）：默认内存实现，多副本部署可无缝替换为共享缓存/数据库实现。
 */
public interface LoginAttemptStore {

    boolean isBlocked(String bucketKey, int maxFailures, Duration window);

    void recordFailure(String bucketKey, Duration window);

    /**
     * 原子检查并预占一次尝试配额（v7.3.3 M4-P2-02 消除并发 check-then-act 窗口放大）：
     * 若当前窗口内计数严格小于 {@code maxFailures} 则原子递增 1 并返回 {@code true}，否则返回 {@code false}。
     */
    default boolean tryAcquireAttempt(String bucketKey, int maxFailures, Duration window) {
        if (isBlocked(bucketKey, maxFailures, window)) {
            return false;
        }
        recordFailure(bucketKey, window);
        return true;
    }

    /** 归还一次已预占但实际成功的尝试配额（如同一办公出口 IP 下合法登录成功时回退 IP 计数）。 */
    default void releaseAttempt(String bucketKey) {
        // 默认 no-op，支持自定义存储按需实现
    }

    void clear(String bucketKey);

    long remainingSeconds(String bucketKey, int maxFailures, Duration window);
}
