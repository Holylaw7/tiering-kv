package io.tieringkv.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Wave D2 P1-10 证伪测试：验证 RESP 数组嵌套深度上限，阻断 Netty 事件循环 StackOverflowError DoS。 */
class WaveD2ProtocolFalsificationTest {

    @Test
    void p1_10_deeplyNestedRespArrayThrowsProtocolExceptionInsteadOfStackOverflow() {
        // 构造 64 层嵌套数组（超过 MAX_NESTING_DEPTH=32）
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 64; i++) {
            deep.append("*1\r\n");
        }
        deep.append("$2\r\nOK\r\n");
        ByteBuf buf = Unpooled.copiedBuffer(deep.toString(), StandardCharsets.UTF_8);
        try {
            assertThatThrownBy(() -> RespDecoder.decodeSingle(buf))
                    .isInstanceOf(RespProtocolException.class)
                    .hasMessageContaining("nesting depth");
        } finally {
            buf.release();
        }
    }

    @Test
    void p1_10_shallowNestedRespArrayDecodesNormally() {
        StringBuilder shallow = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            shallow.append("*1\r\n");
        }
        shallow.append("+PONG\r\n");
        ByteBuf buf = Unpooled.copiedBuffer(shallow.toString(), StandardCharsets.UTF_8);
        try {
            RespValue decoded = RespDecoder.decodeSingle(buf);
            assertThat(decoded).isInstanceOf(RespArray.class);
        } finally {
            buf.release();
        }
    }
}
