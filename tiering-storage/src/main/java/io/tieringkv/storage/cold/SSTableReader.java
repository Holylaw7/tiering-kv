package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.CacheKey;
import io.tieringkv.storage.ColdValueCopier;
import io.tieringkv.storage.cold.filter.KeyFilter;
import io.tieringkv.storage.io.ColdFadviseExecutor;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SSTable 读取器（ADR-0018）：GET = Bloom → Index 二分 → Block 解码 → 块内二分；
 * 同时支持顺序迭代（DiskIterator）。
 */
public class SSTableReader implements AutoCloseable {

    /** 随机 pread 模式下累计读取达到该字节数即触发全文件 DONTNEED，将单表 OS 页缓存锁死在 <= 4 MiB。 */
    private static final long ADVISE_READ_THRESHOLD_BYTES = 4L << 20;
    /** 平台工作线程（command-shard / compaction）复用的 pread 堆外直读暂存缓冲上限（64 KiB），虚拟线程跳过以防膨胀。 */
    private static final int READ_SCRATCH_MAX_BYTES = 64 * 1024;
    /** 独立于 BlockCache MemoryPool 的平台线程独占 DirectByteBuffer（零堆↔堆外二次拷贝，守住 Wave10C 池追踪契约）。 */
    private static final ThreadLocal<ByteBuffer> READ_DIRECT_SCRATCH = new ThreadLocal<>();

    private final Path path;
    private final SSTableMeta meta;
    private final FileChannel channel;
    private final BlockIndex index;
    private final CacheKey[] blockCacheKeys;
    private final KeyFilter bloom;
    private final SSTableWriter.FooterInfo footerInfo;
    private final ColdIoOptions.ColdFadviseMode fadviseMode;
    private final AtomicLong bytesReadSinceAdvise = new AtomicLong();

    protected SSTableReader(Path path, SSTableMeta meta, FileChannel channel,
                            BlockIndex index, KeyFilter bloom,
                            SSTableWriter.FooterInfo footerInfo) {
        this(path, meta, channel, index, bloom, footerInfo, ColdIoOptions.ColdFadviseMode.OFF);
    }

    protected SSTableReader(Path path, SSTableMeta meta, FileChannel channel,
                            BlockIndex index, KeyFilter bloom,
                            SSTableWriter.FooterInfo footerInfo,
                            ColdIoOptions.ColdFadviseMode fadviseMode) {
        this.path = path;
        this.meta = meta;
        this.channel = channel;
        this.index = index;
        List<BlockIndex.IndexEntry> idxEntries = index.entries();
        CacheKey[] keys = new CacheKey[idxEntries.size()];
        long tableId = meta.id();
        for (int i = 0; i < keys.length; i++) {
            keys[i] = new CacheKey(tableId, idxEntries.get(i).offset());
        }
        this.blockCacheKeys = keys;
        this.bloom = bloom;
        this.footerInfo = footerInfo;
        this.fadviseMode = fadviseMode == null ? ColdIoOptions.ColdFadviseMode.OFF : fadviseMode;
    }

    public static SSTableReader open(SSTableMeta meta, Path directory) throws IOException {
        return open(meta, directory, ColdIoOptions.ColdFadviseMode.OFF);
    }

