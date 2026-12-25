package io.tieringkv.storage.cold;

import io.tieringkv.storage.cold.filter.BlockedBloomFilter;
import io.tieringkv.storage.cold.filter.BloomFilter;
import io.tieringkv.storage.cold.filter.KeyFilter;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.wal.ChecksumValidator;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * SSTable 写入器（ADR-0018）：流式写 Data Blocks → Index Block → Bloom →
 * Footer；要求输入按键升序且键唯一。
 */
public final class SSTableWriter implements AutoCloseable {

    public static final int FOOTER_SIZE = 45;
    public static final int FOOTER_MAGIC = 0x544B5346; // "TKSF"
    public static final byte FOOTER_VERSION_V1 = 1;
    public static final byte FOOTER_VERSION_V2 = 2;

    private final long id;
    private final Path path;
    private final FileOutputStream rawOut;
    private final OutputStream out;
    private final int blockTargetBytes;
    private final SstableFormatOptions formatOptions;
    private final ColdIoOptions.ColdFadviseMode fadviseMode;
    private final List<BlockIndex.IndexEntry> index = new ArrayList<>();
    private final List<KeyValueEntry> blockBuffer = new ArrayList<>();
    private final KeyFilter bloom;
    private final int[] lz4HashTable;
    private final byte[] lz4CompressedScratch;
    private int blockBytes;
    private byte[] lastBlockKey;
    private long offset;
    private long entryCount;
    private long tombstoneCount;
    private byte[] firstKey;
    private byte[] lastKey;
    private boolean finished;

    public SSTableWriter(
            Path directory,
            long id,
            int expectedInsertions,
            double bitsPerKey,
            int blockTargetBytes) throws IOException {
        this(directory, id, expectedInsertions, bitsPerKey, blockTargetBytes, SstableFormatOptions.resolveDefault());
    }

    public SSTableWriter(
            Path directory,
            long id,
            int expectedInsertions,
            double bitsPerKey,
            int blockTargetBytes,
            SstableFormatOptions formatOptions) throws IOException {
        this(directory, id, expectedInsertions, bitsPerKey, blockTargetBytes, formatOptions, null);
    }

    public SSTableWriter(
            Path directory,
            long id,
            int expectedInsertions,
            double bitsPerKey,
            int blockTargetBytes,
            SstableFormatOptions formatOptions,
            CompactionRateLimiter rateLimiter) throws IOException {
        this(directory, id, expectedInsertions, bitsPerKey, blockTargetBytes,
                formatOptions, rateLimiter, ColdIoOptions.ColdFadviseMode.OFF);
    }

    public SSTableWriter(
            Path directory,
            long id,
            int expectedInsertions,
            double bitsPerKey,
            int blockTargetBytes,
            SstableFormatOptions formatOptions,
            CompactionRateLimiter rateLimiter,
            ColdIoOptions.ColdFadviseMode fadviseMode) throws IOException {
        if (blockTargetBytes <= 0 || blockTargetBytes > Block.MAX_UNCOMPRESSED_BLOCK_BYTES) {
            throw new IllegalArgumentException("blockTargetBytes must be in [1, "
                    + Block.MAX_UNCOMPRESSED_BLOCK_BYTES + "], got: " + blockTargetBytes);
        }
        this.id = id;
        this.path = directory.resolve(String.format("%08d.sst", id));
        this.rawOut = new FileOutputStream(path.toFile());
        // 默认 rateLimiter == null（0 MB/s）时不引入任何流包装、零额外分配、零 nanoTime 调用（ADR-0402）
        OutputStream sink = rateLimiter == null
                ? rawOut
                : new ThrottledOutputStream(rawOut, rateLimiter, CompactionRateLimiter.DEFAULT_CHUNK_BYTES);
        this.out = new BufferedOutputStream(sink, 64 * 1024);
        this.blockTargetBytes = blockTargetBytes;
        this.formatOptions = formatOptions == null ? SstableFormatOptions.resolveDefault() : formatOptions;
        this.fadviseMode = fadviseMode == null ? ColdIoOptions.ColdFadviseMode.OFF : fadviseMode;
        this.bloom = this.formatOptions.bloomFormat() == KeyFilter.FORMAT_BLOCKED_BLOOM_V2
                ? new BlockedBloomFilter(expectedInsertions, bitsPerKey)
                : new BloomFilter(expectedInsertions, bitsPerKey);
        this.lz4HashTable = this.formatOptions.blockFormat() == SstableFormatOptions.BLOCK_FORMAT_V2
                && this.formatOptions.compression() == SstableFormatOptions.COMPRESSION_LZ4
                ? Lz4BlockCodec.newHashTable()
                : null;
        this.lz4CompressedScratch = this.lz4HashTable != null
                ? new byte[Math.max(8192, blockTargetBytes + 1024)]
                : null;
    }

