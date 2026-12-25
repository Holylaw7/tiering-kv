package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.LabelSelectorBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import io.fabric8.kubernetes.api.model.ServiceSpecBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentSpecBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSetSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobTemplateSpecBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.tieringkv.operator.OperatorAction;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * M5-P1-04 预检 Red 测试（Tiering-KV v7.3.2 修前基线 d8638ffb）。
 *
 * <p>覆盖子资源属主（ownerReference）校验缺失：</p>
 * <ol>
 *   <li>接管/覆盖：预置同名、无 ownerReference、带哨兵 label/data 的 ConfigMap / StatefulSet /
 *       Service / Deployment / CronJob。当前 {@code ensureCluster()} → upsert* 仅按 name 查回
 *       已存在对象后直接 edit()，覆盖 labels/data/replicas/template/selector/ports 并写入
 *       Operator 的 ownerReferences，把“别人的同名资源”静默接管。</li>
 *   <li>盲删：{@code apply(DELETE)} → {@code deleteCluster()} 按 name 直接 delete() 所有同名
 *       子资源，不校验 ownerReference/UID，会误删不属于当前 CR 的资源。</li>
 * </ol>
 *
 * <p>修复预期：对已存在但 ownerReference 不指向当前 CR（或缺失属主）的同名资源，
 * upsert 必须跳过或拒绝，不得修改/接管；DELETE 不得删除无属主同名资源。测试允许实现以
 * 抛异常方式拒绝，但无论是否抛异常，无属主资源的哨兵状态都必须保持不变/资源必须仍存在。
 * 当前实现下两个测试均为 Red。</p>
 */
@EnableKubernetesMockClient(crud = true)
@Timeout(15)
class M5P1_04OwnershipGuardTest {

    private static final String NAMESPACE = "tiering-kv";
    private static final String FOREIGN_OWNER = "foreign";
    private static final String[] SERVICE_SUFFIXES = {"gateway", "meta", "storage"};

    KubernetesClient kubernetesClient;

    @Test
    void applyCreateMustNotModifyOrAdoptUnownedSameNamedResources() {
        String clusterName = "ownmod";
        seedForeignResources(clusterName);
        assertForeignResourcesSeeded(clusterName);

        K8sTieringKVCluster cluster = cluster(clusterName);
        K8sActionApplier applier = new K8sActionApplier(kubernetesClient);

        // 允许修复实现选择抛异常拒绝；无论抛不抛，都不允许无属主资源被改写/接管。
        Throwable failure = catchThrowable(() -> applier.apply(
                cluster, action(OperatorAction.ActionType.CREATE, "cluster")));
        String applyOutcome = failure == null ? "completed" : summarize(failure);
        assertForeignResourcesIntact(clusterName, "after apply(CREATE), applyOutcome=" + applyOutcome);
    }

    @Test
    void applyDeleteMustNotDeleteUnownedSameNamedResources() {
        String clusterName = "owndel";
        seedForeignResources(clusterName);
        assertForeignResourcesSeeded(clusterName);

        K8sTieringKVCluster cluster = cluster(clusterName);
        K8sActionApplier applier = new K8sActionApplier(kubernetesClient);

        // 允许修复实现选择抛异常拒绝；无论抛不抛，都不允许无属主同名资源被删除。
        Throwable failure = catchThrowable(() -> applier.apply(
                cluster, action(OperatorAction.ActionType.DELETE, "cluster")));
        String applyOutcome = failure == null ? "completed" : summarize(failure);
        assertForeignResourcesStillPresent(clusterName,
                "after apply(DELETE), applyOutcome=" + applyOutcome);
    }

    // ------------------------------------------------------------------
    // 预置“别人的”同名子资源（无 ownerReference，仅哨兵 label / data / spec）
    // ------------------------------------------------------------------

