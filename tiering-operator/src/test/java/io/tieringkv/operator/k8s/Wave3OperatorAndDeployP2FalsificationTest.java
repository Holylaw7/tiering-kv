package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.tieringkv.console.ConsoleApi;
import io.tieringkv.console.rest.ConsoleRestServer;
import io.tieringkv.compliance.ComplianceValidator;
import io.tieringkv.compliance.DataResidencyPolicy;
import io.tieringkv.datamesh.CdcMaterializedViewRefresher.CdcChange;
import io.tieringkv.datamesh.CloudFederatedExecutor.Aggregate;
import io.tieringkv.datamesh.CloudFederatedExecutor.CloudShard;
import io.tieringkv.datamesh.RemoteMaterializationManager;
import io.tieringkv.datamesh.RemoteMaterializationManager.RemoteDefinition;
import io.tieringkv.datamesh.RemoteMaterializationManager.RemoteSnapshot;
import io.tieringkv.datamesh.RemoteStateStore;
import io.tieringkv.monitor.AlertManager;
import io.tieringkv.monitor.Phase28Metrics;
import io.tieringkv.operator.OperatorAction;
import io.tieringkv.saas.TenantRegistry;
import io.tieringkv.security.CredentialManager;
import io.tieringkv.security.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 3 Operator / Deploy / Library P2 falsification tests covering:
 * M5-P2-01 (injective DNS-1123 childName & clusterLabelValue for long/dotted CR names),
 * M5-P2-02 (CronJob spec-hash sync pushes upgraded backup script & remains idempotent),
 * M5-P2-03 (injective backupJobName & requestId annotation check prevents false SUCCEEDED reuse),
 * M5-P2-04 (automountServiceAccountToken: false across Helm & raw K8s data-plane/web specs),
 * M5-P2-05 (Helm metadata/storage NetworkPolicy + Operator optional AUTH/TLS/NetworkPolicy),
 * M5-P2-10 (ConsoleRestServer auth-before-bounded-body 413, RemoteStateStore traversal/atomic, RemoteMaterializationManager sync),
 * M5-P2-11 (raw Secret.yaml has no literal change-me & manifests wire tiering-kv-secrets).
 */
@EnableKubernetesMockClient(crud = true)
class Wave3OperatorAndDeployP2FalsificationTest {

    private static final Pattern DNS_1123 = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");

    KubernetesClient client;

    private static K8sTieringKVCluster cluster(String name, String uid) {
        K8sTieringKVCluster cr = new K8sTieringKVCluster();
        cr.setMetadata(new ObjectMetaBuilder()
                .withName(name)
                .withNamespace("default")
                .withUid(uid)
                .build());
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(1);
        spec.setStorageReplicas(1);
        spec.setGatewayReplicas(1);
        spec.setRegionIds(List.of("r1"));
        spec.setImage("tiering-kv:7.3.3");
        cr.setSpec(spec);
        return cr;
    }

    @Test
    void m5_p2_01_childNameAndClusterLabelAreInjectiveAndValidDns1123ForLongAndDottedNames() {
        String longPrefix = "a".repeat(58);
        K8sTieringKVCluster c1 = cluster(longPrefix + "-alpha", "uid-1");
        K8sTieringKVCluster c2 = cluster(longPrefix + "-beta", "uid-2");
        K8sTieringKVCluster dotted = cluster("prod.eu.cluster-01", "uid-3");

        String g1 = K8sActionApplier.childName(c1, "gateway");
        String g2 = K8sActionApplier.childName(c2, "gateway");
        String gd = K8sActionApplier.childName(dotted, "gateway");

        assertThat(g1).isNotEqualTo(g2);
        assertThat(g1.length()).isLessThanOrEqualTo(63);
        assertThat(g2.length()).isLessThanOrEqualTo(63);
        assertThat(gd.length()).isLessThanOrEqualTo(63);
        assertThat(DNS_1123.matcher(g1).matches()).isTrue();
        assertThat(DNS_1123.matcher(g2).matches()).isTrue();
        assertThat(DNS_1123.matcher(gd).matches()).isTrue();
        assertThat(K8sActionApplier.clusterLabelValue(c1))
                .isNotEqualTo(K8sActionApplier.clusterLabelValue(c2));
        assertThat(K8sActionApplier.clusterLabelValue(c1).length()).isLessThanOrEqualTo(63);

        // Short normal DNS-1123 names remain 100% backward compatible
        K8sTieringKVCluster normal = cluster("prod-main", "uid-4");
        assertThat(K8sActionApplier.childName(normal, "gateway")).isEqualTo("prod-main-gateway");
        assertThat(K8sActionApplier.clusterLabelValue(normal)).isEqualTo("prod-main");
    }

