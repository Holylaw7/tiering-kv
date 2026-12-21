package io.tieringkv.storage.types;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** ZSet 编码（ADR-0276）：score(double) + member 列表。 */
public final class ZSetCodec {

    /** 有序成员：score + member。 */
    public record Member(double score, ByteArrayKey member) {
    }

    private ZSetCodec() {
    }

    public static byte[] encode(List<Member> members) {
        CodecBounds.checkCollectionWriteLimits(members.size(), 0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(TypedValueCodec.encodeInt(members.size()));
        for (Member member : members) {
            long bits = Double.doubleToLongBits(member.score());
            byte[] scoreBytes = new byte[8];
            for (int i = 0; i < 8; i++) {
                scoreBytes[i] = (byte) (bits >>> (56 - i * 8));
            }
            out.writeBytes(scoreBytes);
            out.writeBytes(TypedValueCodec.encodeInt(
                    member.member().data().length));
            out.writeBytes(member.member().data());
        }
        byte[] encoded = out.toByteArray();
        CodecBounds.checkCollectionWriteLimits(members.size(), encoded.length);
        return encoded;
    }

    public static List<Member> decode(byte[] payload) {
        int count = CodecBounds.readCount(payload, 0, 12);
        int offset = 4;
        List<Member> members = new ArrayList<>(CodecBounds.initialCapacity(count));
        for (int i = 0; i < count; i++) {
            long bits = CodecBounds.readLong(payload, offset);
            offset += 8;
            byte[] member = CodecBounds.readLengthPrefixedBytes(payload, offset);
            offset += 4 + member.length;
            members.add(new Member(Double.longBitsToDouble(bits),
                    new ByteArrayKey(member)));
        }
        return members;
    }
}