    public static SSTableReader open(
            SSTableMeta meta, Path directory, ColdIoOptions.ColdFadviseMode fadviseMode) throws IOException {
        Path path = meta.path(directory);
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            long fileSize = channel.size();
            if (fileSize < SSTableWriter.FOOTER_SIZE) {
                throw new ColdCorruptionException(
                        "truncated sstable " + meta.fileName() + ": size=" + fileSize);
            }
            byte[] footer = readFully(channel, fileSize - SSTableWriter.FOOTER_SIZE,
                    SSTableWriter.FOOTER_SIZE);
            SSTableWriter.FooterInfo footerInfo = SSTableWriter.decodeFooter(footer);
            validateFooterBounds(footerInfo, fileSize);
            byte[] indexBytes = readFully(channel, footerInfo.indexOffset(), (int) footerInfo.indexSize());
            byte[] bloomBytes = readFully(channel, footerInfo.bloomOffset(), (int) footerInfo.bloomSize());
            return new SSTableReader(path, meta, channel,
                    BlockIndex.decode(indexBytes),
                    KeyFilter.deserialize(footerInfo.bloomFormat(), bloomBytes),
                    footerInfo,
                    fadviseMode);
        } catch (Exception e) {
            channel.close();
            throw e;
        }
    }

    /** 统一校验 Footer 指向的 Index / Bloom 区间在合法数据域 [0, fileSize - FOOTER_SIZE] 内（防溢出与越界）。 */
    public static void validateFooterBounds(SSTableWriter.FooterInfo info, long fileSize) {
        long dataEnd = fileSize - SSTableWriter.FOOTER_SIZE;
        if (dataEnd < 0L
                || info.indexOffset() < 0L || info.indexSize() < 0L
                || info.indexOffset() > dataEnd || info.indexSize() > dataEnd - info.indexOffset()
                || info.bloomOffset() < 0L || info.bloomSize() < 0L
                || info.bloomOffset() > dataEnd || info.bloomSize() > dataEnd - info.bloomOffset()) {
            throw new ColdCorruptionException("footer region out of file bounds: fileSize=" + fileSize);
        }
    }

    public SSTableWriter.FooterInfo footerInfo() {
        return footerInfo;
    }

    public KeyValueEntry get(byte[] key) throws IOException {
        if (!ColdStorageEngine.inKeyRange(meta, key)) {
            return null;
        }
        if (!bloom.mightContain(key)) {
            return null;
        }
        BlockIndex.IndexEntry blockEntry = index.findBlock(key);
        return Block.findEntry(readBlockBuffer(blockEntry), key, true);
    }

    /** 无 BlockCache 路径的存活值零拷贝直出（Wave 11C / ADR-0401）。 */
    Object getLiveValue(byte[] key, long nowMillis, ColdValueCopier<?> copier) throws IOException {
        if (!ColdStorageEngine.inKeyRange(meta, key)) {
            return null;
        }
        if (!bloom.mightContain(key)) {
            return null;
        }
        BlockIndex.IndexEntry blockEntry = index.findBlock(key);
        return Block.findLiveValue(readBlockBuffer(blockEntry), key, copier, nowMillis, true);
    }

    /** 定位 key 所在块（供 BlockCache 键计算）。 */
    BlockIndex.IndexEntry locateBlock(byte[] key) {
        return index.findBlock(key);
    }

    /** 定位 key 所在块下标，配合 {@link #cacheKeyAt(int)} 实现热路径零 {@code CacheKey} 分配。 */
    int locateBlockIndex(byte[] key) {
        return index.findBlockIndex(key);
    }

    BlockIndex.IndexEntry blockEntryAt(int blockIndex) {
        return index.entries().get(blockIndex);
    }

    CacheKey cacheKeyAt(int blockIndex) {
        return blockCacheKeys[blockIndex];
    }

    /** 读取块为 ByteBuffer（FileChannel 无状态并发 pread；mmap 子类覆写为零拷贝切片）。 */
    protected ByteBuffer readBlockBuffer(BlockIndex.IndexEntry blockEntry) throws IOException {
        ByteBuffer buf = readFullyToBuffer(channel, blockEntry.offset(), blockEntry.size());
        if (fadviseMode == ColdIoOptions.ColdFadviseMode.ALWAYS
                && bytesReadSinceAdvise.addAndGet(blockEntry.size()) >= ADVISE_READ_THRESHOLD_BYTES) {
            long drained = bytesReadSinceAdvise.getAndSet(0L);
            if (drained >= ADVISE_READ_THRESHOLD_BYTES) {
                ColdFadviseExecutor.enqueueDontNeedFile(path, meta.fileSize());
            }
        }
        return buf;
    }

    ColdIoOptions.ColdFadviseMode fadviseMode() {
        return fadviseMode;
    }

    public boolean mightContain(byte[] key) {
        return bloom.mightContain(key);
    }

    public DiskIterator iterator() throws IOException {
        return new DiskIterator(this, index.entries());
    }

    /** 供 DiskIterator 读取指定数据块。 */
    byte[] readBlock(BlockIndex.IndexEntry blockEntry) throws IOException {
        return readFully(channel, blockEntry.offset(), blockEntry.size());
    }

    public SSTableMeta meta() {
        return meta;
    }

    public Path path() {
        return path;
    }

    static int binarySearchEntries(List<KeyValueEntry> entries, byte[] key) {
        int low = 0;
        int high = entries.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int cmp = Keys.compare(entries.get(mid).key(), key);
            if (cmp < 0) {
                low = mid + 1;
            } else if (cmp > 0) {
                high = mid - 1;
            } else {
                return mid;
            }
        }
        return -1;
    }

    private static ByteBuffer readFullyToBuffer(FileChannel channel, long position, int length) throws IOException {
        final ByteBuffer buffer;
        if (!Thread.currentThread().isVirtual() && length <= READ_SCRATCH_MAX_BYTES) {
            ByteBuffer cached = READ_DIRECT_SCRATCH.get();
            if (cached == null || cached.capacity() < length) {
                int cap = Math.min(READ_SCRATCH_MAX_BYTES,
                        Math.max(8192, Integer.highestOneBit(Math.max(1, length - 1)) << 1));
                cached = ByteBuffer.allocateDirect(Math.max(length, cap));
                READ_DIRECT_SCRATCH.set(cached);
            }
            cached.clear();
            cached.limit(length);
            buffer = cached;
        } else {
            buffer = ByteBuffer.allocate(length);
        }
        int read = 0;
        while (read < length) {
            int n = channel.read(buffer, position + read);
            if (n < 0) {
                throw new ColdCorruptionException("unexpected eof in " + channel);
            }
            read += n;
        }
        buffer.flip();
        return buffer;
    }

    static byte[] readFully(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        int read = 0;
        while (read < length) {
            int n = channel.read(buffer, position + read);
            if (n < 0) {
                throw new ColdCorruptionException("unexpected eof in " + channel);
            }
            read += n;
        }
        return buffer.array();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
