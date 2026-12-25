package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.informers.ResourceEventHandler;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;

import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tiering-KV Operator（ADR-0322 M4 / v5.4.0 A2 生产运行态加固）：
 * Watch TieringKVCluster → 每 CR 串行互斥 reconcile → 动作执行 → 状态回写。
 *
 * <p>生产特性：每 CR 细粒度互斥锁、可选命名空间隔离（{@code WATCH_NAMESPACE}）、
 * 可选 K8s Lease 选主（{@code OPERATOR_LEADER_ELECTION=true}）、零依赖健康探针
 * （{@code OPERATOR_HEALTH_PORT=8088}）与 {@code SIGTERM} 优雅停机。</p>
 */
public final class TieringKVOperator implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TieringKVOperator.class);

    public static final String FINALIZER = K8sActionApplier.FINALIZER;
    private static final long RESYNC_INITIAL_DELAY_SECONDS = 2;
    private static final long RESYNC_PERIOD_SECONDS = 5;
    private static final int DEFAULT_HEALTH_PORT = 8088;
    private static final int DEFAULT_LEASE_DURATION_SECONDS = 15;

    private final KubernetesClient kubernetesClient;
    private final OperatorClient client;
    private final TieringKVReconciler reconciler;
    private final ActionApplier applier;
    private final String watchNamespace;
    private final OperatorLeaderElector leaderElector;
    private final OperatorMetrics metrics;
    private final OperatorWriteGuard writeGuard = new OperatorWriteGuard();
    private final ConcurrentHashMap<String, KeyLock> resourceLocks =
            new ConcurrentHashMap<>();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean watching = new AtomicBoolean(false);
    private final ScheduledExecutorService resyncExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "tiering-kv-operator-resync");
                thread.setDaemon(true);
                return thread;
            });
    private final ScheduledExecutorService electionExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "tiering-kv-operator-election");
                thread.setDaemon(true);
                return thread;
            });
    private volatile SharedIndexInformer<K8sTieringKVCluster> informer;
    private volatile ScheduledFuture<?> resyncFuture;
    private boolean started;

    public TieringKVOperator(KubernetesClient kubernetesClient,
                             OperatorClient client,
                             ActionApplier applier) {
        this(kubernetesClient, client, applier, null, null);
    }

    public TieringKVOperator(KubernetesClient kubernetesClient,
                             OperatorClient client,
                             ActionApplier applier,
                             String watchNamespace,
                             OperatorLeaderElector leaderElector) {
        if (kubernetesClient == null || client == null
                || applier == null) {
            throw new IllegalArgumentException(
                    "kubernetesClient, client and applier required");
        }
        this.kubernetesClient = kubernetesClient;
        this.client = client;
        this.applier = applier;
        this.watchNamespace = (watchNamespace == null || watchNamespace.isBlank())
                ? null : watchNamespace.trim();
        this.leaderElector = leaderElector;
        this.reconciler = new TieringKVReconciler();
        this.metrics = new OperatorMetrics(
                this::isLeaderActive,
                this.reconciler::trackedMachineCount,
                this::trackedLockCount);
    }

    public OperatorMetrics metrics() {
        return metrics;
    }

    private boolean isLeaderActive() {
        if (closed.get()) {
            return false;
        }
        return leaderElector == null ? watching.get() : leaderElector.isLeader();
    }

    public String watchNamespace() {
        return watchNamespace;
    }

    /** 探针就绪判定：已启动、未关闭且正在监听（若开启选主则须持有 Lease）。 */
    public boolean isReady() {
        return !closed.get() && watching.get()
                && (leaderElector == null || leaderElector.isLeader());
    }

    /** 启动 Watch + reconcile 循环（非阻塞）；启用选主时先抢占 Lease。 */
    public synchronized void start() {
        if (started || closed.get()) {
            return;
        }
        started = true;
        if (leaderElector == null) {
            startWatching();
            return;
        }
        long renewSeconds = Math.max(2L, leaderElector.leaseDurationSeconds() / 3L);
        pollLeadership();
        electionExecutor.scheduleWithFixedDelay(
                this::pollLeadership, renewSeconds, renewSeconds, TimeUnit.SECONDS);
    }

    /** 供单测核验定时重同步任务生命周期与防叠加语义。 */
    ScheduledFuture<?> activeResyncFuture() {
        return resyncFuture;
    }

    /** 供单测核验每 CR 互斥锁表清理语义。 */
    int trackedLockCount() {
        return resourceLocks.size();
    }

    /** 供单测模拟一次选主轮询。 */
    void pollLeadershipOnceForTest() {
        pollLeadership();
    }

    private void pollLeadership() {
        if (closed.get()) {
            return;
        }
        try {
            boolean acquired = leaderElector.tryAcquireOrRenew();
            if (acquired && !watching.get()) {
                log.info("[operator] acquired leadership lease={} identity={}",
                        leaderElector.leaseName(), leaderElector.identity());
                startWatching();
            } else if (!acquired && watching.get()) {
                log.warn("[operator] lost leadership lease={}, pausing reconcile",
                        leaderElector.leaseName());
                stopWatching();
            }
        } catch (Throwable failure) {
            // v6.5.1 P0-22：兜底捕获 Throwable，防止单次 CRD 未就绪或 K8s API 异常永久终止定时续租任务
            log.error("[operator] leadership election/watch tick failed: {}",
                    failure.getMessage(), failure);
        }
    }

    private synchronized void startWatching() {
        if (watching.get() || closed.get()) {
            return;
        }
        ResourceEventHandler<K8sTieringKVCluster> handler =
                new ResourceEventHandler<>() {
                    @Override
                    public void onAdd(K8sTieringKVCluster resource) {
                        reconcileSafely(resource);
                    }

                    @Override
                    public void onUpdate(K8sTieringKVCluster old,
                                         K8sTieringKVCluster updated) {
                        reconcileSafely(updated);
                    }

                    @Override
                    public void onDelete(K8sTieringKVCluster resource,
                                         boolean deletedFinalStateUnknown) {
                        // v7.3.3 M5-P1-01：同步清理状态机与快照高水位，防止删除重建时旧状态串扰
                        if (resource != null) {
                            reconciler.forget(resource);
                            writeGuard.forget(lockKey(resource));
                        }
                    }
                };
        SharedIndexInformer<K8sTieringKVCluster> created = watchNamespace == null
                ? kubernetesClient.resources(K8sTieringKVCluster.class)
                        .inAnyNamespace().inform(handler)
                : kubernetesClient.resources(K8sTieringKVCluster.class)
                        .inNamespace(watchNamespace).inform(handler);
        ScheduledFuture<?> previousResync = resyncFuture;
        if (previousResync != null) {
            previousResync.cancel(false);
        }
        informer = created;
        // v6.5.1 P0-22：仅在 inform() 成功后置 watching=true，避免启动异常时假报 /readyz=200 且阻止后续重试
        watching.set(true);
        // v6.5.1 P1-26：持有 resyncFuture，失主或关闭时 cancel(false) 防止多次选主叠加定时循环
        resyncFuture = resyncExecutor.scheduleWithFixedDelay(this::reconcileAll,
                RESYNC_INITIAL_DELAY_SECONDS, RESYNC_PERIOD_SECONDS,
                TimeUnit.SECONDS);
    }

    private synchronized void stopWatching() {
        watching.set(false);
        ScheduledFuture<?> currentResync = resyncFuture;
        resyncFuture = null;
        if (currentResync != null) {
            currentResync.cancel(false);
        }
        SharedIndexInformer<K8sTieringKVCluster> current = informer;
        informer = null;
        if (current != null) {
            current.close();
        }
    }

    private void reconcileSafely(K8sTieringKVCluster resource) {
        if (!writeGuard.isWritePermitted(closed.get(), watching.get(), leaderElector, OperatorWriteGuard.Mode.STRICT)) {
            return;
        }
        try {
            reconcileInternal(resource, OperatorWriteGuard.Mode.STRICT);
        } catch (RuntimeException failure) {
            log.error("[operator] event reconcile failed: {}", failure.getMessage(), failure);
        }
    }

    /** 同步 reconcile（每 CR 串行互斥）：写前 fencing + 快照新鲜度校验 → 计划 → 执行动作 → 状态回写。 */
    public K8sTieringKVCluster reconcileNow(
            K8sTieringKVCluster resource) {
        return reconcileInternal(resource, OperatorWriteGuard.Mode.DIRECT);
    }

    private K8sTieringKVCluster reconcileInternal(
            K8sTieringKVCluster resource,
            OperatorWriteGuard.Mode mode) {
        long startNanos = System.nanoTime();
        String key = lockKey(resource);
        KeyLock keyLock = acquireKeyLock(key);
        boolean deleting = false;
        try {
            // v7.3.3 M5-P1-01：锁内写前 fencing（失主/停机立即中止，绝不触发任何写操作或动作）
            if (!writeGuard.isWritePermitted(closed.get(), watching.get(), leaderElector, mode)) {
                log.debug("[operator] skipping reconcile for {}: not permitted (closed={}, watching={}, mode={})",
                        key, closed.get(), watching.get(), mode);
                return resource;
            }
            // v7.3.3 M5-P1-01：锁内快照单调新鲜度校验（拒绝过期 generation / resourceVersion 快照）
            if (!writeGuard.isFreshSnapshot(key, resource)) {
                log.debug("[operator] skipping stale snapshot for {}", key);
                return resource;
            }
            boolean deletingResource = isDeleting(resource);
            if (!deletingResource) {
                // v7.3.3 M5-P1-03：非删除态若缺失 spec，拒绝在挂接 finalizer 之前，避免产生不可删僵尸 CR
                if (resource == null || resource.getSpec() == null) {
                    throw new IllegalArgumentException("resource metadata and spec required");
                }
                ensureFinalizer(resource);
            }
            K8sTieringKVClusterStatus previousStatus = resource.getStatus();
            // 删除态且 spec 缺失时跳过 observe()（observe 依赖 spec）；直接进入 reconcile -> DELETE -> 移除 finalizer
            if (!deletingResource || resource.getSpec() != null) {
                K8sTieringKVClusterStatus observed = applier.observe(resource);
                if (observed != null) {
                    resource.setStatus(observed);
                }
            }
            TieringKVReconciler.ReconcileResult result =
                    reconciler.reconcile(resource);
            for (io.tieringkv.operator.OperatorAction action :
                    result.actions()) {
                if (!writeGuard.isWritePermitted(closed.get(), watching.get(), leaderElector, mode)) {
                    log.warn("[operator] leadership lost mid-reconcile before action {} on {}; aborting writes",
                            action.type(), key);
                    return resource;
                }
                applier.apply(resource, action);
                metrics.recordAction(action.type().name());
            }
            if (!writeGuard.isWritePermitted(closed.get(), watching.get(), leaderElector, mode)) {
                log.warn("[operator] leadership lost before status/finalizer write on {}; aborting writes", key);
                return resource;
            }
            resource.setStatus(result.status());
            if (deletingResource) {
                removeFinalizer(resource);
                client.upsert(resource);
                reconciler.forget(resource);
                writeGuard.forget(key);
                deleting = true;
            } else {
                if (!statusEquals(previousStatus, result.status())) {
                    client.updateStatus(resource);
                }
                writeGuard.recordCommitted(key, resource);
            }
            metrics.recordReconcileSuccess(System.nanoTime() - startNanos);
            return resource;
        } catch (RuntimeException | Error ex) {
            metrics.recordReconcileError(System.nanoTime() - startNanos);
            throw ex;
        } finally {
            // v6.5.1 P1-28：严格先 unlock() 再在 computeIfPresent 中按引用计数归零安全摘除锁条目
            keyLock.lock.unlock();
            releaseKeyLockRef(key, keyLock, deleting);
        }
    }

    /** 稳态状态比对（v6.5.2 P1-29）：状态全部字段无变化时跳过 updateStatus()，避免 5s resync etcd 写风暴。 */
    static boolean statusEquals(K8sTieringKVClusterStatus a, K8sTieringKVClusterStatus b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.getReadyMetadata() == b.getReadyMetadata()
                && a.getReadyStorage() == b.getReadyStorage()
                && a.getReadyGateway() == b.getReadyGateway()
                && a.getObservedGeneration() == b.getObservedGeneration()
                && java.util.Objects.equals(a.getLastAction(), b.getLastAction())
                && java.util.Objects.equals(a.getPhase(), b.getPhase())
                && java.util.Objects.equals(a.getLastBackupJob(), b.getLastBackupJob())
                && java.util.Objects.equals(a.getLastBackupStatus(), b.getLastBackupStatus())
                && java.util.Objects.equals(a.getLastBackupTime(), b.getLastBackupTime())
                && java.util.Objects.equals(a.getMessage(), b.getMessage());
    }

    private KeyLock acquireKeyLock(String key) {
        KeyLock entry = resourceLocks.compute(key, (ignored, existing) -> {
            KeyLock holder = existing != null ? existing : new KeyLock();
            holder.refs++;
            return holder;
        });
        entry.lock.lock();
        return entry;
    }

    private void releaseKeyLockRef(String key, KeyLock entry, boolean cleanup) {
        resourceLocks.computeIfPresent(key, (ignored, existing) -> {
            if (existing != entry) {
                return existing;
            }
            existing.refs--;
            return (cleanup && existing.refs <= 0) ? null : existing;
        });
    }

    private static final class KeyLock {
        final ReentrantLock lock = new ReentrantLock();
        int refs;
    }

    private void reconcileAll() {
        if (!watching.get() || closed.get()) {
            return;
        }
        try {
            var list = watchNamespace == null
                    ? kubernetesClient.resources(K8sTieringKVCluster.class)
                            .inAnyNamespace().list()
                    : kubernetesClient.resources(K8sTieringKVCluster.class)
                            .inNamespace(watchNamespace).list();
            if (list == null || list.getItems() == null) {
                return;
            }
            for (K8sTieringKVCluster resource : list.getItems()) {
                reconcileSafely(resource);
            }
        } catch (RuntimeException failure) {
            log.error("[operator] resync failed: {}", failure.getMessage(), failure);
        }
    }

    private void ensureFinalizer(K8sTieringKVCluster resource) {
        if (resource == null || resource.getMetadata() == null
                || isDeleting(resource)) {
            return;
        }
        var finalizers = resource.getMetadata().getFinalizers();
        if (finalizers == null || !finalizers.contains(FINALIZER)) {
            if (finalizers == null) {
                finalizers = new java.util.ArrayList<>();
            } else {
                finalizers = new java.util.ArrayList<>(finalizers);
            }
            finalizers.add(FINALIZER);
            resource.getMetadata().setFinalizers(finalizers);
            client.upsert(resource);
        }
    }

    private static void removeFinalizer(K8sTieringKVCluster resource) {
        if (resource.getMetadata() == null
                || resource.getMetadata().getFinalizers() == null) {
            return;
        }
        resource.getMetadata().setFinalizers(
                resource.getMetadata().getFinalizers().stream()
                        .filter(finalizer -> !FINALIZER.equals(finalizer))
                        .toList());
    }

    private static boolean isDeleting(K8sTieringKVCluster resource) {
        return resource != null && resource.getMetadata() != null
                && resource.getMetadata().getDeletionTimestamp() != null;
    }

    private static String lockKey(K8sTieringKVCluster resource) {
        if (resource == null || resource.getMetadata() == null) {
            return "default/default";
        }
        String ns = resource.getMetadata().getNamespace();
        String name = resource.getMetadata().getName();
        return (ns == null || ns.isBlank() ? "default" : ns)
                + "/" + (name == null || name.isBlank() ? "default" : name);
    }

    public void awaitStopped() throws InterruptedException {
        stopped.await();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        stopWatching();
        electionExecutor.shutdownNow();
        resyncExecutor.shutdownNow();
        if (leaderElector != null) {
            leaderElector.release();
        }
        stopped.countDown();
    }

    private static int parseIntEnv(String name, int fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String resolveIdentity() {
        String explicit = System.getenv("OPERATOR_IDENTITY");
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        String podName = System.getenv("POD_NAME");
        if (podName != null && !podName.isBlank()) {
            return podName.trim();
        }
        String host = "operator";
        try {
            String resolved = InetAddress.getLocalHost().getHostName();
            if (resolved != null && !resolved.isBlank()) {
                host = resolved.trim();
            }
        } catch (Exception ignored) {
            // 无反向 DNS 时使用默认前缀
        }
        return host + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public static void main(String[] args) throws Exception {
        String watchNs = System.getenv("WATCH_NAMESPACE");
        int healthPort = parseIntEnv("OPERATOR_HEALTH_PORT", DEFAULT_HEALTH_PORT);
        boolean leaderElection = "true".equalsIgnoreCase(
                System.getenv("OPERATOR_LEADER_ELECTION"));
        String leaseNs = System.getenv("OPERATOR_LEASE_NAMESPACE");
        if (leaseNs == null || leaseNs.isBlank()) {
            leaseNs = System.getenv("POD_NAMESPACE");
        }
        if (leaseNs == null || leaseNs.isBlank()) {
            leaseNs = "tiering-kv";
        }
        String leaseName = System.getenv("OPERATOR_LEASE_NAME");
        if (leaseName == null || leaseName.isBlank()) {
            leaseName = "tiering-kv-operator-leader";
        }
        int leaseDuration = parseIntEnv(
                "OPERATOR_LEASE_DURATION_SECONDS", DEFAULT_LEASE_DURATION_SECONDS);

        KubernetesClient kubernetesClient =
                new KubernetesClientBuilder().build();
        runWithManagedLifecycle(kubernetesClient, watchNs, healthPort,
                leaderElection, leaseNs, leaseName, leaseDuration);
    }

    /** 托管生命周期启动（v6.5.2 P1-32）：确保健康端口冲突或启动异常时 K8s 客户端、健康服务与执行器全部安全关闭。 */
    static void runWithManagedLifecycle(KubernetesClient kubernetesClient,
                                        String watchNs,
                                        int healthPort,
                                        boolean leaderElection,
                                        String leaseNs,
                                        String leaseName,
                                        int leaseDuration) throws Exception {
        TieringKVOperator operator = null;
        OperatorHealthServer healthServer = null;
        try {
            OperatorLeaderElector elector = leaderElection
                    ? new OperatorLeaderElector(kubernetesClient, leaseNs, leaseName,
                            resolveIdentity(), leaseDuration)
                    : null;
            operator = new TieringKVOperator(
                    kubernetesClient,
                    new Fabric8OperatorClient(kubernetesClient),
                    new K8sActionApplier(kubernetesClient),
                    watchNs,
                    elector);
            healthServer = healthPort > 0
                    ? new OperatorHealthServer(healthPort, operator::isReady, operator.metrics()::renderPrometheus)
                    : null;
            TieringKVOperator hookOperator = operator;
            OperatorHealthServer hookHealth = healthServer;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                hookOperator.close();
                if (hookHealth != null) {
                    hookHealth.close();
                }
            }, "tiering-kv-operator-shutdown"));
            if (healthServer != null) {
                healthServer.start();
                log.info("Tiering-KV Operator health server on :{}", healthServer.boundPort());
            }
            operator.start();
            log.info("Tiering-KV Operator watching tieringkvclusters (scope={}) [leader-election={}]",
                    watchNs == null || watchNs.isBlank() ? "all-namespaces" : watchNs,
                    leaderElection ? "enabled" : "disabled");
            operator.awaitStopped();
        } finally {
            if (operator != null) {
                operator.close();
            }
            if (healthServer != null) {
                healthServer.close();
            }
            kubernetesClient.close();
        }
    }
}
