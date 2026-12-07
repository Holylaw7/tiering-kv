package io.tieringkv.operator.k8s;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 6C（ADR-0385）证伪测试：验证全量 4 套 Dockerfile 启用 {@code --platform=$BUILDPLATFORM}
 * 零 QEMU 编译，{@code test.yml} 隔离单架构 Trivy 扫描与双架构 buildx 干跑，
 * 以及 {@code release.yml} 双架构推送 + GHCR OCI Helm Chart 发布与基准重试门禁。
 */
class Wave6CMultiArchAndReleaseHardeningTest {

    @Test
    void dockerfilesAndWorkflowsEnforceZeroQemuMultiArchAndOciHelmRelease() throws Exception {
        Path root = Files.exists(Path.of("deploy/Dockerfile")) ? Path.of(".") : Path.of("..");

        for (String df : new String[]{
                "deploy/Dockerfile",
                "deploy/Dockerfile.operator",
                "console-server/Dockerfile",
                "console-web/Dockerfile"}) {
            String content = Files.readString(root.resolve(df), StandardCharsets.UTF_8);
            assertThat(content)
                    .as(df + " must pin build stage to $BUILDPLATFORM to avoid QEMU compile")
                    .contains("FROM --platform=$BUILDPLATFORM ");
        }

        String testWf = Files.readString(root.resolve(".github/workflows/test.yml"), StandardCharsets.UTF_8);
        assertThat(testWf)
                .contains("container-image-scan:")
                .contains("multiarch-build-check:")
                .contains("docker/setup-qemu-action@v3")
                .contains("docker/setup-buildx-action@v3")
                .contains("docker buildx build --platform linux/amd64,linux/arm64 -t tiering-kv:multiarch-check");
        int idxMulti = testWf.indexOf("multiarch-build-check:");
        String multiBlock = testWf.substring(idxMulti, testWf.indexOf("docker-compose-e2e:", idxMulti));
        String multiCommands = multiBlock.lines()
                .filter(line -> !line.trim().startsWith("#"))
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(multiCommands)
                .doesNotContain("--load")
                .doesNotContain("--push");

        String releaseWf = Files.readString(root.resolve(".github/workflows/release.yml"), StandardCharsets.UTF_8);
        assertThat(releaseWf)
                .contains("-Dsurefire.rerunFailingTestsCount=1")
                .contains("docker/setup-qemu-action@v3")
                .contains("docker/setup-buildx-action@v3")
                .contains("docker buildx build --platform linux/amd64,linux/arm64 --push -t ghcr.io/holylaw7/tiering-kv:${GITHUB_REF_NAME}")
                .contains("helm package deploy/helm/tiering-kv --destination target/charts")
                .contains("helm push target/charts/tiering-kv-*.tgz oci://ghcr.io/holylaw7/charts")
                .contains("target/charts/tiering-kv-*.tgz");
    }
}
