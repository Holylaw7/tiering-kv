package io.tieringkv.network.tcp;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.incubator.channel.uring.IOUring;
import io.netty.incubator.channel.uring.IOUringEventLoopGroup;
import io.netty.incubator.channel.uring.IOUringServerSocketChannel;
import io.netty.incubator.channel.uring.IOUringSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Netty 网络传输层工厂（B1 Epoll + Wave 4 K2-a {@code io_uring}，ADR-0379）：
 * <ul>
 *   <li>唯一配置入口为 JVM 参数 {@code -Dtieringkv.transport}；</li>
 *   <li>默认 {@code auto} 保守遵循 {@code epoll -> nio}，永不隐式开启 {@code io_uring}；</li>
 *   <li>仅当显式指定 {@code -Dtieringkv.transport=io_uring}（兼容别名 {@code iouring}/{@code uring}）
 *       且内核与容器策略允许时启用原生 {@code io_uring}；受限容器（如 seccomp 拦截 {@code io_uring_setup}、
 *       内核 {@code < 5.10}、{@code RLIMIT_MEMLOCK} 不足）或 Windows/macOS 环境下自动安全降级至
 *       {@code epoll -> nio}，且对同一降级状态仅输出单次结构化 {@code WARN}。</li>
 * </ul>
 */
public final class NettyTransportFactory {

    public static final String TRANSPORT_PROPERTY = "tieringkv.transport";

    private static final Logger log = LoggerFactory.getLogger(NettyTransportFactory.class);
    private static final int MAX_REASON_LENGTH = 180;

    private static final TransportSupport DEFAULT_SUPPORT = new DefaultTransportSupport();
    private static volatile TransportSupport activeSupport = DEFAULT_SUPPORT;
    private static final Set<String> LOGGED_WARNINGS = ConcurrentHashMap.newKeySet();
    private static final AtomicReference<RuntimeFallback> RUNTIME_FALLBACK = new AtomicReference<>();

    private NettyTransportFactory() {
    }

    /** 实际生效的 Netty 传输类型。 */
    public enum TransportKind {
        IO_URING("io_uring"),
        EPOLL("epoll"),
        NIO("nio");

        private final String wireName;

        TransportKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /** 传输层解析结果（含请求模式、实际生效传输、是否发生降级与单行脱敏降级原因）。 */
    public record TransportResolution(
            TransportKind active,
            String requestedMode,
            boolean degraded,
            String fallbackReason) {

        public TransportResolution {
            Objects.requireNonNull(active, "active");
            Objects.requireNonNull(requestedMode, "requestedMode");
        }

        public String activeName() {
            return active.wireName();
        }
    }

    /** {@link TieringKvServer} 启动期一次性绑定的传输组件集合（支持两级运行期安全降级）。 */
    public record ServerTransport(
            TransportResolution resolution,
            EventLoopGroup bossGroup,
            EventLoopGroup workerGroup,
            Class<? extends ServerChannel> serverChannelClass) {
    }

    /** Netty 客户端一次性绑定的传输组件集合（Wave 11A / ADR-0399：复用统一 Epoll/NIO 探测与降级）。 */
    public record ClientTransport(
            TransportResolution resolution,
            EventLoopGroup workerGroup,
            Class<? extends SocketChannel> channelClass) {
    }

    /** 解析当前生效传输层配置（含运行期初始化降级回写，且对同一降级仅打单次结构化 WARN）。 */
    public static TransportResolution resolve() {
        return resolve(null);
    }

