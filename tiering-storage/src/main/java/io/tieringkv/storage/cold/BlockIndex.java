package io.tieringkv.storage.cold;

import io.tieringkv.storage.wal.ChecksumValidator;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

/**
 * SSTable 块索引（ADR-0018 + Stage 3.5 ADR-0406 P3 扁平原始数组内存布局）：
 * <ul>
 *   <li>磁盘格式 100% 保持 {@code MAGIC=0x544B4958 / VERSION=1 / CRC32C} 向后兼容；</li>
 *   <li>内存态以 4 个连续原始数组（{@code keyArena} / {@code keyStarts} / {@code offsets} / {@code sizes}）
 *       取代每块 1 个 {@code IndexEntry} + 1 个 {@code byte[]} 对象，将每 1 GiB 冷盘常驻老年代对象数从数十万降至常量 4 个数组；</li>
 *   <li>二分查找直接基于 JDK 向量化 {@link Arrays#compareUnsigned(byte[], int, int, byte[], int, int)} 零分配执行。</li>
 * </ul>
 */
public final class BlockIndex {

    public static final int MAGIC = 0x544B4958; // "TKIX"
    public static final byte VERSION = 1;
    public static final int HEADER_SIZE = 17;
    private static final int ENTRY_FIXED_BYTES = 4 + 8 + 4;

    private final int blockCount;
    private final byte[] keyArena;
    private final int[] keyStarts;
    private final long[] offsets;
    private final int[] sizes;
    private final List<IndexEntry> entriesView;

    public BlockIndex(List<IndexEntry> entries) {
        if (entries == null) {
            throw new IllegalArgumentException("entries must not be null");
        }
        int count = entries.size();
        long totalKeyBytesLong = 0L;
        for (int i = 0; i < count; i++) {
            IndexEntry e = entries.get(i);
            totalKeyBytesLong += e.firstKey().length;
        }
        if (totalKeyBytesLong > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("block index keys exceed 2 GiB");
        }
        this.blockCount = count;
        this.keyArena = new byte[(int) totalKeyBytesLong];
        this.keyStarts = new int[count + 1];
        this.offsets = new long[count];
        this.sizes = new int[count];
        int pos = 0;
        for (int i = 0; i < count; i++) {
            IndexEntry e = entries.get(i);
            byte[] k = e.firstKey();
            this.keyStarts[i] = pos;
            System.arraycopy(k, 0, this.keyArena, pos, k.length);
            pos += k.length;
            this.offsets[i] = e.offset();
            this.sizes[i] = e.size();
        }
        this.keyStarts[count] = pos;
        this.entriesView = new EntriesListView();
    }

    private BlockIndex(int blockCount, byte[] keyArena, int[] keyStarts, long[] offsets, int[] sizes) {
        this.blockCount = blockCount;
        this.keyArena = keyArena;
        this.keyStarts = keyStarts;
        this.offsets = offsets;
        this.sizes = sizes;
        this.entriesView = new EntriesListView();
    }

    public record IndexEntry(byte[] firstKey, long offset, int size) {
    }

