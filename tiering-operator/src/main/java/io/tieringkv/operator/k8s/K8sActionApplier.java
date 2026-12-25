package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.CapabilitiesBuilder;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.ConfigMapVolumeSourceBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.ContainerPortBuilder;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.EnvVarSourceBuilder;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.LabelSelectorBuilder;
import io.fabric8.kubernetes.api.model.ObjectFieldSelectorBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimSpecBuilder;
import io.fabric8.kubernetes.api.model.PodSecurityContext;
import io.fabric8.kubernetes.api.model.PodSecurityContextBuilder;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.Probe;
import io.fabric8.kubernetes.api.model.ProbeBuilder;
import io.fabric8.kubernetes.api.model.SecretKeySelectorBuilder;
import io.fabric8.kubernetes.api.model.SecretVolumeSourceBuilder;
import io.fabric8.kubernetes.api.model.SecurityContext;
import io.fabric8.kubernetes.api.model.SecurityContextBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import io.fabric8.kubernetes.api.model.ServiceSpecBuilder;
import io.fabric8.kubernetes.api.model.TCPSocketActionBuilder;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.api.model.VolumeResourceRequirementsBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentSpecBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSetSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobSpecBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatus;
import io.fabric8.kubernetes.api.model.batch.v1.JobTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyEgressRuleBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyIngressRuleBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPeerBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPortBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicySpecBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.tieringkv.operator.OperatorAction;
import io.tieringkv.operator.OperatorPlanner;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Applies reconciler actions to real Kubernetes resources (v5.4.0 A1 hardened).
 *
 * <p>Uses immutable-field-safe updates on {@link StatefulSet} (patching only
 * mutable {@code replicas} and {@code template}, never mutating
 * {@code volumeClaimTemplates}) and {@link Service} (preserving assigned
 * {@code clusterIP}), wires real TCP probes, fixes storage role mapping to
 * {@code participant}, and executes real RESP backup CronJobs / on-demand Jobs.</p>
 */
public final class K8sActionApplier implements ActionApplier {

    public static final String FINALIZER = "tieringkv.io/finalizer";
    public static final String BACKUP_REQUEST_ANNOTATION =
            "tieringkv.io/backup-request-id";
    public static final String CONFIG_HASH_ANNOTATION =
            "tieringkv.io/config-hash";
    public static final String CRONJOB_SPEC_HASH_ANNOTATION =
            "tieringkv.io/cronjob-spec-hash";

    private static final String API_VERSION = "tieringkv.io/v1";
    private static final String CONFIG_MOUNT = "/etc/tiering-kv";
    private static final String TLS_MOUNT = "/etc/tiering-kv/tls";
    private static final String DATA_MOUNT = "/data";
    private static final String CONFIG_VOLUME = "config";
    private static final String TLS_VOLUME = "tls";
    private static final String DATA_VOLUME = "data";
    private static final java.util.regex.Pattern DNS_1123_LABEL =
            java.util.regex.Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");
    private static final java.util.regex.Pattern K8S_LABEL_VALUE =
            java.util.regex.Pattern.compile("^[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?$");
    private static final String CONFIG_FILE = "tiering-kv.yaml";
    private static final String CONFIG_MAP_SUFFIX = "config";
    private static final String METADATA_SUFFIX = "meta";
    private static final String STORAGE_SUFFIX = "storage";
    private static final String GATEWAY_SUFFIX = "gateway";
    private static final String BACKUP_SUFFIX = "backup";
    private static final int METADATA_RPC_PORT = 7300;
    private static final int STORAGE_RPC_PORT = 7100;
    private static final int GATEWAY_RPC_PORT = 7201;
    private static final int REDIS_PORT = 6379;
    private static final int MAX_APPLY_ATTEMPTS = 3;
    private static final long RETRY_DELAY_MILLIS = 50;

    private final KubernetesClient client;

    public K8sActionApplier(KubernetesClient client) {
        if (client == null) {
            throw new IllegalArgumentException("client required");
        }
        this.client = client;
    }

    @Override
    public void apply(K8sTieringKVCluster resource, OperatorAction action) {
        if (action == null) {
            throw new IllegalArgumentException("action required");
        }
        // v7.3.3 M5-P1-03 / M5-P1-04：DELETE 仅依赖 metadata.name + metadata.uid（允许无 spec 清理），
        // 其他写操作同时要求 spec 合法且携带非空 metadata.uid。
        if (action.type() == OperatorAction.ActionType.DELETE) {
            validateResourceForDelete(resource);
            deleteCluster(resource);
            return;
        }
        validateResource(resource);
        switch (action.type()) {
            case CREATE, REPLACE_NODE, SCALE_UP, SCALE_DOWN, UPGRADE ->
                    ensureCluster(resource);
            case TRIGGER_BACKUP -> reconcileBackups(resource);
            case NOOP -> {
                // A NOOP deliberately avoids an API write.
            }
            default -> {
                // DELETE 已在上方提前处理
            }
        }
    }

    @Override
    public K8sTieringKVClusterStatus observe(K8sTieringKVCluster resource) {
        validateResource(resource);
        String namespace = namespace(resource);
        K8sTieringKVClusterStatus current = resource.getStatus();
        K8sTieringKVClusterStatus observed =
                new K8sTieringKVClusterStatus();
        StatefulSet metaSts = client.apps().statefulSets()
                .inNamespace(namespace).withName(metadataName(resource))
                .get();
        StatefulSet storageSts = client.apps().statefulSets()
                .inNamespace(namespace).withName(storageName(resource))
                .get();
        Deployment gatewayDep = client.apps().deployments()
                .inNamespace(namespace).withName(gatewayName(resource))
                .get();
        observed.setReadyMetadata(
                OperatorOwnershipGuard.isOwnedByCluster(metaSts, resource) ? ready(metaSts) : 0);
        observed.setReadyStorage(
                OperatorOwnershipGuard.isOwnedByCluster(storageSts, resource) ? ready(storageSts) : 0);
        observed.setReadyGateway(
                OperatorOwnershipGuard.isOwnedByCluster(gatewayDep, resource) ? ready(gatewayDep) : 0);
        if (current != null) {
            observed.setObservedGeneration(current.getObservedGeneration());
            observed.setLastAction(current.getLastAction());
            observed.setPhase(current.getPhase());
            observed.setLastBackupJob(current.getLastBackupJob());
            observed.setLastBackupStatus(current.getLastBackupStatus());
            observed.setLastBackupTime(current.getLastBackupTime());
            observed.setMessage(current.getMessage());
        }
        observeBackupJob(resource, observed);
        return observed;
    }

    private void ensureCluster(K8sTieringKVCluster resource) {
        validateSpecBounds(resource);
        ConfigMap configMap = configMap(resource);
        String configHash = configHash(configMap.getData());
        upsertConfigMap(resource, configMap);
        upsertStatefulSet(resource, statefulSet(resource, true, configHash));
        upsertStatefulSet(resource, statefulSet(resource, false, configHash));
        upsertService(resource, service(resource, true, true));
        upsertService(resource, service(resource, false, true));
        upsertService(resource, service(resource, false, false));
        upsertDeployment(resource, deployment(resource, configHash));
        if (Boolean.TRUE.equals(resource.getSpec().getNetworkPolicyEnabled())) {
            upsertNetworkPolicy(resource, tierNetworkPolicy(resource, "metadata", METADATA_RPC_PORT));
            upsertNetworkPolicy(resource, tierNetworkPolicy(resource, "storage", STORAGE_RPC_PORT));
            upsertNetworkPolicy(resource, tierNetworkPolicy(resource, "gateway", REDIS_PORT));
        }
        reconcileBackups(resource);
    }

    private void reconcileBackups(K8sTieringKVCluster resource) {
        if (hasBackupSchedule(resource)) {
            upsertBackupCronJob(resource);
        } else {
            deleteBackupCronJob(resource);
        }
        String requestId = backupRequestId(resource);
        if (requestId != null) {
            ensureBackupJob(resource, requestId);
        }
    }

