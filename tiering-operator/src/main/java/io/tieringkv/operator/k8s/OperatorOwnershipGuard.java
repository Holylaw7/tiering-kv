package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;

import java.util.List;

/**
 * Operator 子资源属主（controller ownerReference UID）统一围栏（v7.3.3 M5-P1-04）。
 *
 * <p>在修改、复用、观测或删除任意子资源（ConfigMap / StatefulSet / Deployment / Service /
 * CronJob / Job）前，严格核验目标资源的 {@code metadata.ownerReferences} 包含指向当前
 * {@code TieringKVCluster} 且 {@code controller=true}、{@code kind=TieringKVCluster}、
 * {@code name} 与 {@code uid} 完全匹配的属主记录，杜绝同名资源静默接管或盲删。</p>
 */
final class OperatorOwnershipGuard {

    static final String OWNER_KIND = "TieringKVCluster";

    private OperatorOwnershipGuard() {
    }

    /** 校验 CR 必须具备非空 metadata.uid（K8s 持久化对象不变量），否则拒绝执行任何写入/删除。 */
    static String requireClusterUid(K8sTieringKVCluster owner) {
        if (owner == null || owner.getMetadata() == null) {
            throw new IllegalArgumentException("TieringKVCluster metadata required");
        }
        String uid = owner.getMetadata().getUid();
        if (uid == null || uid.isBlank()) {
            throw new IllegalArgumentException(
                    "TieringKVCluster metadata.uid required for ownership verification");
        }
        return uid;
    }

    /** 判断子资源是否由指定 TieringKVCluster 以 controller ownerReference（含 UID）明确控制。 */
    static boolean isOwnedByCluster(HasMetadata child, K8sTieringKVCluster owner) {
        if (child == null || owner == null) {
            return false;
        }
        ObjectMeta childMeta = child.getMetadata();
        ObjectMeta ownerMeta = owner.getMetadata();
        if (childMeta == null || ownerMeta == null) {
            return false;
        }
        String ownerUid = ownerMeta.getUid();
        String ownerName = ownerMeta.getName();
        if (ownerUid == null || ownerUid.isBlank() || ownerName == null || ownerName.isBlank()) {
            return false;
        }
        List<OwnerReference> refs = childMeta.getOwnerReferences();
        if (refs == null || refs.isEmpty()) {
            return false;
        }
        for (OwnerReference ref : refs) {
            if (ref != null
                    && Boolean.TRUE.equals(ref.getController())
                    && OWNER_KIND.equals(ref.getKind())
                    && ownerName.equals(ref.getName())
                    && ownerUid.equals(ref.getUid())) {
                return true;
            }
        }
        return false;
    }

    /** 写前属主断言：若同名子资源已存在但不受当前 CR 控制，立即抛出冲突异常，绝不覆盖或静默接管。 */
    static void assertOwnedForMutation(HasMetadata existing, K8sTieringKVCluster owner, String kind) {
        if (existing == null) {
            return;
        }
        requireClusterUid(owner);
        if (!isOwnedByCluster(existing, owner)) {
            String childName = existing.getMetadata() == null ? "<unknown>" : existing.getMetadata().getName();
            String ownerName = owner.getMetadata().getName();
            String ownerUid = owner.getMetadata().getUid();
            throw new IllegalStateException(
                    "refusing to modify or adopt " + kind + "/" + childName
                            + ": resource is not controlled by TieringKVCluster/" + ownerName
                            + " (uid=" + ownerUid + ")");
        }
    }
}
