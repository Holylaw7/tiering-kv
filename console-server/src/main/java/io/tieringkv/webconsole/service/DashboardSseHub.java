package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.ApiKey;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.InstanceStatus;
import io.tieringkv.webconsole.domain.MetricPoint;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.repository.ApiKeyRepository;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.MetricPointRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.UserPrincipal;
import io.tieringkv.webconsole.web.dto.TrendPoint;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 监控与告警 SSE 实时推送中心（Wave 4 U1-b / ADR-0375）：
 * <ul>
 *   <li>单用户与全局连接配额硬限流（超限直接返回 HTTP 429）；</li>
 *   <li>主副本本地采集完成后即时推送；备副本在有订阅者时每 2.5s 轻量游标尾随 DB，零外部中间件；</li>
 *   <li>{@code AtomicBoolean released} 幂等回收锁：20s 心跳或事件写入失败立即清理并归还单用户与全局配额。</li>
 * </ul>
 */
@Service
public class DashboardSseHub {

    private static final Logger log = LoggerFactory.getLogger(DashboardSseHub.class);

    public record ConnectedEvent(String mode, long heartbeatMs, Long instanceId, long firingAlerts) {
    }

    public record MetricsStreamEvent(Long instanceId, Long pointId, TrendPoint trend,
                                     long firingAlerts, String instanceStatus) {
    }

    public record AlertSummaryEvent(long firingAlerts) {
    }

    public record InstanceStatusEvent(Long instanceId, String status) {
    }

    private final ConsoleProperties properties;
    private final MetricPointRepository metricPointRepository;
    private final DbInstanceRepository instanceRepository;
    private final AlertService alertService;
    private final Function<Long, SseEmitter> emitterFactory;

    private final ConcurrentHashMap<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicInteger> userConnections = new ConcurrentHashMap<>();
    private final AtomicInteger globalConnections = new AtomicInteger(0);
    private volatile ConsoleMetricsBinder metricsBinder;
    private volatile UserRepository userRepository;
    private volatile ApiKeyRepository apiKeyRepository;

    @Autowired
    public DashboardSseHub(ConsoleProperties properties,
                           MetricPointRepository metricPointRepository,
                           DbInstanceRepository instanceRepository,
                           AlertService alertService) {
        this(properties, metricPointRepository, instanceRepository, alertService, SseEmitter::new);
    }