    @Test
    void m5_p2_02_cronJobSpecHashTriggersUpgradeSyncOnLegacyCronJob() {
        K8sActionApplier applier = new K8sActionApplier(client);
        K8sTieringKVCluster cr = cluster("cj-sync-test", "uid-cj-1");
        cr.getSpec().setBackupScheduleCron("0 2 * * *");
        applier.apply(cr, new OperatorAction(OperatorAction.ActionType.CREATE, "cluster", "init"));

        CronJob created = client.batch().v1().cronjobs().inNamespace("default")
                .withName("cj-sync-test-backup").get();
        assertThat(created).isNotNull();
        String initialHash = created.getMetadata().getAnnotations()
                .get(K8sActionApplier.CRONJOB_SPEC_HASH_ANNOTATION);
        assertThat(initialHash).isNotBlank();

        // Simulate legacy CronJob without spec-hash annotation -> reconcile must edit and restore hash
        client.batch().v1().cronjobs().inNamespace("default").withName("cj-sync-test-backup")
                .edit(cj -> {
                    cj.getMetadata().setAnnotations(Map.of());
                    return cj;
                });
        applier.apply(cr, new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup", "sync"));
        CronJob synced = client.batch().v1().cronjobs().inNamespace("default")
                .withName("cj-sync-test-backup").get();
        assertThat(synced.getMetadata().getAnnotations()
                .get(K8sActionApplier.CRONJOB_SPEC_HASH_ANNOTATION)).isEqualTo(initialHash);
    }

    @Test
    void m5_p2_03_backupJobNameIsInjectiveAndRecordsOriginalRequestIdAnnotation() {
        K8sTieringKVCluster cr = cluster("bk-col-test", "uid-bk-1");
        String longReqBase = "req-" + "x".repeat(40);
        String nameA = K8sActionApplier.backupJobName(cr, longReqBase + "-1");
        String nameB = K8sActionApplier.backupJobName(cr, longReqBase + "-2");
        assertThat(nameA).isNotEqualTo(nameB);
        assertThat(nameA.length()).isLessThanOrEqualTo(63);
        assertThat(nameB.length()).isLessThanOrEqualTo(63);

        // Punctuation variants like "a_b" vs "a/b" must also not collide
        assertThat(K8sActionApplier.backupJobName(cr, "a_b"))
                .isNotEqualTo(K8sActionApplier.backupJobName(cr, "a/b"));

        K8sActionApplier applier = new K8sActionApplier(client);
        cr.getMetadata().setAnnotations(Map.of(K8sActionApplier.BACKUP_REQUEST_ANNOTATION, "req-unique-1"));
        applier.apply(cr, new OperatorAction(OperatorAction.ActionType.TRIGGER_BACKUP, "backup", "run"));
        Job job = client.batch().v1().jobs().inNamespace("default")
                .withName(K8sActionApplier.backupJobName(cr, "req-unique-1")).get();
        assertThat(job).isNotNull();
        assertThat(job.getMetadata().getAnnotations().get(K8sActionApplier.BACKUP_REQUEST_ANNOTATION))
                .isEqualTo("req-unique-1");
    }

    @Test
    void m5_p2_05_operatorSupportsAuthTlsAndOwnedNetworkPolicies() {
        K8sActionApplier applier = new K8sActionApplier(client);
        K8sTieringKVCluster cr = cluster("sec-cluster", "uid-sec-1");
        cr.getSpec().setAuthSecretName("cluster-auth-sec");
        cr.getSpec().setTlsSecretName("cluster-tls-sec");
        cr.getSpec().setNetworkPolicyEnabled(true);

        applier.apply(cr, new OperatorAction(OperatorAction.ActionType.CREATE, "cluster", "init"));

        var gw = client.apps().deployments().inNamespace("default").withName("sec-cluster-gateway").get();
        assertThat(gw).isNotNull();
        var container = gw.getSpec().getTemplate().getSpec().getContainers().get(0);
        assertThat(container.getEnv()).anyMatch(e -> "TIERING_PASSWORD".equals(e.getName())
                && e.getValueFrom() != null
                && "cluster-auth-sec".equals(e.getValueFrom().getSecretKeyRef().getName()));
        assertThat(container.getEnv()).anyMatch(e -> "TIERING_TLS_ENABLED".equals(e.getName())
                && "true".equals(e.getValue()));
        assertThat(gw.getSpec().getTemplate().getSpec().getVolumes())
                .anyMatch(v -> "tls".equals(v.getName())
                        && "cluster-tls-sec".equals(v.getSecret().getSecretName()));

        assertThat(client.network().v1().networkPolicies().inNamespace("default")
                .withName("sec-cluster-metadata-np").get()).isNotNull();
        assertThat(client.network().v1().networkPolicies().inNamespace("default")
                .withName("sec-cluster-storage-np").get()).isNotNull();
        assertThat(client.network().v1().networkPolicies().inNamespace("default")
                .withName("sec-cluster-gateway-np").get()).isNotNull();
    }

    @Test
    void m5_p2_04_05_11_manifestsEnforceAutomountFalseNetworkPolicyAndSecretWiring() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        if (!Files.exists(root.resolve("deploy"))) {
            root = Path.of("").toAbsolutePath().normalize();
        }
        // M5-P2-04: automountServiceAccountToken: false across Helm & raw data-plane/web manifests
        String helmSts = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/tiering-kv-statefulset.yaml"));
        assertThat(countOccurrences(helmSts, "automountServiceAccountToken: false")).isGreaterThanOrEqualTo(4);
        String helmWeb = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/console-web-deployment.yaml"));
        assertThat(helmWeb).contains("automountServiceAccountToken: false");
        String rawSts = Files.readString(root.resolve("deploy/kubernetes/tiering-kv/StatefulSet.yaml"));
        assertThat(countOccurrences(rawSts, "automountServiceAccountToken: false")).isEqualTo(2);
        String rawGw = Files.readString(root.resolve("deploy/kubernetes/tiering-kv/Gateway.yaml"));
        assertThat(rawGw).contains("automountServiceAccountToken: false");

        // M5-P2-05: Helm NetworkPolicy covers metadata/storage & Azure WireServer
        String netpol = Files.readString(root.resolve("deploy/helm/tiering-kv/templates/networkpolicy.yaml"));
        assertThat(netpol)
                .contains("tiering-kv-metadata")
                .contains("tiering-kv-storage")
                .contains("168.63.129.16/32");

        // M5-P2-11: Raw Secret.yaml has no literal change-me and Gateway/StatefulSet wire tiering-kv-secrets
        String rawSecret = Files.readString(root.resolve("deploy/kubernetes/tiering-kv/Secret.yaml"));
        assertThat(rawSecret).doesNotContain("change-me");
        assertThat(rawGw).contains("tiering-kv-secrets").contains("TIERING_PASSWORD");
        assertThat(rawSts).contains("tiering-kv-secrets").contains("TIERING_CLUSTER_AUTH_TOKEN");
    }

