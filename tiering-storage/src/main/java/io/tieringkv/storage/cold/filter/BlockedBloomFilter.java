package io.tieringkv.storage.cold.filter;

import io.tieringkv.storage.cold.ColdCorruptionException;
import io.tieringkv.storage.wal.ChecksumValidator;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * 64B Cache-Line Blocked Bloom Filter（ADR-0397 Wave 10D · B2）：
 * <ul>
 *   <li>每块严格 512 bit（64 字节 = 8 个连续 {@code long}），单次探测所有 {@code k} 个位均命中同一 CPU 缓存行；</li>
 *   <li>纯标准 JDK 25 {@link VarHandle} 8 字节字宽单趟哈希 + FastRange 零除法定位 + 零乘法 9-bit 位切片探测；</li>
 *   <li>序列化采用自描述 {@code "TKBF"} v2 头与全载荷 CRC32C 校验，拦截静默位翻转导致的假阴性。</li>
 * </ul>
 */
public final class BlockedBloomFilter implements KeyFilter {

    public static final int MAGIC = 0x544B4246; // "TKBF"
    public static final byte VERSION = 2;
    public static final int HEADER_SIZE = 20;
    public static final int WORDS_PER_BLOCK = 8;
    public static final int BITS_PER_BLOCK = WORDS_PER_BLOCK * Long.SIZE; // 512 bits = 64 bytes

    private static final int CRC_OFFSET = 5;
    private static final int CRC_PAYLOAD_OFFSET = 13;
    private static final int MAX_HASH_COUNT = 14;
    private static final int MAX_BLOCKS = (Integer.MAX_VALUE - HEADER_SIZE) / (WORDS_PER_BLOCK * Long.BYTES);

    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private final long[] words;
    private final int numBlocks;
    private final int hashCount;

    public BlockedBloomFilter(int expectedInsertions, double bitsPerKey) {
        if (expectedInsertions <= 0 || bitsPerKey <= 0.0 || !Double.isFinite(bitsPerKey)) {
            throw new IllegalArgumentException("expectedInsertions and bitsPerKey must be positive finite numbers");
        }
        long blocksLong = Math.max(1L, (long) Math.ceil((expectedInsertions * bitsPerKey) / BITS_PER_BLOCK));
        this.numBlocks = (int) Math.min(blocksLong, MAX_BLOCKS);
        // 512-bit 块内泊松分布最优点：10.0~11.0 bpk 时 k=6（10.5 bpk 理论 FPR = 0.7810% < v1 0.82%）
        int optK = (int) Math.floor(bitsPerKey * 0.62);
        this.hashCount = Math.max(1, Math.min(MAX_HASH_COUNT, optK));
        this.words = new long[this.numBlocks * WORDS_PER_BLOCK];
    }

    private BlockedBloomFilter(long[] words, int numBlocks, int hashCount) {
        this.words = words;
        this.numBlocks = numBlocks;
        this.hashCount = hashCount;
    }

    @Override
    public void put(byte[] key) {
        long h1 = hash64(key);
        int base = (int) (((h1 >>> 32) * numBlocks) >>> 32) << 3;
        long state = fmix64(h1 ^ 0x9e3779b97f4a7c15L);
        int k = hashCount;
        if (k <= 7) {
            long s = state;
            for (int i = 0; i < k; i++) {
                int bit = (int) (s & 511L);
                words[base + (bit >>> 6)] |= 1L << (bit & 63);
                s >>>= 9;
            }
            return;
        }
        int remaining = k;
        while (remaining > 0) {
            int batch = Math.min(7, remaining);
            long s = state;
            for (int i = 0; i < batch; i++) {
                int bit = (int) (s & 511L);
                words[base + (bit >>> 6)] |= 1L << (bit & 63);
                s >>>= 9;
            }
            remaining -= batch;
            if (remaining > 0) {
                state = fmix64(state ^ h1);
            }
        }
    }

    @Override
    public boolean mightContain(byte[] key) {
        long h1 = hash64(key);
        int base = (int) (((h1 >>> 32) * numBlocks) >>> 32) << 3;
        long state = fmix64(h1 ^ 0x9e3779b97f4a7c15L);
        int k = hashCount;
        if (k <= 7) {
            long s = state;
            for (int i = 0; i < k; i++) {
                int bit = (int) (s & 511L);
                if ((words[base + (bit >>> 6)] & (1L << (bit & 63))) == 0L) {
                    return false;
                }
                s >>>= 9;
            }
            return true;
        }
        int remaining = k;
        while (remaining > 0) {
            int batch = Math.min(7, remaining);
            long s = state;
            for (int i = 0; i < batch; i++) {
                int bit = (int) (s & 511L);
                if ((words[base + (bit >>> 6)] & (1L << (bit & 63))) == 0L) {
                    return false;
                }
                s >>>= 9;
            }
            remaining -= batch;
            if (remaining > 0) {
                state = fmix64(state ^ h1);
            }
        }
        return true;
    }

