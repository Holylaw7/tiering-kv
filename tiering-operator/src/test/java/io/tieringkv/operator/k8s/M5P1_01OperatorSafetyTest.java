package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.tieringkv.operator.OperatorAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * M5-P1-01 预检 Red 测试（Tiering-KV v7.3.2 修前基线 d8638ffb）。
 *
 * <p>覆盖两项 Operator 调谐安全契约：</p>
 * <ol>
 *   <li>过期的 resync/watch 快照（旧 generation / 旧 resourceVersion）不得覆盖较新状态，
 *       也不得基于旧快照执行动作或写回状态；</li>
 *   <li>{@code OperatorLeaderElector.isLeader() == false} 的备副本不得执行 reconcile、
 *       不得写入 CR/status、不得下发任何动作。</li>
 * </ol>
 *
 * <p>当前实现 {@code TieringKVOperator.reconcileNow()} 入口没有任何 leadership 检查，
 * 也没有对快照 generation/resourceVersion 新鲜度做校验，因此以下测试在修前为 Red；
 * 修复后应变为 Green。</p>
 */
@EnableKubernetesMockClient(crud = true)
@Timeout(15)
class M5P1_01OperatorSafetyTest {

    private static final String NAMESPACE = "tiering-kv";

    KubernetesClient kubernetesClient;

    @Test
    void staleResyncSnapshotMustNotRegressNewerStatusOrTriggerWrites() {
        RecordingOperatorClient client = new RecordingOperatorClient();
        List<OperatorAction> appliedActions = new ArrayList<>();
        try (TieringKVOperator operator = new TieringKVOperator(
                kubernetesClient, client,
                (resource, action) -> appliedActions.add(action))) {

            // 基线：先按较新的 generation=2 / resourceVersion=2 完成一次 reconcile。
            K8sTieringKVCluster newer = sampleCluster("stale-guard", 2L, "2");
            newer.getMetadata().setFinalizers(new ArrayList<>(
                    List.of(TieringKVOperator.FINALIZER)));
            operator.reconcileNow(newer);

            long writesAfterNewer = client.totalWrites();
            int actionsAfterNewer = appliedActions.size();
            long observedAfterNewer = client.storedObservedGeneration();
            assertSoftly(softly -> {
                softly.assertThat(observedAfterNewer)
                        .as("baseline: gen=2 reconcile must persist status.observedGeneration=2")
                        .isEqualTo(2L);
                softly.assertThat(actionsAfterNewer)
                        .as("baseline: gen=2 reconcile must execute planned actions")
                        .isPositive();
                softly.assertThat(writesAfterNewer)
                        .as("baseline: gen=2 reconcile must write status")
                        .isPositive();
            });

            // 过期快照：resync 排队期间旧视图（gen=1 / resourceVersion=1，旧 status）迟到。
            K8sTieringKVCluster stale = sampleCluster("stale-guard", 1L, "1");
            stale.getMetadata().setFinalizers(new ArrayList<>(
                    List.of(TieringKVOperator.FINALIZER)));
            K8sTieringKVClusterStatus staleStatus = new K8sTieringKVClusterStatus();
            staleStatus.setPhase("PENDING");
            staleStatus.setObservedGeneration(0L);
            stale.setStatus(staleStatus);

            // 修复后此处可直接跳过或显式拒绝；无论哪种方式都不得产生写入/动作/状态回退。
            Throwable staleReconcileFailure = catchThrowable(() -> operator.reconcileNow(stale));

            assertSoftly(softly -> {
                softly.assertThat(client.totalWrites())
                        .as("stale resync snapshot (generation=1, resourceVersion=1) must not trigger any client write after generation=2 was reconciled; writeLog="
                                + client.writeLog() + ", staleReconcileFailure=" + staleReconcileFailure)
                        .isEqualTo(writesAfterNewer);
                softly.assertThat(client.storedObservedGeneration())
                        .as("status.observedGeneration must not regress from 2 to 1 after a stale resync snapshot; statusWrites="
                                + client.statusWriteGenerations())
                        .isEqualTo(2L);
                softly.assertThat(appliedActions)
                        .as("stale resync snapshot must not execute any actions")
                        .hasSize(actionsAfterNewer);
            });
        }
    }

