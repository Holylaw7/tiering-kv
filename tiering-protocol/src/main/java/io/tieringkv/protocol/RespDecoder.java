package io.tieringkv.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.ByteProcessor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * RESP2 零分配热路径解码器（ADR-0006 / B1 优化）。
 *
 * <p>增量解析：输入不足时回退 readerIndex 等待更多字节；单个缓冲区内的多条命令
 * （pipeline）循环解析直至输入不足。数组长度、Bulk 长度与整数直接在 {@link ByteBuf}
 * 上逐字节解析（零临时 {@code byte[]} / {@code String} 分配），并使用无栈单例控制信号
 * 避免 TCP 拆包时抓取 JVM 栈帧。
 */
public final class RespDecoder extends ByteToMessageDecoder {

    public static final String SYSPROP_FAST_COMMAND = "tieringkv.protocol.fast-command";
    public static final String ENV_FAST_COMMAND = "TIERING_RESP_FAST_COMMAND";
    public static final String SYSPROP_MAX_QUERY_BUFFER_BYTES = "tieringkv.protocol.max-query-buffer-bytes";
    public static final String ENV_MAX_QUERY_BUFFER_BYTES = "TIERING_PROTOCOL_MAX_QUERY_BUFFER_BYTES";
    public static final String SYSPROP_MAX_BULK_LENGTH = "tieringkv.protocol.max-bulk-length";
    public static final String ENV_MAX_BULK_LENGTH = "TIERING_PROTOCOL_MAX_BULK_LENGTH";
    public static final String SYSPROP_MAX_ARRAY_LENGTH = "tieringkv.protocol.max-array-length";
    public static final String ENV_MAX_ARRAY_LENGTH = "TIERING_PROTOCOL_MAX_ARRAY_LENGTH";
    public static final String SYSPROP_MAX_DECODE_BATCH = "tieringkv.protocol.max-decode-batch";
    public static final String ENV_MAX_DECODE_BATCH = "TIERING_PROTOCOL_MAX_DECODE_BATCH";
    public static final String SYSPROP_MAX_FRAME_ELEMENTS = "tieringkv.protocol.max-frame-elements";
    public static final String ENV_MAX_FRAME_ELEMENTS = "TIERING_PROTOCOL_MAX_FRAME_ELEMENTS";
    public static final String SYSPROP_MAX_FRAME_ALLOC_BYTES = "tieringkv.protocol.max-frame-alloc-bytes";
    public static final String ENV_MAX_FRAME_ALLOC_BYTES = "TIERING_PROTOCOL_MAX_FRAME_ALLOC_BYTES";

    public static final int DEFAULT_MAX_QUERY_BUFFER_BYTES = 32 * 1024 * 1024;
    public static final int DEFAULT_MAX_BULK_LENGTH = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_ARRAY_LENGTH = 65_536;
    public static final int DEFAULT_MAX_DECODE_BATCH = 64;
    public static final int DEFAULT_MAX_FRAME_ELEMENTS = 131_072;
    public static final int DEFAULT_MAX_FRAME_ALLOC_BYTES = 32 * 1024 * 1024;
    private static final long PER_ELEMENT_ALLOC_OVERHEAD_BYTES = 32L;

    /**
     * 当下游恢复 {@code autoRead=true} 时通过 pipeline 触发此用户事件，
     * 驱动 {@link RespDecoder} 继续排空暂留在 Netty cumulation 中的未解码帧，防止半切片挂起。
     */
    public static final Object RESUME_DECODE_EVENT = new Object();

    private static final int MAX_INLINE_LENGTH = 64 * 1024;
    /** FastCommand 路径直解 MSET 最大数组长度（1 命令 + 1024 键值对）；更大 MSET 无损回落标准解析。 */
    private static final int MAX_FAST_MSET_ARGC = 1 + 2 * 1024;
    /** 任意合法 RESP2 元素最短线长（如 "+\r\n" = 3B），确保不误判含非 bulk 元素（如 ":1\r\n"）的完整帧为半包。 */
    private static final long MIN_ANY_RESP_ELEMENT_WIRE_BYTES = 3L;
    static final int MAX_NESTING_DEPTH = 32;