    /** 解析指定覆盖模式（空则继承 {@code -Dtieringkv.transport}）对应的生效传输层配置。 */
    public static TransportResolution resolve(String modeOverride) {
        String raw = (modeOverride != null && !modeOverride.isBlank())
                ? modeOverride
                : System.getProperty(TRANSPORT_PROPERTY);
        String requested = normalizeRequestedMode(raw);
        RuntimeFallback override = RUNTIME_FALLBACK.get();
        if (override != null && override.requestedMode().equals(requested)) {
            return override.resolution();
        }
        TransportSupport support = activeSupport;
        TransportResolution resolution = switch (requested) {
            case "auto" -> new TransportResolution(
                    support.isEpollAvailable() ? TransportKind.EPOLL : TransportKind.NIO,
                    "auto",
                    false,
                    null);
            case "nio" -> new TransportResolution(TransportKind.NIO, "nio", false, null);
            case "epoll" -> {
                if (support.isEpollAvailable()) {
                    yield new TransportResolution(TransportKind.EPOLL, "epoll", false, null);
                }
                yield new TransportResolution(
                        TransportKind.NIO,
                        "epoll",
                        true,
                        formatCause("epoll unavailable", support.epollUnavailabilityCause()));
            }
            case "io_uring" -> {
                if (support.isIoUringAvailable()) {
                    yield new TransportResolution(TransportKind.IO_URING, "io_uring", false, null);
                }
                TransportKind fallbackKind = support.isEpollAvailable() ? TransportKind.EPOLL : TransportKind.NIO;
                yield new TransportResolution(
                        fallbackKind,
                        "io_uring",
                        true,
                        formatCause("io_uring unavailable", support.ioUringUnavailabilityCause()));
            }
            default -> {
                TransportKind fallbackKind = support.isEpollAvailable() ? TransportKind.EPOLL : TransportKind.NIO;
                yield new TransportResolution(
                        fallbackKind,
                        requested,
                        true,
                        sanitizeSingleLine("unsupported transport mode '" + requested + "', falling back to auto"));
            }
        };
        if (resolution.degraded()) {
            logFallbackWarnOnce(resolution);
        }
        return resolution;
    }

    /** 是否当前实际启用 Linux 原生 {@code io_uring} 传输。 */
    public static boolean useIoUring() {
        return resolve().active() == TransportKind.IO_URING;
    }

    /** 是否当前实际启用 Linux 原生 Epoll 传输。 */
    public static boolean useEpoll() {
        return resolve().active() == TransportKind.EPOLL;
    }

    /** 检测当前运行环境是否原生支持 {@code io_uring}（不抛异常）。 */
    public static boolean isIoUringAvailable() {
        return activeSupport.isIoUringAvailable();
    }

    /** 返回 {@code io_uring} 不可用的原始底层异常原因（可用时返回 {@code null}）。 */
    public static Throwable ioUringUnavailabilityCause() {
        return activeSupport.ioUringUnavailabilityCause();
    }

    /** 当前实际生效的传输名称（{@code io_uring} / {@code epoll} / {@code nio}）。 */
    public static String transportName() {
        return resolve().activeName();
    }

    /** 规范化后的请求模式（{@code auto} / {@code io_uring} / {@code epoll} / {@code nio}）。 */
    public static String requestedTransportMode() {
        return resolve().requestedMode();
    }

    /** 若发生显式请求降级则返回单行原因，否则返回 {@code null}。 */
    public static String fallbackReason() {
        return resolve().fallbackReason();
    }

    /**
     * 为 {@link TieringKvServer} 一次性创建 Boss/Worker EventLoopGroup 与 ServerChannel 类型；
     * 若探测可用但 {@code EventLoopGroup} 初始化阶段因 {@code RLIMIT_MEMLOCK}/seccomp/JNI 异常失败，
     * 自动释放半初始化资源并逐级安全降级至 {@code epoll -> nio}。
     */
    public static ServerTransport openServerTransport(int bossThreads, int workerThreads) {
        return openServerTransport(bossThreads, workerThreads, null);
    }

    /** 支持独立模式覆盖（如集群内部 RPC 独立回退 {@code nio}）的服务端传输初始化入口。 */
    public static ServerTransport openServerTransport(int bossThreads, int workerThreads, String modeOverride) {
        TransportSupport support = activeSupport;
        TransportResolution initial = resolve(modeOverride);
        return openServerTransportWithFallback(support, initial, bossThreads, workerThreads);
    }

    /** 为客户端（如集群内部 {@code RpcClient}）一次性创建 Worker EventLoopGroup 与 SocketChannel 类型。 */
    public static ClientTransport openClientTransport(int workerThreads) {
        return openClientTransport(workerThreads, null);
    }

    /** 支持独立模式覆盖的客户端传输初始化入口（含运行期两级安全降级）。 */
    public static ClientTransport openClientTransport(int workerThreads, String modeOverride) {
        TransportSupport support = activeSupport;
        TransportResolution initial = resolve(modeOverride);
        return openClientTransportWithFallback(support, initial, workerThreads);
    }

    public static EventLoopGroup newBossGroup(int threads) {
        return createSingleGroupWithFallback(activeSupport, resolve(), threads);
    }

    public static EventLoopGroup newWorkerGroup(int threads) {
        return createSingleGroupWithFallback(activeSupport, resolve(), threads);
    }

    public static Class<? extends ServerChannel> serverChannelClass() {
        return channelClassFor(activeSupport, resolve().active());
    }

    public static Class<? extends SocketChannel> clientChannelClass() {
        return clientChannelClassFor(activeSupport, resolve().active());
    }

