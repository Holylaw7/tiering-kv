package io.tieringkv.network.connection;

import io.netty.channel.ChannelInitializer;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateHandler;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespEncoder;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** 连接管道：FlushConsolidation → [可选 TLS] → [可选空闲超时] → RESP 解码/编码 → 命令执行。 */
public final class ConnectionInitializer extends ChannelInitializer<SocketChannel> {

    private static final int EXPLICIT_FLUSH_AFTER_FLUSHES = 256;

    private final CommandEngine engine;
    private final MetricsRegistry metrics;
    private final Supplier<SslContext> sslContextSupplier;
    private final ChannelGroup activeChannels;
    private final AtomicInteger activeConnections;
    private final IntSupplier maxClients;
    private final IntSupplier idleTimeoutSeconds;
    private final boolean fastCommandEnabled;

    public ConnectionInitializer(CommandEngine engine, MetricsRegistry metrics) {
        this(engine, metrics, null, null, null, null, null, RespDecoder.resolveFastCommandEnabled());
    }

    public ConnectionInitializer(CommandEngine engine,
                                 MetricsRegistry metrics,
                                 Supplier<SslContext> sslContextSupplier,
                                 ChannelGroup activeChannels,
                                 AtomicInteger activeConnections,
                                 IntSupplier maxClients,
                                 IntSupplier idleTimeoutSeconds) {
        this(engine, metrics, sslContextSupplier, activeChannels, activeConnections,
                maxClients, idleTimeoutSeconds, RespDecoder.resolveFastCommandEnabled());
    }

    public ConnectionInitializer(CommandEngine engine,
                                 MetricsRegistry metrics,
                                 Supplier<SslContext> sslContextSupplier,
                                 ChannelGroup activeChannels,
                                 AtomicInteger activeConnections,
                                 IntSupplier maxClients,
                                 IntSupplier idleTimeoutSeconds,
                                 boolean fastCommandEnabled) {
        this.engine = engine;
        this.metrics = metrics;
        this.sslContextSupplier = sslContextSupplier;
        this.activeChannels = activeChannels;
        this.activeConnections = activeConnections;
        this.maxClients = maxClients;
        this.idleTimeoutSeconds = idleTimeoutSeconds;
        this.fastCommandEnabled = fastCommandEnabled;
    }

    @Override
    protected void initChannel(SocketChannel channel) {
        if (activeChannels != null) {
            activeChannels.add(channel);
        }
        // B1 + Wave 11A：合并读循环内的出站 flush；异步完成写回由 ResponseBatcher 已批量聚合并直接写出，
        // 避免 consolidateWhenNoReadInProgress=true 额外调度 PromiseTask 抬高单跳 P=1 尾延迟
        channel.pipeline().addLast("flush-consolidation",
                new FlushConsolidationHandler(EXPLICIT_FLUSH_AFTER_FLUSHES, false));
        SslContext sslContext = sslContextSupplier == null ? null : sslContextSupplier.get();
        if (sslContext != null) {
            channel.pipeline().addLast("ssl", sslContext.newHandler(channel.alloc()));
        }
        int timeout = idleTimeoutSeconds == null ? 0 : idleTimeoutSeconds.getAsInt();
        if (timeout > 0) {
            channel.pipeline().addLast("idle-state",
                    new IdleStateHandler(timeout, 0, 0, TimeUnit.SECONDS));
        }
        // 出站事件从调用点向 head 方向传播：Encoder 必须在写入方（command-handler）之前
        channel.pipeline().addLast("resp-encoder", new RespEncoder());
        channel.pipeline().addLast("resp-decoder", RespDecoder.forServerRequests(fastCommandEnabled));
        channel.pipeline().addLast("command-handler",
                new CommandHandler(engine, metrics, activeConnections, maxClients));
    }
}
