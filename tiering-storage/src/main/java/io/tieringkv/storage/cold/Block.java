package io.tieringkv.storage.cold;

import io.tieringkv.storage.ColdValueCopier;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.wal.ChecksumValidator;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * SSTable 数据块（ADR-0018 Block v1 + ADR-0397 Wave 10D Block v2）：
 * <ul>
 *   <li><b>v1（100% 向前兼容）</b>：{@code [MAGIC "TKDB" 4B][VER=1 1B][ENTRY_COUNT 4B][CRC32C 8B] + 条目}；</li>
 *   <li><b>v2（B3 压缩与块内二分）</b>：{@code [MAGIC 4B][VER=2 1B][ENTRY_COUNT 4B][CRC32C 8B]
 *       [COMPRESSION 1B][RESTART_INTERVAL 1B][UNCOMPRESSED_LEN 4B] + Payload}；
 *       Payload 支持纯 Java LZ4 压缩（不可压缩自动零膨胀退回 {@code NONE}），解压后 Body 采用前缀差分键编码、
 *       紧凑 ZigZag 变长元数据与尾部 Restart 数组，支持零堆分配 O(log R) Restart 二分 + LCP 跳过查找。</li>
 * </ul>
 */
public final class Block {

    public static final int MAGIC = 0x544B4442; // "TKDB"
    public static final byte VERSION = 1;
    public static final byte VERSION_V2 = 2;
    public static final int HEADER_SIZE = 17;
    public static final int HEADER_SIZE_V2 = 23;
    public static final int MAX_UNCOMPRESSED_BLOCK_BYTES = 64 << 20; // 64 MiB 解压炸弹防护上限

    private static final int ENTRY_FIXED_META_BYTES = 32; // v1: create + update + expire + version
    private static final int V2_CRC_OFFSET = 9;
    private static final int V2_CRC_PAYLOAD_OFFSET = 17;
    private static final int FLAG_DELETED = 0x01;
    private static final int FLAG_HAS_EXPIRE = 0x02;
    private static final int FLAG_SAME_CREATE_UPDATE = 0x04;
    private static final int FLAGS_VALID_MASK = FLAG_DELETED | FLAG_HAS_EXPIRE | FLAG_SAME_CREATE_UPDATE;
    private static final VarHandle LONG_BE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    private Block() {
    }

    // ==================== Block v1 编码（100% 兼容存量格式） ====================

    public static byte[] encode(List<KeyValueEntry> entries) {
        int size = HEADER_SIZE;
        for (KeyValueEntry entry : entries) {
            size += 1 + 4 + 4 + ENTRY_FIXED_META_BYTES + entry.key().length
                    + (entry.value() == null ? 0 : entry.value().length);
        }
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(MAGIC);
        buffer.put(VERSION);
        buffer.putInt(entries.size());
        buffer.putLong(0); // CRC 占位
        for (KeyValueEntry entry : entries) {
            buffer.put(entry.deleted() ? (byte) 2 : (byte) 1);
            buffer.putInt(entry.key().length);
            byte[] value = entry.value() == null ? new byte[0] : entry.value();
            buffer.putInt(value.length);
            buffer.putLong(entry.createTimestamp());
            buffer.putLong(entry.updateTimestamp());
            buffer.putLong(entry.expireTimestamp());
            buffer.putLong(entry.version());
            buffer.put(entry.key());
            buffer.put(value);
        }
        long crc = ChecksumValidator.crc32c(buffer.array(), HEADER_SIZE, size - HEADER_SIZE);
        buffer.putLong(9, crc);
        return buffer.array();
    }

    // ==================== Block v2 编码（前缀差分 + Restart + 纯 Java LZ4） ====================

    public static byte[] encodeV2(List<KeyValueEntry> entries) {
        return encodeV2(entries, SstableFormatOptions.COMPRESSION_LZ4,
                SstableFormatOptions.DEFAULT_RESTART_INTERVAL, null);
    }

    /** 可复用 LZ4 哈希表与压缩暂存缓冲的重载，供 SSTableWriter 消除不可压缩块上的临时数组分配。 */
    public static byte[] encodeV2(
            List<KeyValueEntry> entries,
            byte compression,
            int restartInterval,
            int[] lz4HashTable) {
        return encodeV2(entries, compression, restartInterval, lz4HashTable, null);
    }

    static byte[] encodeV2(
            List<KeyValueEntry> entries,
            byte compression,
            int restartInterval,
            int[] lz4HashTable,
            byte[] compressedScratch) {
        if (compression != SstableFormatOptions.COMPRESSION_NONE
                && compression != SstableFormatOptions.COMPRESSION_LZ4) {
            throw new IllegalArgumentException("unsupported compression: " + compression);
        }
        if (restartInterval < SstableFormatOptions.MIN_RESTART_INTERVAL
                || restartInterval > SstableFormatOptions.MAX_RESTART_INTERVAL) {
            throw new IllegalArgumentException("restartInterval must be in [1, 255], got: " + restartInterval);
        }
        int entryCount = entries.size();
        int numRestarts = entryCount == 0 ? 0 : (entryCount + restartInterval - 1) / restartInterval;
        int[] restartOffsets = new int[numRestarts];

        // 精确预计算未压缩 Body 字节数（零扩容拷贝）
        int entriesBytes = 0;
        byte[] prevKey = null;
        for (int i = 0; i < entryCount; i++) {
            KeyValueEntry entry = entries.get(i);
            boolean isRestart = (i % restartInterval == 0);
            int sharedLen = isRestart ? 0 : commonPrefixLength(prevKey, entry.key());
            entriesBytes += exactV2EntryBytes(entry, sharedLen);
            prevKey = entry.key();
        }
        int bodyLen = entriesBytes + numRestarts * Integer.BYTES + Integer.BYTES;

        byte[] uncompressed = new byte[HEADER_SIZE_V2 + bodyLen];
        int pos = HEADER_SIZE_V2;
        prevKey = null;
        int restartIdx = 0;
        for (int i = 0; i < entryCount; i++) {
            KeyValueEntry entry = entries.get(i);
            byte[] key = entry.key();
            boolean isRestart = (i % restartInterval == 0);
            int sharedLen;
            if (isRestart) {
                restartOffsets[restartIdx++] = pos - HEADER_SIZE_V2;
                sharedLen = 0;
            } else {
                sharedLen = commonPrefixLength(prevKey, key);
            }
            int unsharedLen = key.length - sharedLen;
            boolean deleted = entry.deleted();
            byte[] value = deleted || entry.value() == null ? null : entry.value();
            int valueLen = value == null ? 0 : value.length;

            pos = writeVarInt32(uncompressed, pos, sharedLen);
            pos = writeVarInt32(uncompressed, pos, unsharedLen);
            pos = writeVarInt32(uncompressed, pos, valueLen);
            if (unsharedLen > 0) {
                System.arraycopy(key, sharedLen, uncompressed, pos, unsharedLen);
                pos += unsharedLen;
            }

            long createTs = entry.createTimestamp();
            long updateTs = entry.updateTimestamp();
            long expireTs = entry.expireTimestamp();
            int flags = 0;
            if (deleted) {
                flags |= FLAG_DELETED;
            }
            if (expireTs != -1L) {
                flags |= FLAG_HAS_EXPIRE;
            }
            if (updateTs == createTs) {
                flags |= FLAG_SAME_CREATE_UPDATE;
            }
            uncompressed[pos++] = (byte) flags;
            pos = writeVarInt64(uncompressed, pos, zigZagEncode(createTs));
            if (updateTs != createTs) {
                pos = writeVarInt64(uncompressed, pos, zigZagEncode(updateTs - createTs));
            }
            if (expireTs != -1L) {
                pos = writeVarInt64(uncompressed, pos, zigZagEncode(expireTs));
            }
            pos = writeVarInt64(uncompressed, pos, zigZagEncode(entry.version()));
            if (valueLen > 0) {
                System.arraycopy(value, 0, uncompressed, pos, valueLen);
                pos += valueLen;
            }
            prevKey = key;
        }
        for (int r = 0; r < numRestarts; r++) {
            putIntBE(uncompressed, pos, restartOffsets[r]);
            pos += Integer.BYTES;
        }
        putIntBE(uncompressed, pos, numRestarts);

        // LZ4 自适应压缩：至少节省 max(16B, 6.25%) 才落压缩态，否则零拷贝退回 NONE
        if (compression == SstableFormatOptions.COMPRESSION_LZ4 && entryCount > 0) {
            int minSavings = Math.max(16, bodyLen >>> 4);
            int maxCompressedLen = bodyLen - minSavings;
            if (maxCompressedLen > 0) {
                int needed = HEADER_SIZE_V2 + maxCompressedLen;
                byte[] compressed = (compressedScratch != null && compressedScratch.length >= needed)
                        ? compressedScratch
                        : new byte[needed];
                int compLen = Lz4BlockCodec.compress(
                        uncompressed, HEADER_SIZE_V2, bodyLen,
                        compressed, HEADER_SIZE_V2, maxCompressedLen,
                        lz4HashTable);
                if (compLen > 0) {
                    byte[] out = Arrays.copyOf(compressed, HEADER_SIZE_V2 + compLen);
                    writeV2HeaderAndCrc(out, entryCount, SstableFormatOptions.COMPRESSION_LZ4,
                            restartInterval, bodyLen);
                    return out;
                }
            }
        }

        writeV2HeaderAndCrc(uncompressed, entryCount, SstableFormatOptions.COMPRESSION_NONE,
                restartInterval, bodyLen);
        return uncompressed;
    }

