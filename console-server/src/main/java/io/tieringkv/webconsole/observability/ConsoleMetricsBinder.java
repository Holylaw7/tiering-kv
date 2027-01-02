package io.tieringkv.webconsole.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.tieringkv.webconsole.domain.AlertStatus;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.MetricPoint;
import io.tieringkv.webconsole.repository.AlertEventRepository;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.service.RespGateway;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

/**
 * Micrometer / Prometheus 自定义业务指标绑定器（v6.4.0 D2）。
 *
 * <p>零额外依赖直接桥接既有 {@link MeterRegistry} 至 {@code /actuator/prometheus}，
 * 暴露低基数的被纳管实例水位、RESP 连接池治理、活跃告警及备份/恢复/审计计数指标。
 */
@Component
public class ConsoleMetricsBinder {

    private static final long FIRING_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final MeterRegistry registry;
    private final RespGateway gateway;
    private final AlertEventRepository alertEventRepository;
    private final Map<Long, InstanceMetricState> instanceStates = new ConcurrentHashMap<>();
    private final AtomicLong cachedFiringAlerts = new AtomicLong(0L);
    private final AtomicLong lastFiringRefreshNanos = new AtomicLong(0L);
    private final AtomicBoolean firingCacheValid = new AtomicBoolean(false);
    private final AtomicBoolean firingRefreshInProgress = new AtomicBoolean(false);

    public ConsoleMetricsBinder(MeterRegistry registry,
                                RespGateway gateway,
                                AlertEventRepository alertEventRepository) {
        this.registry = registry;
        this.gateway = gateway;
        this.alertEventRepository = alertEventRepository;
        registerGlobalGauges();
    }

    private void registerGlobalGauges() {
        Gauge.builder("tieringkv_console_pool_active", gateway, RespGateway::totalActiveConnections)
                .description("Current active borrowed RESP connections across all managed instances")
                .register(registry);
        Gauge.builder("tieringkv_console_pool_idle", gateway, RespGateway::totalIdleConnections)
                .description("Current idle pooled RESP connections across all managed instances")
                .register(registry);
        Gauge.builder("tieringkv_console_pool_max", gateway, RespGateway::totalMaxConnections)
                .description("Configured maximum RESP connection pool capacity across active pools")
                .register(registry);
        Gauge.builder("tieringkv_console_pool_borrow_timeouts_total", gateway, RespGateway::totalBorrowTimeouts)
                .description("Cumulative RESP connection pool borrow timeout count")
                .register(registry);
        Gauge.builder("tieringkv_console_alerts_firing", this, ConsoleMetricsBinder::firingAlertCount)
                .description("Current number of firing alerts in the operations console")
                .register(registry);
        Gauge.builder("tieringkv_console_process_rss_bytes", this, binder -> readProcessRssBytes())
                .description("Console JVM process resident set size (VmRSS) in bytes (-1 if unavailable)")
                .register(registry);
    }