    public void writeEntry(KeyValueEntry entry) throws IOException {
        if (firstKey == null) {
            firstKey = entry.key();
        }
        lastKey = entry.key();
        if (formatOptions.blockFormat() == SstableFormatOptions.BLOCK_FORMAT_V2) {
            writeEntryV2(entry);
        } else {
            writeEntryV1(entry);
        }
        bloom.put(entry.key());
        entryCount++;
        if (entry.deleted()) {
            tombstoneCount++;
        }
    }

    /** 本表已写入的墓碑条目总数（供 Stage 3 墓碑占比 Compaction 零格式变更精确追踪）。 */
    public long tombstoneCount() {
        return tombstoneCount;
    }

    private void writeEntryV1(KeyValueEntry entry) throws IOException {
        int entrySize = estimateSize(entry);
        if (entrySize > Block.MAX_UNCOMPRESSED_BLOCK_BYTES) {
            throw new IllegalArgumentException("SSTable v1 entry exceeds max uncompressed block size: "
                    + entrySize + " > " + Block.MAX_UNCOMPRESSED_BLOCK_BYTES);
        }
        // ADR-0396 Wave 10C：计入 17B Block 头并在即将超过 blockTargetBytes 前先刷块，
        // 使 4 KiB 目标块 100% 落在 <= 4,096 B 以命中 DirectBufferPool 4K 桶（省 75% 堆外内存）
        if (!blockBuffer.isEmpty()
                && (Block.HEADER_SIZE + (long) blockBytes + entrySize > blockTargetBytes
                        || (long) blockBytes + entrySize > Block.MAX_UNCOMPRESSED_BLOCK_BYTES)) {
            flushBlock();
        }
        blockBuffer.add(entry);
        blockBytes += entrySize;
        if (Block.HEADER_SIZE + blockBytes >= blockTargetBytes) {
            flushBlock();
        }
    }

