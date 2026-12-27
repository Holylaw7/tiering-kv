package io.tieringkv.network.connection;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.RespCommand;
import io.tieringkv.command.RespRequestParser;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.response.ResponseBatcher;
import io.tieringkv.network.response.ResponseBuffer;
import io.tieringkv.protocol.FastRespCommand;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespEncoder;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespProtocolException;
import io.tieringkv.protocol.RespPush;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.pubsub.ConnectionSubscriber;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageRedirectException;
import io.tieringkv.storage.tiering.BackpressureException;
import io.tieringkv.storage.wal.WalWriteException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * 命令入站处理器（B1 优化）：解析请求 → 分片异步执行 → 环形保序 → 读循环批刷写回；
 * 协议错误写入后关闭连接。
 */
public final class CommandHandler extends ChannelInboundHandlerAdapter {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(CommandHandler.class);
    private static final int START_RING_CAPACITY = 256;
    private static final int START_RING_MASK = START_RING_CAPACITY - 1;
    /** 单连接最大在途流水线命令数（v7.1.0 P0 加固：超限暂停 autoRead 实施背压，回落至一半恢复）。 */
    public static final int DEFAULT_MAX_INFLIGHT_PER_CONNECTION = 4096;
    private static final String SYSPROP_MAX_INFLIGHT = "tieringkv.server.max-inflight-per-connection";

    /** ADR-0404 B2-P0-2：慢消费者出站缓冲硬/软熔断阈值（0 表示关闭熔断仅保留 autoRead 背压）。 */
    public static final String SYSPROP_OUTPUT_HARD_LIMIT = "tieringkv.server.client-output-buffer-hard-limit-bytes";
    public static final String ENV_OUTPUT_HARD_LIMIT = "TIERING_CLIENT_OUTPUT_BUFFER_HARD_LIMIT_BYTES";
    public static final String SYSPROP_PUBSUB_OUTPUT_HARD_LIMIT =
            "tieringkv.server.pubsub-output-buffer-hard-limit-bytes";
    public static final String ENV_PUBSUB_OUTPUT_HARD_LIMIT = "TIERING_PUBSUB_OUTPUT_BUFFER_HARD_LIMIT_BYTES";
    public static final String SYSPROP_OUTPUT_SOFT_LIMIT = "tieringkv.server.client-output-buffer-soft-limit-bytes";
    public static final String ENV_OUTPUT_SOFT_LIMIT = "TIERING_CLIENT_OUTPUT_BUFFER_SOFT_LIMIT_BYTES";
    public static final String SYSPROP_OUTPUT_SOFT_GRACE_MS = "tieringkv.server.client-output-buffer-soft-grace-ms";
    public static final String ENV_OUTPUT_SOFT_GRACE_MS = "TIERING_CLIENT_OUTPUT_BUFFER_SOFT_GRACE_MS";

    public static final long DEFAULT_CLIENT_OUTPUT_HARD_LIMIT_BYTES = 8L * 1024 * 1024;
    public static final long DEFAULT_PUBSUB_OUTPUT_HARD_LIMIT_BYTES = 4L * 1024 * 1024;
    public static final long DEFAULT_CLIENT_OUTPUT_SOFT_LIMIT_BYTES = 512L * 1024;
    public static final long DEFAULT_CLIENT_OUTPUT_SOFT_GRACE_MILLIS = 5_000L;

    private static final long LOG_RATE_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(1L);
    private static final AtomicLong LAST_SLOW_LOG_NANOS = new AtomicLong(0L);
    private static final AtomicLong SUPPRESSED_SLOW_LOGS = new AtomicLong(0L);
    private static final AtomicLong LAST_DISCONNECT_LOG_NANOS = new AtomicLong(0L);
    private static final AtomicLong SUPPRESSED_DISCONNECT_LOGS = new AtomicLong(0L);

    private final CommandEngine engine;
    private final MetricsRegistry metrics;
    private final AtomicInteger activeConnections;
    private final IntSupplier maxClients;
    private final int maxInflightPerConnection;
    private final int resumeInflightWatermark;
    private final long clientOutputHardLimitBytes;
    private final long pubsubOutputHardLimitBytes;
    private final long clientOutputSoftLimitBytes;
    private final long clientOutputSoftGraceMillis;
    private final ResponseSequencer sequencer = new ResponseSequencer();
    private long nextSequence = 1;
    // 原始类型环形时间戳槽位，避免热路径每请求两次 Long 装箱
    private final long[] startSeqRing = new long[START_RING_CAPACITY];
    private final long[] startTimeRing = new long[START_RING_CAPACITY];
    private Map<Long, Long> startTimesOverflow;
    private final Deque<PendingCommand> deferred = new ArrayDeque<>();
    private final Consumer<RespValue> batchOffer = this::offerToBatcher;
    private boolean barrierRunning;
    private boolean reading;
    private boolean inflightPaused;
    private boolean writePaused;
    private boolean sequencerBytesPaused;
    private boolean readPaused;
    private boolean resumeDecodeScheduled;
    private boolean slowDisconnectTriggered;
    private boolean closing;
    /** v7.3.3 M2-P2-05 (D1)：仅当出站零积压且非订阅态发送单条合法大响应时授予临时硬限宽免，下一条积压或恢复可写立即清零。 */
    private long singleResponseHardLimitAllowance;
    private ScheduledFuture<?> softLimitTimer;
    private int inflight;
    private boolean accepted;

    private record PendingCommand(long sequence, Object command) { }

    private ChannelHandlerContext activeCtx;
    private ResponseBatcher batcher;
    private ConnectionContext context;
    private CommandEngine.InlineGetBridge inlineGetBridge;