    private void upsertConfigMap(K8sTieringKVCluster owner, ConfigMap desired) {
        String namespace = desired.getMetadata().getNamespace();
        String name = desired.getMetadata().getName();
        retry(() -> {
            ConfigMap existing = client.configMaps().inNamespace(namespace)
                    .withName(name).get();
            if (existing == null) {
                client.configMaps().inNamespace(namespace).resource(desired)
                        .create();
                return;
            }
            OperatorOwnershipGuard.assertOwnedForMutation(existing, owner, "ConfigMap");
            client.configMaps().inNamespace(namespace).withName(name)
                    .edit(cm -> {
                        cm.setData(desired.getData());
                        cm.getMetadata().setLabels(
                                desired.getMetadata().getLabels());
                        if (desired.getMetadata().getOwnerReferences() != null) {
                            cm.getMetadata().setOwnerReferences(
                                    desired.getMetadata().getOwnerReferences());
                        }
                        return cm;
                    });
        });
    }

    /**
     * 安全更新 StatefulSet：首次创建写入完整 volumeClaimTemplates，
     * 已存在时校验 controller ownerReference UID 后仅 Patch 可变字段，避免不可变字段 422 与异主接管。
     */
    private void upsertStatefulSet(K8sTieringKVCluster owner, StatefulSet desired) {
        String namespace = desired.getMetadata().getNamespace();
        String name = desired.getMetadata().getName();
        retry(() -> {
            StatefulSet existing = client.apps().statefulSets()
                    .inNamespace(namespace).withName(name).get();
            if (existing == null) {
                client.apps().statefulSets().inNamespace(namespace)
                        .resource(desired).create();
                return;
            }
            OperatorOwnershipGuard.assertOwnedForMutation(existing, owner, "StatefulSet");
            client.apps().statefulSets().inNamespace(namespace).withName(name)
                    .edit(sts -> {
                        sts.getSpec().setReplicas(
                                desired.getSpec().getReplicas());
                        sts.getSpec().setTemplate(
                                desired.getSpec().getTemplate());
                        sts.getMetadata().setLabels(
                                desired.getMetadata().getLabels());
                        if (desired.getMetadata().getOwnerReferences() != null) {
                            sts.getMetadata().setOwnerReferences(
                                    desired.getMetadata().getOwnerReferences());
                        }
                        return sts;
                    });
        });
    }

    private void upsertDeployment(K8sTieringKVCluster owner, Deployment desired) {
        String namespace = desired.getMetadata().getNamespace();
        String name = desired.getMetadata().getName();
        retry(() -> {
            Deployment existing = client.apps().deployments()
                    .inNamespace(namespace).withName(name).get();
            if (existing == null) {
                client.apps().deployments().inNamespace(namespace)
                        .resource(desired).create();
                return;
            }
            OperatorOwnershipGuard.assertOwnedForMutation(existing, owner, "Deployment");
            client.apps().deployments().inNamespace(namespace).withName(name)
                    .edit(dep -> {
                        dep.getSpec().setReplicas(
                                desired.getSpec().getReplicas());
                        dep.getSpec().setTemplate(
                                desired.getSpec().getTemplate());
                        dep.getMetadata().setLabels(
                                desired.getMetadata().getLabels());
                        if (desired.getMetadata().getOwnerReferences() != null) {
                            dep.getMetadata().setOwnerReferences(
                                    desired.getMetadata().getOwnerReferences());
                        }
                        return dep;
                    });
        });
    }

    /** 安全更新 Service：先校验属主，再保留集群已分配的不可变 clusterIP。 */
    private void upsertService(K8sTieringKVCluster owner, Service desired) {
        String namespace = desired.getMetadata().getNamespace();
        String name = desired.getMetadata().getName();
        retry(() -> {
            Service existing = client.services().inNamespace(namespace)
                    .withName(name).get();
            if (existing == null) {
                client.services().inNamespace(namespace).resource(desired)
                        .create();
                return;
            }
            OperatorOwnershipGuard.assertOwnedForMutation(existing, owner, "Service");
            client.services().inNamespace(namespace).withName(name)
                    .edit(svc -> {
                        svc.getSpec().setSelector(
                                desired.getSpec().getSelector());
                        svc.getSpec().setPorts(desired.getSpec().getPorts());
                        svc.getMetadata().setLabels(
                                desired.getMetadata().getLabels());
                        if (desired.getMetadata().getOwnerReferences() != null) {
                            svc.getMetadata().setOwnerReferences(
                                    desired.getMetadata().getOwnerReferences());
                        }
                        return svc;
                    });
        });
    }

    private void upsertBackupCronJob(K8sTieringKVCluster resource) {
        CronJob desired = backupCronJob(resource);
        String namespace = namespace(resource);
        String name = desired.getMetadata().getName();
        retry(() -> {
            CronJob existing = client.batch().v1().cronjobs()
                    .inNamespace(namespace).withName(name).get();
            if (existing == null) {
                client.batch().v1().cronjobs().inNamespace(namespace)
                        .resource(desired).create();
                return;
            }
            OperatorOwnershipGuard.assertOwnedForMutation(existing, resource, "CronJob");
            if (isCronJobInSync(existing, desired)) {
                return;
            }
            client.batch().v1().cronjobs().inNamespace(namespace).withName(name)
                    .edit(cj -> {
                        cj.setSpec(desired.getSpec());
                        cj.getMetadata().setLabels(
                                desired.getMetadata().getLabels());
                        cj.getMetadata().setAnnotations(
                                desired.getMetadata().getAnnotations());
                        if (desired.getMetadata().getOwnerReferences() != null) {
                            cj.getMetadata().setOwnerReferences(
                                    desired.getMetadata().getOwnerReferences());
                        }
                        return cj;
                    });
        });
    }

    /**
     * 幂等比对（v6.5.2 P1-29 + v7.3.3 M5-P2-02）：
     * 比较调度、并发策略、挂起态、镜像、TTL、backoffLimit、历史保留数、标签、ownerReferences 与完整 spec-hash 注解，
     * 保证升级后的备份脚本与 Pod 安全上下文可自动下发存量 CronJob，且稳态仍保持零 etcd 写风暴。
     */
    private static boolean isCronJobInSync(CronJob existing, CronJob desired) {
        if (existing == null || existing.getSpec() == null || desired.getSpec() == null) {
            return false;
        }
        var es = existing.getSpec();
        var ds = desired.getSpec();
        if (!java.util.Objects.equals(es.getSchedule(), ds.getSchedule())) {
            return false;
        }
        if (!java.util.Objects.equals(es.getConcurrencyPolicy(), ds.getConcurrencyPolicy())) {
            return false;
        }
        if (!java.util.Objects.equals(Boolean.TRUE.equals(es.getSuspend()), Boolean.TRUE.equals(ds.getSuspend()))) {
            return false;
        }
        if (!java.util.Objects.equals(es.getSuccessfulJobsHistoryLimit(), ds.getSuccessfulJobsHistoryLimit())) {
            return false;
        }
        if (!java.util.Objects.equals(es.getFailedJobsHistoryLimit(), ds.getFailedJobsHistoryLimit())) {
            return false;
        }
        String existingImage = firstCronJobImage(existing);
        String desiredImage = firstCronJobImage(desired);
        if (!java.util.Objects.equals(existingImage, desiredImage)) {
            return false;
        }
        Integer existingTtl = cronJobTtlSeconds(existing);
        Integer desiredTtl = cronJobTtlSeconds(desired);
        if (!java.util.Objects.equals(existingTtl, desiredTtl)) {
            return false;
        }
        Integer existingBackoff = cronJobBackoffLimit(existing);
        Integer desiredBackoff = cronJobBackoffLimit(desired);
        if (!java.util.Objects.equals(existingBackoff, desiredBackoff)) {
            return false;
        }
        Map<String, String> existingLabels = existing.getMetadata() == null ? null : existing.getMetadata().getLabels();
        Map<String, String> desiredLabels = desired.getMetadata() == null ? null : desired.getMetadata().getLabels();
        if (!java.util.Objects.equals(existingLabels, desiredLabels)) {
            return false;
        }
        String existingSpecHash = annotation(existing.getMetadata(), CRONJOB_SPEC_HASH_ANNOTATION);
        String desiredSpecHash = annotation(desired.getMetadata(), CRONJOB_SPEC_HASH_ANNOTATION);
        if (!java.util.Objects.equals(existingSpecHash, desiredSpecHash)) {
            return false;
        }
        var existingOwners = existing.getMetadata() == null ? null : existing.getMetadata().getOwnerReferences();
        var desiredOwners = desired.getMetadata() == null ? null : desired.getMetadata().getOwnerReferences();
        return java.util.Objects.equals(existingOwners, desiredOwners);
    }

