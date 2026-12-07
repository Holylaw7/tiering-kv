package io.tieringkv.operator.k8s;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 6B（ADR-0384）证伪测试：验证 Operator Service / ServiceMonitor / 告警规则，
 * 以及真实 kind E2E 脚本（Operator /metrics、Helm TLS+AUTH+CA probe、分布式 mode=cluster）
 * 的关键契约与严格 LF-only 换行符。
 */
class Wave6BOperatorAndClusterE2eFalsificationTest {

    @Test
    void helmObservabilityAndE2eScriptsEnforceAdr0384Contracts() throws Exception {
        Path root = Files.exists(Path.of("deploy/helm/tiering-kv/values.yaml"))
                ? Path.of(".")
                : Path.of("..");

        String opTpl = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/operator.yaml"), StandardCharsets.UTF_8);
        assertThat(opTpl)
                .contains("kind: Service")
                .contains("name: {{ $full }}-operator")
                .contains("targetPort: health");

        String smTpl = Files.readString(
                root.resolve("deploy/helm/tiering-kv/templates/servicemonitor.yaml"), StandardCharsets.UTF_8);
        assertThat(smTpl)
                .contains("name: {{ $full }}-operator")
                .contains("app.kubernetes.io/component: operator")
                .contains("port: health")
                .contains("path: /metrics");

        for (String alertPath : new String[]{
                "deploy/helm/tiering-kv/templates/prometheusrule.yaml",
                "deploy/observability/prometheus-alerts.yaml"}) {
            String alerts = Files.readString(root.resolve(alertPath), StandardCharsets.UTF_8);
            assertThat(alerts)
                    .contains("TieringKVOperatorReconcileErrors")
                    .contains("tieringkv_operator_reconcile_total{result=\"error\"}")
                    .contains("TieringKVOperatorNoLeader")
                    .contains("tieringkv_operator_leader_active");
        }

        // 所有新增/修改的 shell E2E 脚本必须严格 LF-only（禁止 \r）
        for (String scriptPath : new String[]{
                "scripts/kind-operator-e2e.sh",
                "scripts/helm-kind-e2e.sh",
                "scripts/helm-cluster-kind-e2e.sh"}) {
            byte[] raw = Files.readAllBytes(root.resolve(scriptPath));
            for (byte b : raw) {
                assertThat(b).as(scriptPath + " must be LF-only").isNotEqualTo((byte) '\r');
            }
        }

        String opScript = Files.readString(root.resolve("scripts/kind-operator-e2e.sh"), StandardCharsets.UTF_8);
        assertThat(opScript)
                .contains("/metrics")
                .contains("tieringkv_operator_leader_active 1")
                .contains("tieringkv_operator_reconcile_total");

        String helmScript = Files.readString(root.resolve("scripts/helm-kind-e2e.sh"), StandardCharsets.UTF_8);
        assertThat(helmScript)
                .contains("openssl genpkey")
                .contains("tieringKv.tls.enabled=true")
                .contains("tieringKv.auth.enabled=true")
                .contains("/api/v1/instances/{inst_id}/probe")
                .contains("/etc/tiering-kv/tls/tls.key");

        String clusterScript = Files.readString(
                root.resolve("scripts/helm-cluster-kind-e2e.sh"), StandardCharsets.UTF_8);
        assertThat(clusterScript)
                .contains("tieringKv.mode=cluster")
                .contains("tieringKv.cluster.metadataReplicas=3")
                .contains("tieringKv.cluster.storageReplicas=2")
                .contains("tieringKv.cluster.gatewayReplicas=2")
                .contains("tieringKv.tls.enabled=true")
                .contains("tieringKv.auth.enabled=true")
                .contains("cluster_mode:distributed");

        String e2eWf = Files.readString(
                root.resolve(".github/workflows/transaction-e2e.yml"), StandardCharsets.UTF_8);
        assertThat(e2eWf)
                .contains("helm-cluster-kind-e2e:")
                .contains("bash scripts/helm-cluster-kind-e2e.sh run");
    }
}
