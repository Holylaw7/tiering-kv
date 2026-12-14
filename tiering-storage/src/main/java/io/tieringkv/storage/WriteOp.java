package io.tieringkv.storage;

/**
 * 同分片零拷贝批量写操作描述（v6.5.0 Phase 2 + ADR-0396 Wave 10C 所有权标志）：
 * 用于 ShardWorker 连续写批聚合，不克隆 key/value 字节数组，减少热路径堆分配。
 * 当 {@code owned == true} 时，调用方保证不再修改 {@code key}/{@code value}，
 * 底层可安全通过 {@link StorageEngine#putOwned(byte[], byte[], long)} 零拷贝入表。
 */
public record WriteOp(boolean delete, byte[] key, byte[] value, long ttlMillis, boolean owned) {

    public WriteOp(boolean delete, byte[] key, byte[] value, long ttlMillis) {
        this(delete, key, value, ttlMillis, false);
    }

    public static WriteOp put(byte[] key, byte[] value, long ttlMillis) {
        return new WriteOp(false, key, value, ttlMillis, false);
    }

    public static WriteOp put(byte[] key, byte[] value) {
        return new WriteOp(false, key, value, StorageEngine.NO_TTL, false);
    }

    public static WriteOp putOwned(byte[] key, byte[] value, long ttlMillis) {
        return new WriteOp(false, key, value, ttlMillis, true);
    }

    public static WriteOp putOwned(byte[] key, byte[] value) {
        return new WriteOp(false, key, value, StorageEngine.NO_TTL, true);
    }

    public static WriteOp delete(byte[] key) {
        return new WriteOp(true, key, null, StorageEngine.NO_TTL, false);
    }
}
