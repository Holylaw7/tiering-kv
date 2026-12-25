package io.tieringkv.command;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 命令元数据单一事实源（v7.3.3 Wave 2 Step 2.3）：
 * 统一声明每条已注册命令的键提取策略、分片路由键、单连接串行屏障、
 * 事务入队语义、阻塞属性、内存压力写判定、参数个数约束与 ACL 类别。
 *
 * <p>{@code AclPolicy}、{@code WriteCommands}、{@code CommandHandler}、{@code CommandEngine}、
 * {@code ExecCommand} 与 {@code CommandCommand} 均由此表驱动，彻底消除散落多处的
 * 手工白名单、默认 {@code args[0]} 猜测与跨波漂移。</p>
 */
public final class CommandMetadata {

    /** 键提取策略：明确区分真无键、结果集按 ACL 过滤与各类参数键位，杜绝默认 args[0] 误提字面量。 */
    public enum KeySpec {
        /** 真正不涉及键空间的控制/会话/管理/PubSub 命令（命令级 ACL 校验，无键参数）。 */
        KEYLESS,
        /** 全库扫描/跨键聚合读命令（如 SCAN / TS.MRANGE / VECTOR.LIST）：入口校验命令权限，执行期按结果逐键调用 AclPolicy.allowsKey 过滤。 */
        RESULT_FILTERED,
        /** 单键命令：args[0]。 */
        FIRST_ARG,
        /** 子命令前置的单键命令（OBJECT / XGROUP）：args[1]。 */
        SECOND_ARG,
        /** 双键命令（RENAME / LMOVE / RPOPLPUSH）：args[0], args[1]。 */
        FIRST_TWO_ARGS,
        /** 全参均为键（DEL / UNLINK / EXISTS / MGET / WATCH / SINTER* / SUNION* / SDIFF*）。 */
        ALL_ARGS,
        /** 偶数位键值对（MSET / MSETNX）：args[0], args[2], ... */
        PAIR_KEYS,
        /** 除末参 timeout 外均为键（BLPOP / BRPOP）：args[0..n-2]。 */
        ALL_EXCEPT_LAST,
        /** 首参为操作符、后续均为键（BITOP）：args[1..n-1]。 */
        FROM_SECOND_ARG,
        /** XREAD [COUNT n] [BLOCK ms] STREAMS k1..kN id1..idN。 */
        XREAD_STREAMS,
        /** XREADGROUP GROUP <group> <consumer> [COUNT n] [BLOCK ms] [NOACK] STREAMS k1..kN id1..idN（M2-P2-02：跳过 GROUP g c 再定位 STREAMS）。 */
        XREADGROUP_STREAMS,
        /** EVAL / EVALSHA <script|sha> <numkeys> key1..keyN arg... */
        EVAL_NUMKEYS,
        /** 向量索引集合命令（VECTOR.ADD/SEARCH/DEL/LEN）：可选 COLLECTION <name>，默认 "default"。 */
        VECTOR_COLLECTION
    }

    /** 单连接流水线串行屏障策略（M2-P1-07）。 */
    public enum BarrierMode {
        NEVER,
        ALWAYS,
        /** 多键时加串行屏障（DEL / UNLINK / EXISTS 当 args.size() > 1）。 */
        MULTI_KEY
    }

    /** MULTI/EXEC 事务行为分类（M2-P1-04 / M2-P1-06）。 */
    public enum TxnMode {
        /** 事务控制原语：MULTI / EXEC / DISCARD / WATCH / UNWATCH，不入队。 */
        TXN_CONTROL,
        /** 允许入队并在 EXEC 内顺序执行与回滚保护。 */
        ALLOWED_IN_MULTI,
        /** 允许入队，但 EXEC 内按 Redis 语义立即非阻塞返回 nil（BLPOP / BRPOP）。 */
        NON_BLOCKING_IN_MULTI,
        /** 不允许在 MULTI 内入队（如 FLUSHDB/FLUSHALL/AUTH/ACL/CONFIG/HELLO/SUBSCRIBE/BGSAVE/PITR 等无法安全回滚或变更会话/持久化状态的命令）。 */
        DISALLOWED_IN_MULTI
    }