    /** RESP 入站安全上限配置（ADR-0404 B2-P0-1 + v7.3.3 M2-P1-01 帧级元素/分配硬预算，JVM -D > ENV > 默认值）。 */
    public record ProtocolLimits(
            int maxQueryBufferBytes,
            int maxBulkLength,
            int maxArrayLength,
            int maxDecodeBatch,
            int maxFrameElements,
            int maxFrameAllocBytes) {

        public ProtocolLimits(
                int maxQueryBufferBytes,
                int maxBulkLength,
                int maxArrayLength,
                int maxDecodeBatch) {
            this(maxQueryBufferBytes, maxBulkLength, maxArrayLength, maxDecodeBatch,
                    Math.max(maxArrayLength, DEFAULT_MAX_FRAME_ELEMENTS),
                    Math.max(maxQueryBufferBytes, DEFAULT_MAX_FRAME_ALLOC_BYTES));
        }

        public ProtocolLimits {
            if (maxQueryBufferBytes <= 0 || maxBulkLength <= 0
                    || maxArrayLength <= 0 || maxDecodeBatch <= 0
                    || maxFrameElements <= 0 || maxFrameAllocBytes <= 0) {
                throw new IllegalArgumentException("protocol limits must be positive");
            }
        }

        public static ProtocolLimits defaults() {
            return new ProtocolLimits(
                    DEFAULT_MAX_QUERY_BUFFER_BYTES,
                    DEFAULT_MAX_BULK_LENGTH,
                    DEFAULT_MAX_ARRAY_LENGTH,
                    DEFAULT_MAX_DECODE_BATCH,
                    DEFAULT_MAX_FRAME_ELEMENTS,
                    DEFAULT_MAX_FRAME_ALLOC_BYTES);
        }

        public static ProtocolLimits resolve() {
            return resolve(System::getProperty, System::getenv);
        }

        public static ProtocolLimits resolve(
                Function<String, String> propLookup,
                Function<String, String> envLookup) {
            int maxQuery = resolveInt(SYSPROP_MAX_QUERY_BUFFER_BYTES, ENV_MAX_QUERY_BUFFER_BYTES,
                    DEFAULT_MAX_QUERY_BUFFER_BYTES, 1024, Integer.MAX_VALUE, propLookup, envLookup);
            int maxBulk = resolveInt(SYSPROP_MAX_BULK_LENGTH, ENV_MAX_BULK_LENGTH,
                    DEFAULT_MAX_BULK_LENGTH, 1024, Integer.MAX_VALUE, propLookup, envLookup);
            int maxArray = resolveInt(SYSPROP_MAX_ARRAY_LENGTH, ENV_MAX_ARRAY_LENGTH,
                    DEFAULT_MAX_ARRAY_LENGTH, 16, 16 * 1024 * 1024, propLookup, envLookup);
            int maxBatch = resolveInt(SYSPROP_MAX_DECODE_BATCH, ENV_MAX_DECODE_BATCH,
                    DEFAULT_MAX_DECODE_BATCH, 1, 4096, propLookup, envLookup);
            int maxFrameElems = resolveInt(SYSPROP_MAX_FRAME_ELEMENTS, ENV_MAX_FRAME_ELEMENTS,
                    Math.max(maxArray, DEFAULT_MAX_FRAME_ELEMENTS), 16, 16 * 1024 * 1024, propLookup, envLookup);
            int maxFrameAlloc = resolveInt(SYSPROP_MAX_FRAME_ALLOC_BYTES, ENV_MAX_FRAME_ALLOC_BYTES,
                    Math.max(maxQuery, DEFAULT_MAX_FRAME_ALLOC_BYTES), 1024, Integer.MAX_VALUE, propLookup, envLookup);
            return new ProtocolLimits(maxQuery, maxBulk, maxArray, maxBatch, maxFrameElems, maxFrameAlloc);
        }

        private static int resolveInt(String propKey,
                                      String envKey,
                                      int defaultVal,
                                      int minVal,
                                      int maxVal,
                                      Function<String, String> propLookup,
                                      Function<String, String> envLookup) {
            String raw = firstNonBlank(
                    null,
                    propLookup == null ? null : propLookup.apply(propKey),
                    envLookup == null ? null : envLookup.apply(envKey));
            if (raw != null) {
                try {
                    long parsed = Long.parseLong(raw);
                    if (parsed >= minVal && parsed <= maxVal) {
                        return (int) parsed;
                    }
                } catch (NumberFormatException ignored) {
                    // 非法值安全回退默认
                }
            }
            return defaultVal;
        }
    }

