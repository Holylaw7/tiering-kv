package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.tieringkv.operator.OperatorAction;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v6.5.1 Fix Wave C（Operator、Helm、Compose、Nginx 与文档）证伪测试：
 * <ul>
 *   <li>P0-19 / P0-20 / P0-21 / P2-01：三套 Nginx SSE + X-Accel-Buffering、Helm 生产门禁/RBAC/NetworkPolicy/CRD、
 *       Compose HA+Prod 双副本安全对齐与文档 SSE 路径修正；</li>
 *   <li>P0-22 / P1-26：inform() 失败不假报 /readyz=200、pollLeadership 异常不杀续租循环、失主取消 resyncFuture 防叠加；</li>
 *   <li>P1-27 / P1-28：状态机按 namespace/name 隔离与删除清理、删除分支先 unlock 再按引用计数摘除锁条目；</li>
 *   <li>P1-30 / P1-31 / P1-33：备份 Job 校验 BGSAVE + 托管 Pod 安全与资源限额、三处 start.sh 1-based 编号与 Dockerfile.operator 去硬编码 Xmx。</li>
 * </ul>
 */
@EnableKubernetesMockClient(crud = true)
class WaveCOperatorAndDeployFalsificationTest {

    KubernetesClient kubernetesClient;

    private static Path repoRoot() {
        Path cwd = Path.of("").toAbsolutePath();
        if (Files.exists(cwd.resolve("deploy/Dockerfile.operator"))) {
            return cwd;
        }
        return cwd.getParent();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void p0_22_and_p1_26_informFailureNeverFakesReadyAndLeadershipFlapCancelsOldResyncFuture() {
        // 1. 纯 JDK Proxy 拦截首次 inform() 抛 CRD 未就绪异常，后续返回轻量 stub informer；
        //    搭配真实 OperatorLeaderElector（Fabric8 mock Lease）验证：
        //    (a) inform() 失败不假报 isReady()=true，pollLeadership 捕获 Throwable 不杀续租循环；
        //    (b) 下次轮询自动重试并成功置 isReady()=true；
        //    (c) 失主后旧 resyncFuture 被 cancel(false)，重新得主后不叠加定时循环。
        AtomicInteger informAttempts = new AtomicInteger();
        AtomicInteger informerCloseCount = new AtomicInteger();

        io.fabric8.kubernetes.client.informers.SharedIndexInformer<K8sTieringKVCluster> stubInformer =
                (io.fabric8.kubernetes.client.informers.SharedIndexInformer<K8sTieringKVCluster>)
                        Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[]{io.fabric8.kubernetes.client.informers.SharedIndexInformer.class},
                                (proxy, method, args) -> {
                                    if ("close".equals(method.getName())) {
                                        informerCloseCount.incrementAndGet();
                                        return null;
                                    }
                                    if ("isRunning".equals(method.getName())) {
                                        return true;
                                    }
                                    return defaultReturnValue(method.getReturnType());
                                });

        io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<?, ?, ?> stubNsOp =
                (io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<?, ?, ?>)
                        Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[]{io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class},
                                (proxy, method, args) -> {
                                    if ("inform".equals(method.getName())) {
                                        if (informAttempts.incrementAndGet() == 1) {
                                            throw new RuntimeException("CRD tieringkvclusters.tieringkv.io not registered yet");
                                        }
                                        return stubInformer;
                                    }
                                    return defaultReturnValue(method.getReturnType());
                                });

