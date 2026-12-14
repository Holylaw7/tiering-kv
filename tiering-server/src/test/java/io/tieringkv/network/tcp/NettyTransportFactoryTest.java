package io.tieringkv.network.tcp;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.incubator.channel.uring.IOUring;
import io.netty.incubator.channel.uring.IOUringServerSocketChannel;
import io.netty.incubator.channel.uring.IOUringSocketChannel;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.TestRespClient;
import io.tieringkv.observability.ServerInfoProvider;
import io.tieringkv.storage.MutableClock;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 4 K2-a（ADR-0379）Netty {@code io_uring} 网络传输层单测与证伪验证：
 * <ul>
 *   <li>真实运行期验证 {@code netty-incubator-transport-native-io_uring:0.0.26.Final} 与 {@code netty-bom:4.1.137.Final}
 *       二进制兼容性（零 {@code NoSuchMethodError} / {@code NoClassDefFoundError} / JNI 崩溃）；</li>
 *   <li>验证保守 {@code auto} 默认绝不隐式启用 {@code io_uring}；</li>
 *   <li>验证显式 {@code -Dtieringkv.transport=io_uring} 在可用/seccomp 受限/{@code RLIMIT_MEMLOCK} 初始化失败下的
 *       两级安全降级、单次结构化 WARN 去重与 {@code INFO # Server} 埋点契约。</li>
 * </ul>
 */
class NettyTransportFactoryTest {

    private String previousTransportProperty;

    @BeforeEach
    void setUp() {
        previousTransportProperty = System.getProperty(NettyTransportFactory.TRANSPORT_PROPERTY);
        NettyTransportFactory.resetForTest();
    }

    @AfterEach
    void tearDown() {
        NettyTransportFactory.resetForTest();
        if (previousTransportProperty == null) {
            System.clearProperty(NettyTransportFactory.TRANSPORT_PROPERTY);
        } else {
            System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, previousTransportProperty);
        }
    }

    @Test
    void realIoUringProbeAndServerStartupVerifyBinaryCompatibilityWithNetty41137() throws Exception {
        // 直接触发真实 Netty 4.1.137 + io_uring 0.0.26.Final 静态探针，严防 BOM 跨版本二进制不兼容
        boolean rawAvailable = IOUring.isAvailable();
        Throwable rawCause = IOUring.unavailabilityCause();
        assertThat(NettyTransportFactory.isIoUringAvailable()).isEqualTo(rawAvailable);
        assertThat(NettyTransportFactory.ioUringUnavailabilityCause()).isSameAs(rawCause);

        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "io_uring");
        NettyTransportFactory.TransportResolution res = NettyTransportFactory.resolve();
        assertThat(res.requestedMode()).isEqualTo("io_uring");
        if (rawAvailable) {
            assertThat(res.active()).isEqualTo(NettyTransportFactory.TransportKind.IO_URING);
            assertThat(res.degraded()).isFalse();
            assertThat(res.fallbackReason()).isNull();
            assertThat(NettyTransportFactory.useIoUring()).isTrue();
            assertThat(NettyTransportFactory.serverChannelClass()).isEqualTo(IOUringServerSocketChannel.class);
        } else {
            assertThat(res.degraded()).isTrue();
            assertThat(res.activeName()).isEqualTo(Epoll.isAvailable() ? "epoll" : "nio");
            assertThat(res.fallbackReason()).isNotBlank().doesNotContain("\n").doesNotContain("\r");
            // 多次解析仅记录单次结构化 WARN
            NettyTransportFactory.resolve();
            NettyTransportFactory.transportName();
            assertThat(NettyTransportFactory.loggedWarningCountForTest()).isEqualTo(1);
        }

        // 真实启动 TieringKvServer（无论宿主机放行 io_uring 或受限降级，都必须无报错绑定并完成 64 深度 Pipeline 收发）
        MemTable mem = MemTable.createForTest(new MutableClock(0), new MemoryManager(1 << 26));
        MetricsRegistry metrics = new MetricsRegistry();
        ServerInfoProvider infoProvider = new ServerInfoProvider(
                metrics, new MemoryManager(1 << 26), mem::size, 0, "6.4.0");
        CommandRegistry registry = CommandRegistry.createDefault(
                infoProvider::render, Map.copyOf(infoProvider.sections()));
        try (KeyShardExecutor executor = new KeyShardExecutor(4, "k2a-real-probe");
             TieringKvServer server = new TieringKvServer(
                     new ServerConfig("127.0.0.1", 0),
                     new CommandEngine(registry, mem, executor),
                     metrics)) {
            server.start();
            NettyTransportFactory.TransportResolution runtimeRes = server.transportResolution();
            System.out.printf("[K2-a Probe] os=%s arch=%s IOUring.isAvailable=%s -> active=%s degraded=%s reason=%s%n",
                    System.getProperty("os.name"), System.getProperty("os.arch"),
                    rawAvailable, runtimeRes.activeName(), runtimeRes.degraded(), runtimeRes.fallbackReason());
            assertThat(runtimeRes.requestedMode()).isEqualTo("io_uring");
            assertThat(server.transportName()).isEqualTo(runtimeRes.activeName());
            assertThat(server.transportName()).isIn("io_uring", "epoll", "nio");

            try (TestRespClient client = new TestRespClient(server.boundPort())) {
                StringBuilder pipe = new StringBuilder();
                for (int i = 0; i < 64; i++) {
                    pipe.append(TestRespClient.command("SET", "k2a:" + i, "v:" + i));
                }
                client.send(pipe.toString());
                for (int i = 0; i < 64; i++) {
                    assertThat(client.readResponse()).isEqualTo("+OK");
                }

                client.send(TestRespClient.command("INFO", "server"));
                String infoResp = client.readResponse();
                assertThat(infoResp)
                        .contains("io_transport:" + runtimeRes.activeName() + "\r\n")
                        .contains("io_transport_requested:io_uring\r\n")
                        .contains("io_transport_degraded:" + (runtimeRes.degraded() ? "1" : "0") + "\r\n");
                if (runtimeRes.degraded()) {
                    assertThat(infoResp).contains("io_transport_fallback_reason:");
                } else {
                    assertThat(infoResp).doesNotContain("io_transport_fallback_reason:");
                }
            }
        } finally {
            mem.close();
        }
    }

    @Test
    void conservativeAutoDefaultNeverSelectsIoUringEvenWhenAvailable() {
        StubTransportSupport stub = new StubTransportSupport();
        stub.ioUringAvailable = true;
        stub.epollAvailable = true;
        NettyTransportFactory.setSupportForTest(stub);

        System.clearProperty(NettyTransportFactory.TRANSPORT_PROPERTY);
        NettyTransportFactory.TransportResolution res = NettyTransportFactory.resolve();
        assertThat(res.active()).isEqualTo(NettyTransportFactory.TransportKind.EPOLL);
        assertThat(res.requestedMode()).isEqualTo("auto");
        assertThat(res.degraded()).isFalse();
        assertThat(res.fallbackReason()).isNull();
        assertThat(NettyTransportFactory.useIoUring()).isFalse();
        assertThat(NettyTransportFactory.useEpoll()).isTrue();
        assertThat(NettyTransportFactory.loggedWarningCountForTest()).isZero();

        // 即使 Epoll 不可用而 io_uring 可用，auto 仍严格保守回退到 NIO
        stub.epollAvailable = false;
        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "  AUTO  ");
        NettyTransportFactory.TransportResolution nioRes = NettyTransportFactory.resolve();
        assertThat(nioRes.active()).isEqualTo(NettyTransportFactory.TransportKind.NIO);
        assertThat(nioRes.degraded()).isFalse();
        assertThat(NettyTransportFactory.loggedWarningCountForTest()).isZero();
    }

    @Test
    void explicitIoUringAndAliasesResolveWhenAvailableAndDegradeCleanlyOnSeccompEperm() {
        StubTransportSupport stub = new StubTransportSupport();
        stub.ioUringAvailable = true;
        stub.epollAvailable = true;
        NettyTransportFactory.setSupportForTest(stub);

        for (String alias : new String[]{"io_uring", "iouring", "URING"}) {
            System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, alias);
            NettyTransportFactory.TransportResolution res = NettyTransportFactory.resolve();
            assertThat(res.active()).isEqualTo(NettyTransportFactory.TransportKind.IO_URING);
            assertThat(res.requestedMode()).isEqualTo("io_uring");
            assertThat(res.degraded()).isFalse();
            assertThat(NettyTransportFactory.serverChannelClass()).isEqualTo(IOUringServerSocketChannel.class);
        }
        assertThat(NettyTransportFactory.loggedWarningCountForTest()).isZero();

        // 模拟受限容器 seccomp 拦截 io_uring_setup 返回 EPERM：应回退 epoll 且只打单次 WARN
        stub.ioUringAvailable = false;
        stub.ioUringCause = new UnsupportedOperationException("io_uring_setup failed:\nOperation not permitted");
        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "io_uring");

        NettyTransportFactory.TransportResolution degraded = NettyTransportFactory.resolve();
        assertThat(degraded.active()).isEqualTo(NettyTransportFactory.TransportKind.EPOLL);
        assertThat(degraded.requestedMode()).isEqualTo("io_uring");
        assertThat(degraded.degraded()).isTrue();
        assertThat(degraded.fallbackReason())
                .contains("io_uring unavailable")
                .contains("Operation not permitted")
                .doesNotContain("\n");
        assertThat(NettyTransportFactory.requestedTransportMode()).isEqualTo("io_uring");
        assertThat(NettyTransportFactory.fallbackReason()).isEqualTo(degraded.fallbackReason());
        // 多次调用必须去重为单次 WARN
        NettyTransportFactory.resolve();
        NettyTransportFactory.transportName();
        assertThat(NettyTransportFactory.loggedWarningCountForTest()).isEqualTo(1);

        // 当 epoll 也不可用时，回退至 NIO
        stub.epollAvailable = false;
        NettyTransportFactory.TransportResolution toNio = NettyTransportFactory.resolve();
        assertThat(toNio.active()).isEqualTo(NettyTransportFactory.TransportKind.NIO);
        assertThat(toNio.degraded()).isTrue();
    }

    @Test
    void runtimeInitFailureFallsBackFromIoUringToEpollAndNioWithoutLeakingBossGroup() {
        StubTransportSupport stub = new StubTransportSupport();
        stub.ioUringAvailable = true;
        stub.epollAvailable = true;
        AtomicInteger ioUringCalls = new AtomicInteger();
        AtomicBoolean firstBossCreated = new AtomicBoolean(false);
        stub.ioUringFactory = threads -> {
            if (ioUringCalls.incrementAndGet() == 1) {
                firstBossCreated.set(true);
                return new NioEventLoopGroup(1);
            }
            throw new IllegalStateException("io_uring_setup ENOMEM: RLIMIT_MEMLOCK too small");
        };
        stub.epollFactory = threads -> new NioEventLoopGroup(1);
        NettyTransportFactory.setSupportForTest(stub);

        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "io_uring");
        NettyTransportFactory.ServerTransport st = NettyTransportFactory.openServerTransport(1, 0);
        try {
            assertThat(firstBossCreated.get()).isTrue();
            assertThat(st.resolution().active()).isEqualTo(NettyTransportFactory.TransportKind.EPOLL);
            assertThat(st.resolution().requestedMode()).isEqualTo("io_uring");
            assertThat(st.resolution().degraded()).isTrue();
            assertThat(st.resolution().fallbackReason())
                    .contains("io_uring initialization failed")
                    .contains("RLIMIT_MEMLOCK");
            assertThat(st.serverChannelClass()).isEqualTo(EpollServerSocketChannel.class);
            // 运行期回退结果同步反映到 resolve() 与 INFO # Server
            assertThat(NettyTransportFactory.transportName()).isEqualTo("epoll");
            assertThat(NettyTransportFactory.fallbackReason()).contains("RLIMIT_MEMLOCK");
            assertThat(NettyTransportFactory.loggedWarningCountForTest()).isEqualTo(1);
        } finally {
            st.bossGroup().shutdownGracefully().syncUninterruptibly();
            st.workerGroup().shutdownGracefully().syncUninterruptibly();
        }

        // 双级故障：io_uring 与 epoll 构造均失败 -> 最终安全降级为 NIO
        NettyTransportFactory.resetForTest();
        StubTransportSupport doubleFail = new StubTransportSupport();
        doubleFail.ioUringAvailable = true;
        doubleFail.epollAvailable = true;
        doubleFail.ioUringFactory = threads -> {
            throw new UnsatisfiedLinkError("libnetty_transport_native_io_uring missing");
        };
        doubleFail.epollFactory = threads -> {
            throw new IllegalStateException("epoll_create1 failed");
        };
        NettyTransportFactory.setSupportForTest(doubleFail);
        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "io_uring");

        NettyTransportFactory.ServerTransport nioFallback = NettyTransportFactory.openServerTransport(1, 1);
        try {
            assertThat(nioFallback.resolution().active()).isEqualTo(NettyTransportFactory.TransportKind.NIO);
            assertThat(nioFallback.resolution().degraded()).isTrue();
            assertThat(nioFallback.resolution().fallbackReason())
                    .contains("io_uring and epoll initialization failed")
                    .contains("epoll_create1 failed");
            assertThat(nioFallback.serverChannelClass()).isEqualTo(NioServerSocketChannel.class);
        } finally {
            nioFallback.bossGroup().shutdownGracefully().syncUninterruptibly();
            nioFallback.workerGroup().shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    void handlesExplicitEpollUnavailableUnknownModesSingleGroupFallbackAndReasonSanitization() {
        StubTransportSupport stub = new StubTransportSupport();
        stub.epollAvailable = false;
        stub.epollCause = new RuntimeException((Throwable) null);
        NettyTransportFactory.setSupportForTest(stub);

        // 显式 epoll 在不可用时降级为 NIO
        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "epoll");
        NettyTransportFactory.TransportResolution epollRes = NettyTransportFactory.resolve();
        assertThat(epollRes.active()).isEqualTo(NettyTransportFactory.TransportKind.NIO);
        assertThat(epollRes.degraded()).isTrue();
        assertThat(epollRes.fallbackReason()).contains("epoll unavailable").contains("RuntimeException");

        // 未知模式按 auto 回退并打单次 WARN
        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "kqueue");
        NettyTransportFactory.TransportResolution unknownRes = NettyTransportFactory.resolve();
        assertThat(unknownRes.active()).isEqualTo(NettyTransportFactory.TransportKind.NIO);
        assertThat(unknownRes.degraded()).isTrue();
        assertThat(unknownRes.fallbackReason()).contains("unsupported transport mode 'kqueue'");

        // 单组创建路径（newBossGroup / newWorkerGroup）同样具备运行期回退
        NettyTransportFactory.resetForTest();
        StubTransportSupport epollRuntimeFail = new StubTransportSupport();
        epollRuntimeFail.epollAvailable = true;
        epollRuntimeFail.epollFactory = threads -> {
            throw new IllegalStateException("epoll fd limit exceeded");
        };
        NettyTransportFactory.setSupportForTest(epollRuntimeFail);
        System.setProperty(NettyTransportFactory.TRANSPORT_PROPERTY, "epoll");
        EventLoopGroup boss = NettyTransportFactory.newBossGroup(1);
        EventLoopGroup worker = NettyTransportFactory.newWorkerGroup(1);
        try {
            assertThat(boss).isInstanceOf(NioEventLoopGroup.class);
            assertThat(worker).isInstanceOf(NioEventLoopGroup.class);
            assertThat(NettyTransportFactory.transportName()).isEqualTo("nio");
            assertThat(NettyTransportFactory.fallbackReason()).contains("epoll initialization failed");
        } finally {
            boss.shutdownGracefully().syncUninterruptibly();
            worker.shutdownGracefully().syncUninterruptibly();
        }

        // 单行脱敏与超长截断边界
        assertThat(NettyTransportFactory.formatCause("prefix", null)).isEqualTo("prefix");
        Throwable nested = new RuntimeException(null, new IllegalStateException("line1\r\n\tline2"));
        assertThat(NettyTransportFactory.formatCause("io_uring unavailable", nested))
                .isEqualTo("io_uring unavailable: line1 line2");
        String longMsg = "x".repeat(300);
        assertThat(NettyTransportFactory.sanitizeSingleLine(longMsg))
                .hasSize(180)
                .endsWith("...");
    }

    @Test
    void opensClientTransportWithModeOverrideAndTwoStageFallback() {
        StubTransportSupport stub = new StubTransportSupport();
        stub.epollAvailable = true;
        stub.ioUringAvailable = true;
        NettyTransportFactory.setSupportForTest(stub);

        // auto 默认走 epoll 客户端通道
        NettyTransportFactory.ClientTransport autoClient = NettyTransportFactory.openClientTransport(1);
        try {
            assertThat(autoClient.resolution().active()).isEqualTo(NettyTransportFactory.TransportKind.EPOLL);
            assertThat(autoClient.channelClass()).isEqualTo(EpollSocketChannel.class);
            assertThat(NettyTransportFactory.clientChannelClass()).isEqualTo(EpollSocketChannel.class);
        } finally {
            autoClient.workerGroup().shutdownGracefully().syncUninterruptibly();
        }

        // 显式模式覆盖 nio 压过全局 auto/epoll
        NettyTransportFactory.ClientTransport nioOverride = NettyTransportFactory.openClientTransport(1, "nio");
        try {
            assertThat(nioOverride.resolution().active()).isEqualTo(NettyTransportFactory.TransportKind.NIO);
            assertThat(nioOverride.resolution().degraded()).isFalse();
            assertThat(nioOverride.channelClass()).isEqualTo(NioSocketChannel.class);
        } finally {
            nioOverride.workerGroup().shutdownGracefully().syncUninterruptibly();
        }

        // 显式 io_uring 在运行期双失败后逐级安全回退至 NIO
        NettyTransportFactory.resetForTest();
        StubTransportSupport failing = new StubTransportSupport();
        failing.ioUringAvailable = true;
        failing.epollAvailable = true;
        failing.ioUringFactory = threads -> {
            throw new IllegalStateException("io_uring blocked");
        };
        failing.epollFactory = threads -> {
            throw new IllegalStateException("epoll blocked");
        };
        NettyTransportFactory.setSupportForTest(failing);
        NettyTransportFactory.ClientTransport fallback = NettyTransportFactory.openClientTransport(1, "io_uring");
        try {
            assertThat(fallback.resolution().active()).isEqualTo(NettyTransportFactory.TransportKind.NIO);
            assertThat(fallback.resolution().degraded()).isTrue();
            assertThat(fallback.channelClass()).isEqualTo(NioSocketChannel.class);
            assertThat(fallback.resolution().fallbackReason()).contains("io_uring and epoll initialization failed");
        } finally {
            fallback.workerGroup().shutdownGracefully().syncUninterruptibly();
        }
    }

    private static final class StubTransportSupport implements NettyTransportFactory.TransportSupport {
        boolean ioUringAvailable;
        Throwable ioUringCause;
        java.util.function.IntFunction<EventLoopGroup> ioUringFactory = threads -> new NioEventLoopGroup(1);

        boolean epollAvailable;
        Throwable epollCause;
        java.util.function.IntFunction<EventLoopGroup> epollFactory = threads -> new NioEventLoopGroup(1);

        @Override
        public boolean isIoUringAvailable() {
            return ioUringAvailable;
        }

        @Override
        public Throwable ioUringUnavailabilityCause() {
            return ioUringCause;
        }

        @Override
        public EventLoopGroup newIoUringGroup(int threads) {
            return ioUringFactory.apply(threads);
        }

        @Override
        public Class<? extends ServerChannel> ioUringServerChannelClass() {
            return IOUringServerSocketChannel.class;
        }

        @Override
        public boolean isEpollAvailable() {
            return epollAvailable;
        }

        @Override
        public Throwable epollUnavailabilityCause() {
            return epollCause;
        }

        @Override
        public EventLoopGroup newEpollGroup(int threads) {
            return epollFactory.apply(threads);
        }

        @Override
        public Class<? extends ServerChannel> epollServerChannelClass() {
            return EpollServerSocketChannel.class;
        }

        @Override
        public EventLoopGroup newNioGroup(int threads) {
            return threads <= 0 ? new NioEventLoopGroup() : new NioEventLoopGroup(threads);
        }

        @Override
        public Class<? extends ServerChannel> nioServerChannelClass() {
            return NioServerSocketChannel.class;
        }
    }
}
