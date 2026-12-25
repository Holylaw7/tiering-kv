package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.PodTemplateSpecBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.tieringkv.config.CredentialProbe;
import io.tieringkv.console.ConsoleApi;
import io.tieringkv.console.rest.ConsoleRestServer;
import io.tieringkv.operator.OperatorAction;
import io.tieringkv.operator.OperatorPlanner;
import io.tieringkv.operator.TieringKVClusterSpec;
import io.tieringkv.operator.TieringKVClusterStatus;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave D2 Operator 与脚本卫生证伪测试：覆盖 P1-29 / P1-32 / P1-35。
 */
@EnableKubernetesMockClient(crud = true)
class WaveD2OperatorAndHygieneFalsificationTest {

    KubernetesMockServer mockServer;
    KubernetesClient k8sClient;

    private static K8sTieringKVCluster sampleCluster(String name, String backupCron, int gatewayReplicas) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        cluster.setMetadata(new ObjectMetaBuilder()
                .withName(name)
                .withNamespace("tiering-kv")
                .withUid("uid-" + name)
                .withGeneration(1L)
                .withFinalizers(K8sActionApplier.FINALIZER)
                .build());
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(1);
        spec.setStorageReplicas(2);
        spec.setGatewayReplicas(gatewayReplicas);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("ghcr.io/holylaw7/tiering-kv:v6.5.1");
        spec.setBackupScheduleCron(backupCron);
        cluster.setSpec(spec);
        K8sTieringKVClusterStatus st = new K8sTieringKVClusterStatus();
        st.setReadyMetadata(1);
        st.setReadyStorage(2);
        st.setReadyGateway(gatewayReplicas);
        st.setObservedGeneration(1L);
        st.setPhase("READY");
        st.setLastAction("TRIGGER_BACKUP:backup");
        cluster.setStatus(st);
        return cluster;
    }

    @Test
    void p1_29_gatewayDriftTriggersScaleActionAndSteadyStateSkipsRedundantWrites() {
        // 1. Gateway 归零时 OperatorPlanner 必须发出 SCALE_UP:gateway，防止 CR 永久卡死 UPGRADING
        OperatorPlanner planner = new OperatorPlanner();
        TieringKVClusterSpec spec = new TieringKVClusterSpec(1, 2, List.of("r1", "r2"), "v1", null, 168);
        TieringKVClusterStatus drifted = new TieringKVClusterStatus(1, 2, 0, 1L, "NOOP");
        List<OperatorAction> actions = planner.plan(spec, drifted, 1L, 1);
        assertThat(actions).anySatisfy(a -> {
            assertThat(a.type()).isEqualTo(OperatorAction.ActionType.SCALE_UP);
            assertThat(a.target()).isEqualTo("gateway");
        });

        // 2. 稳态重复 reconcile（开启 backupScheduleCron）不得再发起 CronJob.edit() 或 updateStatus() 写风暴
        K8sTieringKVCluster cluster = sampleCluster("steady", "0 2 * * *", 1);
        K8sActionApplier applier = new K8sActionApplier(k8sClient);

        // 首次触发备份计划创建 CronJob
        applier.apply(cluster, new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup", "init"));
        CronJob created = k8sClient.batch().v1().cronjobs().inNamespace("tiering-kv").withName("steady-backup").get();
        assertThat(created).isNotNull();
        int requestsBeforeSecondApply = mockServer.getRequestCount();

        // 二次稳态 apply：只 GET 校验，不再发送 PUT/PATCH edit 请求
        applier.apply(cluster, new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup", "steady"));
        int requestsAfterSecondApply = mockServer.getRequestCount();
        assertThat(requestsAfterSecondApply - requestsBeforeSecondApply).isEqualTo(1);

        // TieringKVOperator 稳态 reconcileNow：状态完全一致时跳过 client.updateStatus()
        AtomicInteger statusWrites = new AtomicInteger();
        OperatorClient countingClient = new OperatorClient() {
            @Override
            public void upsert(K8sTieringKVCluster resource) {
            }

            @Override
            public void updateStatus(K8sTieringKVCluster resource) {
                statusWrites.incrementAndGet();
            }
        };
        ActionApplier stubApplier = new ActionApplier() {
            @Override
            public void apply(K8sTieringKVCluster resource, OperatorAction action) {
            }

            @Override
            public K8sTieringKVClusterStatus observe(K8sTieringKVCluster resource) {
                return resource.getStatus();
            }
        };
        try (TieringKVOperator operator = new TieringKVOperator(k8sClient, countingClient, stubApplier)) {
            // 首次将内部状态机推进到 READY
            operator.reconcileNow(cluster);
            operator.reconcileNow(cluster);
            int beforeSteady = statusWrites.get();
            // 连续 3 次稳态 resync 均不得写 status
            operator.reconcileNow(cluster);
            operator.reconcileNow(cluster);
            operator.reconcileNow(cluster);
            assertThat(statusWrites.get()).isEqualTo(beforeSteady);
        }
    }

    @Test
    void p1_32_consoleRestServerShutsDownExecutorAndCredentialProbePreservesInterrupt() throws Exception {
        ConsoleRestServer rest = new ConsoleRestServer(0, null);
        rest.start();
        rest.close();
        // 关闭后等待短暂退出，不应残留非守护 console-rest 线程
        Thread.sleep(50);
        boolean anyRunningConsoleRest = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().startsWith("console-rest-") && t.isAlive());
        assertThat(anyRunningConsoleRest).isFalse();

        // CredentialProbe 中断线程时必须保留中断标志位
        var prober = CredentialProbe.realHttpProber(2000L);
        Thread.currentThread().interrupt();
        try {
            boolean ok = prober.reachable("http://127.0.0.1:1/healthz", 2000L);
            assertThat(ok).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // 清理测试线程中断位
        }

        // TieringKVOperator 托管生命周期遇健康端口冲突时安全关闭不抛泄漏
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            assertThatThrownBy(() -> TieringKVOperator.runWithManagedLifecycle(
                    k8sClient, "tiering-kv", occupied.getLocalPort(), false, "tiering-kv", "lease", 15))
                    .isInstanceOf(Exception.class);
        }
    }

    @Test
    void p1_35_composeUsesMysqlPwdAndEditedScriptsAreLfOnly() throws Exception {
        Path root = Files.exists(Path.of("deploy/console/docker-compose.yml"))
                ? Path.of(".")
                : Path.of("..");

        String compose = Files.readString(root.resolve("deploy/console/docker-compose.yml"), StandardCharsets.UTF_8);
        assertThat(compose).contains("MYSQL_PWD=");
        assertThat(compose).doesNotContain("\"-p${MYSQL_ROOT_PASSWORD");

        for (String script : List.of(
                "scripts/kind-e2e.sh",
                "scripts/sbom.sh",
                "scripts/verify-s3-pitr-smoke.sh",
                "scripts/kind-operator-e2e.sh")) {
            byte[] raw = Files.readAllBytes(root.resolve(script));
            for (byte b : raw) {
                assertThat(b).as("script %s must be LF-only (no CR)", script).isNotEqualTo((byte) '\r');
            }
        }
        String pitrSmoke = Files.readString(root.resolve("scripts/verify-s3-pitr-smoke.sh"), StandardCharsets.UTF_8);
        assertThat(pitrSmoke).doesNotContain("chmod 777").doesNotContain("chmod -R 777");
    }
}
