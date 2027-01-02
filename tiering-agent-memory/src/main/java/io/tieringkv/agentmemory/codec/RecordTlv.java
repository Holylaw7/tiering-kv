package io.tieringkv.agentmemory.codec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * K1 记录 {@code HAS_EXT_TLV} 扩展块的结构化 TLV 编解码器与冻结 tag 号段注册表（v7.4.0 MVP-2 / E1）：
 * <pre>
 * Repeated entry until extTotalLen:
 *   [0..1]   tag (u16 BE, 0x0000..0xFFFF)
 *   [2..5]   len (u32 BE, >= 0)
 *   [6..6+len-1] value[len]
 * </pre>
 * <ul>
 *   <li>{@code 0x0000..0x00FF}：测试/保留；</li>
 *   <li>{@code 0x0100..0x01FF}：身份与演化（预留 {@code 0x0101 slot_key}、{@code 0x0102 supersedes_id}）；</li>
 *   <li>{@code 0x0200..0x02FF}：检索注解；</li>
 *   <li>{@code 0x0300..0x03FF}：consolidate 派生谱系；</li>
 *   <li>{@code 0x0400..0x7FFF}：未来非关键可选扩展（未知 tag 按原顺序无损往返保留）；</li>
 *   <li>{@code 0x8000..0xFFFF}：关键（critical）扩展位，解码端遇到未知 critical tag 必须 Fail-Closed 抛出
 *       {@link CorruptRecordException}。</li>
 * </ul>
 */
public final class RecordTlv {

    public static final int MAX_TOTAL_BYTES = 64 * 1024;
    public static final int MAX_ENTRIES = 64;
    public static final int ENTRY_HEADER_BYTES = 6; // u16 tag + u32 len

    public static final int TAG_TEST_RESERVED_MIN = 0x0000;
    public static final int TAG_TEST_RESERVED_MAX = 0x00FF;

    public static final int TAG_IDENTITY_MIN = 0x0100;
    public static final int TAG_SLOT_KEY = 0x0101;
    public static final int TAG_SUPERSEDES_ID = 0x0102;
    public static final int TAG_IDENTITY_MAX = 0x01FF;

    public static final int TAG_RETRIEVAL_MIN = 0x0200;
    public static final int TAG_RETRIEVAL_MAX = 0x02FF;

    public static final int TAG_CONSOLIDATION_MIN = 0x0300;
    public static final int TAG_CONSOLIDATION_MAX = 0x03FF;

    public static final int TAG_OPTIONAL_FUTURE_MIN = 0x0400;
    public static final int TAG_OPTIONAL_FUTURE_MAX = 0x7FFF;

    public static final int CRITICAL_TAG_MASK = 0x8000;

    private RecordTlv() {
    }

    /** 不可变 TLV 条目（保留精确 tag 与防御拷贝后的原始字节值）。 */
    public static final class Entry {
        private final int tag;
        private final byte[] value;

        public Entry(int tag, byte[] value) {
            if (tag < 0 || tag > 0xFFFF) {
                throw new IllegalArgumentException("TLV tag out of u16 range: " + tag);
            }
            this.tag = tag;
            this.value = value == null ? new byte[0] : value.clone();
        }

        private Entry(int tag, byte[] ownedValue, boolean owned) {
            this.tag = tag;
            this.value = owned ? ownedValue : ownedValue.clone();
        }

        static Entry fromOwned(int tag, byte[] ownedValue) {
            return new Entry(tag, ownedValue, true);
        }

        public int tag() {
            return tag;
        }

        public boolean isCritical() {
            return RecordTlv.isCriticalTag(tag);
        }

        public int valueLength() {
            return value.length;
        }

        public byte[] valueCopy() {
            return value.clone();
        }

        void writeTo(ByteBuffer buf) {
            buf.putShort((short) tag);
            buf.putInt(value.length);
            buf.put(value);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Entry other)) {
                return false;
            }
            return tag == other.tag && Arrays.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return 31 * Integer.hashCode(tag) + Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            return "TlvEntry{tag=0x" + Integer.toHexString(tag) + ", len=" + value.length + "}";
        }
    }

    public static boolean isCriticalTag(int tag) {
        return (tag & CRITICAL_TAG_MASK) != 0;
    }

    /** 将有序 TLV 条目列表编码为扩展块字节；空列表返回 {@code null}（确保绝不置位 {@code FLAG_HAS_EXT_TLV}）。 */
    public static byte[] encode(List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        if (entries.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("TLV entry count exceeds limit: " + entries.size());
        }
        long total = 0L;
        for (Entry e : entries) {
            if (e == null) {
                throw new IllegalArgumentException("TLV entry must not be null");
            }
            total += ENTRY_HEADER_BYTES + (long) e.valueLength();
            if (total > MAX_TOTAL_BYTES) {
                throw new IllegalArgumentException("TLV extension block exceeds max bytes: " + total);
            }
        }
        byte[] out = new byte[(int) total];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN);
        for (Entry e : entries) {
            e.writeTo(buf);
        }
        return out;
    }

    /**
     * 解码并校验 TLV 扩展块：按原顺序保留全部非关键条目（含未知 {@code < 0x8000} tag），
     * 遇格式截断、越界或未知关键（critical, {@code >= 0x8000}）tag 立即抛出 {@link CorruptRecordException}。
     */
    public static List<Entry> decode(byte[] raw, int offset, int length) {
        return parseInternal(raw, offset, length, true);
    }

    /** 仅校验 TLV 帧结构合法性（供编码辅助方法与关键 tag 负向测试使用）。 */
    public static void validateFraming(byte[] raw, int offset, int length) {
        parseInternal(raw, offset, length, false);
    }

    private static List<Entry> parseInternal(byte[] raw, int offset, int length, boolean rejectUnknownCritical) {
        if (raw == null || offset < 0 || length < 0 || offset > raw.length - length) {
            throw new CorruptRecordException("invalid TLV slice bounds");
        }
        if (length == 0) {
            return List.of();
        }
        if (length > MAX_TOTAL_BYTES) {
            throw new CorruptRecordException("TLV extension block exceeds max bytes: " + length);
        }
        ByteBuffer buf = ByteBuffer.wrap(raw, offset, length).order(ByteOrder.BIG_ENDIAN);
        List<Entry> entries = new ArrayList<>(4);
        while (buf.hasRemaining()) {
            if (entries.size() >= MAX_ENTRIES) {
                throw new CorruptRecordException("TLV entry count exceeds limit: " + MAX_ENTRIES);
            }
            if (buf.remaining() < ENTRY_HEADER_BYTES) {
                throw new CorruptRecordException("truncated TLV entry header");
            }
            int tag = buf.getShort() & 0xFFFF;
            int valLen = buf.getInt();
            if (valLen < 0 || valLen > buf.remaining()) {
                throw new CorruptRecordException("invalid TLV entry length: " + valLen);
            }
            if (rejectUnknownCritical && isCriticalTag(tag)) {
                throw new CorruptRecordException("unsupported critical TLV tag: 0x" + Integer.toHexString(tag));
            }
            byte[] val = new byte[valLen];
            buf.get(val);
            entries.add(Entry.fromOwned(tag, val));
        }
        return List.copyOf(entries);
    }
}
