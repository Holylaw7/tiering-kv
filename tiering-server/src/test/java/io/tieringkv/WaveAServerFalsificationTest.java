package io.tieringkv;

import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RespCommand;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v6.5.1 Fix Wave A 服务端与 CLI 证伪测试：
 * 覆盖 P0-02（Path B 向量冷启动加载）、P0-08（SET EX/PX <= 0 拒绝）、P0-18（pitr-restore.sh 优选 shaded JAR）及 P1-14（AclPolicy 时序命令）。
 */
class WaveAServerFalsificationTest {

    @TempDir
    Path tempDir;

    private static RespCommand cmd(String name, String... args) {
        List<byte[]> argBytes = Arrays.stream(args)
                .map(s -> s.getBytes(StandardCharsets.UTF_8))
                .toList();
        return new RespCommand(name, argBytes);
    }

    /** P0-02: Main 冷启动必须加载全部 Path B 命名集合（*.tvif）并支持从 default.tvif 回退加载。 */
    @Test
    void p0_02_mainColdStartLoadsPersistedNamedVectorCollections() throws Exception {
        Path vecDir = tempDir.resolve("vector");
        VectorCollectionRegistry orig = new VectorCollectionRegistry(4);
        orig.configureCheckpoint(vecDir);
        orig.put("default", new Embedding("d1", new float[]{1.0f, 0.0f}));
        orig.put("products", new Embedding("p1", new float[]{0.0f, 1.0f}));
        orig.put("catalog", new Embedding("c1", new float[]{0.5f, 0.5f}));
        orig.checkpointAll(vecDir);

        // 模拟冷启动（仅有 *.tvif，无 default.vidx）
        VectorIndexStore loadedDefault = Main.loadDefaultVectorStore(
                vecDir, vecDir.resolve("default.vidx"), 4, false);
        assertThat(loadedDefault.snapshot()).extracting(Embedding::id).containsExactly("d1");

        VectorCollectionRegistry loadedReg = Main.initializeVectorRegistry(vecDir, loadedDefault, false);
        assertThat(loadedReg.names()).containsExactly("catalog", "default", "products");
        assertThat(loadedReg.collectionIfPresent("products").snapshot())
                .extracting(Embedding::id).containsExactly("p1");
        assertThat(loadedReg.collectionIfPresent("catalog").snapshot())
                .extracting(Embedding::id).containsExactly("c1");

        // CLEAR_ALL 屏障跳过陈旧快照时不得加载旧集合
        VectorIndexStore clearedDefault = Main.loadDefaultVectorStore(
                vecDir, vecDir.resolve("default.vidx"), 4, true);
        VectorCollectionRegistry clearedReg = Main.initializeVectorRegistry(vecDir, clearedDefault, true);
        assertThat(clearedDefault.size()).isZero();
        assertThat(clearedReg.names()).containsExactly("default");
    }

    /** P0-08: SET EX/PX <= 0 在直接执行与批量写快路径下均须拒绝，严禁静默落盘为永不过期键。 */
    @Test
    void p0_08_setRejectsZeroAndNegativeExpireTimes() {
        MemTable mem = MemTable.create();
        try (KeyShardExecutor executor = new KeyShardExecutor(2, "p008-test")) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem, executor);

            for (RespCommand invalid : List.of(
                    cmd("SET", "k1", "v1", "EX", "0"),
                    cmd("SET", "k2", "v2", "EX", "-5"),
                    cmd("SET", "k3", "v3", "PX", "0"),
                    cmd("SET", "k4", "v4", "PX", "-1"))) {
                RespValue res = engine.execute(invalid);
                assertThat(res).isInstanceOf(RespError.class);
                assertThat(((RespError) res).message()).contains("invalid expire time");
            }
            assertThat(mem.size()).isZero();
        } finally {
            mem.close();
        }
    }

    /** P1-14 + v7.3.3 M2-P1-03 (D4=A): ts.reduce 归只读，ts.mrange 执行期按 ACL 逐键过滤绝不泄漏未授权序列。 */
    @Test
    void p1_14_aclPolicyAllowsReadOnlyTsReduceAndFiltersTsMrangeByUserKeys() {
        AclPolicy acl = new AclPolicy();
        acl.setUser("reader", List.of("on", ">secret", "-@all", "+@read", "~ts:*"));

        assertThat(acl.authorize("reader", "ts.reduce",
                List.of("ts:cpu".getBytes(StandardCharsets.UTF_8), "0".getBytes(StandardCharsets.UTF_8),
                        "100".getBytes(StandardCharsets.UTF_8), "AVG".getBytes(StandardCharsets.UTF_8))))
                .isNull();
        assertThat(acl.authorize("reader", "ts.mrange",
                List.of("-inf".getBytes(StandardCharsets.UTF_8), "+inf".getBytes(StandardCharsets.UTF_8))))
                .isNull();

        VectorCollectionRegistry vecReg = new VectorCollectionRegistry(4);
        CommandRegistry registry = CommandRegistry.createDefaultWithRuntime(
                () -> "# Server\r\n", java.util.Map.of(), vecReg, null, null, acl, null);
        try (MemTable mem = MemTable.create()) {
            CommandEngine engine = new CommandEngine(registry, mem, acl);
            ConnectionContext adminCtx = ConnectionContext.enter();
            try {
                engine.execute(cmd("ts.add", "ts:cpu", "100", "42.0"));
                engine.execute(cmd("ts.add", "secret:billing", "100", "999.0"));
            } finally {
                adminCtx.cleanup();
                ConnectionContext.exit();
            }

            ConnectionContext readerCtx = ConnectionContext.enter();
            try {
                readerCtx.setAuthenticatedUser("reader");
                RespValue res = engine.execute(cmd("ts.mrange", "-inf", "+inf"));
                assertThat(res).isInstanceOf(RespArray.class);
                List<RespValue> series = ((RespArray) res).values();
                assertThat(series).hasSize(1);
                RespArray firstSeries = (RespArray) series.get(0);
                String returnedKey = new String(((RespBulkString) firstSeries.values().get(0)).bytes(),
                        StandardCharsets.UTF_8);
                assertThat(returnedKey).isEqualTo("ts:cpu");
            } finally {
                readerCtx.cleanup();
                ConnectionContext.exit();
            }
        }
    }

    /** P0-18: scripts/pitr-restore.sh 显式筛选 tiering-server-*-shaded.jar，严禁误选薄包或测试包。 */
    @Test
    void p0_18_pitrRestoreScriptSelectsShadedFatJar() throws Exception {
        Path script = Path.of("scripts", "pitr-restore.sh");
        if (!Files.exists(script)) {
            script = Path.of("..", "scripts", "pitr-restore.sh");
        }
        String content = Files.readString(script, StandardCharsets.UTF_8);
        assertThat(content).contains("tiering-server-*-shaded.jar");
        assertThat(content).contains("*-tests.jar");
        assertThat(content).doesNotContain("\r\n");
    }
}
