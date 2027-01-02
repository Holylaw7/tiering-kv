package io.tieringkv.command;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.protocol.RespError;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RESP {@code AUTH} / {@code HELLO AUTH} 1 秒 200 次突发抗日志放大契约测试 + {@link SlowLog} 凭据脱敏核验。
 */
class RespAuthAntiAmplificationTest {

    @Test
    void burst200IllegalAuthAndHelloAuthWithin1sEmitsAtMostTwoWarnOrErrorLogs() {
        AclPolicy acl = new AclPolicy();
        acl.configureRequirePass("correct-server-pass");
        AuthFailureLogLimiter limiter = new AuthFailureLogLimiter(
                AuthFailureLogLimiter.DEFAULT_INTERVAL_NANOS, System::nanoTime);
        AuthCommand authCmd = new AuthCommand(acl, limiter);
        HelloCommand helloCmd = new HelloCommand(acl, limiter);

        Logger authLogger = (Logger) LoggerFactory.getLogger(AuthCommand.class);
        Logger helloLogger = (Logger) LoggerFactory.getLogger(HelloCommand.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        authLogger.addAppender(appender);
        helloLogger.addAppender(appender);

        try (MemTable storage = MemTable.create()) {
            long startNs = System.nanoTime();
            for (int i = 0; i < 200; i++) {
                if (i % 2 == 0) {
                    assertThat(authCmd.execute(
                            List.of(("wrong-pw-" + i).getBytes(StandardCharsets.UTF_8)), storage))
                            .isInstanceOf(RespError.class);
                } else {
                    assertThat(helloCmd.execute(List.of(
                            "3".getBytes(StandardCharsets.UTF_8),
                            "AUTH".getBytes(StandardCharsets.UTF_8),
                            "default".getBytes(StandardCharsets.UTF_8),
                            ("wrong-pw-" + i).getBytes(StandardCharsets.UTF_8)), storage))
                            .isInstanceOf(RespError.class);
                }
            }
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            long warnOrError = appender.list.stream()
                    .filter(ev -> ev.getLevel().isGreaterOrEqual(Level.WARN))
                    .count();
            long maxAllowed = elapsedMs < 1_000L ? 2L : 2L * ((elapsedMs / 1_000L) + 1L);
            assertThat(warnOrError)
                    .as("200 次 AUTH/HELLO AUTH 失败（耗时 %d ms）WARN/ERROR 条数须严格 <= %d", elapsedMs, maxAllowed)
                    .isLessThanOrEqualTo(maxAllowed);
            assertThat(limiter.suppressedCount()).isGreaterThan(150L);
        } finally {
            authLogger.detachAppender(appender);
            helloLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void slowLogRedactsAllCredentialCommandsIncludingConfigSetMasterauth() {
        String canary = "CNRY_RESP_PW_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        SlowLog slowLog = new SlowLog(0L, 16);
        slowLog.record("auth", List.of(canary.getBytes(StandardCharsets.UTF_8)), 10_000L);
        slowLog.record("acl", List.of(
                "SETUSER".getBytes(StandardCharsets.UTF_8),
                "ops".getBytes(StandardCharsets.UTF_8),
                (">" + canary).getBytes(StandardCharsets.UTF_8)), 10_000L);
        slowLog.record("config", List.of(
                "SET".getBytes(StandardCharsets.UTF_8),
                "requirepass".getBytes(StandardCharsets.UTF_8),
                canary.getBytes(StandardCharsets.UTF_8)), 10_000L);
        slowLog.record("config", List.of(
                "SET".getBytes(StandardCharsets.UTF_8),
                "masterauth".getBytes(StandardCharsets.UTF_8),
                canary.getBytes(StandardCharsets.UTF_8)), 10_000L);
        slowLog.record("hello", List.of(
                "3".getBytes(StandardCharsets.UTF_8),
                "AUTH".getBytes(StandardCharsets.UTF_8),
                "default".getBytes(StandardCharsets.UTF_8),
                canary.getBytes(StandardCharsets.UTF_8)), 10_000L);

        List<SlowLog.Entry> entries = slowLog.latest(16);
        assertThat(entries).hasSize(5);
        for (SlowLog.Entry entry : entries) {
            for (String arg : entry.arguments()) {
                assertThat(arg)
                        .as("SlowLog 命令 %s 参数不得泄露凭据哨兵", entry.arguments().get(0))
                        .doesNotContain(canary);
            }
        }
    }
}
