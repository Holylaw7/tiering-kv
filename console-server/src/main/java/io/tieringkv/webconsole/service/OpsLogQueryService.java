package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogEntry;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogPageView;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 运维结构化日志只读倒序检索服务（v7.3.4 Phase 1）：
 * <ul>
 *   <li>仅扫描配置白名单目录，所有目录与候选文件一律经 {@link Path#toRealPath} 校验并拒绝符号链接逃逸；</li>
 *   <li>采用 64 KiB 块倒序读取，严格执行最大扫描行数与响应字节上限防止大文件查询 OOM。</li>
 * </ul>
 */
@Service
public class OpsLogQueryService {

    private static final int READ_CHUNK_BYTES = 64 * 1024;
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final List<String> ALL_EVENT_CODES = Arrays.stream(OpsEventCode.values())
            .map(OpsEventCode::name)
            .toList();

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;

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
        int maxScanLines = Math.max(100, properties.getOps().getQueryMaxScanLines());
        int maxResponseBytes = Math.max(4096, properties.getOps().getQueryMaxResponseBytes());

        String reqFilter = normalizeLower(requestId);
        String codeFilter = normalizeUpper(eventCode);
        String levelFilter = normalizeUpper(level);
        String moduleFilter = normalizeLower(module);
        Instant fromInstant = parseTimeBound(from, false);
        Instant toInstant = parseTimeBound(to, true);

        List<Path> files = resolveWhitelistedLogFiles();
        List<OpsLogEntry> matched = new ArrayList<>();
        int[] scanned = {0};
        int[] usedBytes = {0};
        boolean[] truncated = {false};

        for (Path file : files) {
            if (truncated[0]) {
                break;
            }
            scanFileReverse(file, maxScanLines, scanned, truncated, rawLine -> {
                OpsLogEntry entry = parseJsonLine(rawLine);
                if (entry == null) {
                    return true;
                }
                if (!matches(entry, reqFilter, codeFilter, levelFilter, moduleFilter, fromInstant, toInstant)) {
                    return true;
                }
                int estimatedBytes = estimateEntryBytes(rawLine);
                if (usedBytes[0] + estimatedBytes > maxResponseBytes) {
                    truncated[0] = true;
                    return false;
                }
                usedBytes[0] += estimatedBytes;
                matched.add(entry);
                return true;
            });
        }

        int total = matched.size();
        int startIdx = (safePage - 1) * safeSize;
        List<OpsLogEntry> pageItems = startIdx >= total
                ? List.of()
                : matched.subList(startIdx, Math.min(total, startIdx + safeSize));
        return new OpsLogPageView(
                List.copyOf(pageItems),
                total,
                safePage,
                safeSize,
                scanned[0],
                truncated[0],
                ALL_EVENT_CODES);
    }

    /** 供诊断包采集最近 N 条 WARN/ERROR 脱敏 JSONL 记录（严守行数与字节上限）。 */
    public List<String> collectRecentWarnErrorLines(int maxEntries, int maxBytes) {
        int limit = Math.max(1, Math.min(2000, maxEntries));
        int byteCap = Math.max(4096, maxBytes);
        int maxScanLines = Math.max(limit * 10, properties.getOps().getQueryMaxScanLines());
        List<Path> files = resolveWhitelistedLogFiles();
        List<String> out = new ArrayList<>();
        int[] scanned = {0};
        int[] usedBytes = {0};
        boolean[] stop = {false};

        for (Path file : files) {
            if (stop[0] || out.size() >= limit) {
                break;
            }
            scanFileReverse(file, maxScanLines, scanned, stop, rawLine -> {
                OpsLogEntry entry = parseJsonLine(rawLine);
                if (entry == null) {
                    return true;
                }
                String lv = entry.level() == null ? "" : entry.level().toUpperCase(Locale.ROOT);
                if (!"WARN".equals(lv) && !"ERROR".equals(lv)) {
                    return true;
                }
                String safeLine = SensitiveValueRedactor.maskSecrets(
                        SensitiveValueRedactor.stripControlChars(rawLine));
                int len = safeLine.getBytes(StandardCharsets.UTF_8).length + 1;
                if (usedBytes[0] + len > byteCap) {
                    stop[0] = true;
                    return false;
                }
                usedBytes[0] += len;
                out.add(safeLine);
                if (out.size() >= limit) {
                    stop[0] = true;
                    return false;
                }
                return true;
            });
        }
        return out;
    }

    /** 严格基于 {@link Path#toRealPath} 枚举白名单目录内普通 {@code .jsonl} 文件，阻断路径穿越与符号链接逃逸。 */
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
            Path dirPath = Path.of(rawDir);
            if (!Files.exists(dirPath) || !Files.isDirectory(dirPath)) {
                continue;
            }
            Path realRoot;
            try {
                realRoot = dirPath.toRealPath();
            } catch (IOException ex) {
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
                    } catch (IOException ignored) {
                        // 忽略并发轮转中已被清理的句柄
                    }
                }
            } catch (IOException ignored) {
                // 目录不可读时跳过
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

    /** 64 KiB 分块倒序读取文件行，保证无论文件多大内存占用恒有界。 */
    private void scanFileReverse(Path file,
                                 int maxScanLines,
                                 int[] scannedCounter,
                                 boolean[] truncatedFlag,
                                 LineConsumer consumer) {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long pos = channel.size();
            if (pos <= 0L) {
                return;
            }
            byte[] bufArr = new byte[READ_CHUNK_BYTES];
            ByteArrayOutputStream reversedLine = new ByteArrayOutputStream(512);
            while (pos > 0L) {
                int toRead = (int) Math.min(READ_CHUNK_BYTES, pos);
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
                for (int i = readTotal - 1; i >= 0; i--) {
                    byte b = bufArr[i];
                    if (b == '\n') {
                        if (reversedLine.size() > 0) {
                            if (!emitReversedLine(reversedLine, maxScanLines, scannedCounter, truncatedFlag, consumer)) {
                                return;
                            }
                            reversedLine.reset();
                        }
                    } else if (b != '\r') {
                        if (reversedLine.size() < MAX_LINE_BYTES) {
                            reversedLine.write(b);
                        }
                    }
                }
            }
            if (reversedLine.size() > 0) {
                emitReversedLine(reversedLine, maxScanLines, scannedCounter, truncatedFlag, consumer);
            }
        } catch (IOException ignored) {
            // 文件轮转/删除时优雅跳过
        }
    }

    private boolean emitReversedLine(ByteArrayOutputStream reversedLine,
                                     int maxScanLines,
                                     int[] scannedCounter,
                                     boolean[] truncatedFlag,
                                     LineConsumer consumer) {
        if (scannedCounter[0] >= maxScanLines) {
            truncatedFlag[0] = true;
            return false;
        }
        scannedCounter[0]++;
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

    private OpsLogEntry parseJsonLine(String line) {
        if (line == null || !line.startsWith("{")) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(line);
            if (!root.isObject()) {
                return null;
            }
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
        } catch (RuntimeException ignored) {
            return null;
        }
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