    private void writeEntryV2(KeyValueEntry entry) throws IOException {
        int restartInterval = formatOptions.restartInterval();
        // v7.3.3 M1-P1-06：写侧与读侧 Block.MAX_UNCOMPRESSED_BLOCK_BYTES (64 MiB) 严格对称，
        // 在进入 Block.encodeV2 分配编码数组之前即拒绝单条超限记录，防止写出不可读 SSTable
        long singleEntryBodyBytes = (long) Block.exactV2EntryBytes(entry, 0) + Integer.BYTES + Integer.BYTES;
        if (singleEntryBodyBytes > Block.MAX_UNCOMPRESSED_BLOCK_BYTES) {
            throw new IllegalArgumentException("SSTable v2 entry exceeds max uncompressed block size: "
                    + singleEntryBodyBytes + " > " + Block.MAX_UNCOMPRESSED_BLOCK_BYTES);
        }
        int curCount = blockBuffer.size();
        int sharedLen = (curCount % restartInterval == 0)
                ? 0 : Block.commonPrefixLength(lastBlockKey, entry.key());
        int entrySize = Block.exactV2EntryBytes(entry, sharedLen);
        int nextRestarts = (curCount + 1 + restartInterval - 1) / restartInterval;
        long nextBodyBytes = (long) blockBytes + entrySize + (long) nextRestarts * Integer.BYTES + Integer.BYTES;
        long nextTotal = Block.HEADER_SIZE_V2 + nextBodyBytes;
        // ADR-0407：当默认 4 KiB 目标块仅含 1 条 ~2 KiB 级大条目且第 2 条合装后 <= 4,608 B 时，
        // 允许双条合装命中 DirectBufferPool 4,608 B 余量档（净装率 50% -> ~89%、冷索引减半），
        // 同时保持小 KV（curCount > 1）100% 紧装 <= 4,096 B 命中 4K 桶契约不变。
        int effectiveTarget = (blockTargetBytes == 4096 && curCount == 1 && nextTotal <= 4608)
                ? 4608
                : blockTargetBytes;
        if (!blockBuffer.isEmpty()
                && (nextTotal > effectiveTarget || nextBodyBytes > Block.MAX_UNCOMPRESSED_BLOCK_BYTES)) {
            flushBlock();
            // 刷块后新块从重启点 0 开始，sharedLen=0
            entrySize = Block.exactV2EntryBytes(entry, 0);
        }
        blockBuffer.add(entry);
        blockBytes += entrySize;
        lastBlockKey = entry.key();
        int totalRestarts = (blockBuffer.size() + restartInterval - 1) / restartInterval;
        long curTotal = Block.HEADER_SIZE_V2 + (long) blockBytes
                + (long) totalRestarts * Integer.BYTES + Integer.BYTES;
        if (curTotal >= blockTargetBytes) {
            flushBlock();
        }
    }

    public SSTableMeta finish() throws IOException {
        flushBlock();
        byte[] indexBytes = BlockIndex.encode(index);
        out.write(indexBytes);
        long indexOffset = offset;
        offset += indexBytes.length;

        byte[] bloomBytes = bloom.serialize();
        out.write(bloomBytes);
        long bloomOffset = offset;
        offset += bloomBytes.length;

        byte[] footerBytes = formatOptions.formatVersion() == SstableFormatOptions.FORMAT_V2
                ? encodeFooterV2(
                        indexOffset, indexBytes.length,
                        bloomOffset, bloomBytes.length,
                        formatOptions.bloomFormat(),
                        formatOptions.blockFormat(),
                        formatOptions.compression(),
                        (byte) 0)
                : encodeFooter(indexOffset, indexBytes.length, bloomOffset, bloomBytes.length);
        out.write(footerBytes);
        offset += FOOTER_SIZE;
        out.flush();
        // 先 fsync SSTable 数据与元数据，再允许上层 Manifest.write 落盘，消除掉电 0 字节表窗口（v6.5.1 P1-03）
        rawOut.getChannel().force(true);
        out.close();
        finished = true;
        // Stage 3 / ADR-0405：force(true) 后全部页已变干净，立即提示 Linux 驱逐新写 SSTable 的 OS 页缓存
        if (fadviseMode != ColdIoOptions.ColdFadviseMode.OFF) {
            PosixFadviseNative.adviseDontNeedFile(path, offset);
        }
        return new SSTableMeta(
                id,
                path.getFileName().toString(),
                entryCount,
                offset,
                firstKey == null ? new byte[0] : firstKey,
                lastKey == null ? new byte[0] : lastKey,
                tombstoneCount);
    }

    @Override
    public void close() throws IOException {
        if (!finished) {
            try {
                // ADR-0405（根治 Wave11D 中断抖动 #1）：取消/异常路径严禁经 out.close() 触发 BufferedOutputStream.flush()
                // 向 ThrottledOutputStream 再写残余字节；直接关闭底层 rawOut 后立即删除半成品 .sst
                rawOut.close();
            } finally {
                Files.deleteIfExists(path); // 未完成文件不落库
            }
        }
    }