    /**
     * 序列化格式（20B 头 + {@code numBlocks * 64B}）：
     * {@code [MAGIC "TKBF" 4B][VER=2 1B][CRC32C 8B][HASH_COUNT 1B][RESERVED=0 2B][NUM_BLOCKS 4B][WORDS...]}。
     */
    @Override
    public byte[] serialize() {
        int totalBytes = HEADER_SIZE + words.length * Long.BYTES;
        ByteBuffer buffer = ByteBuffer.allocate(totalBytes).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(MAGIC);
        buffer.put(VERSION);
        buffer.putLong(0L); // CRC32C 占位
        buffer.put((byte) hashCount);
        buffer.putShort((short) 0);
        buffer.putInt(numBlocks);
        buffer.asLongBuffer().put(words);
        byte[] raw = buffer.array();
        long crc = ChecksumValidator.crc32c(raw, CRC_PAYLOAD_OFFSET, raw.length - CRC_PAYLOAD_OFFSET);
        buffer.putLong(CRC_OFFSET, crc);
        return raw;
    }

    public static BlockedBloomFilter deserialize(byte[] data) {
        if (data == null || data.length < HEADER_SIZE) {
            throw new ColdCorruptionException("blocked bloom too short");
        }
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        if (buffer.getInt() != MAGIC) {
            throw new ColdCorruptionException("bad blocked bloom magic");
        }
        if (buffer.get() != VERSION) {
            throw new ColdCorruptionException("bad blocked bloom version");
        }
        long expectedCrc = buffer.getLong();
        if (!ChecksumValidator.matches(data, CRC_PAYLOAD_OFFSET, data.length - CRC_PAYLOAD_OFFSET, expectedCrc)) {
            throw new ColdCorruptionException("blocked bloom checksum mismatch");
        }
        int hashCount = Byte.toUnsignedInt(buffer.get());
        int reserved = Short.toUnsignedInt(buffer.getShort());
        int numBlocks = buffer.getInt();
        if (reserved != 0 || hashCount < 1 || hashCount > MAX_HASH_COUNT
                || numBlocks < 1 || numBlocks > MAX_BLOCKS) {
            throw new ColdCorruptionException("invalid blocked bloom metadata");
        }
        long expectedLen = HEADER_SIZE + (long) numBlocks * WORDS_PER_BLOCK * Long.BYTES;
        if (data.length != expectedLen) {
            throw new ColdCorruptionException("blocked bloom length mismatch: expected="
                    + expectedLen + " actual=" + data.length);
        }
        long[] words = new long[numBlocks * WORDS_PER_BLOCK];
        buffer.asLongBuffer().get(words);
        return new BlockedBloomFilter(words, numBlocks, hashCount);
    }

    @Override
    public byte formatId() {
        return FORMAT_BLOCKED_BLOOM_V2;
    }

    public int numBlocks() {
        return numBlocks;
    }

    public int hashCount() {
        return hashCount;
    }

    public int bitCount() {
        return numBlocks * BITS_PER_BLOCK;
    }

    /** 单趟 8 字节字宽 64-bit 哈希（零堆分配、全位雪崩）。 */
    static long hash64(byte[] key) {
        int len = key.length;
        long h = 0x9e3779b97f4a7c15L ^ ((long) len * 0xbf58476d1ce4e5b9L);
        int i = 0;
        int limit = len & ~7;
        while (i < limit) {
            long w = (long) LONG_LE.get(key, i);
            w *= 0xbf58476d1ce4e5b9L;
            w = Long.rotateLeft(w, 31);
            w *= 0x94d049bb133111ebL;
            h ^= w;
            h = Long.rotateLeft(h, 27) * 5L + 0x52dce729L;
            i += 8;
        }
        if (i < len) {
            long tail = 0L;
            int shift = 0;
            while (i < len) {
                tail |= (key[i++] & 0xFFL) << shift;
                shift += 8;
            }
            tail *= 0xbf58476d1ce4e5b9L;
            tail = Long.rotateLeft(tail, 31);
            tail *= 0x94d049bb133111ebL;
            h ^= tail;
        }
        return fmix64(h ^ len);
    }

    private static long fmix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof BlockedBloomFilter that
                && numBlocks == that.numBlocks
                && hashCount == that.hashCount
                && Arrays.equals(words, that.words);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * numBlocks + hashCount) + Arrays.hashCode(words);
    }
}