    /** 内存压力下的写行为分类（统一 WriteCommands）。 */
    public enum WriteBehavior {
        READ_ONLY,
        WRITE_REJECTED_ON_OOM,
        WRITE_FREEING
    }

    private static final byte[] DEFAULT_VECTOR_COLLECTION_BYTES =
            "default".getBytes(StandardCharsets.UTF_8);

    private final String name;
    private final byte[] nameBytes;
    private final KeySpec keySpec;
    private final BarrierMode barrierMode;
    private final TxnMode txnMode;
    private final WriteBehavior writeBehavior;
    private final boolean blocking;
    private final int minArgs;
    private final int maxArgs;
    private final int arityStep;
    private final int arityOffset;
    private final Set<String> aclCategories;
    private final String commandInfoFlag;
    private final int commandInfoArity;
    private final int commandInfoFirstKey;
    private final int commandInfoLastKey;
    private final int commandInfoKeyStep;

    CommandMetadata(String name,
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
        this.name = name.toLowerCase(Locale.ROOT);
        this.nameBytes = this.name.getBytes(StandardCharsets.UTF_8);
        this.keySpec = keySpec;
        this.barrierMode = barrierMode;
        this.txnMode = txnMode;
        this.writeBehavior = writeBehavior;
        this.blocking = blocking;
        this.minArgs = minArgs;
        this.maxArgs = maxArgs;
        this.arityStep = arityStep;
        this.arityOffset = arityOffset;
        this.aclCategories = Set.copyOf(aclCategories);
        this.commandInfoFlag = computeCommandInfoFlag(this.aclCategories);
        this.commandInfoArity = (maxArgs == minArgs) ? (minArgs + 1) : -(minArgs + 1);
        int[] keyTuple = computeCommandInfoKeyTuple(keySpec);
        this.commandInfoFirstKey = keyTuple[0];
        this.commandInfoLastKey = keyTuple[1];
        this.commandInfoKeyStep = keyTuple[2];
    }

    public String name() {
        return name;
    }

    public byte[] nameBytes() {
        return nameBytes;
    }

    public KeySpec keySpec() {
        return keySpec;
    }

    public BarrierMode barrierMode() {
        return barrierMode;
    }

    public TxnMode txnMode() {
        return txnMode;
    }

    public WriteBehavior writeBehavior() {
        return writeBehavior;
    }

    public boolean isBlocking() {
        return blocking;
    }

    public int minArgs() {
        return minArgs;
    }

    public int maxArgs() {
        return maxArgs;
    }

    public int arityStep() {
        return arityStep;
    }

    public int arityOffset() {
        return arityOffset;
    }

    public Set<String> aclCategories() {
        return aclCategories;
    }

    public boolean hasAclCategory(String category) {
        return "all".equals(category) || aclCategories.contains(category);
    }

    public boolean isKeylessForEntryAcl() {
        return keySpec == KeySpec.KEYLESS || keySpec == KeySpec.RESULT_FILTERED;
    }

    public boolean isResultKeyFiltered() {
        return keySpec == KeySpec.RESULT_FILTERED;
    }

    public boolean isTxnControl() {
        return txnMode == TxnMode.TXN_CONTROL;
    }

    public boolean isAllowedInMulti() {
        return txnMode == TxnMode.ALLOWED_IN_MULTI || txnMode == TxnMode.NON_BLOCKING_IN_MULTI;
    }

    public boolean isWrite() {
        return writeBehavior != WriteBehavior.READ_ONLY;
    }

    public boolean isRejectedUnderOom() {
        return writeBehavior == WriteBehavior.WRITE_REJECTED_ON_OOM;
    }

    public boolean isFreeingWrite() {
        return writeBehavior == WriteBehavior.WRITE_FREEING;
    }

    public boolean validArity(int argCount) {
        if (argCount < minArgs || argCount > maxArgs) {
            return false;
        }
        if (arityStep > 1) {
            return argCount >= arityOffset && ((argCount - arityOffset) % arityStep == 0);
        }
        return true;
    }

