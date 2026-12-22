package io.tieringkv.lifecycle;

import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发版前第 4 项边界加固 Red -> Green 证伪单测：
 * 当 {@code ShutdownManager} 的 {@code drainTimeoutMillis} 超时仍有慢任务在 {@code KeyShardExecutor} 中执行时，
 * 必须先对 {@code KeyShardExecutor} 执行温和唤醒 + 有界 {@code join(500ms)} 待在途写完成后，
 * 再执行 {@code wal.flushAndForce() / wal.checkpoint(memTable)} 与后续存储关停，杜绝并发竞态与中断损坏。
 */
class PreGaHardeningShutdownFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void shutdownManagerJoinsKeyShardExecutorBeforeWalCheckpointWhenDrainTimesOut() throws Exception {
        WALConfig walCfg = new WALConfig(
                tempDir.resolve("wal"), 8L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 1, WALConfig.IoMode.NIO, false);
        MemTable memTable = MemTable.create(new MemoryManager(64L << 20));
        MetricsRegistry metrics = new MetricsRegistry();
        KeyShardExecutor executor = new KeyShardExecutor(2, "pre-ga-shutdown-shard");
        WALManager wal = new WALManager(walCfg);
        StorageEngine storage = new WALStorageEngine(wal, memTable);
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(metrics::infoText), storage, executor);
        TieringKvServer server = new TieringKvServer(new ServerConfig("127.0.0.1", 0), engine, metrics);

        CountDownLatch taskStarted = new CountDownLatch(1);
        AtomicBoolean taskCompletedCleanly = new AtomicBoolean(false);
        AtomicBoolean taskSawInterrupt = new AtomicBoolean(false);
        AtomicBoolean workerFinishedBeforeCheckpointHook = new AtomicBoolean(false);

        wal.setBeforeCheckpointHook(() -> workerFinishedBeforeCheckpointHook.set(taskCompletedCleanly.get()));

        server.start();
        try {
            // 模拟活跃请求计数器未归零且 KeyShardExecutor 内存在 150ms 在途写任务（超过 drainTimeoutMillis=20ms）
            metrics.requestStarted();
            executor.submit("slow-key".getBytes(StandardCharsets.UTF_8), () -> {
                taskStarted.countDown();
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150L);
                while (System.nanoTime() < end) {
                    if (Thread.currentThread().isInterrupted()) {
                        taskSawInterrupt.set(true);
                    }
                    Thread.onSpinWait();
                }
                storage.put("slow-key".getBytes(StandardCharsets.UTF_8),
                        "durable-before-checkpoint".getBytes(StandardCharsets.UTF_8));
                taskCompletedCleanly.set(true);
            });
            assertThat(taskStarted.await(2, TimeUnit.SECONDS)).isTrue();

            ShutdownManager shutdownManager = new ShutdownManager(
                    server, metrics, wal, memTable, 20L, executor, wal);
            shutdownManager.shutdown();

            assertThat(taskCompletedCleanly.get())
                    .as("In-flight KeyShardExecutor task must finish cleanly during bounded join")
                    .isTrue();
            assertThat(taskSawInterrupt.get())
                    .as("Graceful bounded join must not prematurely interrupt an in-flight worker finishing within 500ms")
                    .isFalse();
            assertThat(workerFinishedBeforeCheckpointHook.get())
                    .as("KeyShardExecutor must be joined BEFORE wal.checkpoint() executes")
                    .isTrue();
            assertThat(memTable.get("slow-key".getBytes(StandardCharsets.UTF_8)))
                    .as("In-flight write must be persisted into MemTable/checkpoint before shutdown closes WAL")
                    .isNotNull();
        } finally {
            metrics.requestCompleted(0L);
            executor.close();
            wal.close();
            memTable.close();
        }
    }
}
