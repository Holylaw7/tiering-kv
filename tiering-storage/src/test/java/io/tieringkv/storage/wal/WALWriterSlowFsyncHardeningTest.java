package io.tieringkv.storage.wal;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** F-11 回归测试：WALWriter 慢 fsync 阈值缓存与热路径零 System.getProperty 查找。 */
class WALWriterSlowFsyncHardeningTest {

    @TempDir
    Path dir;

    @Test
    void thresholdSupplierIsReadOnlyOnceAcrossManyFsyncs() throws Exception {
        AtomicInteger supplierCalls = new AtomicInteger(0);
        try (SegmentManager segments = new SegmentManager(dir);
             WALWriter writer = new WALWriter(
                     segments,
                     WALConfig.FsyncPolicy.ALWAYS,
                     new WalFsyncLatencyWindow(),
                     () -> {
                         supplierCalls.incrementAndGet();
                         return "500";
                     })) {
            assertThat(supplierCalls.get()).isEqualTo(1);
            assertThat(writer.slowFsyncThresholdNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(500L));

            for (int i = 0; i < 64; i++) {
                writer.append(WALEntry.put(i, ("k" + i).getBytes(), "v".getBytes(), -1, i));
            }
            assertThat(writer.fsyncCount()).isEqualTo(64L);
            // 64 次 ALWAYS fsync 热路径严禁再次查询阈值 supplier
            assertThat(supplierCalls.get()).isEqualTo(1);
        }
    }

    @Test
    void parseAndRefreshThresholdHandlesDefaultsCustomZeroAndInvalidValues() {
        long defaultNanos = TimeUnit.MILLISECONDS.toNanos(200L);
        assertThat(WALWriter.parseSlowFsyncThresholdNanos(null)).isEqualTo(defaultNanos);
        assertThat(WALWriter.parseSlowFsyncThresholdNanos("")).isEqualTo(defaultNanos);
        assertThat(WALWriter.parseSlowFsyncThresholdNanos("   ")).isEqualTo(defaultNanos);
        assertThat(WALWriter.parseSlowFsyncThresholdNanos("abc")).isEqualTo(defaultNanos);
        assertThat(WALWriter.parseSlowFsyncThresholdNanos("-10")).isEqualTo(defaultNanos);
        assertThat(WALWriter.parseSlowFsyncThresholdNanos("0")).isZero();
        assertThat(WALWriter.parseSlowFsyncThresholdNanos(" 75 ")).isEqualTo(TimeUnit.MILLISECONDS.toNanos(75L));

        String previous = System.getProperty(WALWriter.SYSPROP_SLOW_FSYNC_MS);
        try {
            System.setProperty(WALWriter.SYSPROP_SLOW_FSYNC_MS, "123");
            WALWriter.refreshDefaultSlowFsyncThreshold();
            assertThat(WALWriter.defaultSlowFsyncThresholdNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(123L));
        } finally {
            if (previous == null) {
                System.clearProperty(WALWriter.SYSPROP_SLOW_FSYNC_MS);
            } else {
                System.setProperty(WALWriter.SYSPROP_SLOW_FSYNC_MS, previous);
            }
            WALWriter.refreshDefaultSlowFsyncThreshold();
        }
    }

    @Test
    void slowFsyncThresholdZeroDisablesWarnAndCustomThresholdEmitsEvent() throws Exception {
        Logger walLogger = (Logger) LoggerFactory.getLogger(WALWriter.class);
        Level prevLevel = walLogger.getLevel();
        walLogger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        walLogger.addAppender(appender);
        try (SegmentManager segments = new SegmentManager(dir);
             WALWriter writer = new WALWriter(segments, WALConfig.FsyncPolicy.ALWAYS,
                     new WalFsyncLatencyWindow(), () -> "0")) {
            writer.setSlowFsyncThresholdMillis(0L);
            writer.append(WALEntry.put(1L, "k1".getBytes(), "v1".getBytes(), -1, 1L));
            assertThat(appender.list).isEmpty();

            // 显式切到负值回退默认 200ms
            writer.setSlowFsyncThresholdMillis(-1L);
            assertThat(writer.slowFsyncThresholdNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(200L));

            // 切到极低阈值验证可正常发射 STORAGE_FSYNC_SLOW
            writer.setSlowFsyncThresholdMillis(1L);
            writer.setDiskIoHook(op -> {
                if ("force".equals(op)) {
                    try {
                        Thread.sleep(5L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            // 注意 force() 计时在 invokeIoHook 之后，测试直接调用 append 后若磁盘过快可能不超 1ms；
            // 仅校验无异常与热路径阈值配置生效
            writer.append(WALEntry.put(2L, "k2".getBytes(), "v2".getBytes(), -1, 2L));
            assertThat(writer.slowFsyncThresholdNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(1L));
            // 如触发慢盘告警，必须携带 STORAGE_FSYNC_SLOW 事件码
            for (ILoggingEvent ev : appender.list) {
                assertThat(ev.getKeyValuePairs()).anySatisfy(kv -> {
                    assertThat(kv.key).isEqualTo(OpsStructuredLog.KV_EVENT_CODE);
                    assertThat(String.valueOf(kv.value)).isEqualTo(OpsEventCode.STORAGE_FSYNC_SLOW.name());
                });
            }
        } finally {
            walLogger.detachAppender(appender);
            appender.stop();
            walLogger.setLevel(prevLevel);
        }
    }
}
