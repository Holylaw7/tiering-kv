package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.tieringkv.operator.OperatorAction;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 5A-1（ADR-0381）证伪测试：
 * <ul>
 *   <li>验证 CRD {@code spec.backupRetentionHours} 真实接线至 CronJob 与按需 Job 的 {@code ttlSecondsAfterFinished}，
 *       且修改留存时长触发增量更新、稳态保持零 edit 写请求；</li>
 *   <li>验证 Helm Chart 模板防闲置 PVC 守卫、HA 本地备份 fail 阻断、optional secret key、Cluster PDB、
 *       Wave 4 全参数与升级版 {@code scripts/version-check.sh} 严格 LF-only。</li>
 * </ul>
 */
@EnableKubernetesMockClient(crud = true)
class Wave5A1HelmAndOperatorFalsificationTest {

    KubernetesMockServer mockServer;
    KubernetesClient k8sClient;

    private static K8sTieringKVCluster clusterWithRetention(String name, long retentionHours, String requestId) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        var metaBuilder = new ObjectMetaBuilder()
                .withName(name)
                .withNamespace("tiering-kv")
                .withUid("uid-" + name)
                .withGeneration(1L)
                .withFinalizers(K8sActionApplier.FINALIZER);
        if (requestId != null) {
            metaBuilder.withAnnotations(Map.of(K8sActionApplier.BACKUP_REQUEST_ANNOTATION, requestId));
        }
        cluster.setMetadata(metaBuilder.build());
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(1);
        spec.setStorageReplicas(2);
        spec.setGatewayReplicas(1);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("ghcr.io/holylaw7/tiering-kv:v6.5.2");
        spec.setBackupScheduleCron("0 2 * * *");
        spec.setBackupRetentionHours(retentionHours);
        cluster.setSpec(spec);
        return cluster;
    }

    @Test
    void backupRetentionHoursWiresToCronJobAndOnDemandJobWithIdempotentReconcile() {
        assertThat(K8sActionApplier.backupJobTtlSeconds(null)).isEqualTo(86400);
        assertThat(K8sActionApplier.backupJobTtlSeconds(clusterWithRetention("def", 0, null))).isEqualTo(86400);
        assertThat(K8sActionApplier.backupJobTtlSeconds(clusterWithRetention("wk", 168, null))).isEqualTo(604800);
        assertThat(K8sActionApplier.backupJobTtlSeconds(clusterWithRetention("huge", Long.MAX_VALUE, null)))
                .isEqualTo(Integer.MAX_VALUE);

        K8sActionApplier applier = new K8sActionApplier(k8sClient);
        K8sTieringKVCluster cluster = clusterWithRetention("ret", 72, "req-1");
        applier.apply(cluster, new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup", "init"));

        CronJob cj = k8sClient.batch().v1().cronjobs().inNamespace("tiering-kv").withName("ret-backup").get();
        assertThat(cj).isNotNull();
        assertThat(cj.getSpec().getJobTemplate().getSpec().getTtlSecondsAfterFinished()).isEqualTo(72 * 3600);

        Job job = k8sClient.batch().v1().jobs().inNamespace("tiering-kv")
                .withName(K8sActionApplier.backupJobName(cluster, "req-1")).get();
        assertThat(job).isNotNull();
        assertThat(job.getSpec().getTtlSecondsAfterFinished()).isEqualTo(72 * 3600);

        // 稳态重复调谐不发起 CronJob.edit()（仅 1 次 GET CronJob + 1 次 GET Job）
        int beforeSteady = mockServer.getRequestCount();
        applier.apply(cluster, new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup", "steady"));
        assertThat(mockServer.getRequestCount() - beforeSteady).isEqualTo(2);

        // 修改 spec.backupRetentionHours 后必须触发 CronJob 更新
        cluster.getSpec().setBackupRetentionHours(168);
        applier.apply(cluster, new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup", "update-ttl"));
        CronJob updated = k8sClient.batch().v1().cronjobs().inNamespace("tiering-kv").withName("ret-backup").get();
        assertThat(updated.getSpec().getJobTemplate().getSpec().getTtlSecondsAfterFinished()).isEqualTo(168 * 3600);
    }

    @Test
    void helmTemplatesAndVersionCheckEnforceAdr0381Guards() throws Exception {
        Path root = Files.exists(Path.of("deploy/helm/tiering-kv/values.yaml"))
                ? Path.of(".")
                : Path.of("..");

        String helpers = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/_helpers.tpl"),
                StandardCharsets.UTF_8);
        assertThat(helpers)
                .contains("rewriteBatchedStatements=true")
                .contains("tiering-kv.consoleBackupPvcEnabled")
                .contains("tiering-kv.validateHaBackup")
                .contains("tiering-kv.tieringKvJavaOpts")
                .contains("fail \"consoleServer.replicaCount >= 2");

        String pvcTpl = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/console-server-backup-pvc.yaml"),
                StandardCharsets.UTF_8);
        assertThat(pvcTpl).contains("tiering-kv.consoleBackupPvcEnabled").contains("kind: PersistentVolumeClaim");

        String pdbTpl = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-pdb.yaml"),
                StandardCharsets.UTF_8);
        assertThat(pdbTpl).contains("pdbMinAvailable").contains("kind: PodDisruptionBudget");

        String archiveSecretTpl = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-archive-secret.yaml"),
                StandardCharsets.UTF_8);
        assertThat(archiveSecretTpl).contains("tiering-kv.archiveSecretName");

        String depTpl = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/console-server-deployment.yaml"),
                StandardCharsets.UTF_8);
        assertThat(depTpl)
                .contains("tiering-kv.validateHaBackup")
                .contains("optional: true")
                .contains("optional: {{ not .Values.consoleServer.security.requireEncryptionInProd }}")
                .contains("CONSOLE_JWT_CACHE_TTL_MS")
                .contains("CONSOLE_STREAM_ENABLED")
                .contains("CONSOLE_K8S_FANOUT_TIMEOUT_MS")
                .contains("CONSOLE_DB_MAX_POOL_SIZE")
                .contains("emitterTimeoutMs | int64 | quote");

        String stsTpl = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-statefulset.yaml"),
                StandardCharsets.UTF_8);
        assertThat(stsTpl).contains("mountPath: /app/logs");

        String cmTpl = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-configmap.yaml"),
                StandardCharsets.UTF_8);
        assertThat(cmTpl)
                .contains("memoryLimitBytes | int64")
                .contains("maxSegmentBytes | int64");

        // scripts/version-check.sh 必须使用 grep -Fq、覆盖 Helm/Operator 且严格 LF-only
        Path vcPath = root.resolve("scripts/version-check.sh");
        byte[] raw = Files.readAllBytes(vcPath);
        for (byte b : raw) {
            assertThat(b).as("scripts/version-check.sh must be LF-only").isNotEqualTo((byte) '\r');
        }
        String vc = new String(raw, StandardCharsets.UTF_8);
        assertThat(vc)
                .contains("grep -Fq")
                .contains("deploy/helm/tiering-kv/Chart.yaml")
                .contains("deploy/operator/sample.yaml");
    }
}
