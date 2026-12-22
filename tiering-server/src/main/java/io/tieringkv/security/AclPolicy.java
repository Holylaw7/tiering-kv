package io.tieringkv.security;

import io.tieringkv.util.GlobMatcher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RESP 访问控制策略（ACL，ADR-0404 B2-P1-4 / B2-P1-5）：
 * <ul>
 *   <li>严格按规则出现顺序求值（后匹配规则覆盖前序规则，{@code +@all}/{@code -@all} 重置基线）；</li>
 *   <li>默认免密 {@code default} 用户走单布尔 {@code unrestrictedAllowAll} O(1) 零分配快路径；</li>
 *   <li>完备多键提取（含 {@code rename}/{@code watch}/{@code xread}/{@code xreadgroup}）与二进制安全线性时间 Glob。</li>
 * </ul>
 */
public final class AclPolicy {

    public static final String DEFAULT_USER = "default";

    private static final Set<String> CATEGORIES = Set.of(
            "generic", "string", "list", "set", "zset", "hash",
            "stream", "pubsub", "transaction", "connection", "server",
            "scripting", "json", "timeseries", "vector", "bit", "geo",
            "read", "write", "admin", "dangerous");

    private static final Set<String> PUBLIC_PRE_AUTH = Set.of(
            "auth", "hello", "quit", "reset");

    private static final Set<String> PUBSUB_COMMANDS = Set.of(
            "publish", "subscribe", "unsubscribe", "psubscribe", "punsubscribe");

    private static final Set<String> ADMIN_COMMANDS = Set.of(
            "acl", "config", "client", "command", "info", "slowlog",
            "bgsave", "lastsave", "snapshot.verify", "pitr.window", "pitr.plan",
            "cluster.tso", "cluster.pitr.flush",
            "flushdb", "flushall", "shutdown",
            "script", "eval", "evalsha", "vector.checkpoint");

    private static final Set<String> DANGEROUS_COMMANDS = Set.of(
            "acl", "config", "client", "flushdb", "flushall",
            "shutdown", "script", "eval", "evalsha", "keys");

    private static final Set<String> CONNECTION_COMMANDS = Set.of(
            "auth", "hello", "ping", "echo", "quit", "reset", "client", "select");

    private static final Set<String> TRANSACTION_COMMANDS = Set.of(
            "multi", "exec", "discard", "watch", "unwatch");

    private static final Set<String> KEYLESS_COMMANDS = Set.of(
            "ping", "echo", "auth", "hello", "quit", "reset", "select",
            "info", "dbsize", "flushdb", "flushall", "scan", "keys",
            "config", "client", "command", "acl", "slowlog",
            "bgsave", "lastsave", "snapshot.verify", "pitr.window", "pitr.plan",
            "cluster.tso", "cluster.pitr.flush", "script",
            "eval", "evalsha", "multi", "exec", "discard", "unwatch",
            "publish", "subscribe", "unsubscribe", "psubscribe", "punsubscribe",
            "ts.mrange", "vector.list", "vector.checkpoint");

    private static final Set<String> MULTI_KEY_ALL = Set.of(
            "del", "unlink", "exists", "mget", "watch",
            "sinter", "sunion", "sdiff",
            "sinterstore", "sunionstore", "sdiffstore");

    private static final Set<String> PAIR_KEY_COMMANDS = Set.of(
            "mset", "msetnx");

    private static final Set<String> READONLY_COMMANDS = Set.of(
            "ping", "echo", "select", "get", "exists", "strlen", "getrange", "ttl", "pttl",
            "mget", "dbsize", "scan", "type", "keys", "info", "command", "hello", "auth",
            "hget", "hexists", "hlen", "hkeys", "hvals", "hgetall", "hmget", "hscan",
            "llen", "lrange", "lindex",
            "scard", "smembers", "sismember", "sscan", "srandmember", "sinter", "sunion", "sdiff",
            "zscore", "zrange", "zrevrange", "zcard", "zrangebyscore", "zcount",
            "zrank", "zrevrank", "zrangebylex", "zlexcount", "zscan",
            "xlen", "xrange", "xread", "xpending",
            "getbit", "bitcount", "bitpos",
            "geopos", "geodist", "geohash", "geosearch", "georadius", "georadiusbymember",
            "object", "json.get", "json.type", "json.arrlen", "json.objkeys", "json.objlen",
            "json.strlen", "ts.get", "ts.len", "ts.range", "ts.mrange", "ts.reduce",
            "vector.search", "vector.len", "vector.list", "vector.get");

