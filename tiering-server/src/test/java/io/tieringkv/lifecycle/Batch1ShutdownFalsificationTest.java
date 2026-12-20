package io.tieringkv.lifecycle;

import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Batch 1 (ADR-0403) Step 2 证伪单测：覆盖 B1-P1-8 ShutdownManager 捕获 unchecked WalWriteException 不跳过资源清理。
 */
class Batch1ShutdownFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void b1_p1_8_shutdownManagerClosesAllExtraResourcesOnWalWriteException() throws Exception {
        WALConfig walConfig = WALConfig.defaults(tempDir.resolve("wal"));
        MemTable memTable = MemTable.create(new MemoryManager(1L << 26));
        WALManager wal = new WALManager(walConfig);
        MetricsRegistry metrics = new MetricsRegistry();
        AtomicBoolean resource1Closed = new AtomicBoolean(false);
        AtomicBoolean resource2Closed = new AtomicBoolean(false);

        try (KeyShardExecutor executor = new KeyShardExecutor(2, "b1-shutdown-test")) {
            CommandEngine engine = new CommandEngine(
                    CommandRegistry.createDefault(metrics::infoText),
                    new WALStorageEngine(wal, memTable), executor);
            TieringKvServer server = new TieringKvServer(new ServerConfig("127.0.0.1", 0), engine, metrics);
            server.start();

            // 提前关闭 WAL，使 ShutdownManager.shutdown() 内的 wal.flushAndForce() 抛出 unchecked WalWriteException
            wal.close();

            ShutdownManager shutdownManager = new ShutdownManager(
                    server, metrics, wal, memTable, 1_000L,
                    () -> resource1Closed.set(true),
                    () -> {
                        throw new IllegalStateException("simulated close failure");
                    },
                    () -> resource2Closed.set(true));

            assertThatCode(shutdownManager::shutdown)
                    .as("B1-P1-8: ShutdownManager must catch WalWriteException and never abort cleanup")
                    .doesNotThrowAnyException();
            assertThat(resource1Closed.get()).isTrue();
            assertThat(resource2Closed.get()).isTrue();
        } finally {
            memTable.close();
        }
    }
}
