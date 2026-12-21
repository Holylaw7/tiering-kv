package io.tieringkv.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0404 Batch 2 Step 1 证伪测试（B2-P0-1）：
 * <ol>
 *   <li>默认 Bulk 上限收紧至 16 MiB、Array 上限收紧至 65,536，超限立即 Fail-Closed；</li>
 *   <li>入站查询缓冲累计字节超过 32 MiB 上限立即抛 {@link RespProtocolException} 阻断 OOM；</li>
 *   <li>单包大流水线按切片（<= 64 帧）让渡，下游暂停 {@code autoRead=false} 时立刻停止继续解码后续帧。</li>
 * </ol>
 */
class Batch2ProtocolLimitsFalsificationTest {

    @Test
    void defaultBulkAndArrayLimitsTightenedTo16MiBAnd65536() {
        String[] rejected = {
                "*2\r\n$3\r\nGET\r\n$16777217\r\n",   // 16 MiB + 1
                "*65537\r\n$4\r\nPING\r\n"          // 65536 + 1
        };
        for (boolean fast : new boolean[]{false, true}) {
            for (String wire : rejected) {
                EmbeddedChannel ch = new EmbeddedChannel(new RespDecoder(fast));
                try {
                    assertThatThrownBy(() -> ch.writeInbound(
                            Unpooled.copiedBuffer(wire, StandardCharsets.US_ASCII)))
                            .as("fast=%s wire=%s", fast, wire)
                            .isInstanceOf(DecoderException.class)
                            .hasCauseInstanceOf(RespProtocolException.class);
                } finally {
                    ch.finishAndReleaseAll();
                }
            }
        }
    }

    @Test
    void queryBufferOver32MiBRejectedBeforeFullFrameCompletes() {
        EmbeddedChannel ch = new EmbeddedChannel(new RespDecoder(true));
        try {
            // 发送一个声明 10000 元素的数组，分块灌入超过 32 MiB 的半包数据（每块 1 MiB，每项 1 MiB）
            byte[] header = "*100\r\n".getBytes(StandardCharsets.US_ASCII);
            ch.writeInbound(Unpooled.wrappedBuffer(header));
            byte[] elemHeader = "$1048576\r\n".getBytes(StandardCharsets.US_ASCII);
            byte[] payload = new byte[1024 * 1024];
            byte[] crlf = "\r\n".getBytes(StandardCharsets.US_ASCII);

            boolean rejected = false;
            for (int i = 0; i < 40; i++) {
                ByteBuf chunk = Unpooled.buffer(elemHeader.length + payload.length + 2);
                chunk.writeBytes(elemHeader);
                chunk.writeBytes(payload);
                chunk.writeBytes(crlf);
                try {
                    ch.writeInbound(chunk);
                } catch (DecoderException e) {
                    assertThat(e).hasCauseInstanceOf(RespProtocolException.class);
                    rejected = true;
                    break;
                }
            }
            assertThat(rejected).as("32 MiB query buffer limit must reject oversized incomplete array").isTrue();
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void sliceDecodingYieldsWhenDownstreamPausesAutoRead() {
        AtomicInteger seen = new AtomicInteger();
        ChannelInboundHandlerAdapter pausingSink = new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (seen.incrementAndGet() >= 8) {
                    ctx.channel().config().setAutoRead(false);
                }
            }
        };
        EmbeddedChannel ch = new EmbeddedChannel(new RespDecoder(true), pausingSink);
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 200; i++) {
                sb.append("*2\r\n$3\r\nGET\r\n$2\r\nk1\r\n");
            }
            ch.writeInbound(Unpooled.copiedBuffer(sb.toString(), StandardCharsets.US_ASCII));
            // 首个切片最多解码 64 帧后检查 autoRead=false 即刻停下，不得一次吐出全部 200 帧
            assertThat(seen.get()).isLessThanOrEqualTo(64);
            assertThat(ch.config().isAutoRead()).isFalse();

            // 恢复 autoRead 并触发 RESUME_DECODE_EVENT 后，暂留 cumulation 中的剩余帧必须全部无损排空
            AtomicInteger pauseThreshold = new AtomicInteger(Integer.MAX_VALUE);
            ch.pipeline().remove(pausingSink);
            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    if (seen.incrementAndGet() >= pauseThreshold.get()) {
                        ctx.channel().config().setAutoRead(false);
                    }
                }
            });
            ch.config().setAutoRead(true);
            ch.pipeline().fireUserEventTriggered(RespDecoder.RESUME_DECODE_EVENT);
            assertThat(seen.get()).isEqualTo(200);
        } finally {
            ch.finishAndReleaseAll();
        }
    }
}