    private static Integer cronJobBackoffLimit(CronJob cj) {
        if (cj.getSpec() == null || cj.getSpec().getJobTemplate() == null
                || cj.getSpec().getJobTemplate().getSpec() == null) {
            return null;
        }
        return cj.getSpec().getJobTemplate().getSpec().getBackoffLimit();
    }

    private static String annotation(ObjectMeta meta, String key) {
        if (meta == null || meta.getAnnotations() == null) {
            return null;
        }
        return meta.getAnnotations().get(key);
    }

    private static Integer cronJobTtlSeconds(CronJob cj) {
        if (cj.getSpec() == null || cj.getSpec().getJobTemplate() == null
                || cj.getSpec().getJobTemplate().getSpec() == null) {
            return null;
        }
        return cj.getSpec().getJobTemplate().getSpec().getTtlSecondsAfterFinished();
    }

    /** 将 CRD spec.backupRetentionHours 映射为 Job ttlSecondsAfterFinished（ADR-0381；未配置默认 86400s）。 */
    static int backupJobTtlSeconds(K8sTieringKVCluster resource) {
        if (resource == null || resource.getSpec() == null) {
            return 86400;
        }
        long hours = resource.getSpec().getBackupRetentionHours();
        if (hours <= 0L) {
            return 86400;
        }
        long seconds = hours > (Integer.MAX_VALUE / 3600L) ? Integer.MAX_VALUE : hours * 3600L;
        return (int) Math.max(60L, seconds);
    }

    private static String firstCronJobImage(CronJob cj) {
        if (cj.getSpec() == null || cj.getSpec().getJobTemplate() == null
                || cj.getSpec().getJobTemplate().getSpec() == null
                || cj.getSpec().getJobTemplate().getSpec().getTemplate() == null
                || cj.getSpec().getJobTemplate().getSpec().getTemplate().getSpec() == null) {
            return null;
        }
        var containers = cj.getSpec().getJobTemplate().getSpec().getTemplate().getSpec().getContainers();
        if (containers == null || containers.isEmpty()) {
            return null;
        }
        return containers.get(0).getImage();
    }

    private void ensureBackupJob(K8sTieringKVCluster resource, String requestId) {
        String namespace = namespace(resource);
        String jobName = backupJobName(resource, requestId);
        retry(() -> {
            Job existing = client.batch().v1().jobs().inNamespace(namespace)
                    .withName(jobName).get();
            if (existing != null) {
                OperatorOwnershipGuard.assertOwnedForMutation(existing, resource, "Job");
                // v7.3.3 M5-P2-03：核验 Job 注解记录的原始 requestId，杜绝碰撞复用旧 Job
                String recordedReq = annotation(existing.getMetadata(), BACKUP_REQUEST_ANNOTATION);
                if (recordedReq != null && !recordedReq.equals(requestId)) {
                    throw new IllegalStateException(
                            "backup job name collision for requestId=" + requestId + " vs existing=" + recordedReq);
                }
                return;
            }
            client.batch().v1().jobs().inNamespace(namespace)
                    .resource(backupJob(resource, requestId, jobName))
                    .create();
        });
    }

    private void observeBackupJob(K8sTieringKVCluster resource,
                                  K8sTieringKVClusterStatus observed) {
        String requestId = backupRequestId(resource);
        String jobName = requestId != null
                ? backupJobName(resource, requestId)
                : observed.getLastBackupJob();
        if (jobName == null || jobName.isBlank()) {
            return;
        }
        Job job = client.batch().v1().jobs().inNamespace(namespace(resource))
                .withName(jobName).get();
        if (job == null || !OperatorOwnershipGuard.isOwnedByCluster(job, resource)) {
            return;
        }
        if (requestId != null) {
            String recordedReq = annotation(job.getMetadata(), BACKUP_REQUEST_ANNOTATION);
            if (recordedReq != null && !recordedReq.equals(requestId)) {
                return;
            }
        }
        observed.setLastBackupJob(jobName);
        JobStatus status = job.getStatus();
        if (status == null) {
            observed.setLastBackupStatus("RUNNING");
            return;
        }
        if (status.getSucceeded() != null && status.getSucceeded() > 0) {
            observed.setLastBackupStatus("SUCCEEDED");
            if (status.getCompletionTime() != null) {
                observed.setLastBackupTime(status.getCompletionTime());
            }
        } else if (status.getFailed() != null && status.getFailed() > 0) {
            observed.setLastBackupStatus("FAILED");
        } else {
            observed.setLastBackupStatus("RUNNING");
        }
    }

    private void deleteCluster(K8sTieringKVCluster resource) {
        String namespace = namespace(resource);
        deleteBackupCronJob(resource);
        if (resource.getSpec() != null && Boolean.TRUE.equals(resource.getSpec().getNetworkPolicyEnabled())) {
            for (String tier : List.of("metadata", "storage", "gateway")) {
                String npName = networkPolicyName(resource, tier);
                retry(() -> {
                    NetworkPolicy existing = client.network().v1().networkPolicies()
                            .inNamespace(namespace).withName(npName).get();
                    if (existing != null && OperatorOwnershipGuard.isOwnedByCluster(existing, resource)) {
                        client.network().v1().networkPolicies()
                                .inNamespace(namespace).withName(npName)
                                .withPropagationPolicy(DeletionPropagation.BACKGROUND)
                                .delete();
                    }
                });
            }
        }
        var backupJobs = client.batch().v1().jobs()
                .inNamespace(namespace)
                .withLabel("tieringkv.io/cluster", clusterLabelValue(resource))
                .list();
        if (backupJobs != null && backupJobs.getItems() != null) {
            for (Job job : backupJobs.getItems()) {
                if (OperatorOwnershipGuard.isOwnedByCluster(job, resource)
                        && job.getMetadata() != null
                        && job.getMetadata().getName() != null) {
                    String jobName = job.getMetadata().getName();
                    deleteIfPresent(() -> client.batch().v1().jobs()
                            .inNamespace(namespace)
                            .withName(jobName)
                            .withPropagationPolicy(
                                    DeletionPropagation.BACKGROUND)
                            .delete());
                }
            }
        }
        Deployment gatewayDep = client.apps().deployments().inNamespace(namespace)
                .withName(gatewayName(resource)).get();
        if (OperatorOwnershipGuard.isOwnedByCluster(gatewayDep, resource)) {
            deleteIfPresent(() -> client.apps().deployments().inNamespace(namespace)
                    .withName(gatewayName(resource)).delete());
        }
        for (String svcName : List.of(gatewayName(resource), metadataName(resource), storageName(resource))) {
            Service existingSvc = client.services().inNamespace(namespace).withName(svcName).get();
            if (OperatorOwnershipGuard.isOwnedByCluster(existingSvc, resource)) {
                deleteIfPresent(() -> client.services().inNamespace(namespace)
                        .withName(svcName).delete());
            }
        }
        for (String stsName : List.of(metadataName(resource), storageName(resource))) {
            StatefulSet existingSts = client.apps().statefulSets().inNamespace(namespace).withName(stsName).get();
            if (OperatorOwnershipGuard.isOwnedByCluster(existingSts, resource)) {
                deleteIfPresent(() -> client.apps().statefulSets().inNamespace(namespace)
                        .withName(stsName).delete());
            }
        }
        ConfigMap existingCm = client.configMaps().inNamespace(namespace)
                .withName(configMapName(resource)).get();
        if (OperatorOwnershipGuard.isOwnedByCluster(existingCm, resource)) {
            deleteIfPresent(() -> client.configMaps().inNamespace(namespace)
                    .withName(configMapName(resource)).delete());
        }
        // PVCs are intentionally retained; deleting a CR must not destroy data.
    }

