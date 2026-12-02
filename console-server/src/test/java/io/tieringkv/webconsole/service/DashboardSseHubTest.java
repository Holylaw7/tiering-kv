package io.tieringkv.webconsole.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.InstanceStatus;
import io.tieringkv.webconsole.domain.MetricPoint;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.repository.AlertEventRepository;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.MetricPointRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Wave 4 U1-b / ADR-0375：SSE 推送中心配额限流、20s 心跳断连回收与 HA 备副本游标尾随单测。 */
class DashboardSseHubTest {

    private static final class RecordingEmitter extends SseEmitter {
        final AtomicInteger sendCount = new AtomicInteger();
        final AtomicBoolean failNextSend = new AtomicBoolean(false);
        final AtomicBoolean completedWithError = new AtomicBoolean(false);
        final AtomicBoolean completedNormally = new AtomicBoolean(false);
        Runnable completionCallback;
        Runnable timeoutCallback;

        RecordingEmitter(Long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            if (failNextSend.get()) {
                throw new IOException("broken pipe: client disconnected abnormally");
            }
            sendCount.incrementAndGet();
        }

        @Override
        public void onCompletion(Runnable callback) {
            this.completionCallback = callback;
            super.onCompletion(callback);
        }

        @Override
        public void onTimeout(Runnable callback) {
            this.timeoutCallback = callback;
            super.onTimeout(callback);
        }

        @Override
        public void completeWithError(Throwable ex) {
            completedWithError.set(true);
        }

        @Override
        public void complete() {
            completedNormally.set(true);
        }
    }

