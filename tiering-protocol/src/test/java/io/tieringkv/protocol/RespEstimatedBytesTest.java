package io.tieringkv.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 1 Step 1.1（M2-P0-01）：验证 RespValue.estimatedEncodedBytes 覆盖全部 12 种 RESP2/RESP3 变体，
 * 且 RespEncodedBuf.encodedBytes() 在 release() 后仍可安全读取（防双重释放与记账漂移）。
 */
class RespEstimatedBytesTest {

    @Test
    void estimatedEncodedBytesCoversAllRespValueTypes() {
        assertThat(RespNull.BULK_STRING.estimatedEncodedBytes()).isEqualTo(8L);
        assertThat(new RespSimpleString("OK").estimatedEncodedBytes()).isEqualTo(5L);
        assertThat(new RespError("ERR boom").estimatedEncodedBytes()).isEqualTo(11L);
        assertThat(new RespBigNumber("12345678901234567890").estimatedEncodedBytes()).isEqualTo(23L);
        assertThat(new RespInteger(42L).estimatedEncodedBytes()).isEqualTo(16L);
        assertThat(new RespDouble(3.14).estimatedEncodedBytes()).isEqualTo(24L);
        assertThat(new RespBulkString("hello".getBytes(StandardCharsets.UTF_8)).estimatedEncodedBytes())
                .isEqualTo(21L);
        assertThat(new RespArray(List.of(
                new RespSimpleString("OK"),
                new RespBulkString("abc".getBytes(StandardCharsets.UTF_8)))).estimatedEncodedBytes())
                .isEqualTo(16L + 5L + 19L);
        assertThat(new RespMap(List.of(
                new RespSimpleString("k"),
                new RespInteger(1))).estimatedEncodedBytes())
                .isEqualTo(16L + 4L + 16L);
        assertThat(new RespSet(List.of(new RespSimpleString("a"))).estimatedEncodedBytes())
                .isEqualTo(16L + 4L);
        assertThat(new RespPush("pubsub", List.of(new RespSimpleString("ch"))).estimatedEncodedBytes())
                .isEqualTo(6L + 16L + 5L);

        ByteBuf buf = Unpooled.copiedBuffer("$5\r\nhello\r\n", StandardCharsets.US_ASCII);
        RespEncodedBuf encoded = new RespEncodedBuf(buf);
        assertThat(encoded.encodedBytes()).isEqualTo(11);
        assertThat(encoded.estimatedEncodedBytes()).isEqualTo(11L);
        encoded.release();
        // 释放后 cached encodedBytes 仍可安全读取且不抛 IllegalReferenceCountException
        assertThat(encoded.encodedBytes()).isEqualTo(11);
        assertThat(encoded.estimatedEncodedBytes()).isEqualTo(11L);
    }
}
