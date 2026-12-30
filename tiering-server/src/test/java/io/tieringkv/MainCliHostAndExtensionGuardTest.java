package io.tieringkv;

import io.tieringkv.config.RuntimeProfile;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.extension.ServerExtensionContext;
import io.tieringkv.extension.ServerExtensionLoader;
import io.tieringkv.memory.CgroupMemorySnapshot;
import io.tieringkv.memory.MemoryAutopilotMode;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P0-03 + P1-16 + 额外护栏 2 门禁测试：
 * <ul>
 *   <li>CLI {@code --host} / {@code --port} 必须在 {@code config.validate()} 与 {@code ServerExtensionContext}
 *       之前生效覆盖 YAML/默认值；</li>
 *   <li>非法/空白 host 或越界/非整数 port 必须 fail-loud 拒启；</li>
 *   <li>显式开启 {@code agent-memory.enabled=true} 但 classpath 无扩展 provider 时必须 fail-loud 拒启。</li>
 * </ul>
 */
class MainCliHostAndExtensionGuardTest {

    @Test
    void cliHostAndPortOverrideDefaultsAndYamlBeforeValidationAndExtensionContext(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("application.yaml");
        Files.writeString(yaml, """
                server:
                  host: 0.0.0.0
                  port: 6379
                """, StandardCharsets.UTF_8);

        TieringConfig.LoadedConfig loaded = TieringConfig.loadWithMetadata(
                yaml, RuntimeProfile.STANDARD, k -> null, k -> null);
        Map<String, String> cli = Main.parseArgs(new String[]{
                "--config", yaml.toString(),
                "--host", "127.0.0.1",
                "--port", "16379"
        });

        TieringConfig effective = TieringConfig.applyAutopilot(
                loaded, CgroupMemorySnapshot.unavailable("test"), MemoryAutopilotMode.OFF, 512L << 20, cli);
        assertThatCode(effective::validate).doesNotThrowAnyException();
        assertThat(effective.server().host()).isEqualTo("127.0.0.1");
        assertThat(effective.server().port()).isEqualTo(16379);
    }

    @Test
    void invalidOrBlankCliHostAndPortFailLoud() {
        TieringConfig.LoadedConfig loaded = new TieringConfig.LoadedConfig(
                TieringConfig.defaults(), TieringConfig.ExplicitOverrides.none());

        for (String badHost : new String[]{"", "   ", "bad host", "999.999.999.999", "http://127.0.0.1"}) {
            assertThatThrownBy(() -> TieringConfig.applyAutopilot(
                    loaded, CgroupMemorySnapshot.unavailable("test"), MemoryAutopilotMode.OFF, 512L << 20,
                    Map.of("host", badHost)))
                    .as("非法 --host '%s' 必须 fail-loud", badHost)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        for (String badPort : new String[]{"", "   ", "-1", "65536", "abc"}) {
            assertThatThrownBy(() -> TieringConfig.applyAutopilot(
                    loaded, CgroupMemorySnapshot.unavailable("test"), MemoryAutopilotMode.OFF, 512L << 20,
                    Map.of("port", badPort)))
                    .as("非法 --port '%s' 必须 fail-loud", badPort)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void requestingAgentMemoryWithoutProviderOnClasspathFailsLoud(@TempDir Path dir) throws Exception {
        TieringConfig cfg = TieringConfig.defaults();
        try (MemTable mem = MemTable.create()) {
            // 1. CLI --agent-memory.enabled=true 且无扩展 provider -> 必抛 IllegalStateException
            ServerExtensionContext cliCtx = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true"), null, cfg, mem, new MetricsRegistry(),
                    k -> null, k -> null);
            assertThatThrownBy(() -> Main.enforceRequestedAgentMemoryLoaded(
                    cliCtx, ServerExtensionLoader.LoadedExtensions.empty()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("tiering-agent-memory");

            // 2. ENV TIERING_AGENT_MEMORY_ENABLED=true 且无扩展 provider -> 必抛 IllegalStateException
            ServerExtensionContext envCtx = new ServerExtensionContext(
                    Map.of(), null, cfg, mem, new MetricsRegistry(),
                    k -> null, k -> "TIERING_AGENT_MEMORY_ENABLED".equals(k) ? "true" : null);
            assertThatThrownBy(() -> Main.enforceRequestedAgentMemoryLoaded(
                    envCtx, ServerExtensionLoader.LoadedExtensions.empty()))
                    .isInstanceOf(IllegalStateException.class);

            // 3. YAML agent-memory.enabled: true 且无扩展 provider -> 必抛 IllegalStateException
            Path yaml = dir.resolve("am.yaml");
            Files.writeString(yaml, "agent-memory:\n  enabled: true\n", StandardCharsets.UTF_8);
            ServerExtensionContext yamlCtx = new ServerExtensionContext(
                    Map.of(), yaml, cfg, mem, new MetricsRegistry(), k -> null, k -> null);
            assertThatThrownBy(() -> Main.enforceRequestedAgentMemoryLoaded(
                    yamlCtx, ServerExtensionLoader.LoadedExtensions.empty()))
                    .isInstanceOf(IllegalStateException.class);

            // 4. 默认关闭或显式 false -> 正常放行
            ServerExtensionContext offCtx = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "false"), yaml, cfg, mem, new MetricsRegistry(),
                    k -> null, k -> null);
            assertThatCode(() -> Main.enforceRequestedAgentMemoryLoaded(
                    offCtx, ServerExtensionLoader.LoadedExtensions.empty()))
                    .doesNotThrowAnyException();
        }
    }
}