    private void flushBlock() throws IOException {
        if (blockBuffer.isEmpty()) {
            return;
        }
        byte[] data = formatOptions.blockFormat() == SstableFormatOptions.BLOCK_FORMAT_V2
                ? Block.encodeV2(blockBuffer, formatOptions.compression(),
                        formatOptions.restartInterval(), lz4HashTable, lz4CompressedScratch)
                : Block.encode(blockBuffer);
        out.write(data);
        index.add(new BlockIndex.IndexEntry(blockBuffer.get(0).key(), offset, data.length));
        offset += data.length;
        blockBuffer.clear();
        blockBytes = 0;
        lastBlockKey = null;
    }

    private static int estimateSize(KeyValueEntry entry) {
        return 1 + 4 + 4 + 8 + 8 + 8 + 8 + entry.key().length
                + (entry.value() == null ? 0 : entry.value().length);
    }

    public static byte[] encodeFooter(long indexOffset, int indexSize, long bloomOffset, int bloomSize) {
        ByteBuffer buffer = ByteBuffer.allocate(FOOTER_SIZE).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(FOOTER_MAGIC);
        buffer.put(FOOTER_VERSION_V1);
        buffer.putLong(indexOffset);
        buffer.putLong(indexSize);
        buffer.putLong(bloomOffset);
        buffer.putLong(bloomSize);
        long crc = ChecksumValidator.crc32c(buffer.array(), 0, buffer.position());
        buffer.putLong(crc);
        return buffer.array();
    }

    /**
     * 定长 45B Footer v2（ADR-0397 Wave 10D）：复用 {@code indexSize}/{@code bloomSize} 高 4 字节，
     * 自描述 {@code bloomFormat} / {@code blockFormat} / {@code compression} / {@code flags} / {@code reserved}。
     */
    public static byte[] encodeFooterV2(
            long indexOffset,
            int indexSize,
            long bloomOffset,
            int bloomSize,
            byte bloomFormat,
            byte blockFormat,
            byte compression,
            byte flags) {
        if (indexOffset < 0L || indexSize < 0 || bloomOffset < 0L || bloomSize < 0) {
            throw new IllegalArgumentException("negative footer offset or size");
        }
        ByteBuffer buffer = ByteBuffer.allocate(FOOTER_SIZE).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(FOOTER_MAGIC);
        buffer.put(FOOTER_VERSION_V2);
        buffer.putLong(indexOffset);
        buffer.putInt(indexSize);
        buffer.put(bloomFormat);
        buffer.put(blockFormat);
        buffer.put(compression);
        buffer.put(flags);
        buffer.putLong(bloomOffset);
        buffer.putInt(bloomSize);
        buffer.putInt(0); // reserved
        long crc = ChecksumValidator.crc32c(buffer.array(), 0, buffer.position());
        buffer.putLong(crc);
        return buffer.array();
    }