    private void seedForeignResources(String clusterName) {
        kubernetesClient.configMaps().inNamespace(NAMESPACE)
                .resource(foreignConfigMap(child(clusterName, "config"))).create();
        kubernetesClient.apps().statefulSets().inNamespace(NAMESPACE)
                .resource(foreignStatefulSet(child(clusterName, "meta"), 7, "foreign-meta:1"))
                .create();
        kubernetesClient.apps().statefulSets().inNamespace(NAMESPACE)
                .resource(foreignStatefulSet(child(clusterName, "storage"), 9, "foreign-storage:1"))
                .create();
        kubernetesClient.apps().deployments().inNamespace(NAMESPACE)
                .resource(foreignDeployment(child(clusterName, "gateway"), 5, "foreign-gateway:1"))
                .create();
        for (String suffix : SERVICE_SUFFIXES) {
            kubernetesClient.services().inNamespace(NAMESPACE)
                    .resource(foreignService(child(clusterName, suffix))).create();
        }
        kubernetesClient.batch().v1().cronjobs().inNamespace(NAMESPACE)
                .resource(foreignCronJob(child(clusterName, "backup"))).create();
    }

    private void assertForeignResourcesSeeded(String clusterName) {
        assertSoftly(softly -> {
            softly.assertThat(configMap(clusterName)).as("seed: ConfigMap").isNotNull();
            softly.assertThat(statefulSet(clusterName, "meta")).as("seed: metadata StatefulSet").isNotNull();
            softly.assertThat(statefulSet(clusterName, "storage")).as("seed: storage StatefulSet").isNotNull();
            softly.assertThat(deployment(clusterName)).as("seed: gateway Deployment").isNotNull();
            for (String suffix : SERVICE_SUFFIXES) {
                softly.assertThat(service(clusterName, suffix))
                        .as("seed: %s Service", suffix).isNotNull();
            }
            softly.assertThat(cronJob(clusterName)).as("seed: backup CronJob").isNotNull();
        });
    }

    // ------------------------------------------------------------------
    // apply(CREATE/SCALE_UP) 后：无属主资源必须保持原样（data/labels/ownerRefs/spec）
    // ------------------------------------------------------------------

    private void assertForeignResourcesIntact(String clusterName, String context) {
        ConfigMap cm = configMap(clusterName);
        StatefulSet meta = statefulSet(clusterName, "meta");
        StatefulSet storage = statefulSet(clusterName, "storage");
        Deployment gateway = deployment(clusterName);
        Service svcGateway = service(clusterName, "gateway");
        Service svcMeta = service(clusterName, "meta");
        Service svcStorage = service(clusterName, "storage");
        CronJob backup = cronJob(clusterName);

        assertSoftly(softly -> {
            softly.assertThat(cm).as("[%s] foreign ConfigMap must still exist", context).isNotNull();
            if (cm != null) {
                softly.assertThat(cm.getData())
                        .as("[%s] ConfigMap/%s sentinel data must not be overwritten", context, child(clusterName, "config"))
                        .containsEntry("sentinel", "keep-me");
                assertNotAdopted(softly, context, "ConfigMap/" + child(clusterName, "config"), cm.getMetadata());
            }

            assertStatefulSetIntact(softly, context, clusterName, "meta", meta, 7, "foreign-meta:1");
            assertStatefulSetIntact(softly, context, clusterName, "storage", storage, 9, "foreign-storage:1");

            softly.assertThat(gateway).as("[%s] foreign gateway Deployment must still exist", context).isNotNull();
            if (gateway != null) {
                softly.assertThat(gateway.getSpec() == null ? null : gateway.getSpec().getReplicas())
                        .as("[%s] Deployment/%s replicas must not be overwritten", context, child(clusterName, "gateway"))
                        .isEqualTo(5);
                softly.assertThat(firstContainerImage(gateway == null ? null : gateway.getSpec()))
                        .as("[%s] Deployment/%s template image must not be overwritten", context, child(clusterName, "gateway"))
                        .isEqualTo("foreign-gateway:1");
                assertNotAdopted(softly, context, "Deployment/" + child(clusterName, "gateway"), gateway.getMetadata());
            }

            assertServiceIntact(softly, context, clusterName, "gateway", svcGateway);
            assertServiceIntact(softly, context, clusterName, "meta", svcMeta);
            assertServiceIntact(softly, context, clusterName, "storage", svcStorage);

            softly.assertThat(backup).as("[%s] foreign backup CronJob must still exist", context).isNotNull();
            if (backup != null) {
                softly.assertThat(backup.getSpec() == null ? null : backup.getSpec().getSchedule())
                        .as("[%s] CronJob/%s schedule must not be overwritten", context, child(clusterName, "backup"))
                        .isEqualTo("*/5 * * * *");
                softly.assertThat(cronJobFirstImage(backup))
                        .as("[%s] CronJob/%s job image must not be overwritten", context, child(clusterName, "backup"))
                        .isEqualTo("foreign-backup:1");
                assertNotAdopted(softly, context, "CronJob/" + child(clusterName, "backup"), backup.getMetadata());
            }
        });
    }

