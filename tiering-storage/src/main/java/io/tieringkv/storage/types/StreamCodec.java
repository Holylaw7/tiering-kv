package io.tieringkv.storage.types;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Stream 编码（ADR-0292/0300）：条目 + 消费组段（旧数据兼容）。 */
public final class StreamCodec {

    /** 流条目。 */
    public record Entry(long ms, long seq,
                        Map<ByteArrayKey, byte[]> fields) {
        public String id() {
            return ms + "-" + seq;
        }
    }

    /** 消费组（ADR-0300）。 */
    public record Group(String name, long lastMs, long lastSeq,
                        List<Pending> pending, int deadLetters) {
    }

    /** 未确认条目。 */
    public record Pending(long ms, long seq, String consumer) {
    }

    /** 解码结果。 */
    public record Decoded(List<Entry> entries,
                          List<Group> groups) {
    }

    private StreamCodec() {
    }

    public static byte[] encode(List<Entry> entries) {
        return encode(entries, List.of());
    }

    public static byte[] encode(List<Entry> entries,
                                List<Group> groups) {
        CodecBounds.checkCollectionWriteLimits(entries.size(), 0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(TypedValueCodec.encodeInt(entries.size()));
        for (Entry entry : entries) {
            writeLong(out, entry.ms());
            writeLong(out, entry.seq());
            out.writeBytes(TypedValueCodec.encodeInt(
                    entry.fields().size()));
            for (Map.Entry<ByteArrayKey, byte[]> field
                    : entry.fields().entrySet()) {
                writeBytes(out, field.getKey().data());
                writeBytes(out, field.getValue());
            }
        }
        out.writeBytes(TypedValueCodec.encodeInt(groups.size()));
        for (Group group : groups) {
            writeBytes(out, group.name().getBytes(
                    StandardCharsets.UTF_8));
            writeLong(out, group.lastMs());
            writeLong(out, group.lastSeq());
            out.writeBytes(TypedValueCodec.encodeInt(
                    group.pending().size()));
            for (Pending pending : group.pending()) {
                writeLong(out, pending.ms());
                writeLong(out, pending.seq());
                writeBytes(out, pending.consumer().getBytes(
                        StandardCharsets.UTF_8));
            }
            out.writeBytes(TypedValueCodec.encodeInt(
                    group.deadLetters()));
        }
        byte[] encoded = out.toByteArray();
        CodecBounds.checkCollectionWriteLimits(entries.size(), encoded.length);
        return encoded;
    }

    public static Decoded decodeAll(byte[] payload) {
        int count = CodecBounds.readCount(payload, 0, 20);
        int offset = 4;
        List<Entry> entries = new ArrayList<>(CodecBounds.initialCapacity(count));
        for (int i = 0; i < count; i++) {
            long ms = CodecBounds.readLong(payload, offset);
            offset += 8;
            long seq = CodecBounds.readLong(payload, offset);
            offset += 8;
            int fields = CodecBounds.readCount(payload, offset, 8);
            offset += 4;
            Map<ByteArrayKey, byte[]> map =
                    new LinkedHashMap<>(CodecBounds.initialCapacity(fields));
            for (int f = 0; f < fields; f++) {
                byte[] field = CodecBounds.readLengthPrefixedBytes(payload, offset);
                offset += 4 + field.length;
                byte[] value = CodecBounds.readLengthPrefixedBytes(payload, offset);
                offset += 4 + value.length;
                map.put(new ByteArrayKey(field), value);
            }
            entries.add(new Entry(ms, seq, map));
        }
        List<Group> groups = new ArrayList<>();
        if (offset < payload.length) {
            int groupCount = CodecBounds.readCount(payload, offset, 24);
            offset += 4;
            for (int g = 0; g < groupCount; g++) {
                byte[] nameBytes = CodecBounds.readLengthPrefixedBytes(payload, offset);
                offset += 4 + nameBytes.length;
                long lastMs = CodecBounds.readLong(payload, offset);
                offset += 8;
                long lastSeq = CodecBounds.readLong(payload, offset);
                offset += 8;
                int pendingCount = CodecBounds.readCount(payload, offset, 20);
                offset += 4;
                List<Pending> pending = new ArrayList<>(CodecBounds.initialCapacity(pendingCount));
                for (int p = 0; p < pendingCount; p++) {
                    long pMs = CodecBounds.readLong(payload, offset);
                    offset += 8;
                    long pSeq = CodecBounds.readLong(payload, offset);
                    offset += 8;
                    byte[] consumer = CodecBounds.readLengthPrefixedBytes(payload, offset);
                    offset += 4 + consumer.length;
                    pending.add(new Pending(pMs, pSeq,
                            new String(consumer,
                                    StandardCharsets.UTF_8)));
                }
                int deadLetters = 0;
                if (offset + 4 <= payload.length) {
                    deadLetters = CodecBounds.readInt(payload, offset);
                    offset += 4;
                }
                groups.add(new Group(new String(nameBytes,
                        StandardCharsets.UTF_8), lastMs, lastSeq,
                        pending, deadLetters));
            }
        }
        return new Decoded(entries, groups);
    }

    public static List<Entry> decode(byte[] payload) {
        return decodeAll(payload).entries();
    }

    private static void writeLong(ByteArrayOutputStream out,
                                  long value) {
        for (int i = 0; i < 8; i++) {
            out.write((byte) (value >>> (56 - i * 8)));
        }
    }

    private static void writeBytes(ByteArrayOutputStream out,
                                   byte[] bytes) {
        out.writeBytes(TypedValueCodec.encodeInt(bytes.length));
        out.writeBytes(bytes);
    }
}
