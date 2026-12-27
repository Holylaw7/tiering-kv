package io.tieringkv.extension;

import io.tieringkv.command.Command;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.lifecycle.PreCheckpointDrainable;
import io.tieringkv.lifecycle.ShutdownManager;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.observability.ManagementHttpServer;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ServerExtensionLoaderTest {

    private static ServerExtensionContext newContext(StorageEngine storage) {
        return new ServerExtensionContext(
                Map.of("foo", "bar"),
                null,
                TieringConfig.defaults(),
                storage,
                new MetricsRegistry(),
                k -> null,
                k -> null);
    }

    @Test
    void disabledExtensionLeavesZeroActiveStateAndZeroCommands() throws Exception {
        try (MemTable mem = MemTable.create()) {
            AtomicBoolean started = new AtomicBoolean();
            AtomicBoolean closed = new AtomicBoolean();
            ServerExtension disabled = new ServerExtension() {
                @Override
                public String id() {
                    return "disabled-ext";
                }

                @Override
                public boolean initialize(ServerExtensionContext context) {
                    return false;
                }

                @Override
                public void onStarted(ServerExtensionContext context) {
                    started.set(true);
                }

                @Override
                public void close() {
                    closed.set(true);
                }
            };
            ServerExtensionLoader.LoadedExtensions loaded =
                    ServerExtensionLoader.loadAndInitialize(List.of(disabled), newContext(mem));
            assertThat(loaded.isEmpty()).isTrue();
            assertThat(loaded.activeExtensions()).isEmpty();
            assertThat(loaded.additionalCommands()).isEmpty();
            assertThat(loaded.prometheusMetrics()).isEmpty();
            loaded.startAll(newContext(mem));
            loaded.drainBeforeCheckpoint(1000L);
            loaded.close();
            assertThat(started).isFalse();
            assertThat(closed).isFalse();
        }
    }

    @Test
    void initializeFailureRollsBackPreviousExtensionsFailClosed() throws Exception {
        try (MemTable mem = MemTable.create()) {
            AtomicBoolean firstClosed = new AtomicBoolean();
            ServerExtension first = new ServerExtension() {
                @Override
                public String id() {
                    return "first";
                }

                @Override
                public boolean initialize(ServerExtensionContext context) {
                    return true;
                }

                @Override
                public void onStarted(ServerExtensionContext context) {
                }

                @Override
                public void close() {
                    firstClosed.set(true);
                }
            };
            AtomicBoolean brokenClosed = new AtomicBoolean();
            ServerExtension broken = new ServerExtension() {
                @Override
                public String id() {
                    return "broken";
                }

                @Override
                public boolean initialize(ServerExtensionContext context) {
                    throw new IllegalArgumentException("bad config");
                }

                @Override
                public void onStarted(ServerExtensionContext context) {
                }

                @Override
                public void close() {
                    brokenClosed.set(true);
                }
            };
            assertThatThrownBy(() -> ServerExtensionLoader.loadAndInitialize(
                    List.of(first, broken), newContext(mem)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("bad config");
            assertThat(firstClosed).isTrue();
            // AM-P2-12: 抛错的当前扩展自身也必须被关闭
            assertThat(brokenClosed).isTrue();
        }
    }

    @Test
    void duplicateOrBlankIdsRejected() throws Exception {
        try (MemTable mem = MemTable.create()) {
            ServerExtension blank = stubExtension("  ", true, List.of(), "", false);
            assertThatThrownBy(() -> ServerExtensionLoader.loadAndInitialize(List.of(blank), newContext(mem)))
                    .isInstanceOf(IllegalStateException.class);
            ServerExtension dup1 = stubExtension("dup", false, List.of(), "", false);
            ServerExtension dup2 = stubExtension("dup", false, List.of(), "", false);
            assertThatThrownBy(() -> ServerExtensionLoader.loadAndInitialize(List.of(dup1, dup2), newContext(mem)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void onStartedFailureIsolatesBrokenExtensionWithoutBreakingHealthySibling() throws Exception {
        try (MemTable mem = MemTable.create()) {
            List<String> events = new ArrayList<>();
            ServerExtension healthy = new ServerExtension() {
                @Override
                public String id() {
                    return "healthy";
                }

                @Override
                public boolean initialize(ServerExtensionContext context) {
                    events.add("healthy:init");
                    return true;
                }

                @Override
                public List<Command> additionalCommands(ServerExtensionContext context) {
                    return List.of(new Command() {
                        @Override
                        public String name() {
                            return "ext.ping";
                        }

                        @Override
                        public RespValue execute(List<byte[]> args, StorageEngine storage) {
                            return new RespSimpleString("PONG");
                        }
                    });
                }

                @Override
                public void onStarted(ServerExtensionContext context) {
                    events.add("healthy:start");
                }

                @Override
                public boolean stopAccepting(long drainTimeoutMillis) {
                    events.add("healthy:drain");
                    return true;
                }

                @Override
                public String prometheusMetrics() {
                    return "tieringkv_ext_test 1";
                }

                @Override
                public void close() {
                    events.add("healthy:close");
                }
            };
            ServerExtension failStart = stubExtension("fail-start", true, List.of(), "", true);

            ServerExtensionContext ctx = newContext(mem);
            ServerExtensionLoader.LoadedExtensions loaded =
                    ServerExtensionLoader.loadAndInitialize(List.of(healthy, failStart), ctx);
            assertThat(loaded.activeExtensions()).hasSize(2);
            assertThat(loaded.additionalCommands()).hasSize(1);

            loaded.startAll(ctx);
            assertThat(loaded.activeExtensions()).extracting(ServerExtension::id).containsExactly("healthy");
            assertThat(loaded.prometheusMetrics()).contains("tieringkv_ext_test 1\n");

            assertThat(loaded.drainBeforeCheckpoint(500L)).isTrue();
            assertThat(loaded.drainBeforeCheckpoint(500L)).isTrue(); // idempotent
            loaded.close();
            loaded.close(); // idempotent
            assertThat(events).containsExactly("healthy:init", "healthy:start", "healthy:drain", "healthy:close");
        }
    }

    @Test
    void shutdownManagerDrainsPreCheckpointBeforeWalCheckpointAndManagementExportsExtraMetrics(@TempDir Path tempDir)
            throws Exception {
        List<String> order = new ArrayList<>();
        try (MemTable mem = MemTable.create();
             WALManager wal = new WALManager(new WALConfig(
                     tempDir.resolve("wal"), 1 << 20, WALConfig.FsyncPolicy.EVERY_SEC))) {
            MetricsRegistry metrics = new MetricsRegistry();
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
            TieringKvServer server = new TieringKvServer(new ServerConfig("127.0.0.1", 0), engine, metrics);
            server.start();

            PreCheckpointDrainableWithClose ext = new PreCheckpointDrainableWithClose(order);
            try (ManagementHttpServer mgmt = new ManagementHttpServer(
                    "127.0.0.1", 0, metrics, null, null, null, null, wal, null, null, null, null,
                    () -> "tieringkv_agent_memory_enabled 1")) {
                assertThat(mgmt.renderPrometheus()).contains("tieringkv_agent_memory_enabled 1\n");
            }

            AutoCloseable markerClose = () -> order.add("close:marker");
            ShutdownManager sm = new ShutdownManager(server, metrics, wal, mem, 500L, ext, markerClose);
            sm.shutdown();
            assertThat(order).containsExactly("drain", "close:ext", "close:marker");
            assertThat(wal.loadCheckpoint()).isNotNull();
        }
    }

    @Test
    void shutdownManagerSkipsWalCheckpointWhenPreCheckpointDrainTimesOutOrThrows(@TempDir Path tempDir)
            throws Exception {
        // AM-P1-05: 预 checkpoint 排空超时（返回 false）或抛异常时，必须跳过 WAL checkpoint（仅 best-effort flush）
        for (boolean throwErr : new boolean[]{false, true}) {
            Path walDir = tempDir.resolve(throwErr ? "wal-err" : "wal-timeout");
            try (MemTable mem = MemTable.create();
                 WALManager wal = new WALManager(new WALConfig(
                         walDir, 1 << 20, WALConfig.FsyncPolicy.EVERY_SEC))) {
                mem.put("k".getBytes(), "v".getBytes());
                MetricsRegistry metrics = new MetricsRegistry();
                CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
                TieringKvServer server = new TieringKvServer(new ServerConfig("127.0.0.1", 0), engine, metrics);
                server.start();
                PreCheckpointDrainable unquiesced = timeoutMs -> {
                    if (throwErr) {
                        throw new IllegalStateException("drain boom");
                    }
                    return false;
                };
                AutoCloseable wrapper = new PreCheckpointDrainableAutoCloseable(unquiesced);
                ShutdownManager sm = new ShutdownManager(server, metrics, wal, mem, 100L, wrapper);
                sm.shutdown();
                assertThat(wal.loadCheckpoint()).isNull();
            }
        }
    }

    private static final class PreCheckpointDrainableAutoCloseable implements PreCheckpointDrainable, AutoCloseable {
        private final PreCheckpointDrainable delegate;

        PreCheckpointDrainableAutoCloseable(PreCheckpointDrainable delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean drainBeforeCheckpoint(long timeoutMillis) {
            return delegate.drainBeforeCheckpoint(timeoutMillis);
        }

        @Override
        public void close() {
        }
    }

    private static final class PreCheckpointDrainableWithClose implements PreCheckpointDrainable, AutoCloseable {
        private final List<String> order;

        PreCheckpointDrainableWithClose(List<String> order) {
            this.order = order;
        }

        @Override
        public boolean drainBeforeCheckpoint(long timeoutMillis) {
            order.add("drain");
            return true;
        }

        @Override
        public void close() {
            order.add("close:ext");
        }
    }

    private static ServerExtension stubExtension(
            String id, boolean enable, List<Command> cmds, String metrics, boolean failStart) {
        return new ServerExtension() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public boolean initialize(ServerExtensionContext context) {
                return enable;
            }

            @Override
            public List<Command> additionalCommands(ServerExtensionContext context) {
                return cmds;
            }

            @Override
            public void onStarted(ServerExtensionContext context) {
                if (failStart) {
                    throw new IllegalStateException("bind failed");
                }
            }

            @Override
            public String prometheusMetrics() {
                return metrics;
            }

            @Override
            public void close() {
            }
        };
    }
}