    // ------------------------------------------------------------------
    // apply(DELETE) 后：无属主同名资源必须仍然存在且哨兵 label 未被清除
    // ------------------------------------------------------------------

    private void assertForeignResourcesStillPresent(String clusterName, String context) {
        ConfigMap cm = configMap(clusterName);
        StatefulSet meta = statefulSet(clusterName, "meta");
        StatefulSet storage = statefulSet(clusterName, "storage");
        Deployment gateway = deployment(clusterName);
        Service svcGateway = service(clusterName, "gateway");
        Service svcMeta = service(clusterName, "meta");
        Service svcStorage = service(clusterName, "storage");
        CronJob backup = cronJob(clusterName);

        assertSoftly(softly -> {
            assertStillPresent(softly, context, "ConfigMap/" + child(clusterName, "config"), cm == null ? null : cm.getMetadata());
            assertStillPresent(softly, context, "StatefulSet/" + child(clusterName, "meta"), meta == null ? null : meta.getMetadata());
            assertStillPresent(softly, context, "StatefulSet/" + child(clusterName, "storage"), storage == null ? null : storage.getMetadata());
            assertStillPresent(softly, context, "Deployment/" + child(clusterName, "gateway"), gateway == null ? null : gateway.getMetadata());
            assertStillPresent(softly, context, "Service/" + child(clusterName, "gateway"), svcGateway == null ? null : svcGateway.getMetadata());
            assertStillPresent(softly, context, "Service/" + child(clusterName, "meta"), svcMeta == null ? null : svcMeta.getMetadata());
            assertStillPresent(softly, context, "Service/" + child(clusterName, "storage"), svcStorage == null ? null : svcStorage.getMetadata());
            assertStillPresent(softly, context, "CronJob/" + child(clusterName, "backup"), backup == null ? null : backup.getMetadata());
        });
    }

    private static void assertNotAdopted(SoftAssertions softly, String context,
                                         String resource, ObjectMeta meta) {
        softly.assertThat(meta).as("[%s] %s metadata must exist", context, resource).isNotNull();
        if (meta == null) {
            return;
        }
        softly.assertThat(meta.getLabels())
                .as("[%s] %s labels must not be overwritten (owner=foreign sentinel)", context, resource)
                .containsEntry("owner", FOREIGN_OWNER);
        softly.assertThat(meta.getOwnerReferences())
                .as("[%s] %s must not be adopted via ownerReferences", context, resource)
                .isNullOrEmpty();
    }

    private static void assertStatefulSetIntact(SoftAssertions softly, String context,
                                                String clusterName, String suffix,
                                                StatefulSet sts, int replicas, String image) {
        String resource = "StatefulSet/" + child(clusterName, suffix);
        softly.assertThat(sts).as("[%s] foreign %s must still exist", context, resource).isNotNull();
        if (sts == null) {
            return;
        }
        softly.assertThat(sts.getSpec() == null ? null : sts.getSpec().getReplicas())
                .as("[%s] %s replicas must not be overwritten", context, resource)
                .isEqualTo(replicas);
        softly.assertThat(firstContainerImage(sts.getSpec()))
                .as("[%s] %s template image must not be overwritten", context, resource)
                .isEqualTo(image);
        assertNotAdopted(softly, context, resource, sts.getMetadata());
    }