    @Test
    void nonLeaderMustNotReconcileOrWrite() {
        OperatorLeaderElector incumbent = new OperatorLeaderElector(
                kubernetesClient, NAMESPACE, "tiering-kv-operator-leader",
                "operator-incumbent", 30);
        OperatorLeaderElector standby = new OperatorLeaderElector(
                kubernetesClient, NAMESPACE, "tiering-kv-operator-leader",
                "operator-standby", 30);
        try {
            // 先让 incumbent 拿到有效 Lease，确保 standby 的 isLeader()==false 来自真实选主结果。
            assertSoftly(softly -> {
                softly.assertThat(incumbent.tryAcquireOrRenew())
                        .as("baseline: incumbent acquires the leader Lease").isTrue();
                softly.assertThat(standby.tryAcquireOrRenew())
                        .as("baseline: standby must not acquire a Lease held by an active incumbent")
                        .isFalse();
                softly.assertThat(standby.isLeader())
                        .as("baseline: standby.isLeader() must be false").isFalse();
            });

            RecordingOperatorClient client = new RecordingOperatorClient();
            List<OperatorAction> appliedActions = new ArrayList<>();
            try (TieringKVOperator operator = new TieringKVOperator(
                    kubernetesClient, client,
                    (resource, action) -> appliedActions.add(action),
                    NAMESPACE, standby)) {
                K8sTieringKVCluster cluster = sampleCluster("standby-cr", 1L, "1");
                // 修复后可静默跳过或显式拒绝；契约是不得写 client、不得执行动作。
                Throwable reconcileFailure = catchThrowable(
                        () -> operator.reconcileNow(cluster));
                String failureSummary = String.valueOf(reconcileFailure);
                assertSoftly(softly -> {
                    softly.assertThat(client.totalWrites())
                            .as("non-leader reconcileNow must not perform any client write; writeLog="
                                    + client.writeLog() + ", failure=" + failureSummary)
                            .isZero();
                    softly.assertThat(client.upsertGenerations())
                            .as("non-leader must not upsert CR/finalizer").isEmpty();
                    softly.assertThat(client.statusWriteGenerations())
                            .as("non-leader must not write status").isEmpty();
                    softly.assertThat(appliedActions)
                            .as("non-leader must not execute any OperatorAction")
                            .isEmpty();
                });
            }
        } finally {
            incumbent.release();
        }
    }

    private static K8sTieringKVCluster sampleCluster(String name,
                                                     long generation,
                                                     String resourceVersion) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(NAMESPACE);
        meta.setUid("uid-" + name);
        meta.setGeneration(generation);
        meta.setResourceVersion(resourceVersion);
        cluster.setMetadata(meta);
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(3);
        spec.setStorageReplicas(2);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("tiering-kv:v1");
        cluster.setSpec(spec);
        return cluster;
    }

    /** 内存 fake：按调用时刻记录写入快照，不持有可变 resource 引用，模拟服务端已落盘状态。 */
    private static final class RecordingOperatorClient implements OperatorClient {
        private final List<String> writeLog = new ArrayList<>();
        private final List<Long> upsertGenerations = new ArrayList<>();
        private final List<Long> statusWriteGenerations = new ArrayList<>();
        private long storedObservedGeneration = Long.MIN_VALUE;

        @Override
        public void upsert(K8sTieringKVCluster resource) {
            writeLog.add("upsert");
            upsertGenerations.add(generationOf(resource));
        }

        @Override
        public void updateStatus(K8sTieringKVCluster resource) {
            writeLog.add("updateStatus");
            long observed = resource == null || resource.getStatus() == null
                    ? Long.MIN_VALUE
                    : resource.getStatus().getObservedGeneration();
            statusWriteGenerations.add(observed);
            storedObservedGeneration = observed;
        }

        int totalWrites() {
            return writeLog.size();
        }

        long storedObservedGeneration() {
            return storedObservedGeneration;
        }

        List<String> writeLog() {
            return List.copyOf(writeLog);
        }

        List<Long> upsertGenerations() {
            return List.copyOf(upsertGenerations);
        }

        List<Long> statusWriteGenerations() {
            return List.copyOf(statusWriteGenerations);
        }

        private static long generationOf(K8sTieringKVCluster resource) {
            return resource == null || resource.getMetadata() == null
                    || resource.getMetadata().getGeneration() == null
                    ? Long.MIN_VALUE
                    : resource.getMetadata().getGeneration();
        }
    }
}
