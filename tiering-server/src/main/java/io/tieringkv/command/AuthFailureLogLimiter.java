package io.tieringkv.command;

import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * RESP 认证失败 WARN 日志 1 秒 CAS 限频器（AUTH 与 HELLO AUTH 共用，v7.3.4 Hotfix F-03）：
 * 防止未认证客户端通过高频错误口令放大同步日志写入与滚动磁盘 IO。
 */
final class AuthFailureLogLimiter {

    static final long DEFAULT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);
    private static final AuthFailureLogLimiter SHARED =
            new AuthFailureLogLimiter(DEFAULT_INTERVAL_NANOS, System::nanoTime);

    private final long intervalNanos;
    private final LongSupplier clockNanos;
    private final AtomicLong lastFailLogNanos = new AtomicLong(0L);
    private final AtomicLong suppressedFailLogs = new AtomicLong(0L);

    AuthFailureLogLimiter(long intervalNanos, LongSupplier clockNanos) {
        this.intervalNanos = Math.max(1L, intervalNanos);
        this.clockNanos = clockNanos == null ? System::nanoTime : clockNanos;
    }

    static AuthFailureLogLimiter shared() {
        return SHARED;
    }

    void logAuthFailure(Logger logger, String message, long connId, String username) {
        long now = clockNanos.getAsLong();
        long token = now == 0L ? 1L : now;
        long prev = lastFailLogNanos.get();
        if (prev != 0L && (token - prev) < intervalNanos) {
            suppressedFailLogs.incrementAndGet();
            return;
        }
        if (lastFailLogNanos.compareAndSet(prev, token)) {
            long suppressed = suppressedFailLogs.getAndSet(0L);
            OpsStructuredLog.warn(logger, OpsEventCode.AUTH_LOGIN_FAIL,
                    message,
                    OpsStructuredLog.KV_CONN_ID, connId,
                    "user", username,
                    "suppressed", suppressed);
        } else {
            suppressedFailLogs.incrementAndGet();
        }
    }

    long suppressedCount() {
        return suppressedFailLogs.get();
    }

    void resetForTest() {
        lastFailLogNanos.set(0L);
        suppressedFailLogs.set(0L);
    }
}
