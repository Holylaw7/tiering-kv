package io.tieringkv.storage.cold;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** 二进制键比较工具（无符号字典序，与 MemTable 一致）。 */
public final class Keys {

    private Keys() {
    }

    public static int compare(byte[] a, byte[] b) {
        return Arrays.compareUnsigned(a, b);
    }

    /** 无符号字典序比较两个 ByteBuffer 有效区间 [position, limit)，与 {@link #compare(byte[], byte[])} 严格一致。 */
    public static int compareBuffers(ByteBuffer a, ByteBuffer b) {
        if (a == b) {
            return 0;
        }
        if (a.hasArray() && b.hasArray()) {
            return Arrays.compareUnsigned(
                    a.array(), a.arrayOffset() + a.position(), a.arrayOffset() + a.limit(),
                    b.array(), b.arrayOffset() + b.position(), b.arrayOffset() + b.limit());
        }
        int lenA = a.remaining();
        int lenB = b.remaining();
        int min = Math.min(lenA, lenB);
        int posA = a.position();
        int posB = b.position();
        for (int i = 0; i < min; i++) {
            int cmp = Integer.compare(Byte.toUnsignedInt(a.get(posA + i)), Byte.toUnsignedInt(b.get(posB + i)));
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(lenA, lenB);
    }

    public static ByteBuffer wrap(byte[] key) {
        return ByteBuffer.wrap(key);
    }
}
