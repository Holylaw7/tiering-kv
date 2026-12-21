package io.tieringkv.storage.cold;

import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.util.List;

/** 单表顺序迭代（ADR-0018 + Stage 3 64 KiB 对齐滑窗 DONTNEED + Stage 3.5 P3 零 IndexEntry 分配迭代）：按块序读取并解码条目。 */
public final class DiskIterator implements StorageIterator {

    private static final long SCAN_ADVISE_WINDOW_BYTES = 4L << 20;

    private final SSTableReader reader;
    private final BlockIndex flatIndex;
    private final List<BlockIndex.IndexEntry> legacyBlocks;
    private final int blockCount;
    private int blockIndex;
    private List<KeyValueEntry> currentBlock;
    private int entryIndex;
    private boolean exhausted;
    private long lastAdvisedEnd;
    private long bytesSinceAdvise;

    public DiskIterator(SSTableReader reader, BlockIndex flatIndex) {
        this.reader = reader;
        this.flatIndex = flatIndex;
        this.legacyBlocks = null;
        this.blockCount = flatIndex.blockCount();
    }

    public DiskIterator(SSTableReader reader, List<BlockIndex.IndexEntry> blocks) {
        this.reader = reader;
        this.flatIndex = null;
        this.legacyBlocks = blocks;
        this.blockCount = blocks.size();
    }

    private long offsetAt(int idx) {
        return flatIndex != null ? flatIndex.blockOffsetAt(idx) : legacyBlocks.get(idx).offset();
    }

    private int sizeAt(int idx) {
        return flatIndex != null ? flatIndex.blockSizeAt(idx) : legacyBlocks.get(idx).size();
    }

    @Override
    public boolean hasNext() {
        if (exhausted) {
            return false;
        }
        while (currentBlock == null || entryIndex >= currentBlock.size()) {
            if (blockIndex >= blockCount) {
                exhausted = true;
                return false;
            }
            try {
                int idx = blockIndex++;
                long offset = offsetAt(idx);
                int size = sizeAt(idx);
                currentBlock = Block.decode(reader.readBlockBuffer(offset, size));
                entryIndex = 0;
                if (reader.fadviseMode() != ColdIoOptions.ColdFadviseMode.OFF) {
                    bytesSinceAdvise += size;
                    if (bytesSinceAdvise >= SCAN_ADVISE_WINDOW_BYTES) {
                        long alignedEnd = (offset + size) & PosixFadviseNative.PAGE_ALIGN_MASK;
                        if (alignedEnd > lastAdvisedEnd) {
                            PosixFadviseNative.adviseDontNeedRange(
                                    reader.path(), lastAdvisedEnd, alignedEnd - lastAdvisedEnd);
                            lastAdvisedEnd = alignedEnd;
                        }
                        bytesSinceAdvise = 0L;
                    }
                }
            } catch (java.io.IOException e) {
                throw new ColdCorruptionException("read block failed: " + e.getMessage(), e);
            }
        }
        return true;
    }

    @Override
    public KeyValueEntry next() {
        if (!hasNext()) {
            throw new IllegalStateException("no more entries");
        }
        return currentBlock.get(entryIndex++);
    }

    @Override
    public void close() {
        // reader 由 ColdStorageEngine 统一管理；扫描结束后顺手驱逐残余顺序页缓存防污染 cgroup
        if (reader.fadviseMode() != ColdIoOptions.ColdFadviseMode.OFF && blockIndex > 0) {
            if (exhausted) {
                PosixFadviseNative.adviseDontNeedFile(reader.path(), reader.meta().fileSize());
            } else {
                int prevIdx = blockIndex - 1;
                long alignedEnd = (offsetAt(prevIdx) + sizeAt(prevIdx)) & PosixFadviseNative.PAGE_ALIGN_MASK;
                if (alignedEnd > lastAdvisedEnd) {
                    PosixFadviseNative.adviseDontNeedRange(
                            reader.path(), lastAdvisedEnd, alignedEnd - lastAdvisedEnd);
                    lastAdvisedEnd = alignedEnd;
                }
            }
        }
    }
}