    /** 供 {@link SSTableWriter} 精确计算 Block v2 单条未压缩字节数，确保 4 KiB 块 100% 命中堆外 4K 桶。 */
    static int exactV2EntryBytes(KeyValueEntry entry, int sharedLen) {
        int unsharedLen = entry.key().length - sharedLen;
        int valueLen = entry.deleted() || entry.value() == null ? 0 : entry.value().length;
        long createTs = entry.createTimestamp();
        long updateTs = entry.updateTimestamp();
        long expireTs = entry.expireTimestamp();
        int size = varInt32Size(sharedLen)
                + varInt32Size(unsharedLen)
                + varInt32Size(valueLen)
                + unsharedLen
                + 1 // flags
                + varInt64Size(zigZagEncode(createTs))
                + varInt64Size(zigZagEncode(entry.version()))
                + valueLen;
        if (updateTs != createTs) {
            size += varInt64Size(zigZagEncode(updateTs - createTs));
        }
        if (expireTs != -1L) {
            size += varInt64Size(zigZagEncode(expireTs));
        }
        return size;
    }

    static int commonPrefixLength(byte[] a, byte[] b) {
        if (a == null || b == null) {
            return 0;
        }
        int mismatch = Arrays.mismatch(a, 0, a.length, b, 0, b.length);
        return mismatch < 0 ? a.length : mismatch;
    }

    private static void writeV2HeaderAndCrc(
            byte[] block, int entryCount, byte compression, int restartInterval, int uncompressedLen) {
        putIntBE(block, 0, MAGIC);
        block[4] = VERSION_V2;
        putIntBE(block, 5, entryCount);
        block[17] = compression;
        block[18] = (byte) restartInterval;
        putIntBE(block, 19, uncompressedLen);
        long crc = ChecksumValidator.crc32c(block, V2_CRC_PAYLOAD_OFFSET, block.length - V2_CRC_PAYLOAD_OFFSET);
        putLongBE(block, V2_CRC_OFFSET, crc);
    }

    // ==================== 统一缓存前准备（验签 + 解压） ====================

    /**
     * 校验磁盘块 CRC32C 并在 Block v2 启用 LZ4 时解压为未压缩 Block v2（供 {@code BlockCache} 缓存）：
     * <ul>
     *   <li>Block v1 与未压缩 Block v2：验签后零拷贝直接返回原 {@code raw}；</li>
     *   <li>LZ4 压缩 Block v2：先验签与解压炸弹校验，解压为 {@code COMPRESSION=0} 标准 Block v2
     *       并重算未压缩载荷 CRC32C 保持完全自洽，同时缓存命中走 {@code verifyChecksum=false} 免重算。</li>
     * </ul>
     */
    public static ByteBuffer verifyAndDecompress(ByteBuffer raw) {
        if (raw == null) {
            throw new ColdCorruptionException("null block buffer");
        }
        ByteBuffer dup = raw.duplicate().order(ByteOrder.BIG_ENDIAN);
        int basePos = dup.position();
        int remaining = dup.remaining();
        if (remaining < HEADER_SIZE) {
            throw new ColdCorruptionException("block too short");
        }
        if (dup.getInt(basePos) != MAGIC) {
            throw new ColdCorruptionException("bad block magic");
        }
        byte version = dup.get(basePos + 4);
        if (version == VERSION) {
            validateHeaderV1(dup, true);
            return raw;
        }
        if (version != VERSION_V2) {
            throw new ColdCorruptionException("bad block version: " + version);
        }
        V2Header header = parseAndValidateHeaderV2(dup, basePos, remaining, true);
        if (header.compression == SstableFormatOptions.COMPRESSION_NONE) {
            verifyRestartArray(dup, basePos + HEADER_SIZE_V2, header.uncompressedLen,
                    header.entryCount, header.restartInterval);
            return raw;
        }
        byte[] decompressed = decompressV2ToFullBlock(dup, basePos, remaining, header, true);
        verifyRestartArray(ByteBuffer.wrap(decompressed).order(ByteOrder.BIG_ENDIAN),
                HEADER_SIZE_V2, header.uncompressedLen, header.entryCount, header.restartInterval);
        return ByteBuffer.wrap(decompressed);
    }

    // ==================== 统一解码（顺序迭代 / Compaction，自动分派 v1/v2） ====================

    public static List<KeyValueEntry> decode(byte[] data) {
        return decode(ByteBuffer.wrap(data));
    }

    /** 从 ByteBuffer 解码全部条目（顺序迭代 / Compaction 用），自动兼容 Block v1 与 Block v2。 */
    public static List<KeyValueEntry> decode(ByteBuffer data) {
        if (data == null) {
            throw new ColdCorruptionException("null block buffer");
        }
        ByteBuffer buffer = data.duplicate().order(ByteOrder.BIG_ENDIAN);
        int basePos = buffer.position();
        int remaining = buffer.remaining();
        if (remaining < HEADER_SIZE) {
            throw new ColdCorruptionException("block too short");
        }
        if (buffer.getInt(basePos) != MAGIC) {
            throw new ColdCorruptionException("bad block magic");
        }
        byte version = buffer.get(basePos + 4);
        if (version == VERSION) {
            return decodeV1(buffer);
        }
        if (version == VERSION_V2) {
            return decodeV2(buffer, basePos, remaining);
        }
        throw new ColdCorruptionException("bad block version: " + version);
    }

