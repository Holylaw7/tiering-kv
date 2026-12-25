package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OperatorWriteGuard 细粒度边界验证（M5-P1-01）：
 * 同代旧 resourceVersion 拒绝、删除重建（新 UID）放行、409 状态重试防 UID 错位与 observedGeneration 回退。
 */
class OperatorWriteGuardTest {

    private static K8sTieringKVCluster cr(String uid, Long gen, String rv, long observedGen) {
        K8sTieringKVCluster c = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setNamespace("tiering-kv");
        meta.setName("demo");
        meta.setUid(uid);
        meta.setGeneration(gen);
        meta.setResourceVersion(rv);
        c.setMetadata(meta);
        K8sTieringKVClusterStatus status = new K8sTieringKVClusterStatus();
        status.setObservedGeneration(observedGen);
        c.setStatus(status);
        return c;
    }

    @Test
    void watermarkRejectsLowerGenerationAndLowerResourceVersionButAllowsSameVersionAndRecreatedUid() {
        OperatorWriteGuard guard = new OperatorWriteGuard();
        String key = "tiering-kv/demo";

        K8sTieringKVCluster gen2Rv10 = cr("uid-1", 2L, "10", 2L);
        assertThat(guard.isFreshSnapshot(key, gen2Rv10)).isTrue();
        guard.recordCommitted(key, gen2Rv10);

        // 更低 generation -> 拒绝
        assertThat(guard.isFreshSnapshot(key, cr("uid-1", 1L, "99", 1L))).isFalse();
        // 同 generation 但更低 resourceVersion -> 拒绝
        assertThat(guard.isFreshSnapshot(key, cr("uid-1", 2L, "9", 2L))).isFalse();
        // 同 generation 且同 resourceVersion（稳态 resync）-> 放行
        assertThat(guard.isFreshSnapshot(key, cr("uid-1", 2L, "10", 2L))).isTrue();
        // 同 generation 更高 resourceVersion -> 放行
        assertThat(guard.isFreshSnapshot(key, cr("uid-1", 2L, "11", 2L))).isTrue();
        // 删除重建（新 UID，generation 重回 1）-> 放行并刷新高水位
        K8sTieringKVCluster recreated = cr("uid-2", 1L, "1", 0L);
        assertThat(guard.isFreshSnapshot(key, recreated)).isTrue();
        guard.recordCommitted(key, recreated);
        assertThat(guard.isFreshSnapshot(key, cr("uid-2", 1L, "1", 1L))).isTrue();

        guard.forget(key);
        assertThat(guard.isFreshSnapshot(key, cr("uid-1", 1L, "1", 0L))).isTrue();
    }

    @Test
    void statusRetryGuardBlocksUidMismatchAndObservedGenerationRegression() {
        K8sTieringKVCluster desired = cr("uid-old", 2L, "5", 2L);
        K8sTieringKVCluster recreatedSameName = cr("uid-new", 1L, "1", 1L);
        K8sTieringKVCluster newerStatus = cr("uid-old", 3L, "8", 3L);
        K8sTieringKVCluster olderStatus = cr("uid-old", 2L, "6", 1L);

        assertThat(OperatorWriteGuard.isStatusRetrySafe(desired, null)).isFalse();
        assertThat(OperatorWriteGuard.isStatusRetrySafe(desired, recreatedSameName)).isFalse();
        assertThat(OperatorWriteGuard.isStatusRetrySafe(desired, newerStatus)).isFalse();
        assertThat(OperatorWriteGuard.isStatusRetrySafe(desired, olderStatus)).isTrue();
    }
}