    public static FooterInfo decodeFooter(byte[] footer) {
        if (footer == null || footer.length != FOOTER_SIZE) {
            throw new ColdCorruptionException("bad footer size");
        }
        ByteBuffer buffer = ByteBuffer.wrap(footer).order(ByteOrder.BIG_ENDIAN);
        if (buffer.getInt() != FOOTER_MAGIC) {
            throw new ColdCorruptionException("bad footer magic");
        }
        byte version = buffer.get();
        long expectedCrc = ByteBuffer.wrap(footer, FOOTER_SIZE - 8, 8).order(ByteOrder.BIG_ENDIAN).getLong();
        if (!ChecksumValidator.matches(footer, 0, FOOTER_SIZE - 8, expectedCrc)) {
            throw new ColdCorruptionException("footer checksum mismatch");
        }
        if (version == FOOTER_VERSION_V1) {
            long indexOffset = buffer.getLong();
            long indexSize = buffer.getLong();
            long bloomOffset = buffer.getLong();
            long bloomSize = buffer.getLong();
            if (indexOffset < 0L || indexSize < 0L || indexSize > Integer.MAX_VALUE
                    || bloomOffset < 0L || bloomSize < 0L || bloomSize > Integer.MAX_VALUE) {
                throw new ColdCorruptionException("invalid footer v1 bounds");
            }
            return new FooterInfo(
                    FOOTER_VERSION_V1,
                    indexOffset, indexSize, bloomOffset, bloomSize,
                    KeyFilter.FORMAT_BLOOM_V1, SstableFormatOptions.BLOCK_FORMAT_V1,
                    SstableFormatOptions.COMPRESSION_NONE, (byte) 0);
        }
        if (version == FOOTER_VERSION_V2) {
            long indexOffset = buffer.getLong();
            int indexSize = buffer.getInt();
            byte bloomFormat = buffer.get();
            byte blockFormat = buffer.get();
            byte compression = buffer.get();
            byte flags = buffer.get();
            long bloomOffset = buffer.getLong();
            int bloomSize = buffer.getInt();
            int reserved = buffer.getInt();
            if (indexOffset < 0L || indexSize < 0 || bloomOffset < 0L || bloomSize < 0) {
                throw new ColdCorruptionException("invalid footer v2 bounds");
            }
            if (bloomFormat != KeyFilter.FORMAT_BLOOM_V1 && bloomFormat != KeyFilter.FORMAT_BLOCKED_BLOOM_V2) {
                throw new ColdCorruptionException("unsupported footer v2 bloomFormat: " + bloomFormat);
            }
            if (blockFormat != SstableFormatOptions.BLOCK_FORMAT_V1
                    && blockFormat != SstableFormatOptions.BLOCK_FORMAT_V2) {
                throw new ColdCorruptionException("unsupported footer v2 blockFormat: " + blockFormat);
            }
            if (compression != SstableFormatOptions.COMPRESSION_NONE
                    && compression != SstableFormatOptions.COMPRESSION_LZ4) {
                throw new ColdCorruptionException("unsupported footer v2 compression: " + compression);
            }
            if (flags != 0 || reserved != 0) {
                throw new ColdCorruptionException(
                        "unsupported footer v2 extension bits: flags=" + flags + " reserved=" + reserved);
            }
            return new FooterInfo(
                    FOOTER_VERSION_V2,
                    indexOffset, indexSize, bloomOffset, bloomSize,
                    bloomFormat, blockFormat, compression, flags);
        }
        throw new ColdCorruptionException("bad footer version: " + version);
    }

    public record FooterInfo(
            int version,
            long indexOffset,
            long indexSize,
            long bloomOffset,
            long bloomSize,
            byte bloomFormat,
            byte blockFormat,
            byte compression,
            byte flags) {

        public FooterInfo(long indexOffset, long indexSize, long bloomOffset, long bloomSize) {
            this(FOOTER_VERSION_V1, indexOffset, indexSize, bloomOffset, bloomSize,
                    KeyFilter.FORMAT_BLOOM_V1, SstableFormatOptions.BLOCK_FORMAT_V1,
                    SstableFormatOptions.COMPRESSION_NONE, (byte) 0);
        }
    }

    /**
     * 64 KiB 步长限速输出流（Wave 11D / ADR-0402）：置于 {@link BufferedOutputStream} 下层，
     * 对超大直写（如大 Index/Bloom）亦按 {@code chunkBytes} 切片平滑限流并即时响应取消。
     */
    private static final class ThrottledOutputStream extends OutputStream {

        private final OutputStream delegate;
        private final CompactionRateLimiter limiter;
        private final int chunkBytes;

        private ThrottledOutputStream(OutputStream delegate, CompactionRateLimiter limiter, int chunkBytes) {
            this.delegate = delegate;
            this.limiter = limiter;
            this.chunkBytes = Math.max(4096, chunkBytes);
        }

        @Override
        public void write(int b) throws IOException {
            limiter.acquire(1);
            delegate.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int pos = off;
            int rem = len;
            while (rem > 0) {
                int step = Math.min(rem, chunkBytes);
                limiter.acquire(step);
                delegate.write(b, pos, step);
                pos += step;
                rem -= step;
            }
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
