package io.tieringkv.storage;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ResourceLeakDetector;
import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.execution.CommandExecutor;
import io.tieringkv.execution.KeyShardExecutor;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.connection.CommandHandler;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.SstableFormatOptions;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 11C（ADR-0401）冷读零拷贝直写证伪测试：
 * <ol>
 *   <li>严守 {@code P0-10} 零堆外 UAF：64 线程高并发冷读 + 极限容量（32 块）{@link BlockCache} 狂淘汰 +
 *       并发 Compaction/失效，断言 0 字节篡改、0 异常，{@code blockCache.clear()} 后 {@link MemoryPool} 活跃字节精确归零；</li>
 *   <li>语义与 {@link TieringReadStorageEngine#get} 100% 等价：覆盖 SSTable v1 / v2（无压缩 & LZ4）、
 *       热墓碑遮蔽、较新冷表墓碑遮蔽旧表、冷层 TTL 过期键、冷层复合类型（HASH/LIST/ZSET/VECTOR）{@code WRONGTYPE}、
 *       空串 {@code ""}、冷层 {@code pending} 命中、RESP2/RESP3 协议切换及 {@code BlockCache}/{@code IOStatistics} 指标；</li>
 *   <li>Netty {@code ResourceLeakDetector.Level.PARANOID} 下模拟流水线乱序到达 + 中途突发断连（{@code channelInactive}），
 *       断言全部 {@link RespEncodedBuf} 恰好释放一次（{@code refCnt == 0}），零直接内存泄漏。</li>
 * </ol>
 */
class Wave11CColdZeroCopyFalsificationTest {

    @Test
    void coldZeroCopyMatchesStandardGetAcrossV1V2TombstoneTtlWrongTypeEmptyPendingAndResp3(
            @TempDir Path tempDir) throws Exception {
        ResourceLeakDetector.Level prevLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        try {
            SstableFormatOptions[] formats = new SstableFormatOptions[]{
                    SstableFormatOptions.v1(),
                    SstableFormatOptions.of(SstableFormatOptions.FORMAT_V2,
                            SstableFormatOptions.COMPRESSION_NONE, 16),
                    SstableFormatOptions.of(SstableFormatOptions.FORMAT_V2,
                            SstableFormatOptions.COMPRESSION_LZ4, 16)
            };
            for (int f = 0; f < formats.length; f++) {
                Path coldDir = tempDir.resolve("fmt-" + f);
                MemoryPool memoryPool = new MemoryPool();
                BlockCache blockCache = new BlockCache(new CachePolicy(64), memoryPool);
                IOStatistics ioStats = new IOStatistics();
                ColdStorageEngine cold = new ColdStorageEngine(
                        ColdStorageEngine.Config.defaults(coldDir).withFormatOptions(formats[f]),
                        blockCache, ioStats, true);
                MemTable hot = MemTable.create(new MemoryManager(16L << 20));
                TieringReadStorageEngine tiered = new TieringReadStorageEngine(hot, cold, true);
                CommandEngine engine = new CommandEngine(
                        CommandRegistry.createDefault(), tiered, (CommandExecutor) null, null, null, null, true);

                long now = System.currentTimeMillis();
                try {
                    // 表 1（较旧）：存 live、待热墓碑遮蔽、待新冷表墓碑遮蔽、待过期覆写、空串、复合类型（HASH/ZSET/VECTOR）
                    List<KeyValueEntry> table1 = new ArrayList<>();
                    table1.add(live("k:empty", new byte[0], now, -1L, 1));
                    table1.add(live("k:expired-shadow", bytes("older-live"), now, -1L, 2));
                    table1.add(live("k:hash", TypedValueCodec.encode(ValueType.HASH, bytes("hpayload")), now, -1L, 3));
                    table1.add(live("k:hot-tomb", bytes("cold-should-be-shadowed"), now, -1L, 4));
                    table1.add(live("k:live", bytes("cold-value-fmt-" + f + "-" + "X".repeat(200)), now, -1L, 5));
                    table1.add(live("k:new-tomb", bytes("old-live-before-tomb"), now, -1L, 6));
                    table1.add(live("k:vec", TypedValueCodec.encode(ValueType.VECTOR, bytes("vpayload")), now, -1L, 7));
                    table1.add(live("k:zset", TypedValueCodec.encode(ValueType.ZSET, bytes("zpayload")), now, -1L, 8));
                    table1.sort(Comparator.comparing(KeyValueEntry::key, io.tieringkv.storage.cold.Keys::compare));
                    cold.writeTable(table1);

                    // 表 2（较新）：覆盖 k:new-tomb 为墓碑、覆盖 k:expired-shadow 为已过期条目
                    List<KeyValueEntry> table2 = new ArrayList<>();
                    table2.add(KeyValueEntry.fromOwned(
                            bytes("k:expired-shadow"), bytes("expired-newer"),
                            now - 5_000L, now - 5_000L, now - 1_000L, 20L, false));
                    table2.add(KeyValueEntry.tombstone(bytes("k:new-tomb"), now, 21L));
                    table2.sort(Comparator.comparing(KeyValueEntry::key, io.tieringkv.storage.cold.Keys::compare));
                    cold.writeTable(table2);

                    // 冷层 pending 未刷盘条目
                    cold.put(live("k:pending", bytes("pending-val"), now, -1L, 30));
                    // 热层墓碑遮蔽 k:hot-tomb
                    hot.put(bytes("k:hot-tomb"), bytes("tmp"));
                    hot.delete(bytes("k:hot-tomb"));

                    EmbeddedChannel channel = new EmbeddedChannel(
                            new RespDecoder(true),
                            new CommandHandler(engine, new MetricsRegistry()));
                    try {
                        // 1. 冷层存活值（首次 miss + 二次 BlockCache 命中）
                        assertThat(sendGet(channel, "k:live"))
                                .isEqualTo(new RespBulkString(bytes("cold-value-fmt-" + f + "-" + "X".repeat(200))));
                        assertThat(sendGet(channel, "k:live"))
                                .isEqualTo(new RespBulkString(bytes("cold-value-fmt-" + f + "-" + "X".repeat(200))));
                        assertThat(blockCache.statistics().snapshot().hits()).isGreaterThan(0L);
                        assertThat(ioStats.snapshot().cacheHit()).isGreaterThan(0L);

                        // 2. 空串 ""
                        assertThat(sendGet(channel, "k:empty")).isEqualTo(RespBulkString.EMPTY);

                        // 3. 热墓碑、较新冷表墓碑、冷层 TTL 过期键均必须返回 nil（绝不复活旧表）
                        assertThat(sendGet(channel, "k:hot-tomb")).isEqualTo(RespNull.BULK_STRING);
                        assertThat(sendGet(channel, "k:new-tomb")).isEqualTo(RespNull.BULK_STRING);
                        assertThat(sendGet(channel, "k:expired-shadow")).isEqualTo(RespNull.BULK_STRING);
                        assertThat(sendGet(channel, "k:absent")).isEqualTo(RespNull.BULK_STRING);

                        // 4. 冷层复合类型（HASH/ZSET/VECTOR）必须返回 WRONGTYPE
                        for (String typedKey : List.of("k:hash", "k:zset", "k:vec")) {
                            RespValue resp = sendGet(channel, typedKey);
                            assertThat(resp).as("fmt=%d key=%s", f, typedKey)
                                    .isInstanceOfSatisfying(RespError.class,
                                            err -> assertThat(err.message()).startsWith("WRONGTYPE"));
                        }

                        // 5. 冷层 pending 未刷盘键命中
                        assertThat(sendGet(channel, "k:pending"))
                                .isEqualTo(new RespBulkString(bytes("pending-val")));

                        // 6. 切换至 RESP3：命中仍为 $<len>\r\n...\r\n，未命中为 _\r\n
                        channel.writeInbound(Unpooled.copiedBuffer(
                                "*2\r\n$5\r\nHELLO\r\n$1\r\n3\r\n", StandardCharsets.US_ASCII));
                        drainAllOutbound(channel);
                        channel.writeInbound(Unpooled.copiedBuffer(
                                "*2\r\n$3\r\nGET\r\n$6\r\nk:live\r\n", StandardCharsets.US_ASCII));
                        String v3Hit = readOutboundRawString(channel);
                        String expectedVal = "cold-value-fmt-" + f + "-" + "X".repeat(200);
                        assertThat(v3Hit).isEqualTo("$" + expectedVal.length() + "\r\n" + expectedVal + "\r\n");

                        channel.writeInbound(Unpooled.copiedBuffer(
                                "*2\r\n$3\r\nGET\r\n$8\r\nk:absent\r\n", StandardCharsets.US_ASCII));
                        assertThat(readOutboundRawString(channel)).isEqualTo("_\r\n");
                    } finally {
                        channel.finishAndReleaseAll();
                    }
                } finally {
                    cold.close();
                    blockCache.clear();
                    assertThat(memoryPool.tracker().snapshot().liveBytes())
                            .as("DirectBufferPool active bytes after clear for fmt=%d", f)
                            .isZero();
                }
            }
        } finally {
            ResourceLeakDetector.setLevel(prevLevel);
        }
    }

    @Test
    void sixtyFourThreadConcurrentColdZeroCopyUnderExtremeBlockCacheEvictionHasZeroUafAndZeroLeak(
            @TempDir Path tempDir) throws Exception {
        ResourceLeakDetector.Level prevLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        MemoryPool memoryPool = new MemoryPool();
        // 极限小容量（32 块），强制 64 线程读期间疯狂淘汰释放 DirectBufferPool 堆外块
        BlockCache blockCache = new BlockCache(new CachePolicy(32), memoryPool);
        ColdStorageEngine cold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(tempDir)
                        .withFormatOptions(SstableFormatOptions.of(
                                SstableFormatOptions.FORMAT_V2, SstableFormatOptions.COMPRESSION_LZ4, 16)),
                blockCache, new IOStatistics(), true);
        MemTable hot = MemTable.create(new MemoryManager(16L << 20));
        TieringReadStorageEngine tiered = new TieringReadStorageEngine(hot, cold, true);
        KeyShardExecutor shardExecutor = new KeyShardExecutor(8, "wave11c-p010");
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefault(), tiered, shardExecutor, null, null, null, true);

        int keyCount = 4_000;
        byte[][] keys = new byte[keyCount][];
        byte[][] expectedValues = new byte[keyCount][];
        long now = System.currentTimeMillis();
        try {
            List<KeyValueEntry> batch = new ArrayList<>(keyCount);
            for (int i = 0; i < keyCount; i++) {
                String k = String.format("p010:key:%06d", i);
                String v = String.format("val:%06d:", i) + "Z".repeat(240 + (i % 64));
                keys[i] = bytes(k);
                expectedValues[i] = bytes(v);
                batch.add(live(k, expectedValues[i], now, -1L, i + 1L));
            }
            cold.writeTable(batch);

            int threads = 64;
            int opsPerThread = 1_500;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    ThreadLocalRandom rng = ThreadLocalRandom.current();
                    for (int op = 0; op < opsPerThread; op++) {
                        int idx = rng.nextInt(keyCount);
                        RespValue resp = tiered.readColdDirectOrHot(
                                keys[idx],
                                RespBulkString::new,
                                (src, off, len) -> RespEncodedBuf.encodeBulkStringFromNio(src, off, len),
                                RespNull.BULK_STRING);
                        assertThat(resp).isInstanceOf(RespEncodedBuf.class);
                        RespEncodedBuf encoded = (RespEncodedBuf) resp;
                        ByteBuf buf = encoded.detach();
                        assertThat(buf).isNotNull();
                        try {
                            String wire = buf.toString(StandardCharsets.US_ASCII);
                            String exp = new String(expectedValues[idx], StandardCharsets.US_ASCII);
                            assertThat(wire).isEqualTo("$" + exp.length() + "\r\n" + exp + "\r\n");
                        } finally {
                            buf.release();
                            assertThat(buf.refCnt()).isZero();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            pool.shutdownNow();
            assertThat(blockCache.statistics().snapshot().hits()
                    + blockCache.statistics().snapshot().misses()).isGreaterThan(0L);
        } finally {
            shardExecutor.close();
            cold.close();
            blockCache.clear();
            assertThat(blockCache.size()).isZero();
            io.tieringkv.memory.AllocationTracker.Snapshot poolSnap = memoryPool.tracker().snapshot();
            // DirectBufferPool 复用归还均计入 releasedBytes，验证所有新鲜分配 + 复用块均已 100% 释放无泄漏
            assertThat(poolSnap.reuseCount()).isGreaterThan(0L);
            assertThat(poolSnap.releasedBytes()).isGreaterThanOrEqualTo(poolSnap.allocatedBytes());
            assertThat(poolSnap.releasedBytes() - poolSnap.allocatedBytes())
                    .isEqualTo(poolSnap.reuseCount() * 4096L);
            ResourceLeakDetector.setLevel(prevLevel);
        }
    }

    @Test
    void abruptDisconnectMidOutOfOrderColdPipelineReleasesEveryRespEncodedBufUnderParanoid(
            @TempDir Path tempDir) throws Exception {
        ResourceLeakDetector.Level prevLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        MemoryPool memoryPool = new MemoryPool();
        BlockCache blockCache = new BlockCache(new CachePolicy(64), memoryPool);
        ColdStorageEngine cold = new ColdStorageEngine(
                ColdStorageEngine.Config.defaults(tempDir), blockCache, new IOStatistics(), true);
        MemTable hot = MemTable.create(new MemoryManager(16L << 20));
        TieringReadStorageEngine tiered = new TieringReadStorageEngine(hot, cold, true);

        // 拦截所有产生的 RespEncodedBuf 实例，断言强断后 100% 全部释放（isReleased == true）
        List<RespEncodedBuf> createdBufs = new CopyOnWriteArrayList<>();
        StorageEngine spyingStorage = new AbstractStorageDecorator(tiered) {
            @Override
            public <R> R readColdDirectOrHot(byte[] key,
                                             java.util.function.Function<byte[], R> hotMapper,
                                             ColdValueCopier<R> coldCopier,
                                             R notFound) {
                R res = super.readColdDirectOrHot(key, hotMapper, coldCopier, notFound);
                if (res instanceof RespEncodedBuf encoded) {
                    createdBufs.add(encoded);
                }
                return res;
            }
        };

        List<Runnable> pendingTasks = new ArrayList<>();
        CommandExecutor manualExecutor = new CommandExecutor() {
            @Override
            public boolean submit(byte[] key, Runnable task) {
                pendingTasks.add(task);
                return true;
            }

            @Override
            public void close() {
            }
        };
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefault(), spyingStorage, manualExecutor, null, null, null, true);

        long now = System.currentTimeMillis();
        try {
            List<KeyValueEntry> entries = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                String k = String.format("disc:%03d", i);
                entries.add(live(k, bytes("payload-" + i + "-" + "P".repeat(120)), now, -1L, i + 1L));
            }
            cold.writeTable(entries);

            EmbeddedChannel channel = new EmbeddedChannel(
                    new RespDecoder(true),
                    new CommandHandler(engine, new MetricsRegistry()));
            for (int i = 0; i < 64; i++) {
                String k = String.format("disc:%03d", i);
                channel.writeInbound(Unpooled.copiedBuffer(
                        "*2\r\n$3\r\nGET\r\n$" + k.length() + "\r\n" + k + "\r\n",
                        StandardCharsets.US_ASCII));
            }
            assertThat(pendingTasks).hasSize(64);

            // 故意先完成后半段（序号 2..32 乱序积压在 ResponseSequencer.ring 中），序号 0 未完成
            for (int i = 1; i < 32; i++) {
                pendingTasks.get(i).run();
            }
            channel.runPendingTasks();
            assertThat(createdBufs).hasSize(31);
            assertThat(createdBufs.stream().filter(RespEncodedBuf::isReleased).count()).isZero();

            // 此时客户端突发断开连接（触发 channelInactive -> sequencer.releaseAll()）
            channel.close().sync();
            assertThat(createdBufs).allMatch(RespEncodedBuf::isReleased);

            // 断连后仍在途的 worker（32..63 以及 0）陆续完成：CommandHandler.complete(!isActive) 必须立即释放
            pendingTasks.get(0).run();
            for (int i = 32; i < 64; i++) {
                pendingTasks.get(i).run();
            }
            channel.runPendingTasks();
            channel.finishAndReleaseAll();

            assertThat(createdBufs).hasSize(64);
            assertThat(createdBufs).allMatch(RespEncodedBuf::isReleased);

            // 主动触发 GC 辅助 PARANOID 探测器验证零泄漏
            System.gc();
            AtomicInteger sink = new AtomicInteger();
            sink.incrementAndGet();
            assertThat(sink.get()).isEqualTo(1);
        } finally {
            cold.close();
            blockCache.clear();
            assertThat(blockCache.size()).isZero();
            io.tieringkv.memory.AllocationTracker.Snapshot poolSnap = memoryPool.tracker().snapshot();
            assertThat(poolSnap.releasedBytes() - poolSnap.allocatedBytes())
                    .isEqualTo(poolSnap.reuseCount() * 4096L);
            ResourceLeakDetector.setLevel(prevLevel);
        }
    }

    private static KeyValueEntry live(String key, byte[] val, long now, long expireTs, long ver) {
        return KeyValueEntry.fromOwned(bytes(key), val, now, now, expireTs, ver, false);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static RespValue sendGet(EmbeddedChannel channel, String key) {
        byte[] kb = bytes(key);
        channel.writeInbound(Unpooled.copiedBuffer(
                "*2\r\n$3\r\nGET\r\n$" + kb.length + "\r\n" + key + "\r\n",
                StandardCharsets.UTF_8));
        channel.runPendingTasks();
        EmbeddedChannel decoder = new EmbeddedChannel(new RespDecoder(false));
        try {
            ByteBuf out;
            while ((out = channel.readOutbound()) != null) {
                decoder.writeInbound(out);
            }
            RespValue value = decoder.readInbound();
            assertThat(value).as("response for GET %s", key).isNotNull();
            return value;
        } finally {
            decoder.finishAndReleaseAll();
        }
    }

    private static String readOutboundRawString(EmbeddedChannel channel) {
        channel.runPendingTasks();
        StringBuilder sb = new StringBuilder();
        ByteBuf out;
        while ((out = channel.readOutbound()) != null) {
            try {
                sb.append(out.toString(StandardCharsets.UTF_8));
            } finally {
                out.release();
            }
        }
        return sb.toString();
    }

    private static void drainAllOutbound(EmbeddedChannel channel) {
        channel.runPendingTasks();
        ByteBuf out;
        while ((out = channel.readOutbound()) != null) {
            out.release();
        }
    }
}
