package io.tieringkv.command;

import io.tieringkv.execution.BatchableShardTask;
import io.tieringkv.execution.CommandExecutor;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.protocol.FastRespCommand;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.AbstractStorageDecorator;
import io.tieringkv.storage.ColdReadOptions;
import io.tieringkv.storage.ColdValueCopier;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.WriteOp;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.BatchWriteRequest;
import io.tieringkv.storage.memory.Mutation;
import io.tieringkv.storage.tiering.TieringStorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.Locale;
import java.util.function.BiConsumer;

/**
 * 命令执行引擎：注册表查找 + 命令执行。
 * Phase 1 为连接事件循环内同步执行（单连接有序）；key 分片线程池在 Phase 7 落地。
 */
public final class CommandEngine {

    /** 无参命令 key 字节缓存（ADR-0330，TD-020）：PING/ECHO 等每请求
     *  不再分配新 byte[]。 */
    private static final Map<String, byte[]> COMMAND_KEYS =
            new ConcurrentHashMap<>();

    /** OOM 语义与 Redis 对齐：内存超限时拒绝写命令，读命令继续服务。 */
    public static final String OOM_ERROR =
            "OOM command not allowed when used memory > 'maxmemory'.";
    private static final RespSimpleString QUEUED = new RespSimpleString("QUEUED");
    private static final RespSimpleString OK = new RespSimpleString("OK");
    private static final RespInteger INT_ONE = new RespInteger(1);
    private static final RespInteger INT_ZERO = new RespInteger(0);
    private static final RespError OOM_RESP = new RespError(OOM_ERROR);
    private static final RespError SERVER_BUSY = new RespError("ERR server busy or shutting down");
    /** 预建 WRONGTYPE 响应单例，免除复合类型误读时重复分配。 */
    public static final RespError WRONGTYPE_RESP = TypeSupport.wrongType();
    /**
     * 冷读零拷贝直写响应缓冲单例回调（Wave 11C / ADR-0401）：
     * 严格在 {@code BlockCache} 分片悲观 {@code StampedLock.readLock()} 内完成原地 3 字节
     * {@code TypedValueCodec} 类型校验与 Netty 池化 {@code ByteBuf} 直写，零堆值数组分配、零堆外视图逃逸。
     */
    private static final ColdValueCopier<RespValue> COLD_RESP_COPIER = (src, offset, length) -> {
        if (length == 0) {
            return RespBulkString.EMPTY;
        }
        if (TypedValueCodec.isTyped(src, offset, length)) {
            return TypeSupport.wrongType();
        }
        if (TypedValueCodec.isEscapedString(src, offset, length)) {
            offset += 3;
            length -= 3;
            if (length == 0) {
                return RespBulkString.EMPTY;
            }
        }
        return RespEncodedBuf.encodeBulkStringFromNio(src, offset, length);
    };
    private static final ColdValueCopier<RespValue> COLD_HEAP_RESP_COPIER = (src, offset, length) -> {
        if (length == 0) {
            return RespBulkString.EMPTY;
        }
        if (TypedValueCodec.isTyped(src, offset, length)) {
            return TypeSupport.wrongType();
        }
        if (TypedValueCodec.isEscapedString(src, offset, length)) {
            offset += 3;
            length -= 3;
            if (length == 0) {
                return RespBulkString.EMPTY;
            }
        }
        byte[] copy = new byte[length];
        src.get(offset, copy, 0, length);
        return new RespBulkString(copy);
    };

    /**
     * 事件循环内联直写响应缓冲回调抽象（严守 {@code PackageBoundaryTest}：{@code command} 层不依赖 {@code network}）。
     */
    public interface InlineGetSink {
        void writeStringBytes(byte[] value);
        void writeStringFromNio(java.nio.ByteBuffer src, int offset, int length);
        void writeEmptyString();
        void writeNullBulk();
        void writeWrongType();
        void writeError(String message);
    }

    /** 每连接复用 1 个的内联直写桥接器：零 Lambda / 零 {@code RespBulkString} / 零 {@code RespEncodedBuf} 分配。 */
    public static final class InlineGetBridge
            implements java.util.function.Function<byte[], Object>, ColdValueCopier<Object> {
        private static final Object WRITTEN = new Object();
        private static final Object NOT_FOUND = new Object();
        private final InlineGetSink sink;

        public InlineGetBridge(InlineGetSink sink) {
            this.sink = sink;
        }

        @Override
        public Object apply(byte[] hotValue) {
            if (hotValue.length == 0) {
                sink.writeEmptyString();
            } else if (TypedValueCodec.typeOf(hotValue) != ValueType.STRING) {
                sink.writeWrongType();
            } else {
                byte[] decoded = TypedValueCodec.decodeString(hotValue);
                if (decoded.length == 0) {
                    sink.writeEmptyString();
                } else {
                    sink.writeStringBytes(decoded);
                }
            }
            return WRITTEN;
        }

        @Override
        public Object copyLiveValue(java.nio.ByteBuffer src, int offset, int length) {
            if (length == 0) {
                sink.writeEmptyString();
            } else if (TypedValueCodec.isTyped(src, offset, length)) {
                sink.writeWrongType();
            } else {
                if (TypedValueCodec.isEscapedString(src, offset, length)) {
                    offset += 3;
                    length -= 3;
                }
                if (length == 0) {
                    sink.writeEmptyString();
                } else {
                    sink.writeStringFromNio(src, offset, length);
                }
            }
            return WRITTEN;
        }
    }

    private final CommandRegistry registry;
    private final StorageEngine storage;
    /** 剥离纯写侧透传装饰器（TieringStorageEngine / VectorIndexSyncStorageEngine）后的直读目标，消除递归装饰器内联与虚派发开销。 */
    private final StorageEngine directReadStorage;
    private final CommandExecutor executor;
    private final java.util.function.BooleanSupplier memoryPressure;
    private final AclPolicy aclPolicy;
    private final SlowLog slowLog;
    private final boolean standardGet;
    private final boolean standardSet;
    private final boolean standardDel;
    private final boolean standardMset;
    private final boolean coldZeroCopyEnabled;
    private final TxnBarrier txnBarrier;

