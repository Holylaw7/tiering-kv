package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.service.ClusterTopologyService;
import io.tieringkv.webconsole.service.K8sOperatorBridgeService;
import io.tieringkv.webconsole.web.dto.ClusterDtos.ClusterTopologyView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sBackupTriggerResult;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sClusterListView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sClusterSummary;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sScaleRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetCreateRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetTestResult;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetUpdateRequest;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sTargetView;
import io.tieringkv.webconsole.web.dto.ClusterDtos.K8sUpgradeRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 分布式集群拓扑与多 Kubernetes 集群联邦接口（v6.2.0 C2 + Wave 4 U2，ADR-0380）。 */
@RestController
@RequestMapping("/api/v1/cluster")
public class ClusterController {

    private final ClusterTopologyService topologyService;
    private final K8sOperatorBridgeService k8sBridgeService;

    public ClusterController(ClusterTopologyService topologyService,
                             K8sOperatorBridgeService k8sBridgeService) {
        this.topologyService = topologyService;
        this.k8sBridgeService = k8sBridgeService;
    }

    @GetMapping("/topology")
    public ApiResponse<ClusterTopologyView> topology(@RequestParam Long instanceId) {
        return ApiResponse.ok(topologyService.inspect(instanceId));
    }

    // ==================== 联邦目标管理（CRUD + 连通性探测） ====================

    @GetMapping("/k8s/targets")
    public ApiResponse<List<K8sTargetView>> listK8sTargets() {
        return ApiResponse.ok(k8sBridgeService.listTargets());
    }

    @PostMapping("/k8s/targets")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<K8sTargetView> createK8sTarget(@Valid @RequestBody K8sTargetCreateRequest request) {
        return ApiResponse.ok(k8sBridgeService.createTarget(request));
    }

    @PutMapping("/k8s/targets/{targetKey}")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<K8sTargetView> updateK8sTarget(@PathVariable String targetKey,
                                                      @Valid @RequestBody K8sTargetUpdateRequest request) {
        return ApiResponse.ok(k8sBridgeService.updateTarget(targetKey, request));
    }

    @DeleteMapping("/k8s/targets/{targetKey}")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Void> deleteK8sTarget(@PathVariable String targetKey) {
        k8sBridgeService.deleteTarget(targetKey);
        return ApiResponse.ok(null);
    }

    @PostMapping("/k8s/targets/{targetKey}/test")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<K8sTargetTestResult> testK8sTarget(@PathVariable String targetKey) {
        return ApiResponse.ok(k8sBridgeService.testTarget(targetKey));
    }

    // ==================== 多集群聚合列表与目标限定 CR 变更 ====================

    @GetMapping("/k8s/clusters")
    public ApiResponse<K8sClusterListView> k8sClusters(
            @RequestParam(required = false) String targetKey) {
        if (targetKey == null || targetKey.isBlank()) {
            return ApiResponse.ok(k8sBridgeService.listClusters());
        }
        return ApiResponse.ok(k8sBridgeService.listClusters(targetKey));
    }

    @PostMapping("/k8s/targets/{targetKey}/clusters/{name}/scale")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<K8sClusterSummary> scaleTargetCluster(@PathVariable String targetKey,
                                                             @PathVariable String name,
                                                             @Valid @RequestBody K8sScaleRequest request) {
        return ApiResponse.ok(k8sBridgeService.scaleCluster(targetKey, name, request));
    }

    @PostMapping("/k8s/targets/{targetKey}/clusters/{name}/upgrade")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<K8sClusterSummary> upgradeTargetCluster(@PathVariable String targetKey,
                                                               @PathVariable String name,
                                                               @Valid @RequestBody K8sUpgradeRequest request) {
        return ApiResponse.ok(k8sBridgeService.upgradeCluster(targetKey, name, request));
    }

    @PostMapping("/k8s/targets/{targetKey}/clusters/{name}/backup")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<K8sBackupTriggerResult> triggerTargetBackup(@PathVariable String targetKey,
                                                                   @PathVariable String name) {
        return ApiResponse.ok(k8sBridgeService.triggerBackup(targetKey, name));
    }

    // ==================== 向后兼容单集群路由（支持可选 ?targetKey=，多目标省略时 Fail-Closed 400） ====================

    @PostMapping("/k8s/clusters/{name}/scale")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<K8sClusterSummary> scaleCluster(@PathVariable String name,
                                                       @RequestParam(required = false) String targetKey,
                                                       @Valid @RequestBody K8sScaleRequest request) {
        if (targetKey == null || targetKey.isBlank()) {
            return ApiResponse.ok(k8sBridgeService.scaleCluster(name, request));
        }
        return ApiResponse.ok(k8sBridgeService.scaleCluster(targetKey, name, request));
    }

    @PostMapping("/k8s/clusters/{name}/upgrade")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<K8sClusterSummary> upgradeCluster(@PathVariable String name,
                                                         @RequestParam(required = false) String targetKey,
                                                         @Valid @RequestBody K8sUpgradeRequest request) {
        if (targetKey == null || targetKey.isBlank()) {
            return ApiResponse.ok(k8sBridgeService.upgradeCluster(name, request));
        }
        return ApiResponse.ok(k8sBridgeService.upgradeCluster(targetKey, name, request));
    }

    @PostMapping("/k8s/clusters/{name}/backup")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<K8sBackupTriggerResult> triggerBackup(@PathVariable String name,
                                                             @RequestParam(required = false) String targetKey) {
        if (targetKey == null || targetKey.isBlank()) {
            return ApiResponse.ok(k8sBridgeService.triggerBackup(name));
        }
        return ApiResponse.ok(k8sBridgeService.triggerBackup(targetKey, name));
    }
}
