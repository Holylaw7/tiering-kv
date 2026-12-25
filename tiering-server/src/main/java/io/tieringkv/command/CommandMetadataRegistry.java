package io.tieringkv.command;

import io.tieringkv.command.CommandMetadata.BarrierMode;
import io.tieringkv.command.CommandMetadata.KeySpec;
import io.tieringkv.command.CommandMetadata.TxnMode;
import io.tieringkv.command.CommandMetadata.WriteBehavior;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 全量命令元数据注册表（v7.3.3 Wave 2 Step 2.3 单一事实源）：
 * 显式声明 173 条已注册命令（135 Catalog + 36 Main Runtime + 2 Gateway）及 4 条 ACL 兼容保留命令
 * （quit / reset / shutdown / keys）。由 {@code CommandRegistryInvariantTest} 反射门禁强校验 100% 覆盖。
 */
public final class CommandMetadataRegistry {

    private static final int INF = Integer.MAX_VALUE;
    private static final Map<String, CommandMetadata> REGISTRY;

    static {
        Map<String, CommandMetadata> m = new LinkedHashMap<>(256);

        // ---------- Connection / Session ----------
        reg(m, "ping", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 1, 1, 0, Set.of("read", "connection"));
        reg(m, "echo", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "connection"));
        reg(m, "select", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "connection"));
        reg(m, "auth", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "connection"));
        reg(m, "hello", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, INF, 1, 0, Set.of("read", "connection"));
        reg(m, "client", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("admin", "dangerous", "connection", "server"));
        // ACL 兼容预留（未在 CommandCatalog 注册）
        reg(m, "quit", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("connection"));
        reg(m, "reset", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("connection"));

        // ---------- Transactions ----------
        reg(m, "multi", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.TXN_CONTROL, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("transaction"));
        reg(m, "exec", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.TXN_CONTROL, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("transaction"));
        reg(m, "discard", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.TXN_CONTROL, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("transaction"));
        reg(m, "watch", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.TXN_CONTROL, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("transaction"));
        reg(m, "unwatch", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.TXN_CONTROL, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("transaction"));

        // ---------- Server / Admin / Scripting / PITR / Gateway ----------
        reg(m, "dbsize", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("read", "server"));
        reg(m, "flushdb", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                0, 0, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "flushall", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                0, 0, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "info", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 1, 1, 0, Set.of("read", "admin", "dangerous", "server"));
        reg(m, "config", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "acl", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "command", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "admin", "server"));
        reg(m, "slowlog", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "bgsave", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "lastsave", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "snapshot.verify", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 1, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "pitr.window", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "pitr.plan", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "cluster.tso", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "cluster.pitr.flush", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, INF, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "script", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("admin", "dangerous", "server", "scripting"));
        reg(m, "eval", KeySpec.EVAL_NUMKEYS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("admin", "dangerous", "server", "scripting"));
        reg(m, "evalsha", KeySpec.EVAL_NUMKEYS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("admin", "dangerous", "server", "scripting"));
        // ACL 兼容预留
        reg(m, "shutdown", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 1, 1, 0, Set.of("admin", "dangerous", "server"));
        reg(m, "keys", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "dangerous", "generic"));

        // ---------- Generic ----------
        reg(m, "del", KeySpec.ALL_ARGS, BarrierMode.MULTI_KEY, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, INF, 1, 0, Set.of("write", "generic"));
        reg(m, "unlink", KeySpec.ALL_ARGS, BarrierMode.MULTI_KEY, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, INF, 1, 0, Set.of("write", "generic"));
        reg(m, "rename", KeySpec.FIRST_TWO_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "generic"));
        reg(m, "exists", KeySpec.ALL_ARGS, BarrierMode.MULTI_KEY, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "generic"));
        reg(m, "ttl", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "generic"));
        reg(m, "pttl", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "generic"));
        reg(m, "expire", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                2, 2, 1, 0, Set.of("write", "generic"));
        reg(m, "pexpire", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                2, 2, 1, 0, Set.of("write", "generic"));
        reg(m, "expireat", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                2, 2, 1, 0, Set.of("write", "generic"));
        reg(m, "pexpireat", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                2, 2, 1, 0, Set.of("write", "generic"));
        reg(m, "persist", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 1, 1, 0, Set.of("write", "generic"));
        reg(m, "scan", KeySpec.RESULT_FILTERED, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "generic"));
        reg(m, "type", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "generic"));
        reg(m, "object", KeySpec.SECOND_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "generic"));

        // ---------- String ----------
        reg(m, "set", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 1, 0, Set.of("write", "string"));
        reg(m, "get", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "string"));
        reg(m, "incr", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                1, 1, 1, 0, Set.of("write", "string"));
        reg(m, "decr", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                1, 1, 1, 0, Set.of("write", "string"));
        reg(m, "incrby", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "string"));
        reg(m, "decrby", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "string"));
        reg(m, "incrbyfloat", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "string"));
        reg(m, "append", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "string"));
        reg(m, "strlen", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "string"));
        reg(m, "getset", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "string"));
        reg(m, "setnx", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "string"));
        reg(m, "setex", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "string"));
        reg(m, "psetex", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "string"));
        reg(m, "getdel", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 1, 1, 0, Set.of("write", "string"));
        reg(m, "getrange", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 3, 1, 0, Set.of("read", "string"));
        reg(m, "setrange", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "string"));
        reg(m, "mget", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "string"));
        reg(m, "mset", KeySpec.PAIR_KEYS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 2, 0, Set.of("write", "string"));
        reg(m, "msetnx", KeySpec.PAIR_KEYS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 2, 0, Set.of("write", "string"));

        // ---------- Hash ----------
        reg(m, "hset", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 2, 1, Set.of("write", "hash"));
        reg(m, "hmset", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 2, 1, Set.of("write", "hash"));
        reg(m, "hget", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "hash"));
        reg(m, "hdel", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                2, INF, 1, 0, Set.of("write", "hash"));
        reg(m, "hexists", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "hash"));
        reg(m, "hlen", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "hash"));
        reg(m, "hkeys", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "hash"));
        reg(m, "hvals", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "hash"));
        reg(m, "hgetall", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "hash"));
        reg(m, "hmget", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "hash"));
        reg(m, "hincrby", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "hash"));
        reg(m, "hsetnx", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "hash"));
        reg(m, "hscan", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "hash"));

        // ---------- List ----------
        reg(m, "lpush", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 1, 0, Set.of("write", "list"));
        reg(m, "rpush", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 1, 0, Set.of("write", "list"));
        reg(m, "lpop", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 2, 1, 0, Set.of("write", "list"));
        reg(m, "rpop", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 2, 1, 0, Set.of("write", "list"));
        reg(m, "llen", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "list"));
        reg(m, "lrange", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 3, 1, 0, Set.of("read", "list"));
        reg(m, "lindex", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "list"));
        reg(m, "lset", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "list"));
        reg(m, "lrem", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                3, 3, 1, 0, Set.of("write", "list"));
        reg(m, "ltrim", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                3, 3, 1, 0, Set.of("write", "list"));
        reg(m, "linsert", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                4, 4, 1, 0, Set.of("write", "list"));
        reg(m, "lmove", KeySpec.FIRST_TWO_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                4, 4, 1, 0, Set.of("write", "list"));
        reg(m, "rpoplpush", KeySpec.FIRST_TWO_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 2, 1, 0, Set.of("write", "list"));
        reg(m, "blpop", KeySpec.ALL_EXCEPT_LAST, BarrierMode.ALWAYS, TxnMode.NON_BLOCKING_IN_MULTI, WriteBehavior.WRITE_FREEING, true,
                2, INF, 1, 0, Set.of("write", "list"));
        reg(m, "brpop", KeySpec.ALL_EXCEPT_LAST, BarrierMode.ALWAYS, TxnMode.NON_BLOCKING_IN_MULTI, WriteBehavior.WRITE_FREEING, true,
                2, INF, 1, 0, Set.of("write", "list"));

        // ---------- Set ----------
        reg(m, "sadd", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 1, 0, Set.of("write", "set"));
        reg(m, "srem", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                2, INF, 1, 0, Set.of("write", "set"));
        reg(m, "sismember", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "set"));
        reg(m, "scard", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "set"));
        reg(m, "smembers", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "set"));
        reg(m, "spop", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 2, 1, 0, Set.of("write", "set"));
        reg(m, "srandmember", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "set"));
        reg(m, "sinter", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "set"));
        reg(m, "sunion", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "set"));
        reg(m, "sdiff", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "set"));
        reg(m, "sinterstore", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 1, 0, Set.of("write", "set"));
        reg(m, "sunionstore", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 1, 0, Set.of("write", "set"));
        reg(m, "sdiffstore", KeySpec.ALL_ARGS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, INF, 1, 0, Set.of("write", "set"));
        reg(m, "sscan", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "set"));

        // ---------- ZSet ----------
        reg(m, "zadd", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 2, 1, Set.of("write", "zset"));
        reg(m, "zscore", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "zset"));
        reg(m, "zrange", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 4, 1, 0, Set.of("read", "zset"));
        reg(m, "zrevrange", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 4, 1, 0, Set.of("read", "zset"));
        reg(m, "zrem", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                2, INF, 1, 0, Set.of("write", "zset"));
        reg(m, "zcard", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "zset"));
        reg(m, "zincrby", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "zset"));
        reg(m, "zrangebyscore", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 4, 1, 0, Set.of("read", "zset"));
        reg(m, "zcount", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 3, 1, 0, Set.of("read", "zset"));
        reg(m, "zrank", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "zset"));
        reg(m, "zrevrank", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "zset"));
        reg(m, "zrangebylex", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, INF, 1, 0, Set.of("read", "zset"));
        reg(m, "zlexcount", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 3, 1, 0, Set.of("read", "zset"));
        reg(m, "zremrangebylex", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                3, 3, 1, 0, Set.of("write", "zset"));
        reg(m, "zscan", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "zset"));

        // ---------- Stream ----------
        reg(m, "xadd", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                4, INF, 2, 2, Set.of("write", "stream"));
        reg(m, "xlen", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "stream"));
        reg(m, "xrange", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 5, 1, 0, Set.of("read", "stream"));
        reg(m, "xtrim", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                3, 3, 1, 0, Set.of("write", "stream"));
        reg(m, "xread", KeySpec.XREAD_STREAMS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, INF, 1, 0, Set.of("read", "stream"));
        reg(m, "xgroup", KeySpec.SECOND_ARG, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 4, 1, 0, Set.of("write", "stream"));
        reg(m, "xreadgroup", KeySpec.XREADGROUP_STREAMS, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                6, INF, 1, 0, Set.of("write", "stream"));
        reg(m, "xack", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 1, 0, Set.of("write", "stream"));
        reg(m, "xpending", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "stream"));
        reg(m, "xclaim", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                5, INF, 1, 0, Set.of("write", "stream"));
        reg(m, "xautoclaim", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                5, INF, 1, 0, Set.of("write", "stream"));

        // ---------- Bit ----------
        reg(m, "setbit", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "bit"));
        reg(m, "getbit", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("read", "bit"));
        reg(m, "bitcount", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 4, 1, 0, Set.of("read", "bit"));
        reg(m, "bitpos", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 5, 1, 0, Set.of("read", "bit"));
        reg(m, "bitop", KeySpec.FROM_SECOND_ARG, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 1, 0, Set.of("write", "bit"));

        // ---------- Geo ----------
        reg(m, "geoadd", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                4, INF, 1, 0, Set.of("write", "geo"));
        reg(m, "geopos", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "geo"));
        reg(m, "geodist", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, 4, 1, 0, Set.of("read", "geo"));
        reg(m, "geohash", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "geo"));
        reg(m, "geosearch", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                5, INF, 1, 0, Set.of("read", "geo"));
        reg(m, "georadius", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                5, INF, 1, 0, Set.of("read", "geo"));
        reg(m, "georadiusbymember", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                4, INF, 1, 0, Set.of("read", "geo"));

        // ---------- Pub/Sub ----------
        reg(m, "publish", KeySpec.KEYLESS, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, 2, 1, 0, Set.of("pubsub"));
        reg(m, "subscribe", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("pubsub"));
        reg(m, "unsubscribe", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, INF, 1, 0, Set.of("pubsub"));
        reg(m, "psubscribe", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("pubsub"));
        reg(m, "punsubscribe", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, INF, 1, 0, Set.of("pubsub"));

        // ---------- JSON ----------
        reg(m, "json.set", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 4, 1, 0, Set.of("write", "json"));
        reg(m, "json.get", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, INF, 1, 0, Set.of("read", "json"));
        reg(m, "json.del", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 2, 1, 0, Set.of("write", "json"));
        reg(m, "json.type", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "json"));
        reg(m, "json.arrappend", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 1, 0, Set.of("write", "json"));
        reg(m, "json.arrlen", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "json"));
        reg(m, "json.objkeys", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "json"));
        reg(m, "json.objlen", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "json"));
        reg(m, "json.strlen", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 2, 1, 0, Set.of("read", "json"));
        reg(m, "json.numincrby", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "json"));

        // ---------- TimeSeries ----------
        reg(m, "ts.add", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, 3, 1, 0, Set.of("write", "timeseries"));
        reg(m, "ts.get", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "timeseries"));
        reg(m, "ts.len", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "timeseries"));
        reg(m, "ts.range", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                3, INF, 1, 0, Set.of("read", "timeseries"));
        reg(m, "ts.mrange", KeySpec.RESULT_FILTERED, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "timeseries"));
        reg(m, "ts.incrby", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                2, 4, 1, 0, Set.of("write", "timeseries"));
        reg(m, "ts.reduce", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 3, 1, 0, Set.of("read", "timeseries"));

        // ---------- Vector ----------
        reg(m, "vector.add", KeySpec.VECTOR_COLLECTION, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 1, 0, Set.of("write", "vector"));
        reg(m, "vector.search", KeySpec.VECTOR_COLLECTION, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                2, INF, 1, 0, Set.of("read", "vector"));
        reg(m, "vector.del", KeySpec.VECTOR_COLLECTION, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 3, 1, 0, Set.of("write", "vector"));
        reg(m, "vector.len", KeySpec.VECTOR_COLLECTION, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 2, 1, 0, Set.of("read", "vector"));
        reg(m, "vector.list", KeySpec.RESULT_FILTERED, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 0, 1, 0, Set.of("read", "vector"));
        reg(m, "vector.drop", KeySpec.FIRST_ARG, BarrierMode.ALWAYS, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_FREEING, false,
                1, 1, 1, 0, Set.of("write", "vector"));
        reg(m, "vector.checkpoint", KeySpec.KEYLESS, BarrierMode.ALWAYS, TxnMode.DISALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                0, 2, 1, 0, Set.of("admin", "dangerous", "server", "vector"));
        reg(m, "vector.set", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.WRITE_REJECTED_ON_OOM, false,
                3, INF, 1, 0, Set.of("write", "vector"));
        reg(m, "vector.get", KeySpec.FIRST_ARG, BarrierMode.NEVER, TxnMode.ALLOWED_IN_MULTI, WriteBehavior.READ_ONLY, false,
                1, 1, 1, 0, Set.of("read", "vector"));

        REGISTRY = Collections.unmodifiableMap(m);
    }

    private CommandMetadataRegistry() {
    }

    private static void reg(Map<String, CommandMetadata> map,
                            String name,
                            KeySpec keySpec,
                            BarrierMode barrierMode,
                            TxnMode txnMode,
                            WriteBehavior writeBehavior,
                            boolean blocking,
                            int minArgs,
                            int maxArgs,
                            int arityStep,
                            int arityOffset,
                            Set<String> aclCategories) {
        CommandMetadata meta = new CommandMetadata(
                name, keySpec, barrierMode, txnMode, writeBehavior,
                blocking, minArgs, maxArgs, arityStep, arityOffset, aclCategories);
        if (map.put(meta.name(), meta) != null) {
            throw new IllegalStateException("Duplicate CommandMetadata: " + meta.name());
        }
    }

    public static CommandMetadata find(String commandName) {
        if (commandName == null || commandName.isEmpty()) {
            return null;
        }
        CommandMetadata direct = REGISTRY.get(commandName);
        if (direct != null) {
            return direct;
        }
        return REGISTRY.get(commandName.toLowerCase(Locale.ROOT));
    }

    public static Map<String, CommandMetadata> all() {
        return REGISTRY;
    }

    public static Set<String> names() {
        return REGISTRY.keySet();
    }

    /** 快捷路由键提取：命中元数据时按真实键位提取，未知自定义命令安全退回命令名或首参。 */
    public static byte[] routingKey(String commandName, List<byte[]> args) {
        CommandMetadata meta = find(commandName);
        if (meta != null) {
            return meta.routingKey(args);
        }
        if (args != null && !args.isEmpty()) {
            return args.get(0);
        }
        return (commandName == null ? "" : commandName.toLowerCase(Locale.ROOT))
                .getBytes(StandardCharsets.UTF_8);
    }

    /** 快捷全键提取：供 AclPolicy 与 ExecCommand 共用。 */
    public static List<byte[]> extractKeys(String commandName, List<byte[]> args) {
        CommandMetadata meta = find(commandName);
        if (meta != null) {
            return meta.extractKeys(args);
        }
        return (args == null || args.isEmpty()) ? List.of() : List.of(args.get(0));
    }

    /** 快捷屏障判定：未知命令在流水线中保守不放行并发（返回 true 更安全）。 */
    public static boolean requiresBarrier(String commandName, List<byte[]> args) {
        CommandMetadata meta = find(commandName);
        return meta == null || meta.requiresBarrier(args);
    }
}
