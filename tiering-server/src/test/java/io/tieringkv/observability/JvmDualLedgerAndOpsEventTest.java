package io.tieringkv.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.tieringkv.cache.block.CacheStatistics;
import io.tieringkv.command.AuthCommand;
import io.tieringkv.command.HelloCommand;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.BackPressureController;
import io.tieringkv.storage.tiering.StorageMetrics;
import io.tieringkv.storage.tiering.WatermarkManager;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Step 2-3 内核可观测性单测：JVM 双账本指标导出 + OpsEventCode 关键故障事件接线。 */
class JvmDualLedgerAndOpsEventTest {

    @TempDir
    Path tempDir;

    @Test
    void jvmDualLedgerCapturesHeapDirectGcAndParsesProcStatusVmRss() throws Exception {
        Path fakeStatus = tempDir.resolve("status");
        Files.writeString(fakeStatus,
                "Name:\tjava\nVmPeak:\t524288 kB\nVmRSS:\t131072 kB\nThreads:\t12\n",
                StandardCharsets.UTF_8);

        JvmDualLedgerSnapshot.Snapshot snap = JvmDualLedgerSnapshot.capture(fakeStatus);
        assertThat(snap.heapUsedBytes()).isGreaterThan(0L);
        assertThat(snap.heapCommittedBytes()).isGreaterThanOrEqualTo(snap.heapUsedBytes());
        assertThat(snap.directBufferUsedBytes()).isGreaterThanOrEqualTo(0L);
        assertThat(snap.totalGcCount()).isGreaterThanOrEqualTo(0L);
        assertThat(snap.processRssBytes()).isEqualTo(131072L * 1024L);

        assertThat(JvmDualLedgerSnapshot.parseVmRssBytes(List.of("VmRSS: invalid kB"))).isEqualTo(-1L);
        assertThat(JvmDualLedgerSnapshot.readProcessRssBytes(tempDir.resolve("missing"))).isEqualTo(-1L);
    }

    @Test
    void managementHttpServerAndServerInfoExportDualLedgerMetrics() throws Exception {
        MetricsRegistry metrics = new MetricsRegistry();
        StorageMetrics storageMetrics = new StorageMetrics();
        ObservabilityRegistry obs = new ObservabilityRegistry(
                new VectorMetricsRegistry(new VectorIndexStore(4)),
                new ReplicationMetricsRegistry(),
                new MultiModelMetricsRegistry(),
                new BackupMetricsRegistry());
        try (ManagementHttpServer mgmt = new ManagementHttpServer(
                "127.0.0.1", 0, metrics, storageMetrics,
                () -> new CacheStatistics.Snapshot(1, 0, 0, 0),
                obs, new SlowLog(10_000, 16))) {
            String prom = mgmt.renderPrometheus();
            assertThat(prom).contains(
                    "tieringkv_jvm_heap_used_bytes ",
                    "tieringkv_jvm_heap_committed_bytes ",
                    "tieringkv_jvm_heap_max_bytes ",
                    "tieringkv_jvm_nonheap_used_bytes ",
                    "tieringkv_jvm_direct_buffer_used_bytes ",
                    "tieringkv_jvm_direct_buffer_capacity_bytes ",
                    "tieringkv_jvm_direct_buffer_count ",
                    "tieringkv_jvm_mapped_buffer_used_bytes ",
                    "tieringkv_process_rss_bytes ");
        }

        ServerInfoProvider infoProvider = new ServerInfoProvider(
                metrics, new MemoryManager(64L << 20), () -> 0L, 6379, "7.3.3");
        String infoText = infoProvider.render();
        assertThat(infoText).contains(
                "jvm_heap_committed_bytes:",
                "jvm_nonheap_used_bytes:",
                "jvm_direct_buffer_used_bytes:",
                "jvm_direct_buffer_capacity_bytes:",
                "jvm_gc_count_total:",
                "jvm_gc_time_ms_total:",
                "process_rss_bytes:");
    }

    @Test
    void authBackpressureAndSlowLogEmitExpectedOpsEventCodes() {
        Logger authLog = (Logger) LoggerFactory.getLogger(AuthCommand.class);
        Logger helloLog = (Logger) LoggerFactory.getLogger(HelloCommand.class);
        Logger bpLog = (Logger) LoggerFactory.getLogger(BackPressureController.class);
        Logger slowLogger = (Logger) LoggerFactory.getLogger(SlowLog.class);

        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        authLog.addAppender(appender);
        helloLog.addAppender(appender);
        bpLog.addAppender(appender);
        slowLogger.addAppender(appender);
        try {
            AclPolicy acl = new AclPolicy();
            acl.configureRequirePass("real-secret-pw");
            AuthCommand authCmd = new AuthCommand(acl);
            authCmd.execute(List.of("wrong-pw".getBytes(StandardCharsets.UTF_8)), MemTable.create());

            HelloCommand helloCmd = new HelloCommand(acl);
            helloCmd.execute(List.of(
                    "3".getBytes(StandardCharsets.UTF_8),
                    "AUTH".getBytes(StandardCharsets.UTF_8),
                    "default".getBytes(StandardCharsets.UTF_8),
                    "wrong-hello-pw".getBytes(StandardCharsets.UTF_8)), MemTable.create());

            BackPressureController bp = new BackPressureController(
                    new WatermarkManager(WatermarkManager.Config.defaults()),
                    new MemoryManager(64L << 20), () -> 0L, () -> 0L);
            bp.setExternalCritical(true);
            bp.setExternalCritical(false);

            SlowLog slowLog = new SlowLog(0, 8);
            slowLog.record("get", List.of("k1".getBytes(StandardCharsets.UTF_8)), 5_000_000L);

            assertThat(hasEventCode(appender.list, OpsEventCode.AUTH_LOGIN_FAIL)).isTrue();
            assertThat(hasEventCode(appender.list, OpsEventCode.NET_BACKPRESSURE_STATE_CHANGE)).isTrue();
            assertThat(hasEventCode(appender.list, OpsEventCode.NET_SLOW_CMD)).isTrue();
            // 认证失败日志绝不泄露任何口令原文
            assertThat(appender.list).allSatisfy(e ->
                    assertThat(e.getFormattedMessage())
                            .doesNotContain("real-secret-pw")
                            .doesNotContain("wrong-pw")
                            .doesNotContain("wrong-hello-pw"));
        } finally {
            authLog.detachAppender(appender);
            helloLog.detachAppender(appender);
            bpLog.detachAppender(appender);
            slowLogger.detachAppender(appender);
            appender.stop();
        }
    }

    private static boolean hasEventCode(List<ILoggingEvent> events, OpsEventCode expected) {
        for (ILoggingEvent event : events) {
            if (event.getLevel().isGreaterOrEqual(Level.INFO) && event.getKeyValuePairs() != null) {
                for (KeyValuePair kv : event.getKeyValuePairs()) {
                    if (OpsStructuredLog.KV_EVENT_CODE.equals(kv.key)
                            && expected.name().equals(String.valueOf(kv.value))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