    public CommandEngine(CommandRegistry registry, StorageEngine storage) {
        this(registry, storage, null, null, null, null);
    }

    public CommandEngine(CommandRegistry registry, StorageEngine storage, AclPolicy aclPolicy) {
        this(registry, storage, null, null, aclPolicy, null);
    }

    public CommandEngine(CommandRegistry registry, StorageEngine storage, KeyShardExecutor executor) {
        this(registry, storage, executor, null, null, null);
    }

    /**
     * @param memoryPressure 内存压力探针；返回 true 时拒绝写命令（可为 null）
     */
    public CommandEngine(CommandRegistry registry, StorageEngine storage,
                         KeyShardExecutor executor,
                         java.util.function.BooleanSupplier memoryPressure) {
        this(registry, storage, executor, memoryPressure, null, null);
    }

    public CommandEngine(CommandRegistry registry, StorageEngine storage,
                         KeyShardExecutor executor,
                         java.util.function.BooleanSupplier memoryPressure,
                         AclPolicy aclPolicy) {
        this(registry, storage, executor, memoryPressure, aclPolicy, null);
    }

    public CommandEngine(CommandRegistry registry, StorageEngine storage,
                         KeyShardExecutor executor,
                         java.util.function.BooleanSupplier memoryPressure,
                         AclPolicy aclPolicy,
                         SlowLog slowLog) {
        this(registry, storage, (CommandExecutor) executor, memoryPressure, aclPolicy, slowLog);
    }

    public CommandEngine(CommandRegistry registry, StorageEngine storage,
                         CommandExecutor executor,
                         java.util.function.BooleanSupplier memoryPressure,
                         AclPolicy aclPolicy,
                         SlowLog slowLog) {
        this(registry, storage, executor, memoryPressure, aclPolicy, slowLog,
                ColdReadOptions.resolveColdZeroCopyEnabled());
    }

    public CommandEngine(CommandRegistry registry, StorageEngine storage,
                         CommandExecutor executor,
                         java.util.function.BooleanSupplier memoryPressure,
                         AclPolicy aclPolicy,
                         SlowLog slowLog,
                         boolean coldZeroCopyEnabled) {
        this(registry, storage, executor, memoryPressure, aclPolicy, slowLog,
                coldZeroCopyEnabled, new TxnBarrier());
    }

    CommandEngine(CommandRegistry registry, StorageEngine storage,
                  CommandExecutor executor,
                  java.util.function.BooleanSupplier memoryPressure,
                  AclPolicy aclPolicy,
                  SlowLog slowLog,
                  boolean coldZeroCopyEnabled,
                  TxnBarrier txnBarrier) {
        this.registry = registry;
        this.storage = storage;
        this.directReadStorage = unwrapPassThroughReadDecorators(storage);
        this.executor = executor;
        this.memoryPressure = memoryPressure;
        this.aclPolicy = aclPolicy;
        this.slowLog = slowLog;
        this.standardGet = registry.find("get") instanceof GetCommand;
        this.standardSet = registry.find("set") instanceof SetCommand;
        this.standardDel = registry.find("del") instanceof DelCommand;
        this.standardMset = registry.find("mset") instanceof MsetCommand;
        this.coldZeroCopyEnabled = coldZeroCopyEnabled;
        this.txnBarrier = txnBarrier;
    }

    public boolean isColdZeroCopyEnabled() {
        return coldZeroCopyEnabled;
    }

    public RespValue execute(RespCommand command) {
        RespError accessError = checkAccess(command);
        if (accessError != null) {
            return accessError;
        }
        // Redis 语义：命令名大小写不敏感；RespRequestParser 已归一化，此处快路径免分配
        String rawName = command.name();
        String name = isLowerAscii(rawName) ? rawName : rawName.toLowerCase(Locale.ROOT);
        ConnectionContext context = ConnectionContext.current();
        if (context != null && context.inMulti() && !isTxnControl(name)) {
            Command handler = registry.find(name);
            if (handler == null) {
                context.markTxnDirty();
                return RespError.unknownCommand(name);
            }
            CommandMetadata meta = CommandMetadataRegistry.find(name);
            if (meta != null && !meta.isAllowedInMulti()) {
                context.markTxnDirty();
                return new RespError("ERR command '" + name + "' not allowed inside MULTI");
            }
            if (meta != null && !meta.validArity(command.args().size())) {
                context.markTxnDirty();
                return RespError.wrongArity(name);
            }
            if (memoryPressure != null && WriteCommands.isRejectedUnderPressure(name)
                    && memoryPressure.getAsBoolean()) {
                context.markTxnDirty();
                return OOM_RESP;
            }
            if (!context.tryEnqueue(command)) {
                return new RespError("ERR MULTI queue limit exceeded");
            }
            return QUEUED;
        }
        Command handler = registry.find(name);
        if (handler == null) {
            return RespError.unknownCommand(name);
        }
        if (memoryPressure != null && WriteCommands.isRejectedUnderPressure(name)
                && memoryPressure.getAsBoolean()) {
            return OOM_RESP;
        }
        if (handler instanceof ExecCommand execCommand) {
            return executeExecCommand(execCommand, command.args(), name);
        }
        if (slowLog == null) {
            return executeWithBarrier(handler, command.args());
        }
        long startNanos = System.nanoTime();
        try {
            return executeWithBarrier(handler, command.args());
        } finally {
            slowLog.record(name, command.args(), System.nanoTime() - startNanos);
        }
    }

    private RespValue executeExecCommand(ExecCommand execCommand, List<byte[]> args, String name) {
        long startNanos = slowLog != null ? System.nanoTime() : 0L;
        try {
            if (txnBarrier != null) {
                return txnBarrier.runExclusive(() ->
                        execCommand.executeInEngine(args, storage, memoryPressure, slowLog));
            }
            return execCommand.executeInEngine(args, storage, memoryPressure, slowLog);
        } finally {
            if (slowLog != null) {
                slowLog.record(name, args, System.nanoTime() - startNanos);
            }
        }
    }

