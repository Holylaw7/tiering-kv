package io.tieringkv.storage.wal;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.tieringkv.storage.WriteOp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0404 Batch 2 Step 4 证伪测试（B2-P1-12）：
 * 验证 WAL 在 ENOSPC 等磁盘 I/O 失败时保持 Fail-Closed，
 * 并在持锁外输出限频 ERROR 日志、严禁 {@code flushQuietly()} 静默吞错，同时精准递增错误计数器。
 */
class Batch2WalErrorObservabilityTest {

    private static final Pattern CLOUD_GATE_LOG_PATTERN = Pattern.compile(
            "\\b(ERROR|WARN)\\b.*(WAL|ENOSPC|No space|append failed|disk)",
            Pattern.CASE_INSENSITIVE);

    @TempDir
    Path tempDir;

    @Test
    void enospcBurstRateLimitsErrorLogsCountsAllErrorsAndPreservesFailClosed() throws Exception {
        String propKey = "tieringkv.wal.error-log-interval-ms";
        String prevProp = System.getProperty(propKey);
        System.setProperty(propKey, "150");

        Logger shardLogger = (Logger) LoggerFactory.getLogger(WALShard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        shardLogger.addAppender(appender);
        try (WALManager wal = new WALManager(new WALConfig(
                tempDir.resolve("wal-burst"), 4L << 20, WALConfig.FsyncPolicy.ALWAYS, 1,
                WALConfig.IoMode.NIO, false))) {
            AtomicBoolean failIo = new AtomicBoolean(true);
            wal.setDiskIoHookForTesting(op -> {
                if (failIo.get()) {
                    throw new IOException("No space left on device (ENOSPC)");
                }
            });

            byte[] key = "k:enospc".getBytes(StandardCharsets.UTF_8);
            byte[] val = "payload".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 40; i++) {
                assertThatThrownBy(() -> wal.append(WALEntry.put(System.currentTimeMillis(), key, val, -1L, 0L)))
                        .isInstanceOf(WalWriteException.class);
            }
            // 单次突发 40 次失败：计数器精准记 40，但 150ms 窗口内仅落 1 条 ERROR 日志防止打爆日志盘
            assertThat(wal.totalWriteErrors()).isEqualTo(40L);
            List<ILoggingEvent> errors = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.ERROR)
                    .toList();
            assertThat(errors).hasSize(1);
            String renderedFirst = errors.get(0).getLevel() + " " + errors.get(0).getFormattedMessage();
            assertThat(CLOUD_GATE_LOG_PATTERN.matcher(renderedFirst).find())
                    .as("log line=%s", renderedFirst)
                    .isTrue();

            // 窗口过后再次失败：输出第 2 条 ERROR 并汇报 suppressed=39
            Thread.sleep(200);
            assertThatThrownBy(() -> wal.appendBatchAndTrack(0, List.of(WriteOp.put(key, val, -1L), WriteOp.put(key, val, -1L)), System.currentTimeMillis()))
                    .isInstanceOf(WalWriteException.class);
            assertThat(wal.totalWriteErrors()).isEqualTo(41L);
            List<ILoggingEvent> errorsAfter = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.ERROR)
                    .toList();
            assertThat(errorsAfter).hasSize(2);
            assertThat(errorsAfter.get(1).getFormattedMessage()).contains("suppressed=39");

            // 恢复磁盘空间后写入恢复正常
            failIo.set(false);
            wal.append(WALEntry.put(System.currentTimeMillis(), key, val, -1L, 0L));
            assertThat(wal.totalWriteErrors()).isEqualTo(41L);
        } finally {
            shardLogger.detachAppender(appender);
            appender.stop();
            if (prevProp == null) {
                System.clearProperty(propKey);
            } else {
                System.setProperty(propKey, prevProp);
            }
        }
    }

    @Test
    void backgroundFlushQuietlyAndForceRotateRecordErrorsInsteadOfSwallowing() throws Exception {
        String propKey = "tieringkv.wal.error-log-interval-ms";
        String prevProp = System.getProperty(propKey);
        System.setProperty(propKey, "0");

        Logger shardLogger = (Logger) LoggerFactory.getLogger(WALShard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        shardLogger.addAppender(appender);
        try (WALManager wal = new WALManager(new WALConfig(
                tempDir.resolve("wal-bg"), 4L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 1,
                WALConfig.IoMode.NIO, false))) {
            byte[] key = "k:bg".getBytes(StandardCharsets.UTF_8);
            byte[] val = "hello".getBytes(StandardCharsets.UTF_8);
            // 先执行一次预热写入初始化 lastInlineSyncCheckMillis，确保后续写入留在 stageBuffer 等待后台 flushQuietly
            wal.append(WALEntry.put(System.currentTimeMillis(), "k:warm".getBytes(StandardCharsets.UTF_8), val, -1L, 0L));

            wal.setDiskIoHookForTesting(op -> {
                throw new IOException("No space left on device");
            });
            wal.append(WALEntry.put(System.currentTimeMillis(), key, val, -1L, 0L)); // 落在 stageBuffer 待后台刷盘

            // 后台 EVERY_SEC 定时刷盘（500ms 周期）遇到 ENOSPC 不得静默吞错
            long deadline = System.currentTimeMillis() + 3_000L;
            while (wal.totalWriteErrors() == 0L && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(wal.totalWriteErrors()).isGreaterThanOrEqualTo(1L);
            assertThat(appender.list.stream().anyMatch(e ->
                    e.getLevel() == Level.ERROR
                            && e.getFormattedMessage().contains("WAL")
                            && e.getFormattedMessage().contains("No space left on device")))
                    .isTrue();

            long beforeForce = wal.totalWriteErrors();
            assertThatThrownBy(wal::flushAndForce).isInstanceOf(WalWriteException.class);
            assertThat(wal.totalWriteErrors()).isGreaterThan(beforeForce);

            long beforeRotate = wal.totalWriteErrors();
            assertThatThrownBy(wal::rotate).isInstanceOf(WalWriteException.class);
            assertThat(wal.totalWriteErrors()).isGreaterThan(beforeRotate);
            wal.setDiskIoHookForTesting(null);
        } finally {
            shardLogger.detachAppender(appender);
            appender.stop();
            if (prevProp == null) {
                System.clearProperty(propKey);
            } else {
                System.setProperty(propKey, prevProp);
            }
        }
    }
}
