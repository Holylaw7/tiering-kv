package io.tieringkv.agentmemory.codec;

import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;

/**
 * K1 记忆记录二进制编解码器（零新 {@code ValueType}、向后可扩展、尾部独立 Embedding 段 + CRC32C）：
 * <pre>
 * [0..1]   magic = 'A','M' (严格避开 TypedValueCodec 'T','K' 保留前缀)
 * [2]      formatVersion = 1
 * [3..4]   flags (u16 BE): bit0=HAS_EMBEDDING, bit1=HAS_EXPIRES_AT, bit2=HAS_SESSION_ID,
 *                          bit3=HAS_IDEMPOTENCY_KEY, bit4=HAS_EXT_TLV (v7.4.1 预留)
 * [5]      kind (0=WORKING, 1=EPISODIC, 2=SEMANTIC, 3=PROFILE)
 * [6]      embeddingDtype (0=NONE, 1=FLOAT32_LE, 2=SQ8_RESERVED)
 * [7]      reserved = 0
 * [8..47]  recordVersion(i64) | createdAtMs(i64) | updatedAtMs(i64) | expiresAtMs(i64) | importanceBits(i64)
 * [48..]   u32+tenantId | u32+agentId | [u32+sessionId] | u32+recordId | [u32+idempotencyKey]
 *          | u32+text | u16(metaCount) + (u32+k, u32+v)*
 * [opt]    if HAS_EXT_TLV: u32(extTotalLen) + extBytes[extTotalLen]
 * [tail]   if HAS_EMBEDDING: u32(dim) | l2Norm(f64 BE) | float32[dim] (LE)
 * [end-4]  CRC32C (u32 BE, 覆盖 0..end-4)
 * </pre>
 */
public final class RecordCodec {

    public static final byte MAGIC_0 = 'A';
    public static final byte MAGIC_1 = 'M';
    public static final byte FORMAT_VERSION_V1 = 1;

    public static final int FLAG_HAS_EMBEDDING = 1 << 0;
    public static final int FLAG_HAS_EXPIRES_AT = 1 << 1;
    public static final int FLAG_HAS_SESSION_ID = 1 << 2;
    public static final int FLAG_HAS_IDEMPOTENCY_KEY = 1 << 3;
    public static final int FLAG_HAS_EXT_TLV = 1 << 4;
    private static final int KNOWN_FLAGS_MASK =
            FLAG_HAS_EMBEDDING | FLAG_HAS_EXPIRES_AT | FLAG_HAS_SESSION_ID
                    | FLAG_HAS_IDEMPOTENCY_KEY | FLAG_HAS_EXT_TLV;

    public static final byte DTYPE_NONE = 0;
    public static final byte DTYPE_FLOAT32_LE = 1;
    public static final byte DTYPE_SQ8_RESERVED = 2;

    private static final int HEADER_BYTES = 8;
    private static final int FIXED_NUMERICS_BYTES = 44; // 5*i64 + u32(embeddingDim)
    private static final int CRC_BYTES = 4;
    private static final int MIN_RECORD_BYTES = HEADER_BYTES + FIXED_NUMERICS_BYTES + CRC_BYTES;
    private static final int MAX_STRING_BYTES = 64 * 1024;
    private static final int MAX_EXT_BYTES = 64 * 1024;

    private RecordCodec() {
    }

    /** 轻量头部视图（供 IB-2 启动头扫描零向量/零正文分配统计，同时还原维度与 E1/E4 slot 演化元数据）。 */
    public record RecordHeader(
            String tenantId,
            String agentId,
            String recordId,
            long version,
            long expiresAtMillis,
            boolean hasEmbedding,
            int embeddingDim,
            String slotKey,
            String supersedesId,
            String supersededById) {

        public RecordHeader(
                String tenantId,
                String agentId,
                String recordId,
                long version,
                long expiresAtMillis,
                boolean hasEmbedding,
                int embeddingDim) {
            this(tenantId, agentId, recordId, version, expiresAtMillis, hasEmbedding, embeddingDim,
                    null, null, null);
        }

        public boolean isExpiredAt(long nowMillis) {
            return expiresAtMillis != MemoryRecord.NO_EXPIRY && expiresAtMillis <= nowMillis;
        }

        public boolean isSuperseded() {
            return supersededById != null && !supersededById.isEmpty();
        }
    }

