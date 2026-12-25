package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * M5-P1-03 预检 Red 测试（Tiering-KV v7.3.2 修前基线 d8638ffb）。
 *
 * <p>复现“无 spec 但带 finalizer 的 CR 被删除时卡 Terminating”的完整两阶段：</p>
 * <ol>
 *   <li>阶段 1：首次 reconcile 对无 spec 的 CR 先执行 {@code ensureFinalizer()} 并 upsert 持久化
 *       finalizer；随后 {@code applier.observe()} → {@code validateResource()} 因 spec==null 抛
 *       IllegalArgumentException（当前行为，测试忽略阶段 1 异常并保留 finalizer）。</li>
 *   <li>阶段 2：API Server 写入 deletionTimestamp 后再次 reconcile。当前实现仍然先调用
 *       {@code applier.observe()}，在 validateResource() 处抛
 *       {@code IllegalArgumentException("resource metadata and spec required")}，
 *       永远到不了删除分支，finalizer 无法移除。</li>
 * </ol>
 *
 * <p>修复预期：删除分支在 observe 之前短路（spec 缺失时跳过 observe/apply），移除 finalizer
 * 并调用 {@code client.upsert()} 持久化；本测试断言阶段 2 不抛异常、finalizer 被移除、
 * 至少新增一次不含 finalizer 的 upsert。测试使用真实 {@link K8sActionApplier} 与 Fabric8
 * 内存 mock K8s API（{@code @EnableKubernetesMockClient(crud = true)}）。</p>
 */
@EnableKubernetesMockClient(crud = true)
@Timeout(15)
class M5P1_03FinalizerDeletionTest {

    private static final String NAMESPACE = "tiering-kv";

    KubernetesClient kubernetesClient;

    @Test
    void deletingSpecLessClusterMustSkipObserveAndRemoveFinalizer() {
        RecordingOperatorClient client = new RecordingOperatorClient();
        K8sActionApplier applier = new K8sActionApplier(kubernetesClient);
        try (TieringKVOperator operator = new TieringKVOperator(
                kubernetesClient, client, applier, NAMESPACE, null)) {
            K8sTieringKVCluster resource = specLessCluster("specless-delete");

            // 阶段 1：首次 reconcile。当前会先持久化 finalizer，再因 observe()/validateResource() 抛错。
            Throwable firstPhase = catchThrowable(() -> operator.reconcileNow(resource));
            boolean finalizerPersistedInPhase1 =
                    finalizersOf(resource).contains(TieringKVOperator.FINALIZER)
                            && client.upsertFinalizers().stream()
                                    .anyMatch(snapshot -> snapshot.contains(
                                            TieringKVOperator.FINALIZER));
            if (!finalizerPersistedInPhase1) {
                // 兼容更严格的修复实现：若修复后在加 finalizer 前就拒绝无 spec 的非删除 CR，
                // 则直接构造“已带 finalizer 的删除前态”，继续验证删除分支本身的契约。
                List<String> withFinalizer = new ArrayList<>(finalizersOf(resource));
                if (!withFinalizer.contains(TieringKVOperator.FINALIZER)) {
                    withFinalizer.add(TieringKVOperator.FINALIZER);
                }
                resource.getMetadata().setFinalizers(withFinalizer);
            }

            // 阶段 2：API Server 标记删除；CR 仍无 spec，仅剩 finalizer 需要 Operator 摘除。
            resource.getMetadata().setDeletionTimestamp("2026-12-22T00:00:00Z");
            int upsertsBeforePhase2 = client.upsertFinalizers().size();

            Throwable secondPhase = catchThrowable(() -> operator.reconcileNow(resource));
            if (secondPhase != null) {
                // 把阶段 2 的原始异常堆栈打印到测试输出，便于在 surefire 报告中确认失败点来自
                // K8sActionApplier.observe()/validateResource() 而非测试或环境问题。
                secondPhase.printStackTrace(System.out);
            }

            int upsertsAfterPhase2 = client.upsertFinalizers().size();
            List<String> lastUpsertSnapshot = upsertsAfterPhase2 == 0
                    ? List.of()
                    : client.upsertFinalizers().get(upsertsAfterPhase2 - 1);
            assertSoftly(softly -> {
                softly.assertThat(secondPhase)
                        .as("phase 2: deleting a spec-less CR with finalizer must skip observe() and complete without exception; firstPhase="
                                + summarize(firstPhase) + ", secondPhase=" + summarize(secondPhase))
                        .isNull();
                softly.assertThat(finalizersOf(resource))
                        .as("phase 2: finalizer must be removed from the deleting CR")
                        .doesNotContain(TieringKVOperator.FINALIZER);
                softly.assertThat(upsertsAfterPhase2)
                        .as("phase 2: finalizer removal must be persisted through an additional client.upsert()")
                        .isGreaterThan(upsertsBeforePhase2);
                if (upsertsAfterPhase2 > upsertsBeforePhase2) {
                    softly.assertThat(lastUpsertSnapshot)
                            .as("phase 2: persisted upsert snapshot must no longer contain the finalizer")
                            .doesNotContain(TieringKVOperator.FINALIZER);
                }
            });
        }
    }

    private static String summarize(Throwable failure) {
        return failure == null ? "none" : failure.getClass().getSimpleName()
                + ": " + failure.getMessage();
    }

    private static K8sTieringKVCluster specLessCluster(String name) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(NAMESPACE);
        meta.setUid("uid-" + name);
        meta.setGeneration(1L);
        cluster.setMetadata(meta);
        // spec 有意保持 null：模拟 spec 缺失/未写入但已被 Operator 加上 finalizer 的 CR。
        cluster.setSpec(null);
        return cluster;
    }

    private static List<String> finalizersOf(K8sTieringKVCluster resource) {
        if (resource == null || resource.getMetadata() == null
                || resource.getMetadata().getFinalizers() == null) {
            return List.of();
        }
        return List.copyOf(resource.getMetadata().getFinalizers());
    }

    /** 内存 fake：记录每次 upsert 时的 finalizer 列表快照，避免可变 resource 引用被后续修改污染。 */
    private static final class RecordingOperatorClient implements OperatorClient {
        private final List<List<String>> upsertFinalizers = new ArrayList<>();
        private final List<String> statusWrites = new ArrayList<>();

        @Override
        public void upsert(K8sTieringKVCluster resource) {
            upsertFinalizers.add(finalizersOf(resource));
        }

        @Override
        public void updateStatus(K8sTieringKVCluster resource) {
            statusWrites.add(resource == null || resource.getStatus() == null
                    ? "<null-status>"
                    : String.valueOf(resource.getStatus().getPhase()));
        }

        List<List<String>> upsertFinalizers() {
            return List.copyOf(upsertFinalizers);
        }

        @SuppressWarnings("unused")
        List<String> statusWrites() {
            return List.copyOf(statusWrites);
        }
    }
}
