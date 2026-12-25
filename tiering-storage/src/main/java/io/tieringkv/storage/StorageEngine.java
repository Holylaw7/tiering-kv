package io.tieringkv.storage;

import io.tieringkv.storage.memory.BatchWriteRequest;
import io.tieringkv.storage.memory.Mutation;
import io.tieringkv.storage.memory.RawMutation;

import java.util.ArrayList;
import java.util.List;

/**
 * 存储引擎 SPI（ADR-0002 / ADR-0007）。
 * Command 层只依赖此接口，禁止依赖具体实现。
 */
public interface StorageEngine {

    /** 永不过期标记（内部 TTL 用毫秒）。 */
    long NO_TTL = -1L;

    void put(byte[] key, byte[] value);

    void put(byte[] key, byte[] value, long ttlMillis);

    /**
     * 所有权转移写入（ADR-0396 Wave 10C）：调用方保证不再修改 {@code key}/{@code value} 数组时，
     * 允许底层 {@code MemTable} 跳过二次防御拷贝；默认回退到 {@link #put(byte[], byte[], long)}。
     */
    default void putOwned(byte[] key, byte[] value, long ttlMillis) {
        put(key, value, ttlMillis);
    }

    byte[] get(byte[] key);

    /**
     * 冷读零拷贝直读 / 热读映射融合 SPI（Wave 11C / ADR-0401）：
     * <ul>
     *   <li>热层命中时调用 {@code hotMapper.apply(hotValue)}，100% 保持热缓存/热度统计语义；</li>
     *   <li>冷层命中时在 {@code BlockCache} 悲观读锁保护期内调用 {@code coldCopier.copyLiveValue(src, off, len)}
     *       同步拷出至独立响应缓冲，消除 {@code KeyValueEntry}/{@code targetKey.clone()}/中间堆值数组拷贝；</li>
     *   <li>未命中、已删除或已过期统一返回 {@code notFound}。</li>
     * </ul>
     */
    default <R> R readColdDirectOrHot(byte[] key,
                                      java.util.function.Function<byte[], R> hotMapper,
                                      ColdValueCopier<R> coldCopier,
                                      R notFound) {
        byte[] value = get(key);
        return value == null ? notFound : hotMapper.apply(value);
    }

    /**
     * 非阻塞纯内存 / {@code BlockCache} 命中直读探测（Wave 11C Round 2 JFR 调优）：
     * 命中热层、冷层 {@code pending} 或冷层 {@code BlockCache} 时直接返回映射结果；未命中任何键返回 {@code notFound}；
     * 若冷层需触发磁盘 I/O，立即返回 {@code io.tieringkv.storage.cold.ColdStorageEngine#NEEDS_ASYNC_IO}，绝不阻塞网络事件循环。
     */
    default Object tryReadCachedDirectOrHot(byte[] key,
                                            java.util.function.Function<byte[], ?> hotMapper,
                                            ColdValueCopier<?> coldCopier,
                                            Object notFound) {
        byte[] value = get(key);
        return value == null ? notFound : hotMapper.apply(value);
    }

    /**
     * 是否支持真正非阻塞异步点查（Wave 11A / ADR-0399）：
     * 仅分布式网关 {@code CoordinatorStorageEngine} 按需开启，单机存储引擎保持 {@code false}。
     */
    default boolean supportsAsyncGet() {
        return false;
    }

    /**
     * 非阻塞异步点查（Wave 11A / ADR-0399）：返回原始字节值（含空串 {@code byte[0]}）或 {@code null}；
     * 默认回退同步 {@link #get(byte[])}。
     */
    default java.util.concurrent.CompletableFuture<byte[]> getAsync(byte[] key) {
        return java.util.concurrent.CompletableFuture.completedFuture(get(key));
    }

    /**
     * 回调式零 Future 异步点查（Wave 11A Round 2 JFR 调优）：
     * 免除每请求中间 {@link java.util.concurrent.CompletableFuture} 分配，默认委托 {@link #getAsync(byte[])}。
     */
    default void getAsync(byte[] key, java.util.function.BiConsumer<byte[], Throwable> callback) {
        java.util.concurrent.CompletableFuture<byte[]> future = getAsync(key);
        if (future == null) {
            callback.accept(null, null);
            return;
        }
        future.whenComplete(callback);
    }

    boolean delete(byte[] key);

