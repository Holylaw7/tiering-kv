package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheKey;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.AllocationTracker;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.archive.WalArchiver;
import io.tieringkv.storage.cold.filter.BlockedBloomFilter;
import io.tieringkv.storage.cold.filter.BloomFilter;
import io.tieringkv.storage.cold.filter.KeyFilter;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.io.MmapSSTableReader;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.pitr.PitrRecoveryCoordinator;
import io.tieringkv.storage.pitr.PitrRecoveryReport;
import io.tieringkv.storage.pitr.PitrRecoveryRequest;
import io.tieringkv.storage.pitr.PitrTarget;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.wal.ChecksumValidator;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALEntry;
import io.tieringkv.storage.wal.WALManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 10D（ADR-0397）专项证伪测试：
 * <ul>
 *   <li>B2：64B Cache-Line Blocked Bloom 零假阴性、FPR &lt; 1%（10.5 bpk）、高 k (&gt;7) 与 CRC 损坏拦截；</li>
 *   <li>定长 45B Footer v2 自描述扩展位、存量 v1 黄金文件 100% 向前兼容与混合 v1+v2 Compaction；</li>
 *   <li>v1 基线物理快照 + WAL 归档经 v2 引擎 PITR 恢复与快照 pending 回退开关透传；</li>
 *   <li>B3：Block v2 前缀差分 / 紧凑变长元数据 / Restart 二分 / 增量 LCP 跳过 / 纯 Java LZ4 与不可压零膨胀；</li>
 *   <li>严格 Fail-Closed 畸形解码防护（超长 VarInt、非法 sharedLen/restartOffset、解压炸弹、LZ4 非法偏移）；</li>
 *   <li>BlockCache 读写锁 32 线程极限并发零 UAF / 零堆外泄漏与 4 级 Kill Switch 覆写优先级验证。</li>
 * </ul>
 */
class Wave10DSstableV2AndBlockCacheFalsificationTest {

    @TempDir
    Path tempDir;

    // ==================== 1. B2: 64B Blocked Bloom 证伪 ====================

