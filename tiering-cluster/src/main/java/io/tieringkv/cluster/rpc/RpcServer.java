package io.tieringkv.cluster.rpc;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.tieringkv.cluster.rpc.security.HmacAuthInterceptor;
import io.tieringkv.cluster.rpc.security.HmacConfig;
import io.tieringkv.cluster.rpc.security.NonceCache;
import io.tieringkv.cluster.rpc.security.RpcAuthInterceptor;
import io.tieringkv.cluster.rpc.security.RpcSecurityConfig;
import io.tieringkv.cluster.rpc.security.RpcTlsConfig;
import io.tieringkv.cluster.rpc.security.TlsMode;
import io.tieringkv.cluster.rpc.security.TokenBucket;
import io.tieringkv.network.tcp.NettyTransportFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Netty RPC 服务端（ADR-0041 + Wave 11A / ADR-0399）：
 * Linux 自动启用原生 Epoll + {@link FlushConsolidationHandler} 合并写回 + 同步快路径免除冗余 Future。
 */
public final class RpcServer implements AutoCloseable {

    private static final int DEFAULT_BACKLOG = 4096;
    private static final int EXPLICIT_FLUSH_AFTER_FLUSHES = 256;
    private static final long CLOSE_TIMEOUT_MILLIS = 5_000L;
    private static final WriteBufferWaterMark DEFAULT_WATER_MARK =
            new WriteBufferWaterMark(64 * 1024, 512 * 1024);

    private final int port;
    private final RpcSecurityConfig security;
    private final RpcTlsConfig tlsConfig;
    private final HmacConfig hmacConfig;
    private volatile EventLoopGroup boss;
    private volatile EventLoopGroup worker;
    private volatile String transportName;
    private volatile Function<RpcFrame, RpcFrame> handler;
    private volatile Function<RpcFrame, CompletableFuture<RpcFrame>> asyncHandler;
    private volatile Function<RpcFrame, Object> fastDispatcher;
    private volatile TokenBucket rateLimiter;
    private SslContext sslContext;
    private volatile Channel channel;

    public RpcServer(int port) {
        this(port, RpcSecurityConfig.disabled());
    }

    public RpcServer(int port, RpcSecurityConfig security) {
        this(port, security, null, null);
    }

    public RpcServer(int port, RpcSecurityConfig security,
                     RpcTlsConfig tlsConfig, HmacConfig hmacConfig) {
        this.port = port;
        this.security = security;
        this.tlsConfig = tlsConfig;
        this.hmacConfig = hmacConfig;
    }

