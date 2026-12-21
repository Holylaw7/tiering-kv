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

    public static final int DEFAULT_MAX_QUERY_BUFFER_BYTES = 32 * 1024 * 1024;
    public static final int DEFAULT_MAX_BULK_LENGTH = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_ARRAY_LENGTH = 65_536;
    public static final int DEFAULT_MAX_DECODE_BATCH = 64;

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

    /** RESP 入站安全上限配置（ADR-0404 B2-P0-1，JVM -D > ENV > 默认值）。 */
    public record ProtocolLimits(
            int maxQueryBufferBytes,
            int maxBulkLength,
            int maxArrayLength,
            int maxDecodeBatch) {

        public ProtocolLimits {
            if (maxQueryBufferBytes <= 0 || maxBulkLength <= 0
                    || maxArrayLength <= 0 || maxDecodeBatch <= 0) {
                throw new IllegalArgumentException("protocol limits must be positive");
            }
        }

        public static ProtocolLimits defaults() {
            return new ProtocolLimits(
                    DEFAULT_MAX_QUERY_BUFFER_BYTES,
                    DEFAULT_MAX_BULK_LENGTH,
                    DEFAULT_MAX_ARRAY_LENGTH,
                    DEFAULT_MAX_DECODE_BATCH);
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
            return new ProtocolLimits(maxQuery, maxBulk, maxArray, maxBatch);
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
    private long currentFrameDeclaredBytes;
    private boolean protocolFailed;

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
        this.emitFastCommands = emitFastCommands;
        this.limits = limits == null ? ProtocolLimits.resolve() : limits;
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
            if (in.readableBytes() > limits.maxQueryBufferBytes()) {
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
                int start = in.readerIndex();
                currentFrameDeclaredBytes = 0L;
                try {
                    if (emitFastCommands && in.getByte(start) == (byte) '*') {
                        FastRespCommand fast = tryParseFastCommand(in);
                        if (fast != null) {
                            out.add(fast);
                            continue;
                        }
                        in.readerIndex(start);
                        currentFrameDeclaredBytes = 0L;
                    }
                    out.add(parseValue(in, 0));
                } catch (IncompleteInputException e) {
                    in.readerIndex(start);
                    return;
                }
            }
        } catch (RespProtocolException e) {
            protocolFailed = true;
            in.skipBytes(in.readableBytes());
            throw e;
        }
    }

    private void trackFrameBytes(long bytes) {
        if (bytes > 0L) {
            currentFrameDeclaredBytes += bytes;
            if (currentFrameDeclaredBytes > limits.maxQueryBufferBytes()) {
                throw new RespProtocolException("max query buffer length exceeded");
            }
        }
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
                throw IncompleteInputException.INSTANCE;
            }
            byte[][] kvPairs = new byte[argCount][];
            for (int i = 0; i < argCount; i++) {
                byte[] arg = readFastBulkBytes(in);
                if (arg == null) {
                    return null;
                }
                kvPairs[i] = arg;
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

    private RespValue parseValue(ByteBuf in, int depth) throws IncompleteInputException {
        if (depth >= MAX_NESTING_DEPTH) {
            throw new RespProtocolException("max nesting depth exceeded");
        }
        if (!in.isReadable()) {
            throw IncompleteInputException.INSTANCE;
        }
        int start = in.readerIndex();
        byte type = in.readByte();
        switch (type) {
            case '+':
                return new RespSimpleString(readLine(in));
            case '-':
                return new RespError(readLine(in));
            case ':':
                return new RespInteger(readAsciiLong(in, "invalid integer"));
            case '$':
                return parseBulkString(in);
            case '*':
                return parseArray(in, depth);
            default:
                // 非 RESP 类型前缀按 inline 命令处理（如 PING\r\n）
                in.readerIndex(start);
                return parseInline(in);
        }
    }

    private RespValue parseBulkString(ByteBuf in) throws IncompleteInputException {
        long length = readAsciiLong(in, "invalid bulk length");
        if (length == -1) {
            return RespNull.BULK_STRING;
        }
        if (length < -1 || length > limits.maxBulkLength()) {
            throw new RespProtocolException("invalid bulk length");
        }
        trackFrameBytes(length + 2L);
        if (in.readableBytes() < length + 2) {
            throw IncompleteInputException.INSTANCE;
        }
        byte[] data = new byte[(int) length];
        in.readBytes(data);
        expectCrLf(in);
        return new RespBulkString(data);
    }

    private RespValue parseArray(ByteBuf in, int depth) throws IncompleteInputException {
        if (depth + 1 >= MAX_NESTING_DEPTH) {
            throw new RespProtocolException("max nesting depth exceeded");
        }
        long length = readAsciiLong(in, "invalid multibulk length");
        if (length == -1) {
            return RespNull.ARRAY;
        }
        if (length < -1 || length > limits.maxArrayLength()) {
            throw new RespProtocolException("invalid multibulk length");
        }
        if (length * MIN_ANY_RESP_ELEMENT_WIRE_BYTES > limits.maxQueryBufferBytes()) {
            throw new RespProtocolException("max query buffer length exceeded");
        }
        int capacity = (int) Math.min(length, 64);
        List<RespValue> values = new ArrayList<>(capacity);
        for (int i = 0; i < length; i++) {
            values.add(parseValue(in, depth + 1));
        }
        return new RespArray(values);
    }

    private RespValue parseInline(ByteBuf in) throws IncompleteInputException {
        String line = readLine(in);
        if (line.isBlank()) {
            throw new RespProtocolException("empty request");
        }
        String[] tokens = line.trim().split("\\s+");
        List<RespValue> values = new ArrayList<>(tokens.length);
        for (String token : tokens) {
            values.add(new RespBulkString(token.getBytes(StandardCharsets.UTF_8)));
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
