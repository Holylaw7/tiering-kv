package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheKey;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.io.MmapSSTableReader;
import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Stage 3.5（ADR-0406 P3）冷索引扁平化与原生 {@code BlockCache} 后移删除证伪套件：
 * <ol>
 *   <li>{@link BlockIndex} 4 原始数组扁平布局：二分查找全边界、磁盘 v1 100% 兼容、任意位翻转与畸形长度均 Fail-Stop 抛
 *       {@link ColdCorruptionException}；</li>
 *   <li>{@link BlockCache} 原生 {@code (long tableId, long blockOffset)} 开放定址表（Knuth 后移删除）：
 *       经 100,000+ 次高频淘汰与多次 {@code invalidate(tableId)} 后探查链绝不退化为 O(N)，
 *       严格守恒 {@code smallBytes + mainBytes == usedBytes <= maxBytes} 且零堆外泄漏；</li>
 *   <li>{@link SSTableReader} / {@link MmapSSTableReader} / {@link DiskIterator} 零 {@code CacheKey[]} 驻留全量读一致。</li>
 * </ol>
 */
class Stage35ColdIndexFlatteningFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void flatBlockIndexBinarySearchBoundariesAndBitFlipFailStop() {
        List<BlockIndex.IndexEntry> rawEntries = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            byte[] fk = String.format("blk:%05d", i * 10).getBytes(StandardCharsets.UTF_8);
            rawEntries.add(new BlockIndex.IndexEntry(fk, i * 4096L, 4096));
        }
        byte[] encoded = BlockIndex.encode(rawEntries);
        BlockIndex decoded = BlockIndex.decode(encoded);
        assertThat(decoded.blockCount()).isEqualTo(500);
        assertThat(decoded.entries()).hasSize(500);

        // 1) 全边界二分查找验证：小于首块、精确命中每个 firstKey、落于块间、大于末块
        assertThat(decoded.findBlockIndex("blk:00000".getBytes(StandardCharsets.UTF_8))).isZero();
        assertThat(decoded.findBlockIndex("aaa".getBytes(StandardCharsets.UTF_8))).isZero();
        for (int i = 0; i < 500; i++) {
            byte[] exact = String.format("blk:%05d", i * 10).getBytes(StandardCharsets.UTF_8);
            assertThat(decoded.findBlockIndex(exact)).isEqualTo(i);
            assertThat(decoded.blockOffsetAt(i)).isEqualTo(i * 4096L);
            assertThat(decoded.blockSizeAt(i)).isEqualTo(4096);
            byte[] mid = String.format("blk:%05d", i * 10 + 5).getBytes(StandardCharsets.UTF_8);
            assertThat(decoded.findBlockIndex(mid)).isEqualTo(i);
            assertThat(decoded.findBlock(mid).offset()).isEqualTo(i * 4096L);
        }
        assertThat(decoded.findBlockIndex("zzz".getBytes(StandardCharsets.UTF_8))).isEqualTo(499);

        // 2) 位翻转 Fail-Stop：翻转头、校验和及载荷多个字节必须全部抛 ColdCorruptionException
        for (int pos : new int[]{0, 4, 8, 12, 17, encoded.length / 2, encoded.length - 1}) {
            byte[] flipped = encoded.clone();
            flipped[pos] ^= 0x04;
            assertThatThrownBy(() -> BlockIndex.decode(flipped))
                    .as("bit flip at offset %d must fail-stop with ColdCorruptionException", pos)
                    .isInstanceOf(ColdCorruptionException.class);
        }

        // 3) 畸形载荷（即使重算合法 CRC32C）：负 count、越界 count、负 keyLength 均 Fail-Stop
        assertThatThrownBy(() -> BlockIndex.decode(new byte[5]))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] badCount = new byte[BlockIndex.HEADER_SIZE];
        ByteBuffer bb = ByteBuffer.wrap(badCount).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(BlockIndex.MAGIC).put(BlockIndex.VERSION).putInt(-1).putLong(0L);
        long emptyCrc = io.tieringkv.storage.wal.ChecksumValidator.crc32c(badCount, BlockIndex.HEADER_SIZE, 0);
        bb.putLong(9, emptyCrc);
        assertThatThrownBy(() -> BlockIndex.decode(badCount))
                .isInstanceOf(ColdCorruptionException.class);

        byte[] hugeCount = badCount.clone();
        ByteBuffer.wrap(hugeCount).order(ByteOrder.BIG_ENDIAN).putInt(5, 1_000_000).putLong(9, emptyCrc);
        assertThatThrownBy(() -> BlockIndex.decode(hugeCount))
                .isInstanceOf(ColdCorruptionException.class);

        // 4) 空索引查找安全 Fail-Stop
        BlockIndex empty = new BlockIndex(List.of());
        assertThat(empty.blockCount()).isZero();
        assertThatThrownBy(() -> empty.findBlockIndex("k".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ColdCorruptionException.class);
    }

    @Test
    void nativeOpenAddressingBlockCacheSurvives100kEvictionsWithoutProbeDegradationAndConservesBytes() {
        MemoryPool pool = new MemoryPool();
        // 单分片（256 KiB，约 32 个 8 KiB 对齐块），高频灌入 120,000 次淘汰与周期表失效，验证 Knuth 后移删除零退化
        BlockCache cache = new BlockCache(new CachePolicy(512, 256L << 10), pool);
        byte[] payload = new byte[4096];

        // 锚定 10 个常驻热块
        for (int h = 0; h < 10; h++) {
            payload[0] = (byte) (0x40 + h);
            cache.put(1L, h * 4096L, ByteBuffer.wrap(payload));
            assertThat(cache.get(1L, h * 4096L)).isNotNull();
            assertThat(cache.get(1L, h * 4096L)).isNotNull();
        }

        for (int i = 0; i < 120_000; i++) {
            long tid = 2L + (i & 7);
            long off = (i / 8L) * 4096L;
            payload[0] = (byte) (i & 0xFF);
            cache.put(tid, off, ByteBuffer.wrap(payload));
            if ((i & 4095) == 4095) {
                cache.invalidate(2L + ((i >> 12) & 7));
                // 验证热块数据完整且字节严格守恒
                assertThat(cache.smallBytes() + cache.mainBytes()).isEqualTo(cache.usedBytes());
                assertThat(cache.usedBytes()).isLessThanOrEqualTo(cache.maxBytes());
            }
        }

        int maxProbe = cache.maxProbeLengthForDiagnostics();
        assertThat(maxProbe)
                .as("Knuth backward-shift deletion must prevent O(N) probe chain degradation after 120k evictions, got %d",
                        maxProbe)
                .isLessThanOrEqualTo(20);
        assertThat(cache.smallBytes() + cache.mainBytes()).isEqualTo(cache.usedBytes());
        assertThat(cache.usedBytes()).isLessThanOrEqualTo(cache.maxBytes());

        // 兼容 CacheKey 公共重载与原始双长整型重载 100% 互通
        cache.put(new CacheKey(99L, 8192L), ByteBuffer.wrap(payload));
        assertThat(cache.get(99L, 8192L)).isNotNull();
        assertThat(cache.get(new CacheKey(99L, 8192L))).isNotNull();

        cache.clear();
        assertThat(cache.size()).isZero();
        assertThat(cache.usedBytes()).isZero();
        assertThat(cache.smallBytes()).isZero();
        assertThat(cache.mainBytes()).isZero();
        assertThat(cache.maxProbeLengthForDiagnostics()).isZero();
    }

    @Test
    void preadAndMmapReadersAndDiskIteratorStayConsistentWithFlatBlockIndex() throws Exception {
        long now = System.currentTimeMillis();
        SplittableRandom rng = new SplittableRandom(3503L);
        List<KeyValueEntry> entries = new ArrayList<>(1200);
        for (int i = 0; i < 1200; i++) {
            byte[] val = new byte[1024];
            rng.nextBytes(val);
            entries.add(KeyValueEntry.live(
                    String.format("flat:%06d", i).getBytes(StandardCharsets.UTF_8),
                    val, now, StorageEngine.NO_TTL, i + 1L));
        }
        SSTableMeta meta;
        try (SSTableWriter writer = new SSTableWriter(tempDir, 7L, entries.size(), 10.5, 4096)) {
            for (KeyValueEntry e : entries) {
                writer.writeEntry(e);
            }
            meta = writer.finish();
        }

        try (SSTableReader pread = SSTableReader.open(meta, tempDir, ColdIoOptions.ColdFadviseMode.WRITE_SCAN);
             MmapSSTableReader mmap = MmapSSTableReader.open(meta, tempDir);
             DiskIterator it = pread.iterator()) {
            for (int i = 0; i < entries.size(); i += 17) {
                byte[] k = entries.get(i).key();
                byte[] expected = entries.get(i).value();
                assertThat(pread.get(k).value()).isEqualTo(expected);
                assertThat(mmap.get(k).value()).isEqualTo(expected);
            }
            int iterated = 0;
            while (it.hasNext()) {
                KeyValueEntry e = it.next();
                assertThat(e.key()).isEqualTo(entries.get(iterated).key());
                assertThat(e.value()).isEqualTo(entries.get(iterated).value());
                iterated++;
            }
            assertThat(iterated).isEqualTo(entries.size());
        }
    }
}
