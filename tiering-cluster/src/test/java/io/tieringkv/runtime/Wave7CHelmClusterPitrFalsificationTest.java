package io.tieringkv.runtime;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wave 7C 证伪测试（ADR-0388）：核验 Helm 分布式集群 PITR 一等配置、单一权威 TSO 路由、
 * Fail-Closed 校验守卫、真实 RustFS {@code kind} E2E 脚本与并行 CI 门禁接线。
 */
class Wave7CHelmClusterPitrFalsificationTest {

    private static Path repoRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.isRegularFile(p.resolve("pom.xml"))) {
            p = p.getParent();
        }
        if (p != null && Files.isRegularFile(p.getParent().resolve("pom.xml"))) {
            p = p.getParent();
        }
        return p;
    }

    @Test
    void helmTemplatesWireSingleAuthorityTsoAndClusterPitrFailClosed() throws Exception {
        Path root = repoRoot();
        String values = Files.readString(root.resolve("deploy/helm/tiering-kv/values.yaml"), StandardCharsets.UTF_8);
        String helpers = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/_helpers.tpl"), StandardCharsets.UTF_8);
        String sts = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-statefulset.yaml"), StandardCharsets.UTF_8);
        String cm = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-configmap.yaml"), StandardCharsets.UTF_8);
        String secret = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-cluster-pitr-secret.yaml"), StandardCharsets.UTF_8);

        assertTrue(values.contains("tsoNode:"), "values.yaml missing tieringKv.cluster.tsoNode");
        assertTrue(values.contains("pitr:"), "values.yaml missing tieringKv.cluster.pitr");
        assertTrue(helpers.contains("define \"tiering-kv.clusterTsoNode\""));
        assertTrue(helpers.contains("%s-meta-0.%s-meta"));
        assertTrue(helpers.contains("define \"tiering-kv.validateClusterPitr\""));
        assertTrue(helpers.contains("define \"tiering-kv.clusterPitrEnv\""));
        assertTrue(helpers.contains("TIERING_CLUSTER_PITR_S3_ACCESS_KEY"));
        assertTrue(helpers.contains("TIERING_CLUSTER_PITR_S3_SECRET_KEY"));

        assertTrue(sts.contains("include \"tiering-kv.validateClusterPitr\""));
        assertTrue(sts.contains("name: TSO_NODE"));
        assertTrue(sts.contains("include \"tiering-kv.clusterPitrEnv\""));
        assertTrue(cm.contains("--tso-node"));
        assertTrue(secret.contains("clusterPitrSecretName"));
        assertTrue(secret.contains("empty .Values.tieringKv.cluster.pitr.s3.existingSecret"));
    }

    @Test
    void rustfsKindPitrE2eScriptIsLfOnlyAndWiredInCi() throws Exception {
        Path root = repoRoot();
        Path scriptPath = root.resolve("scripts/helm-cluster-pitr-kind-e2e.sh");
        String script = Files.readString(scriptPath, StandardCharsets.UTF_8);
        assertFalse(script.contains("\r"), "scripts/helm-cluster-pitr-kind-e2e.sh must be strictly LF-only");
        assertTrue(script.contains("rustfs/rustfs:latest"));
        assertTrue(script.contains("CLUSTER.PITR.FLUSH"));
        assertTrue(script.contains("CLUSTER.TSO"));
        assertTrue(script.contains("ClusterPitrRestoreCli"));
        assertTrue(script.contains("--force-clean"));
        assertTrue(script.contains("cluster-manifest.json"));

        String txnWorkflow = Files.readString(root.resolve(".github/workflows/transaction-e2e.yml"), StandardCharsets.UTF_8);
        assertTrue(txnWorkflow.contains("helm-cluster-pitr-kind-e2e:"));
        assertTrue(txnWorkflow.contains("scripts/helm-cluster-pitr-kind-e2e.sh run"));
        assertTrue(txnWorkflow.contains("rustfs/rustfs:latest"));

        String testWorkflow = Files.readString(root.resolve(".github/workflows/test.yml"), StandardCharsets.UTF_8);
        assertTrue(testWorkflow.contains("tk-cluster-pitr"));
        assertTrue(testWorkflow.contains("tk-cluster-pitr-bad-creds"));
        assertTrue(testWorkflow.contains("TIERING_CLUSTER_PITR_ENABLED"));

        assertTrue(Files.isRegularFile(root.resolve("docs/adr/ADR-0388-helm-cluster-pitr-and-rustfs-kind-e2e.md")));
    }
}
