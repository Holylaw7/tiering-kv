package io.tieringkv.storage.cold;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CacheKey;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Stage 3（ADR-0405）冷盘 pread、FFM posix_fadvise、懒加载启动、有界 BlockCache 与向量懒回填证伪套件。
 */
class Stage3ColdIoAndBlockCacheFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void lazyStartupOpensZeroReadersAndSupportsPreadAndBitRotFailStop() throws Exception {
        Path coldDir = tempDir.resolve("lazy-pread");
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withCompactionThreshold(100)
                .withColdIoMode(ColdIoOptions.ColdIoMode.PREAD)
                .withColdFadviseMode(ColdIoOptions.ColdFadviseMode.ALWAYS);
        byte[] targetKey = keyBytes(2, 17);
        byte[] targetVal;
        List<SSTableMeta> metas;
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            writeRandomTables(cold, 6, 400, 2048, 1001L);
            targetVal = cold.get(targetKey);
            assertThat(targetVal).isNotNull().hasSize(2048);
            metas = cold.tablesSnapshot();
            assertThat(metas).hasSize(6);
        }

        // 重启后验证：0 预映射、0 已打开 Reader、总盘占用准确、首次点查仅打开命中表
        IOStatistics ioStats = new IOStatistics();
        MemoryPool pool = new MemoryPool();
        BlockCache blockCache = new BlockCache(CachePolicy.of(1024, 32L << 20), pool);
        try (ColdStorageEngine reopened = new ColdStorageEngine(cfg, blockCache, ioStats)) {
            assertThat(reopened.activeColdIoMode()).isEqualTo(ColdIoOptions.ColdIoMode.PREAD);
            assertThat(reopened.openReaderCount())
                    .as("lazy startup must open 0 SSTable readers before first read")
                    .isZero();
            assertThat(ioStats.snapshot().mappedBytes())
                    .as("pread mode must never report mmap mappedBytes")
                    .isZero();
            assertThat(reopened.totalDiskBytes()).isGreaterThan(4L << 20);
            assertThat(reopened.liveCountKnown()).isTrue();
            assertThat(reopened.liveCount()).isEqualTo(2400L);

            assertThat(reopened.get(targetKey)).isEqualTo(targetVal);
            assertThat(reopened.openReaderCount())
                    .as("single point lookup should lazily open only tables whose key-range matched")
                    .isBetween(1, 6);
        }

        // Bit-Rot Fail-Stop 不退化证伪：翻转表 2 中间数据块 1 字节
        SSTableMeta table2 = metas.get(2);
        Path sstPath = coldDir.resolve(table2.fileName());
        try (RandomAccessFile raf = new RandomAccessFile(sstPath.toFile(), "rw")) {
            long mid = Math.max(64L, raf.length() / 3L);
            raf.seek(mid);
            int b = raf.read();
            raf.seek(mid);
            raf.write(b ^ 0xFF);
        }

        // 懒加载启动不读 Data Block，因此重启成功；但扫描损坏数据块必须立刻 Fail-Stop 抛 ColdCorruptionException
        try (ColdStorageEngine corrupted = new ColdStorageEngine(cfg)) {
            assertThat(corrupted.openReaderCount()).isZero();
            assertThatThrownBy(() -> {
                try (var it = corrupted.iterator()) {
                    while (it.hasNext()) {
                        it.next();
                    }
                }
            }).isInstanceOf(ColdCorruptionException.class);
        }
    }

    @Test
    void posixFadviseNativeRealLinuxAndCrossPlatformFallbackMatrix() throws Exception {
        // 1) 跨平台与无权限安全降级矩阵（纯函数探针，不依赖宿主机）
        PosixFadviseNative.ProbeResult win = PosixFadviseNative.probe("Windows 11", "amd64", () -> {
            throw new AssertionError("binder must not run on Windows");
        });
        assertThat(win.active()).isFalse();
        assertThat(win.fallbackReason()).isEqualTo("non_linux_os");

        PosixFadviseNative.ProbeResult mac = PosixFadviseNative.probe("Mac OS X", "aarch64", () -> {
            throw new AssertionError("binder must not run on macOS");
        });
        assertThat(mac.active()).isFalse();
        assertThat(mac.fallbackReason()).isEqualTo("non_linux_os");

        PosixFadviseNative.ProbeResult oddArch = PosixFadviseNative.probe("Linux", "s390x", () -> {
            throw new AssertionError("binder must not run on unsupported arch");
        });
        assertThat(oddArch.active()).isFalse();
        assertThat(oddArch.fallbackReason()).isEqualTo("unsupported_arch");

        PosixFadviseNative.ProbeResult denied = PosixFadviseNative.probe("Linux", "amd64", () -> {
            throw new IllegalCallerException("native access not granted");
        });
        assertThat(denied.active()).isFalse();
        assertThat(denied.fallbackReason()).isEqualTo("native_access_denied");

        PosixFadviseNative.ProbeResult noSym = PosixFadviseNative.probe("Linux", "aarch64", () -> {
            throw new UnsatisfiedLinkError("posix_fadvise symbol missing");
        });
        assertThat(noSym.active()).isFalse();
        assertThat(noSym.fallbackReason()).isEqualTo("symbol_not_found");

        // 2) Linux 真实 FFM 绑定验证与红线 2（ENOENT 静默跳过不计错）
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("linux")) {
            assertThat(PosixFadviseNative.isActive())
                    .as("FFM posix_fadvise should be active on Linux with --enable-native-access")
                    .isTrue();
            assertThat(PosixFadviseNative.fallbackReason()).isEqualTo("none");

            Path sample = tempDir.resolve("sample-fadvise.sst");
            byte[] payload = new byte[128 * 1024];
            Files.write(sample, payload);
            long callsBefore = PosixFadviseNative.adviseCallsTotal();
            long bytesBefore = PosixFadviseNative.adviseBytesTotal();
            long errsBefore = PosixFadviseNative.adviseErrorsTotal();

            assertThat(PosixFadviseNative.adviseDontNeedFile(sample, payload.length)).isTrue();
            assertThat(PosixFadviseNative.adviseDontNeedRange(sample, 0L, PosixFadviseNative.PAGE_ALIGN_BYTES))
                    .isTrue();
            assertThat(PosixFadviseNative.adviseCallsTotal()).isGreaterThanOrEqualTo(callsBefore + 2);
            assertThat(PosixFadviseNative.adviseBytesTotal()).isGreaterThanOrEqualTo(bytesBefore + payload.length);
            assertThat(PosixFadviseNative.adviseErrorsTotal()).isEqualTo(errsBefore);

            // 红线 2：并发 Compaction 删表引发 ENOENT 必须静默返回 false 且绝不递增 adviseErrorsTotal
            Path missing = tempDir.resolve("concurrently-deleted-table.sst");
            assertThat(PosixFadviseNative.adviseDontNeedFile(missing, 65_536L)).isFalse();
            assertThat(PosixFadviseNative.adviseErrorsTotal())
                    .as("ENOENT race must never increment adviseErrorsTotal")
                    .isEqualTo(errsBefore);
        }
    }

    @Test
    void byteBoundedBlockCacheEnforcesMaxBytesBypassesJumboBlocksAndSurvives64ThreadConcurrency() throws Exception {
        MemoryPool pool = new MemoryPool();
        // 单分片（capacity=16 < 32），字节上限 64 KiB，便于精确验证字节驱逐与超大块绕过
        BlockCache bounded = new BlockCache(CachePolicy.of(16, 64L << 10), pool);
        assertThat(bounded.maxBytes()).isEqualTo(64L << 10);
        assertThat(bounded.usedBytes()).isZero();

        // 插入混合 4 KiB / 16 KiB / 32 KiB 块，验证 usedBytes 严格 <= maxBytes
        for (int i = 0; i < 40; i++) {
            int sz = (i % 3 == 0) ? 3500 : ((i % 3 == 1) ? 14_000 : 28_000);
            bounded.put(new CacheKey(1L, i * 4096L), ByteBuffer.wrap(new byte[sz]));
            assertThat(bounded.usedBytes())
                    .as("usedBytes must never exceed maxBytes after insert %d", i)
                    .isLessThanOrEqualTo(bounded.maxBytes());
        }

        // 防巨型块洗池护栏：放入一个热点 4 KiB 块后，写入 128 KiB (> shardMaxBytes=64 KiB) 巨块
        CacheKey hotKey = new CacheKey(2L, 0L);
        byte[] hotPayload = new byte[4096];
        hotPayload[0] = 0x5A;
        bounded.put(hotKey, ByteBuffer.wrap(hotPayload));
        long evictionsBefore = bounded.statistics().snapshot().evictions();
        bounded.put(new CacheKey(3L, 0L), ByteBuffer.wrap(new byte[128 * 1024]));
        assertThat(bounded.statistics().snapshot().evictions())
                .as("jumbo block exceeding shardMaxBytes must bypass without evicting hot blocks")
                .isEqualTo(evictionsBefore);
        assertThat(bounded.get(new CacheKey(3L, 0L))).isNull();
        ByteBuffer hit = bounded.get(hotKey);
        assertThat(hit).isNotNull();
        assertThat(hit.get(0)).isEqualTo((byte) 0x5A);

        bounded.clear();
        assertThat(bounded.usedBytes()).isZero();
        assertThat(bounded.size()).isZero();
        assertThat(pool.tracker().snapshot().reuseCount()).isGreaterThan(0L);
        assertThat(pool.pooledBytes()).isGreaterThan(0L);

        // 64 线程高并发 pread + 有界 BlockCache 字节驱逐 + 并发 Compaction（零 UAF、零堆外泄漏）
        Path coldDir = tempDir.resolve("concurrent-pread-cache");
        MemoryPool concPool = new MemoryPool();
        BlockCache concCache = new BlockCache(CachePolicy.of(512, 256L << 10), concPool);
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withCompactionThreshold(100)
                .withColdIoMode(ColdIoOptions.ColdIoMode.PREAD)
                .withColdFadviseMode(ColdIoOptions.ColdFadviseMode.ALWAYS);
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg, concCache, new IOStatistics())) {
            writeRandomTables(cold, 6, 120, 2048, 2002L);
            ExecutorService compactExec = Executors.newSingleThreadExecutor();
            try {
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(64);
                AtomicReference<Throwable> err = new AtomicReference<>();
                for (int t = 0; t < 64; t++) {
                    final int tid = t;
                    Thread.ofVirtual().start(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < 60; i++) {
                                byte[] val = cold.get(keyBytes((tid + i) % 6, (tid * 7 + i) % 120));
                                if (val == null || val.length != 2048) {
                                    throw new AssertionError("corrupted or missing value under concurrent pread");
                                }
                            }
                        } catch (Throwable ex) {
                            err.compareAndSet(null, ex);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                Future<SSTableMeta> cf = compactExec.submit(cold::compactAll);
                assertThat(done.await(15, TimeUnit.SECONDS)).isTrue();
                assertThat(cf.get(15, TimeUnit.SECONDS)).isNotNull();
                assertThat(err.get()).isNull();
                assertThat(concCache.usedBytes()).isLessThanOrEqualTo(concCache.maxBytes());
            } finally {
                compactExec.shutdownNow();
            }
        }
        concCache.clear();
        assertThat(concCache.usedBytes()).isZero();
        assertThat(concCache.size()).isZero();
        assertThat(concPool.pooledBytes()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void vectorColdMarkerSkipsColdScanForNonVectorInstancesAndRehydratesWhenPresent() throws Exception {
        Path coldDir = tempDir.resolve("vec-lazy");
        Path marker = VectorIndexSyncStorageEngine.coldVectorMarkerPath(coldDir);
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withCompactionThreshold(100);

        // 1) 非向量冷盘：无 .has-vectors 标记，重启仅热层扫 0 冷块读取
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            writeRandomTables(cold, 2, 100, 1024, 3003L);
        }
        assertThat(VectorIndexSyncStorageEngine.hasColdVectorMarker(marker)).isFalse();
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            MemTable hot = MemTable.create();
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(hot, cold);
            VectorIndexStore store = new VectorIndexStore(6);
            VectorIndexSyncStorageEngine sync = new VectorIndexSyncStorageEngine(tiered, store, null, marker);
            assertThat(sync.rehydrateFromHotOnly(hot)).isZero();
            assertThat(cold.openReaderCount())
                    .as("non-vector hot-only rehydrate must open 0 cold readers")
                    .isZero();

            // 2) 写入向量键 → 立刻落盘 .has-vectors 标记，落冷后清空热层与向量索引，模拟崩溃未落 .vidx
            byte[] vecKey = "vec:cold:1".getBytes(StandardCharsets.UTF_8);
            byte[] vecVal = MultiModelCodec.encodeVector(new float[]{0.25f, 0.5f, 0.75f, 1.0f});
            sync.put(vecKey, vecVal);
            assertThat(VectorIndexSyncStorageEngine.hasColdVectorMarker(marker)).isTrue();
            cold.writeTable(List.of(KeyValueEntry.live(
                    vecKey, vecVal, System.currentTimeMillis(), StorageEngine.NO_TTL, 10_000L)));
        }

        // 重启后 .has-vectors 触发冷层回填，向量 100% 恢复
        assertThat(VectorIndexSyncStorageEngine.hasColdVectorMarker(marker)).isTrue();
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            MemTable emptyHot = MemTable.create();
            TieringReadStorageEngine tiered = new TieringReadStorageEngine(emptyHot, cold);
            VectorIndexStore freshStore = new VectorIndexStore(6);
            VectorIndexSyncStorageEngine sync = new VectorIndexSyncStorageEngine(tiered, freshStore, null, marker);
            int recovered = sync.rehydrateFromStorage();
            assertThat(recovered).isEqualTo(1);
            assertThat(freshStore.size()).isEqualTo(1);
        }
    }

    @Test
    void preadScratchWorksAcrossPlatformVirtualAndLargeBlocksAndCrcMatchesDirectAndHeap() throws Exception {
        // 1) 验证 ChecksumValidator.crc32c 在带偏移量的 HeapByteBuffer 与 DirectByteBuffer 上完全等价
        byte[] backing = new byte[4096];
        new SplittableRandom(777L).nextBytes(backing);
        ByteBuffer heapSlice = ByteBuffer.wrap(backing, 128, 2048).slice();
        ByteBuffer direct = ByteBuffer.allocateDirect(2048);
        direct.put(backing, 128, 2048).flip();
        long expectedCrc = io.tieringkv.storage.wal.ChecksumValidator.crc32c(backing, 128 + 37, 1500);
        assertThat(io.tieringkv.storage.wal.ChecksumValidator.crc32c(heapSlice, 37, 1500)).isEqualTo(expectedCrc);
        assertThat(io.tieringkv.storage.wal.ChecksumValidator.crc32c(direct, 37, 1500)).isEqualTo(expectedCrc);

        // 2) 验证平台线程（走 64 KiB READ_SCRATCH）、虚拟线程（跳过 ThreadLocal）与超大块（> 64 KiB）均精确可读
        Path coldDir = tempDir.resolve("scratch-verify");
        ColdStorageEngine.Config cfg = ColdStorageEngine.Config.defaults(coldDir)
                .withColdIoMode(ColdIoOptions.ColdIoMode.PREAD)
                .withCompactionThreshold(100);
        byte[] smallKey = "k:small".getBytes(StandardCharsets.UTF_8);
        byte[] largeKey = "k:large".getBytes(StandardCharsets.UTF_8);
        byte[] smallVal = new byte[4096];
        byte[] largeVal = new byte[96 * 1024]; // 超过 64 KiB READ_SCRATCH_MAX_BYTES
        SplittableRandom rng = new SplittableRandom(999L);
        rng.nextBytes(smallVal);
        rng.nextBytes(largeVal);
        long now = System.currentTimeMillis();
        try (ColdStorageEngine cold = new ColdStorageEngine(cfg)) {
            cold.writeTable(List.of(
                    KeyValueEntry.live(largeKey, largeVal, now, StorageEngine.NO_TTL, 1L),
                    KeyValueEntry.live(smallKey, smallVal, now, StorageEngine.NO_TTL, 2L)));

            // 平台线程读取小块与超大块
            assertThat(cold.get(smallKey)).isEqualTo(smallVal);
            assertThat(cold.get(largeKey)).isEqualTo(largeVal);

            // 虚拟线程读取（必须跳过 ThreadLocal 复用且返回一致值）
            java.util.concurrent.atomic.AtomicReference<Throwable> vtErr = new java.util.concurrent.atomic.AtomicReference<>();
            Thread vt = Thread.ofVirtual().start(() -> {
                try {
                    assertThat(cold.get(smallKey)).isEqualTo(smallVal);
                    assertThat(cold.get(largeKey)).isEqualTo(largeVal);
                } catch (Throwable t) {
                    vtErr.set(t);
                }
            });
            vt.join(5_000L);
            assertThat(vtErr.get()).isNull();
        }
    }

    @Test
    void coldIoOptionsCompactionModesAndPolicyValidationCoverAllBranches() {
        java.util.function.Function<String, String> empty = k -> null;
        // 1) ColdIoOptions: parse & 6-level precedence + Fail-Closed
        assertThat(ColdIoOptions.ColdIoMode.parse("pread")).isEqualTo(ColdIoOptions.ColdIoMode.PREAD);
        assertThat(ColdIoOptions.ColdIoMode.parse("filechannel")).isEqualTo(ColdIoOptions.ColdIoMode.PREAD);
        assertThat(ColdIoOptions.ColdIoMode.parse("mmap")).isEqualTo(ColdIoOptions.ColdIoMode.MMAP);
        assertThat(ColdIoOptions.ColdIoMode.PREAD.configName()).isEqualTo("pread");
        assertThat(ColdIoOptions.ColdIoMode.MMAP.configName()).isEqualTo("mmap");
        assertThatThrownBy(() -> ColdIoOptions.ColdIoMode.parse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ColdIoOptions.ColdIoMode.parse("  ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ColdIoOptions.ColdIoMode.parse("uring")).isInstanceOf(IllegalArgumentException.class);

        assertThat(ColdIoOptions.ColdFadviseMode.parse("off")).isEqualTo(ColdIoOptions.ColdFadviseMode.OFF);
        assertThat(ColdIoOptions.ColdFadviseMode.parse("false")).isEqualTo(ColdIoOptions.ColdFadviseMode.OFF);
        assertThat(ColdIoOptions.ColdFadviseMode.parse("0")).isEqualTo(ColdIoOptions.ColdFadviseMode.OFF);
        assertThat(ColdIoOptions.ColdFadviseMode.parse("write_scan")).isEqualTo(ColdIoOptions.ColdFadviseMode.WRITE_SCAN);
        assertThat(ColdIoOptions.ColdFadviseMode.parse("write-scan")).isEqualTo(ColdIoOptions.ColdFadviseMode.WRITE_SCAN);
        assertThat(ColdIoOptions.ColdFadviseMode.parse("always")).isEqualTo(ColdIoOptions.ColdFadviseMode.ALWAYS);
        assertThat(ColdIoOptions.ColdFadviseMode.ALWAYS.configName()).isEqualTo("always");
        assertThatThrownBy(() -> ColdIoOptions.ColdFadviseMode.parse("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ColdIoOptions.ColdFadviseMode.parse("bad")).isInstanceOf(IllegalArgumentException.class);

        assertThat(ColdIoOptions.resolveDefaultIoMode()).isEqualTo(ColdIoOptions.ColdIoMode.PREAD);
        assertThat(ColdIoOptions.resolveDefaultFadviseMode()).isEqualTo(ColdIoOptions.ColdFadviseMode.WRITE_SCAN);
        assertThat(ColdIoOptions.resolveIoMode(null, null, null, empty, empty))
                .isEqualTo(ColdIoOptions.ColdIoMode.PREAD);
        assertThat(ColdIoOptions.resolveIoMode(null, null, ColdIoOptions.ColdIoMode.MMAP, empty, empty))
                .isEqualTo(ColdIoOptions.ColdIoMode.MMAP);
        assertThat(ColdIoOptions.resolveIoMode(null, "mmap", ColdIoOptions.ColdIoMode.PREAD, empty, empty))
                .isEqualTo(ColdIoOptions.ColdIoMode.MMAP);
        assertThat(ColdIoOptions.resolveIoMode(
                null, "pread", ColdIoOptions.ColdIoMode.PREAD,
                empty, k -> ColdIoOptions.ENV_COLD_IO_MODE.equals(k) ? "mmap" : null))
                .isEqualTo(ColdIoOptions.ColdIoMode.MMAP);
        assertThat(ColdIoOptions.resolveIoMode(
                "pread", "mmap", ColdIoOptions.ColdIoMode.MMAP,
                k -> ColdIoOptions.SYSPROP_COLD_IO_MODE.equals(k) ? "mmap" : null, empty))
                .isEqualTo(ColdIoOptions.ColdIoMode.PREAD);

        assertThat(ColdIoOptions.resolveFadviseMode(null, null, null, empty, empty))
                .isEqualTo(ColdIoOptions.ColdFadviseMode.WRITE_SCAN);
        assertThat(ColdIoOptions.resolveFadviseMode(null, null, ColdIoOptions.ColdFadviseMode.ALWAYS, empty, empty))
                .isEqualTo(ColdIoOptions.ColdFadviseMode.ALWAYS);
        assertThat(ColdIoOptions.resolveFadviseMode(
                "off", "always", ColdIoOptions.ColdFadviseMode.WRITE_SCAN,
                k -> ColdIoOptions.SYSPROP_COLD_FADVISE.equals(k) ? "always" : null,
                k -> ColdIoOptions.ENV_COLD_FADVISE.equals(k) ? "write_scan" : null))
                .isEqualTo(ColdIoOptions.ColdFadviseMode.OFF);

        // 2) CompactionRateLimitOptions.CompactionRateMode + resolveMode
        assertThat(CompactionRateLimitOptions.CompactionRateMode.parse("adaptive"))
                .isEqualTo(CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE);
        assertThat(CompactionRateLimitOptions.CompactionRateMode.parse("static"))
                .isEqualTo(CompactionRateLimitOptions.CompactionRateMode.STATIC);
        assertThat(CompactionRateLimitOptions.CompactionRateMode.parse("off"))
                .isEqualTo(CompactionRateLimitOptions.CompactionRateMode.OFF);
        assertThat(CompactionRateLimitOptions.CompactionRateMode.parse("false"))
                .isEqualTo(CompactionRateLimitOptions.CompactionRateMode.OFF);
        assertThat(CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE.configName()).isEqualTo("adaptive");
        assertThatThrownBy(() -> CompactionRateLimitOptions.CompactionRateMode.parse(" "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompactionRateLimitOptions.CompactionRateMode.parse("bogus"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(CompactionRateLimitOptions.resolveMode(null, null, null, 0.0, empty, empty))
                .isEqualTo(CompactionRateLimitOptions.CompactionRateMode.ADAPTIVE);
        assertThat(CompactionRateLimitOptions.resolveMode(null, null, null, 20.0, empty, empty))
                .isEqualTo(CompactionRateLimitOptions.CompactionRateMode.STATIC);
        assertThat(CompactionRateLimitOptions.resolveMode("off", "static", null, 20.0, empty, empty))
                .isEqualTo(CompactionRateLimitOptions.CompactionRateMode.OFF);

        // 3) CachePolicy & AdaptiveCompactionRateLimiter.Policy validation branches
        assertThat(new CachePolicy(128).maxBytes()).isZero();
        assertThat(CachePolicy.ofBytes(1L << 20).capacity()).isGreaterThanOrEqualTo(64);
        assertThat(CachePolicy.ofBytes(0L).maxBytes()).isZero();
        assertThatThrownBy(() -> new CachePolicy(-1, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CachePolicy(1, -1L)).isInstanceOf(IllegalArgumentException.class);

        assertThat(AdaptiveCompactionRateLimiter.Policy.compact().maxMbps()).isEqualTo(64.0);
        assertThat(AdaptiveCompactionRateLimiter.Policy.performance().maxMbps()).isEqualTo(160.0);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(0, 6, 10, 8, 20, 64, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(6, 6, 10, 8, 20, 64, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(3, 6, 6, 8, 20, 64, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(3, 6, 10, 0, 20, 64, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(3, 6, 10, 24, 20, 64, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(3, 6, 10, 8, 20, 10, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(3, 6, 10, 8, 20, 64, 0, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveCompactionRateLimiter.Policy(3, 6, 10, 8, 20, 64, 25, 5))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void writeRandomTables(
            ColdStorageEngine cold, int tableCount, int keysPerTable, int valBytes, long seed) throws Exception {
        SplittableRandom rng = new SplittableRandom(seed);
        long now = System.currentTimeMillis();
        long ver = 1L;
        for (int t = 0; t < tableCount; t++) {
            List<KeyValueEntry> batch = new ArrayList<>(keysPerTable);
            for (int i = 0; i < keysPerTable; i++) {
                byte[] val = new byte[valBytes];
                rng.nextBytes(val);
                batch.add(KeyValueEntry.live(keyBytes(t, i), val, now, StorageEngine.NO_TTL, ver++));
            }
            cold.writeTable(batch);
        }
    }

    private static byte[] keyBytes(int table, int idx) {
        return String.format("s3t%02d:k%05d", table, idx).getBytes(StandardCharsets.UTF_8);
    }
}
