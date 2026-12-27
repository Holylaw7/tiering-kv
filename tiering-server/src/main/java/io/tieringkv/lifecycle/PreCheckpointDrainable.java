package io.tieringkv.lifecycle;

/**
 * 优雅停机阶段、WAL {@code flushAndForce / checkpoint} 执行前必须先停止接入并排空在途写的扩展组件接口。
 *
 * <p>{@link ShutdownManager} 会在关闭 {@code KeyShardExecutor} 与执行 WAL checkpoint 之前调用
 * {@link #drainBeforeCheckpoint(long)}，随后在 {@code finally} 阶段再调用 {@code close()} 释放其余资源。</p>
 */
public interface PreCheckpointDrainable {

    /**
     * 停止新请求接入并等待在途写完成，最多阻塞 {@code timeoutMillis} 毫秒。
     *
     * @return {@code true} 表示在超时前已完全排空；{@code false} 表示超时或发生异常（调用方应视为未静默、跳过 checkpoint）
     */
    boolean drainBeforeCheckpoint(long timeoutMillis);
}
