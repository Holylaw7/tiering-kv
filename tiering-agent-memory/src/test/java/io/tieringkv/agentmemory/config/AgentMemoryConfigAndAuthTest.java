package io.tieringkv.agentmemory.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentMemoryConfigAndAuthTest {

    @Test
    void configDefaultsAreDisabledAndSafe() {
        AgentMemoryConfig cfg = AgentMemoryConfig.disabled();
        assertThat(cfg.enabled()).isFalse();
        assertThat(cfg.host()).isEqualTo("127.0.0.1");
        assertThat(cfg.port()).isEqualTo(0);
        assertThat(cfg.maxRecordsPerNamespace()).isEqualTo(10_000);
        assertThat(cfg.maxIdempotencyEntries()).isEqualTo(10_000);
        cfg.validateWhenEnabled(); // no-op when disabled
    }

    @Test
    void configPrecedenceCliOverSysPropOverEnvOverYaml(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("app.yaml");
        Path tok = dir.resolve("tokens.json");
        Files.writeString(tok, "{\"t00\":\"tok-secret-00\"}", StandardCharsets.UTF_8);
        Files.writeString(yaml, """
                agent-memory:
                  enabled: true
                  host: localhost
                  port: 18081
                  tokens-file: %s
                  max-records-per-namespace: 500
                  index-budget-bytes: 1048576
                """.formatted(tok.toString().replace("\\", "/")), StandardCharsets.UTF_8);

        AgentMemoryConfig fromYaml = AgentMemoryConfig.resolve(Map.of(), yaml, k -> null, k -> null);
        assertThat(fromYaml.enabled()).isTrue();
        assertThat(fromYaml.host()).isEqualTo("localhost");
        assertThat(fromYaml.port()).isEqualTo(18081);
        assertThat(fromYaml.maxRecordsPerNamespace()).isEqualTo(500);
        assertThat(fromYaml.indexBudgetBytes()).isEqualTo(1048576L);
        fromYaml.validateWhenEnabled();
        assertThat(fromYaml.describe()).doesNotContain("tok-secret-00");

        AgentMemoryConfig overridden = AgentMemoryConfig.resolve(
                Map.of("agent-memory.port", "18089"),
                yaml,
                k -> "tieringkv.agent-memory.max-records-per-namespace".equals(k) ? "777" : null,
                k -> "TIERING_AGENT_MEMORY_INDEX_BUDGET_BYTES".equals(k) ? "2097152" : null);
        assertThat(overridden.port()).isEqualTo(18089);
        assertThat(overridden.maxRecordsPerNamespace()).isEqualTo(777);
        assertThat(overridden.indexBudgetBytes()).isEqualTo(2097152L);
    }

    @Test
    void configRejectsNonLoopbackHostAndMissingTokensFileWhenEnabled(@TempDir Path dir) throws Exception {
        Path tok = dir.resolve("tokens.json");
        Files.writeString(tok, "{\"t00\":\"tok-00\"}", StandardCharsets.UTF_8);

        AgentMemoryConfig nonLoopback = AgentMemoryConfig.resolve(
                Map.of("agent-memory.enabled", "true",
                        "agent-memory.host", "0.0.0.0",
                        "agent-memory.tokens-file", tok.toString()),
                null, k -> null, k -> null);
        assertThatThrownBy(nonLoopback::validateWhenEnabled)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("loopback");

        AgentMemoryConfig noTokens = AgentMemoryConfig.resolve(
                Map.of("agent-memory.enabled", "true"), null, k -> null, k -> null);
        assertThatThrownBy(noTokens::validateWhenEnabled)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tokens-file");

        assertThatThrownBy(() -> AgentMemoryConfig.resolve(
                Map.of("agent-memory.enabled", "maybe"), null, k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentMemoryConfig.resolve(
                Map.of("agent-memory.enabled", "true", "agent-memory.port", "not-a-number"), null, k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);
        // AM-P2-11: enabled=false 时直接短路返回，不解析其余非法扩展字段
        assertThat(AgentMemoryConfig.resolve(
                Map.of("agent-memory.enabled", "false", "agent-memory.port", "not-a-number"),
                null, k -> null, k -> null).enabled()).isFalse();
    }

    @Test
    void tokenRegistrySupportsSimpleAndExtendedFormatsAndComputesExactBudgetShares(@TempDir Path dir) throws Exception {
        Path simpleFile = dir.resolve("simple.json");
        Files.writeString(simpleFile, "{\"t00\":\"tok-a\",\"t01\":\"tok-b\",\"t02\":\"tok-c\"}", StandardCharsets.UTF_8);
        TokenRegistry simple = TokenRegistry.fromFile(simpleFile);
        assertThat(simple.tenantCount()).isEqualTo(3);
        assertThat(simple.authenticate("Bearer tok-b")).isPresent()
                .get().satisfies(p -> {
                    assertThat(p.tenantId()).isEqualTo("t01");
                    assertThat(p.allowsAgent("any-agent")).isTrue();
                });
        assertThat(simple.authenticate("Basic tok-b")).isEmpty();
        assertThat(simple.authenticate("Bearer wrong")).isEmpty();
        assertThat(simple.authenticate(null)).isEmpty();

        long sum = 0L;
        for (String t : simple.tenants()) {
            sum += simple.budgetShareForTenant(t, 100L);
        }
        assertThat(sum).isEqualTo(100L);

        String extendedJson = """
                {
                  "tokens": [
                    {"token": "tok-scoped-1", "tenant": "t00", "agents": ["agent-00", "agent-01"]},
                    {"token": "tok-wild-2", "tenant": "t01", "agents": ["*"]}
                  ]
                }
                """;
        TokenRegistry ext = TokenRegistry.fromJson(extendedJson);
        TokenPrincipal p1 = ext.authenticate("bearer tok-scoped-1").orElseThrow();
        assertThat(p1.tenantId()).isEqualTo("t00");
        assertThat(p1.allowsAgent("agent-00")).isTrue();
        assertThat(p1.allowsAgent("agent-99")).isFalse();
        assertThat(ext.authenticate("Bearer tok-wild-2").orElseThrow().allowsAgent("agent-99")).isTrue();
    }

    @Test
    void duplicateTokenAcrossDifferentTenantsFailsClosedWithoutLeakingPlaintext() {
        String secretToken = "SUPER-SECRET-DUP-TOKEN-9999";
        String dupSimple = "{\"t00\":\"" + secretToken + "\",\"t01\":\"" + secretToken + "\"}";
        assertThatThrownBy(() -> TokenRegistry.fromJson(dupSimple))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate bearer token")
                .hasMessageNotContaining(secretToken);

        String dupExtended = """
                {
                  "tokens": [
                    {"token": "%s", "tenant": "t00", "agents": ["a1"]},
                    {"token": "%s", "tenant": "t01", "agents": ["a2"]}
                  ]
                }
                """.formatted(secretToken, secretToken);
        assertThatThrownBy(() -> TokenRegistry.fromJson(dupExtended))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate bearer token")
                .hasMessageNotContaining(secretToken);
    }
}
