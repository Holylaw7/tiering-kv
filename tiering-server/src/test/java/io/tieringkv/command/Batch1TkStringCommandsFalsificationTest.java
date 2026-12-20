package io.tieringkv.command;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.memory.MemoryPool;
import io.tieringkv.protocol.FastRespCommand;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.VectorIndexSyncStorageEngine;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.FlushManager;
import io.tieringkv.storage.io.IOStatistics;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.tiering.TieringReadStorageEngine;
import io.tieringkv.storage.wal.WALConfig;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALStorageEngine;
import io.tieringkv.vector.indexfile.VectorIndexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0403 Step 3 B1-P0-4 命令层证伪测试（含 Tech Lead Redline 1 偏移/位索引对齐）：
 * <ul>
 *   <li>任意以 {@code TK\x00..TK\x08} 开头的用户字符串在热层与冷层（含 Wave 11C 零拷贝直写路径）
 *       均保持 {@code TYPE == string} 与逐字节无损往返；</li>
 *   <li>{@code SETRANGE} / {@code GETRANGE} / {@code STRLEN} / {@code APPEND} / {@code SETBIT} /
 *       {@code GETBIT} / {@code BITCOUNT} / {@code BITPOS} / {@code BITOP} 在 {@code TK\x01abc}
 *       上全部按逻辑偏移计算，绝不因 3 字节转义头产生偏移错位；</li>
 *   <li>{@code APPEND "TK" + "\x08bad"} 不得绕过转义污染向量命名空间；</li>
 *   <li>真实复合类型（HASH / VECTOR）语义保持 100% 不变。</li>
 * </ul>
 */
class Batch1TkStringCommandsFalsificationTest {

