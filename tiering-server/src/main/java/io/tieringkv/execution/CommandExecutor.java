package io.tieringkv.execution;

/**
 * 按键路由的异步命令执行器抽象（ADR-0394）：
 * <ul>
 *   <li>单机引擎使用 {@link KeyShardExecutor}（固定平台线程 + 连续写批聚合）；</li>
 *   <li>分布式网关使用 {@link BoundedVirtualKeyExecutor}（虚拟线程高条带同键 FIFO + 有界并发许可 + 队列背压）。</li>
 * </ul>
 */
public interface CommandExecutor extends AutoCloseable {

    /** 提交指定 key 的命令任务；队列饱和或已关闭时返回 {@code false} 触发背压。 */
    boolean submit(byte[] key, Runnable task);

    /** 是否支持 {@link BatchableShardTask} 连续写批聚合（仅单机平台分片执行器开启）。 */
    default boolean supportsWriteBatching() {
        return false;
    }

    /**
     * 尝试以无冲突异步读方式占领 {@code key} 对应条带（Wave 11A / ADR-0399）：
     * 仅当目标条带无在途或排队任务且未触及全局并发/队列背压上限时返回非负条带令牌；
     * 否则返回 {@code -1}，调用方无缝回落 {@link #submit(byte[], Runnable)} 保持严格同键 FIFO。
     */
    default int tryAcquireAsyncRead(byte[] key) {
        return -1;
    }

    /** 释放 {@link #tryAcquireAsyncRead(byte[])} 返回的条带读令牌，并在归零时唤醒等待中的条带写任务。 */
    default void releaseAsyncRead(int stripe) {
    }

    @Override
    void close();
}