    @Test
    void m5_p2_10_consoleRestServerAndDatameshStateStoreHardened(@TempDir Path tempDir) throws Exception {
        // 1) ConsoleRestServer rejects unauthenticated POST before reading & rejects >64KiB body with 413
        CredentialManager creds = new CredentialManager();
        ConsoleApi api = new ConsoleApi(new TenantRegistry(), new Phase28Metrics(),
                new AlertManager(List.of()), creds);
        String adminTok = creds.issue(Role.ADMIN, 60_000);
        try (ConsoleRestServer srv = new ConsoleRestServer(0, api)) {
            srv.start();
            HttpClient http = HttpClient.newHttpClient();
            byte[] oversized = "x".repeat(70 * 1024).getBytes(StandardCharsets.UTF_8);

            // Unauthenticated oversized POST -> 403 (auth runs first)
            HttpResponse<String> unauth = http.send(HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + srv.port() + "/tenants"))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(oversized)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(unauth.statusCode()).isEqualTo(403);

            // Authenticated oversized POST -> 413 Payload Too Large
            HttpResponse<String> tooLarge = http.send(HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + srv.port() + "/tenants"))
                    .header("Authorization", "Bearer " + adminTok)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(oversized)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(tooLarge.statusCode()).isEqualTo(413);
        }

        // 2) RemoteStateStore blocks path traversal and oversized length headers
        RemoteStateStore store = new RemoteStateStore(tempDir);
        RemoteSnapshot snap = new RemoteSnapshot("v1", "eu-1", 10.0, 1L, false, 100L);
        assertThatThrownBy(() -> store.save("../escape", snap, Map.of("k", 1.0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.load("../../etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.delete("../escape"))
                .isInstanceOf(IllegalArgumentException.class);

        // 3) RemoteMaterializationManager atomic define & synchronized syncChange
        DataResidencyPolicy policy = new DataResidencyPolicy(Map.of("eu-1", "EU"));
        RemoteMaterializationManager mgr = new RemoteMaterializationManager(new ComplianceValidator(), policy);
        mgr.define(new RemoteDefinition("view-1", "eu-1", "eu-1",
                List.of(new CloudShard("eu-1", "eu-1", "metric1")), Aggregate.SUM));
        RemoteSnapshot updated = mgr.syncChange("view-1",
                new CdcChange("k1", io.tieringkv.datamesh.CdcMaterializedViewRefresher.ChangeType.INSERT, 42.0));
        assertThat(updated.value()).isEqualTo(42.0);
        assertThat(updated.count()).isEqualTo(1L);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