    private void offerToBatcher(RespValue ready) {
        if (slowDisconnectTriggered || batcher == null) {
            RespEncodedBuf.releaseIfEncoded(ready);
            return;
        }
        ChannelHandlerContext ctx = this.activeCtx;
        if (ctx != null) {
            long hardLimit = effectiveHardLimit();
            if (hardLimit > 0L) {
                long incomingBytes = Math.max(0L, ready.estimatedEncodedBytes());
                long pending = pendingOutboundBytes(ctx);
                if (canGrantSingleResponseAllowance(ctx, pending, incomingBytes, hardLimit)) {
                    singleResponseHardLimitAllowance = incomingBytes + 65_536L;
                } else {
                    singleResponseHardLimitAllowance = 0L;
                    if (pending + incomingBytes >= hardLimit) {
                        RespEncodedBuf.releaseIfEncoded(ready);
                        disconnectSlowClient(ctx, "hard-limit", pending + incomingBytes, hardLimit);
                        return;
                    }
                }
            }
        }
        batcher.offer(ready, false);
        if (ctx != null && !slowDisconnectTriggered) {
            postWriteBackpressure(ctx);
        }
    }

    public CommandHandler(CommandEngine engine, MetricsRegistry metrics) {
        this(engine, metrics, null, null, resolveDefaultMaxInflight());
    }

    public CommandHandler(CommandEngine engine, MetricsRegistry metrics,
                          AtomicInteger activeConnections, IntSupplier maxClients) {
        this(engine, metrics, activeConnections, maxClients, resolveDefaultMaxInflight());
    }

    public CommandHandler(CommandEngine engine, MetricsRegistry metrics,
                          AtomicInteger activeConnections, IntSupplier maxClients,
                          int maxInflightPerConnection) {
        this(engine, metrics, activeConnections, maxClients, maxInflightPerConnection,
                resolveLongLimit(SYSPROP_OUTPUT_HARD_LIMIT, ENV_OUTPUT_HARD_LIMIT,
                        DEFAULT_CLIENT_OUTPUT_HARD_LIMIT_BYTES),
                resolveLongLimit(SYSPROP_PUBSUB_OUTPUT_HARD_LIMIT, ENV_PUBSUB_OUTPUT_HARD_LIMIT,
                        DEFAULT_PUBSUB_OUTPUT_HARD_LIMIT_BYTES),
                resolveLongLimit(SYSPROP_OUTPUT_SOFT_LIMIT, ENV_OUTPUT_SOFT_LIMIT,
                        DEFAULT_CLIENT_OUTPUT_SOFT_LIMIT_BYTES),
                resolveLongLimit(SYSPROP_OUTPUT_SOFT_GRACE_MS, ENV_OUTPUT_SOFT_GRACE_MS,
                        DEFAULT_CLIENT_OUTPUT_SOFT_GRACE_MILLIS));
    }

    public CommandHandler(CommandEngine engine, MetricsRegistry metrics,
                          AtomicInteger activeConnections, IntSupplier maxClients,
                          int maxInflightPerConnection,
                          long clientOutputHardLimitBytes,
                          long pubsubOutputHardLimitBytes,
                          long clientOutputSoftLimitBytes,
                          long clientOutputSoftGraceMillis) {
        this.engine = engine;
        this.metrics = metrics;
        this.activeConnections = activeConnections;
        this.maxClients = maxClients;
        this.maxInflightPerConnection = Math.max(1, maxInflightPerConnection);
        this.resumeInflightWatermark = Math.max(1, this.maxInflightPerConnection / 2);
        this.clientOutputHardLimitBytes = Math.max(0L, clientOutputHardLimitBytes);
        this.pubsubOutputHardLimitBytes = Math.max(0L, pubsubOutputHardLimitBytes);
        this.clientOutputSoftLimitBytes = Math.max(0L, clientOutputSoftLimitBytes);
        this.clientOutputSoftGraceMillis = Math.max(0L, clientOutputSoftGraceMillis);
    }