    private static List<KeyValueEntry> decodeV1(ByteBuffer buffer) {
        int count = validateHeaderV1(buffer, true);
        List<KeyValueEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (buffer.remaining() < 1 + 4 + 4 + ENTRY_FIXED_META_BYTES) {
                throw new ColdCorruptionException("truncated v1 entry header");
            }
            byte type = buffer.get();
            int keyLength = buffer.getInt();
            int valueLength = buffer.getInt();
            if (keyLength < 0 || valueLength < 0) {
                throw new ColdCorruptionException("negative length");
            }
            long create = buffer.getLong();
            long update = buffer.getLong();
            long expire = buffer.getLong();
            long version = buffer.getLong();
            if ((long) keyLength + (long) valueLength > buffer.remaining()) {
                throw new ColdCorruptionException("truncated v1 entry payload");
            }
            byte[] key = new byte[keyLength];
            buffer.get(key);
            if (type != 1 && type != 2) {
                throw new ColdCorruptionException("bad entry type");
            }
            boolean deleted = type == 2;
            byte[] value;
            if (deleted) {
                value = null;
                if (valueLength > 0) {
                    buffer.position(buffer.position() + valueLength);
                }
            } else {
                value = new byte[valueLength];
                if (valueLength > 0) {
                    buffer.get(value);
                }
            }
            entries.add(KeyValueEntry.fromOwned(key, value, create, update, expire, version, deleted));
        }
        return entries;
    }

    private static List<KeyValueEntry> decodeV2(ByteBuffer buffer, int basePos, int remaining) {
        V2Header header = parseAndValidateHeaderV2(buffer, basePos, remaining, true);
        ByteBuffer bodyBuf;
        int bodyStart;
        if (header.compression == SstableFormatOptions.COMPRESSION_LZ4) {
            byte[] body = decompressV2Body(buffer, basePos, remaining, header);
            bodyBuf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
            bodyStart = 0;
        } else {
            bodyBuf = buffer;
            bodyStart = basePos + HEADER_SIZE_V2;
        }
        int numRestarts = verifyRestartArray(
                bodyBuf, bodyStart, header.uncompressedLen, header.entryCount, header.restartInterval);
        if (header.entryCount == 0) {
            return List.of();
        }
        int restartArrayStart = bodyStart + header.uncompressedLen - Integer.BYTES - numRestarts * Integer.BYTES;
        int pos = bodyStart;
        List<KeyValueEntry> entries = new ArrayList<>(header.entryCount);
        byte[] prevKey = new byte[0];
        for (int i = 0; i < header.entryCount; i++) {
            if (i % header.restartInterval == 0) {
                int expectedRestartIdx = i / header.restartInterval;
                if (expectedRestartIdx >= numRestarts) {
                    throw new ColdCorruptionException("block v2 restart count mismatch");
                }
                int expectedOff = bodyBuf.getInt(restartArrayStart + expectedRestartIdx * Integer.BYTES);
                if (pos - bodyStart != expectedOff) {
                    throw new ColdCorruptionException("block v2 restart offset mismatch");
                }
            }
            long rShared = readVarInt32(bodyBuf, pos, restartArrayStart);
            int sharedLen = unpackVal(rShared);
            pos = unpackPos(rShared);
            if (i % header.restartInterval == 0 && sharedLen != 0) {
                throw new ColdCorruptionException("block v2 non-zero sharedLen at restart point");
            }
            if (sharedLen > prevKey.length) {
                throw new ColdCorruptionException("block v2 sharedLen exceeds previous key length");
            }
            long rUnshared = readVarInt32(bodyBuf, pos, restartArrayStart);
            int unsharedLen = unpackVal(rUnshared);
            pos = unpackPos(rUnshared);
            long rValueLen = readVarInt32(bodyBuf, pos, restartArrayStart);
            int valueLen = unpackVal(rValueLen);
            pos = unpackPos(rValueLen);

            if ((long) sharedLen + (long) unsharedLen > Integer.MAX_VALUE
                    || unsharedLen > restartArrayStart - pos) {
                throw new ColdCorruptionException("block v2 key out of bounds");
            }
            byte[] key = new byte[sharedLen + unsharedLen];
            if (sharedLen > 0) {
                System.arraycopy(prevKey, 0, key, 0, sharedLen);
            }
            if (unsharedLen > 0) {
                bodyBuf.get(pos, key, sharedLen, unsharedLen);
                pos += unsharedLen;
            }
            DecodedEntryTail tail = decodeEntryTail(bodyBuf, pos, restartArrayStart, key, valueLen);
            pos = tail.nextPos;
            entries.add(tail.entry);
            prevKey = key;
        }
        if (pos != restartArrayStart) {
            throw new ColdCorruptionException("block v2 trailing bytes before restart array");
        }
        return entries;
    }

    // ==================== 统一块内点查（自动分派 v1 线性 / v2 Restart 二分 + LCP 跳过） ====================

    /**
     * 供 {@code ColdStorageEngine.readLiveValue} 区分“键命中但已删除/已过期（立即终止不查旧表）”与
     * “键不在本块（返回 null 继续查旧表）”的内部哨兵（Wave 11C / ADR-0401）。
     */
    static final Object ENTRY_NOT_LIVE = new Object();

    /**
     * 供 {@code BlockCache} 已验签只读视图调用的冷读零拷贝直出快捷入口（Wave 11C / ADR-0401）：
     * <ul>
     *   <li>彻底消除 {@code targetKey.clone()}、{@code KeyValueEntry} 与无用 {@code createTs}/{@code updateTs}/{@code version} ZigZag 解码；</li>
     *   <li>在分片悲观 {@code StampedLock.readLock()} 内校验墓碑与 TTL 过期后直接回调 {@code copier} 拷出至独立响应缓冲，
     *       绝不修改只读视图 {@code position}/{@code limit} 或逃逸堆外内存（严守 {@code P0-10}）。</li>
     * </ul>
     */
    public static Object findLiveValueCached(
            ByteBuffer data, byte[] targetKey, ColdValueCopier<?> copier, long nowMillis) {
        return findLiveValue(data, targetKey, copier, nowMillis, false);
    }

    /**
     * 块内存活值零拷贝定位拷出（v1/v2 统一入口）：
     * 命中存活条目返回 {@code copier} 产出对象；命中墓碑或已过期条目返回 {@link #ENTRY_NOT_LIVE}；未命中返回 {@code null}。
     */
    public static Object findLiveValue(
            ByteBuffer data,
            byte[] targetKey,
            ColdValueCopier<?> copier,
            long nowMillis,
            boolean verifyChecksum) {
        if (data == null) {
            throw new ColdCorruptionException("null block buffer");
        }
        ByteBuffer buffer = data.order() == ByteOrder.BIG_ENDIAN
                ? data : data.duplicate().order(ByteOrder.BIG_ENDIAN);
        int basePos = buffer.position();
        int remaining = buffer.remaining();
        if (remaining < HEADER_SIZE) {
            throw new ColdCorruptionException("block too short");
        }
        if (buffer.getInt(basePos) != MAGIC) {
            throw new ColdCorruptionException("bad block magic");
        }
        byte version = buffer.get(basePos + 4);
        if (version == VERSION) {
            return findLiveValueV1(buffer, basePos, remaining, targetKey, copier, nowMillis, verifyChecksum);
        }
        if (version == VERSION_V2) {
            return findLiveValueV2(buffer, basePos, remaining, targetKey, copier, nowMillis, verifyChecksum);
        }
        throw new ColdCorruptionException("bad block version: " + version);
    }

    private static Object findLiveValueV1(
            ByteBuffer buffer,
            int basePos,
            int remaining,
            byte[] targetKey,
            ColdValueCopier<?> copier,
            long nowMillis,
            boolean verifyChecksum) {
        int count = buffer.getInt(basePos + 5);
        if (count < 0) {
            throw new ColdCorruptionException("negative block entry count");
        }
        if (verifyChecksum) {
            long expected = buffer.getLong(basePos + 9);
            if (ChecksumValidator.crc32c(buffer, basePos + HEADER_SIZE, remaining - HEADER_SIZE) != expected) {
                throw new ColdCorruptionException("block checksum mismatch");
            }
        }
        int end = basePos + remaining;
        int pos = basePos + HEADER_SIZE;
        int targetLen = targetKey.length;
        for (int i = 0; i < count; i++) {
            if (end - pos < 1 + 4 + 4 + ENTRY_FIXED_META_BYTES) {
                throw new ColdCorruptionException("truncated v1 entry header");
            }
            byte type = buffer.get(pos);
            if (type != 1 && type != 2) {
                throw new ColdCorruptionException("bad entry type");
            }
            int keyLength = buffer.getInt(pos + 1);
            int valueLength = buffer.getInt(pos + 5);
            if (keyLength < 0 || valueLength < 0) {
                throw new ColdCorruptionException("negative length");
            }
            int metaPos = pos + 9;
            int keyPos = metaPos + ENTRY_FIXED_META_BYTES;
            if ((long) keyLength + (long) valueLength > end - keyPos) {
                throw new ColdCorruptionException("truncated v1 entry payload");
            }
            if (keyLength == targetLen && regionEquals(buffer, keyPos, targetKey)) {
                if (type == 2) {
                    return ENTRY_NOT_LIVE;
                }
                long expire = buffer.getLong(metaPos + 16);
                if (expire >= 0L && nowMillis >= expire) {
                    return ENTRY_NOT_LIVE;
                }
                return copier.copyLiveValue(buffer, keyPos + keyLength, valueLength);
            }
            pos = keyPos + keyLength + valueLength;
        }
        return null;
    }

    private static Object findLiveValueV2(
            ByteBuffer buffer,
            int basePos,
            int remaining,
            byte[] targetKey,
            ColdValueCopier<?> copier,
            long nowMillis,
            boolean verifyChecksum) {
        if (remaining < HEADER_SIZE_V2) {
            throw new ColdCorruptionException("block v2 too short");
        }
        int entryCount = buffer.getInt(basePos + 5);
        if (entryCount < 0) {
            throw new ColdCorruptionException("negative block v2 entry count");
        }
        if (verifyChecksum) {
            long expectedCrc = buffer.getLong(basePos + V2_CRC_OFFSET);
            long actualCrc = ChecksumValidator.crc32c(
                    buffer, basePos + V2_CRC_PAYLOAD_OFFSET, remaining - V2_CRC_PAYLOAD_OFFSET);
            if (actualCrc != expectedCrc) {
                throw new ColdCorruptionException("block v2 checksum mismatch");
            }
        }
        byte compression = buffer.get(basePos + 17);
        if (compression != SstableFormatOptions.COMPRESSION_NONE
                && compression != SstableFormatOptions.COMPRESSION_LZ4) {
            throw new ColdCorruptionException("unsupported block v2 compression: " + compression);
        }
        int restartInterval = Byte.toUnsignedInt(buffer.get(basePos + 18));
        if (restartInterval < SstableFormatOptions.MIN_RESTART_INTERVAL) {
            throw new ColdCorruptionException("invalid block v2 restartInterval: 0");
        }
        int uncompressedLen = buffer.getInt(basePos + 19);
        if (uncompressedLen < Integer.BYTES || uncompressedLen > MAX_UNCOMPRESSED_BLOCK_BYTES) {
            throw new ColdCorruptionException("invalid block v2 uncompressed length: " + uncompressedLen);
        }
        int payloadLen = remaining - HEADER_SIZE_V2;
        if (compression == SstableFormatOptions.COMPRESSION_NONE && payloadLen != uncompressedLen) {
            throw new ColdCorruptionException("block v2 uncompressed payload length mismatch: expected="
                    + uncompressedLen + " actual=" + payloadLen);
        }

        ByteBuffer bodyBuf;
        int bodyStart;
        if (compression == SstableFormatOptions.COMPRESSION_LZ4) {
            byte[] body = new byte[uncompressedLen];
            Lz4BlockCodec.decompress(buffer, basePos + HEADER_SIZE_V2, payloadLen, body, 0, uncompressedLen);
            bodyBuf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
            bodyStart = 0;
        } else {
            bodyBuf = buffer;
            bodyStart = basePos + HEADER_SIZE_V2;
        }
        int numRestarts = verifyChecksum
                ? verifyRestartArray(bodyBuf, bodyStart, uncompressedLen, entryCount, restartInterval)
                : quickCheckRestartHeader(bodyBuf, bodyStart, uncompressedLen, entryCount, restartInterval);
        if (entryCount == 0) {
            return null;
        }

        int restartArrayStart = bodyStart + uncompressedLen - Integer.BYTES - numRestarts * Integer.BYTES;
        return searchLiveValueV2Body(
                bodyBuf, bodyStart, restartArrayStart, numRestarts, targetKey, copier, nowMillis);
    }

    private static Object searchLiveValueV2Body(
            ByteBuffer bodyBuf,
            int bodyStart,
            int restartArrayStart,
            int numRestarts,
            byte[] targetKey,
            ColdValueCopier<?> copier,
            long nowMillis) {
        int entriesLen = restartArrayStart - bodyStart;
        int targetLen = targetKey.length;
        int low = 0;
        int high = numRestarts - 1;
        int bestRestart = -1;
        int bestKeyPos = 0;
        int bestKeyLen = 0;
        int bestValLen = 0;
        int bestMatchedPrefix = 0;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int relOff = bodyBuf.getInt(restartArrayStart + mid * Integer.BYTES);
            if (relOff < 0 || relOff >= entriesLen) {
                throw new ColdCorruptionException("block v2 restart offset out of bounds: " + relOff);
            }
            int pos = bodyStart + relOff;
            long rShared = readVarInt32(bodyBuf, pos, restartArrayStart);
            int sharedLen = unpackVal(rShared);
            if (sharedLen != 0) {
                throw new ColdCorruptionException("block v2 non-zero sharedLen at restart point");
            }
            pos = unpackPos(rShared);
            long rUnshared = readVarInt32(bodyBuf, pos, restartArrayStart);
            int unsharedLen = unpackVal(rUnshared);
            pos = unpackPos(rUnshared);
            long rValueLen = readVarInt32(bodyBuf, pos, restartArrayStart);
            int valueLen = unpackVal(rValueLen);
            int keyPos = unpackPos(rValueLen);
            if (unsharedLen > restartArrayStart - keyPos) {
                throw new ColdCorruptionException("block v2 restart key out of bounds");
            }
            int min = Math.min(unsharedLen, targetLen);
            int i = 0;
            int limit8 = min & ~7;
            int cmp = 0;
            while (i < limit8) {
                long a = bodyBuf.getLong(keyPos + i);
                long b = (long) LONG_BE.get(targetKey, i);
                if (a != b) {
                    i += Long.numberOfLeadingZeros(a ^ b) >>> 3;
                    cmp = Long.compareUnsigned(a, b);
                    break;
                }
                i += 8;
            }
            if (cmp == 0) {
                while (i < min) {
                    int a = Byte.toUnsignedInt(bodyBuf.get(keyPos + i));
                    int b = Byte.toUnsignedInt(targetKey[i]);
                    if (a != b) {
                        cmp = a - b;
                        break;
                    }
                    i++;
                }
                if (cmp == 0) {
                    cmp = Integer.compare(unsharedLen, targetLen);
                }
            }
            if (cmp == 0) {
                return decodeLiveValueTailForFind(
                        bodyBuf, keyPos + unsharedLen, restartArrayStart, valueLen, nowMillis, copier);
            }
            if (cmp < 0) {
                bestRestart = mid;
                bestKeyPos = keyPos;
                bestKeyLen = unsharedLen;
                bestValLen = valueLen;
                bestMatchedPrefix = i;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        if (bestRestart < 0) {
            return null;
        }
        int bucketStartRel = bodyBuf.getInt(restartArrayStart + bestRestart * Integer.BYTES);
        int bucketEnd;
        if (bestRestart + 1 < numRestarts) {
            int nextRel = bodyBuf.getInt(restartArrayStart + (bestRestart + 1) * Integer.BYTES);
            if (nextRel <= bucketStartRel || nextRel > entriesLen) {
                throw new ColdCorruptionException("block v2 non-monotonic restart offset");
            }
            bucketEnd = bodyStart + nextRel;
        } else {
            bucketEnd = restartArrayStart;
        }
        return scanLiveValueV2Bucket(
                bodyBuf, bestKeyPos, bestKeyLen, bestValLen, bestMatchedPrefix,
                bucketEnd, targetKey, copier, nowMillis);
    }

    private static Object scanLiveValueV2Bucket(
            ByteBuffer bodyBuf,
            int bestKeyPos,
            int bestKeyLen,
            int bestValLen,
            int bestMatchedPrefix,
            int bucketEnd,
            byte[] targetKey,
            ColdValueCopier<?> copier,
            long nowMillis) {
        int prevKeyLen = bestKeyLen;
        int matchedPrefix = bestMatchedPrefix;
        int pos = skipEntryTail(bodyBuf, bestKeyPos + bestKeyLen, bucketEnd, bestValLen);

        while (pos < bucketEnd) {
            long rShared = readVarInt32(bodyBuf, pos, bucketEnd);
            int sharedLen = unpackVal(rShared);
            pos = unpackPos(rShared);
            if (sharedLen > prevKeyLen) {
                throw new ColdCorruptionException("block v2 sharedLen exceeds previous key length");
            }
            long rUnshared = readVarInt32(bodyBuf, pos, bucketEnd);
            int unsharedLen = unpackVal(rUnshared);
            pos = unpackPos(rUnshared);
            long rValueLen = readVarInt32(bodyBuf, pos, bucketEnd);
            int valueLen = unpackVal(rValueLen);
            int keyPos = unpackPos(rValueLen);
            if ((long) sharedLen + (long) unsharedLen > Integer.MAX_VALUE
                    || unsharedLen > bucketEnd - keyPos) {
                throw new ColdCorruptionException("block v2 key out of bounds");
            }
            int fullKeyLen = sharedLen + unsharedLen;

            if (sharedLen < matchedPrefix) {
                return null;
            }
            if (sharedLen == matchedPrefix) {
                int targetRem = targetKey.length - sharedLen;
                int minRem = Math.min(unsharedLen, targetRem);
                int k = 0;
                while (k < minRem) {
                    int a = Byte.toUnsignedInt(bodyBuf.get(keyPos + k));
                    int b = Byte.toUnsignedInt(targetKey[sharedLen + k]);
                    if (a != b) {
                        if (a > b) {
                            return null;
                        }
                        matchedPrefix = sharedLen + k;
                        break;
                    }
                    k++;
                }
                if (k == minRem) {
                    if (unsharedLen == targetRem) {
                        return decodeLiveValueTailForFind(
                                bodyBuf, keyPos + unsharedLen, bucketEnd, valueLen, nowMillis, copier);
                    }
                    if (unsharedLen > targetRem) {
                        return null;
                    }
                    matchedPrefix = sharedLen + unsharedLen;
                }
            }
            prevKeyLen = fullKeyLen;
            pos = skipEntryTail(bodyBuf, keyPos + unsharedLen, bucketEnd, valueLen);
        }
        return null;
    }

    /**
     * 零 {@code KeyValueEntry} / 零 {@code key.clone()} / 跳过无用时间戳解码的冷读直出尾部解析：
     * 严格保持全部畸形帧 Fail-Closed 校验、墓碑判定与 TTL 过期判定。
     */
    private static Object decodeLiveValueTailForFind(
            ByteBuffer buf,
            int pos,
            int end,
            int valueLen,
            long nowMillis,
            ColdValueCopier<?> copier) {
        if (pos >= end) {
            throw new ColdCorruptionException("truncated block v2 entry flags");
        }
        int flags = Byte.toUnsignedInt(buf.get(pos++));
        if ((flags & ~FLAGS_VALID_MASK) != 0) {
            throw new ColdCorruptionException("unknown block v2 entry flags: " + flags);
        }
        boolean deleted = (flags & FLAG_DELETED) != 0;
        if (deleted && valueLen != 0) {
            throw new ColdCorruptionException("block v2 tombstone with non-zero valueLen");
        }
        boolean hasExpire = (flags & FLAG_HAS_EXPIRE) != 0;
        boolean sameCreateUpdate = (flags & FLAG_SAME_CREATE_UPDATE) != 0;

        // 跳过 createTs 与 updateDelta（执行完整 VarInt64 越界/超长校验，省去 ZigZag 解码）
        pos = skipVarInt64(buf, pos, end);
        if (!sameCreateUpdate) {
            pos = skipVarInt64(buf, pos, end);
        }
        long expireTs = -1L;
        if (hasExpire) {
            int nextPos = skipVarInt64(buf, pos, end);
            expireTs = zigZagDecode(readVarInt64Exact(buf, pos, nextPos));
            pos = nextPos;
        }
        // 跳过 version
        pos = skipVarInt64(buf, pos, end);
        if (valueLen > end - pos) {
            throw new ColdCorruptionException("truncated block v2 entry value");
        }
        if (deleted || (expireTs >= 0L && nowMillis >= expireTs)) {
            return ENTRY_NOT_LIVE;
        }
        return copier.copyLiveValue(buf, pos, valueLen);
    }

    /**
     * 供 {@code BlockCache} 已验签只读视图调用的零分配快捷入口（ADR-0397 Wave 10D）：
     * 与 {@link #findEntry(ByteBuffer, byte[], boolean)} 传入 {@code false} 等价，便于静态方法引用避免捕获 Lambda 分配。
     */
    public static KeyValueEntry findEntryCached(ByteBuffer data, byte[] targetKey) {
        return findEntry(data, targetKey, false);
    }

    /**
     * 块内按需定位查找（B3 优化 + Wave 10D Block v2 Restart 二分）：
     * 直接在 {@link ByteBuffer} 上按绝对偏移定位目标键（不修改 {@code position}/{@code limit}、
     * 零 {@code duplicate()} 分配），未命中 0 对象分配，命中仅分配 1 条 {@link KeyValueEntry}。
     *
     * @param verifyChecksum 首次磁盘读取传 {@code true} 校验 CRC32C；命中已验签 BlockCache 传 {@code false} 省去重复校验
     */
    public static KeyValueEntry findEntry(ByteBuffer data, byte[] targetKey, boolean verifyChecksum) {
        if (data == null) {
            throw new ColdCorruptionException("null block buffer");
        }
        ByteBuffer buffer = data.order() == ByteOrder.BIG_ENDIAN
                ? data : data.duplicate().order(ByteOrder.BIG_ENDIAN);
        int basePos = buffer.position();
        int remaining = buffer.remaining();
        if (remaining < HEADER_SIZE) {
            throw new ColdCorruptionException("block too short");
        }
        if (buffer.getInt(basePos) != MAGIC) {
            throw new ColdCorruptionException("bad block magic");
        }
        byte version = buffer.get(basePos + 4);
        if (version == VERSION) {
            return findEntryV1(buffer, basePos, remaining, targetKey, verifyChecksum);
        }
        if (version == VERSION_V2) {
            return findEntryV2(buffer, basePos, remaining, targetKey, verifyChecksum);
        }
        throw new ColdCorruptionException("bad block version: " + version);
    }

    public static KeyValueEntry findEntry(ByteBuffer data, byte[] targetKey) {
        return findEntry(data, targetKey, true);
    }

    private static KeyValueEntry findEntryV1(
            ByteBuffer buffer, int basePos, int remaining, byte[] targetKey, boolean verifyChecksum) {
        int count = buffer.getInt(basePos + 5);
        if (count < 0) {
            throw new ColdCorruptionException("negative block entry count");
        }
        if (verifyChecksum) {
            long expected = buffer.getLong(basePos + 9);
            if (ChecksumValidator.crc32c(buffer, basePos + HEADER_SIZE, remaining - HEADER_SIZE) != expected) {
                throw new ColdCorruptionException("block checksum mismatch");
            }
        }
        int end = basePos + remaining;
        int pos = basePos + HEADER_SIZE;
        int targetLen = targetKey.length;
        for (int i = 0; i < count; i++) {
            if (end - pos < 1 + 4 + 4 + ENTRY_FIXED_META_BYTES) {
                throw new ColdCorruptionException("truncated v1 entry header");
            }
            byte type = buffer.get(pos);
            if (type != 1 && type != 2) {
                throw new ColdCorruptionException("bad entry type");
            }
            int keyLength = buffer.getInt(pos + 1);
            int valueLength = buffer.getInt(pos + 5);
            if (keyLength < 0 || valueLength < 0) {
                throw new ColdCorruptionException("negative length");
            }
            int metaPos = pos + 9;
            int keyPos = metaPos + ENTRY_FIXED_META_BYTES;
            if ((long) keyLength + (long) valueLength > end - keyPos) {
                throw new ColdCorruptionException("truncated v1 entry payload");
            }
            if (keyLength == targetLen && regionEquals(buffer, keyPos, targetKey)) {
                long create = buffer.getLong(metaPos);
                long update = buffer.getLong(metaPos + 8);
                long expire = buffer.getLong(metaPos + 16);
                long version = buffer.getLong(metaPos + 24);
                byte[] key = new byte[keyLength];
                buffer.get(keyPos, key, 0, keyLength);
                boolean deleted = type == 2;
                byte[] value;
                if (deleted) {
                    value = null;
                } else if (valueLength == 0) {
                    value = new byte[0];
                } else {
                    value = new byte[valueLength];
                    buffer.get(keyPos + keyLength, value, 0, valueLength);
                }
                return KeyValueEntry.fromOwned(key, value, create, update, expire, version, deleted);
            }
            pos = keyPos + keyLength + valueLength;
        }
        return null;
    }

    private static KeyValueEntry findEntryV2(
            ByteBuffer buffer, int basePos, int remaining, byte[] targetKey, boolean verifyChecksum) {
        // 零对象内联校验头部（消除每次热查找分配 V2Header 记录对象）
        if (remaining < HEADER_SIZE_V2) {
            throw new ColdCorruptionException("block v2 too short");
        }
        int entryCount = buffer.getInt(basePos + 5);
        if (entryCount < 0) {
            throw new ColdCorruptionException("negative block v2 entry count");
        }
        if (verifyChecksum) {
            long expectedCrc = buffer.getLong(basePos + V2_CRC_OFFSET);
            long actualCrc = ChecksumValidator.crc32c(
                    buffer, basePos + V2_CRC_PAYLOAD_OFFSET, remaining - V2_CRC_PAYLOAD_OFFSET);
            if (actualCrc != expectedCrc) {
                throw new ColdCorruptionException("block v2 checksum mismatch");
            }
        }
        byte compression = buffer.get(basePos + 17);
        if (compression != SstableFormatOptions.COMPRESSION_NONE
                && compression != SstableFormatOptions.COMPRESSION_LZ4) {
            throw new ColdCorruptionException("unsupported block v2 compression: " + compression);
        }
        int restartInterval = Byte.toUnsignedInt(buffer.get(basePos + 18));
        if (restartInterval < SstableFormatOptions.MIN_RESTART_INTERVAL) {
            throw new ColdCorruptionException("invalid block v2 restartInterval: 0");
        }
        int uncompressedLen = buffer.getInt(basePos + 19);
        if (uncompressedLen < Integer.BYTES || uncompressedLen > MAX_UNCOMPRESSED_BLOCK_BYTES) {
            throw new ColdCorruptionException("invalid block v2 uncompressed length: " + uncompressedLen);
        }
        int payloadLen = remaining - HEADER_SIZE_V2;
        if (compression == SstableFormatOptions.COMPRESSION_NONE && payloadLen != uncompressedLen) {
            throw new ColdCorruptionException("block v2 uncompressed payload length mismatch: expected="
                    + uncompressedLen + " actual=" + payloadLen);
        }

        ByteBuffer bodyBuf;
        int bodyStart;
        if (compression == SstableFormatOptions.COMPRESSION_LZ4) {
            byte[] body = new byte[uncompressedLen];
            Lz4BlockCodec.decompress(buffer, basePos + HEADER_SIZE_V2, payloadLen, body, 0, uncompressedLen);
            bodyBuf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
            bodyStart = 0;
        } else {
            bodyBuf = buffer;
            bodyStart = basePos + HEADER_SIZE_V2;
        }
        int numRestarts = verifyChecksum
                ? verifyRestartArray(bodyBuf, bodyStart, uncompressedLen, entryCount, restartInterval)
                : quickCheckRestartHeader(bodyBuf, bodyStart, uncompressedLen, entryCount, restartInterval);
        if (entryCount == 0) {
            return null;
        }

        int restartArrayStart = bodyStart + uncompressedLen - Integer.BYTES - numRestarts * Integer.BYTES;
        int entriesLen = restartArrayStart - bodyStart;

        // 1. O(log R) Restart 二分（8B 大端字宽比较 + 同步计算 LCP，免去命中重启桶后的二次解码）
        int targetLen = targetKey.length;
        int low = 0;
        int high = numRestarts - 1;
        int bestRestart = -1;
        int bestKeyPos = 0;
        int bestKeyLen = 0;
        int bestValLen = 0;
        int bestMatchedPrefix = 0;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int relOff = bodyBuf.getInt(restartArrayStart + mid * Integer.BYTES);
            if (relOff < 0 || relOff >= entriesLen) {
                throw new ColdCorruptionException("block v2 restart offset out of bounds: " + relOff);
            }
            int pos = bodyStart + relOff;
            long rShared = readVarInt32(bodyBuf, pos, restartArrayStart);
            int sharedLen = unpackVal(rShared);
            if (sharedLen != 0) {
                throw new ColdCorruptionException("block v2 non-zero sharedLen at restart point");
            }
            pos = unpackPos(rShared);
            long rUnshared = readVarInt32(bodyBuf, pos, restartArrayStart);
            int unsharedLen = unpackVal(rUnshared);
            pos = unpackPos(rUnshared);
            long rValueLen = readVarInt32(bodyBuf, pos, restartArrayStart);
            int valueLen = unpackVal(rValueLen);
            int keyPos = unpackPos(rValueLen);
            if (unsharedLen > restartArrayStart - keyPos) {
                throw new ColdCorruptionException("block v2 restart key out of bounds");
            }
            int min = Math.min(unsharedLen, targetLen);
            int i = 0;
            int limit8 = min & ~7;
            int cmp = 0;
            while (i < limit8) {
                long a = bodyBuf.getLong(keyPos + i);
                long b = (long) LONG_BE.get(targetKey, i);
                if (a != b) {
                    i += Long.numberOfLeadingZeros(a ^ b) >>> 3;
                    cmp = Long.compareUnsigned(a, b);
                    break;
                }
                i += 8;
            }
            if (cmp == 0) {
                while (i < min) {
                    int a = Byte.toUnsignedInt(bodyBuf.get(keyPos + i));
                    int b = Byte.toUnsignedInt(targetKey[i]);
                    if (a != b) {
                        cmp = a - b;
                        break;
                    }
                    i++;
                }
                if (cmp == 0) {
                    cmp = Integer.compare(unsharedLen, targetLen);
                }
            }
            if (cmp == 0) {
                return decodeEntryTailForFind(bodyBuf, keyPos + unsharedLen, restartArrayStart,
                        targetKey.clone(), valueLen);
            }
            if (cmp < 0) {
                bestRestart = mid;
                bestKeyPos = keyPos;
                bestKeyLen = unsharedLen;
                bestValLen = valueLen;
                bestMatchedPrefix = i;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        if (bestRestart < 0) {
            return null;
        }

        // 2. 桶内至多 (restartInterval - 1) 步零分配增量 LCP 跳过扫描（直接复用二分阶段缓存的重启点位置与 LCP）
        int bucketStartRel = bodyBuf.getInt(restartArrayStart + bestRestart * Integer.BYTES);
        int bucketEnd;
        if (bestRestart + 1 < numRestarts) {
            int nextRel = bodyBuf.getInt(restartArrayStart + (bestRestart + 1) * Integer.BYTES);
            if (nextRel <= bucketStartRel || nextRel > entriesLen) {
                throw new ColdCorruptionException("block v2 non-monotonic restart offset");
            }
            bucketEnd = bodyStart + nextRel;
        } else {
            bucketEnd = restartArrayStart;
        }

        int prevKeyLen = bestKeyLen;
        int matchedPrefix = bestMatchedPrefix;
        int pos = skipEntryTail(bodyBuf, bestKeyPos + bestKeyLen, bucketEnd, bestValLen);

        while (pos < bucketEnd) {
            long rShared = readVarInt32(bodyBuf, pos, bucketEnd);
            int sharedLen = unpackVal(rShared);
            pos = unpackPos(rShared);
            if (sharedLen > prevKeyLen) {
                throw new ColdCorruptionException("block v2 sharedLen exceeds previous key length");
            }
            long rUnshared = readVarInt32(bodyBuf, pos, bucketEnd);
            int unsharedLen = unpackVal(rUnshared);
            pos = unpackPos(rUnshared);
            long rValueLen = readVarInt32(bodyBuf, pos, bucketEnd);
            int valueLen = unpackVal(rValueLen);
            int keyPos = unpackPos(rValueLen);
            if ((long) sharedLen + (long) unsharedLen > Integer.MAX_VALUE
                    || unsharedLen > bucketEnd - keyPos) {
                throw new ColdCorruptionException("block v2 key out of bounds");
            }
            int fullKeyLen = sharedLen + unsharedLen;

            if (sharedLen < matchedPrefix) {
                // curKey 在 sharedLen < matchedPrefix 处大于 prevKey == targetKey => curKey > targetKey
                return null;
            }
            if (sharedLen == matchedPrefix) {
                int targetRem = targetKey.length - sharedLen;
                int minRem = Math.min(unsharedLen, targetRem);
                int k = 0;
                while (k < minRem) {
                    int a = Byte.toUnsignedInt(bodyBuf.get(keyPos + k));
                    int b = Byte.toUnsignedInt(targetKey[sharedLen + k]);
                    if (a != b) {
                        if (a > b) {
                            return null;
                        }
                        matchedPrefix = sharedLen + k;
                        break;
                    }
                    k++;
                }
                if (k == minRem) {
                    if (unsharedLen == targetRem) {
                        return decodeEntryTailForFind(bodyBuf, keyPos + unsharedLen, bucketEnd,
                                targetKey.clone(), valueLen);
                    }
                    if (unsharedLen > targetRem) {
                        return null;
                    }
                    matchedPrefix = sharedLen + unsharedLen;
                }
            }
            // sharedLen > matchedPrefix => curKey 仍小于 targetKey，matchedPrefix 不变，零字节键比较直接跳过
            prevKeyLen = fullKeyLen;
            pos = skipEntryTail(bodyBuf, keyPos + unsharedLen, bucketEnd, valueLen);
        }
        return null;
    }

    // ==================== 内部校验与编解码辅助 ====================

    private static int validateHeaderV1(ByteBuffer buffer, boolean verifyChecksum) {
        if (buffer.remaining() < HEADER_SIZE) {
            throw new ColdCorruptionException("block too short");
        }
        if (buffer.getInt() != MAGIC) {
            throw new ColdCorruptionException("bad block magic");
        }
        if (buffer.get() != VERSION) {
            throw new ColdCorruptionException("bad block version");
        }
        int count = buffer.getInt();
        if (count < 0) {
            throw new ColdCorruptionException("negative block entry count");
        }
        long expected = buffer.getLong();
        if (verifyChecksum && ChecksumValidator.crc32c(buffer.duplicate()) != expected) {
            throw new ColdCorruptionException("block checksum mismatch");
        }
        return count;
    }

    private static V2Header parseAndValidateHeaderV2(
            ByteBuffer buffer, int basePos, int remaining, boolean verifyChecksum) {
        if (remaining < HEADER_SIZE_V2) {
            throw new ColdCorruptionException("block v2 too short");
        }
        int entryCount = buffer.getInt(basePos + 5);
        if (entryCount < 0) {
            throw new ColdCorruptionException("negative block v2 entry count");
        }
        long expectedCrc = buffer.getLong(basePos + V2_CRC_OFFSET);
        if (verifyChecksum) {
            long actualCrc = ChecksumValidator.crc32c(
                    buffer, basePos + V2_CRC_PAYLOAD_OFFSET, remaining - V2_CRC_PAYLOAD_OFFSET);
            if (actualCrc != expectedCrc) {
                throw new ColdCorruptionException("block v2 checksum mismatch");
            }
        }
        byte compression = buffer.get(basePos + 17);
        if (compression != SstableFormatOptions.COMPRESSION_NONE
                && compression != SstableFormatOptions.COMPRESSION_LZ4) {
            throw new ColdCorruptionException("unsupported block v2 compression: " + compression);
        }
        int restartInterval = Byte.toUnsignedInt(buffer.get(basePos + 18));
        if (restartInterval < SstableFormatOptions.MIN_RESTART_INTERVAL) {
            throw new ColdCorruptionException("invalid block v2 restartInterval: 0");
        }
        int uncompressedLen = buffer.getInt(basePos + 19);
        if (uncompressedLen < Integer.BYTES || uncompressedLen > MAX_UNCOMPRESSED_BLOCK_BYTES) {
            throw new ColdCorruptionException("invalid block v2 uncompressed length: " + uncompressedLen);
        }
        int payloadLen = remaining - HEADER_SIZE_V2;
        if (compression == SstableFormatOptions.COMPRESSION_NONE && payloadLen != uncompressedLen) {
            throw new ColdCorruptionException("block v2 uncompressed payload length mismatch: expected="
                    + uncompressedLen + " actual=" + payloadLen);
        }
        return new V2Header(entryCount, compression, restartInterval, uncompressedLen);
    }

    private static byte[] decompressV2Body(
            ByteBuffer src, int basePos, int remaining, V2Header header) {
        int payloadLen = remaining - HEADER_SIZE_V2;
        byte[] body = new byte[header.uncompressedLen];
        Lz4BlockCodec.decompress(src, basePos + HEADER_SIZE_V2, payloadLen, body, 0, header.uncompressedLen);
        return body;
    }

    private static byte[] decompressV2ToFullBlock(
            ByteBuffer src, int basePos, int remaining, V2Header header, boolean recomputeCrc) {
        int payloadLen = remaining - HEADER_SIZE_V2;
        byte[] full = new byte[HEADER_SIZE_V2 + header.uncompressedLen];
        Lz4BlockCodec.decompress(
                src, basePos + HEADER_SIZE_V2, payloadLen, full, HEADER_SIZE_V2, header.uncompressedLen);
        if (recomputeCrc) {
            writeV2HeaderAndCrc(full, header.entryCount, SstableFormatOptions.COMPRESSION_NONE,
                    header.restartInterval, header.uncompressedLen);
        } else {
            putIntBE(full, 0, MAGIC);
            full[4] = VERSION_V2;
            putIntBE(full, 5, header.entryCount);
            full[17] = SstableFormatOptions.COMPRESSION_NONE;
            full[18] = (byte) header.restartInterval;
            putIntBE(full, 19, header.uncompressedLen);
        }
        return full;
    }

    /** 严格全量校验 Restart 数组合法性：数量精确匹配、不越界、首项为 0 且严格单调递增。 */
    private static int verifyRestartArray(
            ByteBuffer bodyBuf, int bodyStart, int uncompressedLen, int entryCount, int restartInterval) {
        int numRestarts = quickCheckRestartHeader(bodyBuf, bodyStart, uncompressedLen, entryCount, restartInterval);
        if (numRestarts == 0) {
            return 0;
        }
        int restartArrayStart = bodyStart + uncompressedLen - Integer.BYTES - numRestarts * Integer.BYTES;
        int entriesLen = restartArrayStart - bodyStart;
        int prev = -1;
        for (int r = 0; r < numRestarts; r++) {
            int off = bodyBuf.getInt(restartArrayStart + r * Integer.BYTES);
            if (r == 0 && off != 0) {
                throw new ColdCorruptionException("block v2 first restart offset must be 0, got: " + off);
            }
            if (off < 0 || off >= entriesLen || off <= prev) {
                throw new ColdCorruptionException("block v2 invalid or non-monotonic restart offset: " + off);
            }
            prev = off;
        }
        return numRestarts;
    }

    private static int quickCheckRestartHeader(
            ByteBuffer bodyBuf, int bodyStart, int uncompressedLen, int entryCount, int restartInterval) {
        if (uncompressedLen < Integer.BYTES) {
            throw new ColdCorruptionException("block v2 body too short");
        }
        int numRestarts = bodyBuf.getInt(bodyStart + uncompressedLen - Integer.BYTES);
        if (entryCount == 0) {
            if (numRestarts != 0 || uncompressedLen != Integer.BYTES) {
                throw new ColdCorruptionException("block v2 empty block has invalid restart trailer");
            }
            return 0;
        }
        long expectedRestarts = ((long) entryCount + restartInterval - 1L) / restartInterval;
        if (numRestarts <= 0 || numRestarts != expectedRestarts
                || (long) numRestarts * Integer.BYTES + Integer.BYTES > uncompressedLen) {
            throw new ColdCorruptionException("block v2 invalid numRestarts: " + numRestarts);
        }
        return numRestarts;
    }

    /** 零中间对象分配（无 VarInt64Cursor / DecodedEntryTail）的命中条目尾部解码。 */
    private static KeyValueEntry decodeEntryTailForFind(
            ByteBuffer buf, int pos, int end, byte[] key, int valueLen) {
        if (pos >= end) {
            throw new ColdCorruptionException("truncated block v2 entry flags");
        }
        int flags = Byte.toUnsignedInt(buf.get(pos++));
        if ((flags & ~FLAGS_VALID_MASK) != 0) {
            throw new ColdCorruptionException("unknown block v2 entry flags: " + flags);
        }
        boolean deleted = (flags & FLAG_DELETED) != 0;
        if (deleted && valueLen != 0) {
            throw new ColdCorruptionException("block v2 tombstone with non-zero valueLen");
        }
        boolean hasExpire = (flags & FLAG_HAS_EXPIRE) != 0;
        boolean sameCreateUpdate = (flags & FLAG_SAME_CREATE_UPDATE) != 0;

        // 单趟内联解码 createTs（高频热路径免去二次扫描）
        if (pos >= end) {
            throw new ColdCorruptionException("truncated varint64");
        }
        long rawCreate;
        byte c0 = buf.get(pos);
        if (c0 >= 0) {
            rawCreate = c0;
            pos++;
        } else {
            rawCreate = c0 & 0x7FL;
            pos++;
            int shift = 7;
            while (true) {
                if (pos >= end) {
                    throw new ColdCorruptionException("truncated varint64");
                }
                int b = Byte.toUnsignedInt(buf.get(pos++));
                if (shift == 63) {
                    if ((b & 0xFE) != 0) {
                        throw new ColdCorruptionException("overlong varint64");
                    }
                    rawCreate |= (long) b << 63;
                    break;
                }
                rawCreate |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
                shift += 7;
            }
        }
        long createTs = zigZagDecode(rawCreate);

        long updateTs;
        if (sameCreateUpdate) {
            updateTs = createTs;
        } else {
            int nextPos = skipVarInt64(buf, pos, end);
            updateTs = createTs + zigZagDecode(readVarInt64Exact(buf, pos, nextPos));
            pos = nextPos;
        }

        long expireTs;
        if (hasExpire) {
            int nextPos = skipVarInt64(buf, pos, end);
            expireTs = zigZagDecode(readVarInt64Exact(buf, pos, nextPos));
            pos = nextPos;
        } else {
            expireTs = -1L;
        }

        // 单趟内联解码 version（高频热路径免去二次扫描）
        if (pos >= end) {
            throw new ColdCorruptionException("truncated varint64");
        }
        long rawVersion;
        byte v0 = buf.get(pos);
        if (v0 >= 0) {
            rawVersion = v0;
            pos++;
        } else {
            rawVersion = v0 & 0x7FL;
            pos++;
            int shift = 7;
            while (true) {
                if (pos >= end) {
                    throw new ColdCorruptionException("truncated varint64");
                }
                int b = Byte.toUnsignedInt(buf.get(pos++));
                if (shift == 63) {
                    if ((b & 0xFE) != 0) {
                        throw new ColdCorruptionException("overlong varint64");
                    }
                    rawVersion |= (long) b << 63;
                    break;
                }
                rawVersion |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
                shift += 7;
            }
        }
        long version = zigZagDecode(rawVersion);

        if (valueLen > end - pos) {
            throw new ColdCorruptionException("truncated block v2 entry value");
        }
        byte[] value;
        if (deleted) {
            value = null;
        } else if (valueLen == 0) {
            value = new byte[0];
        } else {
            value = new byte[valueLen];
            buf.get(pos, value, 0, valueLen);
        }
        return KeyValueEntry.fromOwned(key, value, createTs, updateTs, expireTs, version, deleted);
    }

    private static long readVarInt64Exact(ByteBuffer buf, int start, int end) {
        long result = 0L;
        int shift = 0;
        for (int p = start; p < end; p++) {
            result |= (long) (buf.get(p) & 0x7F) << shift;
            shift += 7;
        }
        return result;
    }

    private static DecodedEntryTail decodeEntryTail(
            ByteBuffer buf, int pos, int end, byte[] key, int valueLen) {
        if (pos >= end) {
            throw new ColdCorruptionException("truncated block v2 entry flags");
        }
        int flags = Byte.toUnsignedInt(buf.get(pos++));
        if ((flags & ~FLAGS_VALID_MASK) != 0) {
            throw new ColdCorruptionException("unknown block v2 entry flags: " + flags);
        }
        boolean deleted = (flags & FLAG_DELETED) != 0;
        if (deleted && valueLen != 0) {
            throw new ColdCorruptionException("block v2 tombstone with non-zero valueLen");
        }
        boolean hasExpire = (flags & FLAG_HAS_EXPIRE) != 0;
        boolean sameCreateUpdate = (flags & FLAG_SAME_CREATE_UPDATE) != 0;

        VarInt64Cursor cursor = new VarInt64Cursor(pos);
        long createTs = zigZagDecode(readVarInt64(buf, cursor, end));
        long updateTs = sameCreateUpdate ? createTs : createTs + zigZagDecode(readVarInt64(buf, cursor, end));
        long expireTs = hasExpire ? zigZagDecode(readVarInt64(buf, cursor, end)) : -1L;
        long version = zigZagDecode(readVarInt64(buf, cursor, end));
        pos = cursor.pos;

        if (valueLen > end - pos) {
            throw new ColdCorruptionException("truncated block v2 entry value");
        }
        byte[] value;
        if (deleted) {
            value = null;
        } else if (valueLen == 0) {
            value = new byte[0];
        } else {
            value = new byte[valueLen];
            buf.get(pos, value, 0, valueLen);
            pos += valueLen;
        }
        return new DecodedEntryTail(
                KeyValueEntry.fromOwned(key, value, createTs, updateTs, expireTs, version, deleted), pos);
    }

    private static int skipEntryTail(ByteBuffer buf, int pos, int end, int valueLen) {
        if (pos >= end) {
            throw new ColdCorruptionException("truncated block v2 entry flags");
        }
        int flags = Byte.toUnsignedInt(buf.get(pos++));
        if ((flags & ~FLAGS_VALID_MASK) != 0) {
            throw new ColdCorruptionException("unknown block v2 entry flags: " + flags);
        }
        boolean deleted = (flags & FLAG_DELETED) != 0;
        if (deleted && valueLen != 0) {
            throw new ColdCorruptionException("block v2 tombstone with non-zero valueLen");
        }
        pos = skipVarInt64(buf, pos, end); // createTs
        if ((flags & FLAG_SAME_CREATE_UPDATE) == 0) {
            pos = skipVarInt64(buf, pos, end); // updateDelta
        }
        if ((flags & FLAG_HAS_EXPIRE) != 0) {
            pos = skipVarInt64(buf, pos, end); // expireTs
        }
        pos = skipVarInt64(buf, pos, end); // version
        if (valueLen > end - pos) {
            throw new ColdCorruptionException("truncated block v2 entry value");
        }
        return pos + valueLen;
    }

    private static boolean regionEquals(ByteBuffer buffer, int offset, byte[] target) {
        for (int i = 0; i < target.length; i++) {
            if (buffer.get(offset + i) != target[i]) {
                return false;
            }
        }
        return true;
    }

    // ==================== VarInt / ZigZag 编解码（严格防超长与溢出） ====================

    private static long zigZagEncode(long value) {
        return (value << 1) ^ (value >> 63);
    }

    private static long zigZagDecode(long encoded) {
        return (encoded >>> 1) ^ -(encoded & 1L);
    }

    private static int varInt32Size(int value) {
        if ((value & ~0x7F) == 0) {
            return 1;
        }
        if ((value & ~0x3FFF) == 0) {
            return 2;
        }
        if ((value & ~0x1F_FFFF) == 0) {
            return 3;
        }
        if ((value & ~0x0FFF_FFFF) == 0) {
            return 4;
        }
        return 5;
    }

    private static int varInt64Size(long value) {
        int size = 1;
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            size++;
            v >>>= 7;
        }
        return size;
    }

    private static int writeVarInt32(byte[] out, int pos, int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out[pos++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out[pos++] = (byte) v;
        return pos;
    }

    private static int writeVarInt64(byte[] out, int pos, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out[pos++] = (byte) (((int) v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out[pos++] = (byte) v;
        return pos;
    }

    /** 零分配读取非负 VarInt32：高 32 位为解码值，低 32 位为新偏移；单字节快路径免循环，超 5 字节或溢出抛异常。 */
    private static long readVarInt32(ByteBuffer buf, int pos, int end) {
        if (pos >= end) {
            throw new ColdCorruptionException("truncated varint32");
        }
        byte b0 = buf.get(pos);
        if (b0 >= 0) {
            return (((long) b0) << 32) | ((pos + 1) & 0xFFFF_FFFFL);
        }
        int result = b0 & 0x7F;
        pos++;
        for (int shift = 7; shift < 28; shift += 7) {
            if (pos >= end) {
                throw new ColdCorruptionException("truncated varint32");
            }
            int b = Byte.toUnsignedInt(buf.get(pos++));
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return (((long) result) << 32) | (pos & 0xFFFF_FFFFL);
            }
        }
        if (pos >= end) {
            throw new ColdCorruptionException("truncated varint32");
        }
        int b = Byte.toUnsignedInt(buf.get(pos++));
        // 第 5 字节仅允许 0..7（无续位且不溢出非负 int32）
        if ((b & 0xF8) != 0) {
            throw new ColdCorruptionException("overlong or overflow varint32");
        }
        result |= b << 28;
        return (((long) result) << 32) | (pos & 0xFFFF_FFFFL);
    }

    private static int unpackVal(long packed) {
        return (int) (packed >>> 32);
    }

    private static int unpackPos(long packed) {
        return (int) packed;
    }

    private static long readVarInt64(ByteBuffer buf, VarInt64Cursor cursor, int end) {
        int pos = cursor.pos;
        long result = 0L;
        for (int shift = 0; shift < 63; shift += 7) {
            if (pos >= end) {
                throw new ColdCorruptionException("truncated varint64");
            }
            int b = Byte.toUnsignedInt(buf.get(pos++));
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                cursor.pos = pos;
                return result;
            }
        }
        if (pos >= end) {
            throw new ColdCorruptionException("truncated varint64");
        }
        int b = Byte.toUnsignedInt(buf.get(pos++));
        // 第 10 字节仅允许 0 或 1（64-bit 最高位，无续位）
        if ((b & 0xFE) != 0) {
            throw new ColdCorruptionException("overlong varint64");
        }
        result |= (long) b << 63;
        cursor.pos = pos;
        return result;
    }

    private static int skipVarInt64(ByteBuffer buf, int pos, int end) {
        if (pos < end && buf.get(pos) >= 0) {
            return pos + 1;
        }
        if (pos + 10 <= end) {
            for (int i = 0; i < 9; i++) {
                if (buf.get(pos++) >= 0) {
                    return pos;
                }
            }
            int b = Byte.toUnsignedInt(buf.get(pos++));
            if ((b & 0xFE) != 0) {
                throw new ColdCorruptionException("overlong varint64");
            }
            return pos;
        }
        for (int i = 0; i < 9; i++) {
            if (pos >= end) {
                throw new ColdCorruptionException("truncated varint64");
            }
            if (buf.get(pos++) >= 0) {
                return pos;
            }
        }
        if (pos >= end) {
            throw new ColdCorruptionException("truncated varint64");
        }
        int b = Byte.toUnsignedInt(buf.get(pos++));
        if ((b & 0xFE) != 0) {
            throw new ColdCorruptionException("overlong varint64");
        }
        return pos;
    }

    private static void putIntBE(byte[] out, int pos, int value) {
        out[pos] = (byte) (value >>> 24);
        out[pos + 1] = (byte) (value >>> 16);
        out[pos + 2] = (byte) (value >>> 8);
        out[pos + 3] = (byte) value;
    }

    private static void putLongBE(byte[] out, int pos, long value) {
        out[pos] = (byte) (value >>> 56);
        out[pos + 1] = (byte) (value >>> 48);
        out[pos + 2] = (byte) (value >>> 40);
        out[pos + 3] = (byte) (value >>> 32);
        out[pos + 4] = (byte) (value >>> 24);
        out[pos + 5] = (byte) (value >>> 16);
        out[pos + 6] = (byte) (value >>> 8);
        out[pos + 7] = (byte) value;
    }

    private record V2Header(int entryCount, byte compression, int restartInterval, int uncompressedLen) {
    }

    private record DecodedEntryTail(KeyValueEntry entry, int nextPos) {
    }

    private static final class VarInt64Cursor {
        int pos;

        VarInt64Cursor(int pos) {
            this.pos = pos;
        }
    }
}
