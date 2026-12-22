package io.tieringkv.storage.types;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0404 Batch 2 Step 3 证伪测试（B2-P1-1）：
 * 全部复合 Codec（Hash/List/Set/ZSet/Stream/MultiModel）对畸形、负长度、超大 count 与截断载荷
 * 必须零 OOM、零 NegativeArraySizeException/AIOOBE，统一抛出 {@link IllegalArgumentException}。
 */
class Batch2CodecBoundsFalsificationTest {

    private static byte[] intBytes(int... ints) {
        ByteBuffer buf = ByteBuffer.allocate(ints.length * 4);
        for (int v : ints) {
            buf.putInt(v);
        }
        return buf.array();
    }

    @Test
    void malformedPayloadsRejectedWithoutOomOrNegativeArraySize() {
        byte[] hugeCount = intBytes(1_000_000_000);
        byte[] negativeCount = intBytes(-5);
        byte[] truncatedHeader = new byte[]{0, 1};
        byte[] negativeElemLen = intBytes(1, -10);
        byte[] truncatedElem = intBytes(1, 500, 1);

        for (byte[] bad : new byte[][]{hugeCount, negativeCount, truncatedHeader, negativeElemLen, truncatedElem}) {
            assertThatThrownBy(() -> HashCodec.decode(bad))
                    .as("HashCodec bad len=%d", bad.length)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ListCodec.decode(bad))
                    .as("ListCodec bad len=%d", bad.length)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> SetCodec.decode(bad))
                    .as("SetCodec bad len=%d", bad.length)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ZSetCodec.decode(bad))
                    .as("ZSetCodec bad len=%d", bad.length)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> StreamCodec.decodeAll(bad))
                    .as("StreamCodec bad len=%d", bad.length)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        byte[] emptyTs = TypedValueCodec.encode(ValueType.TIME_SERIES, new byte[]{1, 2});
        assertThatThrownBy(() -> MultiModelCodec.decodeTimeSeries(emptyTs))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] emptyVec = TypedValueCodec.encode(ValueType.VECTOR, new byte[]{1, 2});
        assertThatThrownBy(() -> MultiModelCodec.decodeVector(emptyVec))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
