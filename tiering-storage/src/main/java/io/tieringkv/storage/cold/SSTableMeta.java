package io.tieringkv.storage.cold;

import java.nio.file.Path;
import java.util.Arrays;

/** SSTable 元数据（Manifest 条目，ADR-0018 + v7.3.3 M1-P2-05 持久化墓碑计数）。 */
public record SSTableMeta(
        long id,
        String fileName,
        long entryCount,
        long fileSize,
        byte[] firstKey,
        byte[] lastKey,
        long tombstoneCount) {

    /** 向后兼容 6 参构造（默认 tombstoneCount = 0）。 */
    public SSTableMeta(
            long id,
            String fileName,
            long entryCount,
            long fileSize,
            byte[] firstKey,
            byte[] lastKey) {
        this(id, fileName, entryCount, fileSize, firstKey, lastKey, 0L);
    }

    public SSTableMeta {
        tombstoneCount = Math.max(0L, tombstoneCount);
    }

    public SSTableMeta withTombstoneCount(long newTombstoneCount) {
        return new SSTableMeta(id, fileName, entryCount, fileSize, firstKey, lastKey, newTombstoneCount);
    }

    public Path path(Path directory) {
        return directory.resolve(fileName);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SSTableMeta that
                && id == that.id
                && fileName.equals(that.fileName)
                && entryCount == that.entryCount
                && fileSize == that.fileSize
                && tombstoneCount == that.tombstoneCount
                && Arrays.equals(firstKey, that.firstKey)
                && Arrays.equals(lastKey, that.lastKey);
    }

    @Override
    public int hashCode() {
        int result = Long.hashCode(id);
        result = 31 * result + fileName.hashCode();
        result = 31 * result + Long.hashCode(entryCount);
        result = 31 * result + Long.hashCode(fileSize);
        result = 31 * result + Long.hashCode(tombstoneCount);
        result = 31 * result + Arrays.hashCode(firstKey);
        result = 31 * result + Arrays.hashCode(lastKey);
        return result;
    }
}