    @Test
    void heartbeatFailureImmediatelyReclaimsUserAndGlobalQuotasWithoutFalse429() {
        ConsoleProperties props = new ConsoleProperties();
        props.getStream().setMaxConnectionsPerUser(1);
        props.getStream().setMaxGlobalConnections(2);

        MetricPointRepository metricRepo = mock(MetricPointRepository.class);
        DbInstanceRepository instRepo = mock(DbInstanceRepository.class);
        AlertService alertService = mock(AlertService.class);
        when(alertService.firingCount()).thenReturn(0L);

        List<RecordingEmitter> created = new ArrayList<>();
        DashboardSseHub hub = new DashboardSseHub(props, metricRepo, instRepo, alertService, timeout -> {
            RecordingEmitter e = new RecordingEmitter(timeout);
            created.add(e);
            return e;
        });

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ConsoleMetricsBinder binder = new ConsoleMetricsBinder(
                registry, mock(RespGateway.class), mock(AlertEventRepository.class));
        hub.setMetricsBinder(binder);

        // 1. 建立 1 条连接后达到单用户配额上限（maxPerUser=1），第二条立即返回 429
        hub.subscribe(101L, 1L);
        assertThat(hub.activeConnectionCount()).isEqualTo(1);
        assertThat(hub.userConnectionCount(101L)).isEqualTo(1);
        assertThatThrownBy(() -> hub.subscribe(101L, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(429);

        // 2. 模拟代理/客户端异常断连：20s 心跳写入抛 IOException -> 必须立即清理并归零单用户与全局配额
        RecordingEmitter broken = created.get(0);
        broken.failNextSend.set(true);
        hub.sendHeartbeats();

        assertThat(broken.completedWithError.get()).isTrue();
        assertThat(hub.activeConnectionCount()).isZero();
        assertThat(hub.userConnectionCount(101L)).isZero();
        assertThat(registry.get("tieringkv_console_sse_connections_active").gauge().value()).isEqualTo(0.0);
        assertThat(registry.get("tieringkv_console_sse_events_total")
                .tag("type", "heartbeat_error").counter().count()).isEqualTo(1.0);

        // 3. 容器随后重复触发 onCompletion 时幂等不出现负数配额
        if (broken.completionCallback != null) {
            broken.completionCallback.run();
        }
        assertThat(hub.activeConnectionCount()).isZero();
        assertThat(hub.userConnectionCount(101L)).isZero();

        // 4. 同一用户再次建连立即成功（无残留配额导致误 429）
        hub.subscribe(101L, 1L);
        assertThat(hub.activeConnectionCount()).isEqualTo(1);
        assertThat(hub.userConnectionCount(101L)).isEqualTo(1);

        hub.shutdown();
        assertThat(hub.activeConnectionCount()).isZero();
        assertThat(hub.userConnectionCount(101L)).isZero();
    }

    @Test
    void enforcesGlobalQuotaAndDisabledSwitch() {
        ConsoleProperties props = new ConsoleProperties();
        props.getStream().setMaxConnectionsPerUser(5);
        props.getStream().setMaxGlobalConnections(2);

        DashboardSseHub hub = new DashboardSseHub(
                props, mock(MetricPointRepository.class), mock(DbInstanceRepository.class),
                mock(AlertService.class), RecordingEmitter::new);

        hub.subscribe(1L, 1L);
        hub.subscribe(2L, 1L);
        assertThatThrownBy(() -> hub.subscribe(3L, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(429);

        props.getStream().setEnabled(false);
        assertThatThrownBy(() -> hub.subscribe(4L, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(503);
    }

    @Test
    void primaryLocalPushAdvancesCursorAndStandbyTailPushesNewDatabaseSamplesWithoutDuplicates() {
        ConsoleProperties props = new ConsoleProperties();
        MetricPointRepository metricRepo = mock(MetricPointRepository.class);
        DbInstanceRepository instRepo = mock(DbInstanceRepository.class);
        AlertService alertService = mock(AlertService.class);

        DbInstance inst = new DbInstance();
        inst.setId(1L);
        inst.setName("prod-1");
        inst.setStatus(InstanceStatus.UP);

        MetricPoint p10 = samplePoint(10L, 1L, 1200.0);
        when(metricRepo.findFirstByInstanceIdOrderByCollectedAtDesc(1L)).thenReturn(Optional.of(p10));
        when(instRepo.findById(1L)).thenReturn(Optional.of(inst));
        when(alertService.firingCount()).thenReturn(0L);

        List<RecordingEmitter> emitters = new ArrayList<>();
        DashboardSseHub hub = new DashboardSseHub(props, metricRepo, instRepo, alertService, timeout -> {
            RecordingEmitter e = new RecordingEmitter(timeout);
            emitters.add(e);
            return e;
        });

        // 无订阅时备副本轮询零 DB 查询
        hub.pollDatabaseUpdates();
        verify(metricRepo, never()).findLatestByInstanceIds(any());

        // 订阅建立：发出 1 条 connected 帧
        hub.subscribe(10L, 1L);
        RecordingEmitter subEmitter = emitters.get(0);
        assertThat(subEmitter.sendCount.get()).isEqualTo(1);

        // 主副本本地写入新点 p11：立即推送 metrics 帧（sendCount -> 2）
        MetricPoint p11 = samplePoint(11L, 1L, 2500.0);
        hub.publishLocalSample(inst, p11);
        assertThat(subEmitter.sendCount.get()).isEqualTo(2);

        // 备副本游标尾随扫到同一个 p11：游标已前进，绝不重复推送（sendCount 仍为 2）
        when(metricRepo.findLatestByInstanceIds(any())).thenReturn(List.of(p11));
        when(instRepo.findAllById(any())).thenReturn(List.of(inst));
        hub.pollDatabaseUpdates();
        assertThat(subEmitter.sendCount.get()).isEqualTo(2);

        // 模拟另一副本写入 p12 且活跃告警升为 2：备副本游标尾随检测到 id=12 > 11，立即推送（sendCount -> 3）
        MetricPoint p12 = samplePoint(12L, 1L, 3800.0);
        when(metricRepo.findLatestByInstanceIds(any())).thenReturn(List.of(p12));
        when(alertService.firingCount()).thenReturn(2L);
        hub.pollDatabaseUpdates();
        assertThat(subEmitter.sendCount.get()).isEqualTo(3);

        // 实例状态跃迁为 DOWN：推送 instance_status（sendCount -> 4），重复 DOWN 去重
        hub.publishInstanceStatus(1L, InstanceStatus.DOWN);
        hub.publishInstanceStatus(1L, InstanceStatus.DOWN);
        assertThat(subEmitter.sendCount.get()).isEqualTo(4);

        // 心跳正常发送（sendCount -> 5）
        hub.sendHeartbeats();
        assertThat(subEmitter.sendCount.get()).isEqualTo(5);

        // 超时回调触发清理
        subEmitter.timeoutCallback.run();
        assertThat(subEmitter.completedNormally.get()).isTrue();
        assertThat(hub.activeConnectionCount()).isZero();
    }

    @Test
    void sseAndJwtCacheGaugesRetainStrongReferenceAcrossGc() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ConsoleMetricsBinder binder = new ConsoleMetricsBinder(
                registry, mock(RespGateway.class), mock(AlertEventRepository.class));
        AtomicInteger sseActive = new AtomicInteger(3);
        AtomicInteger jwtCacheSize = new AtomicInteger(7);

        // 传入临时 lambda / 方法引用，模拟 Spring Bean 初始化后无外部强引用场景
        binder.registerSseActiveGauge(() -> sseActive.get());
        binder.registerJwtCacheSizeGauge(() -> jwtCacheSize.get());

        for (int i = 0; i < 6; i++) {
            System.gc();
            try {
                Thread.sleep(15L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        assertThat(registry.get("tieringkv_console_sse_connections_active").gauge().value())
                .isEqualTo(3.0);
        assertThat(registry.get("tieringkv_console_jwt_cache_size").gauge().value())
                .isEqualTo(7.0);

        sseActive.set(0);
        jwtCacheSize.set(2);
        assertThat(registry.get("tieringkv_console_sse_connections_active").gauge().value())
                .isEqualTo(0.0);
        assertThat(registry.get("tieringkv_console_jwt_cache_size").gauge().value())
                .isEqualTo(2.0);
    }

    private static MetricPoint samplePoint(Long id, Long instanceId, double qps) {
        MetricPoint p = new MetricPoint();
        p.setId(id);
        p.setInstanceId(instanceId);
        p.setCollectedAt(LocalDateTime.of(2026, 12, 1, 17, 20, 0));
        p.setQps(qps);
        p.setAvgLatencyMs(0.45);
        p.setConnections(24);
        p.setUsedMemory(1024L * 1024L);
        p.setMaxMemory(4L * 1024L * 1024L);
        p.setTotalKeys(500L);
        p.setErrors(0L);
        return p;
    }
}
