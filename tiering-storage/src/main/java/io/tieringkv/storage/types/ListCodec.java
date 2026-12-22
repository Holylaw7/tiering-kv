package io.tieringkv.storage.types;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** List 编码（ADR-0276）：顺序元素，4 字节长度前缀。 */
public final class ListCodec {

    private ListCodec() {
    }

    public static byte[] encode(List<byte[]> elements) {
        CodecBounds.checkCollectionWriteLimits(elements.size(), 0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(TypedValueCodec.encodeInt(elements.size()));
        for (byte[] element : elements) {
            writeBytes(out, element);
        }
        byte[] encoded = out.toByteArray();
        CodecBounds.checkCollectionWriteLimits(elements.size(), encoded.length);
        return encoded;
    }

    public static List<byte[]> decode(byte[] payload) {
        int count = CodecBounds.readCount(payload, 0, 4);
        int offset = 4;
        List<byte[]> elements = new ArrayList<>(CodecBounds.initialCapacity(count));
        for (int i = 0; i < count; i++) {
            byte[] element = CodecBounds.readLengthPrefixedBytes(payload, offset);
            offset += 4 + element.length;
            elements.add(element);
        }
        return elements;
    }

    private static void writeBytes(ByteArrayOutputStream out,
                                   byte[] bytes) {
        out.writeBytes(TypedValueCodec.encodeInt(bytes.length));
        out.writeBytes(bytes);
    }
}