    DashboardSseHub(ConsoleProperties properties,
                    MetricPointRepository metricPointRepository,
                    DbInstanceRepository instanceRepository,
                    AlertService alertService,
                    Function<Long, SseEmitter> emitterFactory) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.metricPointRepository = metricPointRepository;
        this.instanceRepository = instanceRepository;
        this.alertService = alertService;
        this.emitterFactory = Objects.requireNonNull(emitterFactory, "emitterFactory");
    }

    @Autowired(required = false)
    void setMetricsBinder(ConsoleMetricsBinder metricsBinder) {
        this.metricsBinder = metricsBinder;
        if (metricsBinder != null) {
            metricsBinder.registerSseActiveGauge(this::activeConnectionCount);
        }
    }

    @Autowired(required = false)
    void setUserRepository(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Autowired(required = false)
    void setApiKeyRepository(ApiKeyRepository apiKeyRepository) {
        this.apiKeyRepository = apiKeyRepository;
    }

    /** 为已认证用户建立仪表盘 SSE 订阅，超配额时立即抛出 429 异常。 */
    public SseEmitter subscribe(Long userId, Long instanceId) {
        return subscribe(userId, instanceId, -1L, UserPrincipal.AuthMethod.JWT, null);
    }

    /** 为已认证用户建立带 {@code tokenVersion} 绑定的仪表盘 SSE 订阅（v6.5.2 P1-17）。 */
    public SseEmitter subscribe(Long userId, Long instanceId, long tokenVersion) {
        return subscribe(userId, instanceId, tokenVersion, UserPrincipal.AuthMethod.JWT, null);
    }

    /** 为已认证用户或 API Key 建立仪表盘 SSE 订阅（v7.3.3 M4-P2-07 区分认证方式与 apiKeyId）。 */
    public SseEmitter subscribe(Long userId,
                                Long instanceId,
                                long tokenVersion,
                                UserPrincipal.AuthMethod authMethod,
                                Long apiKeyId) {
        ConsoleProperties.Stream cfg = streamConfig();
        if (!cfg.isEnabled()) {
            throw BusinessException.serviceUnavailable("实时推送流已关闭，请使用轮询模式");
        }
        if (userId == null) {
            throw BusinessException.unauthorized("未认证用户无法建立实时推送流");
        }
        acquireQuota(userId, cfg);

        SseEmitter emitter = emitterFactory.apply(Math.max(10_000L, cfg.getEmitterTimeoutMs()));
        String subId = UUID.randomUUID().toString();
        long initialAlerts = safeFiringCount();
        long initialPointId = latestPointIdQuietly(instanceId);
        String initialStatus = latestInstanceStatusQuietly(instanceId);

        UserPrincipal.AuthMethod effectiveMethod = authMethod == null ? UserPrincipal.AuthMethod.JWT : authMethod;
        Subscription sub = new Subscription(
                subId, userId, tokenVersion, effectiveMethod, apiKeyId,
                instanceId, emitter, initialPointId, initialAlerts, initialStatus);
        subscriptions.put(subId, sub);

        emitter.onCompletion(() -> release(sub, "completed"));
        emitter.onTimeout(() -> {
            release(sub, "timeout");
            safeComplete(emitter);
        });
        emitter.onError(ex -> release(sub, "error"));

        recordMetric("connected");
        sendEvent(sub, "connected",
                new ConnectedEvent("sse", cfg.getHeartbeatIntervalMs(), instanceId, initialAlerts),
                "connected");
        return emitter;
    }

    /**
     * 立即断开指定用户在本副本上的全部活跃 SSE 长连接（v6.5.2 P1-17）：
     * 用于登出、改密、重置口令、禁用、变更角色与删号场景。
     */
    public int disconnectUser(Long userId, String reason) {
        if (userId == null || subscriptions.isEmpty()) {
            return 0;
        }
        int closed = 0;
        String safeReason = (reason == null || reason.isBlank()) ? "revoked" : reason;
        for (Subscription sub : List.copyOf(subscriptions.values())) {
            if (!sub.released.get() && userId.equals(sub.userId)) {
                release(sub, safeReason);
                safeComplete(sub.emitter);
                closed++;
            }
        }
        return closed;
    }

    /** 若当前处于事务内则在事务提交后断开目标用户 SSE 连接，否则立即执行。 */
    public void disconnectUserAfterCommit(Long userId, String reason) {
        if (userId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    disconnectUser(userId, reason);
                }
            });
        } else {
            disconnectUser(userId, reason);
        }
    }

    /** v7.3.3 M4-P2-07：立即断开指定已吊销 API Key 在本副本上的全部活跃 SSE 长连接。 */
    public int disconnectApiKey(Long apiKeyId, String reason) {
        if (apiKeyId == null || subscriptions.isEmpty()) {
            return 0;
        }
        int closed = 0;
        String safeReason = (reason == null || reason.isBlank()) ? "api_key_revoked" : reason;
        for (Subscription sub : List.copyOf(subscriptions.values())) {
            if (!sub.released.get()
                    && sub.authMethod == UserPrincipal.AuthMethod.API_KEY
                    && apiKeyId.equals(sub.apiKeyId)) {
                release(sub, safeReason);
                safeComplete(sub.emitter);
                closed++;
            }
        }
        return closed;
    }

    /** 事务提交后立即断开指定已吊销 API Key 的活跃 SSE 连接（M4-P2-07）。 */
    public void disconnectApiKeyAfterCommit(Long apiKeyId, String reason) {
        if (apiKeyId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    disconnectApiKey(apiKeyId, reason);
                }
            });
        } else {
            disconnectApiKey(apiKeyId, reason);
        }
    }

    /** 主副本采集完成新指标后即时向匹配订阅者推送（并推进游标，防止随后 DB 尾随重复推送）。 */
    public void publishLocalSample(DbInstance instance, MetricPoint point) {
        if (instance == null || instance.getId() == null || point == null || subscriptions.isEmpty()) {
            return;
        }
        Long instanceId = instance.getId();
        Long pointId = point.getId();
        TrendPoint trend = MetricService.toTrendPoint(point);
        long firing = safeFiringCount();
        String status = instance.getStatus() == null ? InstanceStatus.UP.name() : instance.getStatus().name();

        for (Subscription sub : subscriptions.values()) {
            if (sub.released.get()) {
                continue;
            }
            if (Objects.equals(sub.instanceId, instanceId)) {
                boolean shouldPush = pointId == null || sub.advancePointId(pointId);
                if (shouldPush) {
                    sub.lastFiringAlerts.set(firing);
                    sub.lastInstanceStatus.set(status);
                    sendEvent(sub, "metrics",
                            new MetricsStreamEvent(instanceId, pointId, trend, firing, status),
                            "metrics_local");
                }
            } else if (sub.updateFiringAlerts(firing)) {
                sendEvent(sub, "alert_summary", new AlertSummaryEvent(firing), "alert_summary");
            }
        }
    }

    /** 主副本探测到实例离线时即时推送实例状态跃迁。 */
    public void publishInstanceStatus(Long instanceId, InstanceStatus status) {
        if (instanceId == null || status == null || subscriptions.isEmpty()) {
            return;
        }
        String statusName = status.name();
        for (Subscription sub : subscriptions.values()) {
            if (sub.released.get() || !Objects.equals(sub.instanceId, instanceId)) {
                continue;
            }
            if (sub.updateInstanceStatus(statusName)) {
                sendEvent(sub, "instance_status",
                        new InstanceStatusEvent(instanceId, statusName),
                        "instance_status");
            }
        }
    }

    /**
     * HA 备副本轻量 DB 游标尾随（Wave 4 U1-b）：
     * 无活跃订阅时直接返回（零 DB 查询）；有订阅时以单次批量查询追平主副本写入的最新指标点与告警状态。
     */
    @Scheduled(fixedDelayString = "${console.stream.standby-poll-interval-ms:2500}",
            initialDelayString = "${console.stream.standby-poll-interval-ms:2500}")
    public void pollDatabaseUpdates() {
        if (!streamConfig().isEnabled() || subscriptions.isEmpty()) {
            return;
        }
        Set<Long> watchedInstanceIds = new HashSet<>();
        for (Subscription sub : subscriptions.values()) {
            if (!sub.released.get() && sub.instanceId != null) {
                watchedInstanceIds.add(sub.instanceId);
            }
        }

        Map<Long, MetricPoint> latestPoints = new HashMap<>();
        if (!watchedInstanceIds.isEmpty() && metricPointRepository != null) {
            try {
                for (MetricPoint point : metricPointRepository.findLatestByInstanceIds(watchedInstanceIds)) {
                    latestPoints.put(point.getInstanceId(), point);
                }
            } catch (RuntimeException ex) {
                log.debug("SSE 游标尾随读取最新指标失败：{}", ex.getMessage());
            }
        }

        Map<Long, String> latestStatuses = new HashMap<>();
        if (!watchedInstanceIds.isEmpty() && instanceRepository != null) {
            try {
                for (DbInstance inst : instanceRepository.findAllById(watchedInstanceIds)) {
                    if (inst.getId() != null && inst.getStatus() != null) {
                        latestStatuses.put(inst.getId(), inst.getStatus().name());
                    }
                }
            } catch (RuntimeException ex) {
                log.debug("SSE 游标尾随读取实例状态失败：{}", ex.getMessage());
            }
        }

        long firing = safeFiringCount();

        for (Subscription sub : subscriptions.values()) {
            if (sub.released.get()) {
                continue;
            }
            boolean pushedMetrics = false;
            if (sub.instanceId != null) {
                MetricPoint latest = latestPoints.get(sub.instanceId);
                String status = latestStatuses.get(sub.instanceId);
                if (latest != null && latest.getId() != null && sub.advancePointId(latest.getId())) {
                    sub.lastFiringAlerts.set(firing);
                    if (status != null) {
                        sub.lastInstanceStatus.set(status);
                    }
                    sendEvent(sub, "metrics",
                            new MetricsStreamEvent(
                                    sub.instanceId, latest.getId(), MetricService.toTrendPoint(latest),
                                    firing, status),
                            "metrics_tail");
                    pushedMetrics = true;
                } else if (status != null && sub.updateInstanceStatus(status)) {
                    sendEvent(sub, "instance_status",
                            new InstanceStatusEvent(sub.instanceId, status),
                            "instance_status");
                }
            }
            if (!pushedMetrics && !sub.released.get() && sub.updateFiringAlerts(firing)) {
                sendEvent(sub, "alert_summary", new AlertSummaryEvent(firing), "alert_summary");
            }
        }
    }

    /**
     * 20s SSE 心跳保活与死连接回收红线：
     * 向全部订阅者发送 {@code : ping} 注释帧；任何写入异常立即清理 {@link SseEmitter} 并释放单用户与全局配额。
     */
    @Scheduled(fixedDelayString = "${console.stream.heartbeat-interval-ms:20000}",
            initialDelayString = "${console.stream.heartbeat-interval-ms:20000}")
    public void sendHeartbeats() {
        if (subscriptions.isEmpty()) {
            return;
        }
        List<Subscription> snapshot = List.copyOf(subscriptions.values());
        Map<Long, User> liveUsers = loadActiveUsersQuietly(snapshot);
        Map<Long, ApiKey> liveApiKeys = loadActiveApiKeysQuietly(snapshot);
        for (Subscription sub : snapshot) {
            if (sub.released.get()) {
                continue;
            }
            if (isRevoked(sub, liveUsers, liveApiKeys)) {
                log.debug("SSE 订阅会话已吊销或禁用，立即断开 userId={} authMethod={} apiKeyId={}",
                        sub.userId, sub.authMethod, sub.apiKeyId);
                release(sub, "revoked");
                safeComplete(sub.emitter);
                continue;
            }
            try {
                synchronized (sub.sendLock) {
                    if (sub.released.get()) {
                        continue;
                    }
                    sub.emitter.send(SseEmitter.event().comment("ping"));
                }
                recordMetric("heartbeat");
            } catch (IOException | RuntimeException ex) {
                log.debug("SSE 心跳写入失败，立即回收连接与配额 userId={} err={}", sub.userId, ex.getMessage());
                release(sub, "heartbeat_error");
                safeCompleteWithError(sub.emitter, ex);
            }
        }
    }

    private Map<Long, User> loadActiveUsersQuietly(List<Subscription> snapshot) {
        UserRepository repo = this.userRepository;
        if (repo == null) {
            return null;
        }
        Set<Long> userIds = new HashSet<>();
        for (Subscription sub : snapshot) {
            if (!sub.released.get() && sub.userId != null) {
                userIds.add(sub.userId);
            }
        }
        if (userIds.isEmpty()) {
            return null;
        }
        try {
            Map<Long, User> map = new HashMap<>();
            for (User u : repo.findAllById(userIds)) {
                if (u != null && u.getId() != null) {
                    map.put(u.getId(), u);
                }
            }
            return map;
        } catch (RuntimeException ex) {
            log.debug("SSE 心跳校验用户状态失败，保留连接等待下轮复核：{}", ex.getMessage());
            return null;
        }
    }

    private Map<Long, ApiKey> loadActiveApiKeysQuietly(List<Subscription> snapshot) {
        ApiKeyRepository repo = this.apiKeyRepository;
        if (repo == null) {
            return null;
        }
        Set<Long> keyIds = new HashSet<>();
        for (Subscription sub : snapshot) {
            if (!sub.released.get()
                    && sub.authMethod == UserPrincipal.AuthMethod.API_KEY
                    && sub.apiKeyId != null) {
                keyIds.add(sub.apiKeyId);
            }
        }
        if (keyIds.isEmpty()) {
            return null;
        }
        try {
            Map<Long, ApiKey> map = new HashMap<>();
            for (ApiKey k : repo.findAllById(keyIds)) {
                if (k != null && k.getId() != null) {
                    map.put(k.getId(), k);
                }
            }
            return map;
        } catch (RuntimeException ex) {
            log.debug("SSE 心跳校验 API Key 状态失败，保留连接等待下轮复核：{}", ex.getMessage());
            return null;
        }
    }

    private static boolean isRevoked(Subscription sub,
                                     Map<Long, User> liveUsers,
                                     Map<Long, ApiKey> liveApiKeys) {
        if (liveUsers == null) {
            return false;
        }
        User dbUser = liveUsers.get(sub.userId);
        if (dbUser == null || dbUser.getStatus() != 1) {
            return true;
        }
        if (sub.authMethod == UserPrincipal.AuthMethod.API_KEY) {
            // v7.3.3 M4-P2-07：API Key 订阅跳过 JWT tokenVersion 哨兵校验（避免属主改密/登出误踢有效 Key），
            // 改为核验 API Key 自身活跃状态、有效期与属主角色是否仍满足 Scope 门槛
            if (liveApiKeys == null || sub.apiKeyId == null) {
                return false;
            }
            ApiKey dbKey = liveApiKeys.get(sub.apiKeyId);
            if (dbKey == null || dbKey.getStatus() != ApiKey.STATUS_ACTIVE) {
                return true;
            }
            if (dbKey.getExpiresAt() != null && !dbKey.getExpiresAt().isAfter(LocalDateTime.now())) {
                return true;
            }
            for (ApiKeyScope scope : ApiKeyScope.parseCsv(dbKey.getScopes())) {
                if (!scope.isAllowedForRole(dbUser.getRole())) {
                    return true;
                }
            }
            return false;
        }
        return sub.tokenVersion >= 0L && dbUser.getTokenVersion() != sub.tokenVersion;
    }

    @PreDestroy
    public void shutdown() {
        for (Subscription sub : List.copyOf(subscriptions.values())) {
            release(sub, "shutdown");
            safeComplete(sub.emitter);
        }
    }

    public int activeConnectionCount() {
        return globalConnections.get();
    }

    public int userConnectionCount(Long userId) {
        if (userId == null) {
            return 0;
        }
        AtomicInteger count = userConnections.get(userId);
        return count == null ? 0 : count.get();
    }

    private void sendEvent(Subscription sub, String eventName, Object payload, String metricType) {
        try {
            synchronized (sub.sendLock) {
                if (sub.released.get()) {
                    return;
                }
                sub.emitter.send(SseEmitter.event()
                        .name(eventName)
                        .data(payload, MediaType.APPLICATION_JSON));
            }
            recordMetric(metricType);
        } catch (IOException | RuntimeException ex) {
            log.debug("SSE 事件写入失败，立即回收连接 userId={} event={} err={}",
                    sub.userId, eventName, ex.getMessage());
            release(sub, "send_error");
            safeCompleteWithError(sub.emitter, ex);
        }
    }

    private void acquireQuota(Long userId, ConsoleProperties.Stream cfg) {
        int maxGlobal = Math.max(1, cfg.getMaxGlobalConnections());
        while (true) {
            int current = globalConnections.get();
            if (current >= maxGlobal) {
                recordMetric("rejected_global");
                throw BusinessException.tooManyRequests("全局实时推送连接数已达上限，请稍后重试");
            }
            if (globalConnections.compareAndSet(current, current + 1)) {
                break;
            }
        }

        int maxPerUser = Math.max(1, cfg.getMaxConnectionsPerUser());
        AtomicBoolean userAllowed = new AtomicBoolean(false);
        userConnections.compute(userId, (k, existing) -> {
            AtomicInteger counter = existing == null ? new AtomicInteger(0) : existing;
            if (counter.get() < maxPerUser) {
                counter.incrementAndGet();
                userAllowed.set(true);
            }
            return counter;
        });
        if (!userAllowed.get()) {
            globalConnections.decrementAndGet();
            recordMetric("rejected_user");
            throw BusinessException.tooManyRequests("当前账号实时推送连接数已达上限，请关闭多余标签页后重试");
        }
    }

    private void release(Subscription sub, String reason) {
        if (!sub.released.compareAndSet(false, true)) {
            return;
        }
        subscriptions.remove(sub.id);
        globalConnections.decrementAndGet();
        userConnections.computeIfPresent(sub.userId, (k, counter) ->
                counter.decrementAndGet() <= 0 ? null : counter);
        recordMetric(reason);
    }

    private long safeFiringCount() {
        if (alertService == null) {
            return 0L;
        }
        try {
            return alertService.firingCount();
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    private long latestPointIdQuietly(Long instanceId) {
        if (instanceId == null || metricPointRepository == null) {
            return -1L;
        }
        try {
            return metricPointRepository.findFirstByInstanceIdOrderByCollectedAtDesc(instanceId)
                    .map(MetricPoint::getId)
                    .orElse(-1L);
        } catch (RuntimeException ex) {
            return -1L;
        }
    }

    private String latestInstanceStatusQuietly(Long instanceId) {
        if (instanceId == null || instanceRepository == null) {
            return null;
        }
        try {
            return instanceRepository.findById(instanceId)
                    .map(inst -> inst.getStatus() == null ? null : inst.getStatus().name())
                    .orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private ConsoleProperties.Stream streamConfig() {
        ConsoleProperties.Stream stream = properties.getStream();
        return stream == null ? new ConsoleProperties.Stream() : stream;
    }

    private void recordMetric(String type) {
        ConsoleMetricsBinder binder = this.metricsBinder;
        if (binder != null) {
            binder.recordSseEvent(type);
        }
    }

    private static void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // 连接已关闭时忽略
        }
    }

    private static void safeCompleteWithError(SseEmitter emitter, Throwable ex) {
        try {
            emitter.completeWithError(ex);
        } catch (RuntimeException ignored) {
            // 连接已关闭时忽略
        }
    }

    private static final class Subscription {
        private final String id;
        private final Long userId;
        private final long tokenVersion;
        private final UserPrincipal.AuthMethod authMethod;
        private final Long apiKeyId;
        private final Long instanceId;
        private final SseEmitter emitter;
        private final Object sendLock = new Object();
        private final AtomicBoolean released = new AtomicBoolean(false);
        private final AtomicLong lastPointId;
        private final AtomicLong lastFiringAlerts;
        private final AtomicReference<String> lastInstanceStatus;

        private Subscription(String id, Long userId, long tokenVersion,
                             UserPrincipal.AuthMethod authMethod, Long apiKeyId,
                             Long instanceId, SseEmitter emitter,
                             long initialPointId, long initialFiringAlerts, String initialStatus) {
            this.id = id;
            this.userId = userId;
            this.tokenVersion = tokenVersion;
            this.authMethod = authMethod == null ? UserPrincipal.AuthMethod.JWT : authMethod;
            this.apiKeyId = apiKeyId;
            this.instanceId = instanceId;
            this.emitter = emitter;
            this.lastPointId = new AtomicLong(initialPointId);
            this.lastFiringAlerts = new AtomicLong(initialFiringAlerts);
            this.lastInstanceStatus = new AtomicReference<>(initialStatus);
        }

        private boolean advancePointId(long newPointId) {
            while (true) {
                long prev = lastPointId.get();
                if (newPointId <= prev) {
                    return false;
                }
                if (lastPointId.compareAndSet(prev, newPointId)) {
                    return true;
                }
            }
        }

        private boolean updateFiringAlerts(long firing) {
            long prev = lastFiringAlerts.getAndSet(firing);
            return prev != firing;
        }

        private boolean updateInstanceStatus(String status) {
            String prev = lastInstanceStatus.getAndSet(status);
            return !Objects.equals(prev, status);
        }
    }
}