    private void deleteBackupCronJob(K8sTieringKVCluster resource) {
        String namespace = namespace(resource);
        String name = backupName(resource);
        CronJob existing = client.batch().v1().cronjobs()
                .inNamespace(namespace).withName(name).get();
        if (OperatorOwnershipGuard.isOwnedByCluster(existing, resource)) {
            deleteIfPresent(() -> client.batch().v1().cronjobs().inNamespace(
                    namespace).withName(name).delete());
        }
    }

    private ConfigMap configMap(K8sTieringKVCluster resource) {
        Map<String, String> labels = labels(resource, "config");
        Map<String, String> data = new LinkedHashMap<>();
        data.put(CONFIG_FILE, runtimeConfig());
        data.put("regions.conf", regionsConfig(resource));
        data.put("start.sh", startScript());
        return new ConfigMapBuilder()
                .withApiVersion("v1")
                .withKind("ConfigMap")
                .withMetadata(metadata(configMapName(resource), resource,
                        labels))
                .withData(data)
                .build();
    }

    private StatefulSet statefulSet(K8sTieringKVCluster resource,
                                    boolean metadataRole,
                                    String configHash) {
        String name = metadataRole ? metadataName(resource)
                : storageName(resource);
        String tier = metadataRole ? "metadata" : "storage";
        int replicas = metadataRole
                ? resource.getSpec().getMetadataReplicas()
                : resource.getSpec().getStorageReplicas();
        int rpcPort = metadataRole ? METADATA_RPC_PORT : STORAGE_RPC_PORT;
        Map<String, String> labels = labels(resource, tier);
        String storageSize = metadataRole
                ? resource.getSpec().effectiveMetadataStorageSize()
                : resource.getSpec().effectiveStorageDataSize();
        return new StatefulSetBuilder()
                .withApiVersion("apps/v1")
                .withKind("StatefulSet")
                .withMetadata(metadata(name, resource, labels))
                .withSpec(new StatefulSetSpecBuilder()
                        .withServiceName(name)
                        .withReplicas(replicas)
                        .withSelector(selector(labels))
                        .withTemplate(podTemplate(resource, tier,
                                rpcPort, false, true, configHash))
                        .withVolumeClaimTemplates(dataClaim(storageSize,
                                resource.getSpec().getStorageClassName()))
                        .build())
                .build();
    }

    private Deployment deployment(K8sTieringKVCluster resource,
                                  String configHash) {
        Map<String, String> labels = labels(resource, "gateway");
        return new DeploymentBuilder()
                .withApiVersion("apps/v1")
                .withKind("Deployment")
                .withMetadata(metadata(gatewayName(resource), resource,
                        labels))
                .withSpec(new DeploymentSpecBuilder()
                        .withReplicas(
                                resource.getSpec().effectiveGatewayReplicas())
                        .withSelector(selector(labels))
                        .withTemplate(podTemplate(resource, "gateway",
                                GATEWAY_RPC_PORT, true, false, configHash))
                        .build())
                .build();
    }

    private Service service(K8sTieringKVCluster resource,
                            boolean metadataRole,
                            boolean headless) {
        String tier = metadataRole ? "metadata"
                : headless ? "storage" : "gateway";
        String name = switch (tier) {
            case "metadata" -> metadataName(resource);
            case "storage" -> storageName(resource);
            default -> gatewayName(resource);
        };
        int port = "metadata".equals(tier) ? METADATA_RPC_PORT
                : "storage".equals(tier) ? STORAGE_RPC_PORT : REDIS_PORT;
        Map<String, String> labels = labels(resource, tier);
        ServiceSpecBuilder spec = new ServiceSpecBuilder()
                .withSelector(labels)
                .withPorts(new ServicePortBuilder()
                        .withName("metadata".equals(tier)
                                || "storage".equals(tier)
                                ? "raft-rpc" : "redis")
                        .withPort(port)
                        .withTargetPort(new IntOrString(port))
                        .build());
        if (headless) {
            spec.withClusterIP("None");
        } else {
            spec.withType("ClusterIP");
        }
        return new ServiceBuilder()
                .withApiVersion("v1")
                .withKind("Service")
                .withMetadata(metadata(name, resource, labels))
                .withSpec(spec.build())
                .build();
    }

    private CronJob backupCronJob(K8sTieringKVCluster resource) {
        Map<String, String> labels = labels(resource, "backup");
        PodTemplateSpec pod = backupPodTemplate(resource, labels, "scheduled");
        int ttlSeconds = backupJobTtlSeconds(resource);
        JobTemplateSpecBuilder jobTemplate = new JobTemplateSpecBuilder()
                .withMetadata(new ObjectMetaBuilder().withLabels(labels).build())
                .withSpec(new JobSpecBuilder()
                        .withBackoffLimit(2)
                        .withTtlSecondsAfterFinished(ttlSeconds)
                        .withTemplate(pod)
                        .build());
        ObjectMeta meta = metadata(backupName(resource), resource, labels);
        meta.setAnnotations(Map.of(CRONJOB_SPEC_HASH_ANNOTATION, cronJobSpecHash(resource, ttlSeconds)));
        return new CronJobBuilder()
                .withApiVersion("batch/v1")
                .withKind("CronJob")
                .withMetadata(meta)
                .withSpec(new CronJobSpecBuilder()
                        .withSchedule(resource.getSpec().getBackupScheduleCron())
                        .withConcurrencyPolicy("Forbid")
                        .withSuccessfulJobsHistoryLimit(3)
                        .withFailedJobsHistoryLimit(3)
                        .withSuspend(false)
                        .withJobTemplate(jobTemplate.build())
                        .build())
                .build();
    }

    private String cronJobSpecHash(K8sTieringKVCluster resource, int ttlSeconds) {
        K8sTieringKVClusterSpec spec = resource.getSpec();
        Map<String, String> canonical = new LinkedHashMap<>();
        canonical.put("schedule", String.valueOf(spec.getBackupScheduleCron()));
        canonical.put("image", String.valueOf(spec.getImage()));
        canonical.put("ttl", String.valueOf(ttlSeconds));
        canonical.put("backoffLimit", "2");
        canonical.put("history", "3/3");
        canonical.put("gateway", gatewayName(resource));
        canonical.put("authSecret", String.valueOf(spec.getAuthSecretName()));
        canonical.put("authSecretKey", spec.effectiveAuthSecretKey());
        canonical.put("tlsSecret", String.valueOf(spec.getTlsSecretName()));
        canonical.put("podSecurity", "nonRoot=10001,roRootFs=true,drop=ALL,automountSA=false");
        canonical.put("script", backupScript());
        return configHash(canonical);
    }

    private Job backupJob(K8sTieringKVCluster resource,
                          String requestId,
                          String jobName) {
        Map<String, String> labels = labels(resource, "backup");
        PodTemplateSpec pod = backupPodTemplate(resource, labels, requestId);
        ObjectMeta meta = metadata(jobName, resource, labels);
        meta.setAnnotations(Map.of(BACKUP_REQUEST_ANNOTATION, requestId));
        return new JobBuilder()
                .withApiVersion("batch/v1")
                .withKind("Job")
                .withMetadata(meta)
                .withSpec(new JobSpecBuilder()
                        .withBackoffLimit(2)
                        .withTtlSecondsAfterFinished(backupJobTtlSeconds(resource))
                        .withTemplate(pod)
                        .build())
                .build();
    }