    private final boolean emitFastCommands;
    private final ProtocolLimits limits;
    private final boolean strictRequestMode;
    private long currentFrameDeclaredBytes;
    private long currentFrameElements;
    private long currentFrameAllocBytes;
    private long currentFrameConsumedWireBytes;
    private boolean currentFrameStartedWithArray;
    private final java.util.ArrayDeque<ArrayFrame> frameStack = new java.util.ArrayDeque<>();
    private boolean protocolFailed;

    private static final class ArrayFrame {
        final int expectedCount;
        final List<RespValue> items;

        ArrayFrame(int expectedCount) {
            this.expectedCount = expectedCount;
            this.items = new ArrayList<>(Math.min(expectedCount, 64));
        }
    }

    /** 默认无参构造：始终输出标准 {@link RespValue}（100% 兼容存量单测与旧版网关管道）。 */
    public RespDecoder() {
        this(false, ProtocolLimits.resolve());
    }

    /**
     * @param emitFastCommands 为 {@code true} 时对四类无歧义高频形态（GET k / SET k v / 单键 DEL k / 偶数参 MSET）
     *                         直接产出扁平 {@link FastRespCommand}，其余任何命令或边缘形态无损回卷至标准 {@link RespValue}
     */
    public RespDecoder(boolean emitFastCommands) {
        this(emitFastCommands, ProtocolLimits.resolve());
    }

    public RespDecoder(boolean emitFastCommands, ProtocolLimits limits) {
        this(emitFastCommands, limits, false);
    }

    private RespDecoder(boolean emitFastCommands, ProtocolLimits limits, boolean strictRequestMode) {
        this.emitFastCommands = emitFastCommands;
        this.limits = limits == null ? ProtocolLimits.resolve() : limits;
        this.strictRequestMode = strictRequestMode;
    }

    /** 服务端请求专用构造：遵循 Redis RESP2 请求约定，非数组/空数组/非 Bulk 元素在首个字节即 Fail-Fast。 */
    public static RespDecoder forServerRequests(boolean emitFastCommands) {
        return new RespDecoder(emitFastCommands, ProtocolLimits.resolve(), true);
    }

    public static RespDecoder forServerRequests(boolean emitFastCommands, ProtocolLimits limits) {
        return new RespDecoder(emitFastCommands, limits, true);
    }

    public boolean isEmitFastCommands() {
        return emitFastCommands;
    }

    public ProtocolLimits limits() {
        return limits;
    }

    /** 解析全局默认 FastCommand 开关：JVM -D > ENV > 默认 true。 */
    public static boolean resolveFastCommandEnabled() {
        return resolveFastCommandEnabled(null, null, System::getProperty, System::getenv);
    }

