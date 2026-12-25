package io.tieringkv.operator;

import java.util.ArrayList;
import java.util.List;

/**
 * Operator 计划引擎（ADR-0107）：desired vs current → 动作列表。
 * 动作顺序：CREATE → REPLACE → SCALE → UPGRADE → BACKUP。
 */
public final class OperatorPlanner {

    /** CRD 与计划引擎统一副本与区域硬上界（v7.3.3 M5-P1-02，防无界扩张 OOM/API 放大）。 */
    public static final int MAX_METADATA_REPLICAS = 9;
    public static final int MAX_STORAGE_REPLICAS = 128;
    public static final int MAX_GATEWAY_REPLICAS = 64;
    public static final int MAX_REGION_IDS = 128;

    public List<OperatorAction> plan(TieringKVClusterSpec spec,
                                     TieringKVClusterStatus current,
                                     long generation) {
        return plan(spec, current, generation, -1);
    }

    /** 扩展计划引擎（v6.5.2 P1-29）：显式校验 gatewayReplicas 漂移，杜绝 Gateway 归零后 CR 卡死 UPGRADING。 */
    public List<OperatorAction> plan(TieringKVClusterSpec spec,
                                     TieringKVClusterStatus current,
                                     long generation,
                                     int expectedGateway) {
        validate(spec);
        if (expectedGateway > MAX_GATEWAY_REPLICAS) {
            throw new IllegalArgumentException(
                    "gatewayReplicas exceeds maximum allowed bound " + MAX_GATEWAY_REPLICAS
                            + ": " + expectedGateway);
        }
        List<OperatorAction> actions = new ArrayList<>();
        if (current.readyMetadata() == 0 && current.readyStorage() == 0
                && current.readyGateway() == 0) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.CREATE, "cluster",
                    "create metadata/storage/gateway"));
        }
        if (current.readyMetadata() < spec.metadataReplicas()) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.SCALE_UP, "metadata",
                    "metadata replicas " + current.readyMetadata()
                            + " -> " + spec.metadataReplicas()));
        } else if (current.readyMetadata() > spec.metadataReplicas()) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.SCALE_DOWN, "metadata",
                    "metadata replicas " + current.readyMetadata()
                            + " -> " + spec.metadataReplicas()));
        }
        if (current.readyStorage() < spec.storageReplicas()) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.SCALE_UP, "storage",
                    "storage replicas " + current.readyStorage()
                            + " -> " + spec.storageReplicas()));
        } else if (current.readyStorage() > spec.storageReplicas()) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.SCALE_DOWN, "storage",
                    "storage replicas " + current.readyStorage()
                            + " -> " + spec.storageReplicas()));
        }
        if (expectedGateway >= 0) {
            if (current.readyGateway() < expectedGateway) {
                actions.add(new OperatorAction(
                        OperatorAction.ActionType.SCALE_UP, "gateway",
                        "gateway replicas " + current.readyGateway()
                                + " -> " + expectedGateway));
            } else if (current.readyGateway() > expectedGateway) {
                actions.add(new OperatorAction(
                        OperatorAction.ActionType.SCALE_DOWN, "gateway",
                        "gateway replicas " + current.readyGateway()
                                + " -> " + expectedGateway));
            }
        }
        if (current.observedGeneration() < generation) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.UPGRADE, "image",
                    "roll image to " + spec.image()));
        }
        if (spec.backupScheduleCron() != null
                && !spec.backupScheduleCron().isBlank()) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.TRIGGER_BACKUP, "backup",
                    "schedule " + spec.backupScheduleCron()));
        }
        if (actions.isEmpty()) {
            actions.add(new OperatorAction(
                    OperatorAction.ActionType.NOOP, "none",
                    "converged"));
        }
        actions.sort(null);
        return List.copyOf(actions);
    }

    public void validate(TieringKVClusterSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("spec required");
        }
        if (spec.metadataReplicas() < 1 || spec.storageReplicas() < 1) {
            throw new IllegalArgumentException(
                    "replicas must be >= 1");
        }
        if (spec.metadataReplicas() > MAX_METADATA_REPLICAS) {
            throw new IllegalArgumentException(
                    "metadataReplicas exceeds maximum allowed bound " + MAX_METADATA_REPLICAS
                            + ": " + spec.metadataReplicas());
        }
        if (spec.storageReplicas() > MAX_STORAGE_REPLICAS) {
            throw new IllegalArgumentException(
                    "storageReplicas exceeds maximum allowed bound " + MAX_STORAGE_REPLICAS
                            + ": " + spec.storageReplicas());
        }
        if (spec.regionIds() == null || spec.regionIds().isEmpty()) {
            throw new IllegalArgumentException("region ids required");
        }
        if (spec.regionIds().size() > MAX_REGION_IDS) {
            throw new IllegalArgumentException(
                    "regionIds size exceeds maximum allowed bound " + MAX_REGION_IDS
                            + ": " + spec.regionIds().size());
        }
        if (spec.image() == null || spec.image().isBlank()) {
            throw new IllegalArgumentException("image required");
        }
        if (spec.metadataReplicas() % 2 == 0) {
            throw new IllegalArgumentException(
                    "metadata replicas must be odd (raft quorum)");
        }
    }
}
