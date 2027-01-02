package io.tieringkv.operations;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v7.4.0 发布闭环与升级恢复门禁回归测试（P0-02 / P1-14 / P1-16）：
 * <ul>
 *   <li>校验 {@code scripts/version-check.sh}、{@code scripts/module-sync-check.sh}、
 *       {@code scripts/upgrade-recovery-gate.sh}、{@code scripts/upgrade-drill.sh}、
 *       {@code scripts/restore-drill.sh} 严格 LF-only；</li>
 *   <li>校验 {@code version-check.sh} 含结构化防假通过校验与 {@code --expect-tag} 强一致检查；</li>
 *   <li>校验 {@code module-sync-check.sh} R4 与 {@code release.yml} 的 {@code mvn package}、
 *       全运行时 shaded JAR 校验和与 {@code tiering-agent-memory-*-shaded.jar} Release 资产闭环；</li>
 *   <li>校验占位假绿脚本已被真实 {@code upgrade-recovery-gate.sh} G0-G6 双通道门禁替代。</li>
 * </ul>
 */
class ReleaseAndUpgradeGateTest {

    private static Path repoRoot() {
        return Files.exists(Path.of("pom.xml")) ? Path.of(".") : Path.of("..");
    }

    private static void assertLfOnly(Path path) throws Exception {
        byte[] raw = Files.readAllBytes(path);
        for (byte b : raw) {
            assertThat(b)
                    .as(path + " must be strictly LF-only (no CR)")
                    .isNotEqualTo((byte) '\r');
        }
    }

    @Test
    void releaseAndGateScriptsAreLfOnly() throws Exception {
        Path root = repoRoot();
        for (String rel : new String[]{
                "scripts/version-check.sh",
                "scripts/module-sync-check.sh",
                "scripts/upgrade-recovery-gate.sh",
                "scripts/upgrade-drill.sh",
                "scripts/restore-drill.sh",
                "scripts/kind-e2e.sh"
        }) {
            Path p = root.resolve(rel);
            assertThat(p.toFile()).as(rel + " must exist").exists();
            assertLfOnly(p);
        }
    }

    @Test
    void versionCheckEnforcesStructuralPrecisionAndTagIdentity() throws Exception {
        String vc = Files.readString(repoRoot().resolve("scripts/version-check.sh"), StandardCharsets.UTF_8);
        assertThat(vc)
                .contains("--expect-tag")
                .contains("EXPECTED_RELEASE_TAG")
                .contains("GITHUB_REF_NAME")
                .contains("当前正式版本")
                .contains("appVersion:")
                .contains("TOTAL_VALUE_TAGS")
                .contains("tiering-agent-memory-")
                .contains("v3.7.0-ga-release-notes.md");
    }

    @Test
    void releaseWorkflowPackagesShadedJarsAndEnforcesTagIdentity() throws Exception {
        Path root = repoRoot();
        String release = Files.readString(root.resolve(".github/workflows/release.yml"), StandardCharsets.UTF_8);
        assertThat(release)
                .contains("scripts/module-sync-check.sh")
                .contains("--expect-tag")
                .contains("mvn -B -q -DskipTests package")
                .contains("tiering-server-${POM_REV}-shaded.jar")
                .contains("tiering-cluster-${POM_REV}-shaded.jar")
                .contains("tiering-operator-${POM_REV}-shaded.jar")
                .contains("tiering-agent-memory-${POM_REV}-shaded.jar")
                .contains("tiering-kv-console-${POM_REV}.jar")
                .contains("META-INF/services/io.tieringkv.extension.ServerExtension")
                .contains("tiering-agent-memory/target/tiering-agent-memory-*-shaded.jar");

        int pkgIdx = release.indexOf("mvn -B -q -DskipTests package");
        int sumIdx = release.indexOf("target/checksums.sha256");
        assertThat(pkgIdx).isGreaterThan(0).isLessThan(sumIdx);

        String sync = Files.readString(root.resolve("scripts/module-sync-check.sh"), StandardCharsets.UTF_8);
        assertThat(sync)
                .contains("R4")
                .contains(".github/workflows/release.yml")
                .contains("maven-shade-plugin");
    }

    @Test
    void upgradeRecoveryGateReplacesPlaceholderDrills() throws Exception {
        Path root = repoRoot();
        String gate = Files.readString(root.resolve("scripts/upgrade-recovery-gate.sh"), StandardCharsets.UTF_8);
        assertThat(gate)
                .startsWith("#!/usr/bin/env bash")
                .contains("set -euo pipefail")
                .contains("[G0]")
                .contains("/ G1]")
                .contains("/ G2]")
                .contains("/ G3]")
                .contains("/ G4]")
                .contains("/ G5]")
                .contains("/ G6]")
                .contains("PitrRestoreCli")
                .contains("SNAPSHOT.VERIFY")
                .contains("consolidate")
                .contains("/mcp");

        String upDrill = Files.readString(root.resolve("scripts/upgrade-drill.sh"), StandardCharsets.UTF_8);
        assertThat(upDrill)
                .doesNotContain("演练占位")
                .doesNotContain("v3.6.0")
                .contains("FAIL-CLOSED")
                .contains("scripts/upgrade-recovery-gate.sh");

        String restDrill = Files.readString(root.resolve("scripts/restore-drill.sh"), StandardCharsets.UTF_8);
        assertThat(restDrill)
                .contains("scripts/upgrade-recovery-gate.sh")
                .contains("--mode=restore-only");
    }
}
