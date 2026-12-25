package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMeta;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Operator 写前 fencing 与快照新鲜度守卫（v7.3.3 Wave 2 Step 2.4 / M5-P1-01）：
 * <ul>
 *   <li>每次 CR 写操作（finalizer upsert、子资源 apply、status 回写）前均校验实例未关闭且持有 Leader Lease；</li>
 *   <li>维护每 CR {@code (uid, generation, resourceVersion)} 单调高水位，拒绝迟到 resync/watch 旧快照回退状态或触发旧动作；</li>
 *   <li>409 状态回写重试前校验 UID 一致性与 {@code observedGeneration} 非回退，防止误写重建 CR 或倒退状态。</li>
 * </ul>
 */
final class OperatorWriteGuard {

    enum Mode {
        /** Watch / 定时 resync 回调路径：必须同时处于 watching 且（启用选主时）持有 Lease。 */
        STRICT,
        /** 直接 reconcileNow 入口：校验未关闭且（启用选主时）持有 Lease，并强制高水位新鲜度校验。 */
        DIRECT
    }

    private record Watermark(String uid, long generation, long resourceVersion, boolean hasResourceVersion) {
    }

    private final ConcurrentHashMap<String, Watermark> highWatermarks = new ConcurrentHashMap<>();

    boolean isWritePermitted(boolean closed,
                             boolean watching,
                             OperatorLeaderElector leaderElector,
                             Mode mode) {
        if (closed) {
            return false;
        }
        if (leaderElector != null && !leaderElector.isLeader()) {
            return false;
        }
        return mode != Mode.STRICT || watching;
    }

    boolean isFreshSnapshot(String key, K8sTieringKVCluster resource) {
        if (key == null || resource == null || resource.getMetadata() == null) {
            return true;
        }
        Watermark hw = highWatermarks.get(key);
        if (hw == null) {
            return true;
        }
        Watermark incoming = extractWatermark(resource);
        if (hasText(hw.uid()) && hasText(incoming.uid()) && !Objects.equals(hw.uid(), incoming.uid())) {
            // 同名 CR 被删除重建（新 UID），放行并将在提交后刷新高水位
            return true;
        }
        if (hw.generation() != Long.MIN_VALUE && incoming.generation() != Long.MIN_VALUE) {
            if (incoming.generation() < hw.generation()) {
                return false;
            }
            if (incoming.generation() > hw.generation()) {
                return true;
            }
        }
        if (hw.hasResourceVersion() && incoming.hasResourceVersion()
                && incoming.resourceVersion() < hw.resourceVersion()) {
            return false;
        }
        return true;
    }

    void recordCommitted(String key, K8sTieringKVCluster resource) {
        if (key == null || resource == null || resource.getMetadata() == null) {
            return;
        }
        Watermark incoming = extractWatermark(resource);
        if (incoming.generation() == Long.MIN_VALUE && !incoming.hasResourceVersion() && !hasText(incoming.uid())) {
            return;
        }
        highWatermarks.compute(key, (ignored, existing) -> {
            if (existing == null) {
                return incoming;
            }
            if (hasText(existing.uid()) && hasText(incoming.uid())
                    && !Objects.equals(existing.uid(), incoming.uid())) {
                return incoming;
            }
            long mergedGen = Math.max(existing.generation(), incoming.generation());
            boolean mergedHasRv = existing.hasResourceVersion() || incoming.hasResourceVersion();
            long mergedRv;
            if (existing.hasResourceVersion() && incoming.hasResourceVersion()) {
                mergedRv = Math.max(existing.resourceVersion(), incoming.resourceVersion());
            } else {
                mergedRv = incoming.hasResourceVersion() ? incoming.resourceVersion() : existing.resourceVersion();
            }
            String mergedUid = hasText(incoming.uid()) ? incoming.uid() : existing.uid();
            return new Watermark(mergedUid, mergedGen, mergedRv, mergedHasRv);
        });
    }

    void forget(String key) {
        if (key != null) {
            highWatermarks.remove(key);
        }
    }

    /** 供 Fabric8OperatorClient 409 重试前校验：禁止跨 UID 覆写重建 CR，禁止 observedGeneration 回退。 */
    static boolean isStatusRetrySafe(K8sTieringKVCluster desired, K8sTieringKVCluster latest) {
        if (desired == null || latest == null) {
            return false;
        }
        String desiredUid = desired.getMetadata() == null ? null : desired.getMetadata().getUid();
        String latestUid = latest.getMetadata() == null ? null : latest.getMetadata().getUid();
        if (hasText(desiredUid) && hasText(latestUid) && !Objects.equals(desiredUid, latestUid)) {
            return false;
        }
        K8sTieringKVClusterStatus desiredStatus = desired.getStatus();
        K8sTieringKVClusterStatus latestStatus = latest.getStatus();
        if (desiredStatus != null && latestStatus != null
                && latestStatus.getObservedGeneration() > desiredStatus.getObservedGeneration()) {
            return false;
        }
        return true;
    }

    private static Watermark extractWatermark(K8sTieringKVCluster resource) {
        ObjectMeta meta = resource.getMetadata();
        String uid = meta == null ? null : meta.getUid();
        long gen = (meta == null || meta.getGeneration() == null) ? Long.MIN_VALUE : meta.getGeneration();
        String rawRv = meta == null ? null : meta.getResourceVersion();
        if (hasText(rawRv)) {
            try {
                long parsedRv = Long.parseLong(rawRv.trim());
                if (parsedRv >= 0L) {
                    return new Watermark(uid, gen, parsedRv, true);
                }
            } catch (NumberFormatException ignored) {
                // 非纯数字 resourceVersion 时退回 generation 比较
            }
        }
        return new Watermark(uid, gen, 0L, false);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