    public boolean requiresBarrier(List<byte[]> args) {
        return switch (barrierMode) {
            case ALWAYS -> true;
            case NEVER -> false;
            case MULTI_KEY -> args != null && args.size() > 1;
        };
    }

    /**
     * 提取命令涉及的全部真实键（供 AclPolicy 鉴权与 ExecCommand 全键回滚快照共用）。
     */
    public List<byte[]> extractKeys(List<byte[]> args) {
        if (args == null || args.isEmpty()) {
            if (keySpec == KeySpec.VECTOR_COLLECTION) {
                return List.of(DEFAULT_VECTOR_COLLECTION_BYTES);
            }
            return List.of();
        }
        return switch (keySpec) {
            case KEYLESS, RESULT_FILTERED -> List.of();
            case FIRST_ARG -> List.of(args.get(0));
            case SECOND_ARG -> args.size() >= 2 ? List.of(args.get(1)) : List.of();
            case FIRST_TWO_ARGS -> args.size() >= 2
                    ? List.of(args.get(0), args.get(1))
                    : List.of(args.get(0));
            case ALL_ARGS -> args;
            case PAIR_KEYS -> {
                List<byte[]> keys = new ArrayList<>((args.size() + 1) >>> 1);
                for (int i = 0; i < args.size(); i += 2) {
                    keys.add(args.get(i));
                }
                yield keys;
            }
            case ALL_EXCEPT_LAST -> args.size() <= 1 ? List.of() : args.subList(0, args.size() - 1);
            case FROM_SECOND_ARG -> args.size() <= 1 ? List.of() : args.subList(1, args.size());
            case XREAD_STREAMS -> extractXReadKeys(args, false);
            case XREADGROUP_STREAMS -> extractXReadKeys(args, true);
            case EVAL_NUMKEYS -> extractEvalKeys(args);
            case VECTOR_COLLECTION -> extractVectorCollectionKey(args);
        };
    }

    /**
     * 计算分片路由键（零多余集合分配）：永远命中真实首键而非子命令/关键字，无键命令回退命令名缓存字节。
     */
    public byte[] routingKey(List<byte[]> args) {
        if (args == null || args.isEmpty()) {
            return nameBytes;
        }
        return switch (keySpec) {
            case KEYLESS, RESULT_FILTERED -> nameBytes;
            case FIRST_ARG, FIRST_TWO_ARGS, ALL_ARGS, PAIR_KEYS -> args.get(0);
            case SECOND_ARG, FROM_SECOND_ARG -> args.size() >= 2 ? args.get(1) : nameBytes;
            case ALL_EXCEPT_LAST -> args.size() > 1 ? args.get(0) : nameBytes;
            case XREAD_STREAMS -> firstStreamReadKey(args, false, nameBytes);
            case XREADGROUP_STREAMS -> firstStreamReadKey(args, true, nameBytes);
            case EVAL_NUMKEYS -> {
                List<byte[]> keys = extractEvalKeys(args);
                yield keys.isEmpty() ? nameBytes : keys.get(0);
            }
            case VECTOR_COLLECTION -> {
                if (args.size() >= 2 && asciiEqualsIgnoreCase(args.get(0), "COLLECTION")) {
                    yield args.get(1);
                }
                yield DEFAULT_VECTOR_COLLECTION_BYTES;
            }
        };
    }

    public String commandInfoFlag() {
        return commandInfoFlag;
    }

    public int commandInfoArity() {
        return commandInfoArity;
    }

    public int commandInfoFirstKey() {
        return commandInfoFirstKey;
    }

    public int commandInfoLastKey() {
        return commandInfoLastKey;
    }

    public int commandInfoKeyStep() {
        return commandInfoKeyStep;
    }

    private static List<byte[]> extractXReadKeys(List<byte[]> args, boolean isReadGroup) {
        int streamsIdx = findStreamsKeywordIndex(args, isReadGroup);
        if (streamsIdx < 0 || streamsIdx + 1 >= args.size()) {
            return List.of();
        }
        int remaining = args.size() - streamsIdx - 1;
        if (remaining >= 2 && (remaining & 1) == 0) {
            return args.subList(streamsIdx + 1, streamsIdx + 1 + (remaining >>> 1));
        }
        return args.subList(streamsIdx + 1, args.size());
    }