    private RespValue executeWithBarrier(Command handler, List<byte[]> args) {
        if (txnBarrier == null
                || handler instanceof PubSubCommand
                || handler instanceof PingCommand
                || handler instanceof EchoCommand) {
            return executeSafe(handler, args);
        }
        TxnBarrier.SharedLease lease = txnBarrier.acquireSharedReentrant();
        try {
            return executeSafe(handler, args);
        } finally {
            txnBarrier.releaseSharedReentrant(lease);
        }
    }

    private RespValue executeSafe(Command handler, List<byte[]> args) {
        try {
            return handler.execute(args, storage);
        } catch (io.tieringkv.storage.types.CodecBounds.CollectionLimitExceededException e) {
            return new RespError("ERR collection size limit exceeded");
        } catch (io.tieringkv.storage.types.CodecBounds.CorruptValueException e) {
            return new RespError("ERR corrupt stored value");
        }
    }

    private RespError checkAccess(RespCommand command) {
        if (aclPolicy == null) {
            return null;
        }
        ConnectionContext context = ConnectionContext.current();
        String user = context == null ? null : context.authenticatedUser();
        String denied = aclPolicy.authorize(user, command.name(), command.args());
        return denied == null ? null : new RespError(denied);
    }

    private static boolean isLowerAscii(String text) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c >= 'A' && c <= 'Z' || c > 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTxnControl(String name) {
        CommandMetadata meta = CommandMetadataRegistry.find(name);
        return meta != null && meta.isTxnControl();
    }