    private PodTemplateSpec backupPodTemplate(K8sTieringKVCluster resource,
                                              Map<String, String> labels,
                                              String requestId) {
        List<EnvVar> backupEnv = new ArrayList<>();
        backupEnv.add(new EnvVarBuilder().withName("CLUSTER_NAME")
                .withValue(clusterName(resource)).build());
        backupEnv.add(new EnvVarBuilder().withName("GATEWAY_HOST")
                .withValue(gatewayName(resource)).build());
        backupEnv.add(new EnvVarBuilder().withName("GATEWAY_PORT")
                .withValue(String.valueOf(REDIS_PORT)).build());
        backupEnv.add(new EnvVarBuilder().withName("BACKUP_REQUEST_ID")
                .withValue(requestId).build());
        if (hasText(resource.getSpec().getAuthSecretName())) {
            backupEnv.add(new EnvVarBuilder().withName("TIERING_PASSWORD")
                    .withValueFrom(new EnvVarSourceBuilder()
                            .withSecretKeyRef(new SecretKeySelectorBuilder()
                                    .withName(resource.getSpec().getAuthSecretName().trim())
                                    .withKey(resource.getSpec().effectiveAuthSecretKey())
                                    .withOptional(false)
                                    .build())
                            .build())
                    .build());
        }
        Container backupContainer = new ContainerBuilder()
                .withName("backup")
                .withImage(resource.getSpec().getImage())
                .withImagePullPolicy("IfNotPresent")
                .withSecurityContext(containerSecurityContext())
                .withResources(containerResources("backup"))
                .withCommand("/bin/bash", "-euo", "pipefail", "-c")
                .withArgs(backupScript())
                .withEnv(backupEnv)
                .withVolumeMounts(new VolumeMountBuilder()
                        .withName("tmp")
                        .withMountPath("/tmp")
                        .build())
                .build();
        return new PodTemplateSpecBuilder()
                .withMetadata(new ObjectMetaBuilder().withLabels(labels).build())
                .withSpec(new PodSpecBuilder()
                        .withAutomountServiceAccountToken(false)
                        .withRestartPolicy("OnFailure")
                        .withSecurityContext(podSecurityContext())
                        .withContainers(backupContainer)
                        .withVolumes(new VolumeBuilder()
                                .withName("tmp")
                                .withNewEmptyDir()
                                .endEmptyDir()
                                .build())
                        .build())
                .build();
    }

    private static String backupScript() {
        return "exec 3<>/dev/tcp/\"$GATEWAY_HOST\"/\"$GATEWAY_PORT\"\n"
                + "if [ -n \"${TIERING_PASSWORD:-}\" ]; then\n"
                + "  printf '*2\\r\\n$4\\r\\nAUTH\\r\\n$%d\\r\\n%s\\r\\n' \"${#TIERING_PASSWORD}\" \"$TIERING_PASSWORD\" >&3\n"
                + "  IFS= read -r -t 5 auth_reply <&3\n"
                + "  auth_reply=${auth_reply%$'\\r'}\n"
                + "  if [ \"$auth_reply\" != \"+OK\" ]; then\n"
                + "    echo \"[backup] AUTH failed: $auth_reply\" >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "fi\n"
                + "printf '*1\\r\\n$4\\r\\nPING\\r\\n' >&3\n"
                + "IFS= read -r -t 5 pong <&3\n"
                + "pong=${pong%$'\\r'}\n"
                + "if [ \"$pong\" != \"+PONG\" ]; then\n"
                + "  echo \"[backup] unexpected PING reply: $pong\" >&2\n"
                + "  exit 1\n"
                + "fi\n"
                + "printf '*1\\r\\n$6\\r\\nDBSIZE\\r\\n' >&3\n"
                + "IFS= read -r -t 5 dbsize <&3\n"
                + "dbsize=${dbsize%$'\\r'}\n"
                + "printf '*1\\r\\n$6\\r\\nBGSAVE\\r\\n' >&3\n"
                + "IFS= read -r -t 10 bgsave <&3 || bgsave=''\n"
                + "bgsave=${bgsave%$'\\r'}\n"
                + "exec 3>&-\n"
                + "case \"$bgsave\" in\n"
                + "  +*)\n"
                + "    ;;\n"
                + "  *)\n"
                + "    echo \"[backup] BGSAVE failed or timed out: reply='$bgsave'\" >&2\n"
                + "    exit 1\n"
                + "    ;;\n"
                + "esac\n"
                + "echo \"[backup] cluster=$CLUSTER_NAME request=$BACKUP_REQUEST_ID "
                + "ping=$pong dbsize=$dbsize bgsave=$bgsave\"\n";
    }

    private PodTemplateSpec podTemplate(K8sTieringKVCluster resource,
                                        String role,
                                        int rpcPort,
                                        boolean gateway,
                                        boolean withData,
                                        String configHash) {
        Map<String, String> labels = labels(resource, role);
        String runtimeRole = gateway ? "gateway"
                : ("storage".equals(role) ? "participant" : role);
        String portName = gateway ? "redis" : "raft-rpc";
        int containerPort = gateway ? REDIS_PORT : rpcPort;
        List<VolumeMount> mounts = new ArrayList<>();
        mounts.add(new VolumeMountBuilder().withName(CONFIG_VOLUME)
                .withMountPath(CONFIG_MOUNT)
                .withReadOnly(true).build());
        if (withData) {
            mounts.add(new VolumeMountBuilder().withName(DATA_VOLUME)
                    .withMountPath(DATA_MOUNT).build());
        }
        mounts.add(new VolumeMountBuilder().withName("tmp")
                .withMountPath("/tmp").build());
        List<EnvVar> env = new ArrayList<>();
        env.add(new EnvVarBuilder().withName("POD_NAME")
                .withValueFrom(new EnvVarSourceBuilder()
                        .withFieldRef(new ObjectFieldSelectorBuilder()
                                .withFieldPath("metadata.name").build())
                        .build()).build());
        env.add(new EnvVarBuilder().withName("ROLE")
                .withValue(runtimeRole).build());
        env.add(new EnvVarBuilder().withName("RPC_PORT")
                .withValue(String.valueOf(rpcPort)).build());
        if (withData) {
            env.add(new EnvVarBuilder().withName("DATA_DIR")
                    .withValue(DATA_MOUNT).build());
        }
        if (gateway) {
            env.add(new EnvVarBuilder().withName("GATEWAY_PORT")
                    .withValue(String.valueOf(REDIS_PORT)).build());
            env.add(new EnvVarBuilder().withName("METADATA_SERVICE")
                    .withValue(metadataName(resource)).build());
            env.add(new EnvVarBuilder().withName("METADATA_PORT")
                    .withValue(String.valueOf(METADATA_RPC_PORT)).build());
            env.add(new EnvVarBuilder().withName("REGIONS")
                    .withValue(regionEndpoints(resource)).build());
            if (hasText(resource.getSpec().getAuthSecretName())) {
                env.add(new EnvVarBuilder().withName("TIERING_PASSWORD")
                        .withValueFrom(new EnvVarSourceBuilder()
                                .withSecretKeyRef(new SecretKeySelectorBuilder()
                                        .withName(resource.getSpec().getAuthSecretName().trim())
                                        .withKey(resource.getSpec().effectiveAuthSecretKey())
                                        .withOptional(false)
                                        .build())
                                .build())
                        .build());
            }
            if (hasText(resource.getSpec().getTlsSecretName())) {
                env.add(new EnvVarBuilder().withName("TIERING_TLS_ENABLED").withValue("true").build());
                env.add(new EnvVarBuilder().withName("TIERING_TLS_CERT_PATH")
                        .withValue(TLS_MOUNT + "/tls.crt").build());
                env.add(new EnvVarBuilder().withName("TIERING_TLS_KEY_PATH")
                        .withValue(TLS_MOUNT + "/tls.key").build());
                mounts.add(new VolumeMountBuilder().withName(TLS_VOLUME)
                        .withMountPath(TLS_MOUNT).withReadOnly(true).build());
            }
        }
        Container container = new ContainerBuilder()
                .withName(role)
                .withImage(resource.getSpec().getImage())
                .withImagePullPolicy("IfNotPresent")
                .withSecurityContext(containerSecurityContext())
                .withResources(containerResources(role))
                .withCommand("/bin/sh", CONFIG_MOUNT + "/start.sh")
                .withEnv(env)
                .withPorts(new ContainerPortBuilder()
                        .withName(portName)
                        .withContainerPort(containerPort)
                        .build())
                .withReadinessProbe(tcpProbe(portName, 5, 5))
                .withLivenessProbe(tcpProbe(portName, 15, 10))
                .withVolumeMounts(mounts)
                .build();
        List<Volume> volumes = new ArrayList<>();
        volumes.add(new VolumeBuilder()
                .withName(CONFIG_VOLUME)
                .withConfigMap(new ConfigMapVolumeSourceBuilder()
                        .withName(configMapName(resource)).build())
                .build());
        volumes.add(new VolumeBuilder()
                .withName("tmp")
                .withNewEmptyDir()
                .endEmptyDir()
                .build());
        if (gateway && hasText(resource.getSpec().getTlsSecretName())) {
            volumes.add(new VolumeBuilder()
                    .withName(TLS_VOLUME)
                    .withSecret(new SecretVolumeSourceBuilder()
                            .withSecretName(resource.getSpec().getTlsSecretName().trim())
                            .withDefaultMode(0440)
                            .build())
                    .build());
        }
        return new PodTemplateSpecBuilder()
                .withMetadata(new ObjectMetaBuilder()
                        .withLabels(labels)
                        .addToAnnotations(CONFIG_HASH_ANNOTATION, configHash)
                        .build())
                .withSpec(new PodSpecBuilder()
                        .withAutomountServiceAccountToken(false)
                        .withTerminationGracePeriodSeconds(gateway ? 30L : 60L)
                        .withSecurityContext(podSecurityContext())
                        .withContainers(container)
                        .withVolumes(volumes)
                        .build())
                .build();
    }

