package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.PodTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.tieringkv.operator.OperatorAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 1 Step 1.4 补充证伪测试：覆盖双份 CRD 字节一致与全字段上界、Reconciler/Applier 无 spec 删除、
 * Backup Job 属主守卫、缺失 CR UID 强拒绝，以及 Wave 4 集群模式最小防误用护栏。
 */
@EnableKubernetesMockClient(crud = true)
@Timeout(15)
class Wave1OperatorHardeningFalsificationTest {

    private static final String NAMESPACE = "tiering-kv";

    KubernetesClient kubernetesClient;

    private static Path repoRoot() {
        return Files.exists(Path.of("deploy/operator/tieringkvcluster-crd.yaml"))
                ? Path.of(".")
                : Path.of("..");
    }

    @Test
    @SuppressWarnings("unchecked")
    void m5_p1_02_and_03_bothCrdCopiesByteIdenticalWithRequiredSpecAndReplicaBounds() throws Exception {
        Path root = repoRoot();
        byte[] operatorCrd = Files.readAllBytes(root.resolve("deploy/operator/tieringkvcluster-crd.yaml"));
        byte[] helmCrd = Files.readAllBytes(root.resolve("deploy/helm/tiering-kv/crds/tieringkvcluster-crd.yaml"));
        assertThat(helmCrd)
                .as("Helm CRD copy must stay byte-identical to deploy/operator/tieringkvcluster-crd.yaml")
                .isEqualTo(operatorCrd);

        Map<String, Object> parsed = new Yaml().load(new String(operatorCrd, StandardCharsets.UTF_8));
        Map<String, Object> spec = (Map<String, Object>) parsed.get("spec");
        List<Map<String, Object>> versions = (List<Map<String, Object>>) spec.get("versions");
        Map<String, Object> schema = (Map<String, Object>) versions.get(0).get("schema");
        Map<String, Object> openApi = (Map<String, Object>) schema.get("openAPIV3Schema");
        List<String> rootRequired = (List<String>) openApi.get("required");
        assertThat(rootRequired).as("CRD root schema must require spec").contains("spec");

        Map<String, Object> props = (Map<String, Object>) openApi.get("properties");
        Map<String, Object> specProps = (Map<String, Object>) ((Map<String, Object>) props.get("spec")).get("properties");

        for (String field : List.of("metadataReplicas", "storageReplicas", "gatewayReplicas")) {
            Map<String, Object> fieldSchema = (Map<String, Object>) specProps.get(field);
            assertThat(fieldSchema.get("maximum"))
                    .as("CRD spec.%s must declare positive maximum", field)
                    .isInstanceOf(Number.class);
            assertThat(((Number) fieldSchema.get("maximum")).intValue()).isPositive();
        }
        Map<String, Object> regionIds = (Map<String, Object>) specProps.get("regionIds");
        assertThat(regionIds.get("maxItems")).isInstanceOf(Number.class);
        assertThat(((Number) regionIds.get("maxItems")).intValue()).isPositive();
    }

    @Test
    void m5_p1_03_reconcilerAndApplierHandleSpecLessDeletingClusterCleanly() {
        K8sTieringKVCluster deleting = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setName("specless-direct");
        meta.setNamespace(NAMESPACE);
        meta.setUid("uid-specless-direct");
        meta.setDeletionTimestamp("2026-12-25T00:00:00Z");
        meta.setFinalizers(List.of(K8sActionApplier.FINALIZER));
        deleting.setMetadata(meta);
        deleting.setSpec(null);

        TieringKVReconciler reconciler = new TieringKVReconciler();
        TieringKVReconciler.ReconcileResult result = reconciler.reconcile(deleting);
        assertThat(result.status().getPhase()).isEqualTo("DELETING");
        assertThat(result.actions()).singleElement()
                .extracting(OperatorAction::type)
                .isEqualTo(OperatorAction.ActionType.DELETE);

        K8sActionApplier applier = new K8sActionApplier(kubernetesClient);
        applier.apply(deleting, result.actions().get(0));
    }

