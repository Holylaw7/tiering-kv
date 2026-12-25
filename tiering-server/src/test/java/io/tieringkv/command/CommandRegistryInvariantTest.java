package io.tieringkv.command;

import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.observability.MultiModelMetricsRegistry;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.observability.VectorMetricsRegistry;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 长效防回归防线 1（v7.3.3 Wave 2 Step 2.3）：
 * 全量扫描默认/生产单机（171）/Gateway（147）三套注册表并集（173 条命令），
 * 强制验证每条已注册命令在 {@link CommandMetadataRegistry} 中均有显式声明，
 * 且与 {@link AclPolicy}、{@link WriteCommands}、{@link CommandCommand} 100% 同步，
 * 杜绝后续新增命令（如 Innovation B）漏配 ACL/路由/事务/写上限。
 */
class CommandRegistryInvariantTest {

    private static final Set<String> ACL_COMPAT_PSEUDO_COMMANDS =
            Set.of("quit", "reset", "shutdown", "keys");

    @Test
    void everyRegisteredCommandAcrossAllTopologiesHasCompleteMetadataAndZeroOrphans() {
        AclPolicy acl = new AclPolicy();
        VectorCollectionRegistry vecReg = new VectorCollectionRegistry(4);
        MultiModelMetricsRegistry mmMetrics = new MultiModelMetricsRegistry();
        VectorMetricsRegistry vecMetrics = new VectorMetricsRegistry();
        SlowLog slowLog = new SlowLog(10_000L, 128);
        RuntimeConfigBridge runtimeConfig = RuntimeConfigBridge.standaloneDefaults();
        PhysicalSnapshotCoordinator snapshotCoordinator = new PhysicalSnapshotCoordinator(() -> {});
        try {
            CommandRegistry defaultReg = CommandRegistry.createDefault();
            CommandRegistry mainReg = CommandRegistry.createDefaultWithRuntime(
                    () -> "# Server\r\n", Map.of(), vecReg, mmMetrics, vecMetrics,
                    acl, runtimeConfig, slowLog, snapshotCoordinator, null, List.of());
            CommandRegistry gatewayReg = CommandRegistry.createDefaultWithRuntime(
                    () -> "# Server\r\n", Map.of(), null, null, null,
                    acl, runtimeConfig, slowLog, snapshotCoordinator, null,
                    List.of(stubCommand("cluster.tso"), stubCommand("cluster.pitr.flush")));

            assertThat(defaultReg.size()).isEqualTo(138);
            assertThat(mainReg.size()).isEqualTo(171);
            assertThat(gatewayReg.size()).isEqualTo(147);

            Set<String> allRegistered = new HashSet<>();
            allRegistered.addAll(defaultReg.names());
            allRegistered.addAll(mainReg.names());
            allRegistered.addAll(gatewayReg.names());
            assertThat(allRegistered).hasSize(173);

            Set<String> validCategories = acl.categories();
            for (String cmdName : allRegistered) {
                CommandMetadata meta = CommandMetadataRegistry.find(cmdName);
                assertThat(meta)
                        .as("Registered command '%s' MUST have explicit CommandMetadata", cmdName)
                        .isNotNull();
                assertThat(meta.name()).isEqualTo(cmdName);
                assertThat(meta.keySpec()).isNotNull();
                assertThat(meta.barrierMode()).isNotNull();
                assertThat(meta.txnMode()).isNotNull();
                assertThat(meta.writeBehavior()).isNotNull();
                assertThat(meta.minArgs()).isGreaterThanOrEqualTo(0);
                assertThat(meta.maxArgs()).isGreaterThanOrEqualTo(meta.minArgs());
                assertThat(meta.arityStep()).isGreaterThanOrEqualTo(1);
                assertThat(meta.aclCategories())
                        .as("Command '%s' must declare at least one ACL category", cmdName)
                        .isNotEmpty();
                assertThat(validCategories)
                        .as("Command '%s' ACL categories must all be valid AclPolicy categories", cmdName)
                        .containsAll(meta.aclCategories());

                // WriteCommands 必须与 CommandMetadataRegistry 100% 同步
                assertThat(WriteCommands.isWrite(cmdName))
                        .as("WriteCommands.isWrite(%s) must match CommandMetadata", cmdName)
                        .isEqualTo(meta.isWrite());
                assertThat(WriteCommands.isRejectedUnderPressure(cmdName))
                        .as("WriteCommands.isRejectedUnderPressure(%s) must match CommandMetadata", cmdName)
                        .isEqualTo(meta.isRejectedUnderOom());
            }

            // 严禁元数据表残留未注册孤儿条目（仅允许 4 条 ACL 兼容预留伪命令）
            Set<String> allowedMetadataNames = new HashSet<>(allRegistered);
            allowedMetadataNames.addAll(ACL_COMPAT_PSEUDO_COMMANDS);
            assertThat(CommandMetadataRegistry.names())
                    .as("CommandMetadataRegistry must not contain orphan commands outside registered union + 4 ACL compat names")
                    .containsExactlyInAnyOrderElementsOf(allowedMetadataNames);

            // COMMAND COUNT 与 ACL CAT 必须与注册表精确一致（零构造期 off-by-one）
            try (MemTable storage = MemTable.create()) {
                for (CommandRegistry reg : List.of(defaultReg, mainReg, gatewayReg)) {
                    CommandEngine engine = new CommandEngine(reg, storage, acl);
                    RespValue countRes = engine.execute(new RespCommand("command",
                            List.of("count".getBytes(StandardCharsets.UTF_8))));
                    assertThat(countRes)
                            .as("COMMAND COUNT must exactly equal registry.size()")
                            .isEqualTo(new RespInteger(reg.size()));
                }
                // Main 注册表 ACL CAT all-categories 并集必须完整覆盖全部 171 条命令
                CommandEngine mainEngine = new CommandEngine(mainReg, storage, acl);
                Set<String> aclCovered = new HashSet<>();
                for (String category : validCategories) {
                    RespValue res = mainEngine.execute(new RespCommand("acl", List.of(
                            "cat".getBytes(StandardCharsets.UTF_8),
                            category.getBytes(StandardCharsets.UTF_8))));
                    assertThat(res).isInstanceOf(RespArray.class);
                    for (RespValue item : ((RespArray) res).values()) {
                        aclCovered.add(new String(((RespBulkString) item).bytes(), StandardCharsets.UTF_8));
                    }
                }
                assertThat(aclCovered)
                        .as("ACL CAT across all categories must cover every command in Main registry (including acl/exec/command)")
                        .containsExactlyInAnyOrderElementsOf(mainReg.names());
            }
        } finally {
            snapshotCoordinator.close();
        }
    }

    private static Command stubCommand(String name) {
        return new Command() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public RespValue execute(List<byte[]> args, StorageEngine storage) {
                return new RespSimpleString("OK");
            }
        };
    }
}
