package io.tieringkv.storage.cold;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * 纯标准 JDK 25 LZ4 Raw Block 编解码器（ADR-0397 Wave 10D · B3，零第三方依赖）：
 * <ul>
 *   <li>严格遵循 LZ4 Raw Block 字节格式（Token + Literals + 2B LE Offset + Match）；</li>
 *   <li>压缩端使用 {@link VarHandle} 4B/8B 向量化哈希匹配 + 不可压缩加速步进；超过目标输出上限立即返回 {@code -1} 零膨胀；</li>
 *   <li>解压端直接从 {@link ByteBuffer}（含 {@code DirectByteBuffer}/{@code MappedByteBuffer}）绝对位置读取，
 *       任何截断、非法偏移、长度溢出或输出长度不匹配均 Fail-Closed 抛出 {@link ColdCorruptionException}。</li>
 * </ul>
 */
public final class Lz4BlockCodec {

    public static final int HASH_TABLE_SIZE = 1 << 12; // 4,096 ints = 16 KiB

    private static final int HASH_LOG = 12;
    private static final int MIN_MATCH = 4;
    private static final int LAST_LITERALS = 5;
    private static final int MFLIMIT = 12;
    private static final int MAX_DISTANCE = 65_535;
    private static final int ML_BITS = 4;
    private static final int ML_MASK = (1 << ML_BITS) - 1;
    private static final int RUN_MASK = (1 << (8 - ML_BITS)) - 1;
    private static final int SKIP_TRIGGER = 6;

    private static final VarHandle INT_LE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private Lz4BlockCodec() {
    }

    /** 分配可跨块复用的压缩哈希表（绑定至单个 {@link SSTableWriter} 实例，杜绝虚拟线程 ThreadLocal 泄漏）。 */
    public static int[] newHashTable() {
        return new int[HASH_TABLE_SIZE];
    }

    /**
     * 压缩 {@code src[srcOff, srcOff + srcLen)} 至 {@code dst[dstOff, dstOff + maxDstLen)}。
     *
     * @return 压缩后字节数；若输出将超过 {@code maxDstLen}（不可压缩或收益不足）立即中止并返回 {@code -1}
     */
    public static int compress(
            byte[] src,
            int srcOff,
            int srcLen,
            byte[] dst,
            int dstOff,
            int maxDstLen,
            int[] hashTable) {
        if (srcOff < 0 || srcLen < 0 || srcOff > src.length - srcLen
                || dstOff < 0 || maxDstLen < 0 || dstOff > dst.length - maxDstLen) {
            throw new IllegalArgumentException("invalid lz4 buffer bounds");
        }
        int[] table = (hashTable != null && hashTable.length >= HASH_TABLE_SIZE)
                ? hashTable
                : new int[HASH_TABLE_SIZE];

        int srcEnd = srcOff + srcLen;
        int dstLimit = dstOff + maxDstLen;
        int dOff = dstOff;
        int anchor = srcOff;

        if (srcLen >= MFLIMIT) {
            Arrays.fill(table, 0, HASH_TABLE_SIZE, -1);
            int mfLimit = srcEnd - MFLIMIT;
            int matchLimit = srcEnd - LAST_LITERALS;
            int sOff = srcOff;
            table[hash4((int) INT_LE.get(src, sOff))] = sOff;
            sOff++;

            mainLoop:
            while (sOff <= mfLimit) {
                int ref;
                int searchMatchNb = 1 << SKIP_TRIGGER;
                while (true) {
                    if (sOff > mfLimit) {
                        break mainLoop;
                    }
                    int h = hash4((int) INT_LE.get(src, sOff));
                    ref = table[h];
                    table[h] = sOff;
                    if (ref >= srcOff
                            && (sOff - ref) <= MAX_DISTANCE
                            && (int) INT_LE.get(src, ref) == (int) INT_LE.get(src, sOff)) {
                        break;
                    }
                    sOff += (searchMatchNb++ >>> SKIP_TRIGGER);
                }

                // 尽量向前回溯匹配起点，提高前缀重复键的压缩比
                while (sOff > anchor && ref > srcOff && src[sOff - 1] == src[ref - 1]) {
                    sOff--;
                    ref--;
                }

                int litLen = sOff - anchor;
                int matchLen = MIN_MATCH + commonBytes(src, ref + MIN_MATCH, sOff + MIN_MATCH, matchLimit);
                int mlCode = matchLen - MIN_MATCH;
                int needed = 1 + extraLenBytes(litLen, RUN_MASK) + litLen + 2 + extraLenBytes(mlCode, ML_MASK);
                if (dOff > dstLimit - needed) {
                    return -1;
                }

                int token = (Math.min(litLen, RUN_MASK) << ML_BITS) | Math.min(mlCode, ML_MASK);
                dst[dOff++] = (byte) token;
                if (litLen >= RUN_MASK) {
                    dOff = writeExtraLength(dst, dOff, litLen - RUN_MASK);
                }
                if (litLen > 0) {
                    System.arraycopy(src, anchor, dst, dOff, litLen);
                    dOff += litLen;
                }

                int offset = sOff - ref;
                dst[dOff++] = (byte) offset;
                dst[dOff++] = (byte) (offset >>> 8);

                if (mlCode >= ML_MASK) {
                    dOff = writeExtraLength(dst, dOff, mlCode - ML_MASK);
                }

                sOff += matchLen;
                anchor = sOff;
                if (sOff > mfLimit) {
                    break;
                }
                table[hash4((int) INT_LE.get(src, sOff - 2))] = sOff - 2;
            }
        }

        int lastLit = srcEnd - anchor;
        int lastNeeded = 1 + extraLenBytes(lastLit, RUN_MASK) + lastLit;
        if (dOff > dstLimit - lastNeeded) {
            return -1;
        }
        dst[dOff++] = (byte) (Math.min(lastLit, RUN_MASK) << ML_BITS);
        if (lastLit >= RUN_MASK) {
            dOff = writeExtraLength(dst, dOff, lastLit - RUN_MASK);
        }
        if (lastLit > 0) {
            System.arraycopy(src, anchor, dst, dOff, lastLit);
            dOff += lastLit;
        }
        return dOff - dstOff;
    }