    /**
     * 异步执行（ADR-0023）：配置了 KeyShardExecutor 时按 key 分片并行，
     * 同键 FIFO；未配置时同步返回。异常通过 future 传播。
     */
    public CompletableFuture<RespValue> executeAsync(RespCommand command) {
        if (executor == null) {
            return CompletableFuture.completedFuture(execute(command));
        }
        ConnectionContext captured = ConnectionContext.current();
        byte[] key = CommandMetadataRegistry.routingKey(command.name(), command.args());
        CompletableFuture<RespValue> future = new CompletableFuture<>();
        executor.submit(key, () -> {
            try {
                boolean attached = captured != null;
                if (attached) {
                    ConnectionContext.attach(captured);
                }
                try {
                    future.complete(execute(command));
                } finally {
                    if (attached) {
                        ConnectionContext.detach();
                    }
                }
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future;
    }

    /**
     * 回调式异步执行（ADR-0033）：避免每请求 CompletableFuture，
     * 分片 worker 完成后直接回调（异常经 callback 传递）。
     */
    public void executeAsync(RespCommand command, BiConsumer<RespValue, Throwable> callback) {
        if (executor == null) {
            try {
                callback.accept(execute(command), null);
            } catch (Throwable t) {
                callback.accept(null, t);
            }
            return;
        }
        ConnectionContext captured = ConnectionContext.current();
        if ((captured == null || !captured.inMulti())
                && ("blpop".equals(command.name()) || "brpop".equals(command.name()))) {
            executeBlockingPopAsync(command, captured, callback);
            return;
        }
        if (standardGet
                && storage.supportsAsyncGet()
                && (captured == null || !captured.inMulti())
                && isAsyncGetCandidate(command)
                && tryExecuteAsyncGet(command, captured, callback)) {
            return;
        }
        byte[] key = CommandMetadataRegistry.routingKey(command.name(), command.args());
        WriteOp batchOp = (executor.supportsWriteBatching()
                && (captured == null || !captured.inMulti()))
                ? tryParseBatchableWrite(command)
                : null;
        boolean submitted;
        if (batchOp != null) {
            submitted = executor.submit(key, new BatchWriteCommandTask(batchOp, command, null, captured, callback));
        } else {
            submitted = executor.submit(key, () -> {
                ConnectionContext previous = ConnectionContext.current();
                try {
                    if (captured != null) {
                        ConnectionContext.attach(captured);
                    } else {
                        ConnectionContext.detach();
                    }
                    callback.accept(execute(command), null);
                } catch (Throwable t) {
                    callback.accept(null, t);
                } finally {
                    ConnectionContext.restore(previous);
                }
            });
        }
        if (!submitted) {
            callback.accept(SERVER_BUSY, null);
        }
    }

    /**
     * 事件循环零跳无阻塞内联 GET 直写响应缓冲（Wave 11C Round 2 JFR 调优）：
     * <ul>
     *   <li>仅在目标分片无任何排队/在途任务（{@link CommandExecutor#supportsInlineRead(byte[])} == true）时触发，
     *       100% 保证同键读己之所写线性一致性；</li>
     *   <li>命中热层、冷层 {@code pending} 或已驻留 {@code BlockCache} 时在悲观读锁保护期内直写目标响应缓冲，
     *       零任务/零队列/零跨线程唤醒/零 {@code RespBulkString}/零 {@code RespEncodedBuf} 分配；</li>
     *   <li>一旦冷层需执行磁盘 I/O（{@link ColdStorageEngine#NEEDS_ASYNC_IO}）立即返回 {@code false}，
     *       绝不阻塞事件循环，由调用方无缝转交分片工作线程异步加载。</li>
     * </ul>
     */
    public boolean tryExecuteFastGetInline(byte[] key,
                                           ConnectionContext context,
                                           InlineGetBridge bridge) {
        if (!standardGet || storage.supportsAsyncGet()) {
            return false;
        }
        if (txnBarrier != null && txnBarrier.isExclusiveActive()) {
            return false;
        }
        if (executor != null && !executor.supportsInlineRead(key)) {
            return false;
        }
        if (aclPolicy != null) {
            String user = context == null ? null : context.authenticatedUser();
            String denied = aclPolicy.authorizeSingleKey(user, "get", key);
            if (denied != null) {
                bridge.sink.writeError(denied);
                return true;
            }
        }
        long startNanos = slowLog != null ? System.nanoTime() : 0L;
        Object result = directReadStorage.tryReadCachedDirectOrHot(key, bridge, bridge, InlineGetBridge.NOT_FOUND);
        if (result == ColdStorageEngine.NEEDS_ASYNC_IO) {
            return false;
        }
        if (result == InlineGetBridge.NOT_FOUND) {
            bridge.sink.writeNullBulk();
        }
        if (slowLog != null) {
            slowLog.recordSingleKey("get", key, System.nanoTime() - startNanos);
        }
        return true;
    }

    /**
     * 流水线存在前序在途命令时的事件循环无阻塞内联 GET（Wave 11C Round 2）：
     * 产出 {@link RespValue} 交由 {@code ResponseSequencer} 保序，避免跨线程跳转与队列分配；
     * 若目标分片忙碌或冷层需磁盘 I/O 返回 {@code null}，由调用方回落异步分片执行。
     */
    public RespValue tryExecuteFastGetInlineValue(byte[] key,
                                                  ConnectionContext context,
                                                  boolean allowDirectResponseBuf) {
        if (!standardGet || storage.supportsAsyncGet()) {
            return null;
        }
        if (txnBarrier != null && txnBarrier.isExclusiveActive()) {
            return null;
        }
        if (executor != null && !executor.supportsInlineRead(key)) {
            return null;
        }
        if (aclPolicy != null) {
            String user = context == null ? null : context.authenticatedUser();
            String denied = aclPolicy.authorizeSingleKey(user, "get", key);
            if (denied != null) {
                return new RespError(denied);
            }
        }
        long startNanos = slowLog != null ? System.nanoTime() : 0L;
        ColdValueCopier<RespValue> copier = (allowDirectResponseBuf && coldZeroCopyEnabled)
                ? COLD_RESP_COPIER
                : COLD_HEAP_RESP_COPIER;
        Object result = directReadStorage.tryReadCachedDirectOrHot(
                key, CommandEngine::toGetRespValue, copier, RespNull.BULK_STRING);
        if (result == ColdStorageEngine.NEEDS_ASYNC_IO) {
            return null;
        }
        if (slowLog != null) {
            slowLog.recordSingleKey("get", key, System.nanoTime() - startNanos);
        }
        return (RespValue) result;
    }

    /**
     * RESP2 扁平热命令零包装异步执行入口（Wave 11C / ADR-0401）：
     * <ul>
     *   <li>处于 {@code MULTI} 事务上下文或标准命令被注册表自定义覆写时，自动物化为标准 {@link RespCommand} 回落；</li>
     *   <li>正常热路径彻底跳过 {@code RespCommand}、{@code List<byte[]>} 与注册表查表，使用零集合分配的
     *       {@link AclPolicy#authorizeSingleKey}/{@link AclPolicy#authorizeKeyPairs} 与
     *       {@link SlowLog#recordSingleKey}/{@link SlowLog#recordKeyValue}/{@link SlowLog#recordArgs}；</li>
     *   <li>{@code MSET} 仍严格经 {@link StorageEngine#applyBatch(BatchWriteRequest)} 执行，
     *       100% 保持单机装饰器链与集群 Gateway 跨 Region 2PC 原子性。</li>
     * </ul>
     */
    public void executeFastAsync(FastRespCommand fast,
                                 boolean allowDirectResponseBuf,
                                 BiConsumer<RespValue, Throwable> callback) {
        ConnectionContext captured = ConnectionContext.current();
        if (captured != null && captured.inMulti()) {
            executeAsync(toRespCommand(fast), callback);
            return;
        }
        if (executor == null) {
            RespValue response = null;
            try {
                response = executeFastSync(fast, captured, allowDirectResponseBuf);
            } catch (Throwable t) {
                callback.accept(null, t);
                return;
            }
            deliverResponseSafely(callback, response);
            return;
        }
        switch (fast.opcode()) {
            case GET -> {
                if (!standardGet) {
                    executeAsync(toRespCommand(fast), callback);
                    return;
                }
                if (storage.supportsAsyncGet()
                        && tryExecuteFastAsyncGet(fast.key(), captured, callback)) {
                    return;
                }
                boolean submitted = executor.submit(
                        fast.key(),
                        new FastGetTask(fast.key(), captured, allowDirectResponseBuf, callback));
                if (!submitted) {
                    callback.accept(SERVER_BUSY, null);
                }
            }
            case SET -> {
                if (!standardSet) {
                    executeAsync(toRespCommand(fast), callback);
                    return;
                }
                boolean submitted;
                if (executor.supportsWriteBatching()) {
                    submitted = executor.submit(
                            fast.key(),
                            new BatchWriteCommandTask(
                                    WriteOp.putOwned(fast.key(), TypedValueCodec.encodeString(fast.value())),
                                    null, fast, captured, callback));
                } else {
                    submitted = executor.submit(
                            fast.key(),
                            new FastWriteTask(fast, captured, callback));
                }
                if (!submitted) {
                    callback.accept(SERVER_BUSY, null);
                }
            }
            case DEL -> {
                if (!standardDel) {
                    executeAsync(toRespCommand(fast), callback);
                    return;
                }
                boolean submitted;
                if (executor.supportsWriteBatching()) {
                    submitted = executor.submit(
                            fast.key(),
                            new BatchWriteCommandTask(
                                    WriteOp.delete(fast.key()),
                                    null, fast, captured, callback));
                } else {
                    submitted = executor.submit(
                            fast.key(),
                            new FastWriteTask(fast, captured, callback));
                }
                if (!submitted) {
                    callback.accept(SERVER_BUSY, null);
                }
            }
            case MSET -> {
                if (!standardMset) {
                    executeAsync(toRespCommand(fast), callback);
                    return;
                }
                boolean submitted = executor.submit(
                        fast.key(),
                        new FastMsetTask(fast.kvPairs(), captured, callback));
                if (!submitted) {
                    callback.accept(SERVER_BUSY, null);
                }
            }
        }
    }

    /** 仅在事务入队或非标准命令覆写时物化标准 {@link RespCommand}。 */
    public static RespCommand toRespCommand(FastRespCommand fast) {
        return switch (fast.opcode()) {
            case GET -> new RespCommand("get", List.of(fast.key()));
            case SET -> new RespCommand("set", List.of(fast.key(), fast.value()));
            case DEL -> new RespCommand("del", List.of(fast.key()));
            case MSET -> new RespCommand("mset", java.util.Arrays.asList(fast.kvPairs()));
        };
    }

    private RespValue executeFastSync(FastRespCommand fast,
                                      ConnectionContext captured,
                                      boolean allowDirectResponseBuf) {
        return switch (fast.opcode()) {
            case GET -> standardGet
                    ? runFastGet(fast.key(), captured, allowDirectResponseBuf)
                    : execute(toRespCommand(fast));
            case SET -> standardSet
                    ? runFastWriteSingle(fast, captured)
                    : execute(toRespCommand(fast));
            case DEL -> standardDel
                    ? runFastWriteSingle(fast, captured)
                    : execute(toRespCommand(fast));
            case MSET -> standardMset
                    ? runFastMset(fast.kvPairs(), captured)
                    : execute(toRespCommand(fast));
        };
    }

    private RespValue runFastGet(byte[] key,
                                 ConnectionContext captured,
                                 boolean allowDirectResponseBuf) {
        if (aclPolicy != null) {
            String user = captured == null ? null : captured.authenticatedUser();
            String denied = aclPolicy.authorizeSingleKey(user, "get", key);
            if (denied != null) {
                return new RespError(denied);
            }
        }
        if (slowLog == null) {
            return executeFastGetValue(key, allowDirectResponseBuf);
        }
        long startNanos = System.nanoTime();
        try {
            return executeFastGetValue(key, allowDirectResponseBuf);
        } finally {
            slowLog.recordSingleKey("get", key, System.nanoTime() - startNanos);
        }
    }

    private RespValue executeFastGetValue(byte[] key, boolean allowDirectResponseBuf) {
        if (txnBarrier != null && txnBarrier.isExclusiveActive()) {
            TxnBarrier.SharedLease lease = txnBarrier.acquireSharedReentrant();
            try {
                return executeFastGetValueUnlocked(key, allowDirectResponseBuf);
            } finally {
                txnBarrier.releaseSharedReentrant(lease);
            }
        }
        return executeFastGetValueUnlocked(key, allowDirectResponseBuf);
    }

    private RespValue executeFastGetValueUnlocked(byte[] key, boolean allowDirectResponseBuf) {
        if (allowDirectResponseBuf && coldZeroCopyEnabled) {
            return directReadStorage.readColdDirectOrHot(
                    key,
                    CommandEngine::toGetRespValue,
                    COLD_RESP_COPIER,
                    RespNull.BULK_STRING);
        }
        return toGetRespValue(directReadStorage.get(key));
    }

    private static StorageEngine unwrapPassThroughReadDecorators(StorageEngine engine) {
        StorageEngine cursor = engine;
        while (cursor instanceof TieringStorageEngine || cursor instanceof VectorIndexSyncStorageEngine) {
            cursor = ((AbstractStorageDecorator) cursor).unwrapDelegate();
        }
        return cursor;
    }

    static RespValue toGetRespValue(byte[] value) {
        if (value == null) {
            return RespNull.BULK_STRING;
        }
        if (value.length == 0) {
            return RespBulkString.EMPTY;
        }
        if (TypedValueCodec.typeOf(value) != ValueType.STRING) {
            return TypeSupport.wrongType();
        }
        byte[] decoded = TypedValueCodec.decodeString(value);
        return decoded.length == 0 ? RespBulkString.EMPTY : new RespBulkString(decoded);
    }

    private RespValue runFastWriteSingle(FastRespCommand fast, ConnectionContext captured) {
        String cmdName = fast.commandName();
        byte[] key = fast.key();
        if (aclPolicy != null) {
            String user = captured == null ? null : captured.authenticatedUser();
            String denied = aclPolicy.authorizeSingleKey(user, cmdName, key);
            if (denied != null) {
                return new RespError(denied);
            }
        }
        boolean isDel = fast.opcode() == FastRespCommand.Opcode.DEL;
        if (!isDel && memoryPressure != null && memoryPressure.getAsBoolean()) {
            return OOM_RESP;
        }
        long startNanos = slowLog != null ? System.nanoTime() : 0L;
        TxnBarrier.SharedLease lease = txnBarrier != null ? txnBarrier.acquireSharedReentrant() : null;
        try {
            if (isDel) {
                return storage.delete(key) ? INT_ONE : INT_ZERO;
            }
            storage.putOwned(key, TypedValueCodec.encodeString(fast.value()), StorageEngine.NO_TTL);
            return OK;
        } finally {
            if (lease != null) {
                txnBarrier.releaseSharedReentrant(lease);
            }
            if (slowLog != null) {
                long elapsed = System.nanoTime() - startNanos;
                if (isDel) {
                    slowLog.recordSingleKey("del", key, elapsed);
                } else {
                    slowLog.recordKeyValue("set", key, fast.value(), elapsed);
                }
            }
        }
    }

    private RespValue runFastMset(byte[][] kvPairs, ConnectionContext captured) {
        if (aclPolicy != null) {
            String user = captured == null ? null : captured.authenticatedUser();
            String denied = aclPolicy.authorizeKeyPairs(user, "mset", kvPairs);
            if (denied != null) {
                return new RespError(denied);
            }
        }
        if (memoryPressure != null && memoryPressure.getAsBoolean()) {
            return OOM_RESP;
        }
        long startNanos = slowLog != null ? System.nanoTime() : 0L;
        TxnBarrier.SharedLease lease = txnBarrier != null ? txnBarrier.acquireSharedReentrant() : null;
        try {
            List<Mutation> mutations = new ArrayList<>(kvPairs.length >>> 1);
            for (int i = 0; i < kvPairs.length; i += 2) {
                mutations.add(Mutation.put(kvPairs[i], TypedValueCodec.encodeString(kvPairs[i + 1]),
                        StorageEngine.NO_TTL));
            }
            storage.applyBatch(new BatchWriteRequest(mutations));
            return OK;
        } finally {
            if (lease != null) {
                txnBarrier.releaseSharedReentrant(lease);
            }
            if (slowLog != null) {
                slowLog.recordArgs("mset", kvPairs, System.nanoTime() - startNanos);
            }
        }
    }

    private static void deliverResponseSafely(BiConsumer<RespValue, Throwable> callback,
                                              RespValue response) {
        try {
            callback.accept(response, null);
        } catch (Throwable t) {
            RespEncodedBuf.releaseIfEncoded(response);
            throw t;
        }
    }

    private final class FastGetTask implements Runnable {
        private final byte[] key;
        private final ConnectionContext captured;
        private final boolean allowDirectResponseBuf;
        private final BiConsumer<RespValue, Throwable> callback;

        FastGetTask(byte[] key,
                    ConnectionContext captured,
                    boolean allowDirectResponseBuf,
                    BiConsumer<RespValue, Throwable> callback) {
            this.key = key;
            this.captured = captured;
            this.allowDirectResponseBuf = allowDirectResponseBuf;
            this.callback = callback;
        }

        @Override
        public void run() {
            RespValue response;
            try {
                response = runFastGet(key, captured, allowDirectResponseBuf);
            } catch (Throwable t) {
                callback.accept(null, t);
                return;
            }
            deliverResponseSafely(callback, response);
        }
    }

    private final class FastWriteTask implements Runnable {
        private final FastRespCommand fast;
        private final ConnectionContext captured;
        private final BiConsumer<RespValue, Throwable> callback;

        FastWriteTask(FastRespCommand fast,
                      ConnectionContext captured,
                      BiConsumer<RespValue, Throwable> callback) {
            this.fast = fast;
            this.captured = captured;
            this.callback = callback;
        }

        @Override
        public void run() {
            try {
                callback.accept(runFastWriteSingle(fast, captured), null);
            } catch (Throwable t) {
                callback.accept(null, t);
            }
        }
    }

    private final class FastMsetTask implements Runnable {
        private final byte[][] kvPairs;
        private final ConnectionContext captured;
        private final BiConsumer<RespValue, Throwable> callback;

        FastMsetTask(byte[][] kvPairs,
                     ConnectionContext captured,
                     BiConsumer<RespValue, Throwable> callback) {
            this.kvPairs = kvPairs;
            this.captured = captured;
            this.callback = callback;
        }

        @Override
        public void run() {
            try {
                callback.accept(runFastMset(kvPairs, captured), null);
            } catch (Throwable t) {
                callback.accept(null, t);
            }
        }
    }

    private boolean tryExecuteFastAsyncGet(byte[] key,
                                           ConnectionContext captured,
                                           BiConsumer<RespValue, Throwable> callback) {
        if (aclPolicy != null) {
            String user = captured == null ? null : captured.authenticatedUser();
            String denied = aclPolicy.authorizeSingleKey(user, "get", key);
            if (denied != null) {
                callback.accept(new RespError(denied), null);
                return true;
            }
        }
        int stripe = executor.tryAcquireAsyncRead(key);
        if (stripe < 0) {
            return false;
        }
        long startNanos = slowLog != null ? System.nanoTime() : 0L;
        AsyncGetCallback completion = new AsyncGetCallback(stripe, startNanos, null, key, callback);
        try {
            storage.getAsync(key, completion);
        } catch (Throwable syncError) {
            completion.onFailureOnce(syncError);
        }
        return true;
    }

    private static boolean isAsyncGetCandidate(RespCommand command) {
        if (command.args().size() != 1) {
            return false;
        }
        String raw = command.name();
        return "get".equals(raw) || "GET".equals(raw) || "get".equalsIgnoreCase(raw);
    }

    /**
     * Gateway 无冲突异步读直通路径（Wave 11A / ADR-0399 + Round 2 零 Future 回调调优）：
     * <ul>
     *   <li>同步完成 ACL 校验；</li>
     *   <li>经 {@link CommandExecutor#tryAcquireAsyncRead(byte[])} 占领空闲条带与全局许可；</li>
     *   <li>单回调对象内置 {@link AtomicIntegerFieldUpdater}，保证无论同步抛异常、返回 null、
     *       异常完成还是正常完成，{@link CommandExecutor#releaseAsyncRead(int)} 严格恰好执行一次，
     *       同时免除每请求 {@code CompletableFuture}/{@code AtomicBoolean}/Lambda 分配。</li>
     * </ul>
     */
    private boolean tryExecuteAsyncGet(RespCommand command,
                                       ConnectionContext captured,
                                       BiConsumer<RespValue, Throwable> callback) {
        if (aclPolicy != null) {
            String user = captured == null ? null : captured.authenticatedUser();
            String denied = aclPolicy.authorize(user, command.name(), command.args());
            if (denied != null) {
                callback.accept(new RespError(denied), null);
                return true;
            }
        }
        byte[] key = command.args().get(0);
        int stripe = executor.tryAcquireAsyncRead(key);
        if (stripe < 0) {
            return false;
        }
        long startNanos = slowLog != null ? System.nanoTime() : 0L;
        AsyncGetCallback completion = new AsyncGetCallback(stripe, startNanos, command, null, callback);
        try {
            storage.getAsync(key, completion);
        } catch (Throwable syncError) {
            completion.onFailureOnce(syncError);
        }
        return true;
    }

    private static final AtomicIntegerFieldUpdater<AsyncGetCallback> ASYNC_GET_RELEASED =
            AtomicIntegerFieldUpdater.newUpdater(AsyncGetCallback.class, "released");

    private final class AsyncGetCallback implements BiConsumer<byte[], Throwable> {
        private final int stripe;
        private final long startNanos;
        private final RespCommand command;
        private final byte[] fastKey;
        private final BiConsumer<RespValue, Throwable> downstream;
        volatile int released;

        AsyncGetCallback(int stripe,
                         long startNanos,
                         RespCommand command,
                         byte[] fastKey,
                         BiConsumer<RespValue, Throwable> downstream) {
            this.stripe = stripe;
            this.startNanos = startNanos;
            this.command = command;
            this.fastKey = fastKey;
            this.downstream = downstream;
        }

        private boolean claimRelease() {
            if (ASYNC_GET_RELEASED.compareAndSet(this, 0, 1)) {
                executor.releaseAsyncRead(stripe);
                return true;
            }
            return false;
        }

        void onFailureOnce(Throwable error) {
            if (claimRelease()) {
                downstream.accept(null, error);
            }
        }

        @Override
        public void accept(byte[] value, Throwable error) {
            if (!claimRelease()) {
                return;
            }
            if (slowLog != null) {
                long elapsed = System.nanoTime() - startNanos;
                if (command != null) {
                    slowLog.record("get", command.args(), elapsed);
                } else {
                    slowLog.recordSingleKey("get", fastKey, elapsed);
                }
            }
            if (error != null) {
                downstream.accept(null, error);
                return;
            }
            downstream.accept(toGetRespValue(value), null);
        }
    }

    /**
     * 尝试把标准单键纯写命令（SET k v [EX|PX t] / 单键 DEL k）解析为零拷贝 {@link WriteOp}；
     * 语法错误、非标准命令覆写或其他命令均返回 null，走常规 {@link #execute} 路径保持错误语义 100% 一致。
     */
    private WriteOp tryParseBatchableWrite(RespCommand command) {
        String raw = command.name();
        String name = isLowerAscii(raw) ? raw : raw.toLowerCase(Locale.ROOT);
        List<byte[]> args = command.args();
        if (standardSet && "set".equals(name)) {
            if (args.size() == 2) {
                return WriteOp.putOwned(args.get(0), TypedValueCodec.encodeString(args.get(1)));
            }
            if (args.size() == 4) {
                String option = new String(args.get(2), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                try {
                    long parsed = Long.parseLong(new String(args.get(3), StandardCharsets.UTF_8).trim());
                    if (parsed <= 0L) {
                        // v6.5.1 P0-08：EX/PX <= 0 交由 SetCommand 返回标准错误，不进入批量写快路径
                        return null;
                    }
                    if ("ex".equals(option)) {
                        return WriteOp.putOwned(args.get(0), TypedValueCodec.encodeString(args.get(1)),
                                Math.multiplyExact(parsed, 1000L));
                    }
                    if ("px".equals(option)) {
                        return WriteOp.putOwned(args.get(0), TypedValueCodec.encodeString(args.get(1)), parsed);
                    }
                } catch (NumberFormatException | ArithmeticException ignored) {
                    return null;
                }
            }
            return null;
        }
        if (standardDel && "del".equals(name) && args.size() == 1) {
            return WriteOp.delete(args.get(0));
        }
        return null;
    }

    private static final ThreadLocal<BatchScratch> TL_BATCH_SCRATCH =
            ThreadLocal.withInitial(BatchScratch::new);

    private static final class BatchScratch {
        final List<BatchWriteCommandTask> validTasks = new ArrayList<>(64);
        final List<WriteOp> validOps = new ArrayList<>(64);
    }

    private void executeWriteBatch(int shardId, List<BatchableShardTask> rawTasks) {
        int total = rawTasks.size();
        BatchScratch scratch = TL_BATCH_SCRATCH.get();
        List<BatchWriteCommandTask> validTasks = scratch.validTasks;
        List<WriteOp> validOps = scratch.validOps;
        validTasks.clear();
        validOps.clear();
        boolean oom = memoryPressure != null && memoryPressure.getAsBoolean();

        try {
            for (int i = 0; i < total; i++) {
                BatchWriteCommandTask task = (BatchWriteCommandTask) rawTasks.get(i);
                if (aclPolicy != null) {
                    String user = task.captured == null ? null : task.captured.authenticatedUser();
                    String denied = task.fast != null
                            ? aclPolicy.authorizeSingleKey(user, task.fast.commandName(), task.fast.key())
                            : aclPolicy.authorize(user, task.command.name(), task.command.args());
                    if (denied != null) {
                        task.callback.accept(new RespError(denied), null);
                        continue;
                    }
                }
                if (oom && !task.op.delete()) {
                    task.callback.accept(OOM_RESP, null);
                    continue;
                }
                validTasks.add(task);
                validOps.add(task.op);
            }
            if (validTasks.isEmpty()) {
                return;
            }
            long startNanos = slowLog != null ? System.nanoTime() : 0L;
            long deletedMask;
            long stamp = txnBarrier != null ? txnBarrier.lockSharedDirect(shardId) : 0L;
            try {
                deletedMask = storage.applyWriteBatch(shardId, validOps);
            } catch (Throwable t) {
                for (int i = 0; i < validTasks.size(); i++) {
                    validTasks.get(i).callback.accept(null, t);
                }
                return;
            } finally {
                if (txnBarrier != null) {
                    txnBarrier.unlockSharedDirect(shardId, stamp);
                }
            }
            if (slowLog != null) {
                long elapsed = System.nanoTime() - startNanos;
                long perOp = elapsed / validTasks.size();
                if (slowLog.shouldRecord(perOp)) {
                    for (int i = 0; i < validTasks.size(); i++) {
                        BatchWriteCommandTask task = validTasks.get(i);
                        if (task.fast != null) {
                            if (task.op.delete()) {
                                slowLog.recordSingleKey("del", task.fast.key(), perOp);
                            } else {
                                slowLog.recordKeyValue("set", task.fast.key(), task.fast.value(), perOp);
                            }
                        } else {
                            slowLog.record(task.command.name(), task.command.args(), perOp);
                        }
                    }
                }
            }
            for (int i = 0; i < validTasks.size(); i++) {
                BatchWriteCommandTask task = validTasks.get(i);
                RespValue response;
                if (task.op.delete()) {
                    response = (i < 64 && (deletedMask & (1L << i)) != 0L) ? INT_ONE : INT_ZERO;
                } else {
                    response = OK;
                }
                task.callback.accept(response, null);
            }
        } finally {
            validTasks.clear();
            validOps.clear();
        }
    }

    private final class BatchWriteCommandTask implements BatchableShardTask {
        final WriteOp op;
        final RespCommand command;
        final FastRespCommand fast;
        final ConnectionContext captured;
        final BiConsumer<RespValue, Throwable> callback;
        private long submittedNanos;

        BatchWriteCommandTask(WriteOp op,
                              RespCommand command,
                              FastRespCommand fast,
                              ConnectionContext captured,
                              BiConsumer<RespValue, Throwable> callback) {
            this.op = op;
            this.command = command;
            this.fast = fast;
            this.captured = captured;
            this.callback = callback;
        }

        @Override
        public Object batchKey() {
            return CommandEngine.this;
        }

        @Override
        public void setSubmittedNanos(long submittedNanos) {
            this.submittedNanos = submittedNanos;
        }

        @Override
        public long submittedNanos() {
            return submittedNanos;
        }

        @Override
        public void run() {
            if (fast != null) {
                try {
                    callback.accept(runFastWriteSingle(fast, captured), null);
                } catch (Throwable t) {
                    callback.accept(null, t);
                }
                return;
            }
            ConnectionContext previous = ConnectionContext.current();
            try {
                if (captured != null) {
                    ConnectionContext.attach(captured);
                } else {
                    ConnectionContext.detach();
                }
                callback.accept(execute(command), null);
            } catch (Throwable t) {
                callback.accept(null, t);
            } finally {
                ConnectionContext.restore(previous);
            }
        }

        @Override
        public void runBatch(int shardId, List<BatchableShardTask> tasks) {
            executeWriteBatch(shardId, tasks);
        }
    }

    private void executeBlockingPopAsync(RespCommand command,
                                         ConnectionContext captured,
                                         BiConsumer<RespValue, Throwable> callback) {
        Command resolved = registry.find(command.name());
        if (!(resolved instanceof ListCommand listCommand)) {
            callback.accept(new RespError("ERR unknown command '" + command.name() + "'"), null);
            return;
        }
        ListCommand.BlockingPopSpec spec = ListCommand.parseBlockingSpec(
                command.name(), command.args());
        if (spec.error() != null) {
            callback.accept(spec.error(), null);
            return;
        }
        byte[] routingKey = spec.keys().get(0);
        long deadline = spec.timeoutMillis() == 0
                ? Long.MAX_VALUE
                : System.currentTimeMillis() + spec.timeoutMillis();
        boolean submitted = executor.submit(routingKey, () -> {
            ConnectionContext previous = ConnectionContext.current();
            try {
                if (captured != null) {
                    ConnectionContext.attach(captured);
                } else {
                    ConnectionContext.detach();
                }
                RespError accessError = checkAccess(command);
                if (accessError != null) {
                    callback.accept(accessError, null);
                    return;
                }
                if (memoryPressure != null
                        && WriteCommands.isRejectedUnderPressure(command.name())
                        && memoryPressure.getAsBoolean()) {
                    callback.accept(new RespError(OOM_ERROR), null);
                    return;
                }
                if (captured != null && captured.isClosed()) {
                    callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                    return;
                }
                RespValue immediate = tryBlockingPopWithBarrier(listCommand, spec);
                if (immediate != null) {
                    callback.accept(immediate, null);
                    return;
                }
                if (spec.timeoutMillis() > 0 && System.currentTimeMillis() >= deadline) {
                    callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                    return;
                }
                if (captured != null && captured.isClosed()) {
                    callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                    return;
                }
                Thread.startVirtualThread(() -> awaitAndPopAsync(
                        listCommand, spec, deadline, captured, routingKey, callback));
            } catch (Throwable t) {
                callback.accept(null, t);
            } finally {
                ConnectionContext.restore(previous);
            }
        });
        if (!submitted) {
            callback.accept(new RespError("ERR server busy or shutting down"), null);
        }
    }

    private void awaitAndPopAsync(ListCommand listCommand,
                                  ListCommand.BlockingPopSpec spec,
                                  long deadline,
                                  ConnectionContext captured,
                                  byte[] routingKey,
                                  BiConsumer<RespValue, Throwable> callback) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (captured != null && captured.isClosed()) {
                    callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                    return;
                }
                long remaining = deadline == Long.MAX_VALUE
                        ? 50L
                        : deadline - System.currentTimeMillis();
                if (remaining > 0) {
                    boolean active = io.tieringkv.operations.BlockingListNotifier.awaitAnyPush(
                            spec.keys(),
                            Math.min(remaining, 50L),
                            captured == null ? null : captured::isClosed,
                            captured == null ? null : captured::registerDisconnectHook);
                    if (!active || (captured != null && captured.isClosed())) {
                        callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                        return;
                    }
                }
                if (captured != null && captured.isClosed()) {
                    callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                    return;
                }
                boolean timedOut = deadline != Long.MAX_VALUE
                        && System.currentTimeMillis() >= deadline;
                java.util.concurrent.CompletableFuture<RespValue> attempt =
                        new java.util.concurrent.CompletableFuture<>();
                boolean submitted = executor.submit(routingKey, () -> {
                    ConnectionContext previous = ConnectionContext.current();
                    try {
                        // 分片 worker 执行 pop 前最终守卫：客户端已断开绝不消费队列元素（ADR-0404 B2-P1-3）
                        if (captured != null && captured.isClosed()) {
                            attempt.complete(io.tieringkv.protocol.RespNull.ARRAY);
                            return;
                        }
                        if (captured != null) {
                            ConnectionContext.attach(captured);
                        } else {
                            ConnectionContext.detach();
                        }
                        attempt.complete(tryBlockingPopWithBarrier(listCommand, spec));
                    } catch (Throwable t) {
                        attempt.completeExceptionally(t);
                    } finally {
                        ConnectionContext.restore(previous);
                    }
                });
                if (!submitted) {
                    callback.accept(new RespError("ERR server shutting down"), null);
                    return;
                }
                RespValue popped = attempt.get();
                if (captured != null && captured.isClosed()) {
                    callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                    return;
                }
                if (popped != null) {
                    callback.accept(popped, null);
                    return;
                }
                if (timedOut) {
                    callback.accept(io.tieringkv.protocol.RespNull.ARRAY, null);
                    return;
                }
            }
            callback.accept(new RespError("ERR interrupted"), null);
        } catch (Throwable t) {
            callback.accept(null, t);
        }
    }

    private RespValue tryBlockingPopWithBarrier(ListCommand listCommand, ListCommand.BlockingPopSpec spec) {
        if (txnBarrier == null) {
            return listCommand.tryBlockingPopNow(spec, storage);
        }
        TxnBarrier.SharedLease lease = txnBarrier.acquireSharedReentrant();
        try {
            return listCommand.tryBlockingPopNow(spec, storage);
        } finally {
            txnBarrier.releaseSharedReentrant(lease);
        }
    }
}
