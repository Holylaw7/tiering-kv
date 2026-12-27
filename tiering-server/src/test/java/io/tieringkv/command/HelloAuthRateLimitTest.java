package io.tieringkv.command;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** F-03 Red -> Green 回归测试：HELLO AUTH 失败 1s CAS 限频、跨窗口恢复与未认证不越权。 */
class HelloAuthRateLimitTest {

    @Test
    void helloAuthFailuresAreRateLimitedWithinWindowRecoverAcrossWindowAndDoNotElevateSession() {
        Logger helloLogger = (Logger) LoggerFactory.getLogger(HelloCommand.class);
        Level prevLevel = helloLogger.getLevel();
        helloLogger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        helloLogger.addAppender(appender);

        AtomicLong fakeClockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(10L));
        AuthFailureLogLimiter limiter = new AuthFailureLogLimiter(
                AuthFailureLogLimiter.DEFAULT_INTERVAL_NANOS, fakeClockNanos::get);

        AclPolicy acl = new AclPolicy();
        acl.configureRequirePass("real-secret-password");
        HelloCommand hello = new HelloCommand(acl, limiter);
        MemTable storage = MemTable.create();
        ConnectionContext ctx = ConnectionContext.enter();
        try {
            List<byte[]> badHello = List.of(
                    "3".getBytes(StandardCharsets.UTF_8),
                    "AUTH".getBytes(StandardCharsets.UTF_8),
                    "default".getBytes(StandardCharsets.UTF_8),
                    "wrong-password-sentinel".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 1000; i++) {
                RespValue reply = hello.execute(badHello, storage);
                assertThat(reply).isInstanceOf(RespError.class);
                assertThat(((RespError) reply).message()).startsWith("WRONGPASS");
            }
            // 单窗口内 1000 次失败仅输出 1 条 WARN，其余 999 条进入 suppressed 计数
            assertThat(appender.list).hasSize(1);
            assertThat(limiter.suppressedCount()).isEqualTo(999L);

            // 跨过 1s 窗口后恢复记录，并汇报上一窗口抑制的 999 条
            fakeClockNanos.addAndGet(TimeUnit.SECONDS.toNanos(1L));
            hello.execute(badHello, storage);
            assertThat(appender.list).hasSize(2);
            assertThat(limiter.suppressedCount()).isZero();
            assertThat(extractKv(appender.list.get(1), "suppressed")).isEqualTo("999");
            assertThat(extractKv(appender.list.get(1), OpsStructuredLog.KV_EVENT_CODE))
                    .isEqualTo(OpsEventCode.AUTH_LOGIN_FAIL.name());

            // HELLO AUTH 失败后连接仍未认证且协议版本未提升，无 AUTH 调用必须返回 NOAUTH
            assertThat(ctx.authenticatedUser()).isNull();
            assertThat(ctx.version()).isEqualTo(RespVersion.RESP2);
            RespValue noAuthReply = hello.execute(
                    List.of("3".getBytes(StandardCharsets.UTF_8)), storage);
            assertThat(noAuthReply).isInstanceOf(RespError.class);
            assertThat(((RespError) noAuthReply).message()).startsWith("NOAUTH");
            assertThat(appender.list).allSatisfy(ev ->
                    assertThat(ev.getFormattedMessage()).doesNotContain("wrong-password-sentinel"));
        } finally {
            ConnectionContext.exit();
            helloLogger.detachAppender(appender);
            appender.stop();
            helloLogger.setLevel(prevLevel);
        }
    }

    @Test
    void authAndHelloShareDefaultRateLimiterAgainstAlternatingFlood() {
        Logger authLogger = (Logger) LoggerFactory.getLogger(AuthCommand.class);
        Logger helloLogger = (Logger) LoggerFactory.getLogger(HelloCommand.class);
        Level prevAuth = authLogger.getLevel();
        Level prevHello = helloLogger.getLevel();
        authLogger.setLevel(Level.WARN);
        helloLogger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        authLogger.addAppender(appender);
        helloLogger.addAppender(appender);

        AuthFailureLogLimiter.shared().resetForTest();
        AclPolicy acl = new AclPolicy();
        acl.configureRequirePass("real-secret-password");
        AuthCommand auth = new AuthCommand(acl);
        HelloCommand hello = new HelloCommand(acl);
        MemTable storage = MemTable.create();
        try {
            List<byte[]> badAuth = List.of("wrong-auth".getBytes(StandardCharsets.UTF_8));
            List<byte[]> badHello = List.of(
                    "3".getBytes(StandardCharsets.UTF_8),
                    "AUTH".getBytes(StandardCharsets.UTF_8),
                    "default".getBytes(StandardCharsets.UTF_8),
                    "wrong-hello".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 500; i++) {
                auth.execute(badAuth, storage);
                hello.execute(badHello, storage);
            }
            assertThat(appender.list.size()).isLessThanOrEqualTo(3);
        } finally {
            AuthFailureLogLimiter.shared().resetForTest();
            authLogger.detachAppender(appender);
            helloLogger.detachAppender(appender);
            appender.stop();
            authLogger.setLevel(prevAuth);
            helloLogger.setLevel(prevHello);
        }
    }

    private static String extractKv(ILoggingEvent event, String key) {
        if (event.getKeyValuePairs() == null) {
            return null;
        }
        for (KeyValuePair pair : event.getKeyValuePairs()) {
            if (key.equals(pair.key)) {
                return String.valueOf(pair.value);
            }
        }
        return null;
    }
}