    static long resolveLongLimit(String propKey, String envKey, long defaultValue) {
        String raw = System.getProperty(propKey);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(envKey);
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= 0L) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认
            }
        }
        return defaultValue;
    }

    static int resolveDefaultMaxInflight() {
        String raw = System.getProperty(SYSPROP_MAX_INFLIGHT);
        if (raw != null && !raw.isBlank()) {
            try {
                int parsed = Integer.parseInt(raw.trim());
                return Math.max(16, Math.min(65_536, parsed));
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认值
            }
        }
        return DEFAULT_MAX_INFLIGHT_PER_CONNECTION;
    }

    int maxInflightPerConnection() {
        return maxInflightPerConnection;
    }

    boolean isReadPaused() {
        return readPaused;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        if (activeConnections != null && maxClients != null) {
            int current = activeConnections.incrementAndGet();
            int limit = maxClients.getAsInt();
            if (limit > 0 && current > limit) {
                activeConnections.decrementAndGet();
                ByteBuf buf = ctx.alloc().buffer();
                RespEncoder.write(buf, new RespError("ERR max number of clients reached"));
                ctx.writeAndFlush(buf).addListener(ChannelFutureListener.CLOSE);
                return;
            }
        }
        accepted = true;
        activeCtx = ctx;
        metrics.connectionOpened();
        context = new ConnectionContext();
        String remote = ctx.channel().remoteAddress() == null
                ? "127.0.0.1:0"
                : ctx.channel().remoteAddress().toString().replaceFirst("^/", "");
        context.registerActive(remote);
        context.subscriber().setDropListener(metrics::pubsubMessagesDropped);
        context.subscriber().setPushListener(() -> {
            if (ctx.channel().isActive()) {
                try {
                    ctx.executor().execute(() -> flushAsyncPubSub(ctx));
                } catch (RuntimeException ignored) {
                    // EventLoop 已关闭时忽略异步唤醒
                }
            }
        });
        ResponseBuffer responseBuffer = new ResponseBuffer(ctx.alloc());
        batcher = new ResponseBatcher(
                responseBuffer, 64,
                buf -> ctx.writeAndFlush(buf, ctx.voidPromise()));
        inlineGetBridge = new CommandEngine.InlineGetBridge(new CommandEngine.InlineGetSink() {
            @Override
            public void writeStringBytes(byte[] value) {
                responseBuffer.appendBulkStringBytes(value);
            }

            @Override
            public void writeStringFromNio(java.nio.ByteBuffer src, int offset, int length) {
                responseBuffer.appendBulkFromNio(src, offset, length);
            }

            @Override
            public void writeEmptyString() {
                responseBuffer.append(RespBulkString.EMPTY, RespVersion.RESP2);
            }

            @Override
            public void writeNullBulk() {
                responseBuffer.append(RespNull.BULK_STRING, context.version());
            }

            @Override
            public void writeWrongType() {
                responseBuffer.append(CommandEngine.WRONGTYPE_RESP, RespVersion.RESP2);
            }

            @Override
            public void writeError(String message) {
                responseBuffer.append(new RespError(message), RespVersion.RESP2);
            }
        });
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (!accepted) {
            return;
        }
        reading = false;
        inflightPaused = false;
        writePaused = false;
        sequencerBytesPaused = false;
        readPaused = false;
        resumeDecodeScheduled = false;
        closing = false;
        singleResponseHardLimitAllowance = 0L;
        activeCtx = null;
        cancelSoftLimitTimer();
        if (activeConnections != null) {
            activeConnections.decrementAndGet();
        }
        clearDeferred();
        sequencer.releaseAll();
        if (startTimesOverflow != null) {
            startTimesOverflow.clear();
        }
        if (context != null) {
            context.subscriber().setPushListener(null);
            context.subscriber().setDropListener(null);
            context.cleanup();
        }
        if (batcher != null) {
            batcher.close();
        }
        metrics.connectionClosed();
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        if (!accepted || slowDisconnectTriggered) {
            return;
        }
        if (ctx.channel().isWritable()) {
            writePaused = false;
            singleResponseHardLimitAllowance = 0L;
            cancelSoftLimitTimer();
            drainDeferred(ctx);
            updateInflightPauseState();
            updateSequencerBytesPauseState();
            updateAutoRead(ctx);
            if (inflight == 0 && !reading && batcher != null) {
                batcher.flush();
            }
        } else {
            onChannelUnwritable(ctx);
        }
        ctx.fireChannelWritabilityChanged();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt == RespDecoder.RESUME_DECODE_EVENT) {
            return;
        }
        if (evt instanceof IdleStateEvent event && event.state() == IdleState.READER_IDLE) {
            // 报告 07 根因收口：存在在途命令、延迟队列、保序滞留、读背压或 Pub/Sub 订阅态时严禁误杀连接
            if (inflight > 0 || !deferred.isEmpty() || sequencer.pendingCount() > 0 || readPaused
                    || (context != null && context.isSubscribed())) {
                return;
            }
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!accepted || closing || slowDisconnectTriggered) {
            return;
        }
        if (msg instanceof FastRespCommand fast) {
            reading = true;
            try {
                if (!ctx.channel().isWritable()) {
                    onChannelUnwritable(ctx);
                    if (slowDisconnectTriggered) {
                        return;
                    }
                }
                long sequence = nextSequence++;
                if (!metrics.accepting()) {
                    rejectShuttingDown(sequence);
                    return;
                }
                boolean barrier = needsSerialBarrier(fast);
                if (writePaused || !deferred.isEmpty() || barrierRunning || (barrier && inflight > 0)) {
                    enqueueDeferred(new PendingCommand(sequence, fast));
                    maybePauseAutoRead(ctx);
                    checkDeferredOverflow(ctx);
                    return;
                }
                if (!barrier && fast.opcode() == FastRespCommand.Opcode.GET
                        && tryHandleInlineGet(ctx, sequence, fast.key())) {
                    postWriteBackpressure(ctx);
                    if (!slowDisconnectTriggered) {
                        maybePauseAutoRead(ctx);
                    }
                    return;
                }
                dispatchFastCommand(ctx, sequence, fast, barrier);
                maybePauseAutoRead(ctx);
            } catch (RespProtocolException e) {
                reading = false;
                writeProtocolErrorAndClose(ctx, e.getMessage());
            } catch (WalWriteException e) {
                writeError(ctx, "ERR " + e.getMessage());
            } catch (BackpressureException e) {
                writeError(ctx, "ERR " + e.getMessage());
            } catch (StorageRedirectException e) {
                writeError(ctx, e.respMessage());
            } catch (OutOfMemoryError oom) {
                reading = false;
                metrics.unexpectedDisconnect();
                handleOutOfMemory(ctx, oom);
            }
            return;
        }
        if (msg instanceof RespValue value) {
            reading = true;
            try {
                if (!ctx.channel().isWritable()) {
                    onChannelUnwritable(ctx);
                    if (slowDisconnectTriggered) {
                        return;
                    }
                }
                RespCommand command;
                ConnectionContext previous = ConnectionContext.current();
                ConnectionContext.attach(context);
                try {
                    command = RespRequestParser.parse(value);
                } finally {
                    ConnectionContext.restore(previous);
                }
                long sequence = nextSequence++;
                if (!metrics.accepting()) {
                    rejectShuttingDown(sequence);
                    return;
                }
                boolean barrier = needsSerialBarrier(command);
                if (writePaused || !deferred.isEmpty() || barrierRunning || (barrier && inflight > 0)) {
                    enqueueDeferred(new PendingCommand(sequence, command));
                    maybePauseAutoRead(ctx);
                    checkDeferredOverflow(ctx);
                    return;
                }
                dispatchCommand(ctx, sequence, command, barrier);
                maybePauseAutoRead(ctx);
            } catch (RespProtocolException e) {
                reading = false;
                writeProtocolErrorAndClose(ctx, e.getMessage());
            } catch (WalWriteException e) {
                writeError(ctx, "ERR " + e.getMessage());
            } catch (BackpressureException e) {
                writeError(ctx, "ERR " + e.getMessage());
            } catch (StorageRedirectException e) {
                writeError(ctx, e.respMessage());
            } catch (OutOfMemoryError oom) {
                reading = false;
                // TD-083：堆耗尽时不能让事件循环线程静默死亡（进程还在、
                // 连接全被重置）。此处关闭连接并记录，交由上层观测/重启。
                metrics.unexpectedDisconnect();
                handleOutOfMemory(ctx, oom);
            }
        } else {
            ctx.fireChannelRead(msg);
        }
    }

    private void rejectShuttingDown(long sequence) {
        metrics.error();
        metrics.requestStarted();
        metrics.requestCompleted(0);
        sequencer.complete(sequence, new RespError("ERR server shutting down"), batchOffer);
        if (!reading && inflight == 0 && batcher != null) {
            batcher.flush();
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        reading = false;
        if (accepted && !closing && !slowDisconnectTriggered && inflight == 0 && batcher != null) {
            batcher.flush();
        }
        if (accepted && !closing && !slowDisconnectTriggered && ctx.channel().isActive()) {
            if (!ctx.channel().isWritable()) {
                onChannelUnwritable(ctx);
            } else if (writePaused) {
                writePaused = false;
                singleResponseHardLimitAllowance = 0L;
                cancelSoftLimitTimer();
                drainDeferred(ctx);
                updateInflightPauseState();
                updateSequencerBytesPauseState();
                updateAutoRead(ctx);
            } else {
                checkSlowClientLimits(ctx);
                if (!slowDisconnectTriggered) {
                    maybeResumeAutoRead(ctx);
                }
            }
        }
        ctx.fireChannelReadComplete();
    }

    /**
     * 事件循环内联执行无冲突热/冷缓存 GET（Wave 11C Round 2 JFR 调优）：
     * <ul>
     *   <li>当 {@code inflight == 0} 时直写连接 {@link ResponseBuffer}，零任务/零队列/零跨线程唤醒/零响应包装；</li>
     *   <li>当 {@code inflight > 0} 时产出响应交由 {@link ResponseSequencer} 严格保序，仍免除跨线程跳转；</li>
     *   <li>目标分片忙碌或冷层需磁盘 I/O 时返回 {@code false}，无缝回落异步分片执行。</li>
     * </ul>
     */
    private boolean tryHandleInlineGet(ChannelHandlerContext ctx, long sequence, byte[] key) {
        long t0 = System.nanoTime();
        if (inflight == 0 && sequencer.canDirectFlush(sequence)) {
            boolean idleBefore = !writePaused
                    && ctx.channel().isWritable()
                    && pendingOutboundBytes(ctx) == 0L
                    && (context == null || !context.isSubscribed());
            batcher.setVersion(context.version());
            drainPubSub(batcher);
            boolean handled;
            try {
                handled = engine.tryExecuteFastGetInline(key, context, inlineGetBridge);
            } catch (Throwable error) {
                metrics.requestStarted();
                metrics.requestCompleted(System.nanoTime() - t0);
                handleInlineFailure(ctx, sequence, error);
                return true;
            }
            if (!handled) {
                return false;
            }
            long hardLimit = effectiveHardLimit();
            if (hardLimit > 0L) {
                long written = batcher.buffer().readableBytes();
                if (idleBefore && written > hardLimit && written <= maxSingleResponseAllowance(hardLimit)) {
                    singleResponseHardLimitAllowance = written + 65_536L;
                } else {
                    singleResponseHardLimitAllowance = 0L;
                }
            }
            sequencer.advanceSingle(sequence);
            batcher.onAppended();
            metrics.requestStarted();
            metrics.requestCompleted(System.nanoTime() - t0);
            return true;
        }
        RespValue value;
        try {
            value = engine.tryExecuteFastGetInlineValue(key, context, true);
        } catch (Throwable error) {
            metrics.requestStarted();
            metrics.requestCompleted(System.nanoTime() - t0);
            handleInlineFailure(ctx, sequence, error);
            return true;
        }
        if (value == null) {
            return false;
        }
        metrics.requestStarted();
        metrics.requestCompleted(System.nanoTime() - t0);
        long hardLimit = effectiveHardLimit();
        if (hardLimit > 0L && sequence != sequencer.nextSequence()) {
            long incomingBytes = Math.max(0L, value.estimatedEncodedBytes());
            long pending = pendingOutboundBytes(ctx);
            if (pending + incomingBytes >= hardLimit) {
                RespEncodedBuf.releaseIfEncoded(value);
                disconnectSlowClient(ctx, "hard-limit", pending + incomingBytes, hardLimit);
                return true;
            }
        }
        batcher.setVersion(context.version());
        drainPubSub(batcher);
        if (slowDisconnectTriggered) {
            RespEncodedBuf.releaseIfEncoded(value);
            return true;
        }
        sequencer.complete(sequence, value, batchOffer);
        return true;
    }

    private void handleInlineFailure(ChannelHandlerContext ctx, long sequence, Throwable error) {
        Outcome outcome = mapFailure(error);
        if (outcome.close()) {
            metrics.error();
            logUnhandledFailure(ctx, error);
        }
        batcher.setVersion(context.version());
        drainPubSub(batcher);
        sequencer.complete(sequence, outcome.value(), batchOffer);
        if (outcome.close()) {
            batcher.flush();
            sequencer.releaseAll();
            ctx.close();
        }
    }

    private boolean needsSerialBarrier(FastRespCommand fast) {
        if (context != null && context.inMulti()) {
            return true;
        }
        return fast.opcode() == FastRespCommand.Opcode.MSET;
    }

    private boolean needsSerialBarrier(RespCommand command) {
        if (context != null && context.inMulti()) {
            return true;
        }
        return io.tieringkv.command.CommandMetadataRegistry.requiresBarrier(command.name(), command.args());
    }

    private void dispatchFastCommand(ChannelHandlerContext ctx,
                                     long sequence,
                                     FastRespCommand fast,
                                     boolean barrier) {
        if (barrier) {
            barrierRunning = true;
        }
        recordStartTime(sequence, System.nanoTime());
        metrics.requestStarted();
        inflight++;
        ConnectionContext previous = ConnectionContext.current();
        ConnectionContext.attach(context);
        try {
            engine.executeFastAsync(fast, true, new FastCompletion(ctx, sequence));
        } finally {
            ConnectionContext.restore(previous);
        }
    }

    private void dispatchCommand(ChannelHandlerContext ctx,
                                 long sequence,
                                 RespCommand command,
                                 boolean barrier) {
        if (barrier) {
            barrierRunning = true;
        }
        if (context != null) {
            context.setLastCommandName(command.name());
        }
        recordStartTime(sequence, System.nanoTime());
        metrics.requestStarted();
        inflight++;
        ConnectionContext previous = ConnectionContext.current();
        ConnectionContext.attach(context);
        try {
            engine.executeAsync(command, new FastCompletion(ctx, sequence));
        } finally {
            ConnectionContext.restore(previous);
        }
    }

    private void enqueueDeferred(PendingCommand pending) {
        deferred.addLast(pending);
        metrics.deferredAdded();
    }

    private PendingCommand pollDeferred() {
        PendingCommand next = deferred.pollFirst();
        if (next != null) {
            metrics.deferredRemoved(1);
        }
        return next;
    }

    private void clearDeferred() {
        int removed = deferred.size();
        if (removed > 0) {
            deferred.clear();
            metrics.deferredRemoved(removed);
        }
    }

    private void drainDeferred(ChannelHandlerContext ctx) {
        if (!metrics.accepting()) {
            while (!deferred.isEmpty() && !slowDisconnectTriggered) {
                PendingCommand next = pollDeferred();
                if (next != null) {
                    rejectShuttingDown(next.sequence());
                }
            }
            return;
        }
        while (!deferred.isEmpty() && !barrierRunning && !writePaused
                && !sequencerBytesPaused && !closing && !slowDisconnectTriggered && ctx.channel().isWritable()
                && (inflight + sequencer.pendingCount()) < maxInflightPerConnection) {
            PendingCommand next = deferred.peekFirst();
            Object cmd = next.command();
            boolean barrier = cmd instanceof FastRespCommand fast
                    ? needsSerialBarrier(fast)
                    : needsSerialBarrier((RespCommand) cmd);
            if (barrier && inflight > 0) {
                return;
            }
            pollDeferred();
            if (cmd instanceof FastRespCommand fast) {
                dispatchFastCommand(ctx, next.sequence(), fast, barrier);
            } else {
                dispatchCommand(ctx, next.sequence(), (RespCommand) cmd, barrier);
            }
            if (barrierRunning) {
                return;
            }
        }
    }

    /** 事件循环内完成：更新指标 → 环形保序 → 批处理写出（零 Outcome/零 Lambda + 全路径释放 RespEncodedBuf）。 */
    private void complete(ChannelHandlerContext ctx, long sequence, RespValue response, Throwable error) {
        long startedAt = takeStartTime(sequence);
        long latencyNanos = startedAt == 0L ? 0L : System.nanoTime() - startedAt;
        metrics.requestCompleted(latencyNanos);
        barrierRunning = false;
        boolean flushNow = --inflight == 0 && !reading;
        if (!ctx.channel().isActive() || closing || slowDisconnectTriggered) {
            RespEncodedBuf.releaseIfEncoded(response);
            clearDeferred();
            sequencer.releaseAll();
            return;
        }
        batcher.setVersion(context.version());
        drainPubSub(batcher);
        if (error == null) {
            if (flushNow && response instanceof RespEncodedBuf encoded
                    && batcher.isBufferEmpty()
                    && sequencer.canDirectFlush(sequence)) {
                long hardLimit = effectiveHardLimit();
                if (hardLimit > 0L) {
                    long pending = pendingOutboundBytes(ctx);
                    long incoming = encoded.encodedBytes();
                    if (canGrantSingleResponseAllowance(ctx, pending, incoming, hardLimit)) {
                        singleResponseHardLimitAllowance = incoming + 65_536L;
                    } else {
                        singleResponseHardLimitAllowance = 0L;
                        if (pending + incoming >= hardLimit) {
                            encoded.release();
                            disconnectSlowClient(ctx, "hard-limit", pending + incoming, hardLimit);
                            return;
                        }
                    }
                }
                sequencer.advanceSingle(sequence);
                batcher.directFlushEncoded(encoded);
            } else {
                sequencer.complete(sequence, response, batchOffer);
                drainExtraFrames(batcher);
                if (!slowDisconnectTriggered && flushNow) {
                    batcher.flush();
                }
            }
            if (slowDisconnectTriggered) {
                return;
            }
            postWriteBackpressure(ctx);
            if (slowDisconnectTriggered) {
                return;
            }
            drainDeferred(ctx);
            maybeResumeAutoRead(ctx);
            return;
        }
        RespEncodedBuf.releaseIfEncoded(response);
        Outcome outcome = mapFailure(error);
        if (outcome.close()) {
            metrics.error();
            logUnhandledFailure(ctx, error);
        }
        sequencer.complete(sequence, outcome.value(), batchOffer);
        if (slowDisconnectTriggered) {
            return;
        }
        if (outcome.close()) {
            batcher.flush();
            sequencer.releaseAll();
            ctx.close();
            return;
        }
        if (flushNow) {
            batcher.flush();
        }
        if (slowDisconnectTriggered) {
            return;
        }
        postWriteBackpressure(ctx);
        if (slowDisconnectTriggered) {
            return;
        }
        drainDeferred(ctx);
        maybeResumeAutoRead(ctx);
    }

    /** 单对象合并异步完成回调与 EventLoop 投递任务，消除每请求 2 个捕获 Lambda 并在停机拒绝时释放池化缓冲。 */
    private final class FastCompletion implements BiConsumer<RespValue, Throwable>, Runnable {
        private final ChannelHandlerContext ctx;
        private final long sequence;
        private RespValue response;
        private Throwable error;

        FastCompletion(ChannelHandlerContext ctx, long sequence) {
            this.ctx = ctx;
            this.sequence = sequence;
        }

        @Override
        public void accept(RespValue response, Throwable error) {
            if (ctx.executor().inEventLoop()) {
                complete(ctx, sequence, response, error);
                return;
            }
            this.response = response;
            this.error = error;
            try {
                ctx.executor().execute(this);
            } catch (RuntimeException rejected) {
                RespEncodedBuf.releaseIfEncoded(response);
                this.response = null;
                throw rejected;
            }
        }

        @Override
        public void run() {
            RespValue r = this.response;
            Throwable e = this.error;
            this.response = null;
            this.error = null;
            complete(ctx, sequence, r, e);
        }
    }

    private void maybePauseAutoRead(ChannelHandlerContext ctx) {
        boolean changed = false;
        if (!inflightPaused
                && (inflight + deferred.size() + sequencer.pendingCount()) >= maxInflightPerConnection) {
            inflightPaused = true;
            changed = true;
        }
        if (!sequencerBytesPaused
                && clientOutputSoftLimitBytes > 0L
                && sequencer.pendingBytes() >= clientOutputSoftLimitBytes) {
            sequencerBytesPaused = true;
            changed = true;
        }
        if (changed) {
            updateAutoRead(ctx);
        }
    }

    private void maybeResumeAutoRead(ChannelHandlerContext ctx) {
        updateInflightPauseState();
        updateSequencerBytesPauseState();
        updateAutoRead(ctx);
    }

    private void updateInflightPauseState() {
        if (inflightPaused
                && (inflight + deferred.size() + sequencer.pendingCount()) <= resumeInflightWatermark) {
            inflightPaused = false;
        }
    }

    private void updateSequencerBytesPauseState() {
        if (sequencerBytesPaused
                && (clientOutputSoftLimitBytes <= 0L
                || sequencer.pendingBytes() <= (clientOutputSoftLimitBytes >>> 1))) {
            sequencerBytesPaused = false;
        }
    }

    private void updateAutoRead(ChannelHandlerContext ctx) {
        boolean shouldPause = inflightPaused || writePaused || sequencerBytesPaused;
        if (shouldPause == readPaused) {
            return;
        }
        if (shouldPause) {
            readPaused = true;
            ctx.channel().config().setAutoRead(false);
        } else if (ctx.channel().isActive()) {
            readPaused = false;
            ctx.channel().config().setAutoRead(true);
            scheduleDecodeResume(ctx);
        }
    }

    private void scheduleDecodeResume(ChannelHandlerContext ctx) {
        if (resumeDecodeScheduled) {
            return;
        }
        resumeDecodeScheduled = true;
        ctx.executor().execute(() -> {
            resumeDecodeScheduled = false;
            if (accepted && !slowDisconnectTriggered && !readPaused
                    && ctx.channel().isActive() && ctx.channel().config().isAutoRead()) {
                ctx.pipeline().fireUserEventTriggered(RespDecoder.RESUME_DECODE_EVENT);
            }
        });
    }

    private void postWriteBackpressure(ChannelHandlerContext ctx) {
        if (!accepted || slowDisconnectTriggered || !ctx.channel().isActive()) {
            return;
        }
        if (!ctx.channel().isWritable()) {
            onChannelUnwritable(ctx);
        } else {
            checkSlowClientLimits(ctx);
        }
    }

    private void onChannelUnwritable(ChannelHandlerContext ctx) {
        if (!accepted || slowDisconnectTriggered) {
            return;
        }
        writePaused = true;
        updateAutoRead(ctx);
        checkSlowClientLimits(ctx);
    }

    private void checkDeferredOverflow(ChannelHandlerContext ctx) {
        long hardLimit = effectiveHardLimit();
        if (hardLimit > 0L && deferred.size() > maxInflightPerConnection * 2) {
            disconnectSlowClient(ctx, "deferred-overflow", pendingOutboundBytes(ctx), hardLimit);
        }
    }

    private long effectiveHardLimit() {
        return (context != null && context.isSubscribed())
                ? pubsubOutputHardLimitBytes
                : clientOutputHardLimitBytes;
    }

    private long pendingOutboundBytes(ChannelHandlerContext ctx) {
        long queued = (batcher == null ? 0L : batcher.buffer().readableBytes())
                + sequencer.pendingBytes();
        if (!ctx.channel().isWritable()) {
            long low = ctx.channel().config().getWriteBufferLowWaterMark();
            return low + ctx.channel().bytesBeforeWritable() + queued;
        }
        long high = ctx.channel().config().getWriteBufferHighWaterMark();
        long beforeUnwritable = ctx.channel().bytesBeforeUnwritable();
        long nettyPending = (high > 0L && beforeUnwritable > 0L && high > beforeUnwritable)
                ? (high - beforeUnwritable)
                : 0L;
        return nettyPending + queued;
    }

    private long maxSingleResponseAllowance(long hardLimit) {
        long legalMax = Math.max(
                io.tieringkv.command.CommandLimits.maxStringBytes() + 65_536L,
                io.tieringkv.command.CommandLimits.maxMultiBulkResponseBytes() + 65_536L);
        return Math.max(hardLimit, legalMax);
    }

    private boolean canGrantSingleResponseAllowance(ChannelHandlerContext ctx,
                                                    long pending,
                                                    long incomingBytes,
                                                    long hardLimit) {
        return pending == 0L
                && !writePaused
                && ctx.channel().isWritable()
                && (context == null || !context.isSubscribed())
                && incomingBytes > hardLimit
                && incomingBytes <= maxSingleResponseAllowance(hardLimit);
    }

    private boolean checkSlowClientLimits(ChannelHandlerContext ctx) {
        if (!accepted || slowDisconnectTriggered) {
            return true;
        }
        long hardLimit = effectiveHardLimit();
        if (hardLimit <= 0L) {
            return false;
        }
        long effectiveLimit = Math.max(hardLimit, singleResponseHardLimitAllowance);
        long pending = pendingOutboundBytes(ctx);
        if (pending >= effectiveLimit) {
            disconnectSlowClient(ctx, "hard-limit", pending, effectiveLimit);
            return true;
        }
        if (!ctx.channel().isWritable()
                && clientOutputSoftLimitBytes > 0L
                && clientOutputSoftGraceMillis > 0L
                && pending >= clientOutputSoftLimitBytes) {
            armSoftLimitTimer(ctx);
        }
        return false;
    }

    private void armSoftLimitTimer(ChannelHandlerContext ctx) {
        if (softLimitTimer != null || !ctx.channel().isActive()) {
            return;
        }
        long pendingNow = pendingOutboundBytes(ctx);
        logRateLimited(LAST_SLOW_LOG_NANOS, SUPPRESSED_SLOW_LOGS, suppressed ->
                OpsStructuredLog.warn(LOG, OpsEventCode.NET_BUDGET_SOFT_EXCEEDED,
                        "Client output buffer exceeded soft limit; grace timer armed",
                        OpsStructuredLog.KV_CONN_ID, context == null ? 0L : context.id(),
                        "pendingBytes", pendingNow,
                        "softLimitBytes", clientOutputSoftLimitBytes,
                        "graceMs", clientOutputSoftGraceMillis,
                        "suppressed", suppressed));
        softLimitTimer = ctx.executor().schedule(() -> {
            softLimitTimer = null;
            if (!accepted || slowDisconnectTriggered || !ctx.channel().isActive()) {
                return;
            }
            if (ctx.channel().isWritable()) {
                return;
            }
            long pending = pendingOutboundBytes(ctx);
            if (pending >= clientOutputSoftLimitBytes) {
                disconnectSlowClient(ctx, "soft-limit", pending, clientOutputSoftLimitBytes);
            } else {
                armSoftLimitTimer(ctx);
            }
        }, clientOutputSoftGraceMillis, TimeUnit.MILLISECONDS);
    }

    private void cancelSoftLimitTimer() {
        if (softLimitTimer != null) {
            softLimitTimer.cancel(false);
            softLimitTimer = null;
        }
    }

    private void disconnectSlowClient(ChannelHandlerContext ctx,
                                      String reason,
                                      long pendingBytes,
                                      long limitBytes) {
        if (slowDisconnectTriggered) {
            return;
        }
        slowDisconnectTriggered = true;
        reading = false;
        singleResponseHardLimitAllowance = 0L;
        cancelSoftLimitTimer();
        metrics.slowClientDisconnected();
        OpsEventCode budgetCode = "soft-limit".equals(reason)
                ? OpsEventCode.NET_BUDGET_SOFT_EXCEEDED
                : OpsEventCode.NET_BUDGET_HARD_KICK;
        logRateLimited(LAST_SLOW_LOG_NANOS, SUPPRESSED_SLOW_LOGS, suppressed ->
                OpsStructuredLog.warn(LOG, budgetCode,
                        "Disconnecting slow client (" + reason + ")",
                        OpsStructuredLog.KV_CONN_ID, context == null ? 0L : context.id(),
                        "reason", reason,
                        "pendingBytes", pendingBytes,
                        "limitBytes", limitBytes,
                        "inflight", inflight,
                        "deferred", deferred.size(),
                        "suppressed", suppressed));
        clearDeferred();
        sequencer.releaseAll();
        if (batcher != null) {
            batcher.close();
        }
        ctx.close();
    }

    private static void logRateLimited(AtomicLong lastNanos,
                                       AtomicLong suppressedCounter,
                                       java.util.function.LongConsumer logger) {
        long now = System.nanoTime();
        long prev = lastNanos.get();
        if (prev != 0L && (now - prev) < LOG_RATE_LIMIT_NANOS) {
            suppressedCounter.incrementAndGet();
            return;
        }
        if (lastNanos.compareAndSet(prev, now)) {
            long suppressed = suppressedCounter.getAndSet(0L);
            logger.accept(suppressed);
        } else {
            suppressedCounter.incrementAndGet();
        }
    }

    private void logUnhandledFailure(ChannelHandlerContext ctx, Throwable error) {
        Throwable root = error instanceof CompletionException && error.getCause() != null
                ? error.getCause()
                : error;
        if (root instanceof RespProtocolException) {
            return;
        }
        metrics.unexpectedDisconnect();
        logRateLimited(LAST_DISCONNECT_LOG_NANOS, SUPPRESSED_DISCONNECT_LOGS, suppressed ->
                LOG.warn("Closing connection due to unhandled command failure channel={} connId={} "
                                + "inflight={} deferred={} (suppressed={})",
                        ctx.channel().remoteAddress(),
                        context == null ? 0L : context.id(),
                        inflight, deferred.size(), suppressed, root));
    }

    private void recordStartTime(long sequence, long nanoTime) {
        int slot = (int) (sequence & START_RING_MASK);
        if (startSeqRing[slot] == 0L) {
            startSeqRing[slot] = sequence;
            startTimeRing[slot] = nanoTime;
            return;
        }
        if (startTimesOverflow == null) {
            startTimesOverflow = new HashMap<>();
        }
        startTimesOverflow.put(sequence, nanoTime);
    }

    private long takeStartTime(long sequence) {
        int slot = (int) (sequence & START_RING_MASK);
        if (startSeqRing[slot] == sequence) {
            long started = startTimeRing[slot];
            startSeqRing[slot] = 0L;
            return started;
        }
        if (startTimesOverflow != null) {
            Long started = startTimesOverflow.remove(sequence);
            return started == null ? 0L : started;
        }
        return 0L;
    }

    private static final byte[] PUBSUB_MESSAGE_BYTES =
            "message".getBytes(StandardCharsets.US_ASCII);

    /** 多频道 SUBSCRIBE/UNSUBSCRIBE 附加确认帧按序输出为独立顶层帧（ADR-0404 B2-P1-12）。 */
    private void drainExtraFrames(ResponseBatcher batcher) {
        if (context == null || slowDisconnectTriggered) {
            return;
        }
        RespValue extra;
        while (!slowDisconnectTriggered && (extra = context.pollExtraFrame()) != null) {
            batcher.offer(extra, false);
        }
    }

    /** 合并后的 EventLoop 异步 Pub/Sub 推送（ADR-0404 B2-P1-8：Dekker 合并 + Pub/Sub 4 MiB 硬限熔断）。 */
    private void flushAsyncPubSub(ChannelHandlerContext ctx) {
        if (!accepted || slowDisconnectTriggered || !ctx.channel().isActive()
                || context == null || batcher == null) {
            return;
        }
        ConnectionSubscriber subscriber = context.subscriber();
        subscriber.clearPushScheduled();
        if (subscriber.isEmpty()) {
            return;
        }
        batcher.setVersion(context.version());
        drainPubSub(batcher);
        if (!slowDisconnectTriggered && inflight == 0 && !reading) {
            batcher.flush();
        }
        if (slowDisconnectTriggered) {
            return;
        }
        postWriteBackpressure(ctx);
        if (slowDisconnectTriggered) {
            return;
        }
        if (!subscriber.isEmpty() && ctx.channel().isActive()) {
            subscriber.schedulePushIfNeeded();
        }
    }

    /** 事件循环内：把连接订阅队列编码为 Push（RESP3）/标准 3 元素 Bulk 数组（RESP2）。 */
    private void drainPubSub(ResponseBatcher batcher) {
        ConnectionSubscriber subscriber = context.subscriber();
        ConnectionSubscriber.Message message;
        while (!slowDisconnectTriggered && (message = subscriber.poll()) != null) {
            RespValue push;
            if (context.version() == RespVersion.RESP3) {
                push = new RespPush("message", List.of(
                        new RespBulkString(message.channel().getBytes(StandardCharsets.UTF_8)),
                        new RespBulkString(message.payload())));
            } else {
                push = new RespArray(List.of(
                        new RespBulkString(PUBSUB_MESSAGE_BYTES),
                        new RespBulkString(message.channel().getBytes(StandardCharsets.UTF_8)),
                        new RespBulkString(message.payload())));
            }
            batcher.offer(push, false);
        }
    }

    private static Outcome mapFailure(Throwable error) {
        Throwable root = error instanceof CompletionException && error.getCause() != null
                ? error.getCause()
                : error;
        if (root instanceof RespProtocolException e) {
            return new Outcome(RespError.protocol(e.getMessage()), true);
        }
        if (root instanceof WalWriteException e) {
            return new Outcome(new RespError("ERR " + e.getMessage()), false);
        }
        if (root instanceof BackpressureException e) {
            return new Outcome(new RespError("ERR " + e.getMessage()), false);
        }
        if (root instanceof StorageRedirectException e) {
            return new Outcome(new RespError(e.respMessage()), false);
        }
        return new Outcome(new RespError("ERR internal error"), true);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        reading = false;
        OutOfMemoryError oom = unwrapCause(cause, OutOfMemoryError.class);
        if (oom != null) {
            metrics.unexpectedDisconnect();
            handleOutOfMemory(ctx, oom);
            return;
        }
        RespProtocolException protocol = unwrapCause(cause, RespProtocolException.class);
        if (protocol != null) {
            writeProtocolErrorAndClose(ctx, protocol.getMessage());
            return;
        }
        metrics.unexpectedDisconnect();
        if (cause instanceof IOException) {
            logRateLimited(LAST_DISCONNECT_LOG_NANOS, SUPPRESSED_DISCONNECT_LOGS, suppressed ->
                    LOG.warn("Unexpected I/O disconnect channel={} connId={} inflight={} deferred={} "
                                    + "cause={} (suppressed={})",
                            ctx.channel().remoteAddress(),
                            context == null ? 0L : context.id(),
                            inflight, deferred.size(), cause.toString(), suppressed));
        } else {
            logRateLimited(LAST_DISCONNECT_LOG_NANOS, SUPPRESSED_DISCONNECT_LOGS, suppressed ->
                    LOG.warn("Unexpected pipeline exception channel={} connId={} inflight={} deferred={} "
                                    + "(suppressed={})",
                            ctx.channel().remoteAddress(),
                            context == null ? 0L : context.id(),
                            inflight, deferred.size(), suppressed, cause));
        }
        ctx.close();
    }

    /** OOM 兜底：记录后关闭连接，避免异常逃逸导致事件循环线程终止。 */
    private static void handleOutOfMemory(ChannelHandlerContext ctx, OutOfMemoryError oom) {
        LOG.error("命令执行期间堆/直接内存耗尽，关闭连接 {}（TD-083）", ctx.channel(), oom);
        ctx.close();
    }

    /** ByteToMessageDecoder 等组件会将异常多层包装（如 DecoderException），此处递归解包目标根因。 */
    private static <T extends Throwable> T unwrapCause(Throwable cause, Class<T> type) {
        Throwable current = cause;
        int guard = 0;
        while (current != null && guard++ < 16) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return null;
    }

    private void writeProtocolErrorAndClose(ChannelHandlerContext ctx, String message) {
        if (closing) {
            return;
        }
        closing = true;
        reading = false;
        clearDeferred();
        sequencer.releaseAll();
        if (batcher != null) {
            batcher.flush();
        }
        ByteBuf buffer = ctx.alloc().buffer();
        RespEncoder.write(buffer, RespError.protocol(message));
        ctx.writeAndFlush(buffer).addListener(ChannelFutureListener.CLOSE);
    }

    /** WAL 失败：返回错误但保持连接（不谎报成功）。 */
    private void writeError(ChannelHandlerContext ctx, String message) {
        ByteBuf buffer = ctx.alloc().buffer();
        RespEncoder.write(buffer, new RespError(message));
        ctx.writeAndFlush(buffer);
    }

    private record Outcome(RespValue value, boolean close) {
    }
}
