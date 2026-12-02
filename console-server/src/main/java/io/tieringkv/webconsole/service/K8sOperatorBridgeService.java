package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.K8sFederationTarget;
import io.tieringkv.webconsole.repository.K8sFederationTargetRepository;
import io.tieringkv.webconsole.security.InstanceCredentialCipher;
import io.tieringkv.webconsole.security.K8sEndpointGuard;
import io.tieringkv.webconsole.security.PinnedK8sHttpClient;
import io.tieringkv.webconsole.security.UserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sBackupTriggerResult;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sClusterListView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sClusterSummary;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sScaleRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetCreateRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetStatusView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetTestResult;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetUpdateRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sUpgradeRequest;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Kubernetes Operator 零依赖桥接与多集群联邦服务（v6.2.0 C2 + Wave 4 U2，ADR-0380）：
 * <ul>
 *   <li>严格使用纯 JDK 21 {@link HttpClient} + Jackson 3，零 Fabric8 / Jackson 2 传递依赖；</li>
 *   <li>方案 A（DB 为权威源）：当数据库 {@code k8s_federation_target} 为空且 {@code CONSOLE_K8S_ENABLED=true} 时，
 *       自动暴露只读环境变量目标 {@code default} 保证零迁移兼容；一旦 DB 录入目标即以 DB 为唯一权威清单；</li>
 *   <li>凭据经 {@link InstanceCredentialCipher}（AES-256-GCM）加密存储，全链路零明文 Token 泄露；</li>
 *   <li>全部 DB 目标走 {@link K8sEndpointGuard}（硬拦截云元数据与环回、默认放行 VPC 私网、双阶段防 DNS Rebinding）
 *       及 {@link K8sTargetClientCache}（{@code Redirect.NEVER}、更新/禁用/删除即刻驱逐）；</li>
 *   <li>聚合列表通过独立有界线程池并发扇出，单目标超时（默认 4s）或 401/5xx 局部降级为 {@code reachable=false}，绝不拖垮健康集群。</li>
 * </ul>
 */
@Service
public class K8sOperatorBridgeService {

    public static final String DEFAULT_TARGET_KEY = "default";
    public static final String SOURCE_ENV = "ENV";
    public static final String SOURCE_DB = "DB";

    private static final String CRD_GROUP = "tieringkv.io";
    private static final String CRD_VERSION = "v1";
    private static final String CRD_PLURAL = "tieringkvclusters";
    private static final String BACKUP_ANNOTATION = "tieringkv.io/backup-request-id";
    private static final Pattern K8S_NAME_PATTERN = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");
    private static final AtomicInteger FANOUT_THREAD_SEQ = new AtomicInteger(1);

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final K8sFederationTargetRepository targetRepository;
    private final InstanceCredentialCipher credentialCipher;
    private final K8sEndpointGuard endpointGuard;
    private final K8sTargetClientCache clientCache;
    private final ExecutorService fanoutExecutor;

