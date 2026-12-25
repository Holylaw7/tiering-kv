package io.tieringkv.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 2 Step 2.2 Red -> Green 证伪单测（M2-P1-01）：
 * <ul>
 *   <li>嵌套数组总元素预算必须跨层累计并在分配前 Fail-Fast（阻止 {@code 160 × *65536 × +\r\n} 1048 万元素爆炸）；</li>
 *   <li>大数组拆包/半包必须按增量状态机线性恢复，严禁每次半包回退帧头 O(N²) 重解析与重复分配。</li>
 * </ul>
 */
@Timeout(15)
class Wave2ProtocolBoundsFalsificationTest {

    @Test
    void m2_p1_01_nestedArrayTotalElementExplosionIsRejectedImmediately() {
        EmbeddedChannel ch = new EmbeddedChannel(new RespDecoder(true));
        try {
            // 仅需发送外层 *160 和前 4 个 *65536 头即可累计超限，绝不等完整 31 MiB 到达
            StringBuilder payload = new StringBuilder();
            payload.append("*160\r\n");
            for (int i = 0; i < 4; i++) {
                payload.append("*65536\r\n");
                for (int j = 0; j < 4; j++) {
                    payload.append("+\r\n");
                }
            }
            ByteBuf buf = Unpooled.copiedBuffer(payload.toString(), StandardCharsets.US_ASCII);
            assertThatThrownBy(() -> ch.writeInbound(buf))
                    .isInstanceOf(DecoderException.class)
                    .hasCauseInstanceOf(RespProtocolException.class);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void m2_p1_01_halfPacket65kArrayDecodesInLinearTimeWithoutQuadraticReparse() {
        int count = 65_000;
        StringBuilder sb = new StringBuilder(count * 4 + 16);
        sb.append('*').append(count).append("\r\n");
        for (int i = 0; i < count; i++) {
            sb.append(":1\r\n");
        }
        byte[] wire = sb.toString().getBytes(StandardCharsets.US_ASCII);

        EmbeddedChannel ch = new EmbeddedChannel(new RespDecoder(false));
        try {
            long startNanos = System.nanoTime();
            // 模拟碎片化半包到达（每次 64 字节，约 4000+ 次 decode 调用）：
            // 旧实现 O(N²) 会重解析 ~1.3 亿次元素并耗时数秒；增量解析应在 < 500ms 内完成
            int chunk = 64;
            for (int off = 0; off < wire.length; off += chunk) {
                int len = Math.min(chunk, wire.length - off);
                ch.writeInbound(Unpooled.wrappedBuffer(wire, off, len));
            }
            long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
            Object decoded = ch.readInbound();
            assertThat(decoded).isInstanceOf(RespArray.class);
            assertThat(((RespArray) decoded).values()).hasSize(count);
            assertThat(elapsedMillis)
                    .as("65,000-element fragmented array must decode linearly (< 500ms), actual=%dms", elapsedMillis)
                    .isLessThan(500L);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void m2_p1_01_cumulativeWireBytesAcrossIncrementalChunksStillEnforceMaxQueryBuffer() {
        RespDecoder.ProtocolLimits tight = new RespDecoder.ProtocolLimits(4096, 2048, 65_536, 64);
        EmbeddedChannel ch = new EmbeddedChannel(new RespDecoder(false, tight));
        try {
            ch.writeInbound(Unpooled.copiedBuffer("*100\r\n", StandardCharsets.US_ASCII));
            boolean rejected = false;
            byte[] elem = "$100\r\n".concat("a".repeat(100)).concat("\r\n").getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < 60; i++) {
                try {
                    ch.writeInbound(Unpooled.wrappedBuffer(elem));
                } catch (DecoderException ex) {
                    assertThat(ex.getCause()).isInstanceOf(RespProtocolException.class);
                    rejected = true;
                    break;
                }
            }
            assertThat(rejected)
                    .as("incremental frame exceeding maxQueryBufferBytes across chunks must be rejected")
                    .isTrue();
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void m2_p1_01_serverRequestModeRejectsNonBulkAndNestedFramesOnFirstByte() {
        String[] malformed = {
                "*65000\r\n:",
                "*160\r\n*",
                "*0\r\n",
                "*-1\r\n",
                "+PING\r\n",
                "-ERR\r\n",
                ":1\r\n",
                "$1\r\na\r\n",
                "*2\r\n$3\r\nGET\r\n:1\r\n",
                "*2\r\n$3\r\nGET\r\n$-1\r\n",
                "*2\r\n$-1\r\n$1\r\nk\r\n"
        };
        for (String frame : malformed) {
            EmbeddedChannel ch = new EmbeddedChannel(RespDecoder.forServerRequests(true));
            try {
                assertThatThrownBy(() -> ch.writeInbound(Unpooled.copiedBuffer(frame, StandardCharsets.US_ASCII)))
                        .as("strict server request mode must reject malformed frame %s immediately", frame)
                        .isInstanceOf(DecoderException.class)
                        .hasCauseInstanceOf(RespProtocolException.class);
            } finally {
                ch.finishAndReleaseAll();
            }
        }

        // 合法 bulk 数组与内联命令在服务端请求模式下均正常通过
        EmbeddedChannel okCh = new EmbeddedChannel(
                RespDecoder.forServerRequests(true, RespDecoder.ProtocolLimits.defaults()));
        try {
            okCh.writeInbound(Unpooled.copiedBuffer("PING\r\n*2\r\n$3\r\nGET\r\n$1\r\nk\r\n",
                    StandardCharsets.US_ASCII));
            Object first = okCh.readInbound();
            Object second = okCh.readInbound();
            assertThat(first).isInstanceOf(RespArray.class);
            assertThat(second).isInstanceOf(FastRespCommand.class);
        } finally {
            okCh.finishAndReleaseAll();
        }
    }
}
