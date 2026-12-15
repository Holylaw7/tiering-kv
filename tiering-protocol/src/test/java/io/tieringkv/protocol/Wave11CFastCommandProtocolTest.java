package io.tieringkv.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 11C（ADR-0401）协议层证伪测试：
 * <ol>
 *   <li>{@link RespDecoder} 启用 {@code FastRespCommand} 在逐字节/随机拆包与粘包混合流下与标准解码器 100% 语义等价；</li>
 *   <li>大小写混合、二进制安全载荷（含 {@code \r\n} / {@code 0x00} / 非 UTF-8）、空值 {@code ""} 逐字节无损；</li>
 *   <li>非匹配命令（{@code SET EX}、多键 {@code DEL}、错参、内联命令、非 bulk 元素）无损回卷且绝不挂死；</li>
 *   <li>OOM 超限帧与畸形帧严格 Fail-Closed；</li>
 *   <li>{@link RespEncodedBuf#encodeBulkStringFromNio} 不修改共享 {@link ByteBuffer} 的 {@code position}/{@code limit}
 *       且释放/移交幂等零双重释放；</li>
 *   <li>Kill Switch 解析优先级 {@code CLI > JVM -D > ENV > YAML > 默认 true}。</li>
 * </ol>
 */
class Wave11CFastCommandProtocolTest {

    @Test
    void fragmentedAndStickyMixedStreamMatchesStandardDecoderExactly() {
        byte[] binaryVal = new byte[]{0x00, 0x01, '\r', '\n', (byte) 0x80, (byte) 0xFE, (byte) 0xFF, 'A'};
        ByteBuf wireBuf = Unpooled.buffer();
        try {
            // 1. GET (mixed case)
            writeArray(wireBuf, "gEt", "k1");
            // 2. SET (binary payload with CRLF & non-UTF8)
            writeRawArray(wireBuf, ascii("SeT"), ascii("bin:k"), binaryVal);
            // 3. SET empty value ""
            writeArray(wireBuf, "SET", "empty", "");
            // 4. single-key DEL
            writeArray(wireBuf, "dEl", "k1");
            // 5. multi-key DEL -> fallback RespArray
            writeArray(wireBuf, "DEL", "k1", "k2");
            // 6. SET EX -> fallback RespArray
            writeArray(wireBuf, "SET", "ttl:k", "v", "EX", "10");
            // 7. even-arg MSET -> FastRespCommand
            writeArray(wireBuf, "mSeT", "a", "1", "b", "2", "c", "");
            // 8. odd-arg MSET (wrong arity) -> fallback RespArray
            writeArray(wireBuf, "MSET", "onlykey");
            // 9. wrong-arity GET -> fallback RespArray
            writeArray(wireBuf, "GET");
            // 10. non-hot PING -> fallback RespArray
            writeArray(wireBuf, "PING");
            // 11. inline command -> fallback RespArray
            wireBuf.writeBytes("PING\r\n".getBytes(StandardCharsets.US_ASCII));

            byte[] wire = new byte[wireBuf.readableBytes()];
            wireBuf.getBytes(0, wire);

            List<RespValue> baseline = decodeWithChunkSize(wire, false, wire.length);
            assertThat(baseline).hasSize(11);

            for (int chunk : new int[]{1, 2, 3, 7, 19, wire.length}) {
                List<Object> rawFast = decodeRawWithChunkSize(wire, true, chunk);
                assertThat(rawFast).as("chunk=%d", chunk).hasSize(11);

                // 精确断言哪些走 FastRespCommand、哪些无损回卷为 RespArray
                assertThat(rawFast.get(0)).isInstanceOf(FastRespCommand.class);
                assertThat(((FastRespCommand) rawFast.get(0)).opcode()).isEqualTo(FastRespCommand.Opcode.GET);
                assertThat(rawFast.get(1)).isInstanceOf(FastRespCommand.class);
                assertThat(((FastRespCommand) rawFast.get(1)).value()).isEqualTo(binaryVal);
                assertThat(rawFast.get(2)).isInstanceOf(FastRespCommand.class);
                assertThat(((FastRespCommand) rawFast.get(2)).value()).isEmpty();
                assertThat(rawFast.get(3)).isInstanceOf(FastRespCommand.class);
                assertThat(((FastRespCommand) rawFast.get(3)).opcode()).isEqualTo(FastRespCommand.Opcode.DEL);
                assertThat(rawFast.get(4)).isInstanceOf(RespArray.class);
                assertThat(rawFast.get(5)).isInstanceOf(RespArray.class);
                assertThat(rawFast.get(6)).isInstanceOf(FastRespCommand.class);
                assertThat(((FastRespCommand) rawFast.get(6)).opcode()).isEqualTo(FastRespCommand.Opcode.MSET);
                assertThat(rawFast.get(7)).isInstanceOf(RespArray.class);
                assertThat(rawFast.get(8)).isInstanceOf(RespArray.class);
                assertThat(rawFast.get(9)).isInstanceOf(RespArray.class);
                assertThat(rawFast.get(10)).isInstanceOf(RespArray.class);

                // 所有元素物化后与标准解码器逐字节一致（命令名大小写归一化后一致）
                for (int i = 0; i < baseline.size(); i++) {
                    RespArray expected = (RespArray) baseline.get(i);
                    RespArray actual = rawFast.get(i) instanceof FastRespCommand fast
                            ? fast.toRespArray()
                            : (RespArray) rawFast.get(i);
                    assertThat(actual.values()).as("chunk=%d idx=%d", chunk, i)
                            .hasSameSizeAs(expected.values());
                    assertThat(new String(((RespBulkString) actual.values().get(0)).bytes(), StandardCharsets.US_ASCII))
                            .isEqualToIgnoringCase(new String(
                                    ((RespBulkString) expected.values().get(0)).bytes(), StandardCharsets.US_ASCII));
                    for (int j = 1; j < expected.values().size(); j++) {
                        assertThat(actual.values().get(j)).isEqualTo(expected.values().get(j));
                    }
                }
            }
        } finally {
            wireBuf.release();
        }
    }

    @Test
    void nonBulkArgumentsInHotCommandsFallbackCleanlyWithoutHanging() {
        String[] frames = new String[]{
                "*3\r\n$3\r\nSET\r\n:1\r\n:2\r\n",
                "*3\r\n$4\r\nMSET\r\n:1\r\n:2\r\n",
                "*2\r\n$3\r\nGET\r\n$-1\r\n",
                "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$-1\r\n",
                "*2\r\n:42\r\n$1\r\nk\r\n"
        };
        for (String frame : frames) {
            byte[] bytes = frame.getBytes(StandardCharsets.US_ASCII);
            List<RespValue> std = decodeWithChunkSize(bytes, false, bytes.length);
            List<Object> fast = decodeRawWithChunkSize(bytes, true, 1);
            assertThat(fast).as("frame=%s", frame).hasSize(1);
            assertThat(fast.get(0)).isEqualTo(std.get(0));
        }
    }

    @Test
    void oomAndMalformedFramesFailClosedIdenticallyToStandardDecoder() {
        String[] badFrames = new String[]{
                "*1048577\r\n$3\r\nGET\r\n$1\r\nk\r\n",
                "*2\r\n$3\r\nGET\r\n$536870913\r\n",
                "*2\r\n$3\r\nGET\r\n$-2\r\n",
                "*2\r\n$3\r\nGETXX$1\r\nk\r\n",
                "*2\r\n$3\r\nGET\r\n$2\r\nabXX",
                "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n:bad\r\n"
        };
        for (String frame : badFrames) {
            EmbeddedChannel fastCh = new EmbeddedChannel(new RespDecoder(true));
            EmbeddedChannel stdCh = new EmbeddedChannel(new RespDecoder(false));
            try {
                assertThatThrownBy(() -> fastCh.writeInbound(
                        Unpooled.copiedBuffer(frame, StandardCharsets.US_ASCII)))
                        .as("fast frame=%s", frame)
                        .isInstanceOf(DecoderException.class)
                        .hasCauseInstanceOf(RespProtocolException.class);
                assertThatThrownBy(() -> stdCh.writeInbound(
                        Unpooled.copiedBuffer(frame, StandardCharsets.US_ASCII)))
                        .as("std frame=%s", frame)
                        .isInstanceOf(DecoderException.class)
                        .hasCauseInstanceOf(RespProtocolException.class);
            } finally {
                fastCh.finishAndReleaseAll();
                stdCh.finishAndReleaseAll();
            }
        }
    }

    @Test
    void encodedBufCopiesDirectNioWithoutMutatingPositionOrLimitAndReleasesExactlyOnce() {
        int[] lengths = {0, 1, 17, 1024, 1025, 16_384};
        for (int len : lengths) {
            ByteBuffer direct = ByteBuffer.allocateDirect(len + 64);
            byte[] payload = new byte[len];
            for (int i = 0; i < len; i++) {
                payload[i] = (byte) ((i * 31 + 7) & 0xFF);
            }
            int offset = 19;
            direct.position(offset);
            direct.put(payload);
            direct.position(5).limit(len + 40);
            ByteBuffer readOnlyView = direct.asReadOnlyBuffer();

            RespEncodedBuf encoded = RespEncodedBuf.encodeBulkStringFromNio(readOnlyView, offset, len);
            // 绝不可修改共享只读视图的 position / limit
            assertThat(readOnlyView.position()).isEqualTo(5);
            assertThat(readOnlyView.limit()).isEqualTo(len + 40);

            ByteBuf out = Unpooled.buffer();
            try {
                RespEncoder.write(out, encoded, RespVersion.RESP2);
                assertThat(encoded.isReleased()).isTrue();
                // 幂等二次释放不得抛异常
                encoded.release();
                assertThat(encoded.detach()).isNull();

                ByteBuf expected = Unpooled.buffer();
                try {
                    RespEncoder.write(expected, new RespBulkString(payload), RespVersion.RESP2);
                    assertThat(out).isEqualTo(expected);
                } finally {
                    expected.release();
                }
            } finally {
                out.release();
            }

            // 验证 RESP3 编码与 detach 直接移交所有权路径
            RespEncodedBuf encodedV3 = RespEncodedBuf.encodeBulkStringFromNio(readOnlyView, offset, len);
            ByteBuf detached = encodedV3.detach();
            assertThat(detached).isNotNull();
            assertThat(detached.refCnt()).isEqualTo(1);
            assertThat(encodedV3.detach()).isNull();
            byte[] actualBytes = new byte[detached.readableBytes()];
            detached.getBytes(detached.readerIndex(), actualBytes);
            detached.release();
            assertThat(detached.refCnt()).isEqualTo(0);

            byte[] expectedHeader = ("$" + len + "\r\n").getBytes(StandardCharsets.US_ASCII);
            assertThat(Arrays.copyOfRange(actualBytes, 0, expectedHeader.length)).isEqualTo(expectedHeader);
            assertThat(Arrays.copyOfRange(actualBytes, expectedHeader.length, expectedHeader.length + len))
                    .isEqualTo(payload);
            assertThat(actualBytes[actualBytes.length - 2]).isEqualTo((byte) '\r');
            assertThat(actualBytes[actualBytes.length - 1]).isEqualTo((byte) '\n');
        }
    }

    @Test
    void fastCommandKillSwitchPrecedenceCliOverPropOverEnvOverYamlOverDefault() {
        Map<String, String> propFalse = Map.of(RespDecoder.SYSPROP_FAST_COMMAND, "false");
        Map<String, String> envFalse = Map.of(RespDecoder.ENV_FAST_COMMAND, "false");
        Map<String, String> envTrue = Map.of(RespDecoder.ENV_FAST_COMMAND, "true");

        // Default true
        assertThat(RespDecoder.resolveFastCommandEnabled(null, null, k -> null, k -> null)).isTrue();
        // YAML overrides default
        assertThat(RespDecoder.resolveFastCommandEnabled(null, false, k -> null, k -> null)).isFalse();
        // ENV overrides YAML
        assertThat(RespDecoder.resolveFastCommandEnabled(null, true, k -> null, envFalse::get)).isFalse();
        assertThat(RespDecoder.resolveFastCommandEnabled(null, false, k -> null, envTrue::get)).isTrue();
        // JVM -D overrides ENV & YAML
        assertThat(RespDecoder.resolveFastCommandEnabled(null, true, propFalse::get, envTrue::get)).isFalse();
        // CLI overrides JVM -D, ENV & YAML
        assertThat(RespDecoder.resolveFastCommandEnabled("true", false, propFalse::get, envFalse::get)).isTrue();
        assertThat(RespDecoder.resolveFastCommandEnabled("false", true, k -> "true", envTrue::get)).isFalse();
        assertThat(RespDecoder.resolveFastCommandEnabled()).isTrue();
        assertThat(new RespDecoder().isEmitFastCommands()).isFalse();
        assertThat(new RespDecoder(true).isEmitFastCommands()).isTrue();
    }

    @Test
    void coversFastRespCommandAccessorsFallbackBranchesAndEncodedBufLifecycle() {
        FastRespCommand getCmd = FastRespCommand.get(ascii("k"));
        assertThat(getCmd.commandName()).isEqualTo("get");
        assertThat(getCmd.key()).isEqualTo(ascii("k"));
        assertThat(getCmd.value()).isNull();
        assertThat(getCmd.kvPairs()).isNull();

        FastRespCommand msetCmd = FastRespCommand.mset(new byte[][]{ascii("a"), ascii("1"), ascii("b"), ascii("2")});
        assertThat(msetCmd.commandName()).isEqualTo("mset");
        assertThat(msetCmd.key()).isEqualTo(ascii("a"));
        assertThat(msetCmd.kvPairs()).hasDimensions(4, 1);

        assertThatThrownBy(() -> FastRespCommand.mset(new byte[][]{ascii("only")}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FastRespCommand.mset(new byte[][]{ascii("a"), ascii("1"), ascii("b")}))
                .isInstanceOf(IllegalArgumentException.class);

        // 覆盖 3/4 字节非匹配命令名、argc<2、null array 与 MSET 中途非 bulk 回卷
        String[] extraFrames = new String[]{
                "*-1\r\n",
                "*0\r\n",
                "*2\r\n$3\r\nTTL\r\n$1\r\nk\r\n",
                "*3\r\n$4\r\nHGET\r\n$1\r\nk\r\n$1\r\nf\r\n",
                "*5\r\n$4\r\nMSET\r\n$1\r\na\r\n$1\r\n1\r\n$1\r\nb\r\n$-1\r\n"
        };
        for (String frame : extraFrames) {
            byte[] b = ascii(frame);
            assertThat(decodeRawWithChunkSize(b, true, 2))
                    .as("extra=%s", frame)
                    .isEqualTo(decodeWithChunkSize(b, false, b.length));
        }

        // 覆盖 cmdLen 越界 Fail-Closed
        EmbeddedChannel badCmdLen = new EmbeddedChannel(new RespDecoder(true));
        try {
            assertThatThrownBy(() -> badCmdLen.writeInbound(
                    Unpooled.copiedBuffer("*2\r\n$536870913\r\n", StandardCharsets.US_ASCII)))
                    .isInstanceOf(DecoderException.class)
                    .hasCauseInstanceOf(RespProtocolException.class);
        } finally {
            badCmdLen.finishAndReleaseAll();
        }

        // 覆盖 RespEncodedBuf 全部生命周期方法与负长度防线
        assertThatThrownBy(() -> RespEncodedBuf.encodeBulkStringFromNio(ByteBuffer.allocate(4), 0, -1))
                .isInstanceOf(IllegalArgumentException.class);
        RespEncodedBuf eb = RespEncodedBuf.encodeBulkStringFromNio(ByteBuffer.wrap(ascii("hello")), 0, 5);
        assertThat(eb.readableBytes()).isEqualTo(11);
        assertThat(eb.isReleased()).isFalse();
        RespEncodedBuf.releaseIfEncoded(eb);
        assertThat(eb.isReleased()).isTrue();
        assertThat(eb.readableBytes()).isZero();
        // 对非 RespEncodedBuf 与已释放对象安全无操作
        RespEncodedBuf.releaseIfEncoded(RespNull.BULK_STRING);
        ByteBuf emptyOut = Unpooled.buffer();
        try {
            eb.writeToAndRelease(emptyOut);
            assertThat(emptyOut.readableBytes()).isZero();
        } finally {
            emptyOut.release();
        }
    }

    private static List<RespValue> decodeWithChunkSize(byte[] wire, boolean fast, int chunkSize) {
        List<Object> raw = decodeRawWithChunkSize(wire, fast, chunkSize);
        List<RespValue> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            out.add((RespValue) item);
        }
        return out;
    }

    private static List<Object> decodeRawWithChunkSize(byte[] wire, boolean fast, int chunkSize) {
        EmbeddedChannel channel = new EmbeddedChannel(new RespDecoder(fast));
        try {
            for (int off = 0; off < wire.length; off += chunkSize) {
                int len = Math.min(chunkSize, wire.length - off);
                channel.writeInbound(Unpooled.wrappedBuffer(wire, off, len).copy());
            }
            List<Object> out = new ArrayList<>();
            Object item;
            while ((item = channel.readInbound()) != null) {
                out.add(item);
            }
            return out;
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static void writeArray(ByteBuf out, String... tokens) {
        byte[][] raw = new byte[tokens.length][];
        for (int i = 0; i < tokens.length; i++) {
            raw[i] = tokens[i].getBytes(StandardCharsets.UTF_8);
        }
        writeRawArray(out, raw);
    }

    private static void writeRawArray(ByteBuf out, byte[]... tokens) {
        out.writeBytes(("*" + tokens.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (byte[] token : tokens) {
            out.writeBytes(("$" + token.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.writeBytes(token);
            out.writeByte('\r').writeByte('\n');
        }
    }
}