    private final ConcurrentHashMap<String, UserRule> users = new ConcurrentHashMap<>();
    private final Object mutationLock = new Object();

    public AclPolicy() {
        users.put(DEFAULT_USER, UserRule.defaultPasswordless());
    }

    public boolean requiresAuthForAnonymous() {
        UserRule def = users.get(DEFAULT_USER);
        return def == null || !def.enabled() || !def.nopass();
    }

    /** 配置兼容 requirepass：非空时取消 default 的 nopass 并启用强口令校验。 */
    public void configureRequirePass(String password) {
        synchronized (mutationLock) {
            UserRule current = users.getOrDefault(DEFAULT_USER, UserRule.defaultPasswordless());
            if (password == null || password.isBlank()) {
                users.put(DEFAULT_USER, current.withNopass(true, Set.of()));
            } else {
                users.put(DEFAULT_USER, current.withNopass(false, Set.of(sha256Hex(password))));
            }
        }
    }

    /** 校验用户名/密码，防时序侧信道。 */
    public boolean authenticate(String username, String password) {
        if (username == null || username.isBlank() || password == null) {
            return false;
        }
        UserRule user = users.get(username);
        if (user == null || !user.enabled()) {
            return false;
        }
        if (user.nopass()) {
            return true;
        }
        byte[] candidate = sha256Hex(password).getBytes(StandardCharsets.US_ASCII);
        for (String expected : user.passwordHashes()) {
            if (MessageDigest.isEqual(candidate, expected.getBytes(StandardCharsets.US_ASCII))) {
                return true;
            }
        }
        return false;
    }

    /** 供 SCAN 过滤无权键：检查指定用户（null 按 default 语义）是否可访问目标键。 */
    public boolean allowsKey(String authenticatedUser, byte[] key) {
        UserRule user;
        if (authenticatedUser == null || authenticatedUser.isBlank()) {
            user = users.get(DEFAULT_USER);
            if (user == null || !user.enabled() || !user.nopass()) {
                return false;
            }
        } else {
            user = users.get(authenticatedUser);
            if (user == null || !user.enabled()) {
                return false;
            }
        }
        return user.allowsKey(key);
    }

    /** 返回 null 表示允许；否则返回 RESP 标准错误文本（不含前导 '-'）。 */
    public String authorize(String authenticatedUser, String commandName, List<byte[]> args) {
        String cmd = commandName == null ? "" : commandName.toLowerCase(Locale.ROOT);
        if (authenticatedUser == null || authenticatedUser.isBlank()) {
            if (!requiresAuthForAnonymous()) {
                return checkUserPermissions(users.get(DEFAULT_USER), cmd, args);
            }
            if (PUBLIC_PRE_AUTH.contains(cmd)) {
                return null;
            }
            return "NOAUTH Authentication required.";
        }
        UserRule user = users.get(authenticatedUser);
        if (user == null || !user.enabled()) {
            return "NOAUTH Authentication required.";
        }
        return checkUserPermissions(user, cmd, args);
    }

    /**
     * 单键热命令零集合分配鉴权（Wave 11C / ADR-0401 + ADR-0404）：
     * 默认免密全权用户仅做单布尔 {@code unrestrictedAllowAll} 检查，零额外分配。
     */
    public String authorizeSingleKey(String authenticatedUser, String lowerCmd, byte[] key) {
        UserRule user;
        if (authenticatedUser == null || authenticatedUser.isBlank()) {
            UserRule def = users.get(DEFAULT_USER);
            if (def == null || !def.enabled() || !def.nopass()) {
                return PUBLIC_PRE_AUTH.contains(lowerCmd) ? null : "NOAUTH Authentication required.";
            }
            if (def.unrestrictedAllowAll()) {
                return null;
            }
            user = def;
        } else {
            user = users.get(authenticatedUser);
            if (user == null || !user.enabled()) {
                return "NOAUTH Authentication required.";
            }
            if (user.unrestrictedAllowAll()) {
                return null;
            }
        }
        if (!PUBLIC_PRE_AUTH.contains(lowerCmd) && !user.allowsCommand(lowerCmd)) {
            return "NOPERM this user has no permissions to run the '" + lowerCmd + "' command";
        }
        if (!user.allKeys() && !KEYLESS_COMMANDS.contains(lowerCmd) && key != null && !user.allowsKey(key)) {
            return "NOPERM this user has no permissions to access one of the keys used as arguments";
        }
        return null;
    }

