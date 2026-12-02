package io.tieringkv.storage.snapshot;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 零第三方依赖的 {@link SnapshotManifest} 确定性 JSON 编解码器（ADR-0376）。
 */
public final class SnapshotManifestCodec {

    private SnapshotManifestCodec() {
    }

    public static String encode(SnapshotManifest m) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\n");
        sb.append("  \"formatVersion\": ").append(m.formatVersion()).append(",\n");
        sb.append("  \"snapshotId\": ").append(quote(m.snapshotId())).append(",\n");
        sb.append("  \"createdAtEpochMillis\": ").append(m.createdAtEpochMillis()).append(",\n");
        sb.append("  \"clearEpoch\": ").append(m.clearEpoch()).append(",\n");
        sb.append("  \"walShardCount\": ").append(m.walShardCount()).append(",\n");
        sb.append("  \"walPositions\": [");
        for (int i = 0; i < m.walPositions().size(); i++) {
            SnapshotManifest.WalShardPosition p = m.walPositions().get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\n    {\"shardId\": ").append(p.shardId())
                    .append(", \"sequence\": ").append(p.sequence())
                    .append(", \"offset\": ").append(p.offset()).append('}');
        }
        if (!m.walPositions().isEmpty()) {
            sb.append("\n  ");
        }
        sb.append("],\n");
        sb.append("  \"barrierDurationMicros\": ").append(m.barrierDurationMicros()).append(",\n");
        sb.append("  \"totalDurationMillis\": ").append(m.totalDurationMillis()).append(",\n");
        sb.append("  \"memTableEntries\": ").append(m.memTableEntries()).append(",\n");
        sb.append("  \"coldTableCount\": ").append(m.coldTableCount()).append(",\n");
        sb.append("  \"coldPendingEntries\": ").append(m.coldPendingEntries()).append(",\n");
        sb.append("  \"vectorCollections\": [");
        for (int i = 0; i < m.vectorCollections().size(); i++) {
            SnapshotManifest.VectorCollectionEntry v = m.vectorCollections().get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\n    {\"name\": ").append(quote(v.name()))
                    .append(", \"entries\": ").append(v.entries())
                    .append(", \"dim\": ").append(v.dim())
                    .append(", \"file\": ").append(quote(v.file())).append('}');
        }
        if (!m.vectorCollections().isEmpty()) {
            sb.append("\n  ");
        }
        sb.append("],\n");
        sb.append("  \"files\": [");
        for (int i = 0; i < m.files().size(); i++) {
            SnapshotManifest.FileChecksum f = m.files().get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\n    {\"path\": ").append(quote(f.path()))
                    .append(", \"sizeBytes\": ").append(f.sizeBytes())
                    .append(", \"sha256\": ").append(quote(f.sha256())).append('}');
        }
        if (!m.files().isEmpty()) {
            sb.append("\n  ");
        }
        sb.append("]\n");
        sb.append("}\n");
        return sb.toString();
    }

    public static void write(Path targetFile, SnapshotManifest manifest) throws IOException {
        byte[] bytes = encode(manifest).getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(targetFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer src = ByteBuffer.wrap(bytes);
            while (src.hasRemaining()) {
                ch.write(src);
            }
            ch.force(true);
        }
    }

    public static SnapshotManifest read(Path manifestFile) throws IOException {
        String raw = Files.readString(manifestFile, StandardCharsets.UTF_8);
        return decode(raw);
    }

    public static SnapshotManifest decode(String json) throws IOException {
        if (json == null || json.isBlank()) {
            throw new IOException("empty snapshot manifest");
        }
        JsonParser parser = new JsonParser(json);
        Map<String, Object> root = parser.parseRootObject();
        int formatVersion = requireInt(root, "formatVersion");
        String snapshotId = requireString(root, "snapshotId");
        long createdAt = requireLong(root, "createdAtEpochMillis");
        long clearEpoch = requireLong(root, "clearEpoch");
        int walShardCount = requireInt(root, "walShardCount");
        long barrierUs = requireLong(root, "barrierDurationMicros");
        long totalMs = requireLong(root, "totalDurationMillis");
        int memEntries = requireInt(root, "memTableEntries");
        int coldTables = requireInt(root, "coldTableCount");
        int coldPending = requireInt(root, "coldPendingEntries");

        List<SnapshotManifest.WalShardPosition> positions = new ArrayList<>();
        for (Map<String, Object> item : requireObjectList(root, "walPositions")) {
            positions.add(new SnapshotManifest.WalShardPosition(
                    requireInt(item, "shardId"),
                    requireLong(item, "sequence"),
                    requireLong(item, "offset")));
        }

        List<SnapshotManifest.VectorCollectionEntry> vectors = new ArrayList<>();
        for (Map<String, Object> item : requireObjectList(root, "vectorCollections")) {
            vectors.add(new SnapshotManifest.VectorCollectionEntry(
                    requireString(item, "name"),
                    requireInt(item, "entries"),
                    requireInt(item, "dim"),
                    requireString(item, "file")));
        }

        List<SnapshotManifest.FileChecksum> files = new ArrayList<>();
        for (Map<String, Object> item : requireObjectList(root, "files")) {
            files.add(new SnapshotManifest.FileChecksum(
                    requireString(item, "path"),
                    requireLong(item, "sizeBytes"),
                    requireString(item, "sha256")));
        }

        return new SnapshotManifest(
                formatVersion, snapshotId, createdAt, clearEpoch, walShardCount,
                positions, barrierUs, totalMs, memEntries, coldTables, coldPending,
                vectors, files);
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String requireString(Map<String, Object> map, String key) throws IOException {
        Object val = map.get(key);
        if (!(val instanceof String s)) {
            throw new IOException("missing or invalid string field: " + key);
        }
        return s;
    }

    private static long requireLong(Map<String, Object> map, String key) throws IOException {
        Object val = map.get(key);
        if (!(val instanceof Long n)) {
            throw new IOException("missing or invalid integer field: " + key);
        }
        return n;
    }

    private static int requireInt(Map<String, Object> map, String key) throws IOException {
        long val = requireLong(map, key);
        if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
            throw new IOException("integer field out of range: " + key);
        }
        return (int) val;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> requireObjectList(Map<String, Object> map, String key)
            throws IOException {
        Object val = map.get(key);
        if (!(val instanceof List<?> raw)) {
            throw new IOException("missing or invalid array field: " + key);
        }
        List<Map<String, Object>> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof Map<?, ?> obj)) {
                throw new IOException("expected object in array: " + key);
            }
            out.add((Map<String, Object>) obj);
        }
        return out;
    }

    private static final class JsonParser {
        private final String src;
        private int pos;

        private JsonParser(String src) {
            this.src = src;
        }

        Map<String, Object> parseRootObject() throws IOException {
            skipWhitespace();
            Map<String, Object> obj = parseObject();
            skipWhitespace();
            if (pos != src.length()) {
                throw new IOException("trailing content in snapshot manifest at pos " + pos);
            }
            return obj;
        }

        private Map<String, Object> parseObject() throws IOException {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                char next = peek();
                if (next == ',') {
                    pos++;
                } else if (next == '}') {
                    pos++;
                    return map;
                } else {
                    throw new IOException("expected ',' or '}' at pos " + pos);
                }
            }
        }

        private List<Object> parseArray() throws IOException {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWhitespace();
                list.add(parseValue());
                skipWhitespace();
                char next = peek();
                if (next == ',') {
                    pos++;
                } else if (next == ']') {
                    pos++;
                    return list;
                } else {
                    throw new IOException("expected ',' or ']' at pos " + pos);
                }
            }
        }

        private Object parseValue() throws IOException {
            char c = peek();
            if (c == '{') {
                return parseObject();
            }
            if (c == '[') {
                return parseArray();
            }
            if (c == '"') {
                return parseString();
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseLong();
            }
            if (src.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (src.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (src.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new IOException("unexpected JSON token at pos " + pos);
        }

        private String parseString() throws IOException {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IOException("unterminated escape at pos " + pos);
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw new IOException("invalid unicode escape at pos " + pos);
                            }
                            String hex = src.substring(pos, pos + 4);
                            pos += 4;
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException ex) {
                                throw new IOException("invalid unicode escape: \\u" + hex, ex);
                            }
                        }
                        default -> throw new IOException("invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IOException("unterminated string in snapshot manifest");
        }

        private Long parseLong() throws IOException {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= src.length() || src.charAt(pos) < '0' || src.charAt(pos) > '9') {
                throw new IOException("invalid number at pos " + start);
            }
            while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                pos++;
            }
            String token = src.substring(start, pos);
            try {
                return Long.parseLong(token);
            } catch (NumberFormatException ex) {
                throw new IOException("integer out of range: " + token, ex);
            }
        }

        private void skipWhitespace() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private char peek() throws IOException {
            if (pos >= src.length()) {
                throw new IOException("unexpected EOF in snapshot manifest");
            }
            return src.charAt(pos);
        }

        private void expect(char expected) throws IOException {
            char actual = peek();
            if (actual != expected) {
                throw new IOException("expected '" + expected + "' at pos " + pos + ", got '" + actual + "'");
            }
            pos++;
        }
    }
}
