package io.tieringkv.webconsole.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

/** 分布式集群拓扑与多 Kubernetes 集群联邦 DTO（v6.2.0 C2 + Wave 4 U2，ADR-0380）。 */
public final class ClusterDtos {

    private ClusterDtos() {
    }

    public record RegionNodeView(
            int index,
            String regionId,
            String host,
            int port,
            int slotCount,
            double slotPercent) {
    }

    public record TransactionMetricsView(
            long beginTxn,
            long activeTxn,
            long committedTxn,
            long rollbackTxn,
            long conflictTxn,
            long abortTxn,
            long recoveryTxn,
            long lockCount,
            double commitLatencyMs,
            double prepareLatencyMs,
            long networkRetry,
            double lockWaitMs,
            long regionCount) {
    }

    public record PersistenceStatusView(
            boolean bgsaveInProgress,
            long lastSaveTime,
            String lastStatus,
            long lastDurationMillis,
            String lastError) {
    }

    public record ClusterTopologyView(
            Long instanceId,
            String instanceName,
            String mode,
            boolean distributed,
            String nodeId,
            String version,
            long totalKeys,
            int totalSlots,
            int regionCount,
            List<RegionNodeView> regions,
            TransactionMetricsView transaction,
            PersistenceStatusView persistence) {
    }

    public record K8sClusterSummary(
            String name,
            String namespace,
            String phase,
            String image,
            int metadataReplicas,
            int readyMetadata,
            int storageReplicas,
            int readyStorage,
            int gatewayReplicas,
            int readyGateway,
            List<String> regionIds,
            Long generation,
            Long observedGeneration,
            String lastAction,
            String lastBackupJob,
            String lastBackupStatus,
            String lastBackupTime,
            String backupScheduleCron,
            String message,
            String createdAt,
            String targetKey,
            String targetName,
            String region,
            String environment) {

        /** 向后兼容旧单集群构造签名。 */
        public K8sClusterSummary(
                String name, String namespace, String phase, String image,
                int metadataReplicas, int readyMetadata,
                int storageReplicas, int readyStorage,
                int gatewayReplicas, int readyGateway,
                List<String> regionIds, Long generation, Long observedGeneration,
                String lastAction, String lastBackupJob, String lastBackupStatus,
                String lastBackupTime, String backupScheduleCron, String message, String createdAt) {
            this(name, namespace, phase, image, metadataReplicas, readyMetadata,
                    storageReplicas, readyStorage, gatewayReplicas, readyGateway,
                    regionIds, generation, observedGeneration, lastAction, lastBackupJob,
                    lastBackupStatus, lastBackupTime, backupScheduleCron, message, createdAt,
                    "default", "Default (Env)", null, "default");
        }
    }

    public record K8sTargetStatusView(
            String targetKey,
            String displayName,
            String region,
            String environment,
            String namespace,
            String source,
            boolean reachable,
            long latencyMs,
            int clusterCount,
            String error) {
    }

    public record K8sClusterListView(
            boolean enabled,
            String namespace,
            String apiServer,
            String message,
            List<K8sClusterSummary> clusters,
            List<K8sTargetStatusView> targetStatuses) {

        public K8sClusterListView {
            clusters = clusters == null ? List.of() : List.copyOf(clusters);
            targetStatuses = targetStatuses == null ? List.of() : List.copyOf(targetStatuses);
        }

        /** 向后兼容旧单集群构造签名。 */
        public K8sClusterListView(boolean enabled, String namespace, String apiServer,
                                  String message, List<K8sClusterSummary> clusters) {
            this(enabled, namespace, apiServer, message, clusters, List.of());
        }
    }

    public record K8sScaleRequest(
            @Min(value = 1, message = "存储节点数至少为 1") @Max(value = 32, message = "存储节点数不能超过 32")
            Integer storageReplicas,
            @Min(value = 1, message = "网关节点数至少为 1") @Max(value = 16, message = "网关节点数不能超过 16")
            Integer gatewayReplicas,
            @Min(value = 1, message = "元数据节点数至少为 1") @Max(value = 7, message = "元数据节点数不能超过 7")
            Integer metadataReplicas) {
    }

    public record K8sUpgradeRequest(
            @NotBlank(message = "目标镜像不能为空") @Size(max = 256, message = "镜像地址长度不能超过 256")
            String image) {
    }

    public record K8sBackupTriggerResult(
            String targetKey,
            String clusterName,
            String namespace,
            String requestId,
            String message) {

        /** 向后兼容旧单集群构造签名。 */
        public K8sBackupTriggerResult(String clusterName, String namespace, String requestId, String message) {
            this("default", clusterName, namespace, requestId, message);
        }
    }

    /** 联邦目标脱敏视图（严禁包含明文或密文 Bearer Token）。 */
    public record K8sTargetView(
            Long id,
            String targetKey,
            String displayName,
            String region,
            String environment,
            String apiServer,
            String namespace,
            boolean enabled,
            boolean hasToken,
            boolean hasCustomCa,
            String source,
            boolean readOnly,
            String createdBy,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {
    }

    public record K8sTargetCreateRequest(
            @NotBlank(message = "目标标识不能为空") @Size(max = 64, message = "目标标识长度不能超过 64")
            String targetKey,
            @NotBlank(message = "展示名称不能为空") @Size(max = 128, message = "展示名称长度不能超过 128")
            String displayName,
            @Size(max = 64, message = "区域标识长度不能超过 64")
            String region,
            @Size(max = 32, message = "环境标识长度不能超过 32")
            String environment,
            @NotBlank(message = "API Server 地址不能为空") @Size(max = 512, message = "API Server 地址长度不能超过 512")
            String apiServer,
            @NotBlank(message = "命名空间不能为空") @Size(max = 63, message = "命名空间长度不能超过 63")
            String namespace,
            @NotBlank(message = "ServiceAccount Bearer Token 不能为空") @Size(max = 8192, message = "Token 长度超出上限")
            String bearerToken,
            @Size(max = 65536, message = "CA 证书长度不能超过 64 KB")
            String caCertPem,
            Boolean enabled) {
    }

    public record K8sTargetUpdateRequest(
            @NotBlank(message = "展示名称不能为空") @Size(max = 128, message = "展示名称长度不能超过 128")
            String displayName,
            @Size(max = 64, message = "区域标识长度不能超过 64")
            String region,
            @Size(max = 32, message = "环境标识长度不能超过 32")
            String environment,
            @NotBlank(message = "API Server 地址不能为空") @Size(max = 512, message = "API Server 地址长度不能超过 512")
            String apiServer,
            @NotBlank(message = "命名空间不能为空") @Size(max = 63, message = "命名空间长度不能超过 63")
            String namespace,
            @Size(max = 8192, message = "Token 长度超出上限")
            String bearerToken,
            @Size(max = 65536, message = "CA 证书长度不能超过 64 KB")
            String caCertPem,
            Boolean clearCaCert,
            Boolean enabled) {
    }

    public record K8sTargetTestResult(
            String targetKey,
            String displayName,
            boolean reachable,
            long latencyMs,
            int clusterCount,
            Integer httpStatus,
            String error) {
    }
}