    /**
     * 键值对批量命令（如 MSET）零集合分配鉴权（Wave 11C / ADR-0401 + ADR-0404）。
     */
    public String authorizeKeyPairs(String authenticatedUser, String lowerCmd, byte[][] kvPairs) {
        UserRule user;
        if (authenticatedUser == null || authenticatedUser.isBlank()) {
            UserRule def = users.get(DEFAULT_USER);
            if (def == null || !def.enabled() || !def.nopass()) {
                return PUBLIC_PRE_AUTH.contains(lowerCmd) ? null : "NOAUTH Authentication required.";
            }
            if (def.unrestrictedAllowAll()) {
                return null;
            }
            user = def;
        } else {
            user = users.get(authenticatedUser);
            if (user == null || !user.enabled()) {
                return "NOAUTH Authentication required.";
            }
            if (user.unrestrictedAllowAll()) {
                return null;
            }
        }
        if (!PUBLIC_PRE_AUTH.contains(lowerCmd) && !user.allowsCommand(lowerCmd)) {
            return "NOPERM this user has no permissions to run the '" + lowerCmd + "' command";
        }
        if (!user.allKeys() && !KEYLESS_COMMANDS.contains(lowerCmd) && kvPairs != null) {
            for (int i = 0; i < kvPairs.length; i += 2) {
                if (!user.allowsKey(kvPairs[i])) {
                    return "NOPERM this user has no permissions to access one of the keys used as arguments";
                }
            }
        }
        return null;
    }

    private String checkUserPermissions(UserRule user, String cmd, List<byte[]> args) {
        if (user == null || !user.enabled()) {
            return "NOPERM user is disabled or missing";
        }
        if (user.unrestrictedAllowAll()) {
            return null;
        }
        if (!PUBLIC_PRE_AUTH.contains(cmd) && !user.allowsCommand(cmd)) {
            return "NOPERM this user has no permissions to run the '" + cmd + "' command";
        }
        if (!user.allKeys() && !KEYLESS_COMMANDS.contains(cmd)) {
            for (byte[] key : extractKeys(cmd, args)) {
                if (!user.allowsKey(key)) {
                    return "NOPERM this user has no permissions to access one of the keys used as arguments";
                }
            }
        }
        return null;
    }