    @Test
    void m5_p1_04_ownershipGuardProtectsForeignJobsAndRejectsMissingUid() {
        String clusterName = "jobown";
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(clusterName);
        meta.setNamespace(NAMESPACE);
        meta.setUid("uid-" + clusterName);
        meta.setGeneration(1L);
        meta.setAnnotations(Map.of(K8sActionApplier.BACKUP_REQUEST_ANNOTATION, "req-foreign"));
        cluster.setMetadata(meta);
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(3);
        spec.setStorageReplicas(2);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("tiering-kv:v1");
        cluster.setSpec(spec);

        String jobName = K8sActionApplier.backupJobName(cluster, "req-foreign");
        Job foreignJob = new JobBuilder()
                .withApiVersion("batch/v1")
                .withKind("Job")
                .withMetadata(new ObjectMetaBuilder()
                        .withName(jobName)
                        .withNamespace(NAMESPACE)
                        .withLabels(Map.of("tieringkv.io/cluster", clusterName, "owner", "foreign"))
                        .build())
                .withSpec(new JobSpecBuilder()
                        .withTemplate(new PodTemplateSpecBuilder()
                                .withSpec(new PodSpecBuilder()
                                        .withRestartPolicy("Never")
                                        .withContainers(new ContainerBuilder()
                                                .withName("foreign")
                                                .withImage("foreign:1")
                                                .build())
                                        .build())
                                .build())
                        .build())
                .withStatus(new JobStatusBuilder().withSucceeded(1).build())
                .build();
        kubernetesClient.batch().v1().jobs().inNamespace(NAMESPACE).resource(foreignJob).create();

        K8sActionApplier applier = new K8sActionApplier(kubernetesClient);

        // 1) ensureBackupJob 遇到同名无属主 Job 必须拒绝而非静默复用
        assertThatThrownBy(() -> applier.apply(cluster,
                new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup:req-foreign", "backup")))
                .isInstanceOf(IllegalStateException.class);

        // 2) observeBackupJob 不得把非本 CR 属主的同名 Job 状态回填为集群备份成功
        K8sTieringKVClusterStatus observed = applier.observe(cluster);
        assertThat(observed.getLastBackupStatus()).isNull();

        // 3) DELETE 即使标签命中 tieringkv.io/cluster=<cluster>，也不得删除无属主 Job
        applier.apply(cluster, new OperatorAction(OperatorAction.ActionType.DELETE, "cluster", "delete"));
        Job surviving = kubernetesClient.batch().v1().jobs().inNamespace(NAMESPACE).withName(jobName).get();
        assertThat(surviving).isNotNull();
        assertThat(surviving.getMetadata().getLabels()).containsEntry("owner", "foreign");

        // 4) 缺失 metadata.uid 的 CR 必须被 K8sActionApplier.apply 拒绝（Decision D3=A）
        K8sTieringKVCluster missingUid = new K8sTieringKVCluster();
        ObjectMeta noUidMeta = new ObjectMeta();
        noUidMeta.setName("nouid");
        noUidMeta.setNamespace(NAMESPACE);
        missingUid.setMetadata(noUidMeta);
        missingUid.setSpec(spec);
        assertThatThrownBy(() -> applier.apply(missingUid,
                new OperatorAction(OperatorAction.ActionType.CREATE, "cluster", "create")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("uid");
    }

    @Test
    void wave4GuardrailHelmDefaultsStandaloneAndWarnsClusterExperimental() throws Exception {
        Path root = repoRoot();
        String values = Files.readString(root.resolve("deploy/helm/tiering-kv/values.yaml"), StandardCharsets.UTF_8);
        String notes = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/NOTES.txt"), StandardCharsets.UTF_8);

        assertThat(values).contains("mode: standalone").containsIgnoringCase("experimental");
        assertThat(notes).containsIgnoringCase("experimental");
    }
}