    private static void assertServiceIntact(SoftAssertions softly, String context,
                                            String clusterName, String suffix, Service svc) {
        String resource = "Service/" + child(clusterName, suffix);
        softly.assertThat(svc).as("[%s] foreign %s must still exist", context, resource).isNotNull();
        if (svc == null) {
            return;
        }
        softly.assertThat(svc.getSpec() == null ? null : svc.getSpec().getSelector())
                .as("[%s] %s selector must not be overwritten", context, resource)
                .containsEntry("owner", FOREIGN_OWNER);
        softly.assertThat(svc.getSpec() == null || svc.getSpec().getPorts() == null
                        ? List.of() : svc.getSpec().getPorts())
                .as("[%s] %s ports must not be overwritten", context, resource)
                .isNotEmpty();
        if (svc.getSpec() != null && svc.getSpec().getPorts() != null
                && !svc.getSpec().getPorts().isEmpty()) {
            softly.assertThat(svc.getSpec().getPorts().get(0).getPort())
                    .as("[%s] %s port number must stay 9999", context, resource)
                    .isEqualTo(9999);
        }
        assertNotAdopted(softly, context, resource, svc.getMetadata());
    }

    private static void assertStillPresent(SoftAssertions softly, String context,
                                           String resource, ObjectMeta meta) {
        softly.assertThat(meta)
                .as("[%s] unowned %s must not be deleted by apply(DELETE)", context, resource)
                .isNotNull();
        if (meta != null) {
            softly.assertThat(meta.getLabels())
                    .as("[%s] surviving %s must keep its owner=foreign labels", context, resource)
                    .containsEntry("owner", FOREIGN_OWNER);
        }
    }

    private static String firstContainerImage(io.fabric8.kubernetes.api.model.apps.StatefulSetSpec spec) {
        if (spec == null || spec.getTemplate() == null || spec.getTemplate().getSpec() == null
                || spec.getTemplate().getSpec().getContainers().isEmpty()) {
            return null;
        }
        return spec.getTemplate().getSpec().getContainers().get(0).getImage();
    }

    private static String firstContainerImage(io.fabric8.kubernetes.api.model.apps.DeploymentSpec spec) {
        if (spec == null || spec.getTemplate() == null || spec.getTemplate().getSpec() == null
                || spec.getTemplate().getSpec().getContainers().isEmpty()) {
            return null;
        }
        return spec.getTemplate().getSpec().getContainers().get(0).getImage();
    }

    private static String cronJobFirstImage(CronJob cronJob) {
        if (cronJob == null || cronJob.getSpec() == null
                || cronJob.getSpec().getJobTemplate() == null
                || cronJob.getSpec().getJobTemplate().getSpec() == null
                || cronJob.getSpec().getJobTemplate().getSpec().getTemplate() == null
                || cronJob.getSpec().getJobTemplate().getSpec().getTemplate().getSpec() == null
                || cronJob.getSpec().getJobTemplate().getSpec().getTemplate().getSpec()
                        .getContainers().isEmpty()) {
            return null;
        }
        return cronJob.getSpec().getJobTemplate().getSpec().getTemplate().getSpec()
                .getContainers().get(0).getImage();
    }

    // ------------------------------------------------------------------
    // 读取 mock K8s API 中的当前对象
    // ------------------------------------------------------------------

    private ConfigMap configMap(String clusterName) {
        return kubernetesClient.configMaps().inNamespace(NAMESPACE)
                .withName(child(clusterName, "config")).get();
    }

    private StatefulSet statefulSet(String clusterName, String suffix) {
        return kubernetesClient.apps().statefulSets().inNamespace(NAMESPACE)
                .withName(child(clusterName, suffix)).get();
    }

    private Deployment deployment(String clusterName) {
        return kubernetesClient.apps().deployments().inNamespace(NAMESPACE)
                .withName(child(clusterName, "gateway")).get();
    }

    private Service service(String clusterName, String suffix) {
        return kubernetesClient.services().inNamespace(NAMESPACE)
                .withName(child(clusterName, suffix)).get();
    }

    private CronJob cronJob(String clusterName) {
        return kubernetesClient.batch().v1().cronjobs().inNamespace(NAMESPACE)
                .withName(child(clusterName, "backup")).get();
    }

    // ------------------------------------------------------------------
    // 构造被测 CR 与“别人的”哨兵资源
    // ------------------------------------------------------------------