    /**
     * 物理移除（GC/回滚专用）：不产生 tombstone，立即回收内存。
     * 默认回退到 delete；MemTable 覆盖为段内物理删除。
     */
    default boolean removePhysical(byte[] key) {
        return delete(key);
    }

    /** 批量物理移除（ADR-0078）：默认逐条，MemTable 覆盖为分段单锁批量。 */
    default long removeAll(java.util.List<byte[]> keys) {
        long removed = 0;
        for (byte[] key : keys) {
            if (removePhysical(key)) {
                removed++;
            }
        }
        return removed;
    }

    /** 清空全部数据（FLUSHDB/FLUSHALL）：默认快照遍历 + 物理移除。 */
    default void clear() {
        java.util.List<byte[]> keys = new ArrayList<>();
        try (StorageIterator iterator = iterator()) {
            while (iterator.hasNext()) {
                keys.add(iterator.next().key());
            }
        }
        removeAll(keys);
    }

    boolean exists(byte[] key);

    StorageIterator iterator();

    /** 存活 entry 数量（不含 tombstone；过期但未清扫的键仍计数，与 Redis 语义一致）。 */
    long size();

    /** 键在当前存储层是否存在未清理的删除墓碑或已过期条目（防止分层回退复活旧值）。 */
    default boolean hasTombstone(byte[] key) {
        return false;
    }

    /** 键版本（ADR-0328，TD-018）：热缓存新鲜度校验；
     *  默认 0 = 无版本语义（缓存回退 TTL 兜底）。 */
    default long versionOf(byte[] key) {
        return 0;
    }

    /**
     * WATCH 专用防 ABA 版本令牌（v7.3.3 M2-P1-05）：
     * 区分从未存在（0）、存活（+version）、已删/过期墓碑（-version）与 clear 纪元，
     * 避免缺失键经 SET+DEL 或 FLUSHDB 后回落 0 导致 EXEC 误提交。
     */
    default long watchTokenOf(byte[] key) {
        return versionOf(key);
    }

    /**
     * 无锁分段写 Epoch（ADR-0396 Wave 10C）：供 {@code HotKeyReadCache} 无锁校验新鲜度；
     * 返回非 0 表示底层保证该键所在分段任意写/删/过期/清空均严格递增此值；返回 0 表示不支持并回落 {@link #versionOf}。
     */
    default long writeEpochOf(byte[] key) {
        return 0L;
    }

    /** 批量应用（ADR-0048）：默认逐条实现，MemTable 覆盖为分段单锁优化。 */
    default int applyBatch(BatchWriteRequest request) {
        for (Mutation mutation : request.mutations()) {
            if (mutation.type() == Mutation.Type.PUT) {
                put(mutation.key(), mutation.value(), mutation.ttlMillis());
            } else {
                delete(mutation.key());
            }
        }
        return request.mutations().size();
    }

    /**
     * 零拷贝批量应用（ADR-0059）：MemTable 覆盖为所有权转移实现；
     * 其他引擎默认回退到 applyBatch（拷贝路径，语义等价）。
     */
    default int applyRawBatch(List<RawMutation> mutations) {
        List<Mutation> converted = new ArrayList<>(mutations.size());
        for (RawMutation mutation : mutations) {
            converted.add(Mutation.put(
                    mutation.key(), mutation.value(), mutation.ttlMillis()));
        }
        return applyBatch(new BatchWriteRequest(converted));
    }

    /**
     * 同分片零拷贝批量写（v6.5.0 Phase 2）：按顺序执行最多 64 条同分片 PUT/DELETE，
     * 返回 64-bit 掩码（bit i == 1 表示第 i 条 DELETE 实际移除了已存在键）。
     * 默认逐条回退至 put/delete；WALStorageEngine 与外层装饰器覆写为单次批量路径。
     */
    default long applyWriteBatch(int shardHint, List<WriteOp> ops) {
        long deletedMask = 0L;
        for (int i = 0; i < ops.size(); i++) {
            WriteOp op = ops.get(i);
            if (op.delete()) {
                if (delete(op.key()) && i < 64) {
                    deletedMask |= (1L << i);
                }
            } else if (op.owned()) {
                putOwned(op.key(), op.value(), op.ttlMillis());
            } else {
                put(op.key(), op.value(), op.ttlMillis());
            }
        }
        return deletedMask;
    }
}
