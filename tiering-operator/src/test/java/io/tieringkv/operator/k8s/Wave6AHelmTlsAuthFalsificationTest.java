package io.tieringkv.operator.k8s;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 6A（ADR-0383）Helm 数据面 TLS/AUTH 与控制面最小权限 CA 引导证伪测试。
 */
class Wave6AHelmTlsAuthFalsificationTest {

    @Test
    void helmTemplatesEnforceFailClosedTlsAuthGuardsAndLeastPrivilegeCaMount() throws Exception {
        Path root = Files.exists(Path.of("deploy/helm/tiering-kv/values.yaml"))
                ? Path.of(".")
                : Path.of("..");
        Path chartDir = root.resolve("deploy/helm/tiering-kv");

        String values = Files.readString(chartDir.resolve("values.yaml"), StandardCharsets.UTF_8);
        assertThat(values)
                .contains("auth:")
                .contains("tls:")
                .contains("requireClientAuth: false")
                .contains("verifyHostname: true")
                .contains("cert-manager.io/cluster-issuer");

        String helpers = Files.readString(chartDir.resolve("templates/_helpers.tpl"), StandardCharsets.UTF_8);
        assertThat(helpers)
                .contains("tiering-kv.authSecretName")
                .contains("tiering-kv.validateDataPlaneSecurity")
                .contains("fail \"tieringKv.tls.enabled=true requires tieringKv.tls.existingSecret")
                .contains("fail \"tieringKv.tls.requireClientAuth=true requires non-empty tieringKv.tls.caKey")
                .contains("fail \"tieringKv.auth.enabled=true requires either tieringKv.auth.existingSecret or a non-empty tieringKv.auth.password");

        String authSecret = Files.readString(
                chartDir.resolve("templates/tiering-kv-auth-secret.yaml"), StandardCharsets.UTF_8);
        assertThat(authSecret)
                .contains("and .Values.tieringKv.enabled .Values.tieringKv.auth.enabled (empty .Values.tieringKv.auth.existingSecret)")
                .contains("tiering-kv.validateDataPlaneSecurity")
                .contains("kind: Secret");

        String cm = Files.readString(
                chartDir.resolve("templates/tiering-kv-configmap.yaml"), StandardCharsets.UTF_8);
        assertThat(cm)
                .contains("tiering-kv.validateDataPlaneSecurity")
                .contains("enabled: {{ .Values.tieringKv.tls.enabled }}")
                .contains("/etc/tiering-kv/tls/{{ .Values.tieringKv.tls.certKey }}")
                .contains("/etc/tiering-kv/tls/{{ .Values.tieringKv.tls.keyKey }}")
                .doesNotContain("requirepass");

        String sts = Files.readString(
                chartDir.resolve("templates/tiering-kv-statefulset.yaml"), StandardCharsets.UTF_8);
        assertThat(sts)
                .contains("tiering-kv.validateDataPlaneSecurity")
                .contains("name: TIERING_PASSWORD")
                .contains("name: TIERING_TLS_ENABLED")
                .contains("name: TIERING_TLS_CERT_PATH")
                .contains("name: TIERING_TLS_KEY_PATH")
                .contains("mountPath: /etc/tiering-kv/tls")
                .contains("defaultMode: 0440");

        String dep = Files.readString(
                chartDir.resolve("templates/console-server-deployment.yaml"), StandardCharsets.UTF_8);
        assertThat(dep)
                .contains("tiering-kv.validateDataPlaneSecurity")
                .contains("name: CONSOLE_BOOTSTRAP_INSTANCE_PASSWORD")
                .contains("name: CONSOLE_BOOTSTRAP_INSTANCE_TLS_ENABLED")
                .contains("name: CONSOLE_BOOTSTRAP_INSTANCE_TLS_VERIFY_HOSTNAME")
                .contains("name: CONSOLE_BOOTSTRAP_INSTANCE_TLS_CA_CERT_PATH")
                .contains("mountPath: /etc/tiering-kv/tls")
                .contains("items:")
                .contains("path: {{ .Values.tieringKv.tls.caKey }}")
                .doesNotContain("tls.key");

        String notes = Files.readString(chartDir.resolve("templates/NOTES.txt"), StandardCharsets.UTF_8);
        assertThat(notes).contains("6. Data-Plane Security Enabled (ADR-0383)");
    }
}