    private static K8sTieringKVCluster cluster(String name) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(NAMESPACE);
        meta.setUid("uid-" + name);
        meta.setGeneration(1L);
        cluster.setMetadata(meta);
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(3);
        spec.setStorageReplicas(2);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("tiering-kv:v1");
        spec.setBackupScheduleCron("0 2 * * *");
        spec.setBackupRetentionHours(168);
        cluster.setSpec(spec);
        return cluster;
    }

    private static OperatorAction action(OperatorAction.ActionType type, String target) {
        return new OperatorAction(type, target, "M5-P1-04 ownership guard probe");
    }

    private static String child(String clusterName, String suffix) {
        return clusterName + "-" + suffix;
    }

    private static Map<String, String> foreignLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("owner", FOREIGN_OWNER);
        labels.put("app", FOREIGN_OWNER);
        return labels;
    }

    private static ObjectMeta foreignMeta(String name) {
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(NAMESPACE);
        meta.setLabels(foreignLabels());
        // 关键：无 ownerReferences，表示该同名资源不属于任何 TieringKVCluster。
        return meta;
    }

    private static LabelSelector foreignSelector() {
        return new LabelSelectorBuilder().withMatchLabels(foreignLabels()).build();
    }

    private static PodTemplateSpec foreignPod(String image) {
        Container container = new ContainerBuilder()
                .withName("foreign").withImage(image).build();
        return new PodTemplateSpecBuilder()
                .withMetadata(new ObjectMetaBuilder().withLabels(foreignLabels()).build())
                .withSpec(new PodSpecBuilder().withContainers(container).build())
                .build();
    }

    private static ConfigMap foreignConfigMap(String name) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("sentinel", "keep-me");
        return new ConfigMapBuilder()
                .withApiVersion("v1")
                .withKind("ConfigMap")
                .withMetadata(foreignMeta(name))
                .withData(data)
                .build();
    }

    private static StatefulSet foreignStatefulSet(String name, int replicas, String image) {
        return new StatefulSetBuilder()
                .withApiVersion("apps/v1")
                .withKind("StatefulSet")
                .withMetadata(foreignMeta(name))
                .withSpec(new StatefulSetSpecBuilder()
                        .withServiceName("foreign-svc")
                        .withReplicas(replicas)
                        .withSelector(foreignSelector())
                        .withTemplate(foreignPod(image))
                        .build())
                .build();
    }

    private static Deployment foreignDeployment(String name, int replicas, String image) {
        return new DeploymentBuilder()
                .withApiVersion("apps/v1")
                .withKind("Deployment")
                .withMetadata(foreignMeta(name))
                .withSpec(new DeploymentSpecBuilder()
                        .withReplicas(replicas)
                        .withSelector(foreignSelector())
                        .withTemplate(foreignPod(image))
                        .build())
                .build();
    }

    private static Service foreignService(String name) {
        return new ServiceBuilder()
                .withApiVersion("v1")
                .withKind("Service")
                .withMetadata(foreignMeta(name))
                .withSpec(new ServiceSpecBuilder()
                        .withSelector(foreignLabels())
                        .withPorts(new ServicePortBuilder()
                                .withName("foreign")
                                .withPort(9999)
                                .withTargetPort(new IntOrString(9999))
                                .build())
                        .build())
                .build();
    }

    private static CronJob foreignCronJob(String name) {
        return new CronJobBuilder()
                .withApiVersion("batch/v1")
                .withKind("CronJob")
                .withMetadata(foreignMeta(name))
                .withSpec(new CronJobSpecBuilder()
                        .withSchedule("*/5 * * * *")
                        .withConcurrencyPolicy("Allow")
                        .withJobTemplate(new JobTemplateSpecBuilder()
                                .withMetadata(new ObjectMetaBuilder()
                                        .withLabels(foreignLabels()).build())
                                .withSpec(new JobSpecBuilder()
                                        .withTemplate(foreignPod("foreign-backup:1"))
                                        .build())
                                .build())
                        .build())
                .build();
    }

    private static String summarize(Throwable failure) {
        return failure.getClass().getSimpleName() + ": " + failure.getMessage();
    }
}