        io.fabric8.kubernetes.client.dsl.MixedOperation<?, ?, ?> stubResourcesOp =
                (io.fabric8.kubernetes.client.dsl.MixedOperation<?, ?, ?>)
                        Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[]{io.fabric8.kubernetes.client.dsl.MixedOperation.class},
                                (proxy, method, args) -> {
                                    if ("inNamespace".equals(method.getName())) {
                                        return stubNsOp;
                                    }
                                    return defaultReturnValue(method.getReturnType());
                                });

        KubernetesClient interceptedClient = (KubernetesClient) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{KubernetesClient.class},
                (proxy, method, args) -> {
                    if ("resources".equals(method.getName())) {
                        return stubResourcesOp;
                    }
                    try {
                        return method.invoke(kubernetesClient, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getTargetException();
                    }
                });

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-02T06:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        OperatorLeaderElector opA = new OperatorLeaderElector(
                kubernetesClient, "tiering-kv", "wave-c-lease", "op-a", 15, clock);
        OperatorLeaderElector opB = new OperatorLeaderElector(
                kubernetesClient, "tiering-kv", "wave-c-lease", "op-b", 15, clock);

        OperatorClient noopClient = new OperatorClient() {
            @Override
            public void upsert(K8sTieringKVCluster resource) {
            }

            @Override
            public void updateStatus(K8sTieringKVCluster resource) {
            }
        };

        try (TieringKVOperator operator = new TieringKVOperator(
                interceptedClient, noopClient, (r, a) -> {}, "tiering-kv", opA)) {
            // 第 1 次选主：inform() 失败 -> pollLeadership 吞掉单次异常保活循环，isReady() 必须保持 false 且不调度 resyncFuture
            operator.pollLeadershipOnceForTest();
            assertThat(informAttempts.get()).isEqualTo(1);
            assertThat(operator.isReady()).isFalse();
            assertThat((Object) operator.activeResyncFuture()).isNull();

            // 第 2 次选主：CRD 就绪，自动重试成功 -> isReady()=true，启动第一条 resyncFuture
            operator.pollLeadershipOnceForTest();
            assertThat(informAttempts.get()).isEqualTo(2);
            assertThat(operator.isReady()).isTrue();
            ScheduledFuture<?> firstFuture = operator.activeResyncFuture();
            assertThat((Object) firstFuture).isNotNull();
            assertThat(firstFuture.isCancelled()).isFalse();

            // 模拟租约过期被 opB 接管 -> opA 失主并停看，必须 cancel(false) 旧 resyncFuture 且关闭旧 informer
            now.set(now.get().plusSeconds(20));
            assertThat(opB.tryAcquireOrRenew()).isTrue();
            operator.pollLeadershipOnceForTest();
            assertThat(operator.isReady()).isFalse();
            assertThat(firstFuture.isCancelled()).isTrue();
            assertThat((Object) operator.activeResyncFuture()).isNull();
            assertThat(informerCloseCount.get()).isEqualTo(1);

            // opB 释放租约 -> opA 重新得主，仅存在一条全新活跃 resyncFuture（绝不叠加旧循环）
            opB.release();
            operator.pollLeadershipOnceForTest();
            assertThat(operator.isReady()).isTrue();
            ScheduledFuture<?> secondFuture = operator.activeResyncFuture();
            assertThat((Object) secondFuture).isNotNull().isNotSameAs(firstFuture);
            assertThat(secondFuture.isCancelled()).isFalse();
        }
    }

    private static Object defaultReturnValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }

    @Test
    void p1_27_and_p1_28_multiNamespaceStateIsolationAndSafePostUnlockLockCleanup() throws Exception {
        // 1. 不同命名空间同名 CR 状态机彻底隔离且删除后清理内存条目
        TieringKVReconciler reconciler = new TieringKVReconciler();
        K8sTieringKVCluster nsA = sampleCluster("ns-a", "shared-name");
        K8sTieringKVCluster nsB = sampleCluster("ns-b", "shared-name");

        assertThat(reconciler.reconcile(nsA).status().getPhase()).isEqualTo("PROVISIONING");
        K8sTieringKVClusterStatus readyStatus = new K8sTieringKVClusterStatus();
        readyStatus.setReadyMetadata(1);
        readyStatus.setReadyStorage(2);
        readyStatus.setReadyGateway(1);
        readyStatus.setObservedGeneration(1);
        nsA.setStatus(readyStatus);
        assertThat(reconciler.reconcile(nsA).status().getPhase()).isEqualTo("READY");

        // ns-b 同名 CR 首次调谐必须处于独立 PROVISIONING，绝不串成 READY/UPGRADING
        assertThat(reconciler.reconcile(nsB).status().getPhase()).isEqualTo("PROVISIONING");
        assertThat(reconciler.trackedMachineCount()).isEqualTo(2);

        // 删除 ns-a/shared-name 后立即释放对应状态机条目，保留 ns-b/shared-name
        nsA.getMetadata().setDeletionTimestamp("2026-12-02T00:00:00Z");
        assertThat(reconciler.reconcile(nsA).status().getPhase()).isEqualTo("DELETING");
        assertThat(reconciler.trackedMachineCount()).isEqualTo(1);

        // 2. 删除分支并发 reconcile 严格串行互斥（锁在 unlock 后按引用计数归零才清理）
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        CountDownLatch enteredDelete = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);

        OperatorClient slowDeleteClient = new OperatorClient() {
            @Override
            public void upsert(K8sTieringKVCluster resource) {
                if (resource.getMetadata().getDeletionTimestamp() != null) {
                    enteredDelete.countDown();
                    try {
                        releaseDelete.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void updateStatus(K8sTieringKVCluster resource) {
            }
        };

        ActionApplier trackingApplier = (res, act) -> {
            int cur = active.incrementAndGet();
            maxConcurrent.accumulateAndGet(cur, Math::max);
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                active.decrementAndGet();
            }
        };

        try (TieringKVOperator operator = new TieringKVOperator(
                kubernetesClient, slowDeleteClient, trackingApplier, "tiering-kv", null)) {
            K8sTieringKVCluster deletingCr = sampleCluster("tiering-kv", "del-race");
            deletingCr.getMetadata().setFinalizers(List.of(TieringKVOperator.FINALIZER));
            deletingCr.getMetadata().setDeletionTimestamp("2026-12-02T00:00:00Z");

            K8sTieringKVCluster concurrentCr = sampleCluster("tiering-kv", "del-race");
            concurrentCr.getMetadata().setFinalizers(List.of(TieringKVOperator.FINALIZER));
            concurrentCr.getMetadata().setDeletionTimestamp("2026-12-02T00:00:00Z");

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var f1 = pool.submit(() -> operator.reconcileNow(deletingCr));
                assertThat(enteredDelete.await(3, TimeUnit.SECONDS)).isTrue();
                // 线程 1 已执行删除 upsert 正在持锁，此时启动线程 2 并发调谐同一 CR，必须阻塞等待而非拿到新锁并发进入
                var f2 = pool.submit(() -> operator.reconcileNow(concurrentCr));
                Thread.sleep(60L);
                assertThat(f2.isDone()).isFalse();
                releaseDelete.countDown();
                f1.get(5, TimeUnit.SECONDS);
                f2.get(5, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertThat(maxConcurrent.get()).isEqualTo(1);
            assertThat(operator.trackedLockCount()).isZero();
        }
    }

    @Test
    void p1_30_and_p1_31_backupScriptValidatesBgsaveManagedPodsHardenedAndStartShIsOneBased() throws Exception {
        K8sTieringKVCluster cluster = sampleCluster("tiering-kv", "hardened");
        cluster.getSpec().setBackupScheduleCron("0 3 * * *");
        K8sActionApplier applier = new K8sActionApplier(kubernetesClient);
        applier.apply(cluster, new OperatorAction(OperatorAction.ActionType.CREATE, "cluster", "create"));

        // 1. 备份 CronJob 脚本必须校验 BGSAVE 返回值（非 '+' 开头 exit 1）
        var cronJob = kubernetesClient.batch().v1().cronjobs()
                .inNamespace("tiering-kv").withName("hardened-backup").get();
        PodSpec backupPodSpec = cronJob.getSpec().getJobTemplate().getSpec().getTemplate().getSpec();
        Container backupContainer = backupPodSpec.getContainers().get(0);
        String script = backupContainer.getArgs().get(0);
        assertThat(script)
                .contains("case \"$bgsave\" in")
                .contains("+*)")
                .contains("BGSAVE failed or timed out")
                .contains("exit 1");
        assertPodHardened(backupPodSpec, backupContainer);

        // 2. 元数据/存储/网关托管 Pod 全部具备 readOnlyRootFilesystem、automountServiceAccountToken=false、/tmp 与 resources
        var metaSts = kubernetesClient.apps().statefulSets()
                .inNamespace("tiering-kv").withName("hardened-meta").get();
        var storageSts = kubernetesClient.apps().statefulSets()
                .inNamespace("tiering-kv").withName("hardened-storage").get();
        var gatewayDep = kubernetesClient.apps().deployments()
                .inNamespace("tiering-kv").withName("hardened-gateway").get();
        assertPodHardened(metaSts.getSpec().getTemplate().getSpec(),
                metaSts.getSpec().getTemplate().getSpec().getContainers().get(0));
        assertPodHardened(storageSts.getSpec().getTemplate().getSpec(),
                storageSts.getSpec().getTemplate().getSpec().getContainers().get(0));
        assertPodHardened(gatewayDep.getSpec().getTemplate().getSpec(),
                gatewayDep.getSpec().getTemplate().getSpec().getContainers().get(0));

        // 3. 三处 start.sh 统一使用 1-based r$(( ${NODE_ID##*-} + 1 ))，根除 storage-3 -> r3 撞号
        var cm = kubernetesClient.configMaps()
                .inNamespace("tiering-kv").withName("hardened-config").get();
        String operatorStartSh = cm.getData().get("start.sh");
        assertThat(operatorStartSh)
                .contains("r$(( ${NODE_ID##*-} + 1 ))")
                .doesNotContain("r${NODE_ID##*-}");

        Path root = repoRoot();
        String helmCm = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-configmap.yaml"), StandardCharsets.UTF_8);
        String nativeCm = Files.readString(
                root.resolve("deploy/kubernetes/tiering-kv/ConfigMap.yaml"), StandardCharsets.UTF_8);
        assertThat(helmCm).contains("r$(( ${NODE_ID##*-} + 1 ))").doesNotContain("r${NODE_ID##*-}");
        assertThat(nativeCm).contains("r$(( ${NODE_ID##*-} + 1 ))").doesNotContain("r${NODE_ID##*-}");
    }

    @Test
    @SuppressWarnings("unchecked")
    void p0_19_p0_20_p0_21_p1_33_and_p2_01_deployAndDocInvariantsHold() throws Exception {
        Path root = repoRoot();

        // P0-19: 三套 Nginx 均配 /api/v1/stream/ 与 proxy_pass_header X-Accel-Buffering;
        for (String rel : List.of(
                "console-web/nginx.conf",
                "deploy/console/nginx-ha.conf",
                "deploy/helm/tiering-kv/templates/console-web-configmap.yaml")) {
            String conf = Files.readString(root.resolve(rel), StandardCharsets.UTF_8);
            assertThat(conf)
                    .as("%s must configure SSE location and pass X-Accel-Buffering", rel)
                    .contains("location /api/v1/stream/")
                    .contains("proxy_pass_header X-Accel-Buffering;")
                    .contains("proxy_buffering off;");
        }

        // P0-20: Helm CRD、RBAC、Prod profile 与 NetworkPolicy
        Path operatorCrd = root.resolve("deploy/operator/tieringkvcluster-crd.yaml");
        Path helmCrd = root.resolve("deploy/helm/tiering-kv/crds/tieringkvcluster-crd.yaml");
        assertThat(Files.exists(helmCrd)).isTrue();
        assertThat(Files.readString(helmCrd, StandardCharsets.UTF_8))
                .isEqualTo(Files.readString(operatorCrd, StandardCharsets.UTF_8));

        String consoleRbac = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/console-server-rbac.yaml"), StandardCharsets.UTF_8);
        assertThat(consoleRbac)
                .contains("kind: ServiceAccount")
                .contains("kind: Role")
                .contains("kind: RoleBinding")
                .contains("tieringkvclusters")
                .doesNotContain("\"delete\"");

        String consoleDep = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/console-server-deployment.yaml"), StandardCharsets.UTF_8);
        assertThat(consoleDep)
                .contains("SPRING_PROFILES_ACTIVE")
                .contains("SPRINGDOC_SWAGGER_UI_ENABLED")
                .contains("automountServiceAccountToken");

        String netPol = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/networkpolicy.yaml"), StandardCharsets.UTF_8);
        assertThat(netPol)
                .contains("allowK8sApiEgress")
                .contains("k8sApiPorts")
                .contains("tieringKv.ports.management");

        // P0-21: docker-compose.prod.yml 对齐 console-server 与 console-server-2 安全基线
        Map<String, Object> prodCompose = new Yaml().load(
                Files.readString(root.resolve("deploy/console/docker-compose.prod.yml"), StandardCharsets.UTF_8));
        Map<String, Object> services = (Map<String, Object>) prodCompose.get("services");
        assertThat(services).containsKeys("console-server", "console-server-2");
        Map<String, Object> cs1 = (Map<String, Object>) services.get("console-server");
        Map<String, Object> cs2 = (Map<String, Object>) services.get("console-server-2");
        assertThat(cs2.get("restart")).isEqualTo(cs1.get("restart"));
        assertThat(cs2.get("mem_limit")).isEqualTo(cs1.get("mem_limit"));
        assertThat(cs2.get("environment")).isEqualTo(cs1.get("environment"));

        // P1-33: Dockerfile.operator 移除 -Xmx512m，启用 -XX:MaxRAMPercentage=70.0 并透传 JAVA_OPTS/OPERATOR_HEALTH_PORT
        String dockerfile = Files.readString(root.resolve("deploy/Dockerfile.operator"), StandardCharsets.UTF_8);
        assertThat(dockerfile)
                .doesNotContain("-Xmx512m")
                .contains("-XX:MaxRAMPercentage=70.0")
                .contains("JAVA_OPTS")
                .contains("OPERATOR_HEALTH_PORT");

        // P2-01: 文档中不再残留错误的 /api/v1/monitor/stream
        for (String doc : List.of("CHANGELOG.md", "README.md", "docs/release/v6.5.0-release-notes.md")) {
            String text = Files.readString(root.resolve(doc), StandardCharsets.UTF_8);
            assertThat(text)
                    .as("%s must use /api/v1/stream/dashboard", doc)
                    .doesNotContain("/api/v1/monitor/stream")
                    .contains("/api/v1/stream/dashboard");
        }
    }

    private static void assertPodHardened(PodSpec podSpec, Container container) {
        assertThat(podSpec.getAutomountServiceAccountToken()).isFalse();
        assertThat(container.getSecurityContext().getReadOnlyRootFilesystem()).isTrue();
        assertThat(container.getSecurityContext().getAllowPrivilegeEscalation()).isFalse();
        assertThat(container.getResources()).isNotNull();
        assertThat(container.getResources().getRequests()).containsKeys("cpu", "memory");
        assertThat(container.getResources().getLimits()).containsKeys("cpu", "memory");
        assertThat(container.getVolumeMounts()).anyMatch(m -> "/tmp".equals(m.getMountPath()));
    }

    private static K8sTieringKVCluster sampleCluster(String namespace, String name) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        meta.setUid("uid-" + namespace + "-" + name);
        meta.setGeneration(1L);
        cluster.setMetadata(meta);
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(1);
        spec.setStorageReplicas(2);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("tiering-kv:v1");
        cluster.setSpec(spec);
        return cluster;
    }
}