    /**
     * 从任意 {@link ByteBuffer}（不移动 {@code position}/{@code limit}）解压至 {@code dst[dstOff, dstOff + expectedDstLen)}。
     * 所有畸形、截断、越界或非法偏移均统一抛出 {@link ColdCorruptionException}。
     */
    public static void decompress(
            ByteBuffer src,
            int srcOff,
            int srcLen,
            byte[] dst,
            int dstOff,
            int expectedDstLen) {
        if (src == null || dst == null
                || srcOff < 0 || srcLen < 0 || srcOff > src.limit() - srcLen
                || dstOff < 0 || expectedDstLen < 0 || dstOff > dst.length - expectedDstLen) {
            throw new ColdCorruptionException("invalid lz4 decompress bounds");
        }
        if (srcLen == 0) {
            if (expectedDstLen != 0) {
                throw new ColdCorruptionException("empty lz4 payload for non-empty output");
            }
            return;
        }

        int sPos = srcOff;
        int sEnd = srcOff + srcLen;
        int dPos = dstOff;
        int dEnd = dstOff + expectedDstLen;

        while (true) {
            if (sPos >= sEnd) {
                throw new ColdCorruptionException("truncated lz4 token");
            }
            int token = Byte.toUnsignedInt(src.get(sPos++));
            int litLen = token >>> ML_BITS;
            if (litLen == RUN_MASK) {
                int b;
                do {
                    if (sPos >= sEnd) {
                        throw new ColdCorruptionException("truncated lz4 literal length");
                    }
                    b = Byte.toUnsignedInt(src.get(sPos++));
                    litLen += b;
                    if (litLen > dEnd - dPos) {
                        throw new ColdCorruptionException("lz4 literal length exceeds output");
                    }
                } while (b == 255);
            }
            if (litLen > sEnd - sPos || litLen > dEnd - dPos) {
                throw new ColdCorruptionException("lz4 literal out of bounds");
            }
            if (litLen > 0) {
                src.get(sPos, dst, dPos, litLen);
                sPos += litLen;
                dPos += litLen;
            }
            if (sPos == sEnd) {
                break;
            }
            if (sEnd - sPos < 2) {
                throw new ColdCorruptionException("truncated lz4 match offset");
            }
            int offset = Byte.toUnsignedInt(src.get(sPos++))
                    | (Byte.toUnsignedInt(src.get(sPos++)) << 8);
            if (offset == 0 || offset > dPos - dstOff) {
                throw new ColdCorruptionException("invalid lz4 match offset: " + offset);
            }

            int matchLen = (token & ML_MASK) + MIN_MATCH;
            if ((token & ML_MASK) == ML_MASK) {
                int b;
                do {
                    if (sPos >= sEnd) {
                        throw new ColdCorruptionException("truncated lz4 match length");
                    }
                    b = Byte.toUnsignedInt(src.get(sPos++));
                    matchLen += b;
                    if (matchLen > dEnd - dPos) {
                        throw new ColdCorruptionException("lz4 match length exceeds output");
                    }
                } while (b == 255);
            }
            if (matchLen > dEnd - dPos) {
                throw new ColdCorruptionException("lz4 match exceeds output");
            }

            int matchSrc = dPos - offset;
            if (offset >= matchLen) {
                System.arraycopy(dst, matchSrc, dst, dPos, matchLen);
                dPos += matchLen;
            } else if (offset == 1) {
                Arrays.fill(dst, dPos, dPos + matchLen, dst[matchSrc]);
                dPos += matchLen;
            } else {
                int copyEnd = dPos + matchLen;
                while (dPos < copyEnd) {
                    dst[dPos++] = dst[matchSrc++];
                }
            }
        }

        if (dPos != dEnd) {
            throw new ColdCorruptionException("lz4 output size mismatch: expected="
                    + expectedDstLen + " actual=" + (dPos - dstOff));
        }
    }

    private static int hash4(int v) {
        return (v * 0x9E3779B1) >>> (32 - HASH_LOG);
    }

    private static int commonBytes(byte[] src, int ref, int sOff, int matchLimit) {
        int start = sOff;
        while (sOff <= matchLimit - Long.BYTES) {
            long diff = (long) LONG_LE.get(src, ref) ^ (long) LONG_LE.get(src, sOff);
            if (diff != 0L) {
                return (sOff - start) + (Long.numberOfTrailingZeros(diff) >>> 3);
            }
            ref += Long.BYTES;
            sOff += Long.BYTES;
        }
        while (sOff < matchLimit && src[ref] == src[sOff]) {
            ref++;
            sOff++;
        }
        return sOff - start;
    }

    private static int extraLenBytes(int len, int mask) {
        if (len < mask) {
            return 0;
        }
        return ((len - mask) / 255) + 1;
    }

    private static int writeExtraLength(byte[] dst, int dOff, int remaining) {
        while (remaining >= 255) {
            dst[dOff++] = (byte) 255;
            remaining -= 255;
        }
        dst[dOff++] = (byte) remaining;
        return dOff;
    }
}