    /** 应用 ACL SETUSER 规则，语义失败抛 IllegalArgumentException。 */
    public void setUser(String username, List<String> rules) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("ERR invalid username");
        }
        synchronized (mutationLock) {
            UserRule existing = users.get(username);
            MutableRule builder = existing == null
                    ? MutableRule.emptyDisabled()
                    : existing.toMutable();
            for (String rawRule : rules) {
                applyRule(builder, rawRule);
            }
            users.put(username, builder.freeze());
        }
    }

    public long deleteUsers(List<String> usernames) {
        synchronized (mutationLock) {
            for (String name : usernames) {
                if (DEFAULT_USER.equals(name)) {
                    throw new IllegalArgumentException("ERR The 'default' user cannot be removed");
                }
            }
            long removed = 0;
            for (String name : usernames) {
                if (users.remove(name) != null) {
                    removed++;
                }
            }
            return removed;
        }
    }

    public List<String> usernames() {
        List<String> names = new ArrayList<>(users.keySet());
        Collections.sort(names);
        return names;
    }

    public List<String> listDescriptions() {
        List<String> out = new ArrayList<>();
        for (String name : usernames()) {
            UserRule user = users.get(name);
            if (user != null) {
                out.add("user " + name + " " + user.formatLine());
            }
        }
        return out;
    }

    public List<String> userSummary(String username) {
        UserRule user = users.get(username);
        return user == null ? null : user.formatTokens();
    }

    public boolean hasUser(String username) {
        return users.containsKey(username);
    }

    public Set<String> categories() {
        return CATEGORIES;
    }

    public List<String> commandsInCategory(String category, List<String> allCommandNames) {
        String cat = category.toLowerCase(Locale.ROOT);
        List<String> matched = new ArrayList<>();
        for (String name : allCommandNames) {
            if (matchesCategory(name.toLowerCase(Locale.ROOT), cat)) {
                matched.add(name);
            }
        }
        Collections.sort(matched);
        return matched;
    }

    private static void applyRule(MutableRule m, String rule) {
        if (rule == null || rule.isEmpty()) {
            throw new IllegalArgumentException("ERR Empty ACL rule");
        }
        String lower = rule.toLowerCase(Locale.ROOT);
        switch (lower) {
            case "on" -> m.enabled = true;
            case "off" -> m.enabled = false;
            case "nopass" -> {
                m.nopass = true;
                m.passwordHashes.clear();
            }
            case "resetpass" -> {
                m.nopass = false;
                m.passwordHashes.clear();
            }
            case "allkeys", "~*" -> {
                m.allKeys = true;
                m.keyPatterns.clear();
            }
            case "resetkeys" -> {
                m.allKeys = false;
                m.keyPatterns.clear();
            }
            case "allcommands", "+@all" -> {
                m.allCommands = true;
                m.commandRules.clear();
            }
            case "nocommands", "-@all" -> {
                m.allCommands = false;
                m.commandRules.clear();
            }
            case "&*", "resetchannels" -> {
                // 频道权限兼容占位
            }
            case "reset" -> m.reset();
            default -> applyPrefixRule(m, rule, lower);
        }
    }

    private static void applyPrefixRule(MutableRule m, String rule, String lower) {
        if (rule.startsWith(">")) {
            if (rule.length() < 2) {
                throw new IllegalArgumentException("ERR Password cannot be empty");
            }
            m.nopass = false;
            m.passwordHashes.add(sha256Hex(rule.substring(1)));
            return;
        }
        if (rule.startsWith("<")) {
            String hash = sha256Hex(rule.substring(1));
            m.passwordHashes.remove(hash);
            return;
        }
        if (rule.startsWith("#")) {
            String hex = rule.substring(1).toLowerCase(Locale.ROOT);
            if (!hex.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("ERR Invalid SHA-256 hash");
            }
            m.nopass = false;
            m.passwordHashes.add(hex);
            return;
        }
        if (rule.startsWith("~")) {
            String pat = rule.substring(1);
            if (pat.isEmpty()) {
                throw new IllegalArgumentException("ERR Empty key pattern");
            }
            if ("*".equals(pat)) {
                m.allKeys = true;
                m.keyPatterns.clear();
            } else if (!m.allKeys) {
                m.keyPatterns.add(pat);
            }
            return;
        }
        if (lower.startsWith("+@")) {
            String cat = lower.substring(2);
            if (!CATEGORIES.contains(cat)) {
                throw new IllegalArgumentException("ERR Unknown ACL category '" + cat + "'");
            }
            m.commandRules.add(new CommandRule(RuleKind.CATEGORY, cat, true));
            return;
        }
        if (lower.startsWith("-@")) {
            String cat = lower.substring(2);
            if (!CATEGORIES.contains(cat)) {
                throw new IllegalArgumentException("ERR Unknown ACL category '" + cat + "'");
            }
            m.commandRules.add(new CommandRule(RuleKind.CATEGORY, cat, false));
            return;
        }
        if (lower.startsWith("+") && lower.length() > 1) {
            String cmd = lower.substring(1);
            m.commandRules.add(new CommandRule(RuleKind.COMMAND, cmd, true));
            return;
        }
        if (lower.startsWith("-") && lower.length() > 1) {
            String cmd = lower.substring(1);
            m.commandRules.add(new CommandRule(RuleKind.COMMAND, cmd, false));
            return;
        }
        throw new IllegalArgumentException("ERR Syntax error in ACL SETUSER modifier '" + rule + "'");
    }

    static boolean matchesCategory(String cmd, String category) {
        return switch (category) {
            case "all" -> true;
            case "read" -> READONLY_COMMANDS.contains(cmd);
            case "write" -> !READONLY_COMMANDS.contains(cmd)
                    && !ADMIN_COMMANDS.contains(cmd)
                    && !TRANSACTION_COMMANDS.contains(cmd)
                    && !CONNECTION_COMMANDS.contains(cmd)
                    && !PUBSUB_COMMANDS.contains(cmd);
            case "admin" -> ADMIN_COMMANDS.contains(cmd);
            case "dangerous" -> DANGEROUS_COMMANDS.contains(cmd);
            case "connection" -> CONNECTION_COMMANDS.contains(cmd);
            case "transaction" -> TRANSACTION_COMMANDS.contains(cmd);
            case "pubsub" -> PUBSUB_COMMANDS.contains(cmd);
            case "scripting" -> Set.of("script", "eval", "evalsha").contains(cmd);
            case "json" -> cmd.startsWith("json.");
            case "timeseries" -> cmd.startsWith("ts.");
            case "vector" -> cmd.startsWith("vector.");
            case "hash" -> cmd.startsWith("h") && !"hello".equals(cmd);
            case "list" -> Set.of("lpush", "rpush", "lpop", "rpop", "llen", "lrange",
                    "lindex", "lset", "lrem", "ltrim", "linsert", "lmove", "rpoplpush", "blpop", "brpop").contains(cmd);
            case "set" -> Set.of("sadd", "srem", "sismember", "scard", "smembers", "spop",
                    "srandmember", "sscan", "sinter", "sunion", "sdiff",
                    "sinterstore", "sunionstore", "sdiffstore").contains(cmd);
            case "zset" -> cmd.startsWith("z");
            case "stream" -> cmd.startsWith("x");
            case "bit" -> Set.of("setbit", "getbit", "bitcount", "bitpos", "bitop").contains(cmd);
            case "geo" -> cmd.startsWith("geo");
            case "server" -> ADMIN_COMMANDS.contains(cmd) || Set.of("dbsize", "save").contains(cmd);
            case "generic" -> Set.of("del", "unlink", "rename", "exists", "expire", "pexpire",
                    "expireat", "pexpireat", "persist", "ttl", "pttl", "type", "scan", "keys", "object").contains(cmd);
            case "string" -> Set.of("set", "get", "incr", "decr", "incrby", "decrby", "incrbyfloat", "append",
                    "strlen", "getset", "setnx", "setex", "psetex", "getdel", "getrange", "setrange",
                    "mget", "mset", "msetnx").contains(cmd);
            default -> false;
        };
    }

    private static List<byte[]> extractKeys(String cmd, List<byte[]> args) {
        if (args == null || args.isEmpty()) {
            return List.of();
        }
        if (MULTI_KEY_ALL.contains(cmd)) {
            return args;
        }
        if (PAIR_KEY_COMMANDS.contains(cmd)) {
            List<byte[]> keys = new ArrayList<>((args.size() + 1) / 2);
            for (int i = 0; i < args.size(); i += 2) {
                keys.add(args.get(i));
            }
            return keys;
        }
        if ("blpop".equals(cmd) || "brpop".equals(cmd)) {
            return args.size() <= 1 ? List.of() : args.subList(0, args.size() - 1);
        }
        if ("rename".equals(cmd) || "lmove".equals(cmd) || "rpoplpush".equals(cmd)) {
            return args.size() >= 2 ? List.of(args.get(0), args.get(1)) : List.of(args.get(0));
        }
        if ("bitop".equals(cmd)) {
            return args.size() <= 1 ? List.of() : args.subList(1, args.size());
        }
        if ("geosearch".equals(cmd)) {
            return List.of(args.get(0));
        }
        if ("xread".equals(cmd) || "xreadgroup".equals(cmd)) {
            return extractStreamReadKeys(args);
        }
        if ("eval".equals(cmd) || "evalsha".equals(cmd)) {
            return List.of();
        }
        return List.of(args.get(0));
    }

    private static List<byte[]> extractStreamReadKeys(List<byte[]> args) {
        int streamsIdx = -1;
        for (int i = 0; i < args.size(); i++) {
            if ("streams".equalsIgnoreCase(new String(args.get(i), StandardCharsets.US_ASCII))) {
                streamsIdx = i;
                break;
            }
        }
        if (streamsIdx < 0 || streamsIdx + 1 >= args.size()) {
            return List.of();
        }
        int remaining = args.size() - streamsIdx - 1;
        if (remaining >= 2 && (remaining & 1) == 0) {
            return args.subList(streamsIdx + 1, streamsIdx + 1 + (remaining / 2));
        }
        return args.subList(streamsIdx + 1, args.size());
    }

    static boolean globMatches(String pattern, byte[] keyBytes) {
        return GlobMatcher.matches(pattern, keyBytes);
    }

    static String sha256Hex(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private enum RuleKind {
        CATEGORY,
        COMMAND
    }

    private record CommandRule(RuleKind kind, String target, boolean allow) {
        String format() {
            String sign = allow ? "+" : "-";
            return kind == RuleKind.CATEGORY ? sign + "@" + target : sign + target;
        }
    }

    private record UserRule(
            boolean enabled,
            boolean nopass,
            Set<String> passwordHashes,
            boolean allKeys,
            Set<String> keyPatterns,
            List<GlobMatcher.Compiled> keyMatchers,
            boolean allCommands,
            List<CommandRule> commandRules,
            boolean unrestrictedAllowAll) {

        static UserRule defaultPasswordless() {
            return new UserRule(true, true, Set.of(), true, Set.of(), List.of(),
                    true, List.of(), true);
        }

        UserRule withNopass(boolean nextNopass, Set<String> nextHashes) {
            return new UserRule(enabled, nextNopass, Set.copyOf(nextHashes),
                    allKeys, keyPatterns, keyMatchers, allCommands, commandRules,
                    enabled && allCommands && commandRules.isEmpty() && allKeys);
        }

        MutableRule toMutable() {
            MutableRule m = new MutableRule();
            m.enabled = enabled;
            m.nopass = nopass;
            m.passwordHashes.addAll(passwordHashes);
            m.allKeys = allKeys;
            m.keyPatterns.addAll(keyPatterns);
            m.allCommands = allCommands;
            m.commandRules.addAll(commandRules);
            return m;
        }

        boolean allowsCommand(String cmd) {
            boolean allowed = allCommands;
            for (int i = 0; i < commandRules.size(); i++) {
                CommandRule rule = commandRules.get(i);
                if (rule.kind() == RuleKind.COMMAND) {
                    if (rule.target().equals(cmd)) {
                        allowed = rule.allow();
                    }
                } else if (matchesCategory(cmd, rule.target())) {
                    allowed = rule.allow();
                }
            }
            return allowed;
        }

        boolean allowsKey(byte[] key) {
            if (allKeys) {
                return true;
            }
            if (key == null) {
                return false;
            }
            for (int i = 0; i < keyMatchers.size(); i++) {
                if (keyMatchers.get(i).matches(key)) {
                    return true;
                }
            }
            return false;
        }

        List<String> formatTokens() {
            List<String> tokens = new ArrayList<>();
            tokens.add(enabled ? "on" : "off");
            if (nopass) {
                tokens.add("nopass");
            } else {
                for (String hash : passwordHashes) {
                    tokens.add("#" + hash);
                }
            }
            if (allKeys) {
                tokens.add("~*");
            } else {
                for (String p : keyPatterns) {
                    tokens.add("~" + p);
                }
            }
            tokens.add("&*");
            tokens.add(formatCommandsToken());
            return tokens;
        }

        String formatLine() {
            return String.join(" ", formatTokens());
        }

        private String formatCommandsToken() {
            if (allCommands && commandRules.isEmpty()) {
                return "+@all";
            }
            List<String> parts = new ArrayList<>(1 + commandRules.size());
            parts.add(allCommands ? "+@all" : "-@all");
            for (CommandRule rule : commandRules) {
                parts.add(rule.format());
            }
            return String.join(" ", parts);
        }
    }

    private static final class MutableRule {
        boolean enabled;
        boolean nopass;
        final Set<String> passwordHashes = new LinkedHashSet<>();
        boolean allKeys;
        final Set<String> keyPatterns = new LinkedHashSet<>();
        boolean allCommands;
        final List<CommandRule> commandRules = new ArrayList<>();

        static MutableRule emptyDisabled() {
            return new MutableRule();
        }

        void reset() {
            enabled = false;
            nopass = false;
            passwordHashes.clear();
            allKeys = false;
            keyPatterns.clear();
            allCommands = false;
            commandRules.clear();
        }

        UserRule freeze() {
            List<GlobMatcher.Compiled> matchers = new ArrayList<>(keyPatterns.size());
            for (String p : keyPatterns) {
                matchers.add(GlobMatcher.compile(p));
            }
            List<CommandRule> frozenRules = List.copyOf(commandRules);
            boolean unrestricted = enabled && allCommands && frozenRules.isEmpty() && allKeys;
            return new UserRule(enabled, nopass, Set.copyOf(passwordHashes),
                    allKeys, Set.copyOf(keyPatterns), List.copyOf(matchers),
                    allCommands, frozenRules, unrestricted);
        }
    }
}