    /** 完整优先级解析 FastCommand 开关：CLI > JVM -D > ENV > YAML > 默认 true。 */
    public static boolean resolveFastCommandEnabled(
            String cliOverride,
            Boolean yamlOverride,
            java.util.function.Function<String, String> propLookup,
            java.util.function.Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_FAST_COMMAND),
                envLookup == null ? null : envLookup.apply(ENV_FAST_COMMAND));
        if (raw != null) {
            return !"false".equalsIgnoreCase(raw) && !"0".equals(raw);
        }
        return yamlOverride == null || yamlOverride;
    }

    private static String firstNonBlank(String a, String b, String c) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        if (c != null && !c.isBlank()) {
            return c.trim();
        }
        return null;
    }

    /** 单值解码（测试/工具用）：解码输入中的第一个 RESP 值。 */
    public static RespValue decodeSingle(ByteBuf in) {
        RespDecoder decoder = new RespDecoder();
        List<Object> out = new ArrayList<>(1);
        try {
            decoder.decode(null, in, out);
        } catch (Exception e) {
            throw new RespProtocolException(
                    "decode failed: " + e.getMessage());
        }
        return out.isEmpty() ? null : (RespValue) out.get(0);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt == RESUME_DECODE_EVENT) {
            if (actualReadableBytes() > 0 && ctx.channel().config().isAutoRead()) {
                channelRead(ctx, Unpooled.EMPTY_BUFFER);
                channelReadComplete(ctx);
            }
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        if (protocolFailed) {
            in.skipBytes(in.readableBytes());
            return;
        }
        try {
            if (currentFrameConsumedWireBytes + in.readableBytes() > limits.maxQueryBufferBytes()) {
                throw new RespProtocolException("max query buffer length exceeded");
            }
            if (ctx != null && !ctx.channel().config().isAutoRead()) {
                return;
            }
            int maxBatch = limits.maxDecodeBatch();
            while (in.isReadable()) {
                if (ctx != null && out.size() >= maxBatch) {
                    return;
                }
                if (frameStack.isEmpty()) {
                    int start = in.readerIndex();
                    resetFrameCounters();
                    if (emitFastCommands && in.getByte(start) == (byte) '*') {
                        try {
                            FastRespCommand fast = tryParseFastCommand(in);
                            if (fast != null) {
                                out.add(fast);
                                continue;
                            }
                            in.readerIndex(start);
                            resetFrameCounters();
                        } catch (IncompleteInputException e) {
                            in.readerIndex(start);
                            resetFrameCounters();
                            return;
                        }
                    }
                }
                RespValue completed = parseIncremental(in);
                if (completed == null) {
                    return;
                }
                if (emitFastCommands && currentFrameStartedWithArray && completed instanceof RespArray array) {
                    out.add(maybePromoteFastMset(array));
                } else {
                    out.add(completed);
                }
                resetFrameCounters();
            }
        } catch (RespProtocolException e) {
            protocolFailed = true;
            frameStack.clear();
            resetFrameCounters();
            in.skipBytes(in.readableBytes());
            throw e;
        }
    }

    private void resetFrameCounters() {
        currentFrameDeclaredBytes = 0L;
        currentFrameElements = 0L;
        currentFrameAllocBytes = 0L;
        currentFrameConsumedWireBytes = 0L;
        currentFrameStartedWithArray = false;
    }

    private void trackFrameBytes(long bytes) {
        if (bytes > 0L) {
            currentFrameDeclaredBytes += bytes;
            if (currentFrameDeclaredBytes > limits.maxQueryBufferBytes()) {
                throw new RespProtocolException("max query buffer length exceeded");
            }
        }
    }

    private void trackFrameElements(long count) {
        if (count > 0L) {
            currentFrameElements += count;
            if (currentFrameElements > limits.maxFrameElements()) {
                throw new RespProtocolException("max frame element count exceeded");
            }
        }
    }

    private void trackFrameAllocBytes(long bytes) {
        if (bytes > 0L) {
            currentFrameAllocBytes += bytes;
            if (currentFrameAllocBytes > limits.maxFrameAllocBytes()) {
                throw new RespProtocolException("max frame allocation budget exceeded");
            }
        }
    }

    /**
     * 增量可恢复 RESP2 帧解析器（v7.3.3 M2-P1-01）：
     * 每次消费完单个原子元素或数组头即推进 {@code readerIndex} 并累计线长/元素数/估算分配字节；
     * 遇到 TCP 半包仅回退至当前未完结子元素起点，保留已解析数组栈，消除 O(N²) 重解析放大与嵌套数组爆炸。
     */
    private RespValue parseIncremental(ByteBuf in) {
        while (in.isReadable()) {
            int elemStart = in.readerIndex();
            try {
                boolean isRoot = frameStack.isEmpty();
                int depth = frameStack.size();
                if (depth >= MAX_NESTING_DEPTH) {
                    throw new RespProtocolException("max nesting depth exceeded");
                }
                byte type = in.readByte();
                if (strictRequestMode) {
                    if (isRoot) {
                        if (type == '+' || type == '-') {
                            throw new RespProtocolException("expected array");
                        }
                    } else if (type != '$') {
                        throw new RespProtocolException(strictBulkErrorMessage());
                    }
                }
                RespValue leaf;
                switch (type) {
                    case '+': {
                        String line = readLine(in);
                        if (isRoot) {
                            trackFrameElements(1L);
                        }
                        trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES + (long) line.length() * 2L);
                        leaf = new RespSimpleString(line);
                        break;
                    }
                    case '-': {
                        String line = readLine(in);
                        if (isRoot) {
                            trackFrameElements(1L);
                        }
                        trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES + (long) line.length() * 2L);
                        leaf = new RespError(line);
                        break;
                    }
                    case ':': {
                        long num = readAsciiLong(in, "invalid integer");
                        if (strictRequestMode && isRoot) {
                            throw new RespProtocolException("expected array");
                        }
                        if (isRoot) {
                            trackFrameElements(1L);
                        }
                        trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES);
                        leaf = new RespInteger(num);
                        break;
                    }
                    case '$': {
                        if (isRoot) {
                            trackFrameElements(1L);
                        }
                        leaf = parseBulkString(in);
                        break;
                    }
                    case '*': {
                        if (depth + 1 >= MAX_NESTING_DEPTH) {
                            throw new RespProtocolException("max nesting depth exceeded");
                        }
                        long length = readAsciiLong(in, "invalid multibulk length");
                        if (length == -1L) {
                            if (strictRequestMode) {
                                throw new RespProtocolException("expected array");
                            }
                            if (isRoot) {
                                trackFrameElements(1L);
                            }
                            trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES);
                            leaf = RespNull.ARRAY;
                            break;
                        }
                        if (length < -1L || length > limits.maxArrayLength()) {
                            throw new RespProtocolException("invalid multibulk length");
                        }
                        if (strictRequestMode && length == 0L) {
                            throw new RespProtocolException("empty command");
                        }
                        if (length * MIN_ANY_RESP_ELEMENT_WIRE_BYTES > limits.maxQueryBufferBytes()) {
                            throw new RespProtocolException("max query buffer length exceeded");
                        }
                        // 在分配 ArrayList 前即计入声明元素数与最小槽位内存，毫秒级阻断 160 × *65536 嵌套放大
                        trackFrameElements(isRoot ? length + 1L : length);
                        trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES + length * 8L);
                        consumeWireBytes(in.readerIndex() - elemStart, in.readableBytes());
                        if (isRoot) {
                            currentFrameStartedWithArray = true;
                        }
                        if (length == 0L) {
                            RespValue completed = attachCompletedValue(new RespArray(List.of()));
                            if (completed != null) {
                                return completed;
                            }
                            continue;
                        }
                        frameStack.push(new ArrayFrame((int) length));
                        continue;
                    }
                    default: {
                        in.readerIndex(elemStart);
                        leaf = parseInline(in);
                        break;
                    }
                }
                consumeWireBytes(in.readerIndex() - elemStart, in.readableBytes());
                RespValue completed = attachCompletedValue(leaf);
                if (completed != null) {
                    return completed;
                }
            } catch (IncompleteInputException e) {
                in.readerIndex(elemStart);
                return null;
            }
        }
        return null;
    }

    private void consumeWireBytes(int consumed, int remainingReadable) {
        if (consumed > 0) {
            currentFrameConsumedWireBytes += consumed;
        }
        if (currentFrameConsumedWireBytes + remainingReadable > limits.maxQueryBufferBytes()) {
            throw new RespProtocolException("max query buffer length exceeded");
        }
    }

    private RespValue attachCompletedValue(RespValue value) {
        RespValue current = value;
        while (!frameStack.isEmpty()) {
            ArrayFrame top = frameStack.peek();
            top.items.add(current);
            if (top.items.size() < top.expectedCount) {
                return null;
            }
            frameStack.pop();
            current = new RespArray(top.items);
        }
        return current;
    }

    /**
     * 顶层 RESP2 多块数组零分配直解（Wave 11C / ADR-0401）：
     * <ul>
     *   <li>执行与标准 {@link #parseArray}/{@link #parseBulkString} 完全等价的
     *       {@code MAX_ARRAY_LENGTH} / {@code MAX_BULK_LENGTH} / {@code MAX_INLINE_LENGTH} / {@code CRLF} 校验；</li>
     *   <li>遇到 TCP 半包抛无栈 {@link IncompleteInputException}，外层精确回卷至帧头 {@code start}；</li>
     *   <li>遇到非匹配命令、扩展参数（如 {@code SET EX/PX}、多键 {@code DEL}）、错参或非 bulk 元素返回 {@code null}，
     *       外层精确回卷至 {@code start} 交由标准 {@link #parseValue} 保持 100% 语义等价。</li>
     * </ul>
     */
    private FastRespCommand tryParseFastCommand(ByteBuf in) throws IncompleteInputException {
        in.skipBytes(1); // 已确认首字节为 '*'
        long argc = readAsciiLong(in, "invalid multibulk length");
        if (argc < -1L || argc > limits.maxArrayLength()) {
            throw new RespProtocolException("invalid multibulk length");
        }
        if (argc < 2L || argc > MAX_FAST_MSET_ARGC) {
            return null;
        }
        if (!in.isReadable()) {
            throw IncompleteInputException.INSTANCE;
        }
        if (in.getByte(in.readerIndex()) != (byte) '$') {
            return null;
        }
        in.skipBytes(1);
        long cmdLen = readAsciiLong(in, "invalid bulk length");
        if (cmdLen < -1L || cmdLen > limits.maxBulkLength()) {
            throw new RespProtocolException("invalid bulk length");
        }
        if (cmdLen != 3L && cmdLen != 4L) {
            return null;
        }
        int cmdLenInt = (int) cmdLen;
        if (in.readableBytes() < cmdLenInt + 2) {
            throw IncompleteInputException.INSTANCE;
        }
        int cmdStart = in.readerIndex();
        if (in.getByte(cmdStart + cmdLenInt) != (byte) '\r'
                || in.getByte(cmdStart + cmdLenInt + 1) != (byte) '\n') {
            throw new RespProtocolException("expected CRLF after bulk data");
        }
        in.readerIndex(cmdStart + cmdLenInt + 2);

        if (cmdLenInt == 3) {
            if (argc == 2L && eqAscii3(in, cmdStart, 'g', 'e', 't')) {
                byte[] key = readFastBulkBytes(in);
                return key == null ? null : FastRespCommand.get(key);
            }
            if (argc == 3L && eqAscii3(in, cmdStart, 's', 'e', 't')) {
                byte[] key = readFastBulkBytes(in);
                if (key == null) {
                    return null;
                }
                byte[] value = readFastBulkBytes(in);
                return value == null ? null : FastRespCommand.set(key, value);
            }
            if (argc == 2L && eqAscii3(in, cmdStart, 'd', 'e', 'l')) {
                byte[] key = readFastBulkBytes(in);
                return key == null ? null : FastRespCommand.del(key);
            }
            return null;
        }

        if (argc >= 3L && (argc & 1L) == 1L && eqAscii4(in, cmdStart, 'm', 's', 'e', 't')) {
            int argCount = (int) (argc - 1L);
            if (in.readableBytes() < argCount * MIN_ANY_RESP_ELEMENT_WIRE_BYTES) {
                // 大 MSET 半包无损回落增量解析器，避免反复重解析
                return null;
            }
            trackFrameElements(argc);
            byte[][] kvPairs = new byte[argCount][];
            for (int i = 0; i < argCount; i++) {
                try {
                    byte[] arg = readFastBulkBytes(in);
                    if (arg == null) {
                        return null;
                    }
                    kvPairs[i] = arg;
                } catch (IncompleteInputException e) {
                    return null;
                }
            }
            return FastRespCommand.mset(kvPairs);
        }
        return null;
    }

    private byte[] readFastBulkBytes(ByteBuf in) throws IncompleteInputException {
        if (!in.isReadable()) {
            throw IncompleteInputException.INSTANCE;
        }
        if (in.getByte(in.readerIndex()) != (byte) '$') {
            return null;
        }
        in.skipBytes(1);
        long length = readAsciiLong(in, "invalid bulk length");
        if (length == -1L) {
            return null;
        }
        if (length < -1L || length > limits.maxBulkLength()) {
            throw new RespProtocolException("invalid bulk length");
        }
        trackFrameBytes(length + 2L);
        if (in.readableBytes() < length + 2L) {
            throw IncompleteInputException.INSTANCE;
        }
        byte[] data = new byte[(int) length];
        in.readBytes(data);
        expectCrLf(in);
        return data;
    }

    private static Object maybePromoteFastMset(RespArray array) {
        List<RespValue> values = array.values();
        int argc = values.size();
        if (argc < 3 || argc > MAX_FAST_MSET_ARGC || (argc & 1) == 0) {
            return array;
        }
        if (!(values.get(0) instanceof RespBulkString cmdBulk)) {
            return array;
        }
        byte[] cmd = cmdBulk.bytes();
        if (cmd.length != 4 || !eqAscii4(cmd, 'm', 's', 'e', 't')) {
            return array;
        }
        byte[][] kvPairs = new byte[argc - 1][];
        for (int i = 1; i < argc; i++) {
            if (!(values.get(i) instanceof RespBulkString arg)) {
                return array;
            }
            kvPairs[i - 1] = arg.bytes();
        }
        return FastRespCommand.mset(kvPairs);
    }

    private static boolean eqAscii4(byte[] bytes, char c0, char c1, char c2, char c3) {
        return lowerAscii(bytes[0]) == c0
                && lowerAscii(bytes[1]) == c1
                && lowerAscii(bytes[2]) == c2
                && lowerAscii(bytes[3]) == c3;
    }

    private static boolean eqAscii3(ByteBuf in, int off, char c0, char c1, char c2) {
        return lowerAscii(in.getByte(off)) == c0
                && lowerAscii(in.getByte(off + 1)) == c1
                && lowerAscii(in.getByte(off + 2)) == c2;
    }

    private static boolean eqAscii4(ByteBuf in, int off, char c0, char c1, char c2, char c3) {
        return lowerAscii(in.getByte(off)) == c0
                && lowerAscii(in.getByte(off + 1)) == c1
                && lowerAscii(in.getByte(off + 2)) == c2
                && lowerAscii(in.getByte(off + 3)) == c3;
    }

    private static int lowerAscii(byte raw) {
        int c = raw & 0xFF;
        return (c >= 'A' && c <= 'Z') ? (c + 32) : c;
    }

    private String strictBulkErrorMessage() {
        ArrayFrame top = frameStack.peek();
        return (top == null || top.items.isEmpty())
                ? "command name must be a bulk string"
                : "command arguments must be bulk strings";
    }

    private RespValue parseBulkString(ByteBuf in) throws IncompleteInputException {
        long length = readAsciiLong(in, "invalid bulk length");
        if (length == -1) {
            if (strictRequestMode) {
                throw new RespProtocolException(frameStack.isEmpty() ? "expected array" : strictBulkErrorMessage());
            }
            trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES);
            return RespNull.BULK_STRING;
        }
        if (length < -1 || length > limits.maxBulkLength()) {
            throw new RespProtocolException("invalid bulk length");
        }
        if (strictRequestMode && frameStack.isEmpty()) {
            throw new RespProtocolException("expected array");
        }
        if (currentFrameDeclaredBytes + length + 2L > limits.maxQueryBufferBytes()) {
            throw new RespProtocolException("max query buffer length exceeded");
        }
        if (currentFrameAllocBytes + PER_ELEMENT_ALLOC_OVERHEAD_BYTES + length > limits.maxFrameAllocBytes()) {
            throw new RespProtocolException("max frame allocation budget exceeded");
        }
        if (in.readableBytes() < length + 2) {
            throw IncompleteInputException.INSTANCE;
        }
        trackFrameBytes(length + 2L);
        trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES + length);
        byte[] data = new byte[(int) length];
        in.readBytes(data);
        expectCrLf(in);
        return new RespBulkString(data);
    }

    private RespValue parseInline(ByteBuf in) throws IncompleteInputException {
        String line = readLine(in);
        if (line.isBlank()) {
            throw new RespProtocolException("empty request");
        }
        String[] tokens = line.trim().split("\\s+");
        trackFrameElements(tokens.length + 1L);
        List<RespValue> values = new ArrayList<>(tokens.length);
        for (String token : tokens) {
            byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
            trackFrameAllocBytes(PER_ELEMENT_ALLOC_OVERHEAD_BYTES + bytes.length);
            values.add(new RespBulkString(bytes));
        }
        return new RespArray(values);
    }

    /**
     * 零分配直读 ASCII 有符号 64 位整数（以 CRLF 结尾），兼容前后空白。
     * 避免为每条 RESP 帧头分配临时 byte[] 与 String。
     */
    private long readAsciiLong(ByteBuf in, String error) throws IncompleteInputException {
        int start = in.readerIndex();
        int readable = in.readableBytes();
        int cr = in.forEachByte(start, readable, ByteProcessor.FIND_CR);
        if (cr < 0) {
            if (readable > MAX_INLINE_LENGTH) {
                throw new RespProtocolException("too big inline request");
            }
            throw IncompleteInputException.INSTANCE;
        }
        if (cr + 1 >= in.writerIndex()) {
            throw IncompleteInputException.INSTANCE;
        }
        if (in.getByte(cr + 1) != (byte) '\n') {
            throw new RespProtocolException("expected CRLF");
        }
        int lineLength = cr - start;
        if (lineLength > MAX_INLINE_LENGTH) {
            throw new RespProtocolException("too big inline request");
        }
        int p = start;
        int end = cr;
        while (p < end && in.getByte(p) <= ' ') {
            p++;
        }
        while (end > p && in.getByte(end - 1) <= ' ') {
            end--;
        }
        if (p >= end) {
            throw new RespProtocolException(error);
        }
        boolean negative = false;
        byte first = in.getByte(p);
        if (first == '-') {
            negative = true;
            p++;
        } else if (first == '+') {
            p++;
        }
        if (p >= end) {
            throw new RespProtocolException(error);
        }
        // 使用负数累计以精确覆盖 Long.MIN_VALUE（-9223372036854775808）
        long limit = negative ? Long.MIN_VALUE : -Long.MAX_VALUE;
        long multmin = limit / 10L;
        long result = 0L;
        while (p < end) {
            int digit = in.getByte(p++) - '0';
            if (digit < 0 || digit > 9) {
                throw new RespProtocolException(error);
            }
            if (result < multmin) {
                throw new RespProtocolException(error);
            }
            result *= 10L;
            if (result < limit + digit) {
                throw new RespProtocolException(error);
            }
            result -= digit;
        }
        in.readerIndex(cr + 2);
        return negative ? result : -result;
    }

    private String readLine(ByteBuf in) throws IncompleteInputException {
        int start = in.readerIndex();
        int readable = in.readableBytes();
        int cr = in.forEachByte(start, readable, ByteProcessor.FIND_CR);
        if (cr < 0) {
            if (readable > MAX_INLINE_LENGTH) {
                throw new RespProtocolException("too big inline request");
            }
            throw IncompleteInputException.INSTANCE;
        }
        if (cr + 1 >= in.writerIndex()) {
            throw IncompleteInputException.INSTANCE;
        }
        if (in.getByte(cr + 1) != (byte) '\n') {
            throw new RespProtocolException("expected CRLF");
        }
        int lineLength = cr - start;
        if (lineLength > MAX_INLINE_LENGTH) {
            throw new RespProtocolException("too big inline request");
        }
        String line = in.toString(start, lineLength, StandardCharsets.UTF_8);
        in.readerIndex(cr + 2);
        return line;
    }

    private void expectCrLf(ByteBuf in) {
        if (in.readByte() != (byte) '\r' || in.readByte() != (byte) '\n') {
            throw new RespProtocolException("expected CRLF after bulk data");
        }
    }

    /** 输入不足的内部无栈单例信号，避免拆包时抓取 JVM 栈帧。 */
    private static final class IncompleteInputException extends Exception {
        private static final long serialVersionUID = 1L;
        static final IncompleteInputException INSTANCE = new IncompleteInputException();

        private IncompleteInputException() {
            super(null, null, false, false);
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }
}