    /** 采集控制台 JVM 堆内/堆外双账本与进程 VmRSS 快照（零三方依赖，供诊断包导出）。 */
    public static Map<String, Object> captureJvmDualLedger() {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        MemoryUsage nonHeap = mem.getNonHeapMemoryUsage();
        long directUsed = 0L;
        long directCap = 0L;
        long directCount = 0L;
        long mappedUsed = 0L;
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName())) {
                directUsed += Math.max(0L, pool.getMemoryUsed());
                directCap += Math.max(0L, pool.getTotalCapacity());
                directCount += Math.max(0L, pool.getCount());
            } else if ("mapped".equals(pool.getName())) {
                mappedUsed += Math.max(0L, pool.getMemoryUsed());
            }
        }
        List<Map<String, Object>> gcs = new ArrayList<>();
        long gcCountTotal = 0L;
        long gcTimeTotal = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = Math.max(0L, gc.getCollectionCount());
            long t = Math.max(0L, gc.getCollectionTime());
            gcCountTotal += c;
            gcTimeTotal += t;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", gc.getName());
            row.put("collectionCount", c);
            row.put("collectionTimeMs", t);
            gcs.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("heapUsedBytes", Math.max(0L, heap.getUsed()));
        out.put("heapCommittedBytes", Math.max(0L, heap.getCommitted()));
        out.put("heapMaxBytes", heap.getMax());
        out.put("nonHeapUsedBytes", Math.max(0L, nonHeap.getUsed()));
        out.put("directBufferUsedBytes", directUsed);
        out.put("directBufferCapacityBytes", directCap);
        out.put("directBufferCount", directCount);
        out.put("mappedBufferUsedBytes", mappedUsed);
        out.put("gcCountTotal", gcCountTotal);
        out.put("gcTimeMsTotal", gcTimeTotal);
        out.put("gcCollectors", gcs);
        out.put("processRssBytes", readProcessRssBytes());
        out.put("budgetPolicy", "-Xmx + BlockCache + -XX:MaxDirectMemorySize <= 75% container memory limit");
        return out;
    }

    static long readProcessRssBytes() {
        Path status = Path.of("/proc/self/status");
        if (!Files.isReadable(status)) {
            return -1L;
        }
        try {
            for (String line : Files.readAllLines(status, StandardCharsets.UTF_8)) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.substring("VmRSS:".length()).trim().split("\\s+");
                    if (parts.length >= 1) {
                        long kb = Long.parseLong(parts[0]);
                        return kb >= 0L ? kb * 1024L : -1L;
                    }
                }
            }
        } catch (IOException | NumberFormatException | SecurityException ignored) {
            return -1L;
        }
        return -1L;
    }

    /** 活跃告警数带 5s 短缓存与防惊群刷新，避免高频 Prometheus 抓取同步打爆数据库。 */
    private double firingAlertCount() {
        long now = System.nanoTime();
        boolean valid = firingCacheValid.get();
        boolean stale = !valid || (now - lastFiringRefreshNanos.get()) >= FIRING_CACHE_TTL_NANOS;
        if (stale && firingRefreshInProgress.compareAndSet(false, true)) {
            try {
                long count = alertEventRepository.countByStatus(AlertStatus.FIRING);
                cachedFiringAlerts.set(count);
                lastFiringRefreshNanos.set(System.nanoTime());
                firingCacheValid.set(true);
            } catch (RuntimeException ignored) {
                if (!valid) {
                    return Double.NaN;
                }
            } finally {
                firingRefreshInProgress.set(false);
            }
        }
        return cachedFiringAlerts.get();
    }

    /** 告警触发或恢复时立即失效缓存，确保本节点下次抓取看到最新计数。 */
    public void invalidateFiringAlertCache() {
        firingCacheValid.set(false);
    }

    /** 刷新单个在线实例的观测指标（由 MonitorService 周期采集调用）。 */
    public void recordInstanceUp(DbInstance instance, MetricPoint point,
                                 long coldTables, double p99LatencyMs) {
        if (instance == null || instance.getId() == null) {
            return;
        }
        InstanceMetricState state = stateFor(instance);
        state.up.set(1);
        long usedMem = point.getUsedMemory() == null ? 0L : point.getUsedMemory();
        long maxMem = point.getMaxMemory() == null ? 0L : point.getMaxMemory();
        double ratio = maxMem > 0L ? (double) usedMem / maxMem : 0.0d;
        double ops = point.getOpsPerSec() != null ? point.getOpsPerSec()
                : (point.getQps() != null ? point.getQps() : 0.0d);
        long keys = point.getTotalKeys() == null ? 0L : point.getTotalKeys();
        state.memoryUsedBytes.set(usedMem);
        state.memoryRatio.set(ratio);
        state.opsPerSec.set(ops);
        state.keysTotal.set(keys);
        state.coldTables.set(Math.max(0L, coldTables));
        state.p99LatencyMs.set(Math.max(0.0d, p99LatencyMs));
    }

    /** 标记实例不可达（保留历史指标序列但将 up 置 0）。 */
    public void recordInstanceDown(DbInstance instance) {
        if (instance == null || instance.getId() == null) {
            return;
        }
        InstanceMetricState state = stateFor(instance);
        state.up.set(0);
    }

    /** 返回当前注册了 Prometheus 实例指标序列的实例 ID 集合（供 HA 跨副本对账清理）。 */
    public Set<Long> registeredInstanceIds() {
        return Set.copyOf(instanceStates.keySet());
    }

    /** 注销已删除实例的指标序列，防止 Prometheus 高基数与内存泄漏。 */
    public void unregisterInstance(Long instanceId) {
        if (instanceId == null) {
            return;
        }
        InstanceMetricState removed = instanceStates.remove(instanceId);
        if (removed != null) {
            for (Meter.Id meterId : removed.registeredIds) {
                registry.remove(meterId);
            }
        }
    }

    public void recordBackup(String status) {
        Counter.builder("tieringkv_console_backups_total")
                .description("Cumulative logical backup executions by terminal status")
                .tag("status", safeTag(status))
                .register(registry)
                .increment();
    }

    public void recordRestore(String status) {
        Counter.builder("tieringkv_console_restores_total")
                .description("Cumulative logical restore executions by terminal status")
                .tag("status", safeTag(status))
                .register(registry)
                .increment();
    }

    public void recordAudit(String action, boolean success) {
        Counter.builder("tieringkv_console_audit_events_total")
                .description("Cumulative audited control-plane operations by action and outcome")
                .tag("action", safeTag(action))
                .tag("success", Boolean.toString(success))
                .register(registry)
                .increment();
    }

    /** 记录 JWT 用户状态短期缓存访问结果（Wave 4 S5：hit / miss / stale_refresh / bypass / evict）。 */
    public void recordJwtCacheRequest(String result) {
        Counter.builder("tieringkv_console_jwt_cache_requests_total")
                .description("Cumulative JWT auth state short-cache lookups and evictions by result")
                .tag("result", safeTag(result))
                .register(registry)
                .increment();
    }

    /** 注册 JWT 用户状态缓存当前条目数 Gauge。 */
    public void registerJwtCacheSizeGauge(IntSupplier sizeSupplier) {
        if (sizeSupplier == null) {
            return;
        }
        Gauge.builder("tieringkv_console_jwt_cache_size", sizeSupplier, IntSupplier::getAsInt)
                .description("Current number of entries in the JWT auth state short-cache")
                .strongReference(true)
                .register(registry);
    }

    /** 记录 SSE 实时推送生命周期与事件计数（Wave 4 U1-b）。 */
    public void recordSseEvent(String type) {
        Counter.builder("tieringkv_console_sse_events_total")
                .description("Cumulative SSE stream lifecycle and push events by type")
                .tag("type", safeTag(type))
                .register(registry)
                .increment();
    }

    /** 注册当前活跃 SSE 连接数 Gauge。 */
    public void registerSseActiveGauge(IntSupplier activeSupplier) {
        if (activeSupplier == null) {
            return;
        }
        Gauge.builder("tieringkv_console_sse_connections_active", activeSupplier, IntSupplier::getAsInt)
                .description("Current active SSE dashboard stream connections on this replica")
                .strongReference(true)
                .register(registry);
    }

    private InstanceMetricState stateFor(DbInstance instance) {
        Long id = instance.getId();
        String name = instance.getName() == null ? "instance-" + id : instance.getName();
        return instanceStates.compute(id, (key, existing) -> {
            if (existing != null && existing.instanceName.equals(name)) {
                return existing;
            }
            if (existing != null) {
                for (Meter.Id meterId : existing.registeredIds) {
                    registry.remove(meterId);
                }
            }
            InstanceMetricState created = new InstanceMetricState(name);
            String safeInstanceName = safeTag(SensitiveValueRedactor.sanitizeField(name, 48));
            Tags tags = Tags.of("instance_id", String.valueOf(id), "instance_name", safeInstanceName);
            created.registeredIds.add(Gauge.builder("tieringkv_instance_up", created, s -> s.up.get())
                    .description("Whether the managed Tiering-KV instance is reachable (1=UP, 0=DOWN)")
                    .tags(tags).register(registry).getId());
            created.registeredIds.add(Gauge.builder("tieringkv_instance_memory_used_bytes",
                            created, s -> s.memoryUsedBytes.get())
                    .description("Managed instance hot-tier used memory in bytes")
                    .tags(tags).register(registry).getId());
            created.registeredIds.add(Gauge.builder("tieringkv_instance_memory_ratio",
                            created, s -> s.memoryRatio.get())
                    .description("Managed instance hot-tier memory utilization ratio [0..1]")
                    .tags(tags).register(registry).getId());
            created.registeredIds.add(Gauge.builder("tieringkv_instance_ops_per_sec",
                            created, s -> s.opsPerSec.get())
                    .description("Managed instance instantaneous operations per second")
                    .tags(tags).register(registry).getId());
            created.registeredIds.add(Gauge.builder("tieringkv_instance_keys_total",
                            created, s -> s.keysTotal.get())
                    .description("Managed instance total key count")
                    .tags(tags).register(registry).getId());
            created.registeredIds.add(Gauge.builder("tieringkv_instance_cold_tables",
                            created, s -> s.coldTables.get())
                    .description("Managed instance cold-tier SSTable count")
                    .tags(tags).register(registry).getId());
            created.registeredIds.add(Gauge.builder("tieringkv_instance_p99_latency_ms",
                            created, s -> s.p99LatencyMs.get())
                    .description("Managed instance reported P99 command latency in milliseconds")
                    .tags(tags).register(registry).getId());
            return created;
        });
    }

    private static String safeTag(String raw) {
        if (raw == null || raw.isBlank()) {
            return "UNKNOWN";
        }
        return raw.length() > 48 ? raw.substring(0, 48) : raw;
    }

    private static final class InstanceMetricState {
        private final String instanceName;
        private final AtomicInteger up = new AtomicInteger(0);
        private final AtomicLong memoryUsedBytes = new AtomicLong(0L);
        private final AtomicReference<Double> memoryRatio = new AtomicReference<>(0.0d);
        private final AtomicReference<Double> opsPerSec = new AtomicReference<>(0.0d);
        private final AtomicLong keysTotal = new AtomicLong(0L);
        private final AtomicLong coldTables = new AtomicLong(0L);
        private final AtomicReference<Double> p99LatencyMs = new AtomicReference<>(0.0d);
        private final List<Meter.Id> registeredIds = new ArrayList<>();

        private InstanceMetricState(String instanceName) {
            this.instanceName = instanceName;
        }
    }
}