    @Autowired
    public K8sOperatorBridgeService(ConsoleProperties properties,
                                    ObjectMapper objectMapper,
                                    AuditService auditService,
                                    K8sFederationTargetRepository targetRepository,
                                    InstanceCredentialCipher credentialCipher,
                                    K8sEndpointGuard endpointGuard,
                                    K8sTargetClientCache clientCache) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
        this.targetRepository = targetRepository;
        this.credentialCipher = credentialCipher == null
                ? new InstanceCredentialCipher((String) null) : credentialCipher;
        this.endpointGuard = endpointGuard == null ? new K8sEndpointGuard(properties) : endpointGuard;
        this.clientCache = clientCache == null ? new K8sTargetClientCache() : clientCache;
        this.fanoutExecutor = new ThreadPoolExecutor(
                2, 8, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32),
                runnable -> {
                    Thread t = new Thread(runnable, "k8s-federation-fanout-" + FANOUT_THREAD_SEQ.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** 兼容单集群单测构造（无 DB 仓储，纯环境变量 default 桥接模式）。 */
    public K8sOperatorBridgeService(ConsoleProperties properties,
                                    ObjectMapper objectMapper,
                                    AuditService auditService) {
        this(properties, objectMapper, auditService, null,
                new InstanceCredentialCipher((String) null),
                new K8sEndpointGuard(properties),
                new K8sTargetClientCache());
    }

    @PreDestroy
    public void shutdown() {
        fanoutExecutor.shutdownNow();
        clientCache.closeAll();
    }

    // ==================== 联邦目标管理（CRUD + 连通性探测） ====================

    public List<K8sTargetView> listTargets() {
        List<K8sFederationTarget> dbTargets = loadDbTargets();
        if (!dbTargets.isEmpty()) {
            return dbTargets.stream().map(this::toTargetView).toList();
        }
        ConsoleProperties.Kubernetes cfg = properties.getKubernetes();
        if (cfg.isEnabled()) {
            return List.of(envDefaultTargetView(cfg));
        }
        return List.of();
    }

    @Transactional
    public K8sTargetView createTarget(K8sTargetCreateRequest request) {
        requireRepository();
        String key = validateTargetKey(request.targetKey(), true);
        if (targetRepository.existsByTargetKey(key)) {
            throw BusinessException.badRequest("Kubernetes 联邦目标标识已存在：" + key);
        }
        String normalizedApi = endpointGuard.validateForRegistration(request.apiServer());
        String namespace = validateName(request.namespace(), "命名空间");
        String token = request.bearerToken() == null ? "" : request.bearerToken().trim();
        if (token.isEmpty()) {
            throw BusinessException.badRequest("ServiceAccount Bearer Token 不能为空");
        }
        String caPem = normalizeOptionalPem(request.caCertPem());
        K8sTargetClientCache.validateCaCertPem(caPem);

        K8sFederationTarget entity = new K8sFederationTarget();
        entity.setTargetKey(key);
        entity.setDisplayName(request.displayName().trim());
        entity.setRegion(normalizeOptionalText(request.region()));
        entity.setEnvironment(normalizeEnvironment(request.environment()));
        entity.setApiServer(normalizedApi);
        entity.setNamespace(namespace);
        entity.setEncryptedToken(credentialCipher.encrypt(token));
        entity.setCaCertPem(caPem);
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setCreatedBy(currentOperator());

        K8sFederationTarget saved = targetRepository.save(entity);
        auditService.record("K8S_TARGET_CREATE", key,
                "apiServer=" + normalizedApi + ", namespace=" + namespace + ", env=" + saved.getEnvironment()
                        + ", enabled=" + saved.isEnabled(), true);
        return toTargetView(saved);
    }

    @Transactional
    public K8sTargetView updateTarget(String targetKey, K8sTargetUpdateRequest request) {
        requireRepository();
        String key = validateTargetKey(targetKey, false);
        if (DEFAULT_TARGET_KEY.equals(key)) {
            throw BusinessException.badRequest("只读环境变量目标 default 不可编辑，请新增数据库联邦目标接管");
        }
        K8sFederationTarget entity = targetRepository.findByTargetKey(key)
                .orElseThrow(() -> BusinessException.notFound("Kubernetes 联邦目标不存在：" + key));

        String normalizedApi = endpointGuard.validateForRegistration(request.apiServer());
        String namespace = validateName(request.namespace(), "命名空间");

        entity.setDisplayName(request.displayName().trim());
        entity.setRegion(normalizeOptionalText(request.region()));
        entity.setEnvironment(normalizeEnvironment(request.environment()));
        entity.setApiServer(normalizedApi);
        entity.setNamespace(namespace);

        boolean tokenRotated = false;
        if (request.bearerToken() != null && !request.bearerToken().isBlank()) {
            entity.setEncryptedToken(credentialCipher.encrypt(request.bearerToken().trim()));
            tokenRotated = true;
        }
        if (Boolean.TRUE.equals(request.clearCaCert())) {
            entity.setCaCertPem(null);
        } else if (request.caCertPem() != null && !request.caCertPem().isBlank()) {
            String caPem = normalizeOptionalPem(request.caCertPem());
            K8sTargetClientCache.validateCaCertPem(caPem);
            entity.setCaCertPem(caPem);
        }
        if (request.enabled() != null) {
            entity.setEnabled(request.enabled());
        }

        K8sFederationTarget saved = targetRepository.save(entity);
        // 事务提交后再非阻塞驱逐旧 HttpClient/SSLContext 缓存，避免持 DB 连接等待飞行中请求（v6.5.2 P1-21）
        runAfterCommit(() -> clientCache.evict(key));
        auditService.record("K8S_TARGET_UPDATE", key,
                "apiServer=" + normalizedApi + ", namespace=" + namespace + ", enabled=" + saved.isEnabled()
                        + ", tokenRotated=" + tokenRotated, true);
        return toTargetView(saved);
    }

    @Transactional
    public void deleteTarget(String targetKey) {
        requireRepository();
        String key = validateTargetKey(targetKey, false);
        if (DEFAULT_TARGET_KEY.equals(key)) {
            throw BusinessException.badRequest("只读环境变量目标 default 不可删除");
        }
        K8sFederationTarget entity = targetRepository.findByTargetKey(key)
                .orElseThrow(() -> BusinessException.notFound("Kubernetes 联邦目标不存在：" + key));
        targetRepository.delete(entity);
        runAfterCommit(() -> clientCache.evict(key));
        auditService.record("K8S_TARGET_DELETE", key, "deleted target " + entity.getDisplayName(), true);
    }

    public K8sTargetTestResult testTarget(String targetKey) {
        ResolvedTarget target = resolveTargetForTest(targetKey);
        long startNanos = System.nanoTime();
        String secretToken = null;
        try {
            InetAddress pinnedAddress = null;
            if (target.dbBacked()) {
                List<InetAddress> resolved = endpointGuard.verifyForRequest(target.apiServer());
                pinnedAddress = resolved.isEmpty() ? null : resolved.get(0);
            }
            secretToken = target.resolveBearerToken();
            if (secretToken == null || secretToken.isBlank()) {
                long elapsed = nanosToMillis(System.nanoTime() - startNanos);
                return new K8sTargetTestResult(target.targetKey(), target.displayName(),
                        false, elapsed, 0, null, "缺少可用的 Kubernetes Bearer 令牌");
            }
            int timeoutMs = Math.max(1000, properties.getKubernetes().getFanoutTimeoutMs());
            HttpCallOutcome outcome = executeJsonRequest(target, pinnedAddress, secretToken, "GET",
                    collectionUrl(target), null, timeoutMs);
            long elapsed = nanosToMillis(System.nanoTime() - startNanos);
            int code = outcome.statusCode();
            if (code >= 200 && code < 300) {
                JsonNode root = objectMapper.readTree(outcome.body());
                JsonNode items = root.path("items");
                int count = items.isArray() ? items.size() : 0;
                return new K8sTargetTestResult(target.targetKey(), target.displayName(),
                        true, elapsed, count, code, null);
            }
            String err = formatHttpError(code, outcome.body(), secretToken);
            return new K8sTargetTestResult(target.targetKey(), target.displayName(),
                    false, elapsed, 0, code, err);
        } catch (Exception ex) {
            long elapsed = nanosToMillis(System.nanoTime() - startNanos);
            return new K8sTargetTestResult(target.targetKey(), target.displayName(),
                    false, elapsed, 0, null, sanitizeError(ex.getMessage(), secretToken));
        }
    }

    // ==================== 多集群聚合列表（有界并发扇出 + 局部故障隔离） ====================

    public K8sClusterListView listClusters() {
        return listClusters(null);
    }

    public K8sClusterListView listClusters(String filterTargetKey) {
        List<K8sFederationTarget> dbTargets = loadDbTargets();
        if (dbTargets.isEmpty()) {
            return listFromEnvDefault(filterTargetKey);
        }
        List<ResolvedTarget> activeTargets = new ArrayList<>();
        if (filterTargetKey != null && !filterTargetKey.isBlank()) {
            String key = validateTargetKey(filterTargetKey, false);
            K8sFederationTarget match = dbTargets.stream()
                    .filter(t -> t.getTargetKey().equals(key))
                    .findFirst()
                    .orElseThrow(() -> BusinessException.notFound("Kubernetes 联邦目标不存在：" + key));
            if (!match.isEnabled()) {
                throw BusinessException.badRequest("Kubernetes 联邦目标已禁用：" + key);
            }
            activeTargets.add(fromEntity(match));
        } else {
            for (K8sFederationTarget entity : dbTargets) {
                if (entity.isEnabled()) {
                    activeTargets.add(fromEntity(entity));
                }
            }
        }
        if (activeTargets.isEmpty()) {
            return new K8sClusterListView(false, null, null,
                    "已配置 Kubernetes 联邦目标但均处于禁用状态，请至少启用一个目标",
                    List.of(), List.of());
        }
        return fanoutListClusters(activeTargets);
    }

    // ==================== CR 运维变更（兼容旧路由 Fail-Closed + 指定 targetKey 无冲突路由） ====================

    public K8sClusterSummary scaleCluster(String name, K8sScaleRequest request) {
        return scaleCluster(null, name, request);
    }

    public K8sClusterSummary scaleCluster(String targetKey, String name, K8sScaleRequest request) {
        ResolvedTarget target = resolveTargetForMutation(targetKey);
        String token = requireBearerToken(target);
        String validName = validateName(name, "集群资源名称");
        Map<String, Object> specPatch = new LinkedHashMap<>();
        if (request.storageReplicas() != null) {
            specPatch.put("storageReplicas", request.storageReplicas());
        }
        if (request.gatewayReplicas() != null) {
            specPatch.put("gatewayReplicas", request.gatewayReplicas());
        }
        if (request.metadataReplicas() != null) {
            specPatch.put("metadataReplicas", request.metadataReplicas());
        }
        if (specPatch.isEmpty()) {
            throw BusinessException.badRequest("请至少指定一项需要调整的副本数（storage / gateway / metadata）");
        }
        InetAddress pinnedAddress = null;
        if (target.dbBacked()) {
            List<InetAddress> resolved = endpointGuard.verifyForRequest(target.apiServer());
            pinnedAddress = resolved.isEmpty() ? null : resolved.get(0);
        }
        Map<String, Object> patch = Map.of("spec", specPatch);
        JsonNode updated = sendJsonOrThrow(target, pinnedAddress, token, "PATCH", resourceUrl(target, validName), patch);
        auditService.record("K8S_CLUSTER_SCALE", auditResourceName(target, validName), specPatch.toString(), true);
        return parseCluster(updated, target);
    }

    public K8sClusterSummary upgradeCluster(String name, K8sUpgradeRequest request) {
        return upgradeCluster(null, name, request);
    }

    public K8sClusterSummary upgradeCluster(String targetKey, String name, K8sUpgradeRequest request) {
        ResolvedTarget target = resolveTargetForMutation(targetKey);
        String token = requireBearerToken(target);
        String validName = validateName(name, "集群资源名称");
        String image = request.image().trim();
        if (image.chars().anyMatch(ch -> Character.isWhitespace(ch) || ch < 32)) {
            throw BusinessException.badRequest("目标镜像地址包含非法空白或控制字符");
        }
        InetAddress pinnedAddress = null;
        if (target.dbBacked()) {
            List<InetAddress> resolved = endpointGuard.verifyForRequest(target.apiServer());
            pinnedAddress = resolved.isEmpty() ? null : resolved.get(0);
        }
        Map<String, Object> patch = Map.of("spec", Map.of("image", image));
        JsonNode updated = sendJsonOrThrow(target, pinnedAddress, token, "PATCH", resourceUrl(target, validName), patch);
        auditService.record("K8S_CLUSTER_UPGRADE", auditResourceName(target, validName), "image=" + image, true);
        return parseCluster(updated, target);
    }

    public K8sBackupTriggerResult triggerBackup(String name) {
        return triggerBackup(null, name);
    }

    public K8sBackupTriggerResult triggerBackup(String targetKey, String name) {
        ResolvedTarget target = resolveTargetForMutation(targetKey);
        String token = requireBearerToken(target);
        String validName = validateName(name, "集群资源名称");
        InetAddress pinnedAddress = null;
        if (target.dbBacked()) {
            List<InetAddress> resolved = endpointGuard.verifyForRequest(target.apiServer());
            pinnedAddress = resolved.isEmpty() ? null : resolved.get(0);
        }
        String requestId = "console-" + Instant.now().getEpochSecond();
        Map<String, Object> patch = Map.of(
                "metadata", Map.of("annotations", Map.of(BACKUP_ANNOTATION, requestId)));
        sendJsonOrThrow(target, pinnedAddress, token, "PATCH", resourceUrl(target, validName), patch);
        auditService.record("K8S_CLUSTER_BACKUP", auditResourceName(target, validName),
                "requestId=" + requestId, true);
        return new K8sBackupTriggerResult(
                target.targetKey(), validName, target.namespace(), requestId,
                "已通过 CR 注解触发按需备份 Job（" + validName + "-backup-" + requestId + "）");
    }

    // ==================== 内部路由、扇出与 HTTP 调用 ====================

    private K8sClusterListView listFromEnvDefault(String filterTargetKey) {
        ConsoleProperties.Kubernetes cfg = properties.getKubernetes();
        if (!cfg.isEnabled()) {
            return new K8sClusterListView(
                    false, cfg.getNamespace(), cfg.getApiServer(),
                    "未启用 Kubernetes Operator 桥接（设置 CONSOLE_K8S_ENABLED=true 或在联邦目标中新增集群接入）",
                    List.of(), List.of());
        }
        if (filterTargetKey != null && !filterTargetKey.isBlank()
                && !DEFAULT_TARGET_KEY.equals(filterTargetKey.trim().toLowerCase(Locale.ROOT))) {
            throw BusinessException.notFound("Kubernetes 联邦目标不存在：" + filterTargetKey);
        }
        String token = resolveEnvToken(cfg);
        if (token == null || token.isBlank()) {
            return new K8sClusterListView(
                    false, cfg.getNamespace(), cfg.getApiServer(),
                    "未检测到 Kubernetes ServiceAccount 令牌，请配置 CONSOLE_K8S_BEARER_TOKEN 或挂载集群 ServiceAccount",
                    List.of(), List.of());
        }
        ResolvedTarget envTarget = envDefaultTarget(cfg);
        long startNanos = System.nanoTime();
        JsonNode root = sendJsonOrThrow(envTarget, null, token, "GET", collectionUrl(envTarget), null);
        long elapsedMs = nanosToMillis(System.nanoTime() - startNanos);
        List<K8sClusterSummary> clusters = parseClusterItems(root, envTarget);
        K8sTargetStatusView statusView = new K8sTargetStatusView(
                envTarget.targetKey(), envTarget.displayName(), envTarget.region(), envTarget.environment(),
                envTarget.namespace(), SOURCE_ENV, true, elapsedMs, clusters.size(), null);
        return new K8sClusterListView(true, cfg.getNamespace(), cfg.getApiServer(), null,
                clusters, List.of(statusView));
    }

    private K8sClusterListView fanoutListClusters(List<ResolvedTarget> targets) {
        int fanoutTimeoutMs = Math.max(500, properties.getKubernetes().getFanoutTimeoutMs());
        List<CompletableFuture<TargetFetchOutcome>> futures = new ArrayList<>(targets.size());
        for (ResolvedTarget target : targets) {
            CompletableFuture<TargetFetchOutcome> future = CompletableFuture
                    .supplyAsync(() -> fetchSingleTargetIsolated(target, fanoutTimeoutMs), fanoutExecutor)
                    .orTimeout(fanoutTimeoutMs + 250L, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        Throwable root = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
                        String err = root instanceof TimeoutException
                                ? "查询超时（>" + fanoutTimeoutMs + "ms），已局部降级"
                                : sanitizeError(root.getMessage(), null);
                        K8sTargetStatusView failedStatus = new K8sTargetStatusView(
                                target.targetKey(), target.displayName(), target.region(), target.environment(),
                                target.namespace(), target.source(), false, fanoutTimeoutMs, 0, err);
                        return new TargetFetchOutcome(failedStatus, List.of());
                    });
            futures.add(future);
        }

        List<K8sClusterSummary> allClusters = new ArrayList<>();
        List<K8sTargetStatusView> statuses = new ArrayList<>(targets.size());
        int unreachableCount = 0;
        for (CompletableFuture<TargetFetchOutcome> future : futures) {
            TargetFetchOutcome outcome = future.join();
            statuses.add(outcome.status());
            if (outcome.status().reachable()) {
                allClusters.addAll(outcome.clusters());
            } else {
                unreachableCount++;
            }
        }

        ResolvedTarget first = targets.get(0);
        String summaryNs = targets.size() == 1 ? first.namespace() : targets.size() + " 个联邦目标";
        String summaryApi = targets.size() == 1 ? first.apiServer() : "federation (" + targets.size() + " targets)";
        String bannerMessage = unreachableCount > 0
                ? unreachableCount + " / " + targets.size() + " 个联邦目标暂不可达，健康目标已正常返回"
                : null;
        return new K8sClusterListView(true, summaryNs, summaryApi, bannerMessage, allClusters, statuses);
    }

    private TargetFetchOutcome fetchSingleTargetIsolated(ResolvedTarget target, int timeoutMs) {
        long startNanos = System.nanoTime();
        String secretToken = null;
        try {
            InetAddress pinnedAddress = null;
            if (target.dbBacked()) {
                List<InetAddress> resolved = endpointGuard.verifyForRequest(target.apiServer());
                pinnedAddress = resolved.isEmpty() ? null : resolved.get(0);
            }
            secretToken = target.resolveBearerToken();
            if (secretToken == null || secretToken.isBlank()) {
                long elapsed = nanosToMillis(System.nanoTime() - startNanos);
                return new TargetFetchOutcome(
                        new K8sTargetStatusView(target.targetKey(), target.displayName(), target.region(),
                                target.environment(), target.namespace(), target.source(),
                                false, elapsed, 0, "缺少可用的 Bearer 令牌"),
                        List.of());
            }
            HttpCallOutcome outcome = executeJsonRequest(target, pinnedAddress, secretToken, "GET",
                    collectionUrl(target), null, timeoutMs);
            long elapsed = nanosToMillis(System.nanoTime() - startNanos);
            if (outcome.statusCode() < 200 || outcome.statusCode() >= 300) {
                String err = formatHttpError(outcome.statusCode(), outcome.body(), secretToken);
                return new TargetFetchOutcome(
                        new K8sTargetStatusView(target.targetKey(), target.displayName(), target.region(),
                                target.environment(), target.namespace(), target.source(),
                                false, elapsed, 0, err),
                        List.of());
            }
            JsonNode root = objectMapper.readTree(outcome.body());
            List<K8sClusterSummary> items = parseClusterItems(root, target);
            K8sTargetStatusView okStatus = new K8sTargetStatusView(
                    target.targetKey(), target.displayName(), target.region(), target.environment(),
                    target.namespace(), target.source(), true, elapsed, items.size(), null);
            return new TargetFetchOutcome(okStatus, items);
        } catch (Exception ex) {
            long elapsed = nanosToMillis(System.nanoTime() - startNanos);
            String err = sanitizeError(ex.getMessage(), secretToken);
            if (err.isBlank()) {
                err = "连接目标集群失败：" + ex.getClass().getSimpleName();
            }
            return new TargetFetchOutcome(
                    new K8sTargetStatusView(target.targetKey(), target.displayName(), target.region(),
                            target.environment(), target.namespace(), target.source(),
                            false, elapsed, 0, err),
                    List.of());
        }
    }

    /**
     * 写操作目标解析（严格遵循 ADR-0380 方案 A Fail-Closed 规则）：
     * <ol>
     *   <li>若显式传入 {@code targetKey}：精确匹配目标（不存在 404，禁用 400）；</li>
     *   <li>若未传 {@code targetKey}（旧路由兼容）：
     *     <ul>
     *       <li>若库空且 {@code CONSOLE_K8S_ENABLED=true}：路由至只读 {@code default}；</li>
     *       <li>若库非空：若仅 1 个已启用目标则路由至该唯一目标；若存在多个已启用目标则强制 400 拒绝，绝不盲猜！</li>
     *     </ul>
     *   </li>
     * </ol>
     */
    private ResolvedTarget resolveTargetForMutation(String requestedTargetKey) {
        List<K8sFederationTarget> dbTargets = loadDbTargets();
        if (requestedTargetKey != null && !requestedTargetKey.isBlank()) {
            String key = validateTargetKey(requestedTargetKey, false);
            if (!dbTargets.isEmpty()) {
                K8sFederationTarget match = dbTargets.stream()
                        .filter(t -> t.getTargetKey().equals(key))
                        .findFirst()
                        .orElseThrow(() -> BusinessException.notFound("Kubernetes 联邦目标不存在：" + key));
                if (!match.isEnabled()) {
                    throw BusinessException.badRequest("Kubernetes 联邦目标已禁用，拒绝执行变更：" + key);
                }
                return fromEntity(match);
            }
            if (DEFAULT_TARGET_KEY.equals(key)) {
                return requireEnvDefaultTarget();
            }
            throw BusinessException.notFound("Kubernetes 联邦目标不存在：" + key);
        }

        // 未传 targetKey 的旧路由兼容分支
        if (dbTargets.isEmpty()) {
            return requireEnvDefaultTarget();
        }
        List<K8sFederationTarget> enabled = dbTargets.stream().filter(K8sFederationTarget::isEnabled).toList();
        if (enabled.isEmpty()) {
            throw BusinessException.badRequest("当前无已启用的 Kubernetes 联邦目标，请先在联邦目标中启用");
        }
        if (enabled.size() == 1) {
            return fromEntity(enabled.get(0));
        }
        String keys = String.join(", ", enabled.stream().map(K8sFederationTarget::getTargetKey).toList());
        throw BusinessException.badRequest(
                "当前存在多个已启用的 Kubernetes 联邦目标（" + keys + "），请显式指定 targetKey 后再执行写操作");
    }

    private ResolvedTarget resolveTargetForTest(String targetKey) {
        String key = validateTargetKey(targetKey, false);
        List<K8sFederationTarget> dbTargets = loadDbTargets();
        if (!dbTargets.isEmpty()) {
            K8sFederationTarget match = dbTargets.stream()
                    .filter(t -> t.getTargetKey().equals(key))
                    .findFirst()
                    .orElseThrow(() -> BusinessException.notFound("Kubernetes 联邦目标不存在：" + key));
            return fromEntity(match);
        }
        if (DEFAULT_TARGET_KEY.equals(key) && properties.getKubernetes().isEnabled()) {
            return envDefaultTarget(properties.getKubernetes());
        }
        throw BusinessException.notFound("Kubernetes 联邦目标不存在：" + key);
    }

    private ResolvedTarget requireEnvDefaultTarget() {
        ConsoleProperties.Kubernetes cfg = properties.getKubernetes();
        if (!cfg.isEnabled()) {
            throw BusinessException.badRequest("未启用 Kubernetes Operator 桥接（CONSOLE_K8S_ENABLED=false）");
        }
        return envDefaultTarget(cfg);
    }

    private List<K8sFederationTarget> loadDbTargets() {
        if (targetRepository == null) {
            return List.of();
        }
        return targetRepository.findAllByOrderByIdAsc();
    }

    private void requireRepository() {
        if (targetRepository == null) {
            throw BusinessException.badRequest("当前运行模式不支持持久化管理 Kubernetes 联邦目标");
        }
    }

    private ResolvedTarget fromEntity(K8sFederationTarget entity) {
        return new ResolvedTarget(
                entity.getTargetKey(),
                entity.getDisplayName(),
                entity.getRegion(),
                entity.getEnvironment(),
                entity.getApiServer(),
                entity.getNamespace(),
                SOURCE_DB,
                true,
                () -> credentialCipher.decrypt(entity.getEncryptedToken()),
                entity.getCaCertPem(),
                null);
    }

    private ResolvedTarget envDefaultTarget(ConsoleProperties.Kubernetes cfg) {
        Path caPath = (cfg.getCaCertPath() == null || cfg.getCaCertPath().isBlank())
                ? null : Path.of(cfg.getCaCertPath());
        return new ResolvedTarget(
                DEFAULT_TARGET_KEY,
                "Default (Env)",
                null,
                "default",
                cfg.getApiServer(),
                cfg.getNamespace(),
                SOURCE_ENV,
                false,
                () -> resolveEnvToken(cfg),
                null,
                caPath);
    }

    private K8sTargetView toTargetView(K8sFederationTarget entity) {
        return new K8sTargetView(
                entity.getId(),
                entity.getTargetKey(),
                entity.getDisplayName(),
                entity.getRegion(),
                entity.getEnvironment(),
                entity.getApiServer(),
                entity.getNamespace(),
                entity.isEnabled(),
                entity.getEncryptedToken() != null && !entity.getEncryptedToken().isBlank(),
                entity.getCaCertPem() != null && !entity.getCaCertPem().isBlank(),
                SOURCE_DB,
                false,
                entity.getCreatedBy(),
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }

    private K8sTargetView envDefaultTargetView(ConsoleProperties.Kubernetes cfg) {
        String token = resolveEnvToken(cfg);
        boolean hasCa = cfg.getCaCertPath() != null && !cfg.getCaCertPath().isBlank()
                && Files.isRegularFile(Path.of(cfg.getCaCertPath()));
        return new K8sTargetView(
                null,
                DEFAULT_TARGET_KEY,
                "Default (Env)",
                null,
                "default",
                cfg.getApiServer(),
                cfg.getNamespace(),
                true,
                token != null && !token.isBlank(),
                hasCa,
                SOURCE_ENV,
                true,
                "env",
                null,
                null);
    }

    private JsonNode sendJsonOrThrow(ResolvedTarget target, InetAddress pinnedAddress, String token,
                                     String method, String url, Object body) {
        int timeoutMs = Math.max(1000, properties.getKubernetes().getRequestTimeoutMs());
        HttpCallOutcome outcome = executeJsonRequest(target, pinnedAddress, token, method, url, body, timeoutMs);
        int code = outcome.statusCode();
        if (code == 404) {
            throw BusinessException.notFound("Kubernetes TieringKVCluster 资源不存在");
        }
        if (code == 401 || code == 403) {
            throw BusinessException.upstream("Kubernetes API 鉴权失败（HTTP " + code + "），请检查 RBAC 权限");
        }
        if (code < 200 || code >= 300) {
            throw BusinessException.upstream(formatHttpError(code, outcome.body(), token));
        }
        try {
            return objectMapper.readTree(outcome.body());
        } catch (RuntimeException ex) {
            throw BusinessException.upstream("解析 Kubernetes API 响应失败：" + sanitizeError(ex.getMessage(), token));
        }
    }

    private HttpCallOutcome executeJsonRequest(ResolvedTarget target, InetAddress pinnedAddress, String token,
                                               String method, String url, Object body, int timeoutMs) {
        int connectTimeoutMs = Math.max(1000, properties.getKubernetes().getConnectTimeoutMs());
        K8sTargetClientCache.CachedClientEntry entry = clientCache.getOrCreateEntry(
                target.targetKey(), target.apiServer(), target.caCertPem(), target.caCertPath(), connectTimeoutMs);
        String patchJson = "PATCH".equals(method) ? objectMapper.writeValueAsString(body) : null;
        if (pinnedAddress != null) {
            try {
                PinnedK8sHttpClient.HttpResponseData resp = PinnedK8sHttpClient.send(
                        pinnedAddress, URI.create(url), method, token, patchJson,
                        entry.sslContext(), connectTimeoutMs, Math.max(500, timeoutMs));
                return new HttpCallOutcome(resp.statusCode(), resp.body());
            } catch (SocketTimeoutException ex) {
                throw BusinessException.upstream("请求 Kubernetes API 超时（>" + Math.max(500, timeoutMs) + "ms）");
            } catch (IOException | RuntimeException ex) {
                throw BusinessException.upstream("连接 Kubernetes API 失败：" + sanitizeError(ex.getMessage(), token));
            }
        }
        HttpClient client = entry.client();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(Math.max(500, timeoutMs)))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json");
        if ("PATCH".equals(method)) {
            builder.header("Content-Type", "application/merge-patch+json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(patchJson, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        try {
            HttpResponse<String> response = client.send(
                    builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new HttpCallOutcome(response.statusCode(), response.body());
        } catch (HttpTimeoutException ex) {
            throw BusinessException.upstream("请求 Kubernetes API 超时（>" + Math.max(500, timeoutMs) + "ms）");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw BusinessException.upstream("调用 Kubernetes API 被中断");
        } catch (IOException | RuntimeException ex) {
            throw BusinessException.upstream("连接 Kubernetes API 失败：" + sanitizeError(ex.getMessage(), token));
        }
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private static String requireBearerToken(ResolvedTarget target) {
        String token = target.resolveBearerToken();
        if (token == null || token.isBlank()) {
            throw BusinessException.badRequest("缺少 Kubernetes API Bearer 令牌（target=" + target.targetKey() + "）");
        }
        return token;
    }

    private static String resolveEnvToken(ConsoleProperties.Kubernetes cfg) {
        if (cfg.getBearerToken() != null && !cfg.getBearerToken().isBlank()) {
            return cfg.getBearerToken().trim();
        }
        if (cfg.getTokenPath() == null || cfg.getTokenPath().isBlank()) {
            return null;
        }
        Path path = Path.of(cfg.getTokenPath());
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            return Files.readString(path, StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            return null;
        }
    }

    private static String validateTargetKey(String rawKey, boolean forbidDefault) {
        if (rawKey == null || rawKey.isBlank()) {
            throw BusinessException.badRequest("联邦目标标识不能为空");
        }
        String key = rawKey.trim().toLowerCase(Locale.ROOT);
        if (!K8S_NAME_PATTERN.matcher(key).matches()) {
            throw BusinessException.badRequest("非法的联邦目标标识（仅允许小写字母、数字和连字符）：" + rawKey);
        }
        if (forbidDefault && DEFAULT_TARGET_KEY.equals(key)) {
            throw BusinessException.badRequest("targetKey 'default' 为保留关键字，请使用其他标识");
        }
        return key;
    }

    private static String validateName(String name, String label) {
        if (name == null || !K8S_NAME_PATTERN.matcher(name.trim()).matches()) {
            throw BusinessException.badRequest("非法的 Kubernetes " + label + "：" + name);
        }
        return name.trim();
    }

    private static String normalizeOptionalText(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    private static String normalizeOptionalPem(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    private static String normalizeEnvironment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "prod";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String collectionUrl(ResolvedTarget target) {
        String base = target.apiServer().replaceAll("/+$", "");
        String ns = validateName(target.namespace(), "命名空间");
        return base + "/apis/" + CRD_GROUP + "/" + CRD_VERSION + "/namespaces/" + ns + "/" + CRD_PLURAL;
    }

    private static String resourceUrl(ResolvedTarget target, String name) {
        return collectionUrl(target) + "/" + name;
    }

    private static String auditResourceName(ResolvedTarget target, String clusterName) {
        if (SOURCE_ENV.equals(target.source())) {
            return target.namespace() + "/" + clusterName;
        }
        return target.targetKey() + "/" + target.namespace() + "/" + clusterName;
    }

    private static List<K8sClusterSummary> parseClusterItems(JsonNode root, ResolvedTarget target) {
        List<K8sClusterSummary> clusters = new ArrayList<>();
        JsonNode items = root.path("items");
        if (items.isArray()) {
            for (JsonNode item : items) {
                clusters.add(parseCluster(item, target));
            }
        }
        return clusters;
    }

    private static K8sClusterSummary parseCluster(JsonNode root, ResolvedTarget target) {
        JsonNode meta = root.path("metadata");
        JsonNode spec = root.path("spec");
        JsonNode status = root.path("status");
        List<String> regionIds = new ArrayList<>();
        JsonNode regionsNode = spec.path("regionIds");
        if (regionsNode.isArray()) {
            for (JsonNode r : regionsNode) {
                if (r.isString()) {
                    regionIds.add(r.asString());
                }
            }
        }
        return new K8sClusterSummary(
                textOrNull(meta, "name"),
                firstNonBlank(textOrNull(meta, "namespace"), target.namespace()),
                firstNonBlank(textOrNull(status, "phase"), "PENDING"),
                textOrNull(spec, "image"),
                spec.path("metadataReplicas").asInt(1),
                status.path("readyMetadata").asInt(0),
                spec.path("storageReplicas").asInt(1),
                status.path("readyStorage").asInt(0),
                spec.path("gatewayReplicas").asInt(1),
                status.path("readyGateway").asInt(0),
                regionIds,
                meta.has("generation") ? meta.path("generation").asLong() : null,
                status.has("observedGeneration") ? status.path("observedGeneration").asLong() : null,
                textOrNull(status, "lastAction"),
                textOrNull(status, "lastBackupJob"),
                textOrNull(status, "lastBackupStatus"),
                textOrNull(status, "lastBackupTime"),
                textOrNull(spec, "backupScheduleCron"),
                textOrNull(status, "message"),
                textOrNull(meta, "creationTimestamp"),
                target.targetKey(),
                target.displayName(),
                target.region(),
                target.environment());
    }

    private static String formatHttpError(int code, String body, String secretToken) {
        if (code == 401 || code == 403) {
            return "Kubernetes API 鉴权失败（HTTP " + code + "），请检查 RBAC 权限";
        }
        return "Kubernetes API 返回异常（HTTP " + code + "）：" + truncate(sanitizeError(body, secretToken));
    }

    private static String sanitizeError(String raw, String secretToken) {
        if (raw == null) {
            return "";
        }
        String sanitized = raw;
        if (secretToken != null && !secretToken.isBlank()) {
            sanitized = sanitized.replace(secretToken, "***");
        }
        return truncate(sanitized.replace('\r', ' ').replace('\n', ' ').trim());
    }

    private static String currentOperator() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof UserPrincipal principal
                && principal.username() != null && !principal.username().isBlank()) {
            return principal.username();
        }
        return "system";
    }

    private static long nanosToMillis(long nanos) {
        return Math.max(0L, nanos / 1_000_000L);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asString();
    }

    private static String firstNonBlank(String a, String b) {
        return (a != null && !a.isBlank()) ? a : b;
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    private record HttpCallOutcome(int statusCode, String body) {
    }

    private record TargetFetchOutcome(K8sTargetStatusView status, List<K8sClusterSummary> clusters) {
    }

    private record ResolvedTarget(
            String targetKey,
            String displayName,
            String region,
            String environment,
            String apiServer,
            String namespace,
            String source,
            boolean dbBacked,
            java.util.function.Supplier<String> tokenSupplier,
            String caCertPem,
            Path caCertPath) {

        String resolveBearerToken() {
            return tokenSupplier.get();
        }
    }
}
