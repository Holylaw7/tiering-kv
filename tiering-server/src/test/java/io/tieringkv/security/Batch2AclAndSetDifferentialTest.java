package io.tieringkv.security;

import io.tieringkv.command.TestCommandRunner;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0404 随机差分测试：
 * <ol>
 *   <li>200 组随机交错 ACL 命令/类别规则序列与独立参考顺序求值器逐命令比对；</li>
 *   <li>150 步随机 SET [NX|XX] [PX|KEEPTTL] [GET] + DEL 状态机与独立参考模型逐操作比对。</li>
 * </ol>
 */
class Batch2AclAndSetDifferentialTest {

    @TempDir
    Path tempDir;

    @Test
    void randomizedAclRuleOrderMatchesReferenceSequentialEvaluator() {
        String[] commands = {"get", "set", "del", "config", "info", "acl", "ping", "hget", "lpush", "sadd", "zadd"};
        String[] categories = {"read", "write", "admin", "dangerous", "connection", "string", "hash", "list", "set", "zset"};
        Random rng = new Random(20260404L);

        for (int trial = 0; trial < 200; trial++) {
            AclPolicy policy = new AclPolicy();
            List<String> rules = new ArrayList<>();
            rules.add("on");
            rules.add(">pw");
            rules.add("~*");
            int ruleCount = 1 + rng.nextInt(12);
            List<String> cmdTokens = new ArrayList<>();
            for (int r = 0; r < ruleCount; r++) {
                int kind = rng.nextInt(6);
                String tok = switch (kind) {
                    case 0 -> "+@all";
                    case 1 -> "-@all";
                    case 2 -> "+@" + categories[rng.nextInt(categories.length)];
                    case 3 -> "-@" + categories[rng.nextInt(categories.length)];
                    case 4 -> "+" + commands[rng.nextInt(commands.length)];
                    default -> "-" + commands[rng.nextInt(commands.length)];
                };
                rules.add(tok);
                cmdTokens.add(tok);
            }
            policy.setUser("fuzz", rules);

            for (String cmd : commands) {
                boolean expected = referenceAllows(cmdTokens, cmd);
                String err = policy.authorize("fuzz", cmd, List.of("k".getBytes(StandardCharsets.UTF_8)));
                boolean actual = err == null;
                assertThat(actual)
                        .as("trial=%d cmd=%s rules=%s", trial, cmd, cmdTokens)
                        .isEqualTo(expected);
            }
        }
    }

    private static boolean referenceAllows(List<String> tokens, String cmd) {
        boolean allowed = false;
        for (String tok : tokens) {
            if ("+@all".equals(tok)) {
                allowed = true;
            } else if ("-@all".equals(tok)) {
                allowed = false;
            } else if (tok.startsWith("+@")) {
                if (AclPolicy.matchesCategory(cmd, tok.substring(2))) {
                    allowed = true;
                }
            } else if (tok.startsWith("-@")) {
                if (AclPolicy.matchesCategory(cmd, tok.substring(2))) {
                    allowed = false;
                }
            } else if (tok.startsWith("+")) {
                if (tok.substring(1).equals(cmd)) {
                    allowed = true;
                }
            } else if (tok.startsWith("-")) {
                if (tok.substring(1).equals(cmd)) {
                    allowed = false;
                }
            }
        }
        return allowed;
    }

    @Test
    void randomizedSetOptionStateMachineMatchesReferenceModel() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        try (WALManager wal = new WALManager(new WALConfig(
                tempDir.resolve("wal"), 4L << 20, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false))) {
            TestCommandRunner runner = new TestCommandRunner(new WALStorageEngine(wal, mem));
            Map<String, String> model = new HashMap<>();
            Map<String, Boolean> hasTtl = new HashMap<>();
            Random rng = new Random(723L);
            String[] keys = {"k0", "k1", "k2", "k3"};

            for (int step = 0; step < 150; step++) {
                String k = keys[rng.nextInt(keys.length)];
                int action = rng.nextInt(5);
                if (action == 0) {
                    runner.exec("del", k);
                    model.remove(k);
                    hasTtl.remove(k);
                    continue;
                }
                String v = (step % 7 == 0 ? "TK\0" : "val:") + step;
                int cond = rng.nextInt(3); // 0=ALWAYS, 1=NX, 2=XX
                boolean withGet = rng.nextBoolean();
                int ttlMode = rng.nextInt(3); // 0=none, 1=PX 60000, 2=KEEPTTL

                List<Object> args = new ArrayList<>();
                args.add(k);
                args.add(v);
                if (cond == 1) {
                    args.add("NX");
                } else if (cond == 2) {
                    args.add("XX");
                }
                if (ttlMode == 1) {
                    args.add("PX");
                    args.add("60000");
                } else if (ttlMode == 2) {
                    args.add("KEEPTTL");
                }
                if (withGet) {
                    args.add("GET");
                }

                RespValue actual = runner.exec("set", args.toArray());
                String prev = model.get(k);
                boolean applies = (cond == 0) || (cond == 1 && prev == null) || (cond == 2 && prev != null);
                if (applies) {
                    model.put(k, v);
                    if (ttlMode == 0) {
                        hasTtl.put(k, false);
                    } else if (ttlMode == 1) {
                        hasTtl.put(k, true);
                    } else {
                        hasTtl.put(k, prev != null && Boolean.TRUE.equals(hasTtl.get(k)));
                    }
                }
                if (withGet) {
                    if (prev == null) {
                        assertThat(actual).isEqualTo(RespNull.BULK_STRING);
                    } else {
                        assertThat(actual).isEqualTo(new RespBulkString(prev.getBytes(StandardCharsets.UTF_8)));
                    }
                } else {
                    assertThat(actual).isEqualTo(applies ? new RespSimpleString("OK") : RespNull.BULK_STRING);
                }

                RespValue getVal = runner.exec("get", k);
                String expected = model.get(k);
                if (expected == null) {
                    assertThat(getVal).isEqualTo(RespNull.BULK_STRING);
                } else {
                    assertThat(getVal).isEqualTo(new RespBulkString(expected.getBytes(StandardCharsets.UTF_8)));
                }
            }
        }
    }
}