    public static byte[] encode(List<IndexEntry> entries) {
        int size = HEADER_SIZE;
        for (IndexEntry entry : entries) {
            size += ENTRY_FIXED_BYTES + entry.firstKey().length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(MAGIC);
        buffer.put(VERSION);
        buffer.putInt(entries.size());
        buffer.putLong(0);
        for (IndexEntry entry : entries) {
            buffer.putInt(entry.firstKey().length);
            buffer.put(entry.firstKey());
            buffer.putLong(entry.offset());
            buffer.putInt(entry.size());
        }
        long crc = ChecksumValidator.crc32c(buffer.array(), HEADER_SIZE, size - HEADER_SIZE);
        buffer.putLong(9, crc);
        return buffer.array();
    }

    public static BlockIndex decode(byte[] data) {
        if (data == null || data.length < HEADER_SIZE) {
            throw new ColdCorruptionException("index too short");
        }
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        if (buffer.getInt() != MAGIC || buffer.get() != VERSION) {
            throw new ColdCorruptionException("bad index header");
        }
        int count = buffer.getInt();
        long expected = buffer.getLong();
        if (!ChecksumValidator.matches(data, HEADER_SIZE, data.length - HEADER_SIZE, expected)) {
            throw new ColdCorruptionException("index checksum mismatch");
        }
        if (count < 0) {
            throw new ColdCorruptionException("negative index entry count: " + count);
        }
        int bodyBytes = data.length - HEADER_SIZE;
        long fixedTotal = (long) count * ENTRY_FIXED_BYTES;
        if (fixedTotal > bodyBytes) {
            throw new ColdCorruptionException("index count exceeds payload size: count=" + count);
        }
        int keyArenaLen = (int) (bodyBytes - fixedTotal);
        byte[] keyArena = new byte[keyArenaLen];
        int[] keyStarts = new int[count + 1];
        long[] offsets = new long[count];
        int[] sizes = new int[count];

        int keyPos = 0;
        for (int i = 0; i < count; i++) {
            if (buffer.remaining() < ENTRY_FIXED_BYTES) {
                throw new ColdCorruptionException("truncated index entry " + i);
            }
            int keyLength = buffer.getInt();
            if (keyLength < 0 || keyLength > buffer.remaining() - 12 || keyPos + keyLength > keyArenaLen) {
                throw new ColdCorruptionException("corrupt index key length: " + keyLength);
            }
            keyStarts[i] = keyPos;
            buffer.get(keyArena, keyPos, keyLength);
            keyPos += keyLength;
            long offset = buffer.getLong();
            int blockSize = buffer.getInt();
            if (offset < 0L || blockSize < 0) {
                throw new ColdCorruptionException("corrupt index block bounds: offset=" + offset + ", size=" + blockSize);
            }
            offsets[i] = offset;
            sizes[i] = blockSize;
        }
        if (keyPos != keyArenaLen || buffer.hasRemaining()) {
            throw new ColdCorruptionException("trailing bytes in block index");
        }
        keyStarts[count] = keyPos;
        return new BlockIndex(count, keyArena, keyStarts, offsets, sizes);
    }

    /** 索引内块总数（O(1) 零分配）。 */
    public int blockCount() {
        return blockCount;
    }

    /** 返回第 {@code index} 块的文件起始偏移（O(1) 零分配）。 */
    public long blockOffsetAt(int index) {
        return offsets[index];
    }

    /** 返回第 {@code index} 块的磁盘字节长度（O(1) 零分配）。 */
    public int blockSizeAt(int index) {
        return sizes[index];
    }

    /** 构造单个 {@link IndexEntry} 兼容视图（供传统调用方与单测使用）。 */
    public IndexEntry entryAt(int index) {
        if (index < 0 || index >= blockCount) {
            throw new IndexOutOfBoundsException("block index out of range: " + index + " / " + blockCount);
        }
        byte[] key = Arrays.copyOfRange(keyArena, keyStarts[index], keyStarts[index + 1]);
        return new IndexEntry(key, offsets[index], sizes[index]);
    }

    /** 定位最接近且 firstKey <= key 的块；key 小于首块时返回首块。 */
    public IndexEntry findBlock(byte[] key) {
        return entryAt(findBlockIndex(key));
    }

    /** 定位最接近且 firstKey <= key 的块下标（零堆分配，直接使用向量化无符号字节区间比较）。 */
    int findBlockIndex(byte[] key) {
        if (blockCount == 0) {
            throw new ColdCorruptionException("empty block index");
        }
        int low = 0;
        int high = blockCount - 1;
        int answer = 0;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int cmp = Arrays.compareUnsigned(
                    keyArena, keyStarts[mid], keyStarts[mid + 1],
                    key, 0, key.length);
            if (cmp <= 0) {
                answer = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return answer;
    }

    /** 只读轻量视图，零额外常驻对象，100% 兼容既有调用方。 */
    public List<IndexEntry> entries() {
        return entriesView;
    }

    private final class EntriesListView extends AbstractList<IndexEntry> implements RandomAccess {

        @Override
        public IndexEntry get(int index) {
            return entryAt(index);
        }

        @Override
        public int size() {
            return blockCount;
        }
    }
}
