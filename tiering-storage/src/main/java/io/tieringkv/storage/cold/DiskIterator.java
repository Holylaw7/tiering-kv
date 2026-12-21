package io.tieringkv.storage.cold;

import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.util.List;

/** 单表顺序迭代（ADR-0018 + Stage 3 ADR-0405 64 KiB 对齐滑窗 DONTNEED）：按块序读取并解码条目。 */
public final class DiskIterator implements StorageIterator {

    private static final long SCAN_ADVISE_WINDOW_BYTES = 4L << 20;

    private final SSTableReader reader;
    private final List<BlockIndex.IndexEntry> blocks;
    private int blockIndex;
    private List<KeyValueEntry> currentBlock;
    private int entryIndex;
    private boolean exhausted;
    private long lastAdvisedEnd;
    private long bytesSinceAdvise;

    public DiskIterator(SSTableReader reader, List<BlockIndex.IndexEntry> blocks) {
        this.reader = reader;
        this.blocks = blocks;
    }

    @Override
    public boolean hasNext() {
        if (exhausted) {
            return false;
        }
        while (currentBlock == null || entryIndex >= currentBlock.size()) {
            if (blockIndex >= blocks.size()) {
                exhausted = true;
                return false;
            }
            try {
                BlockIndex.IndexEntry blockEntry = blocks.get(blockIndex++);
                currentBlock = Block.decode(reader.readBlockBuffer(blockEntry));
                entryIndex = 0;
                if (reader.fadviseMode() != ColdIoOptions.ColdFadviseMode.OFF) {
                    bytesSinceAdvise += blockEntry.size();
                    if (bytesSinceAdvise >= SCAN_ADVISE_WINDOW_BYTES) {
                        long alignedEnd = (blockEntry.offset() + blockEntry.size())
                                & PosixFadviseNative.PAGE_ALIGN_MASK;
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
                BlockIndex.IndexEntry prev = blocks.get(blockIndex - 1);
                long alignedEnd = (prev.offset() + prev.size()) & PosixFadviseNative.PAGE_ALIGN_MASK;
                if (alignedEnd > lastAdvisedEnd) {
                    PosixFadviseNative.adviseDontNeedRange(
                            reader.path(), lastAdvisedEnd, alignedEnd - lastAdvisedEnd);
                    lastAdvisedEnd = alignedEnd;
                }
            }
        }
    }
}