    private static PodSecurityContext podSecurityContext() {
        return new PodSecurityContextBuilder()
                .withRunAsNonRoot(true)
                .withRunAsUser(10001L)
                .withRunAsGroup(10001L)
                .withFsGroup(10001L)
                .build();
    }

    private static SecurityContext containerSecurityContext() {
        return new SecurityContextBuilder()
                .withAllowPrivilegeEscalation(false)
                .withReadOnlyRootFilesystem(true)
                .withCapabilities(new CapabilitiesBuilder()
                        .withDrop("ALL")
                        .build())
                .build();
    }

    private static io.fabric8.kubernetes.api.model.ResourceRequirements containerResources(String role) {
        String reqCpu;
        String reqMem;
        String limCpu;
        String limMem;
        switch (role) {
            case "storage" -> {
                reqCpu = "100m";
                reqMem = "256Mi";
                limCpu = "1";
                limMem = "1Gi";
            }
            case "backup" -> {
                reqCpu = "25m";
                reqMem = "32Mi";
                limCpu = "200m";
                limMem = "128Mi";
            }
            default -> {
                reqCpu = "50m";
                reqMem = "128Mi";
                limCpu = "500m";
                limMem = "512Mi";
            }
        }
        return new io.fabric8.kubernetes.api.model.ResourceRequirementsBuilder()
                .addToRequests("cpu", new io.fabric8.kubernetes.api.model.Quantity(reqCpu))
                .addToRequests("memory", new io.fabric8.kubernetes.api.model.Quantity(reqMem))
                .addToLimits("cpu", new io.fabric8.kubernetes.api.model.Quantity(limCpu))
                .addToLimits("memory", new io.fabric8.kubernetes.api.model.Quantity(limMem))
                .build();
    }

    private static Probe tcpProbe(String portName,
                                  int initialDelaySeconds,
                                  int periodSeconds) {
        return new ProbeBuilder()
                .withTcpSocket(new TCPSocketActionBuilder()
                        .withPort(new IntOrString(portName))
                        .build())
                .withInitialDelaySeconds(initialDelaySeconds)
                .withPeriodSeconds(periodSeconds)
                .build();
    }

    private PersistentVolumeClaim dataClaim(String size,
                                            String storageClassName) {
        PersistentVolumeClaimSpecBuilder spec =
                new PersistentVolumeClaimSpecBuilder()
                        .withAccessModes("ReadWriteOnce")
                        .withResources(new VolumeResourceRequirementsBuilder()
                                .addToRequests("storage",
                                        new io.fabric8.kubernetes.api.model.Quantity(
                                                size))
                                .build());
        if (storageClassName != null && !storageClassName.isBlank()) {
            spec.withStorageClassName(storageClassName.trim());
        }
        return new PersistentVolumeClaimBuilder()
                .withApiVersion("v1")
                .withKind("PersistentVolumeClaim")
                .withMetadata(new ObjectMetaBuilder().withName(DATA_VOLUME)
                        .build())
                .withSpec(spec.build())
                .build();
    }

    private ObjectMeta metadata(String name,
                                K8sTieringKVCluster resource,
                                Map<String, String> labels) {
        ObjectMetaBuilder builder = new ObjectMetaBuilder()
                .withName(name)
                .withNamespace(namespace(resource))
                .withLabels(labels);
        OwnerReference owner = ownerReference(resource);
        if (owner != null) {
            builder.withOwnerReferences(owner);
        }
        return builder.build();
    }

    private OwnerReference ownerReference(K8sTieringKVCluster resource) {
        String uid = resource.getMetadata().getUid();
        if (uid == null || uid.isBlank()) {
            return null;
        }
        return new OwnerReferenceBuilder()
                .withApiVersion(API_VERSION)
                .withKind("TieringKVCluster")
                .withName(clusterName(resource))
                .withUid(uid)
                .withController(true)
                .withBlockOwnerDeletion(true)
                .build();
    }

