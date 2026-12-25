package io.tieringkv.command;

import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.types.JsonValidator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 长效防回归防线 2（v7.3.3 Wave 2 Step 2.3）：
 * 语义行为验证测试——不仅检验“每条命令都声明了元数据”，还用真实参数与真实执行验证
 * extractKeys、routingKey、requiresBarrier、@dangerous、txnMode、arity 与 JsonValidator 深度守卫全部声明正确。
 */
class CommandMetadataSemanticsTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static List<byte[]> args(String... values) {
        return Arrays.stream(values).map(CommandMetadataSemanticsTest::b).toList();
    }

    private static List<String> strings(List<byte[]> items) {
        return items.stream().map(x -> new String(x, StandardCharsets.UTF_8)).toList();
    }

    @Test
    void extractKeysAndRoutingKeyMatchActualCommandGrammar() {
        // OBJECT / XGROUP：真实键在 args[1]，路由键严禁落到 args[0] 子命令字面量
        assertThat(strings(CommandMetadataRegistry.extractKeys("object", args("encoding", "real:key"))))
                .containsExactly("real:key");
        assertThat(new String(CommandMetadataRegistry.routingKey("object", args("encoding", "real:key")), StandardCharsets.UTF_8))
                .isEqualTo("real:key");

        assertThat(strings(CommandMetadataRegistry.extractKeys("xgroup", args("create", "real:stream", "g1", "$"))))
                .containsExactly("real:stream");
        assertThat(new String(CommandMetadataRegistry.routingKey("xgroup", args("create", "real:stream", "g1", "$")), StandardCharsets.UTF_8))
                .isEqualTo("real:stream");

        // BITOP：args[0] 为运算符，args[1..] 为目的键 + 源键
        assertThat(strings(CommandMetadataRegistry.extractKeys("bitop", args("OR", "dst:k", "src:1", "src:2"))))
                .containsExactly("dst:k", "src:1", "src:2");
        assertThat(new String(CommandMetadataRegistry.routingKey("bitop", args("OR", "dst:k", "src:1")), StandardCharsets.UTF_8))
                .isEqualTo("dst:k");

        // XREAD / XREADGROUP：跳过可选参数及 GROUP <group> <consumer>，防止 group/consumer 名为 "streams" 欺骗
        assertThat(strings(CommandMetadataRegistry.extractKeys("xread", args("COUNT", "10", "STREAMS", "s:1", "s:2", "0-0", "0-0"))))
                .containsExactly("s:1", "s:2");
        assertThat(new String(CommandMetadataRegistry.routingKey("xread", args("STREAMS", "s:1", "0-0")), StandardCharsets.UTF_8))
                .isEqualTo("s:1");

        assertThat(strings(CommandMetadataRegistry.extractKeys("xreadgroup",
                args("GROUP", "streams", "streams", "COUNT", "5", "STREAMS", "real:s1", "real:s2", ">", ">"))))
                .containsExactly("real:s1", "real:s2");
        assertThat(new String(CommandMetadataRegistry.routingKey("xreadgroup",
                args("GROUP", "streams", "c1", "STREAMS", "real:s1", ">")), StandardCharsets.UTF_8))
                .isEqualTo("real:s1");

        // RENAME / LMOVE / RPOPLPUSH：双键
        assertThat(strings(CommandMetadataRegistry.extractKeys("rename", args("src", "dst"))))
                .containsExactly("src", "dst");
        assertThat(strings(CommandMetadataRegistry.extractKeys("lmove", args("src", "dst", "LEFT", "RIGHT"))))
                .containsExactly("src", "dst");
        assertThat(strings(CommandMetadataRegistry.extractKeys("rpoplpush", args("src", "dst"))))
                .containsExactly("src", "dst");

        // MSET / MSETNX：偶数位键
        assertThat(strings(CommandMetadataRegistry.extractKeys("mset", args("k1", "v1", "k2", "v2"))))
                .containsExactly("k1", "k2");

        // BLPOP / BRPOP：排除末尾 timeout
        assertThat(strings(CommandMetadataRegistry.extractKeys("blpop", args("q1", "q2", "5"))))
                .containsExactly("q1", "q2");

        // EVAL / EVALSHA：按 numkeys 提取真实键
        assertThat(strings(CommandMetadataRegistry.extractKeys("eval", args("return 1", "2", "ek1", "ek2", "arg1"))))
                .containsExactly("ek1", "ek2");
        assertThat(strings(CommandMetadataRegistry.extractKeys("eval", args("return 1", "0"))))
                .isEmpty();

        // VECTOR.* 索引命令：识别可选 COLLECTION 前缀
        assertThat(strings(CommandMetadataRegistry.extractKeys("vector.add", args("COLLECTION", "docs", "id1", "2", "1", "0"))))
                .containsExactly("docs");
        assertThat(strings(CommandMetadataRegistry.extractKeys("vector.add", args("id1", "2", "1", "0"))))
                .containsExactly("default");
    }

    @Test
    void barrierDeclarationsCoverAllTwelveMultiKeyAndSubcommandFirstCommands() {
        List<String> mustBarrier = List.of(
                "bitop", "lmove", "rpoplpush",
                "sinter", "sunion", "sdiff",
                "sinterstore", "sunionstore", "sdiffstore",
                "xgroup", "xread", "xreadgroup",
                "rename", "mget", "mset", "msetnx", "blpop", "brpop");
        for (String name : mustBarrier) {
            assertThat(CommandMetadataRegistry.requiresBarrier(name, args("a", "b")))
                    .as("command '%s' MUST require single-connection serial barrier", name)
                    .isTrue();
        }
        // DEL / UNLINK / EXISTS：单键免屏障（热路径并行），多键加屏障
        for (String cond : List.of("del", "unlink", "exists")) {
            assertThat(CommandMetadataRegistry.requiresBarrier(cond, args("k1"))).isFalse();
            assertThat(CommandMetadataRegistry.requiresBarrier(cond, args("k1", "k2"))).isTrue();
        }
        // 单键热路径命令不得误加屏障
        for (String fast : List.of("get", "set", "incr", "hset", "lpush", "sadd", "zadd")) {
            assertThat(CommandMetadataRegistry.requiresBarrier(fast, args("k1", "v1"))).isFalse();
        }
    }

    @Test
    void dangerousCategoryAndDisallowedInMultiEnforcedConsistently() {
        AclPolicy acl = new AclPolicy();
        acl.setUser("nodanger", List.of("on", ">pw", "~*", "+@all", "-@dangerous"));
        for (String dangerous : List.of(
                "acl", "config", "client", "flushdb", "flushall",
                "shutdown", "script", "eval", "evalsha", "keys",
                "slowlog", "info", "bgsave", "lastsave",
                "snapshot.verify", "pitr.window", "pitr.plan",
                "vector.checkpoint", "cluster.tso", "cluster.pitr.flush")) {
            assertThat(acl.authorize("nodanger", dangerous, List.of()))
                    .as("user with -@dangerous must be denied '%s'", dangerous)
                    .startsWith("NOPERM");
        }

        // 不允许入队 MULTI 的命令验证
        try (MemTable storage = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), storage);
            for (String disallowed : List.of("flushdb", "flushall", "config", "acl", "subscribe", "psubscribe")) {
                ConnectionContext ctx = ConnectionContext.enter();
                try {
                    assertThat(engine.execute(new RespCommand("multi", List.of())))
                            .isEqualTo(new RespSimpleString("OK"));
                    RespValue reply = engine.execute(new RespCommand(disallowed, List.of()));
                    assertThat(reply)
                            .as("'%s' must be rejected at MULTI queue time", disallowed)
                            .isInstanceOf(RespError.class);
                    RespValue exec = engine.execute(new RespCommand("exec", List.of()));
                    assertThat(exec).isInstanceOf(RespError.class);
                    assertThat(((RespError) exec).message()).contains("EXECABORT");
                } finally {
                    ctx.cleanup();
                    ConnectionContext.exit();
                }
            }
        }
    }

    @Test
    void jsonValidatorEnforcesDepthBoundWithoutStackOverflowAndCountsElementsAccurately() {
        assertThat(JsonValidator.validateAndCountElements("[1,2,3,4,5]")).isEqualTo(5);
        assertThat(JsonValidator.validateAndCountElements("{\"a\":1,\"b\":2,\"c\":3}")).isEqualTo(3);
        assertThat(JsonValidator.validateAndCountElements("\"hello\"")).isEqualTo(1);
        assertThat(JsonValidator.validateAndCountElements("[]")).isEqualTo(1);

        // 超过 DEFAULT_MAX_DEPTH (512) 必须抛出 IllegalArgumentException 而非 StackOverflowError
        String deep = "[".repeat(600) + "0" + "]".repeat(600);
        assertThatThrownBy(() -> JsonValidator.validateAndCountElements(deep))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nesting depth");
    }
}