    public static byte[] encode(MemoryRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("record required");
        }
        // E1 护栏 2：extTlvEntries 为空时绝不设置 FLAG_HAS_EXT_TLV，确保与 AM v1 黄金字节 100% 字节级一致
        byte[] ext = record.hasExtTlv() ? RecordTlv.encode(record.extTlvEntries()) : null;
        return encodeWithExtension(record, ext);
    }

    /** 支持写入可选结构化 TLV 扩展块（E1；非空时校验 TLV 帧格式）。 */
    public static byte[] encodeWithExtension(MemoryRecord record, byte[] extTlvBytes) {
        if (record == null) {
            throw new IllegalArgumentException("record required");
        }
        if (extTlvBytes != null && extTlvBytes.length > 0) {
            if (extTlvBytes.length > MAX_EXT_BYTES) {
                throw new IllegalArgumentException("extension block exceeds max bytes: " + extTlvBytes.length);
            }
            RecordTlv.validateFraming(extTlvBytes, 0, extTlvBytes.length);
        }
        byte[] tenantBytes = record.scope().tenantId().getBytes(StandardCharsets.UTF_8);
        byte[] agentBytes = record.scope().agentId().getBytes(StandardCharsets.UTF_8);
        byte[] sessionBytes = record.scope().sessionId() == null
                ? null : record.scope().sessionId().getBytes(StandardCharsets.UTF_8);
        byte[] idBytes = record.id().getBytes(StandardCharsets.UTF_8);
        byte[] idemBytes = record.idempotencyKey() == null
                ? null : record.idempotencyKey().getBytes(StandardCharsets.UTF_8);
        byte[] textBytes = record.text().getBytes(StandardCharsets.UTF_8);

        Map<String, String> meta = record.metadata();
        if (meta.size() > MemoryLimits.MAX_METADATA_ENTRIES) {
            throw new IllegalArgumentException("metadata entry count exceeds limit: " + meta.size());
        }
        byte[][] metaKeys = new byte[meta.size()][];
        byte[][] metaVals = new byte[meta.size()][];
        int metaBytesTotal = 2; // u16 count
        int idx = 0;
        for (Map.Entry<String, String> e : meta.entrySet()) {
            byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] v = e.getValue().getBytes(StandardCharsets.UTF_8);
            metaKeys[idx] = k;
            metaVals[idx] = v;
            metaBytesTotal += 4 + k.length + 4 + v.length;
            idx++;
        }

        int flags = 0;
        boolean hasEmbedding = record.hasEmbedding();
        if (hasEmbedding) {
            flags |= FLAG_HAS_EMBEDDING;
        }
        if (record.expiresAtMillis() != MemoryRecord.NO_EXPIRY) {
            flags |= FLAG_HAS_EXPIRES_AT;
        }
        if (sessionBytes != null) {
            flags |= FLAG_HAS_SESSION_ID;
        }
        if (idemBytes != null) {
            flags |= FLAG_HAS_IDEMPOTENCY_KEY;
        }
        boolean hasExt = extTlvBytes != null && extTlvBytes.length > 0;
        if (hasExt) {
            if (extTlvBytes.length > MAX_EXT_BYTES) {
                throw new IllegalArgumentException("extension block exceeds max bytes: " + extTlvBytes.length);
            }
            flags |= FLAG_HAS_EXT_TLV;
        }

        int dim = record.embeddingDim();
        int totalLen = HEADER_BYTES + FIXED_NUMERICS_BYTES
                + (4 + tenantBytes.length)
                + (4 + agentBytes.length)
                + (sessionBytes == null ? 0 : 4 + sessionBytes.length)
                + (4 + idBytes.length)
                + (idemBytes == null ? 0 : 4 + idemBytes.length)
                + (4 + textBytes.length)
                + metaBytesTotal
                + (hasExt ? 4 + extTlvBytes.length : 0)
                + (hasEmbedding ? 4 + 8 + dim * 4 : 0)
                + CRC_BYTES;

        byte[] out = new byte[totalLen];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN);
        buf.put(MAGIC_0);
        buf.put(MAGIC_1);
        buf.put(FORMAT_VERSION_V1);
        buf.putShort((short) flags);
        buf.put(record.kind().code());
        buf.put(hasEmbedding ? DTYPE_FLOAT32_LE : DTYPE_NONE);
        buf.put((byte) 0);

        buf.putLong(record.version());
        buf.putLong(record.createdAtMillis());
        buf.putLong(record.updatedAtMillis());
        buf.putLong(record.expiresAtMillis());
        buf.putLong(Double.doubleToRawLongBits(record.importance()));
        buf.putInt(dim);

        putBytes(buf, tenantBytes);
        putBytes(buf, agentBytes);
        if (sessionBytes != null) {
            putBytes(buf, sessionBytes);
        }
        putBytes(buf, idBytes);
        if (idemBytes != null) {
            putBytes(buf, idemBytes);
        }
        putBytes(buf, textBytes);
        buf.putShort((short) metaKeys.length);
        for (int i = 0; i < metaKeys.length; i++) {
            putBytes(buf, metaKeys[i]);
            putBytes(buf, metaVals[i]);
        }
        if (hasExt) {
            buf.putInt(extTlvBytes.length);
            buf.put(extTlvBytes);
        }
        if (hasEmbedding) {
            buf.putInt(dim);
            buf.putLong(Double.doubleToRawLongBits(record.embeddingNorm()));
            ByteBuffer le = buf.slice().order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < dim; i++) {
                le.putFloat(record.embeddingAt(i));
            }
            buf.position(buf.position() + dim * 4);
        }
        int crcPos = buf.position();
        if (crcPos != totalLen - CRC_BYTES) {
            throw new IllegalStateException("encoded length mismatch");
        }
        buf.putInt(computeCrc32c(out, 0, crcPos));
        return out;
    }

    /** 完整解码记录；{@code includeEmbedding=false} 时跳过尾部向量数组分配与解码。 */
    public static MemoryRecord decode(byte[] raw, boolean includeEmbedding) {
        int payloadEnd = verifyEnvelopeAndCrc(raw);
        ByteBuffer buf = ByteBuffer.wrap(raw, 0, payloadEnd).order(ByteOrder.BIG_ENDIAN);
        buf.position(3); // skip magic(2) + version(1)
        int flags = buf.getShort() & 0xFFFF;
        if ((flags & ~KNOWN_FLAGS_MASK) != 0) {
            throw new CorruptRecordException("unsupported flags bits: 0x" + Integer.toHexString(flags));
        }
        MemoryKind kind;
        try {
            kind = MemoryKind.fromCode(buf.get());
        } catch (IllegalArgumentException ex) {
            throw new CorruptRecordException("invalid kind code", ex);
        }
        byte dtype = buf.get();
        buf.get(); // reserved

        long version = buf.getLong();
        long createdAtMs = buf.getLong();
        long updatedAtMs = buf.getLong();
        long expiresAtMs = buf.getLong();
        double importance = Double.longBitsToDouble(buf.getLong());
        int headerDim = buf.getInt();
        if (version < 1L || !Double.isFinite(importance) || importance < 0.0 || importance > 1.0
                || headerDim < 0 || headerDim > MemoryLimits.MAX_EMBEDDING_DIM) {
            throw new CorruptRecordException("invalid numeric header values");
        }

        String tenantId = readString(buf, MemoryScope.MAX_ID_LENGTH * 4);
        String agentId = readString(buf, MemoryScope.MAX_ID_LENGTH * 4);
        String sessionId = (flags & FLAG_HAS_SESSION_ID) != 0
                ? readString(buf, MemoryScope.MAX_ID_LENGTH * 4) : null;
        String recordId = readString(buf, MemoryScope.MAX_ID_LENGTH * 4);
        String idemKey = (flags & FLAG_HAS_IDEMPOTENCY_KEY) != 0
                ? readString(buf, MemoryLimits.MAX_IDEMPOTENCY_KEY_CHARS * 4) : null;
        String text = readString(buf, MAX_STRING_BYTES);

        requireRemaining(buf, 2);
        int metaCount = buf.getShort() & 0xFFFF;
        if (metaCount > MemoryLimits.MAX_METADATA_ENTRIES) {
            throw new CorruptRecordException("metadata count exceeds limit: " + metaCount);
        }
        Map<String, String> metadata = metaCount == 0
                ? Map.of() : new LinkedHashMap<>(Math.min(metaCount, 64));
        for (int i = 0; i < metaCount; i++) {
            String k = readString(buf, MemoryLimits.MAX_METADATA_BYTES);
            String v = readString(buf, MemoryLimits.MAX_METADATA_BYTES);
            metadata.put(k, v);
        }

        List<RecordTlv.Entry> extTlvEntries = List.of();
        if ((flags & FLAG_HAS_EXT_TLV) != 0) {
            requireRemaining(buf, 4);
            int extLen = buf.getInt();
            if (extLen < 0 || extLen > MAX_EXT_BYTES) {
                throw new CorruptRecordException("invalid extension block length: " + extLen);
            }
            requireRemaining(buf, extLen);
            // E1：解析结构化 TLV，按原顺序无损保留非关键条目，遇未知 critical tag (>= 0x8000) Fail-Closed 拒收
            extTlvEntries = RecordTlv.decode(raw, buf.arrayOffset() + buf.position(), extLen);
            buf.position(buf.position() + extLen);
        }

        float[] embedding = null;
        double embeddingNorm = 0.0;
        if ((flags & FLAG_HAS_EMBEDDING) != 0) {
            if (dtype != DTYPE_FLOAT32_LE) {
                throw new CorruptRecordException("unsupported embedding dtype: " + dtype);
            }
            requireRemaining(buf, 12);
            int dim = buf.getInt();
            if (dim < 1 || dim > MemoryLimits.MAX_EMBEDDING_DIM) {
                throw new CorruptRecordException("invalid embedding dimension: " + dim);
            }
            // AM-P2-09: 严格校验头部 embeddingDim 与尾部 dim 一致，防止畸形载荷污染 namespace 维度
            if (dim != headerDim) {
                throw new CorruptRecordException(
                        "header embeddingDim " + headerDim + " does not match tail dim " + dim);
            }
            embeddingNorm = Double.longBitsToDouble(buf.getLong());
            if (!Double.isFinite(embeddingNorm) || embeddingNorm < 0.0) {
                throw new CorruptRecordException("invalid embedding norm");
            }
            long vecBytes = (long) dim * 4L;
            requireRemaining(buf, vecBytes);
            ByteBuffer le = buf.slice().order(ByteOrder.LITTLE_ENDIAN);
            if (includeEmbedding) {
                embedding = new float[dim];
                for (int i = 0; i < dim; i++) {
                    float v = le.getFloat();
                    if (!Float.isFinite(v)) {
                        throw new CorruptRecordException("non-finite embedding element");
                    }
                    embedding[i] = v;
                }
            } else {
                // includeEmbedding=false 时仍做零分配有限性校验，与完整解码保持严格一致
                for (int i = 0; i < dim; i++) {
                    if (!Float.isFinite(le.getFloat())) {
                        throw new CorruptRecordException("non-finite embedding element");
                    }
                }
            }
            buf.position(buf.position() + (int) vecBytes);
        } else if (headerDim != 0 || dtype != DTYPE_NONE) {
            throw new CorruptRecordException("unexpected embedding metadata when HAS_EMBEDDING flag is unset");
        }

        if (buf.hasRemaining()) {
            throw new CorruptRecordException("unexpected trailing bytes: " + buf.remaining());
        }

        MemoryScope scope;
        MemoryKey key;
        try {
            scope = new MemoryScope(tenantId, agentId, sessionId);
            key = new MemoryKey(scope, recordId);
        } catch (IllegalArgumentException ex) {
            throw new CorruptRecordException("invalid scope or record id in stored payload", ex);
        }

        return MemoryRecord.fromOwnedEmbedding(
                key, kind, text, embedding, embeddingNorm, metadata,
                importance, createdAtMs, updatedAtMs, expiresAtMs, version, idemKey, extTlvEntries);
    }

    /**
     * 轻量头解码（IB-2 启动统计扫描专用）：验证魔数/版本/CRC32C 后仅解固定头与 scope/id，
     * 彻底跳过 text、metadata 与尾部 embedding 数组分配。
     */
    public static RecordHeader decodeHeaderOnly(byte[] raw) {
        int payloadEnd = verifyEnvelopeAndCrc(raw);
        ByteBuffer buf = ByteBuffer.wrap(raw, 0, payloadEnd).order(ByteOrder.BIG_ENDIAN);
        buf.position(3);
        int flags = buf.getShort() & 0xFFFF;
        if ((flags & ~KNOWN_FLAGS_MASK) != 0) {
            throw new CorruptRecordException("unsupported flags bits: 0x" + Integer.toHexString(flags));
        }
        buf.position(HEADER_BYTES);
        long version = buf.getLong();
        buf.getLong(); // createdAtMs
        buf.getLong(); // updatedAtMs
        long expiresAtMs = buf.getLong();
        buf.getLong(); // importanceBits
        int embeddingDim = buf.getInt();
        if (embeddingDim < 0 || embeddingDim > MemoryLimits.MAX_EMBEDDING_DIM) {
            throw new CorruptRecordException("invalid embeddingDim in header: " + embeddingDim);
        }

        String tenantId = readString(buf, MemoryScope.MAX_ID_LENGTH * 4);
        String agentId = readString(buf, MemoryScope.MAX_ID_LENGTH * 4);
        if ((flags & FLAG_HAS_SESSION_ID) != 0) {
            skipLengthPrefixed(buf, MemoryScope.MAX_ID_LENGTH * 4);
        }
        String recordId = readString(buf, MemoryScope.MAX_ID_LENGTH * 4);
        String slotKey = null;
        String supersedesId = null;
        String supersededById = null;
        if ((flags & FLAG_HAS_EXT_TLV) != 0) {
            if ((flags & FLAG_HAS_IDEMPOTENCY_KEY) != 0) {
                skipLengthPrefixed(buf, MemoryLimits.MAX_IDEMPOTENCY_KEY_CHARS * 4);
            }
            // 零正文/零 metadata 分配跳过，仅在存在 HAS_EXT_TLV 时解码扩展头，绝不触碰尾部 embedding
            skipLengthPrefixed(buf, MAX_STRING_BYTES);
            requireRemaining(buf, 2);
            int metaCount = buf.getShort() & 0xFFFF;
            if (metaCount > MemoryLimits.MAX_METADATA_ENTRIES) {
                throw new CorruptRecordException("metadata count exceeds limit: " + metaCount);
            }
            for (int i = 0; i < metaCount; i++) {
                skipLengthPrefixed(buf, MemoryLimits.MAX_METADATA_BYTES);
                skipLengthPrefixed(buf, MemoryLimits.MAX_METADATA_BYTES);
            }
            requireRemaining(buf, 4);
            int extLen = buf.getInt();
            if (extLen < 0 || extLen > MAX_EXT_BYTES) {
                throw new CorruptRecordException("invalid extension block length: " + extLen);
            }
            requireRemaining(buf, extLen);
            List<RecordTlv.Entry> tlvEntries = RecordTlv.decode(raw, buf.arrayOffset() + buf.position(), extLen);
            slotKey = RecordTlv.extractUtf8Tag(tlvEntries, RecordTlv.TAG_SLOT_KEY);
            supersedesId = RecordTlv.extractUtf8Tag(tlvEntries, RecordTlv.TAG_SUPERSEDES_ID);
            supersededById = RecordTlv.extractUtf8Tag(tlvEntries, RecordTlv.TAG_SUPERSEDED_BY_ID);
        }
        return new RecordHeader(
                tenantId, agentId, recordId, version, expiresAtMs,
                (flags & FLAG_HAS_EMBEDDING) != 0, embeddingDim,
                slotKey, supersedesId, supersededById);
    }

    private static int verifyEnvelopeAndCrc(byte[] raw) {
        if (raw == null || raw.length < MIN_RECORD_BYTES) {
            throw new CorruptRecordException("truncated K1 record payload");
        }
        if (raw[0] != MAGIC_0 || raw[1] != MAGIC_1) {
            throw new CorruptRecordException("invalid K1 record magic");
        }
        if (raw[2] != FORMAT_VERSION_V1) {
            throw new CorruptRecordException("unsupported K1 record format version: " + (raw[2] & 0xFF));
        }
        int payloadEnd = raw.length - CRC_BYTES;
        int expectedCrc = ((raw[payloadEnd] & 0xFF) << 24)
                | ((raw[payloadEnd + 1] & 0xFF) << 16)
                | ((raw[payloadEnd + 2] & 0xFF) << 8)
                | (raw[payloadEnd + 3] & 0xFF);
        int actualCrc = computeCrc32c(raw, 0, payloadEnd);
        if (expectedCrc != actualCrc) {
            throw new CorruptRecordException("K1 record CRC32C checksum mismatch");
        }
        return payloadEnd;
    }

    private static void putBytes(ByteBuffer buf, byte[] bytes) {
        buf.putInt(bytes.length);
        buf.put(bytes);
    }

    private static String readString(ByteBuffer buf, int maxLen) {
        requireRemaining(buf, 4);
        int len = buf.getInt();
        if (len < 0 || len > maxLen) {
            throw new CorruptRecordException("invalid string field length: " + len);
        }
        requireRemaining(buf, len);
        String result = new String(buf.array(), buf.arrayOffset() + buf.position(), len, StandardCharsets.UTF_8);
        buf.position(buf.position() + len);
        return result;
    }

    private static void skipLengthPrefixed(ByteBuffer buf, int maxLen) {
        requireRemaining(buf, 4);
        int len = buf.getInt();
        if (len < 0 || len > maxLen) {
            throw new CorruptRecordException("invalid length prefix: " + len);
        }
        requireRemaining(buf, len);
        buf.position(buf.position() + len);
    }

    private static void requireRemaining(ByteBuffer buf, long needed) {
        if (needed < 0L || buf.remaining() < needed) {
            throw new CorruptRecordException(
                    "truncated payload: needed=" + needed + " remaining=" + buf.remaining());
        }
    }

    private static int computeCrc32c(byte[] data, int offset, int length) {
        CRC32C crc = new CRC32C();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }
}