    @Test
    void b1_p0_4_allTkPrefixStringsRoundTripAcrossHotColdAndFastZeroCopy(@TempDir Path dir) throws Exception {
        VectorIndexStore vecStore = new VectorIndexStore(2);
        WALConfig walCfg = new WALConfig(dir.resolve("wal"), 4 * 1024 * 1024L, WALConfig.FsyncPolicy.NO, 1, WALConfig.IoMode.NIO, false);
        MemoryPool memoryPool = new MemoryPool();
        BlockCache blockCache = new BlockCache(new CachePolicy(64), memoryPool);
        try (MemTable mem = MemTable.create();
             WALManager wal = new WALManager(walCfg);
             ColdStorageEngine cold = new ColdStorageEngine(
                     ColdStorageEngine.Config.defaults(dir.resolve("cold")), blockCache, new IOStatistics(), true)) {
            WALStorageEngine walEngine = new WALStorageEngine(wal, mem);
            TieringReadStorageEngine tiering = new TieringReadStorageEngine(walEngine, cold, true);
            VectorIndexSyncStorageEngine synced = new VectorIndexSyncStorageEngine(tiering, vecStore);
            CommandEngine engine = new CommandEngine(
                    CommandRegistry.createDefaultWithVector(() -> "", Map.of(), vecStore), synced);

            for (int typeByte = 0; typeByte <= 9; typeByte++) {
                byte[] key = ("tk-key-" + typeByte).getBytes(StandardCharsets.UTF_8);
                byte[] payload = new byte[]{'T', 'K', (byte) typeByte, 'a', 'b', 'c', 'd'};

                RespValue setRes = engine.execute(new RespCommand("set", List.of(key, payload)));
                assertThat(setRes).isEqualTo(new RespSimpleString("OK"));

                RespValue typeRes = engine.execute(new RespCommand("type", List.of(key)));
                assertThat(typeRes).isEqualTo(new RespSimpleString("string"));

                RespValue getRes = engine.execute(new RespCommand("get", List.of(key)));
                assertThat(getRes).isInstanceOf(RespBulkString.class);
                assertThat(((RespBulkString) getRes).bytes()).isEqualTo(payload);

                RespValue lenRes = engine.execute(new RespCommand("strlen", List.of(key)));
                assertThat(lenRes).isEqualTo(new RespInteger(payload.length));

                RespValue mgetRes = engine.execute(new RespCommand("mget", List.of(key)));
                assertThat(mgetRes).isInstanceOf(RespArray.class);
                assertThat(((RespBulkString) ((RespArray) mgetRes).values().get(0)).bytes())
                        .isEqualTo(payload);
            }

            // 严禁把 TK\x08 字符串误注册进向量索引
            assertThat(vecStore.size()).isZero();
            assertThat(synced.rehydrateFromStorage()).isZero();

            // 刷入冷层，验证标准 GET + Wave 11C 零拷贝 RespEncodedBuf + InlineGetBridge 三路径全无损
            FlushManager.flush(mem, wal, cold);
            for (int typeByte = 0; typeByte <= 8; typeByte++) {
                byte[] key = ("tk-key-" + typeByte).getBytes(StandardCharsets.UTF_8);
                byte[] expected = new byte[]{'T', 'K', (byte) typeByte, 'a', 'b', 'c', 'd'};
                assertThat(mem.get(key)).isNull();

                // 路径 1：标准 GET
                RespValue stdGet = engine.execute(new RespCommand("get", List.of(key)));
                assertThat(stdGet).isInstanceOf(RespBulkString.class);
                assertThat(((RespBulkString) stdGet).bytes()).isEqualTo(expected);

                // 路径 2：Wave 11C executeFastAsync + allowDirectResponseBuf=true
                AtomicReference<RespValue> fastRef = new AtomicReference<>();
                engine.executeFastAsync(FastRespCommand.get(key), true, (val, err) -> {
                    assertThat(err).isNull();
                    fastRef.set(val);
                });
                RespValue fastVal = fastRef.get();
                assertThat(fastVal).isNotInstanceOf(RespError.class);
                if (fastVal instanceof RespEncodedBuf encodedBuf) {
                    io.netty.buffer.ByteBuf rawBuf = encodedBuf.detach();
                    assertThat(rawBuf).isNotNull();
                    try {
                        byte[] wire = new byte[rawBuf.readableBytes()];
                        rawBuf.getBytes(rawBuf.readerIndex(), wire);
                        assertThat(wire).isEqualTo(encodeBulkWire(expected));
                    } finally {
                        rawBuf.release();
                    }
                } else {
                    assertThat(((RespBulkString) fastVal).bytes()).isEqualTo(expected);
                }

                // 路径 3：Wave 11C InlineGetBridge (BlockCache 已热)
                CapturingSink sink = new CapturingSink();
                CommandEngine.InlineGetBridge bridge = new CommandEngine.InlineGetBridge(sink);
                boolean inlined = engine.tryExecuteFastGetInline(key, null, bridge);
                assertThat(inlined).isTrue();
                assertThat(sink.wrongType).isFalse();
                assertThat(sink.bytes).isEqualTo(expected);
            }

            // 验证 FastRespCommand SET / MSET + APPEND 拼接攻击 + GETSET / GETDEL
            byte[] fastKey = "fast-tk08".getBytes(StandardCharsets.UTF_8);
            byte[] tk08 = new byte[]{'T', 'K', 8, 'b', 'a', 'd'};
            engine.executeFastAsync(FastRespCommand.set(fastKey, tk08), false, (val, err) -> {
                assertThat(err).isNull();
                assertThat(val).isEqualTo(new RespSimpleString("OK"));
            });
            assertThat(engine.execute(new RespCommand("type", List.of(fastKey))))
                    .isEqualTo(new RespSimpleString("string"));
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(fastKey)))).bytes())
                    .isEqualTo(tk08);

            byte[] msetKey = "fast-mset-tk01".getBytes(StandardCharsets.UTF_8);
            byte[] tk01 = new byte[]{'T', 'K', 1, 'x'};
            engine.executeFastAsync(FastRespCommand.mset(new byte[][]{msetKey, tk01}), false, (val, err) -> {
                assertThat(err).isNull();
                assertThat(val).isEqualTo(new RespSimpleString("OK"));
            });
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(msetKey)))).bytes())
                    .isEqualTo(tk01);

            byte[] appendKey = "append-synth".getBytes(StandardCharsets.UTF_8);
            engine.execute(new RespCommand("set", List.of(appendKey, "TK".getBytes(StandardCharsets.UTF_8))));
            RespValue appendRes = engine.execute(new RespCommand("append",
                    List.of(appendKey, new byte[]{8, 'b', 'a', 'd'})));
            assertThat(appendRes).isEqualTo(new RespInteger(6));
            assertThat(engine.execute(new RespCommand("type", List.of(appendKey))))
                    .isEqualTo(new RespSimpleString("string"));
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(appendKey)))).bytes())
                    .isEqualTo(tk08);

            // GETSET & GETDEL 透明解码
            RespValue gsRes = engine.execute(new RespCommand("getset", List.of(appendKey, tk01)));
            assertThat(((RespBulkString) gsRes).bytes()).isEqualTo(tk08);
            RespValue gdRes = engine.execute(new RespCommand("getdel", List.of(appendKey)));
            assertThat(((RespBulkString) gdRes).bytes()).isEqualTo(tk01);
            assertThat(vecStore.size()).isZero();
        } finally {
            blockCache.clear();
        }
    }

    @Test
    void b1_p0_4_redline1_setrangeGetrangeStrlenAndBitOpsAlignLogicalOffsets() {
        try (MemTable mem = MemTable.create()) {
            CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);

            byte[] key = "tk01-offset".getBytes(StandardCharsets.UTF_8);
            byte[] initial = new byte[]{'T', 'K', 1, 'a', 'b', 'c'}; // 6 logical bytes

            assertThat(engine.execute(new RespCommand("set", List.of(key, initial))))
                    .isEqualTo(new RespSimpleString("OK"));

            // STRLEN = 6（绝非 9）
            assertThat(engine.execute(new RespCommand("strlen", List.of(key))))
                    .isEqualTo(new RespInteger(6));

            // GETRANGE 按逻辑偏移读取
            assertThat(((RespBulkString) engine.execute(new RespCommand("getrange",
                    List.of(key, b("0"), b("5"))))).bytes()).isEqualTo(initial);
            assertThat(((RespBulkString) engine.execute(new RespCommand("getrange",
                    List.of(key, b("3"), b("5"))))).bytes()).isEqualTo(b("abc"));
            assertThat(((RespBulkString) engine.execute(new RespCommand("getrange",
                    List.of(key, b("-3"), b("-1"))))).bytes()).isEqualTo(b("abc"));

            // SETRANGE 在逻辑偏移 3 覆盖 "XYZ" -> 返回 6，结果 "TK\x01XYZ"
            assertThat(engine.execute(new RespCommand("setrange",
                    List.of(key, b("3"), b("XYZ"))))).isEqualTo(new RespInteger(6));
            byte[] afterPatch = new byte[]{'T', 'K', 1, 'X', 'Y', 'Z'};
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(key)))).bytes())
                    .isEqualTo(afterPatch);
            assertThat(engine.execute(new RespCommand("strlen", List.of(key))))
                    .isEqualTo(new RespInteger(6));
            assertThat(((RespBulkString) engine.execute(new RespCommand("getrange",
                    List.of(key, b("0"), b("2"))))).bytes()).isEqualTo(new byte[]{'T', 'K', 1});

            // SETRANGE 覆盖前缀把 "TK" 改成 "AB" -> 解除转义，仍为 6 字节 "AB\x01XYZ"
            assertThat(engine.execute(new RespCommand("setrange",
                    List.of(key, b("0"), b("AB"))))).isEqualTo(new RespInteger(6));
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(key)))).bytes())
                    .isEqualTo(new byte[]{'A', 'B', 1, 'X', 'Y', 'Z'});
            assertThat(engine.execute(new RespCommand("strlen", List.of(key))))
                    .isEqualTo(new RespInteger(6));

            // SETRANGE 把普通串前缀改成 "TK\x08" -> 自动转义不污染类型
            byte[] plainKey = "plain-to-tk08".getBytes(StandardCharsets.UTF_8);
            engine.execute(new RespCommand("set", List.of(plainKey, b("abcdef"))));
            assertThat(engine.execute(new RespCommand("setrange",
                    List.of(plainKey, b("0"), new byte[]{'T', 'K', 8})))).isEqualTo(new RespInteger(6));
            assertThat(engine.execute(new RespCommand("type", List.of(plainKey))))
                    .isEqualTo(new RespSimpleString("string"));
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(plainKey)))).bytes())
                    .isEqualTo(new byte[]{'T', 'K', 8, 'd', 'e', 'f'});

            // BIT 命令族在 TK\x01abc 上的逻辑位对齐
            byte[] bitKey = "tk01-bit".getBytes(StandardCharsets.UTF_8);
            engine.execute(new RespCommand("set", List.of(bitKey, initial)));
            // 字节 2 为 0x01 -> 第 23 位为 1，第 22 位为 0
            assertThat(engine.execute(new RespCommand("getbit", List.of(bitKey, b("23")))))
                    .isEqualTo(new RespInteger(1));
            assertThat(engine.execute(new RespCommand("getbit", List.of(bitKey, b("22")))))
                    .isEqualTo(new RespInteger(0));
            int expectedBits = bitCount(initial);
            assertThat(engine.execute(new RespCommand("bitcount", List.of(bitKey))))
                    .isEqualTo(new RespInteger(expectedBits));
            assertThat(engine.execute(new RespCommand("bitcount", List.of(bitKey, b("3"), b("5")))))
                    .isEqualTo(new RespInteger(bitCount(b("abc"))));
            assertThat(engine.execute(new RespCommand("bitpos", List.of(bitKey, b("1"), b("2"), b("2")))))
                    .isEqualTo(new RespInteger(23));

            // SETBIT 修改第 23 位为 0 -> 字节 2 从 0x01 变为 0x00（合法 TK\x00abc）
            assertThat(engine.execute(new RespCommand("setbit", List.of(bitKey, b("23"), b("0")))))
                    .isEqualTo(new RespInteger(1));
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(bitKey)))).bytes())
                    .isEqualTo(new byte[]{'T', 'K', 0, 'a', 'b', 'c'});

            // BITOP OR 生成 TK\x01abc -> 必须转义并保持 TYPE == string、长度 6
            byte[] dstKey = "tk01-bitop-dst".getBytes(StandardCharsets.UTF_8);
            engine.execute(new RespCommand("set", List.of(bitKey, initial)));
            assertThat(engine.execute(new RespCommand("bitop", List.of(b("OR"), dstKey, bitKey, bitKey))))
                    .isEqualTo(new RespInteger(6));
            assertThat(engine.execute(new RespCommand("type", List.of(dstKey))))
                    .isEqualTo(new RespSimpleString("string"));
            assertThat(((RespBulkString) engine.execute(new RespCommand("get", List.of(dstKey)))).bytes())
                    .isEqualTo(initial);
        }
    }

    @Test
    void b1_p0_4_realCompositeHashAndVectorRemainIntact() {
        try (MemTable mem = MemTable.create()) {
            VectorIndexStore vecStore = new VectorIndexStore(2);
            VectorIndexSyncStorageEngine synced = new VectorIndexSyncStorageEngine(mem, vecStore);
            CommandEngine engine = new CommandEngine(
                    CommandRegistry.createDefaultWithVector(() -> "", Map.of(), vecStore), synced);

            byte[] hashKey = b("real-hash");
            byte[] tk08Val = new byte[]{'T', 'K', 8, 'x'};
            assertThat(engine.execute(new RespCommand("hset", List.of(hashKey, b("f1"), tk08Val))))
                    .isEqualTo(new RespInteger(1));
            assertThat(engine.execute(new RespCommand("type", List.of(hashKey))))
                    .isEqualTo(new RespSimpleString("hash"));
            assertThat(engine.execute(new RespCommand("get", List.of(hashKey))))
                    .isInstanceOf(RespError.class);
            assertThat(((RespBulkString) engine.execute(new RespCommand("hget", List.of(hashKey, b("f1"))))).bytes())
                    .isEqualTo(tk08Val);

            byte[] vecKey = b("real-vec");
            assertThat(engine.execute(new RespCommand("vector.set", List.of(vecKey, b("2"), b("1.0"), b("2.0")))))
                    .isEqualTo(new RespSimpleString("OK"));
            assertThat(engine.execute(new RespCommand("type", List.of(vecKey))))
                    .isEqualTo(new RespSimpleString("vector"));
            assertThat(engine.execute(new RespCommand("get", List.of(vecKey))))
                    .isInstanceOf(RespError.class);
            assertThat(vecStore.size()).isEqualTo(1);
        }
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static int bitCount(byte[] bytes) {
        int total = 0;
        for (byte item : bytes) {
            total += Integer.bitCount(item & 0xff);
        }
        return total;
    }

    private static byte[] encodeBulkWire(byte[] payload) {
        byte[] header = ("$" + payload.length + "\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[header.length + payload.length + 2];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(payload, 0, out, header.length, payload.length);
        out[out.length - 2] = '\r';
        out[out.length - 1] = '\n';
        return out;
    }

    private static final class CapturingSink implements CommandEngine.InlineGetSink {
        byte[] bytes;
        boolean wrongType;

        @Override
        public void writeStringBytes(byte[] value) {
            this.bytes = Arrays.copyOf(value, value.length);
        }

        @Override
        public void writeStringFromNio(ByteBuffer src, int offset, int length) {
            this.bytes = new byte[length];
            src.get(offset, this.bytes, 0, length);
        }

        @Override
        public void writeEmptyString() {
            this.bytes = new byte[0];
        }

        @Override
        public void writeNullBulk() {
            this.bytes = null;
        }

        @Override
        public void writeWrongType() {
            this.wrongType = true;
        }

        @Override
        public void writeError(String message) {
            throw new AssertionError("unexpected error: " + message);
        }
    }
}