    @Test
    void blockedBloomZeroFalseNegativesLowFprHighKAndRejectsCorruption() {
        int n = 100_000;
        BlockedBloomFilter filter = new BlockedBloomFilter(n, ColdStorageEngine.DEFAULT_BLOOM_BITS_PER_KEY);
        assertThat(filter.formatId()).isEqualTo(KeyFilter.FORMAT_BLOCKED_BLOOM_V2);
        assertThat(filter.hashCount()).isEqualTo(6);
        assertThat(filter.bitCount()).isEqualTo(filter.numBlocks() * BlockedBloomFilter.BITS_PER_BLOCK);

        for (int i = 0; i < n; i++) {
            filter.put(String.format(Locale.ROOT, "user:tenant-42:item-%07d", i).getBytes(StandardCharsets.UTF_8));
        }
        // 0 假阴性
        for (int i = 0; i < n; i++) {
            assertThat(filter.mightContain(
                    String.format(Locale.ROOT, "user:tenant-42:item-%07d", i).getBytes(StandardCharsets.UTF_8)))
                    .isTrue();
        }
        // 1M 阴性探针实测 FPR < 1.0%（10.5 bpk 理论 0.7810%）
        int fp = 0;
        int probes = 1_000_000;
        for (int i = 0; i < probes; i++) {
            if (filter.mightContain(
                    String.format(Locale.ROOT, "absent:probe:%07d", i).getBytes(StandardCharsets.UTF_8))) {
                fp++;
            }
        }
        double fpr = fp / (double) probes;
        assertThat(fpr).isLessThan(0.0095);

        // 序列化往返 + KeyFilter 分派
        byte[] serialized = filter.serialize();
        BlockedBloomFilter restored = (BlockedBloomFilter) KeyFilter.deserialize(
                KeyFilter.FORMAT_BLOCKED_BLOOM_V2, serialized);
        assertThat(restored).isEqualTo(filter);
        assertThat(restored.hashCode()).isEqualTo(filter.hashCode());

        // 高 bitsPerKey (k > 7) 走多批状态刷新路径 + 各种键长度（0B / 1..7B / 8B / 37B）
        BlockedBloomFilter highK = new BlockedBloomFilter(500, 16.0);
        assertThat(highK.hashCount()).isGreaterThan(7);
        List<byte[]> variedKeys = List.of(
                new byte[0],
                new byte[]{1},
                new byte[]{1, 2, 3, 4, 5, 6, 7},
                "exact8by".getBytes(StandardCharsets.UTF_8),
                "thirty-seven-byte-key-for-word-loop!!".getBytes(StandardCharsets.UTF_8));
        for (byte[] k : variedKeys) {
            highK.put(k);
        }
        BlockedBloomFilter highKRestored = BlockedBloomFilter.deserialize(highK.serialize());
        for (byte[] k : variedKeys) {
            assertThat(highKRestored.mightContain(k)).isTrue();
        }

        // 损坏拦截：短数组、错魔数、错版本、位翻转 CRC 不匹配、篡改保留位/块数
        assertThatThrownBy(() -> BlockedBloomFilter.deserialize(new byte[10]))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] badMagic = serialized.clone();
        badMagic[0] ^= 0x01;
        assertThatThrownBy(() -> BlockedBloomFilter.deserialize(badMagic))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] badVer = serialized.clone();
        badVer[4] = 9;
        assertThatThrownBy(() -> BlockedBloomFilter.deserialize(badVer))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] bitFlip = serialized.clone();
        bitFlip[bitFlip.length - 1] ^= 0x40;
        assertThatThrownBy(() -> BlockedBloomFilter.deserialize(bitFlip))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] truncated = Arrays.copyOf(serialized, serialized.length - 8);
        assertThatThrownBy(() -> BlockedBloomFilter.deserialize(truncated))
                .isInstanceOf(ColdCorruptionException.class);
        assertThatThrownBy(() -> KeyFilter.deserialize((byte) 99, serialized))
                .isInstanceOf(ColdCorruptionException.class);
        assertThatThrownBy(() -> BloomFilter.deserialize(new byte[4]))
                .isInstanceOf(ColdCorruptionException.class);
    }

    // ==================== 2. Footer v2 + Golden v1 兼容 + 混合 Compaction ====================

    @Test
    void goldenV1ForwardCompatMixedV1V2CompactionAndFooterV2FailClosed() throws Exception {
        Path coldDir = tempDir.resolve("mixed-cold");
        Files.createDirectories(coldDir);

        // 2.1 以显式 v1 写出黄金 SSTable，并锁定其字节级 v1 特征
        List<KeyValueEntry> v1Entries = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            byte[] k = String.format(Locale.ROOT, "tenant:alpha:k%05d", i).getBytes(StandardCharsets.UTF_8);
            byte[] v = (i == 10 ? new byte[0] : ("v1-payload-" + i).getBytes(StandardCharsets.UTF_8));
            v1Entries.add(KeyValueEntry.live(k, v, 1000L, StorageEngine.NO_TTL, i + 1L));
        }
        SSTableMeta v1Meta;
        try (SSTableWriter writer = new SSTableWriter(coldDir, 1L, v1Entries.size(), 10.0, 4096,
                SstableFormatOptions.v1())) {
            for (KeyValueEntry e : v1Entries) {
                writer.writeEntry(e);
            }
            v1Meta = writer.finish();
        }
        byte[] v1FileBytes = Files.readAllBytes(v1Meta.path(coldDir));
        assertThat(v1FileBytes[4]).isEqualTo(Block.VERSION); // 首数据块版本 == 1
        assertThat(v1FileBytes[v1FileBytes.length - SSTableWriter.FOOTER_SIZE + 4])
                .isEqualTo(SSTableWriter.FOOTER_VERSION_V1);

        // 2.2 用 FileChannel 与 Mmap 双读取器读取 v1 黄金表
        try (SSTableReader fcReader = SSTableReader.open(v1Meta, coldDir);
             MmapSSTableReader mmapReader = MmapSSTableReader.open(v1Meta, coldDir)) {
            assertThat(fcReader.footerInfo().version()).isEqualTo(SSTableWriter.FOOTER_VERSION_V1);
            assertThat(mmapReader.footerInfo().version()).isEqualTo(SSTableWriter.FOOTER_VERSION_V1);
            assertThat(fcReader.get("tenant:alpha:k00010".getBytes(StandardCharsets.UTF_8)).value())
                    .isNotNull().isEmpty();
            assertThat(mmapReader.get("tenant:alpha:k00599".getBytes(StandardCharsets.UTF_8)).value())
                    .isEqualTo("v1-payload-599".getBytes(StandardCharsets.UTF_8));
        }

        // 2.3 将 v1 写入 Manifest，再由默认 v2 ColdStorageEngine 加载、追加 v2 表并执行混合 Compaction
        Manifest.write(coldDir, 0L, List.of(v1Meta));
        AllocationTracker tracker = new AllocationTracker();
        BlockCache cache = new BlockCache(new CachePolicy(256), new MemoryPool(tracker));
        try (ColdStorageEngine cold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(coldDir), cache, new IOStatistics(), true)) {
            List<KeyValueEntry> v2Entries = new ArrayList<>();
            for (int i = 300; i < 900; i++) {
                byte[] k = String.format(Locale.ROOT, "tenant:alpha:k%05d", i).getBytes(StandardCharsets.UTF_8);
                v2Entries.add(KeyValueEntry.live(
                        k, ("v2-payload-" + i).getBytes(StandardCharsets.UTF_8), 2000L, StorageEngine.NO_TTL, 1000L + i));
            }
            SSTableMeta v2Meta = cold.writeTable(v2Entries);
            byte[] v2FileBytes = Files.readAllBytes(v2Meta.path(coldDir));
            assertThat(v2FileBytes[4]).isEqualTo(Block.VERSION_V2);
            assertThat(v2FileBytes[v2FileBytes.length - SSTableWriter.FOOTER_SIZE + 4])
                    .isEqualTo(SSTableWriter.FOOTER_VERSION_V2);

            // 混读：0..299 来自 v1，300..899 来自 v2 覆写
            assertThat(cold.get("tenant:alpha:k00010".getBytes(StandardCharsets.UTF_8))).isNotNull().isEmpty();
            assertThat(cold.get("tenant:alpha:k00100".getBytes(StandardCharsets.UTF_8)))
                    .isEqualTo("v1-payload-100".getBytes(StandardCharsets.UTF_8));
            assertThat(cold.get("tenant:alpha:k00450".getBytes(StandardCharsets.UTF_8)))
                    .isEqualTo("v2-payload-450".getBytes(StandardCharsets.UTF_8));

            // 混合 v1 + v2 Compaction 产出统一 v2 表
            SSTableMeta compacted = cold.compactAll();
            assertThat(compacted).isNotNull();
            try (MmapSSTableReader mergedReader = MmapSSTableReader.open(compacted, coldDir)) {
                assertThat(mergedReader.footerInfo().version()).isEqualTo(SSTableWriter.FOOTER_VERSION_V2);
                assertThat(mergedReader.footerInfo().bloomFormat()).isEqualTo(KeyFilter.FORMAT_BLOCKED_BLOOM_V2);
                assertThat(mergedReader.footerInfo().blockFormat()).isEqualTo(SstableFormatOptions.BLOCK_FORMAT_V2);
            }
            for (int i = 0; i < 900; i++) {
                byte[] k = String.format(Locale.ROOT, "tenant:alpha:k%05d", i).getBytes(StandardCharsets.UTF_8);
                byte[] expected = i < 300
                        ? (i == 10 ? new byte[0] : ("v1-payload-" + i).getBytes(StandardCharsets.UTF_8))
                        : ("v2-payload-" + i).getBytes(StandardCharsets.UTF_8);
                assertThat(cold.get(k)).isEqualTo(expected);
            }
            cache.clear();
            AllocationTracker.Snapshot snap = tracker.snapshot();
            // 全部为 4 KiB 块：零堆外泄漏严格满足 allocatedBytes + reuseCount * 4096 == releasedBytes
            assertThat(snap.allocatedBytes() + snap.reuseCount() * 4096L).isEqualTo(snap.releasedBytes());
        }

        // 2.4 Footer v2 Fail-Closed 校验（未知版本、非零 flags/reserved、越界偏移、短文件）
        byte[] validV2Footer = SSTableWriter.encodeFooterV2(
                100L, 50, 150L, 64,
                KeyFilter.FORMAT_BLOCKED_BLOOM_V2, SstableFormatOptions.BLOCK_FORMAT_V2,
                SstableFormatOptions.COMPRESSION_LZ4, (byte) 0);
        assertThat(SSTableWriter.decodeFooter(validV2Footer).version()).isEqualTo(2);

        // 非零 flags（重算合法 CRC 后仍必须拒读）
        byte[] badFlags = SSTableWriter.encodeFooterV2(
                100L, 50, 150L, 64,
                KeyFilter.FORMAT_BLOCKED_BLOOM_V2, SstableFormatOptions.BLOCK_FORMAT_V2,
                SstableFormatOptions.COMPRESSION_LZ4, (byte) 1);
        assertThatThrownBy(() -> SSTableWriter.decodeFooter(badFlags))
                .isInstanceOf(ColdCorruptionException.class);

        // 非零 reserved
        byte[] badReserved = validV2Footer.clone();
        ByteBuffer.wrap(badReserved).order(ByteOrder.BIG_ENDIAN).putInt(33, 7);
        recomputeFooterCrc(badReserved);
        assertThatThrownBy(() -> SSTableWriter.decodeFooter(badReserved))
                .isInstanceOf(ColdCorruptionException.class);

        // 未知版本 3
        byte[] badVersion = validV2Footer.clone();
        badVersion[4] = 3;
        recomputeFooterCrc(badVersion);
        assertThatThrownBy(() -> SSTableWriter.decodeFooter(badVersion))
                .isInstanceOf(ColdCorruptionException.class);

        // 未知 bloomFormat / blockFormat / compression
        byte[] badBloomFmt = validV2Footer.clone();
        badBloomFmt[17] = 9;
        recomputeFooterCrc(badBloomFmt);
        assertThatThrownBy(() -> SSTableWriter.decodeFooter(badBloomFmt))
                .isInstanceOf(ColdCorruptionException.class);

        // 越界偏移（indexOffset + indexSize > fileSize - 45）
        SSTableWriter.FooterInfo decoded = SSTableWriter.decodeFooter(validV2Footer);
        assertThatThrownBy(() -> SSTableReader.validateFooterBounds(decoded, 200L))
                .isInstanceOf(ColdCorruptionException.class);

        // 短文件 (< 45B) 对 SSTableReader 与 MmapSSTableReader 均抛出 ColdCorruptionException
        Path tinyFile = coldDir.resolve("00000099.sst");
        Files.write(tinyFile, new byte[20]);
        SSTableMeta tinyMeta = new SSTableMeta(99L, "00000099.sst", 1, 20, new byte[]{1}, new byte[]{1});
        assertThatThrownBy(() -> SSTableReader.open(tinyMeta, coldDir))
                .isInstanceOf(ColdCorruptionException.class);
        assertThatThrownBy(() -> MmapSSTableReader.open(tinyMeta, coldDir))
                .isInstanceOf(ColdCorruptionException.class);
    }

    // ==================== 3. S3/Archive PITR 跨版本恢复 + 快照 pending 透传 ====================

    @Test
    void v1ConsistentSnapshotAndWalArchiveRestoreCleanlyUnderV2Engine() throws Exception {
        Path walDir = tempDir.resolve("pitr-wal");
        Path coldDir = tempDir.resolve("pitr-cold");
        Path snapRoot = tempDir.resolve("pitr-snaps");
        Path archiveDir = tempDir.resolve("pitr-archive");
        Path targetDir = tempDir.resolve("pitr-restored");

        WALConfig walCfg = new WALConfig(walDir, 256 * 1024L, WALConfig.FsyncPolicy.NO, 2, WALConfig.IoMode.NIO, false);
        ColdStorageEngine.Config v1ColdCfg = ColdStorageEngine.Config.defaults(coldDir)
                .withFormatOptions(SstableFormatOptions.v1());
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        LocalFilesystemArchiveStore archiveStore = new LocalFilesystemArchiveStore(archiveDir);
        long now = System.currentTimeMillis();

        ConsistentSnapshotManager.SnapshotResult snapResult;
        try (WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(v1ColdCfg);
             WalArchiver archiver = new WalArchiver(wal, archiveStore, 60_000L, 0L)) {
            // 写入 v1 冷表 + 未刷盘 pending（含空串值）
            List<KeyValueEntry> coldBatch = List.of(
                    KeyValueEntry.live(bytes("cold:empty"), new byte[0], now, StorageEngine.NO_TTL, 1L),
                    KeyValueEntry.live(bytes("cold:k1"), bytes("cold-v1"), now, StorageEngine.NO_TTL, 2L),
                    KeyValueEntry.live(bytes("cold:to-del"), bytes("old"), now, StorageEngine.NO_TTL, 3L));
            cold.writeTable(coldBatch);
            cold.put(KeyValueEntry.live(bytes("cold:pending-k"), bytes("pending-v"), now, StorageEngine.NO_TTL, 4L));

            // 写入热层 + WAL
            mem.put(bytes("hot:k1"), bytes("hot-v1"));
            wal.append(WALEntry.put(now, bytes("hot:k1"), bytes("hot-v1"), StorageEngine.NO_TTL, 10L));

            ConsistentSnapshotManager snapMgr = new ConsistentSnapshotManager(
                    snapRoot, wal, mem, cold, null, null, 3, true);
            snapResult = snapMgr.createSnapshot();

            // 校验快照目录中所有 SSTable（含本地落盘的 pending 表）均为 Footer v1
            SnapshotVerifier.VerificationResult verified = SnapshotVerifier.verify(snapResult.snapshotDir());
            assertThat(verified.valid()).isTrue();
            Path snapColdDir = snapResult.snapshotDir().resolve("cold");
            List<SSTableMeta> snapTables = Manifest.read(snapColdDir);
            assertThat(snapTables).hasSize(2);
            for (SSTableMeta meta : snapTables) {
                try (SSTableReader r = SSTableReader.open(meta, snapColdDir)) {
                    assertThat(r.footerInfo().version()).isEqualTo(SSTableWriter.FOOTER_VERSION_V1);
                }
            }

            // 快照后继续追加 WAL（含删除冷键与新增热键），归档至 ArchiveStore
            long postTs = now + 50L;
            wal.append(WALEntry.delete(postTs, bytes("cold:to-del"), 11L));
            wal.append(WALEntry.put(postTs + 10L, bytes("post:k2"), bytes("post-v2"), StorageEngine.NO_TTL, 12L));
            wal.flushAndForce();

            new SnapshotArchiver(archiveStore).archiveSnapshot(snapResult.snapshotDir());
            archiver.archiveNow(true, true);
        } finally {
            mem.close();
        }

        // 以默认 v2 引擎执行 PITR 恢复（混读 v1 基线 SSTable，落盘新墓碑为 v2 SSTable）
        PitrRecoveryCoordinator coordinator = new PitrRecoveryCoordinator();
        PitrRecoveryReport report = coordinator.recover(new PitrRecoveryRequest(
                null, snapResult.snapshotId(), archiveStore, targetDir, PitrTarget.latest(), java.util.Set.of()));
        assertThat(report.recordsApplied()).isGreaterThanOrEqualTo(2L);

        // 打开恢复后的冷层，确认历史 v1 与新落 v2 共存且全键一致
        try (ColdStorageEngine restoredCold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(targetDir.resolve("cold")),
                new BlockCache(new CachePolicy(64), new MemoryPool()),
                new IOStatistics(),
                true)) {
            assertThat(restoredCold.get(bytes("cold:empty"))).isNotNull().isEmpty();
            assertThat(restoredCold.get(bytes("cold:k1"))).isEqualTo(bytes("cold-v1"));
            assertThat(restoredCold.get(bytes("cold:pending-k"))).isEqualTo(bytes("pending-v"));
            assertThat(restoredCold.get(bytes("cold:to-del"))).isNull();
        }
    }

    // ==================== 4. B3: Block v2 前缀差分 / Restart 二分 / LCP / LZ4 ====================

    @Test
    void blockV2PrefixDeltaRestartSearchLcpEdgeCasesAndLz4CompressionRatio() throws Exception {
        // 4.1 覆盖全部特殊数据形态与 LCP Case 1/2/3（含严格前缀链、高位二进制键、空串存活值、墓碑、负/极值时间戳）
        List<KeyValueEntry> special = new ArrayList<>();
        special.add(KeyValueEntry.live(new byte[0], bytes("empty-key-val"), -100L, StorageEngine.NO_TTL, 1L));
        special.add(KeyValueEntry.fromOwned(
                bytes("a"), bytes("v-a"), Long.MIN_VALUE, Long.MAX_VALUE, 999_999L, 2L, false));
        special.add(KeyValueEntry.live(bytes("ab"), new byte[0], 1000L, StorageEngine.NO_TTL, 3L));
        special.add(KeyValueEntry.live(bytes("abc"), bytes("v-abc"), 1000L, 5000L, 4L));
        special.add(KeyValueEntry.live(bytes("abcd"), bytes("v-abcd"), 1000L, StorageEngine.NO_TTL, 5L));
        special.add(KeyValueEntry.live(bytes("abcd\0"), bytes("v-abcd0"), 1000L, StorageEngine.NO_TTL, 6L));
        special.add(KeyValueEntry.live(bytes("abcd\0x"), bytes("v-abcd0x"), 1000L, StorageEngine.NO_TTL, 7L));
        special.add(KeyValueEntry.live(bytes("abcde"), bytes("v-abcde"), 1000L, StorageEngine.NO_TTL, 8L));
        special.add(KeyValueEntry.tombstone(bytes("abce"), 2000L, 9L));
        for (int i = 0; i < 40; i++) {
            String key = String.format(Locale.ROOT, "org:prod:service:orders:region-east:%04d", i);
            byte[] val = (i % 2 == 0)
                    ? ("{\"status\":\"PAID\",\"amount\":12800,\"idx\":" + i + "}").getBytes(StandardCharsets.UTF_8)
                    : "R".repeat(96).getBytes(StandardCharsets.UTF_8); // RLE offset==1 重叠匹配
            special.add(KeyValueEntry.live(bytes(key), val, 1_797_000_000_000L + i, StorageEngine.NO_TTL, 100L + i));
        }
        // 周期为 3 的重叠匹配 + 高位字节键
        special.add(KeyValueEntry.live(
                new byte[]{(byte) 0xFE, (byte) 0x80, 0x01},
                "abc".repeat(120).getBytes(StandardCharsets.UTF_8), 3000L, StorageEngine.NO_TTL, 999L));

        byte[] v1Encoded = Block.encode(special);
        byte[] v2Lz4 = Block.encodeV2(special, SstableFormatOptions.COMPRESSION_LZ4, 4, Lz4BlockCodec.newHashTable());
        byte[] v2None = Block.encodeV2(special, SstableFormatOptions.COMPRESSION_NONE, 4, null);

        // 显著压缩率断言（前缀差分 + LZ4 相比 v1 至少压缩 45%+）
        assertThat(v2Lz4[17]).isEqualTo(SstableFormatOptions.COMPRESSION_LZ4);
        assertThat(v2Lz4.length).isLessThan((int) (v1Encoded.length * 0.55));
        assertThat(v2None[17]).isEqualTo(SstableFormatOptions.COMPRESSION_NONE);
        assertThat(v2None.length).isLessThan(v1Encoded.length);

        // 验证 decode / findEntry / verifyAndDecompress + BlockCache.get()+Block.decode() 自洽性（红线 2）
        for (byte[] blockBytes : List.of(v2Lz4, v2None)) {
            ByteBuffer raw = ByteBuffer.wrap(blockBytes);
            assertThat(Block.decode(raw)).isEqualTo(special);

            ByteBuffer prepared = Block.verifyAndDecompress(raw);
            assertThat(prepared.get(prepared.position() + 17)).isEqualTo(SstableFormatOptions.COMPRESSION_NONE);
            // 缓存解压态块自身 CRC 亦完整自洽，即便经 BlockCache.get() 后再走 Block.decode() 也不误报损坏
            assertThat(Block.decode(prepared)).isEqualTo(special);

            for (KeyValueEntry expected : special) {
                assertThat(Block.findEntry(raw, expected.key(), true)).isEqualTo(expected);
                assertThat(Block.findEntry(prepared, expected.key(), false)).isEqualTo(expected);
            }
            // 不存在的边界键（小于首键、介于中间、前缀扩展、大于尾键）
            for (byte[] absent : List.of(
                    bytes("aa"), bytes("abcc"), bytes("abcd\0a"), bytes("abcdf"),
                    bytes("org:prod:service:orders:region-east:0025x"),
                    new byte[]{(byte) 0xFF, (byte) 0xFF})) {
                assertThat(Block.findEntry(raw, absent, true)).isNull();
                assertThat(Block.findEntry(prepared, absent, false)).isNull();
            }
        }

        // 4.2 不可压缩高熵随机载荷：自动退回 COMPRESSION_NONE，零膨胀
        SplittableRandom rng = new SplittableRandom(42L);
        List<KeyValueEntry> randomEntries = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            byte[] k = String.format(Locale.ROOT, "rnd:%04d", i).getBytes(StandardCharsets.UTF_8);
            byte[] v = new byte[128];
            rng.nextBytes(v);
            randomEntries.add(KeyValueEntry.live(k, v, 1000L, StorageEngine.NO_TTL, i + 1L));
        }
        byte[] rndBlock = Block.encodeV2(randomEntries, SstableFormatOptions.COMPRESSION_LZ4, 16, null);
        assertThat(rndBlock[17]).isEqualTo(SstableFormatOptions.COMPRESSION_NONE);
        assertThat(Block.decode(rndBlock)).isEqualTo(randomEntries);

        // 4.3 空块（0 条目）与超 4 KiB 巨型单条记录
        byte[] emptyBlock = Block.encodeV2(List.of(), SstableFormatOptions.COMPRESSION_LZ4, 16, null);
        assertThat(Block.decode(emptyBlock)).isEmpty();
        assertThat(Block.findEntry(ByteBuffer.wrap(emptyBlock), bytes("any"), true)).isNull();

        byte[] jumboVal = new byte[12 * 1024];
        rng.nextBytes(jumboVal);
        KeyValueEntry jumbo = KeyValueEntry.live(bytes("jumbo:k"), jumboVal, 1000L, StorageEngine.NO_TTL, 1L);
        Path jumboDir = tempDir.resolve("jumbo-cold");
        AllocationTracker jumboTracker = new AllocationTracker();
        BlockCache jumboCache = new BlockCache(new CachePolicy(32), new MemoryPool(jumboTracker));
        try (ColdStorageEngine cold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(jumboDir), jumboCache, new IOStatistics(), false)) {
            cold.writeTable(List.of(jumbo));
            assertThat(cold.get(bytes("jumbo:k"))).isEqualTo(jumboVal);
            jumboCache.clear();
            assertThat(jumboTracker.snapshot().liveBytes()).isZero();
        }
    }

    // ==================== 5. 严格 Fail-Closed 畸形解码防护（红线 3） ====================

    @Test
    void malformedBlockV2AndLz4InputsAlwaysThrowColdCorruptionException() {
        List<KeyValueEntry> baseEntries = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            baseEntries.add(KeyValueEntry.live(
                    String.format(Locale.ROOT, "key:%04d", i).getBytes(StandardCharsets.UTF_8),
                    "val-body".getBytes(StandardCharsets.UTF_8), 1000L, StorageEngine.NO_TTL, i + 1L));
        }
        byte[] validNone = Block.encodeV2(baseEntries, SstableFormatOptions.COMPRESSION_NONE, 4, null);
        byte[] validLz4 = Block.encodeV2(baseEntries, SstableFormatOptions.COMPRESSION_LZ4, 4, null);

        // 5.1 解压炸弹（UNCOMPRESSED_LEN 超 64 MiB 上限且伪造合法 CRC）
        byte[] bomb = validLz4.clone();
        ByteBuffer.wrap(bomb).order(ByteOrder.BIG_ENDIAN).putInt(19, Block.MAX_UNCOMPRESSED_BLOCK_BYTES + 1);
        recomputeBlockV2Crc(bomb);
        assertThatThrownBy(() -> Block.verifyAndDecompress(ByteBuffer.wrap(bomb)))
                .isInstanceOf(ColdCorruptionException.class);
        assertThatThrownBy(() -> Block.decode(bomb)).isInstanceOf(ColdCorruptionException.class);

        // 5.2 非法 restartInterval == 0、非法 compression == 7、未知版本 9
        byte[] zeroRestart = validNone.clone();
        zeroRestart[18] = 0;
        recomputeBlockV2Crc(zeroRestart);
        assertThatThrownBy(() -> Block.decode(zeroRestart)).isInstanceOf(ColdCorruptionException.class);

        byte[] badComp = validNone.clone();
        badComp[17] = 7;
        recomputeBlockV2Crc(badComp);
        assertThatThrownBy(() -> Block.decode(badComp)).isInstanceOf(ColdCorruptionException.class);

        // 5.3 非单调 restartOffset（将 restart[2] 篡改为 <= restart[1]）
        int numRestarts = ByteBuffer.wrap(validNone, validNone.length - 4, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        int restartArrOff = validNone.length - 4 - numRestarts * 4;
        byte[] nonMono = validNone.clone();
        int r1 = ByteBuffer.wrap(nonMono, restartArrOff + 4, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        ByteBuffer.wrap(nonMono).order(ByteOrder.BIG_ENDIAN).putInt(restartArrOff + 8, r1);
        recomputeBlockV2Crc(nonMono);
        assertThatThrownBy(() -> Block.verifyAndDecompress(ByteBuffer.wrap(nonMono)))
                .isInstanceOf(ColdCorruptionException.class);
        assertThatThrownBy(() -> Block.findEntry(ByteBuffer.wrap(nonMono), bytes("key:0015"), true))
                .isInstanceOf(ColdCorruptionException.class);

        // 5.4 非空块 numRestarts == 0
        byte[] zeroNumRestarts = validNone.clone();
        ByteBuffer.wrap(zeroNumRestarts).order(ByteOrder.BIG_ENDIAN).putInt(zeroNumRestarts.length - 4, 0);
        recomputeBlockV2Crc(zeroNumRestarts);
        assertThatThrownBy(() -> Block.decode(zeroNumRestarts)).isInstanceOf(ColdCorruptionException.class);

        // 5.5 超长 VarInt32（6 字节全续位）与超长 VarInt64（11 字节全续位）
        byte[] overlongV32Body = new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01,
                0, 0, 0, 0, 0, 0, 0, 1};
        byte[] overlongV32Block = wrapSyntheticV2None(1, 16, overlongV32Body);
        assertThatThrownBy(() -> Block.decode(overlongV32Block)).isInstanceOf(ColdCorruptionException.class);
        assertThatThrownBy(() -> Block.findEntry(ByteBuffer.wrap(overlongV32Block), bytes("x"), true))
                .isInstanceOf(ColdCorruptionException.class);

        // 构造合法键头 + flags=0 + 11B 超长 VarInt64（createTs）
        byte[] overlongV64Body = new byte[]{
                0, 1, 0, 'a', 0x00, // shared=0, unshared=1, valLen=0, key="a", flags=0
                (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x02, // 10th byte == 0x02 (>1)
                0, 0, 0, 0, 0, 0, 0, 1 // restart[0]=0, numRestarts=1
        };
        byte[] overlongV64Block = wrapSyntheticV2None(1, 16, overlongV64Body);
        assertThatThrownBy(() -> Block.decode(overlongV64Block)).isInstanceOf(ColdCorruptionException.class);

        // 5.6 非法 sharedLen > prevKey.length
        byte[] badSharedBody = new byte[]{
                0, 1, 0, 'a', 0x04, 0, 0,       // entry 0: key="a", sameCreateUpdate, create=0, ver=0
                5, 1, 0, 'b', 0x04, 0, 0,       // entry 1: shared=5 > prevKey.length(1)
                0, 0, 0, 0,                     // restart[0]=0
                0, 0, 0, 1                      // numRestarts=1
        };
        byte[] badSharedBlock = wrapSyntheticV2None(2, 16, badSharedBody);
        assertThatThrownBy(() -> Block.decode(badSharedBlock)).isInstanceOf(ColdCorruptionException.class);
        assertThatThrownBy(() -> Block.findEntry(ByteBuffer.wrap(badSharedBlock), bytes("z"), true))
                .isInstanceOf(ColdCorruptionException.class);

        // 5.7 未知 entry flags 保留位
        byte[] badFlagBody = new byte[]{
                0, 1, 0, 'a', (byte) 0x80, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 1
        };
        byte[] badFlagBlock = wrapSyntheticV2None(1, 16, badFlagBody);
        assertThatThrownBy(() -> Block.decode(badFlagBlock)).isInstanceOf(ColdCorruptionException.class);

        // 5.8 LZ4 非法偏移（offset==0、offset > dstPos、截断流、长度不匹配）
        byte[] lz4ZeroOff = new byte[]{0x10, 'A', 0x00, 0x00}; // lit=1('A'), offset=0
        assertThatThrownBy(() -> Lz4BlockCodec.decompress(ByteBuffer.wrap(lz4ZeroOff), 0, lz4ZeroOff.length,
                new byte[16], 0, 16))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] lz4HugeOff = new byte[]{0x10, 'A', 0x10, 0x00}; // lit=1('A'), offset=16 > dPos(1)
        assertThatThrownBy(() -> Lz4BlockCodec.decompress(ByteBuffer.wrap(lz4HugeOff), 0, lz4HugeOff.length,
                new byte[16], 0, 16))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] lz4TruncOff = new byte[]{0x10, 'A', 0x01}; // offset 只有 1 字节
        assertThatThrownBy(() -> Lz4BlockCodec.decompress(ByteBuffer.wrap(lz4TruncOff), 0, lz4TruncOff.length,
                new byte[16], 0, 16))
                .isInstanceOf(ColdCorruptionException.class);
        byte[] lz4Mismatch = new byte[]{0x20, 'A', 'B'}; // 解出 2B，但期望 10B
        assertThatThrownBy(() -> Lz4BlockCodec.decompress(ByteBuffer.wrap(lz4Mismatch), 0, lz4Mismatch.length,
                new byte[10], 0, 10))
                .isInstanceOf(ColdCorruptionException.class);
    }

    // ==================== 6. BlockCache RWLock 32 线程极限并发零 UAF / 零泄漏 ====================

    @Test
    void blockCacheRwLock32ThreadsZeroUafZeroCorruptionAndZeroOffHeapLeak() throws Exception {
        AllocationTracker tracker = new AllocationTracker();
        MemoryPool pool = new MemoryPool(tracker);
        BlockCache cache = new BlockCache(new CachePolicy(64), pool); // 故意小容量放大驱逐与并发失效竞争
        int numBlocks = 96;
        ByteBuffer[] preparedBlocks = new ByteBuffer[numBlocks];
        byte[][] probeKeys = new byte[numBlocks][];
        byte[][] expectedVals = new byte[numBlocks][];

        for (int b = 0; b < numBlocks; b++) {
            List<KeyValueEntry> list = new ArrayList<>(16);
            for (int j = 0; j < 16; j++) {
                byte[] k = String.format(Locale.ROOT, "b%03d:k%02d", b, j).getBytes(StandardCharsets.UTF_8);
                byte[] v = String.format(Locale.ROOT, "val-%03d-%02d-payload", b, j).getBytes(StandardCharsets.UTF_8);
                list.add(KeyValueEntry.live(k, v, 1000L, StorageEngine.NO_TTL, j + 1L));
            }
            byte[] compressed = Block.encodeV2(list, SstableFormatOptions.COMPRESSION_LZ4, 4, null);
            preparedBlocks[b] = Block.verifyAndDecompress(ByteBuffer.wrap(compressed));
            assertThat(preparedBlocks[b].remaining()).isLessThanOrEqualTo(4096);
            probeKeys[b] = String.format(Locale.ROOT, "b%03d:k11", b).getBytes(StandardCharsets.UTF_8);
            expectedVals[b] = String.format(Locale.ROOT, "val-%03d-11-payload", b).getBytes(StandardCharsets.UTF_8);
        }

        // 预热部分块
        for (int b = 0; b < 32; b++) {
            cache.put(new CacheKey(b % 4, b * 4096L), preparedBlocks[b]);
        }

        KeyValueEntry miss = KeyValueEntry.tombstone(new byte[0], 0L, 0L);
        int readerThreads = 32;
        int mutatorThreads = 4;
        ExecutorService exec = Executors.newFixedThreadPool(readerThreads + mutatorThreads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int r = 0; r < readerThreads; r++) {
                int rid = r;
                futures.add(exec.submit(() -> {
                    start.await();
                    int i = rid;
                    while (!stop.get() && firstFailure.get() == null) {
                        int b = (i++ & 0x7FFF_FFFF) % numBlocks;
                        CacheKey ck = new CacheKey(b % 4, b * 4096L);
                        try {
                            if ((i & 7) == 0) {
                                ByteBuffer copy = cache.get(ck);
                                if (copy != null) {
                                    KeyValueEntry e = Block.findEntry(copy, probeKeys[b], false);
                                    if (e == null || !Arrays.equals(e.value(), expectedVals[b])) {
                                        firstFailure.compareAndSet(null,
                                                new AssertionError("corrupt get() result for block " + b));
                                    }
                                }
                            } else {
                                KeyValueEntry e = cache.query(ck,
                                        buf -> Block.findEntry(buf, probeKeys[b], false), miss);
                                if (e != miss && (e == null || !Arrays.equals(e.value(), expectedVals[b]))) {
                                    firstFailure.compareAndSet(null,
                                            new AssertionError("corrupt query() result for block " + b));
                                }
                            }
                        } catch (Throwable t) {
                            firstFailure.compareAndSet(null, t);
                        }
                    }
                    return null;
                }));
            }
            for (int m = 0; m < mutatorThreads; m++) {
                int mid = m;
                futures.add(exec.submit(() -> {
                    start.await();
                    int step = mid;
                    while (!stop.get() && firstFailure.get() == null) {
                        int b = (step++ & 0x7FFF_FFFF) % numBlocks;
                        try {
                            cache.put(new CacheKey(b % 4, b * 4096L), preparedBlocks[b]);
                            if ((step & 63) == 0) {
                                cache.invalidate(step % 4);
                            }
                            if ((step & 511) == 0) {
                                cache.clear();
                            }
                        } catch (Throwable t) {
                            firstFailure.compareAndSet(null, t);
                        }
                    }
                    return null;
                }));
            }

            start.countDown();
            Thread.sleep(1500L);
            stop.set(true);
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            exec.shutdownNow();
        }

        assertThat(firstFailure.get()).isNull();
        cache.clear();
        assertThat(cache.size()).isZero();
        AllocationTracker.Snapshot snap = tracker.snapshot();
        // 36 线程并发高强度驱逐/失效/清空后，全部 4 KiB 缓冲 100% 精确回收：allocated + reuse*4096 == released
        assertThat(snap.reuseCount()).isGreaterThan(0L);
        assertThat(snap.allocatedBytes() + snap.reuseCount() * 4096L).isEqualTo(snap.releasedBytes());
    }

    // ==================== 7. Kill Switch 严格 4 级优先级验证（红线 1） ====================

    @Test
    void killSwitchPrecedenceSyspropBeatsEnvBeatsYamlBeatsDefault() throws Exception {
        Map<String, String> empty = Map.of();
        // 默认：v2 / lz4 / 16
        SstableFormatOptions def = SstableFormatOptions.resolve(empty::get, empty::get, null, null, null);
        assertThat(def).isEqualTo(SstableFormatOptions.v2());

        // YAML 覆写默认
        SstableFormatOptions fromYaml = SstableFormatOptions.resolve(empty::get, empty::get, 1, "none", 8);
        assertThat(fromYaml).isEqualTo(SstableFormatOptions.v1());

        // ENV 压过 YAML（容器挂载默认 v2 YAML，注入 TIERING_SSTABLE_FORMAT=v1 立即生效）
        Map<String, String> envV1 = Map.of(SstableFormatOptions.ENV_FORMAT, "v1");
        SstableFormatOptions fromEnv = SstableFormatOptions.resolve(empty::get, envV1::get, 2, "lz4", 16);
        assertThat(fromEnv).isEqualTo(SstableFormatOptions.v1());

        // JVM -D 压过 ENV 与 YAML
        Map<String, String> sysV2None = new HashMap<>();
        sysV2None.put(SstableFormatOptions.SYSPROP_FORMAT, "v2");
        sysV2None.put(SstableFormatOptions.SYSPROP_COMPRESSION, "none");
        sysV2None.put(SstableFormatOptions.SYSPROP_RESTART_INTERVAL, "8");
        SstableFormatOptions fromSys = SstableFormatOptions.resolve(sysV2None::get, envV1::get, 1, "lz4", 32);
        assertThat(fromSys.formatVersion()).isEqualTo(2);
        assertThat(fromSys.compression()).isEqualTo(SstableFormatOptions.COMPRESSION_NONE);
        assertThat(fromSys.restartInterval()).isEqualTo(8);

        // 非法值 Fail-Closed
        assertThatThrownBy(() -> SstableFormatOptions.parseFormatVersion("v9"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SstableFormatOptions.parseCompression("zstd"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SstableFormatOptions.parseRestartInterval("0"))
                .isInstanceOf(IllegalArgumentException.class);

        // 真实 JVM -D 开关驱动 ColdStorageEngine 写回 v1
        String prev = System.getProperty(SstableFormatOptions.SYSPROP_FORMAT);
        System.setProperty(SstableFormatOptions.SYSPROP_FORMAT, "v1");
        try {
            Path v1SwitchDir = tempDir.resolve("sysprop-v1");
            try (ColdStorageEngine cold = new ColdStorageEngine(ColdStorageEngine.Config.defaults(v1SwitchDir))) {
                SSTableMeta meta = cold.writeTable(List.of(
                        KeyValueEntry.live(bytes("k1"), bytes("v1"), 1L, StorageEngine.NO_TTL, 1L)));
                try (SSTableReader reader = SSTableReader.open(meta, v1SwitchDir)) {
                    assertThat(reader.footerInfo().version()).isEqualTo(SSTableWriter.FOOTER_VERSION_V1);
                }
            }
        } finally {
            if (prev == null) {
                System.clearProperty(SstableFormatOptions.SYSPROP_FORMAT);
            } else {
                System.setProperty(SstableFormatOptions.SYSPROP_FORMAT, prev);
            }
        }
    }

    // ==================== 工具方法 ====================

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void recomputeFooterCrc(byte[] footer) {
        long crc = ChecksumValidator.crc32c(footer, 0, SSTableWriter.FOOTER_SIZE - 8);
        ByteBuffer.wrap(footer).order(ByteOrder.BIG_ENDIAN).putLong(SSTableWriter.FOOTER_SIZE - 8, crc);
    }

    private static void recomputeBlockV2Crc(byte[] block) {
        long crc = ChecksumValidator.crc32c(block, 17, block.length - 17);
        ByteBuffer.wrap(block).order(ByteOrder.BIG_ENDIAN).putLong(9, crc);
    }

    private static byte[] wrapSyntheticV2None(int entryCount, int restartInterval, byte[] body) {
        byte[] block = new byte[Block.HEADER_SIZE_V2 + body.length];
        ByteBuffer buf = ByteBuffer.wrap(block).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(Block.MAGIC);
        buf.put(Block.VERSION_V2);
        buf.putInt(entryCount);
        buf.putLong(0L);
        buf.put(SstableFormatOptions.COMPRESSION_NONE);
        buf.put((byte) restartInterval);
        buf.putInt(body.length);
        System.arraycopy(body, 0, block, Block.HEADER_SIZE_V2, body.length);
        recomputeBlockV2Crc(block);
        return block;
    }
}
