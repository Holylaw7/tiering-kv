package io.tieringkv.lifecycle;

import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.wal.WALManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/**
 * 优雅停机（ADR-0034 + ADR-0403 B1-P1-8）：停 accept → 排空活跃请求 → WAL force + checkpoint →
 * 关闭服务与全部扩展资源。捕获 unchecked {@code WalWriteException} 且确保 {@code finally} 必释放全部资源。
 */
public final class ShutdownManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ShutdownManager.class);

    private final TieringKvServer server;
    private final MetricsRegistry metrics;
    private final WALManager wal;
    private final MemTable memTable;
    private final long drainTimeoutMillis;
    private final AutoCloseable[] extraCloseables;
    private final java.util.concurrent.atomic.AtomicBoolean shutdown =
            new java.util.concurrent.atomic.AtomicBoolean();

    public ShutdownManager(
            TieringKvServer server,
            MetricsRegistry metrics,
            WALManager wal,
            MemTable memTable,
            long drainTimeoutMillis,
            AutoCloseable... extraCloseables) {
        this.server = server;
        this.metrics = metrics;
        this.wal = wal;
        this.memTable = memTable;
        this.drainTimeoutMillis = drainTimeoutMillis;
        this.extraCloseables = extraCloseables == null ? new AutoCloseable[0] : extraCloseables.clone();
    }

    public void shutdown() {
        if (!shutdown.compareAndSet(false, true)) {
            return;
        }
        boolean[] closedExtra = new boolean[extraCloseables.length];
        try {
            MetricsRegistry.Snapshot startSnap = metrics.snapshot();
            OpsStructuredLog.info(log, OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_START,
                    "Graceful shutdown drain started",
                    "drainTimeoutMs", drainTimeoutMillis,
                    "activeRequests", startSnap.activeRequests(),
                    "deferredRequests", metrics.deferredRequests());
            metrics.stopAccepting();
            server.stopAccepting();
            long deadline = System.currentTimeMillis() + drainTimeoutMillis;
            while ((metrics.snapshot().activeRequests() > 0 || metrics.deferredRequests() > 0)
                    && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            long remActive = metrics.snapshot().activeRequests();
            long remDeferred = metrics.deferredRequests();
            if (remActive > 0 || remDeferred > 0) {
                OpsStructuredLog.warn(log, OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT,
                        "Graceful shutdown request drain timed out",
                        "drainTimeoutMs", drainTimeoutMillis,
                        "remainingActive", remActive,
                        "remainingDeferred", remDeferred);
            }
            try {
                server.shutdown();
            } catch (RuntimeException e) {
                log.warn("Server shutdown encountered error during graceful stop: {}", e.getMessage());
            }
            // v7.3.3 M2-P1-11 + v7.4.0 Innovation B (IB-1):
            // 在执行 WAL force / checkpoint 前先停止并排空所有 PreCheckpointDrainable 扩展入口（如 HTTP 数据面），
            // 再温和关停并等待 KeyShardExecutor 自然静默（绝不 interrupt FileChannel I/O）
            boolean allExecutorsQuiesced = true;
            long joinBudgetMillis = Math.max(drainTimeoutMillis, 10_000L);
            for (int i = 0; i < extraCloseables.length; i++) {
                if (extraCloseables[i] instanceof PreCheckpointDrainable drainable) {
                    try {
                        if (!drainable.drainBeforeCheckpoint(joinBudgetMillis)) {
                            allExecutorsQuiesced = false;
                            OpsStructuredLog.warn(log, OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT,
                                    "PreCheckpointDrainable did not quiesce before WAL checkpoint",
                                    "component", drainable.getClass().getSimpleName(),
                                    "joinBudgetMs", joinBudgetMillis);
                        }
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError vme) {
                            throw vme;
                        }
                        allExecutorsQuiesced = false;
                        log.warn("PreCheckpointDrainable {} failed to drain before WAL checkpoint: {}",
                                drainable.getClass().getSimpleName(), t.getMessage());
                    }
                }
            }
            for (int i = 0; i < extraCloseables.length; i++) {
                if (extraCloseables[i] instanceof KeyShardExecutor executor) {
                    closedExtra[i] = true;
                    try {
                        if (!executor.closeGracefully(joinBudgetMillis)) {
                            allExecutorsQuiesced = false;
                            OpsStructuredLog.warn(log, OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT,
                                    "KeyShardExecutor did not quiesce before WAL checkpoint",
                                    "joinBudgetMs", joinBudgetMillis);
                        }
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError vme) {
                            throw vme;
                        }
                        allExecutorsQuiesced = false;
                        log.warn("KeyShardExecutor failed to close cleanly before WAL checkpoint: {}", t.getMessage());
                    }
                }
            }
            if (allExecutorsQuiesced) {
                try {
                    wal.flushAndForce();
                    wal.checkpoint(memTable);
                } catch (IOException | RuntimeException e) {
                    // ADR-0403 B1-P1-8：必须同时捕获 unchecked WalWriteException，绝不跳过后续资源关闭
                    log.warn("WAL flush/checkpoint failed during shutdown (continuing resource cleanup): {}",
                            e.getMessage());
                }
            } else {
                // 未完全静默时仅尝试 best-effort flush，避免底层关库打断仍在运行的写盘线程
                for (int i = 0; i < extraCloseables.length; i++) {
                    if (extraCloseables[i] == wal) {
                        closedExtra[i] = true;
                    }
                }
                try {
                    wal.flushAndForce();
                } catch (RuntimeException e) {
                    log.warn("Best-effort WAL flush failed under unquiesced shutdown: {}", e.getMessage());
                }
            }
        } finally {
            for (int i = 0; i < extraCloseables.length; i++) {
                AutoCloseable resource = extraCloseables[i];
                if (resource != null && !closedExtra[i]) {
                    try {
                        resource.close();
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError vme) {
                            throw vme;
                        }
                        log.warn("Resource {} failed to close cleanly during shutdown: {}",
                                resource.getClass().getSimpleName(), t.getMessage());
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        shutdown();
    }
}