    public void start() throws InterruptedException {
        try {
            NettyTransportFactory.ServerTransport transport =
                    NettyTransportFactory.openServerTransport(
                            1, RpcClient.defaultRpcWorkerThreads(), RpcClient.resolveTransportOverride());
            this.transportName = transport.resolution().activeName();
            this.boss = transport.bossGroup();
            this.worker = transport.workerGroup();
            if (security.sslEnabled() || tlsConfig != null) {
                try {
                    Path cert = tlsConfig != null ? tlsConfig.serverCertFile()
                            : security.certFile();
                    Path key = tlsConfig != null ? tlsConfig.serverKeyFile()
                            : security.keyFile();
                    SslContextBuilder builder = SslContextBuilder.forServer(
                            cert.toFile(), key.toFile());
                    if (tlsConfig != null && tlsConfig.mode() == TlsMode.MUTUAL) {
                        builder.trustManager(tlsConfig.caFile().toFile())
                                .clientAuth(io.netty.handler.ssl.ClientAuth.REQUIRE);
                    }
                    sslContext = builder.build();
                } catch (Exception e) {
                    throw new IllegalStateException("failed to load TLS certificate", e);
                }
            }
            if (security.rateLimitEnabled()) {
                rateLimiter = new TokenBucket(security.rateLimitQps());
            }
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(boss, worker)
                    .channel(transport.serverChannelClass())
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .option(ChannelOption.SO_BACKLOG, DEFAULT_BACKLOG)
                    .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, DEFAULT_WATER_MARK)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast("flush-consolidation",
                                    new FlushConsolidationHandler(EXPLICIT_FLUSH_AFTER_FLUSHES, false));
                            if (sslContext != null) {
                                ch.pipeline().addLast("ssl", sslContext.newHandler(ch.alloc()));
                            }
                            ch.pipeline()
                                    .addLast("decoder", new RpcCodec.Decoder())
                                    .addLast("encoder", new RpcCodec.Encoder());
                            if (hmacConfig != null) {
                                ch.pipeline().addLast("auth", new HmacAuthInterceptor(
                                        hmacConfig, NonceCache.defaults()));
                            } else if (security.authenticationEnabled()) {
                                ch.pipeline().addLast("auth", new RpcAuthInterceptor(
                                        security.authToken(), security.authExpiryMillis()));
                            }
                            ch.pipeline().addLast("handler", new Handler());
                        }
                    });
            channel = bootstrap.bind(port).sync().channel();
        } catch (Throwable t) {
            close();
            throw t;
        }
    }

    public void handler(Function<RpcFrame, RpcFrame> handler) {
        this.handler = handler;
    }

    /** 异步处理器（ADR-0099）：长耗时操作（如 Raft 提案）不阻塞事件循环。 */
    public void asyncHandler(
            Function<RpcFrame, CompletableFuture<RpcFrame>> handler) {
        this.asyncHandler = handler;
    }

    /**
     * 包内混合快慢分发器（Wave 11A / ADR-0399）：
     * 同步非阻塞 RPC 直接返回 {@link RpcFrame}（零 {@link CompletableFuture} 分配），
     * 阻塞型 I/O RPC 返回 {@link CompletableFuture} 异步写回。
     */
    void fastDispatch(Function<RpcFrame, Object> dispatcher) {
        this.fastDispatcher = dispatcher;
    }

    public String transportName() {
        String current = transportName;
        return current != null
                ? current
                : NettyTransportFactory.resolve(RpcClient.resolveTransportOverride()).activeName();
    }

    public int boundPort() {
        return ((InetSocketAddress) channel.localAddress()).getPort();
    }

    @Override
    public void close() {
        Channel activeChannel = channel;
        channel = null;
        EventLoopGroup activeBoss = boss;
        boss = null;
        EventLoopGroup activeWorker = worker;
        worker = null;
        try {
            if (activeChannel != null) {
                try {
                    activeChannel.close().await(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        } finally {
            if (activeBoss != null) {
                activeBoss.shutdownGracefully();
            }
            if (activeWorker != null) {
                activeWorker.shutdownGracefully();
            }
        }
    }

    private final class Handler extends SimpleChannelInboundHandler<RpcFrame> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, RpcFrame request) {
            TokenBucket bucket = rateLimiter;
            if (bucket != null && !bucket.tryAcquire()) {
                ctx.writeAndFlush(RpcFrame.wrapOwned(request.requestId(),
                        RpcMessageType.ERROR, RpcAuthInterceptor.RATE_LIMIT), ctx.voidPromise());
                return;
            }
            Function<RpcFrame, Object> fast = fastDispatcher;
            if (fast != null) {
                Object outcome;
                try {
                    outcome = fast.apply(request);
                } catch (Throwable error) {
                    ctx.writeAndFlush(errorFrame(request, error), ctx.voidPromise());
                    return;
                }
                if (outcome instanceof RpcFrame syncFrame) {
                    ctx.writeAndFlush(syncFrame, ctx.voidPromise());
                    return;
                }
                if (outcome instanceof CompletableFuture<?> rawFuture) {
                    @SuppressWarnings("unchecked")
                    CompletableFuture<RpcFrame> response = (CompletableFuture<RpcFrame>) rawFuture;
                    writeFutureResponse(ctx, request, response);
                    return;
                }
                ctx.writeAndFlush(errorFrame(request, null), ctx.voidPromise());
                return;
            }
            Function<RpcFrame, RpcFrame> current = handler;
            Function<RpcFrame, CompletableFuture<RpcFrame>> async = asyncHandler;
            if (current == null && async == null) {
                ctx.close();
                return;
            }
            if (async != null) {
                CompletableFuture<RpcFrame> response;
                try {
                    response = async.apply(request);
                } catch (Throwable error) {
                    ctx.writeAndFlush(errorFrame(request, error), ctx.voidPromise());
                    return;
                }
                writeFutureResponse(ctx, request, response);
                return;
            }
            ctx.writeAndFlush(current.apply(request), ctx.voidPromise());
        }

        private void writeFutureResponse(ChannelHandlerContext ctx,
                                         RpcFrame request,
                                         CompletableFuture<RpcFrame> response) {
            if (response == null) {
                ctx.writeAndFlush(errorFrame(request, null), ctx.voidPromise());
                return;
            }
            if (response.isDone() && !response.isCompletedExceptionally()) {
                RpcFrame frame = response.getNow(null);
                ctx.writeAndFlush(frame != null ? frame : errorFrame(request, null), ctx.voidPromise());
                return;
            }
            response.whenComplete((frame, error) -> {
                if (error != null || frame == null) {
                    ctx.writeAndFlush(errorFrame(request, error), ctx.voidPromise());
                } else {
                    ctx.writeAndFlush(frame, ctx.voidPromise());
                }
            });
        }

        private static RpcFrame errorFrame(RpcFrame request, Throwable error) {
            String message = error == null ? "async handler failure"
                    : error.getMessage() == null
                    ? error.getClass().getSimpleName() : error.getMessage();
            return RpcFrame.wrapOwned(request.requestId(), RpcMessageType.ERROR,
                    message.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }
}
