package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogEntry;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogPageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 运维结构化日志只读倒序检索服务（v7.3.4 Phase 1 + Hotfix F-06/F-07/F-08/F-09/F-10 加固）：
 * <ul>
 *   <li>仅扫描配置白名单目录，所有目录与候选文件一律经 {@link Path#toRealPath} 校验并拒绝符号链接逃逸，
 *       对非法路径配置优雅跳过而非抛出未捕获运行期异常；</li>
 *   <li>采用 64 KiB 块倒序读取，严格夹紧最大扫描行数（硬顶 20,000）、原始读取字节（硬顶 16 MiB）
 *       与响应字节（硬顶 1 MiB），空行同样计入扫描配额；</li>
 *   <li>分页索引使用 {@code long} 防止 {@code int} 溢出；诊断包采集采用 {@link JsonNode} 字段级 key-aware
 *       脱敏后重新序列化，确保逐行合法可解析。</li>
 * </ul>
 */
@Service
public class OpsLogQueryService {

    private static final Logger LOG = LoggerFactory.getLogger(OpsLogQueryService.class);

    public static final int HARD_MAX_SCAN_LINES = 20_000;
    public static final int HARD_MAX_RESPONSE_BYTES = 1_048_576;
    public static final long HARD_MAX_SCAN_BYTES = 16L * 1024L * 1024L;

    private static final int READ_CHUNK_BYTES = 64 * 1024;
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final List<String> ALL_EVENT_CODES = Arrays.stream(OpsEventCode.values())
            .map(OpsEventCode::name)
            .toList();

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;

    /** 诊断包 WARN/ERROR 采集结果与真实截断元数据（F-07）。 */
    public record WarnErrorCollection(
            List<String> lines,
            int scannedLines,
            long scannedBytes,
            boolean truncated,
            List<String> truncatedReasons) {

        public WarnErrorCollection {
            lines = lines == null ? List.of() : List.copyOf(lines);
            truncatedReasons = truncatedReasons == null ? List.of() : List.copyOf(truncatedReasons);
        }
    }

    private static final class ScanState {
        int scannedLines;
        long scannedBytes;
        boolean truncated;
        boolean stop;
        final Set<String> reasons = new LinkedHashSet<>();

        void markTruncated(String reason) {
            this.truncated = true;
            this.stop = true;
            if (reason != null && !reason.isBlank()) {
                this.reasons.add(reason);
            }
        }
    }

    public OpsLogQueryService(ConsoleProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public OpsLogPageView query(String requestId,
                                String eventCode,
                                String level,
                                String module,
                                String from,
                                String to,
                                int page,
                                int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(200, Math.max(1, size));
        int maxScanLines = effectiveMaxScanLines();
        int maxResponseBytes = effectiveMaxResponseBytes();
        long maxScanBytes = effectiveMaxScanBytes();

        String reqFilter = normalizeLower(requestId);
        String codeFilter = normalizeUpper(eventCode);
        String levelFilter = normalizeUpper(level);
        String moduleFilter = normalizeLower(module);
        Instant fromInstant = parseTimeBound(from, false);
        Instant toInstant = parseTimeBound(to, true);

        List<Path> files = resolveWhitelistedLogFiles();
        List<OpsLogEntry> matched = new ArrayList<>();
        ScanState state = new ScanState();
        int[] usedBytes = {0};

        for (Path file : files) {
            if (state.stop) {
                break;
            }
            scanFileReverse(file, maxScanLines, maxScanBytes, state, rawLine -> {
                JsonNode sanitizedRoot = parseAndSanitizeJsonObject(rawLine);
                if (sanitizedRoot == null) {
                    return true;
                }
                OpsLogEntry entry = toOpsLogEntry(sanitizedRoot);
                if (!matches(entry, reqFilter, codeFilter, levelFilter, moduleFilter, fromInstant, toInstant)) {
                    return true;
                }
                int estimatedBytes = estimateEntryBytes(rawLine);
                if (usedBytes[0] + estimatedBytes > maxResponseBytes) {
                    state.markTruncated("max_response_bytes");
                    return false;
                }
                usedBytes[0] += estimatedBytes;
                matched.add(entry);
                return true;
            });
        }

        int total = matched.size();
        long start = (long) (safePage - 1) * safeSize;
        List<OpsLogEntry> pageItems;
        if (start < 0L || start >= total) {
            pageItems = List.of();
        } else {
            int startIdx = (int) start;
            int endIdx = (int) Math.min((long) total, start + safeSize);
            pageItems = matched.subList(startIdx, endIdx);
        }
        return new OpsLogPageView(
                List.copyOf(pageItems),
                total,
                safePage,
                safeSize,
                state.scannedLines,
                state.truncated,
                ALL_EVENT_CODES);
    }

    /** 供诊断包采集最近 N 条 WARN/ERROR 脱敏 JSONL 记录（兼容旧调用方）。 */
    public List<String> collectRecentWarnErrorLines(int maxEntries, int maxBytes) {
        return collectRecentWarnError(maxEntries, maxBytes).lines();
    }

    /**
     * 供诊断包采集最近 N 条 WARN/ERROR 脱敏 JSONL 记录并回传真实截断状态与原因（F-06/F-07/F-10）：
     * 对每条命中记录解析为 {@link JsonNode} 后执行字段级 key-aware 脱敏并重新序列化为单行合法 JSON。
     */
    public WarnErrorCollection collectRecentWarnError(int maxEntries, int maxBytes) {
        int limit = Math.max(1, Math.min(2000, maxEntries));
        int byteCap = Math.max(4096, maxBytes);
        int maxScanLines = effectiveMaxScanLines();
        long maxScanBytes = effectiveMaxScanBytes();

        List<Path> files = resolveWhitelistedLogFiles();
        List<String> out = new ArrayList<>();
        ScanState state = new ScanState();
        int[] usedBytes = {0};

        for (Path file : files) {
            if (state.stop) {
                break;
            }
            scanFileReverse(file, maxScanLines, maxScanBytes, state, rawLine -> {
                JsonNode sanitizedRoot = parseAndSanitizeJsonObject(rawLine);
                if (sanitizedRoot == null) {
                    return true;
                }
                String lv = textOrNull(sanitizedRoot, "level");
                String upperLv = lv == null ? "" : lv.toUpperCase(Locale.ROOT);
                if (!"WARN".equals(upperLv) && !"ERROR".equals(upperLv)) {
                    return true;
                }
                if (out.size() >= limit) {
                    // 仅当确实存在超出 limit 的更早 WARN/ERROR 时才标记 max_entries 截断
                    state.markTruncated("logs:max_entries");
                    return false;
                }
                String safeLine = serializeSingleLineJson(sanitizedRoot);
                if (safeLine == null) {
                    return true;
                }
                int len = safeLine.getBytes(StandardCharsets.UTF_8).length + 1;
                if (usedBytes[0] + len > byteCap) {
                    state.markTruncated("logs:max_bytes");
                    return false;
                }
                usedBytes[0] += len;
                out.add(safeLine);
                return true;
            });
        }
        return new WarnErrorCollection(
                out,
                state.scannedLines,
                state.scannedBytes,
                state.truncated,
                List.copyOf(state.reasons));
    }

    int effectiveMaxScanLines() {
        return Math.min(HARD_MAX_SCAN_LINES, Math.max(100, properties.getOps().getQueryMaxScanLines()));
    }

    int effectiveMaxResponseBytes() {
        return Math.min(HARD_MAX_RESPONSE_BYTES, Math.max(4096, properties.getOps().getQueryMaxResponseBytes()));
    }

    long effectiveMaxScanBytes() {
        return Math.min(HARD_MAX_SCAN_BYTES, Math.max(4096L, properties.getOps().getQueryMaxScanBytes()));
    }

    /** 严格基于 {@link Path#toRealPath} 枚举白名单目录内普通 {@code .jsonl} 文件，阻断路径穿越、非法路径与符号链接逃逸。 */
    List<Path> resolveWhitelistedLogFiles() {
        List<String> configuredDirs = new ArrayList<>();
        if (properties.getOps().getLogDir() != null && !properties.getOps().getLogDir().isBlank()) {
            configuredDirs.add(properties.getOps().getLogDir().trim());
        }
        for (String extra : properties.getOps().getExtraLogDirs()) {
            if (extra != null && !extra.isBlank()) {
                configuredDirs.add(extra.trim());
            }
        }

        List<Path> result = new ArrayList<>();
        for (String rawDir : configuredDirs) {
            Path dirPath;
            try {
                dirPath = Path.of(rawDir);
            } catch (InvalidPathException ex) {
                OpsStructuredLog.warn(LOG, OpsEventCode.GENERAL,
                        "Skipping invalid configured ops log directory",
                        "dir", SensitiveValueRedactor.sanitizeField(rawDir, 128),
                        "reason", SensitiveValueRedactor.sanitizeField(ex.getReason(), 128));
                continue;
            }
            if (!Files.exists(dirPath) || !Files.isDirectory(dirPath)) {
                continue;
            }
            Path realRoot;
            try {
                realRoot = dirPath.toRealPath();
            } catch (IOException | SecurityException ex) {
                continue;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(realRoot)) {
                for (Path candidate : stream) {
                    Path fileName = candidate.getFileName();
                    if (fileName == null || !fileName.toString().endsWith(".jsonl")) {
                        continue;
                    }
                    // 拒绝符号链接及任何解析后逃出白名单根目录的文件
                    if (Files.isSymbolicLink(candidate)) {
                        continue;
                    }
                    try {
                        Path realFile = candidate.toRealPath();
                        if (realFile.startsWith(realRoot) && Files.isRegularFile(realFile)
                                && Files.isReadable(realFile)) {
                            result.add(realFile);
                        }
                    } catch (IOException | SecurityException ignored) {
                        // 忽略并发轮转中已被清理的句柄
                    }
                }
            } catch (IOException | DirectoryIteratorException | SecurityException ignored) {
                // 目录不可读或并发迭代失败时跳过
            }
        }

        result.sort(Comparator.comparing(OpsLogQueryService::lastModifiedSafe).reversed()
                .thenComparing(p -> {
                    Path name = p.getFileName();
                    return name == null ? "" : name.toString();
                }));
        return result;
    }

    private static FileTime lastModifiedSafe(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException ex) {
            return FileTime.fromMillis(0L);
        }
    }

    @FunctionalInterface
    private interface LineConsumer {
        /** 返回 {@code true} 继续扫描，返回 {@code false} 提前终止。 */
        boolean accept(String line);
    }

    /** 64 KiB 分块倒序读取文件行，强制执行扫描行数（含空行）与原始读取字节双硬顶。 */
    private void scanFileReverse(Path file,
                                 int maxScanLines,
                                 long maxScanBytes,
                                 ScanState state,
                                 LineConsumer consumer) {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long pos = channel.size();
            if (pos <= 0L) {
                return;
            }
            byte[] bufArr = new byte[READ_CHUNK_BYTES];
            ByteArrayOutputStream reversedLine = new ByteArrayOutputStream(512);
            boolean sawTrailingNewline = false;
            boolean hasBytesInCurrentLine = false;
            while (pos > 0L) {
                long remainingScanBudget = maxScanBytes - state.scannedBytes;
                if (remainingScanBudget <= 0L) {
                    state.markTruncated("logs:max_scan_bytes");
                    return;
                }
                int toRead = (int) Math.min(Math.min(READ_CHUNK_BYTES, pos), remainingScanBudget);
                pos -= toRead;
                ByteBuffer bb = ByteBuffer.wrap(bufArr, 0, toRead);
                int readTotal = 0;
                while (readTotal < toRead) {
                    int n = channel.read(bb, pos + readTotal);
                    if (n < 0) {
                        break;
                    }
                    readTotal += n;
                }
                state.scannedBytes += readTotal;
                for (int i = readTotal - 1; i >= 0; i--) {
                    byte b = bufArr[i];
                    if (b == '\n') {
                        if (reversedLine.size() > 0) {
                            if (!emitReversedLine(reversedLine, maxScanLines, state, consumer)) {
                                return;
                            }
                            reversedLine.reset();
                            hasBytesInCurrentLine = false;
                        } else if (sawTrailingNewline || hasBytesInCurrentLine) {
                            // 空行（连续 \n 或 \r\n）同样计入扫描配额，防止全空行大文件绕过上限
                            if (!consumeEmptyLineQuota(maxScanLines, state)) {
                                return;
                            }
                            hasBytesInCurrentLine = false;
                        } else {
                            sawTrailingNewline = true;
                        }
                    } else if (b == '\r') {
                        hasBytesInCurrentLine = true;
                    } else {
                        hasBytesInCurrentLine = true;
                        sawTrailingNewline = true;
                        if (reversedLine.size() < MAX_LINE_BYTES) {
                            reversedLine.write(b);
                        }
                    }
                }
                if (pos > 0L && state.scannedBytes >= maxScanBytes) {
                    state.markTruncated("logs:max_scan_bytes");
                    return;
                }
            }
            if (reversedLine.size() > 0) {
                emitReversedLine(reversedLine, maxScanLines, state, consumer);
            }
        } catch (IOException ignored) {
            // 文件轮转/删除时优雅跳过
        }
    }

    private static boolean consumeEmptyLineQuota(int maxScanLines, ScanState state) {
        if (state.scannedLines >= maxScanLines) {
            state.markTruncated("logs:max_scan_lines");
            return false;
        }
        state.scannedLines++;
        return true;
    }

    private boolean emitReversedLine(ByteArrayOutputStream reversedLine,
                                     int maxScanLines,
                                     ScanState state,
                                     LineConsumer consumer) {
        if (state.scannedLines >= maxScanLines) {
            state.markTruncated("logs:max_scan_lines");
            return false;
        }
        state.scannedLines++;
        byte[] raw = reversedLine.toByteArray();
        for (int l = 0, r = raw.length - 1; l < r; l++, r--) {
            byte tmp = raw[l];
            raw[l] = raw[r];
            raw[r] = tmp;
        }
        String line = new String(raw, StandardCharsets.UTF_8).trim();
        if (line.isEmpty()) {
            return true;
        }
        return consumer.accept(line);
    }

    private JsonNode parseAndSanitizeJsonObject(String line) {
        if (line == null || !line.startsWith("{")) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(line);
            if (root == null || !root.isObject()) {
                return null;
            }
            return SensitiveValueRedactor.redactJsonNode(root, objectMapper);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private String serializeSingleLineJson(JsonNode node) {
        try {
            String json = objectMapper.writeValueAsString(node);
            // 自检重解析，确保输出 100% 为合法单行 JSON 对象
            if (json.indexOf('\n') >= 0 || json.indexOf('\r') >= 0) {
                return null;
            }
            JsonNode verify = objectMapper.readTree(json);
            return verify != null && verify.isObject() ? json : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static OpsLogEntry toOpsLogEntry(JsonNode root) {
        String ts = textOrNull(root, "ts");
        String level = textOrNull(root, "level");
        String service = textOrNull(root, "service");
        String module = textOrNull(root, "module");
        String eventCode = textOrNull(root, "eventCode");
        String requestId = textOrNull(root, "requestId");
        String connId = textOrNull(root, "connId");
        Integer shardId = root.has("shardId") && root.get("shardId").isNumber()
                ? root.get("shardId").intValue()
                : null;
        String msg = textOrNull(root, "msg");
        Map<String, Object> ctx = new LinkedHashMap<>();
        JsonNode ctxNode = root.get("ctx");
        if (ctxNode != null && ctxNode.isObject()) {
            ctxNode.properties().forEach(entry -> ctx.put(entry.getKey(), toSimpleValue(entry.getValue())));
        }
        return new OpsLogEntry(
                ts == null ? "" : ts,
                level == null ? "INFO" : level,
                service == null ? "" : service,
                module == null ? "" : module,
                eventCode == null ? OpsEventCode.GENERAL.name() : eventCode,
                requestId,
                connId,
                shardId,
                msg == null ? "" : msg,
                ctx);
    }

    private static Object toSimpleValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber()) {
            return node.longValue();
        }
        if (node.isFloatingPointNumber()) {
            return node.doubleValue();
        }
        return node.asString();
    }

    private static boolean matches(OpsLogEntry entry,
                                   String reqFilter,
                                   String codeFilter,
                                   String levelFilter,
                                   String moduleFilter,
                                   Instant from,
                                   Instant to) {
        if (reqFilter != null) {
            String rid = entry.requestId();
            if (rid == null || !rid.toLowerCase(Locale.ROOT).contains(reqFilter)) {
                return false;
            }
        }
        if (codeFilter != null) {
            String code = entry.eventCode() == null ? "" : entry.eventCode().toUpperCase(Locale.ROOT);
            if (!code.equals(codeFilter)) {
                return false;
            }
        }
        if (levelFilter != null) {
            String lv = entry.level() == null ? "" : entry.level().toUpperCase(Locale.ROOT);
            if (!lv.equals(levelFilter)) {
                return false;
            }
        }
        if (moduleFilter != null) {
            String mod = entry.module() == null ? "" : entry.module().toLowerCase(Locale.ROOT);
            if (!mod.equals(moduleFilter)) {
                return false;
            }
        }
        if (from != null || to != null) {
            Instant entryTs = parseInstantSafe(entry.ts());
            if (entryTs == null) {
                return false;
            }
            if (from != null && entryTs.isBefore(from)) {
                return false;
            }
            if (to != null && entryTs.isAfter(to)) {
                return false;
            }
        }
        return true;
    }

    private static Instant parseTimeBound(String raw, boolean endOfSecond) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        Instant iso = parseInstantSafe(trimmed);
        if (iso != null) {
            return iso;
        }
        try {
            LocalDateTime ldt = LocalDateTime.parse(trimmed);
            Instant inst = ldt.atZone(ZoneId.systemDefault()).toInstant();
            return endOfSecond ? inst.plusMillis(999) : inst;
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static Instant parseInstantSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asString();
    }

    private static String normalizeLower(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeUpper(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim().toUpperCase(Locale.ROOT);
    }

    private static int estimateEntryBytes(String rawLine) {
        return Math.max(64, rawLine.getBytes(StandardCharsets.UTF_8).length + 32);
    }
}
