package io.tieringkv.storage.types;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashSet;
import java.util.Set;

/** Set 编码（ADR-0276）：唯一元素 + 插入序。 */
public final class SetCodec {

    private SetCodec() {
    }

    public static byte[] encode(Set<ByteArrayKey> members) {
        CodecBounds.checkCollectionWriteLimits(members.size(), 0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(TypedValueCodec.encodeInt(members.size()));
        for (ByteArrayKey member : members) {
            out.writeBytes(TypedValueCodec.encodeInt(
                    member.data().length));
            out.writeBytes(member.data());
        }
        byte[] encoded = out.toByteArray();
        CodecBounds.checkCollectionWriteLimits(members.size(), encoded.length);
        return encoded;
    }

    public static Set<ByteArrayKey> decode(byte[] payload) {
        int count = CodecBounds.readCount(payload, 0, 4);
        int offset = 4;
        Set<ByteArrayKey> members = new LinkedHashSet<>(CodecBounds.initialCapacity(count));
        for (int i = 0; i < count; i++) {
            byte[] member = CodecBounds.readLengthPrefixedBytes(payload, offset);
            offset += 4 + member.length;
            members.add(new ByteArrayKey(member));
        }
        return members;
    }
}
