package io.tieringkv.cluster.rpc;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.util.concurrent.ScheduledFuture;
import io.tieringkv.cluster.rpc.security.HmacConfig;
import io.tieringkv.cluster.rpc.security.HmacToken;
import io.tieringkv.cluster.rpc.security.RpcSecurityConfig;
import io.tieringkv.cluster.rpc.security.RpcTlsConfig;
import io.tieringkv.cluster.rpc.security.TlsMode;
import io.tieringkv.network.tcp.NettyTransportFactory;

import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Netty RPC 客户端（ADR-0041/0046 + Wave 11A / ADR-0399）：
 * <ul>
 *   <li>经 {@link NettyTransportFactory#openClientTransport(int, String)} 在 Linux 默认启用原生 Epoll，
 *       支持 {@code -Dtieringkv.cluster.rpc.transport=nio} / {@code TIERING_CLUSTER_RPC_TRANSPORT=nio} 独立回退；</li>
 *   <li>单对端连接复用 + {@link FlushConsolidationHandler} 合并 {@code writev} 系统调用；</li>
 *   <li>单 Future {@code PendingCall} + 25ms 周期超时清扫 + {@code channelInactive}/{@code exceptionCaught} 断连快败 +
 *       {@code voidPromise()} 免除每请求 Promise 与全局 {@code Delayer} 定时器开销；</li>
 *   <li>非幂等事务 RPC 跳过多余重试包装，全程非阻塞。</li>
 * </ul>
 */
public final class RpcClient implements AutoCloseable {

    public static final String TRANSPORT_PROPERTY = "tieringkv.cluster.rpc.transport";
    public static final String TRANSPORT_ENV = "TIERING_CLUSTER_RPC_TRANSPORT";

    private static final int EXPLICIT_FLUSH_AFTER_FLUSHES = 256;
    private static final long TIMEOUT_SWEEP_INTERVAL_MILLIS = 25L;
    private static final long CLOSE_TIMEOUT_MILLIS = 5_000L;
    private static final WriteBufferWaterMark DEFAULT_WATER_MARK =
            new WriteBufferWaterMark(64 * 1024, 512 * 1024);

    private final EventLoopGroup group;
    private final Class<? extends SocketChannel> channelClass;
    private final String transportName;
    private final RpcSecurityConfig security;
    private final RpcTlsConfig tlsConfig;
    private final HmacConfig hmacConfig;
    private final Map<InetSocketAddress, Channel> channels = new ConcurrentHashMap<>();
    private final Map<InetSocketAddress, CompletableFuture<Channel>> connecting =
            new ConcurrentHashMap<>();
    private final Map<Long, PendingCall> pending = new ConcurrentHashMap<>();
    private final ScheduledFuture<?> timeoutSweeper;
    private final AtomicBoolean closed = new AtomicBoolean();

    private static final class PendingCall extends CompletableFuture<RpcFrame> {
        final Channel channel;
        final long deadlineNanos;
        final long timeoutMillis;

        PendingCall(Channel channel, long deadlineNanos, long timeoutMillis) {
            this.channel = channel;
            this.deadlineNanos = deadlineNanos;
            this.timeoutMillis = timeoutMillis;
        }
    }

    public RpcClient() {
        this(RpcSecurityConfig.disabled());
    }

    public RpcClient(RpcSecurityConfig security) {
        this(security, null, null);
    }

    public RpcClient(RpcSecurityConfig security, RpcTlsConfig tlsConfig, HmacConfig hmacConfig) {
        this.security = security;
        this.tlsConfig = tlsConfig;
        this.hmacConfig = hmacConfig;
        NettyTransportFactory.ClientTransport transport =
                NettyTransportFactory.openClientTransport(0, resolveTransportOverride());
        this.group = transport.workerGroup();
        this.channelClass = transport.channelClass();
        this.transportName = transport.resolution().activeName();
        this.timeoutSweeper = group.next().scheduleAtFixedRate(
                this::sweepTimeouts,
                TIMEOUT_SWEEP_INTERVAL_MILLIS,
                TIMEOUT_SWEEP_INTERVAL_MILLIS,
                TimeUnit.MILLISECONDS);
    }

    /** 解析集群内部 RPC 传输覆盖模式：优先 {@code -Dtieringkv.cluster.rpc.transport}，其次环境变量。 */
    static String resolveTransportOverride() {
        String prop = System.getProperty(TRANSPORT_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv(TRANSPORT_ENV);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return null;
    }

    /** 当前实际生效的传输名称（{@code epoll} / {@code nio} / {@code io_uring}）。 */
    public String transportName() {
        return transportName;
    }

    /** 当前在途等待响应的请求数（供观测与证伪测试断言零泄漏）。 */
    int pendingCount() {
        return pending.size();
    }

    /** 发送请求；连接失败/超时按 retries 次数重试（仅幂等消息）。 */
    public CompletableFuture<RpcFrame> call(InetSocketAddress address, RpcFrame frame,
                                            long timeoutMillis, int retries) {
        return doCall(address, frame, timeoutMillis, retries);
    }

    private CompletableFuture<RpcFrame> doCall(InetSocketAddress address, RpcFrame frame,
                                               long timeoutMillis, int retries) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new ClosedChannelException());
        }
        Channel channel = channels.get(address);
        if (channel != null && channel.isActive()) {
            return sendOnChannel(address, channel, frame, timeoutMillis, retries);
        }
        CompletableFuture<Channel> connectFuture = connectAsync(address);
        CompletableFuture<RpcFrame> out = new CompletableFuture<>();
        connectFuture.whenComplete((ch, connectErr) -> {
            if (connectErr != null || ch == null) {
                if (frame.type().idempotent() && retries > 0 && !closed.get()) {
                    retry(address, frame, timeoutMillis, retries - 1)
                            .whenComplete((r, e) -> completeFuture(out, r, e));
                } else {
                    out.completeExceptionally(
                            connectErr != null ? connectErr : new ClosedChannelException());
                }
                return;
            }
            sendOnChannel(address, ch, frame, timeoutMillis, retries)
                    .whenComplete((r, e) -> completeFuture(out, r, e));
        });
        return out;
    }

    private CompletableFuture<RpcFrame> sendOnChannel(InetSocketAddress address, Channel channel,
                                                      RpcFrame frame, long timeoutMillis,
                                                      int retries) {
        long effectiveTimeout = Math.max(1L, timeoutMillis);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeout);
        PendingCall call = new PendingCall(channel, deadlineNanos, effectiveTimeout);
        long requestId = frame.requestId();
        pending.put(requestId, call);
        // Dekker 二次检查：防止 channelInactive 先于 pending.put 发生导致请求悬挂至超时
        if (closed.get() || !channel.isActive()) {
            if (pending.remove(requestId, call)) {
                call.completeExceptionally(new ClosedChannelException());
            }
        } else {
            // voidPromise 省去每请求 DefaultChannelPromise；底层写失败触发 exceptionCaught -> close -> channelInactive 快败
            channel.writeAndFlush(frame, channel.voidPromise());
        }
        if (!frame.type().idempotent() || retries <= 0) {
            return call;
        }
        CompletableFuture<RpcFrame> withRetry = new CompletableFuture<>();
        call.whenComplete((result, error) -> {
            if (error == null) {
                withRetry.complete(result);
            } else if (!closed.get()) {
                retry(address, frame, timeoutMillis, retries - 1)
                        .whenComplete((retryRes, retryErr) -> completeFuture(withRetry, retryRes, retryErr));
            } else {
                withRetry.completeExceptionally(error);
            }
        });
        return withRetry;
    }

    private static void completeFuture(CompletableFuture<RpcFrame> target, RpcFrame result, Throwable error) {
        if (error != null) {
            target.completeExceptionally(error);
        } else {
            target.complete(result);
        }
    }

    private CompletableFuture<RpcFrame> retry(InetSocketAddress address, RpcFrame frame,
                                              long timeoutMillis, int retries) {
        RpcFrame retryFrame = RpcFrame.wrapOwned(RequestId.next().value(),
                frame.type(), frame.rawPayload());
        return doCall(address, retryFrame, timeoutMillis, retries);
    }

    private void sweepTimeouts() {
        if (pending.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        for (Map.Entry<Long, PendingCall> entry : pending.entrySet()) {
            PendingCall call = entry.getValue();
            if (now - call.deadlineNanos >= 0L && pending.remove(entry.getKey(), call)) {
                call.completeExceptionally(new TimeoutException(
                        "RPC request " + entry.getKey() + " timed out after " + call.timeoutMillis + "ms"));
            }
        }
    }

    private void failPendingForChannel(Channel dead, Throwable cause) {
        if (pending.isEmpty()) {
            return;
        }
        for (Map.Entry<Long, PendingCall> entry : pending.entrySet()) {
            PendingCall call = entry.getValue();
            if (call.channel == dead && pending.remove(entry.getKey(), call)) {
                call.completeExceptionally(cause);
            }
        }
    }

    /** 异步获取或发起建连（不阻塞调用线程/事件循环）。 */
    private CompletableFuture<Channel> connectAsync(InetSocketAddress address) {
        Channel channel = channels.get(address);
        if (channel != null && channel.isActive()) {
            return CompletableFuture.completedFuture(channel);
        }
        CompletableFuture<Channel> pendingConnect = connecting.get(address);
        if (pendingConnect != null) {
            return pendingConnect;
        }
        synchronized (connecting) {
            if (closed.get()) {
                return CompletableFuture.failedFuture(new ClosedChannelException());
            }
            channel = channels.get(address);
            if (channel != null && channel.isActive()) {
                return CompletableFuture.completedFuture(channel);
            }
            pendingConnect = connecting.get(address);
            if (pendingConnect != null) {
                return pendingConnect;
            }
            pendingConnect = connect(address);
            connecting.put(address, pendingConnect);
            CompletableFuture<Channel> registered = pendingConnect;
            registered.whenComplete((c, e) -> connecting.remove(address, registered));
            return registered;
        }
    }

    private CompletableFuture<Channel> connect(InetSocketAddress address) {
        CompletableFuture<Channel> future = new CompletableFuture<>();
        try {
            Bootstrap bootstrap = new Bootstrap()
                    .group(group)
                    .channel(channelClass)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .option(ChannelOption.SO_KEEPALIVE, true)
                    .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .option(ChannelOption.WRITE_BUFFER_WATER_MARK, DEFAULT_WATER_MARK)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast("flush-consolidation",
                                    new FlushConsolidationHandler(EXPLICIT_FLUSH_AFTER_FLUSHES, true));
                            if (security.sslEnabled() || tlsConfig != null) {
                                try {
                                    SslContextBuilder builder = SslContextBuilder.forClient();
                                    if (tlsConfig != null) {
                                        Path trust = tlsConfig.mode() == TlsMode.MUTUAL
                                                ? tlsConfig.caFile()
                                                : tlsConfig.serverCertFile();
                                        builder.trustManager(trust.toFile());
                                        if (tlsConfig.mode() == TlsMode.MUTUAL) {
                                            builder.keyManager(
                                                    tlsConfig.clientCertFile().toFile(),
                                                    tlsConfig.clientKeyFile().toFile());
                                        }
                                    } else {
                                        builder.trustManager(security.certFile().toFile());
                                    }
                                    SslContext clientContext = builder.build();
                                    ch.pipeline().addLast("ssl",
                                            clientContext.newHandler(ch.alloc(),
                                                    address.getHostName(), address.getPort()));
                                } catch (Exception e) {
                                    throw new IllegalStateException(
                                            "failed to load TLS trust store", e);
                                }
                            }
                            ch.pipeline()
                                    .addLast("decoder", new RpcCodec.Decoder())
                                    .addLast("encoder", new RpcCodec.Encoder())
                                    .addLast("handler", new ResponseHandler(address));
                            if (hmacConfig != null) {
                                ch.pipeline().addLast("authSender",
                                        new ChannelInboundHandlerAdapter() {
                                            @Override
                                            public void channelActive(ChannelHandlerContext ctx) {
                                                String token = HmacToken.issue(
                                                        hmacConfig.clientId(),
                                                        System.currentTimeMillis(),
                                                        Long.toHexString(RequestId.next().value()),
                                                        hmacConfig.keys().get(0));
                                                ctx.writeAndFlush(RpcFrame.wrapOwned(
                                                        RequestId.next().value(),
                                                        RpcMessageType.AUTH,
                                                        token.getBytes(StandardCharsets.UTF_8)));
                                                ctx.fireChannelActive();
                                            }
                                        });
                            } else if (security.authenticationEnabled()) {
                                ch.pipeline().addLast("authSender",
                                        new ChannelInboundHandlerAdapter() {
                                            @Override
                                            public void channelActive(ChannelHandlerContext ctx) {
                                                String payload = security.authToken() + "|"
                                                        + security.authExpiryMillis();
                                                ctx.writeAndFlush(RpcFrame.wrapOwned(
                                                        RequestId.next().value(),
                                                        RpcMessageType.AUTH,
                                                        payload.getBytes(StandardCharsets.UTF_8)));
                                                ctx.fireChannelActive();
                                            }
                                        });
                            }
                            // connect 必须在 authSender 之后：channelActive 先发 AUTH 再完成连接
                            ch.pipeline().addLast("connect",
                                    new ConnectHandler(address, future));
                        }
                    });
            bootstrap.connect(address).addListener(f -> {
                if (!f.isSuccess()) {
                    future.completeExceptionally(f.cause());
                }
            });
        } catch (Exception e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    public int connectionCount() {
        return (int) channels.values().stream().filter(Channel::isActive).count();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        timeoutSweeper.cancel(false);
        ClosedChannelException closedEx = new ClosedChannelException();
        for (Map.Entry<Long, PendingCall> entry : pending.entrySet()) {
            if (pending.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().completeExceptionally(closedEx);
            }
        }
        synchronized (connecting) {
            for (CompletableFuture<Channel> connectFuture : connecting.values()) {
                connectFuture.completeExceptionally(closedEx);
            }
            connecting.clear();
        }
        try {
            for (Channel channel : channels.values()) {
                try {
                    channel.close().await(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            channels.clear();
        } finally {
            group.shutdownGracefully();
        }
    }

    private final class ConnectHandler extends ChannelInboundHandlerAdapter {
        private final InetSocketAddress address;
        private final CompletableFuture<Channel> future;

        private ConnectHandler(InetSocketAddress address, CompletableFuture<Channel> future) {
            this.address = address;
            this.future = future;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            if (closed.get()) {
                ctx.close();
                future.completeExceptionally(new ClosedChannelException());
                return;
            }
            channels.put(address, ctx.channel());
            future.complete(ctx.channel());
            ctx.fireChannelActive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            future.completeExceptionally(cause);
            ctx.close();
        }
    }

    private final class ResponseHandler extends SimpleChannelInboundHandler<RpcFrame> {
        private final InetSocketAddress address;

        private ResponseHandler(InetSocketAddress address) {
            this.address = address;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, RpcFrame response) {
            PendingCall call = pending.remove(response.requestId());
            if (call != null) {
                call.complete(response);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            Channel dead = ctx.channel();
            channels.remove(address, dead);
            failPendingForChannel(dead, new ClosedChannelException());
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Channel dead = ctx.channel();
            channels.remove(address, dead);
            failPendingForChannel(dead, cause);
            ctx.fireExceptionCaught(cause);
            ctx.close();
        }
    }
}
