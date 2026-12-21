package io.tieringkv.storage;

import java.util.function.UnaryOperator;

/**
 * 原子字符串操作（ADR-0269）：单键 read-modify-write 与 TTL 查询/
 * 修改。实现层（MemTable）在段写锁内完成；装饰器（WAL）以 WAL-first
 * 语义委托。不支持原子语义的引擎回退到 get/put（文档标注）。
 */
public interface AtomicStringOps {

    /** 原子自增/自减，返回新值；非整数或溢出抛 NumberFormatException /
     * ArithmeticException。 */
    long increment(byte[] key, long delta);

    /** 原子追加，返回新长度；保留 TTL。 */
    int append(byte[] key, byte[] value);

    /** 原子 SET 并返回旧值；清除 TTL（Redis GETSET 语义）。 */
    byte[] getSet(byte[] key, byte[] value);

    /** 原子替换并返回旧值；保留 TTL（INCR/APPEND 内部路径）。 */
    byte[] getAndSetPreservingTtl(byte[] key, byte[] value);

    /** 原子 GETDEL：返回旧值并删除。 */
    byte[] getDelete(byte[] key);

    /** 原子 SETNX：仅当 key 不存在时写入，返回是否写入。 */
    boolean putIfAbsent(byte[] key, byte[] value);

    /** TTL 剩余毫秒：-2 不存在 / -1 无 TTL / ≥0 剩余。 */
    long ttlMillis(byte[] key);

    /** 移除 TTL，返回是否移除。 */
    boolean persist(byte[] key);

    /** 设置绝对过期时间（毫秒），返回是否设置。 */
    boolean expireAt(byte[] key, long expireAtMillis);

    /** 原子更新：段锁内读旧值 -> 转换 -> 写新值（保留 TTL）；
     * transform 返回 null 表示删除。返回新值或 null。 */
    byte[] update(byte[] key, UnaryOperator<byte[]> transform);

    /** 条件写语义（ADR-0404 B2-P1-10）：SET [NX|XX] 原子判定。 */
    enum SetCondition {
        ALWAYS,
        IF_ABSENT,
        IF_PRESENT
    }

    /** 条件写结果：{@code applied} 表示是否生效写入/删除；{@code previousValue} 为写前旧原始字节（缺失为 null）。 */
    record SetResult(boolean applied, byte[] previousValue) {
    }

    /** 特殊 TTL 哨兵：保留键原有剩余 TTL（SET KEEPTTL）。 */
    long KEEP_TTL = -2L;

    /** 条件写要求旧值为 STRING 类型但实际为复合类型时抛出（绝不修改目标键）。 */
    final class WrongValueTypeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public WrongValueTypeException() {
            super("WRONGTYPE Operation against a key holding the wrong kind of value");
        }
    }

    /**
     * 单 L3(keyLock) 原子条件写（SET [NX|XX] [EX|PX|EXAT|PXAT|KEEPTTL] [GET]）：
     * 当 {@code requireStringPrevious} 为 {@code true} 且旧值存在但非 STRING 类型时抛出
     * {@link WrongValueTypeException} 且绝不修改键。
     */
    default SetResult setConditional(byte[] key,
                                     byte[] value,
                                     long ttlMillis,
                                     SetCondition condition,
                                     boolean requireStringPrevious) {
        throw new UnsupportedOperationException(
                getClass().getName() + " does not support setConditional");
    }

    /**
     * 原子重命名（RENAME oldKey newKey）：跨分片严格按统一键条带升序加锁防死锁，
     * 无损保留原始值（含类型头/转义字符串）与剩余 TTL；若源键不存在返回 {@code false}。
     */
    default boolean rename(byte[] oldKey, byte[] newKey) {
        throw new UnsupportedOperationException(
                getClass().getName() + " does not support rename");
    }

    /** 键版本（WATCH 守卫）：缺失/不支持返回 0。 */
    default long versionOf(byte[] key) {
        return 0;
    }
}