    private static byte[] firstStreamReadKey(List<byte[]> args, boolean isReadGroup, byte[] fallback) {
        int streamsIdx = findStreamsKeywordIndex(args, isReadGroup);
        if (streamsIdx >= 0 && streamsIdx + 1 < args.size()) {
            return args.get(streamsIdx + 1);
        }
        return fallback;
    }

    /**
     * 语义感知定位 STREAMS 关键字（M2-P2-02）：
     * XREADGROUP 必须先跳过固定头部 {@code GROUP <group> <consumer>}，再跳过可选 {@code COUNT <n>} /
     * {@code BLOCK <ms>} / {@code NOACK}，防止 group 或 consumer 名恰好为 "streams" 时错位绕过 ACL！
     */
    private static int findStreamsKeywordIndex(List<byte[]> args, boolean isReadGroup) {
        int idx = 0;
        if (isReadGroup) {
            if (args.size() < 4 || !asciiEqualsIgnoreCase(args.get(0), "GROUP")) {
                return -1;
            }
            // 严格跳过 GROUP <group> <consumer>
            idx = 3;
        }
        while (idx < args.size()) {
            byte[] token = args.get(idx);
            if (asciiEqualsIgnoreCase(token, "STREAMS")) {
                return idx;
            }
            if (asciiEqualsIgnoreCase(token, "COUNT") || asciiEqualsIgnoreCase(token, "BLOCK")) {
                idx += 2;
            } else if (isReadGroup && asciiEqualsIgnoreCase(token, "NOACK")) {
                idx += 1;
            } else {
                idx++;
            }
        }
        return -1;
    }

    private static List<byte[]> extractEvalKeys(List<byte[]> args) {
        if (args.size() < 2) {
            return List.of();
        }
        int numKeys;
        try {
            numKeys = Integer.parseInt(new String(args.get(1), StandardCharsets.US_ASCII).trim());
        } catch (NumberFormatException e) {
            return List.of();
        }
        if (numKeys <= 0) {
            return List.of();
        }
        int end = Math.min(args.size(), 2 + numKeys);
        if (end <= 2) {
            return List.of();
        }
        return args.subList(2, end);
    }

    private static List<byte[]> extractVectorCollectionKey(List<byte[]> args) {
        if (args.size() >= 2 && asciiEqualsIgnoreCase(args.get(0), "COLLECTION")) {
            return List.of(args.get(1));
        }
        return List.of(DEFAULT_VECTOR_COLLECTION_BYTES);
    }

    private static boolean asciiEqualsIgnoreCase(byte[] bytes, String ascii) {
        if (bytes == null || bytes.length != ascii.length()) {
            return false;
        }
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xff;
            if (b >= 'a' && b <= 'z') {
                b -= 32;
            }
            char c = ascii.charAt(i);
            if (c >= 'a' && c <= 'z') {
                c = (char) (c - 32);
            }
            if (b != c) {
                return false;
            }
        }
        return true;
    }

    private static String computeCommandInfoFlag(Set<String> cats) {
        if (cats.contains("admin")) {
            return "admin";
        }
        if (cats.contains("read")) {
            return "readonly";
        }
        if (cats.contains("write")) {
            return "write";
        }
        return "fast";
    }

    private static int[] computeCommandInfoKeyTuple(KeySpec spec) {
        return switch (spec) {
            case KEYLESS, RESULT_FILTERED, EVAL_NUMKEYS, VECTOR_COLLECTION -> new int[]{0, 0, 0};
            case FIRST_ARG -> new int[]{1, 1, 1};
            case SECOND_ARG -> new int[]{2, 2, 1};
            case FIRST_TWO_ARGS -> new int[]{1, 2, 1};
            case ALL_ARGS -> new int[]{1, -1, 1};
            case PAIR_KEYS -> new int[]{1, -1, 2};
            case ALL_EXCEPT_LAST -> new int[]{1, -2, 1};
            case FROM_SECOND_ARG -> new int[]{2, -1, 1};
            case XREAD_STREAMS, XREADGROUP_STREAMS -> new int[]{0, 0, 0};
        };
    }
}
