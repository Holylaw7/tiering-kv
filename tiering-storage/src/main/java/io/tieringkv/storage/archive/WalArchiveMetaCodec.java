package io.tieringkv.storage.archive;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 零第三方依赖的 {@link WalArchiveSegmentMeta} 确定性 JSON 编解码器（ADR-0377）。
 */
public final class WalArchiveMetaCodec {

    private WalArchiveMetaCodec() {
    }

    public static String encode(WalArchiveSegmentMeta m) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        sb.append("  \"formatVersion\": ").append(m.formatVersion()).append(",\n");
        sb.append("  \"shardCount\": ").append(m.shardCount()).append(",\n");
        sb.append("  \"shardId\": ").append(m.shardId()).append(",\n");
        sb.append("  \"sequence\": ").append(m.sequence()).append(",\n");
        sb.append("  \"logicalBytes\": ").append(m.logicalBytes()).append(",\n");
        sb.append("  \"recordCount\": ").append(m.recordCount()).append(",\n");
        sb.append("  \"minTimestampMillis\": ").append(m.minTimestampMillis()).append(",\n");
        sb.append("  \"maxTimestampMillis\": ").append(m.maxTimestampMillis()).append(",\n");
        sb.append("  \"minClearEpoch\": ").append(m.minClearEpoch()).append(",\n");
        sb.append("  \"maxClearEpoch\": ").append(m.maxClearEpoch()).append(",\n");
        sb.append("  \"clearEpochs\": [");
        for (int i = 0; i < m.clearEpochs().size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(m.clearEpochs().get(i));
        }
        sb.append("],\n");
        sb.append("  \"sha256\": ").append(quote(m.sha256())).append(",\n");
        sb.append("  \"archivedAtEpochMillis\": ").append(m.archivedAtEpochMillis()).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    public static void writeToStore(ArchiveStore store, WalArchiveSegmentMeta meta) throws IOException {
        byte[] bytes = encode(meta).getBytes(StandardCharsets.UTF_8);
        String metaSha = sha256Hex(bytes);
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            store.putObject(meta.metaObjectKey(), in, bytes.length, metaSha);
        }
    }

    public static WalArchiveSegmentMeta readFromStore(ArchiveStore store, String metaKey) throws IOException {
        try (InputStream in = store.openObject(metaKey)) {
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return decode(raw);
        }
    }

    public static WalArchiveSegmentMeta decode(String json) throws IOException {
        if (json == null || json.isBlank()) {
            throw new IOException("empty WAL archive metadata");
        }
        Map<String, Object> root = new JsonParser(json).parseRootObject();
        int formatVersion = requireInt(root, "formatVersion");
        if (formatVersion != WalArchiveSegmentMeta.FORMAT_VERSION) {
            throw new IOException("unsupported WAL archive metadata formatVersion: " + formatVersion);
        }
        int shardCount = requireInt(root, "shardCount");
        int shardId = requireInt(root, "shardId");
        long sequence = requireLong(root, "sequence");
        long logicalBytes = requireLong(root, "logicalBytes");
        long recordCount = requireLong(root, "recordCount");
        long minTs = requireLong(root, "minTimestampMillis");
        long maxTs = requireLong(root, "maxTimestampMillis");
        long minClearEpoch = requireLong(root, "minClearEpoch");
        long maxClearEpoch = requireLong(root, "maxClearEpoch");
        List<Long> clearEpochs = requireLongList(root, "clearEpochs");
        String sha256 = requireString(root, "sha256");
        long archivedAt = requireLong(root, "archivedAtEpochMillis");
        try {
            return new WalArchiveSegmentMeta(
                    formatVersion, shardCount, shardId, sequence, logicalBytes, recordCount,
                    minTs, maxTs, minClearEpoch, maxClearEpoch, clearEpochs, sha256, archivedAt);
        } catch (IllegalArgumentException ex) {
            throw new IOException("invalid WAL archive metadata: " + ex.getMessage(), ex);
        }
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(bytes);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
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

    private static List<Long> requireLongList(Map<String, Object> map, String key) throws IOException {
        Object val = map.get(key);
        if (!(val instanceof List<?> raw)) {
            throw new IOException("missing or invalid array field: " + key);
        }
        List<Long> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof Long n)) {
                throw new IOException("expected integer element in array: " + key);
            }
            out.add(n);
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
                throw new IOException("trailing content in WAL archive metadata at pos " + pos);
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
                map.put(key, parseValue());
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
                        throw new IOException("unterminated escape");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> throw new IOException("invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IOException("unterminated string");
        }

        private Long parseLong() throws IOException {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= src.length() || src.charAt(pos) < '0' || src.charAt(pos) > '9') {
                throw new IOException("invalid integer at pos " + start);
            }
            while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                pos++;
            }
            try {
                return Long.parseLong(src.substring(start, pos));
            } catch (NumberFormatException ex) {
                throw new IOException("integer out of range", ex);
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
                throw new IOException("unexpected EOF");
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