    private Map<String, String> labels(K8sTieringKVCluster resource,
                                       String tier) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("app", "tiering-kv");
        labels.put("tieringkv.io/cluster", clusterLabelValue(resource));
        labels.put("tier", tier);
        return labels;
    }

    private void upsertNetworkPolicy(K8sTieringKVCluster owner, NetworkPolicy desired) {
        String namespace = desired.getMetadata().getNamespace();
        String name = desired.getMetadata().getName();
        retry(() -> {
            NetworkPolicy existing = client.network().v1().networkPolicies()
                    .inNamespace(namespace).withName(name).get();
            if (existing == null) {
                client.network().v1().networkPolicies().inNamespace(namespace)
                        .resource(desired).create();
                return;
            }
            OperatorOwnershipGuard.assertOwnedForMutation(existing, owner, "NetworkPolicy");
            client.network().v1().networkPolicies().inNamespace(namespace).withName(name)
                    .edit(np -> {
                        np.setSpec(desired.getSpec());
                        np.getMetadata().setLabels(desired.getMetadata().getLabels());
                        if (desired.getMetadata().getOwnerReferences() != null) {
                            np.getMetadata().setOwnerReferences(desired.getMetadata().getOwnerReferences());
                        }
                        return np;
                    });
        });
    }

    private NetworkPolicy tierNetworkPolicy(K8sTieringKVCluster resource, String tier, int port) {
        Map<String, String> tierLabels = labels(resource, tier);
        NetworkPolicySpecBuilder spec = new NetworkPolicySpecBuilder()
                .withPodSelector(selector(tierLabels))
                .withPolicyTypes("Ingress", "Egress");
        if ("gateway".equals(tier)) {
            spec.addToIngress(new NetworkPolicyIngressRuleBuilder()
                    .addToPorts(new NetworkPolicyPortBuilder().withProtocol("TCP")
                            .withPort(new IntOrString(port)).build())
                    .build());
            spec.addToEgress(new NetworkPolicyEgressRuleBuilder()
                    .addToPorts(
                            new NetworkPolicyPortBuilder().withProtocol("UDP").withPort(new IntOrString(53)).build(),
                            new NetworkPolicyPortBuilder().withProtocol("TCP").withPort(new IntOrString(53)).build())
                    .build());
            spec.addToEgress(new NetworkPolicyEgressRuleBuilder()
                    .addToTo(new NetworkPolicyPeerBuilder()
                            .withPodSelector(selector(labels(resource, "metadata"))).build())
                    .addToPorts(new NetworkPolicyPortBuilder().withProtocol("TCP")
                            .withPort(new IntOrString(METADATA_RPC_PORT)).build())
                    .build());
            spec.addToEgress(new NetworkPolicyEgressRuleBuilder()
                    .addToTo(new NetworkPolicyPeerBuilder()
                            .withPodSelector(selector(labels(resource, "storage"))).build())
                    .addToPorts(new NetworkPolicyPortBuilder().withProtocol("TCP")
                            .withPort(new IntOrString(STORAGE_RPC_PORT)).build())
                    .build());
        } else {
            // metadata / storage: only allow internal RPC from sibling cluster pods
            NetworkPolicyIngressRuleBuilder ingress = new NetworkPolicyIngressRuleBuilder()
                    .addToFrom(
                            new NetworkPolicyPeerBuilder().withPodSelector(selector(labels(resource, "metadata"))).build(),
                            new NetworkPolicyPeerBuilder().withPodSelector(selector(labels(resource, "storage"))).build(),
                            new NetworkPolicyPeerBuilder().withPodSelector(selector(labels(resource, "gateway"))).build())
                    .addToPorts(new NetworkPolicyPortBuilder().withProtocol("TCP")
                            .withPort(new IntOrString(port)).build());
            spec.addToIngress(ingress.build());
            spec.addToEgress(new NetworkPolicyEgressRuleBuilder()
                    .addToPorts(
                            new NetworkPolicyPortBuilder().withProtocol("UDP").withPort(new IntOrString(53)).build(),
                            new NetworkPolicyPortBuilder().withProtocol("TCP").withPort(new IntOrString(53)).build())
                    .build());
            spec.addToEgress(new NetworkPolicyEgressRuleBuilder()
                    .addToTo(
                            new NetworkPolicyPeerBuilder().withPodSelector(selector(labels(resource, "metadata"))).build(),
                            new NetworkPolicyPeerBuilder().withPodSelector(selector(labels(resource, "storage"))).build())
                    .addToPorts(
                            new NetworkPolicyPortBuilder().withProtocol("TCP")
                                    .withPort(new IntOrString(METADATA_RPC_PORT)).build(),
                            new NetworkPolicyPortBuilder().withProtocol("TCP")
                                    .withPort(new IntOrString(STORAGE_RPC_PORT)).build())
                    .build());
        }
        return new NetworkPolicyBuilder()
                .withApiVersion("networking.k8s.io/v1")
                .withKind("NetworkPolicy")
                .withMetadata(metadata(networkPolicyName(resource, tier), resource, tierLabels))
                .withSpec(spec.build())
                .build();
    }

    private static String networkPolicyName(K8sTieringKVCluster resource, String tier) {
        return childName(resource, tier + "-np");
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private LabelSelector selector(Map<String, String> labels) {
        return new LabelSelectorBuilder().withMatchLabels(labels).build();
    }

    private String runtimeConfig() {
        return "server:\n"
                + "  gateway-port: 6379\n"
                + "  rpc-port: 7300\n"
                + "memory:\n"
                + "  memtable-bytes: 268435456\n"
                + "wal:\n"
                + "  fsync: everysec\n"
                + "  dir: /data/wal\n"
                + "raft:\n"
                + "  heartbeat-ms: 100\n"
                + "  election-min-ms: 80\n"
                + "  election-max-ms: 200\n";
    }

    private List<String> effectiveRegionIds(K8sTieringKVCluster resource) {
        validateSpecBounds(resource);
        List<String> declared = resource.getSpec().getRegionIds();
        int storageReplicas = resource.getSpec().getStorageReplicas();
        List<String> result = new ArrayList<>();
        Set<String> used = new HashSet<>();
        if (declared != null) {
            for (String id : declared) {
                if (id != null && !id.isBlank() && used.add(id.trim())) {
                    result.add(id.trim());
                }
            }
        }
        int seq = result.size() + 1;
        while (result.size() < storageReplicas) {
            String candidate = "r" + seq++;
            if (used.add(candidate)) {
                result.add(candidate);
            }
        }
        return result;
    }

    private static void validateSpecBounds(K8sTieringKVCluster resource) {
        K8sTieringKVClusterSpec spec = resource.getSpec();
        if (spec == null) {
            throw new IllegalArgumentException("resource spec required");
        }
        if (spec.getMetadataReplicas() < 1
                || spec.getMetadataReplicas() > OperatorPlanner.MAX_METADATA_REPLICAS) {
            throw new IllegalArgumentException(
                    "metadataReplicas out of allowed range [1, "
                            + OperatorPlanner.MAX_METADATA_REPLICAS + "]: "
                            + spec.getMetadataReplicas());
        }
        if (spec.getStorageReplicas() < 1
                || spec.getStorageReplicas() > OperatorPlanner.MAX_STORAGE_REPLICAS) {
            throw new IllegalArgumentException(
                    "storageReplicas out of allowed range [1, "
                            + OperatorPlanner.MAX_STORAGE_REPLICAS + "]: "
                            + spec.getStorageReplicas());
        }
        int gatewayReplicas = spec.effectiveGatewayReplicas();
        if (gatewayReplicas > OperatorPlanner.MAX_GATEWAY_REPLICAS) {
            throw new IllegalArgumentException(
                    "gatewayReplicas exceeds maximum allowed bound "
                            + OperatorPlanner.MAX_GATEWAY_REPLICAS + ": " + gatewayReplicas);
        }
        List<String> declared = spec.getRegionIds();
        if (declared != null && declared.size() > OperatorPlanner.MAX_REGION_IDS) {
            throw new IllegalArgumentException(
                    "regionIds size exceeds maximum allowed bound "
                            + OperatorPlanner.MAX_REGION_IDS + ": " + declared.size());
        }
    }

    private String regionsConfig(K8sTieringKVCluster resource) {
        StringBuilder regions = new StringBuilder();
        List<String> regionIds = effectiveRegionIds(resource);
        for (int i = 0; i < regionIds.size(); i++) {
            regions.append(storageName(resource)).append('-').append(i)
                    .append(' ').append(regionIds.get(i)).append('\n');
        }
        return regions.toString();
    }

    private String regionEndpoints(K8sTieringKVCluster resource) {
        StringJoiner endpoints = new StringJoiner(",");
        List<String> regionIds = effectiveRegionIds(resource);
        for (int i = 0; i < regionIds.size(); i++) {
            endpoints.add(regionIds.get(i) + "@" + storageName(resource)
                    + "-" + i + "." + storageName(resource) + ":"
                    + STORAGE_RPC_PORT);
        }
        return endpoints.toString();
    }

    private String startScript() {
        return "#!/bin/sh\n"
                + "set -e\n"
                + "ROLE=${ROLE:?missing ROLE}\n"
                + "NODE_ID=${POD_NAME:?missing POD_NAME}\n"
                + "RPC_PORT=${RPC_PORT:-7300}\n"
                + "DATA_DIR=${DATA_DIR:-/data}\n"
                + "case \"$ROLE\" in\n"
                + "  metadata)\n"
                + "    exec java -Xmx\"${JVM_XMX:-256m}\" -cp /app/tiering-kv.jar "
                + "io.tieringkv.runtime.TxnRuntimeMain "
                + "--role metadata --node-id \"$NODE_ID\" "
                + "--rpc-port \"$RPC_PORT\" --data-dir \"$DATA_DIR\"\n"
                + "    ;;\n"
                + "  participant|storage)\n"
                + "    REGION_ID=$(awk -v name=\"$NODE_ID\" '$1 == name {print $2}' "
                + "/etc/tiering-kv/regions.conf)\n"
                + "    if [ -z \"$REGION_ID\" ]; then REGION_ID=\"r$(( ${NODE_ID##*-} + 1 ))\"; fi\n"
                + "    exec java -Xmx\"${JVM_XMX:-512m}\" -cp /app/tiering-kv.jar "
                + "io.tieringkv.runtime.TxnRuntimeMain "
                + "--role participant --node-id \"$NODE_ID\" "
                + "--region-id \"$REGION_ID\" --rpc-port \"$RPC_PORT\" "
                + "--data-dir \"$DATA_DIR\"\n"
                + "    ;;\n"
                + "  gateway)\n"
                + "    exec java -Xmx\"${JVM_XMX:-256m}\" -cp /app/tiering-kv.jar "
                + "io.tieringkv.runtime.TxnRuntimeMain "
                + "--role gateway --node-id \"$NODE_ID\" "
                + "--rpc-port \"$RPC_PORT\" --gateway-port \"${GATEWAY_PORT:-6379}\" "
                + "--metadata-node \"$METADATA_SERVICE\" "
                + "--metadata-port \"${METADATA_PORT:-7300}\" "
                + "--regions \"$REGIONS\"\n"
                + "    ;;\n"
                + "  *) echo \"unknown role $ROLE\" >&2; exit 1 ;;\n"
                + "esac\n";
    }

    private static String configHash(Map<String, String> data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            data.forEach((k, v) -> {
                md.update(k.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                md.update((v == null ? "" : v).getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            });
            return HexFormat.of().formatHex(md.digest()).substring(0, 12);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * v7.3.3 M5-P2-03：对原始 requestId 追加 8 位 SHA-256 哈希，确保净化与截断后仍严格单射，
     * 避免不同按需备份请求映射到同一 Job 名并误报旧 Job 的 SUCCEEDED 状态。
     */
    static String backupJobName(K8sTieringKVCluster resource,
                                String requestId) {
        String raw = requestId == null ? "" : requestId;
        String hash8 = shortSha256(raw, 8);
        String sanitized = raw.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (sanitized.isEmpty()) {
            sanitized = "manual";
        }
        int maxSanitized = Math.max(1, 30 - BACKUP_SUFFIX.length() - 1 - 1 - hash8.length());
        if (sanitized.length() > maxSanitized) {
            sanitized = sanitized.substring(0, maxSanitized).replaceAll("-+$", "");
            if (sanitized.isEmpty()) {
                sanitized = "req";
            }
        }
        String suffix = BACKUP_SUFFIX + "-" + sanitized + "-" + hash8;
        return childName(resource, suffix);
    }

    private static String shortSha256(String input, int hexLen) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, hexLen);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String backupRequestId(K8sTieringKVCluster resource) {
        if (resource.getMetadata() == null
                || resource.getMetadata().getAnnotations() == null) {
            return null;
        }
        String raw = resource.getMetadata().getAnnotations()
                .get(BACKUP_REQUEST_ANNOTATION);
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private static int ready(StatefulSet statefulSet) {
        if (statefulSet == null || statefulSet.getStatus() == null
                || statefulSet.getStatus().getReadyReplicas() == null) {
            return 0;
        }
        int ready = statefulSet.getStatus().getReadyReplicas();
        Integer updated = statefulSet.getStatus().getUpdatedReplicas();
        String currentRev = statefulSet.getStatus().getCurrentRevision();
        String updateRev = statefulSet.getStatus().getUpdateRevision();
        if (updated != null && currentRev != null && updateRev != null
                && !currentRev.equals(updateRev)) {
            return Math.min(ready, updated);
        }
        return ready;
    }

    private static int ready(Deployment deployment) {
        if (deployment == null || deployment.getStatus() == null
                || deployment.getStatus().getReadyReplicas() == null) {
            return 0;
        }
        int ready = deployment.getStatus().getReadyReplicas();
        Integer updated = deployment.getStatus().getUpdatedReplicas();
        Integer replicas = deployment.getSpec() == null
                ? null : deployment.getSpec().getReplicas();
        if (updated != null && replicas != null && updated < replicas) {
            return Math.min(ready, updated);
        }
        return ready;
    }

    private static void validateResourceForDelete(K8sTieringKVCluster resource) {
        if (resource == null || resource.getMetadata() == null) {
            throw new IllegalArgumentException("resource metadata required");
        }
        if (resource.getMetadata().getName() == null
                || resource.getMetadata().getName().isBlank()) {
            throw new IllegalArgumentException("resource name required");
        }
        OperatorOwnershipGuard.requireClusterUid(resource);
    }

    private static void validateResource(K8sTieringKVCluster resource) {
        if (resource == null || resource.getMetadata() == null
                || resource.getSpec() == null) {
            throw new IllegalArgumentException(
                    "resource metadata and spec required");
        }
        if (resource.getMetadata().getName() == null
                || resource.getMetadata().getName().isBlank()) {
            throw new IllegalArgumentException("resource name required");
        }
        OperatorOwnershipGuard.requireClusterUid(resource);
    }

    private static String namespace(K8sTieringKVCluster resource) {
        String namespace = resource.getMetadata().getNamespace();
        return namespace == null || namespace.isBlank() ? "default" : namespace;
    }

    private static String clusterName(K8sTieringKVCluster resource) {
        return resource.getMetadata().getName();
    }

    private static String metadataName(K8sTieringKVCluster resource) {
        return childName(resource, METADATA_SUFFIX);
    }

    private static String storageName(K8sTieringKVCluster resource) {
        return childName(resource, STORAGE_SUFFIX);
    }

    private static String gatewayName(K8sTieringKVCluster resource) {
        return childName(resource, GATEWAY_SUFFIX);
    }

    private static String configMapName(K8sTieringKVCluster resource) {
        return childName(resource, CONFIG_MAP_SUFFIX);
    }

    private static String backupName(K8sTieringKVCluster resource) {
        return childName(resource, BACKUP_SUFFIX);
    }

    /**
     * v7.3.3 M5-P2-01：保持合法短 DNS-1123 集群名 100% 向后兼容；
     * 对含点号/非法字符或超 63 字符的 CR 名自动净化并追加 8 位 SHA-256，保证严格单射且杜绝 422 校验失败。
     */
    static String childName(K8sTieringKVCluster resource,
                            String suffix) {
        String cluster = clusterName(resource);
        int maxClusterLength = Math.max(1, 63 - suffix.length() - 1);
        if (cluster.length() <= maxClusterLength && DNS_1123_LABEL.matcher(cluster).matches()) {
            return cluster + "-" + suffix;
        }
        String hash8 = shortSha256(cluster, 8);
        String sanitized = cluster.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-+|-+$", "");
        if (sanitized.isEmpty()) {
            sanitized = "c";
        }
        int maxPrefix = Math.max(1, 63 - suffix.length() - 1 - hash8.length() - 1);
        if (sanitized.length() > maxPrefix) {
            sanitized = sanitized.substring(0, maxPrefix).replaceAll("-+$", "");
            if (sanitized.isEmpty()) {
                sanitized = "c";
            }
        }
        return sanitized + "-" + hash8 + "-" + suffix;
    }

    /** v7.3.3 M5-P2-01：与 childName 同步的合法 K8s label 值（<= 63 字符，超长或非法字符单射加哈希）。 */
    static String clusterLabelValue(K8sTieringKVCluster resource) {
        String cluster = clusterName(resource);
        if (cluster.length() <= 63 && K8S_LABEL_VALUE.matcher(cluster).matches()) {
            return cluster;
        }
        String hash8 = shortSha256(cluster, 8);
        String sanitized = cluster.replaceAll("[^A-Za-z0-9_.-]+", "-")
                .replaceAll("^[^A-Za-z0-9]+|[^A-Za-z0-9]+$", "");
        if (sanitized.isEmpty()) {
            sanitized = "c";
        }
        int maxPrefix = Math.max(1, 63 - 1 - hash8.length());
        if (sanitized.length() > maxPrefix) {
            sanitized = sanitized.substring(0, maxPrefix).replaceAll("[^A-Za-z0-9]+$", "");
            if (sanitized.isEmpty()) {
                sanitized = "c";
            }
        }
        return sanitized + "-" + hash8;
    }

    private static boolean hasBackupSchedule(
            K8sTieringKVCluster resource) {
        String schedule = resource.getSpec().getBackupScheduleCron();
        return schedule != null && !schedule.isBlank();
    }

    private static void retry(Runnable operation) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_APPLY_ATTEMPTS; attempt++) {
            try {
                operation.run();
                return;
            } catch (RuntimeException failure) {
                last = failure;
                if (!retryable(failure) || attempt == MAX_APPLY_ATTEMPTS) {
                    throw failure;
                }
                try {
                    Thread.sleep(RETRY_DELAY_MILLIS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "interrupted while retrying Kubernetes write",
                            interrupted);
                }
            }
        }
        throw last;
    }

    private static boolean retryable(RuntimeException failure) {
        if (!(failure instanceof KubernetesClientException clientFailure)) {
            return false;
        }
        int code = clientFailure.getCode();
        return code == 409 || code >= 500;
    }

    private static void deleteIfPresent(Runnable operation) {
        operation.run();
    }
}
