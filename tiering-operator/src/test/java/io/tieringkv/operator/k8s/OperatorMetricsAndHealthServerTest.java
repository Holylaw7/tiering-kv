package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.tieringkv.operator.OperatorAction;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 6B（ADR-0384）证伪测试：验证 Operator 零依赖 Prometheus {@code /metrics} 端点、
 * 实时指标采集（成功/失败调谐、耗时、动作计数、选主状态、纳管集群数与锁清理）与健康探针兼容。
 */
@EnableKubernetesMockClient(crud = true)
class OperatorMetricsAndHealthServerTest {

    KubernetesClient k8sClient;

    private static K8sTieringKVCluster sampleCluster(String name) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        cluster.setMetadata(new ObjectMetaBuilder()
                .withName(name)
                .withNamespace("tiering-kv")
                .withGeneration(1L)
                .withFinalizers(K8sActionApplier.FINALIZER)
                .build());
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(1);
        spec.setStorageReplicas(2);
        spec.setGatewayReplicas(1);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("ghcr.io/holylaw7/tiering-kv:v6.7.0");
        cluster.setSpec(spec);
        return cluster;
    }

    @Test
    void healthServerExposesPrometheusMetricsAlongsideHealthzAndReadyz() throws Exception {
        AtomicBoolean ready = new AtomicBoolean(false);
        OperatorMetrics metrics = new OperatorMetrics(ready::get, () -> 2, () -> 1);
        metrics.recordReconcileSuccess(12_500_000L);
        metrics.recordReconcileError(2_500_000L);
        metrics.recordAction("SCALE_STORAGE");
        metrics.recordAction("SCALE_STORAGE");
        metrics.recordAction("TRIGGER_BACKUP");

        try (OperatorHealthServer server = new OperatorHealthServer(0, ready::get, metrics::renderPrometheus)) {
            server.start();
            HttpClient http = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.boundPort();

            HttpResponse<String> healthz = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/healthz")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(healthz.statusCode()).isEqualTo(200);

            HttpResponse<String> notReady = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/readyz")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(notReady.statusCode()).isEqualTo(503);

            HttpResponse<String> standbyMetrics = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/metrics")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(standbyMetrics.statusCode()).isEqualTo(200);
            assertThat(standbyMetrics.headers().firstValue("Content-Type").orElse(""))
                    .contains("text/plain")
                    .contains("0.0.4");
            assertThat(standbyMetrics.body())
                    .contains("tieringkv_operator_reconcile_total{result=\"success\"} 1")
                    .contains("tieringkv_operator_reconcile_total{result=\"error\"} 1")
                    .contains("tieringkv_operator_reconcile_duration_seconds_count 2")
                    .contains("tieringkv_operator_reconcile_duration_seconds_sum 0.015000")
                    .contains("tieringkv_operator_leader_active 0")
                    .contains("tieringkv_operator_managed_clusters 2")
                    .contains("tieringkv_operator_tracked_locks 1")
                    .contains("tieringkv_operator_actions_total{type=\"SCALE_STORAGE\"} 2")
                    .contains("tieringkv_operator_actions_total{type=\"TRIGGER_BACKUP\"} 1");

            ready.set(true);
            HttpResponse<String> activeMetrics = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/metrics")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(activeMetrics.body()).contains("tieringkv_operator_leader_active 1");
        }
    }

    @Test
    void operatorReconcileNowUpdatesMetricsOnSuccessFailureAndDelete() {
        AtomicBoolean failApply = new AtomicBoolean(false);
        ActionApplier applier = new ActionApplier() {
            @Override
            public void apply(K8sTieringKVCluster resource, OperatorAction action) {
                if (failApply.get()) {
                    throw new IllegalStateException("injected k8s api failure");
                }
            }

            @Override
            public K8sTieringKVClusterStatus observe(K8sTieringKVCluster resource) {
                K8sTieringKVClusterStatus st = new K8sTieringKVClusterStatus();
                st.setReadyMetadata(1);
                st.setReadyStorage(2);
                st.setReadyGateway(1);
                return st;
            }
        };
        OperatorClient noopClient = new OperatorClient() {
            @Override
            public void upsert(K8sTieringKVCluster cluster) {
            }

            @Override
            public void updateStatus(K8sTieringKVCluster cluster) {
            }
        };

        try (TieringKVOperator operator = new TieringKVOperator(k8sClient, noopClient, applier)) {
            K8sTieringKVCluster cluster = sampleCluster("metrics-demo");

            // 1. 成功调谐
            operator.reconcileNow(cluster);
            assertThat(operator.metrics().reconcileSuccessTotal()).isEqualTo(1L);
            assertThat(operator.metrics().reconcileErrorTotal()).isEqualTo(0L);
            assertThat(operator.metrics().renderPrometheus())
                    .contains("tieringkv_operator_managed_clusters 1")
                    .contains("tieringkv_operator_tracked_locks 1");

            // 2. 注入异常：失败计数递增且异常上抛
            failApply.set(true);
            assertThatThrownBy(() -> operator.reconcileNow(cluster))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("injected k8s api failure");
            assertThat(operator.metrics().reconcileErrorTotal()).isEqualTo(1L);

            // 3. 删除 CR 后状态机与锁表归零
            failApply.set(false);
            cluster.getMetadata().setDeletionTimestamp("2026-12-07T02:00:00Z");
            operator.reconcileNow(cluster);
            assertThat(operator.metrics().reconcileSuccessTotal()).isEqualTo(2L);
            assertThat(operator.metrics().actionTotal("DELETE")).isEqualTo(1L);
            assertThat(operator.metrics().renderPrometheus())
                    .contains("tieringkv_operator_managed_clusters 0")
                    .contains("tieringkv_operator_tracked_locks 0");
        }
    }
}