    private static ServerTransport openServerTransportWithFallback(
            TransportSupport support,
            TransportResolution resolution,
            int bossThreads,
            int workerThreads) {
        TransportResolution current = resolution;
        while (true) {
            EventLoopGroup boss = null;
            try {
                boss = createGroup(support, current.active(), bossThreads);
                EventLoopGroup worker = createGroup(support, current.active(), workerThreads);
                return new ServerTransport(current, boss, worker, channelClassFor(support, current.active()));
            } catch (Throwable ex) {
                shutdownQuietly(boss);
                TransportResolution next = buildRuntimeFallback(support, current, ex);
                if (next == null) {
                    if (ex instanceof Error err) {
                        throw err;
                    }
                    if (ex instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to initialize NIO EventLoopGroup", ex);
                }
                RUNTIME_FALLBACK.set(new RuntimeFallback(next.requestedMode(), next));
                logFallbackWarnOnce(next);
                current = next;
            }
        }
    }

    private static ClientTransport openClientTransportWithFallback(
            TransportSupport support,
            TransportResolution resolution,
            int workerThreads) {
        TransportResolution current = resolution;
        while (true) {
            try {
                EventLoopGroup worker = createGroup(support, current.active(), workerThreads);
                return new ClientTransport(current, worker, clientChannelClassFor(support, current.active()));
            } catch (Throwable ex) {
                TransportResolution next = buildRuntimeFallback(support, current, ex);
                if (next == null) {
                    if (ex instanceof Error err) {
                        throw err;
                    }
                    if (ex instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to initialize NIO client EventLoopGroup", ex);
                }
                RUNTIME_FALLBACK.set(new RuntimeFallback(next.requestedMode(), next));
                logFallbackWarnOnce(next);
                current = next;
            }
        }
    }

    private static EventLoopGroup createSingleGroupWithFallback(
            TransportSupport support,
            TransportResolution resolution,
            int threads) {
        TransportResolution current = resolution;
        while (true) {
            try {
                return createGroup(support, current.active(), threads);
            } catch (Throwable ex) {
                TransportResolution next = buildRuntimeFallback(support, current, ex);
                if (next == null) {
                    if (ex instanceof Error err) {
                        throw err;
                    }
                    if (ex instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to initialize NIO EventLoopGroup", ex);
                }
                RUNTIME_FALLBACK.set(new RuntimeFallback(next.requestedMode(), next));
                logFallbackWarnOnce(next);
                current = next;
            }
        }
    }

    private static TransportResolution buildRuntimeFallback(
            TransportSupport support,
            TransportResolution failed,
            Throwable cause) {
        if (failed.active() == TransportKind.IO_URING) {
            TransportKind nextKind = support.isEpollAvailable() ? TransportKind.EPOLL : TransportKind.NIO;
            return new TransportResolution(
                    nextKind,
                    failed.requestedMode(),
                    true,
                    formatCause("io_uring initialization failed", cause));
        }
        if (failed.active() == TransportKind.EPOLL) {
            String prefix = "io_uring".equals(failed.requestedMode())
                    ? "io_uring and epoll initialization failed"
                    : "epoll initialization failed";
            return new TransportResolution(
                    TransportKind.NIO,
                    failed.requestedMode(),
                    true,
                    formatCause(prefix, cause));
        }
        return null;
    }

    private static EventLoopGroup createGroup(TransportSupport support, TransportKind kind, int threads) {
        return switch (kind) {
            case IO_URING -> support.newIoUringGroup(threads);
            case EPOLL -> support.newEpollGroup(threads);
            case NIO -> support.newNioGroup(threads);
        };
    }

    private static Class<? extends ServerChannel> channelClassFor(TransportSupport support, TransportKind kind) {
        return switch (kind) {
            case IO_URING -> support.ioUringServerChannelClass();
            case EPOLL -> support.epollServerChannelClass();
            case NIO -> support.nioServerChannelClass();
        };
    }

    private static Class<? extends SocketChannel> clientChannelClassFor(TransportSupport support, TransportKind kind) {
        return switch (kind) {
            case IO_URING -> support.ioUringClientChannelClass();
            case EPOLL -> support.epollClientChannelClass();
            case NIO -> support.nioClientChannelClass();
        };
    }

    private static void shutdownQuietly(EventLoopGroup group) {
        if (group != null) {
            try {
                group.shutdownGracefully();
            } catch (Throwable ignored) {
                // 降级路径清理半初始化 group，不掩盖原始降级流程
            }
        }
    }

    private static void logFallbackWarnOnce(TransportResolution resolution) {
        String key = resolution.requestedMode() + "|" + resolution.activeName() + "|" + resolution.fallbackReason();
        if (LOGGED_WARNINGS.add(key)) {
            log.warn("Netty transport fallback: requested={}, resolved={}, os={}, arch={}, reason={}",
                    resolution.requestedMode(),
                    resolution.activeName(),
                    System.getProperty("os.name", "unknown"),
                    System.getProperty("os.arch", "unknown"),
                    resolution.fallbackReason());
        }
    }

    static String normalizeRequestedMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "auto" -> "auto";
            case "io_uring", "iouring", "uring" -> "io_uring";
            case "epoll" -> "epoll";
            case "nio" -> "nio";
            default -> sanitizeSingleLine(normalized);
        };
    }

    static String formatCause(String prefix, Throwable cause) {
        if (cause == null) {
            return prefix;
        }
        Throwable target = cause;
        while (target.getMessage() == null && target.getCause() != null && target.getCause() != target) {
            target = target.getCause();
        }
        String detail = target.getMessage();
        if (detail == null || detail.isBlank()) {
            detail = target.getClass().getSimpleName();
        }
        return sanitizeSingleLine(prefix + ": " + detail);
    }

    static String sanitizeSingleLine(String raw) {
        if (raw == null) {
            return "";
        }
        String single = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        while (single.contains("  ")) {
            single = single.replace("  ", " ");
        }
        if (single.length() > MAX_REASON_LENGTH) {
            return single.substring(0, MAX_REASON_LENGTH - 3) + "...";
        }
        return single;
    }

    /** 仅供单元测试注入探测与回退场景。 */
    static void setSupportForTest(TransportSupport support) {
        activeSupport = support == null ? DEFAULT_SUPPORT : support;
        RUNTIME_FALLBACK.set(null);
        LOGGED_WARNINGS.clear();
    }

    /** 仅供单元测试重置运行期回退缓存与告警去重集合。 */
    static void resetForTest() {
        activeSupport = DEFAULT_SUPPORT;
        RUNTIME_FALLBACK.set(null);
        LOGGED_WARNINGS.clear();
    }

    /** 仅供单元测试校验单次 WARN 去重计数。 */
    static int loggedWarningCountForTest() {
        return LOGGED_WARNINGS.size();
    }

    private record RuntimeFallback(String requestedMode, TransportResolution resolution) {
    }

    interface TransportSupport {
        boolean isIoUringAvailable();

        Throwable ioUringUnavailabilityCause();

        EventLoopGroup newIoUringGroup(int threads);

        Class<? extends ServerChannel> ioUringServerChannelClass();

        default Class<? extends SocketChannel> ioUringClientChannelClass() {
            return IOUringSocketChannel.class;
        }

        boolean isEpollAvailable();

        Throwable epollUnavailabilityCause();

        EventLoopGroup newEpollGroup(int threads);

        Class<? extends ServerChannel> epollServerChannelClass();

        default Class<? extends SocketChannel> epollClientChannelClass() {
            return EpollSocketChannel.class;
        }

        EventLoopGroup newNioGroup(int threads);

        Class<? extends ServerChannel> nioServerChannelClass();

        default Class<? extends SocketChannel> nioClientChannelClass() {
            return NioSocketChannel.class;
        }
    }

    private static final class DefaultTransportSupport implements TransportSupport {

        @Override
        public boolean isIoUringAvailable() {
            try {
                return IOUring.isAvailable();
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public Throwable ioUringUnavailabilityCause() {
            try {
                return IOUring.unavailabilityCause();
            } catch (Throwable ex) {
                return ex;
            }
        }

        @Override
        public EventLoopGroup newIoUringGroup(int threads) {
            return threads <= 0 ? new IOUringEventLoopGroup() : new IOUringEventLoopGroup(threads);
        }

        @Override
        public Class<? extends ServerChannel> ioUringServerChannelClass() {
            return IOUringServerSocketChannel.class;
        }

        @Override
        public boolean isEpollAvailable() {
            try {
                return Epoll.isAvailable();
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public Throwable epollUnavailabilityCause() {
            try {
                return Epoll.unavailabilityCause();
            } catch (Throwable ex) {
                return ex;
            }
        }

        @Override
        public EventLoopGroup newEpollGroup(int threads) {
            return threads <= 0 ? new EpollEventLoopGroup() : new EpollEventLoopGroup(threads);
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
