package io.tieringkv.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.encoder.EncoderBase;
import org.slf4j.event.KeyValuePair;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 内核统一单行 JSONL Logback 编码器（v7.3.4 Phase 1，零三方 JSON 依赖）：
 * <ul>
 *   <li>严格按 {@code ts -> level -> service -> module -> eventCode -> [requestId] -> [connId] -> [shardId] -> msg -> ctx}
 *       字段顺序输出，确保 {@code level} 恒在 {@code msg} 之前，100% 兼容现有日志正则门禁；</li>
 *   <li>所有输出字符串经 {@link LogSanitizer} 脱敏、防换行注入、按字节截断并完整 JSON 转义；</li>
 *   <li>内部异常安全降级为纯文本 JSON 兜底行，绝不递归调用任何 SLF4J/Logback Logger。</li>
 * </ul>
 */
public final class JsonLinesEncoder extends EncoderBase<ILoggingEvent> {

    private static final DateTimeFormatter ISO_UTC_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);

    private String service = "kv-core";
    private int maxFieldBytes = LogSanitizer.DEFAULT_MAX_FIELD_BYTES;

    public String getService() {
        return service;
    }

    public void setService(String service) {
        if (service != null && !service.isBlank()) {
            this.service = service.trim();
        }
    }

    public int getMaxFieldBytes() {
        return maxFieldBytes;
    }

    public void setMaxFieldBytes(int maxFieldBytes) {
        if (maxFieldBytes >= 64) {
            this.maxFieldBytes = maxFieldBytes;
        }
    }

    @Override
    public byte[] headerBytes() {
        return null;
    }

    @Override
    public byte[] footerBytes() {
        return null;
    }

    @Override
    public byte[] encode(ILoggingEvent event) {
        if (event == null) {
            return new byte[0];
        }
        try {
            return formatLine(event).getBytes(StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            // 编码器自身异常绝不递归打日志，回退最小合法 JSONL 行
            return fallbackLine(event).getBytes(StandardCharsets.UTF_8);
        }
    }

    String formatLine(ILoggingEvent event) {
        String ts = ISO_UTC_MILLIS.format(Instant.ofEpochMilli(event.getTimeStamp()));
        String level = event.getLevel() == null ? "INFO" : event.getLevel().toString();
        String loggerName = event.getLoggerName();

        Map<String, String> mdc = safeMdc(event);
        String module = null;
        String eventCode = null;
        String requestId = mdc != null ? mdc.get(OpsStructuredLog.KV_REQUEST_ID) : null;
        String connId = null;
        Integer shardId = null;
        Map<String, Object> ctx = new LinkedHashMap<>();

        if (mdc != null) {
            String mdcModule = mdc.get(OpsStructuredLog.KV_MODULE);
            if (mdcModule != null && !mdcModule.isBlank()) {
                module = mdcModule;
            }
            String mdcEventCode = mdc.get(OpsStructuredLog.KV_EVENT_CODE);
            if (mdcEventCode != null && !mdcEventCode.isBlank()) {
                eventCode = mdcEventCode;
            }
            String mdcConnId = mdc.get(OpsStructuredLog.KV_CONN_ID);
            if (mdcConnId != null && !mdcConnId.isBlank()) {
                connId = mdcConnId;
            }
            String mdcShardId = mdc.get(OpsStructuredLog.KV_SHARD_ID);
            if (mdcShardId != null && !mdcShardId.isBlank()) {
                shardId = parseIntOrNull(mdcShardId);
            }
            String actor = mdc.get("actor");
            if (actor != null && !actor.isBlank()) {
                ctx.put("actor", actor);
            }
            String clientIp = mdc.get("clientIp");
            if (clientIp != null && !clientIp.isBlank()) {
                ctx.put("clientIp", clientIp);
            }
        }

        List<KeyValuePair> kvPairs = event.getKeyValuePairs();
        if (kvPairs != null) {
            for (KeyValuePair pair : kvPairs) {
                if (pair == null || pair.key == null || pair.value == null) {
                    continue;
                }
                switch (pair.key) {
                    case OpsStructuredLog.KV_EVENT_CODE -> eventCode = String.valueOf(pair.value);
                    case OpsStructuredLog.KV_MODULE -> module = String.valueOf(pair.value);
                    case OpsStructuredLog.KV_REQUEST_ID -> requestId = String.valueOf(pair.value);
                    case OpsStructuredLog.KV_CONN_ID -> connId = String.valueOf(pair.value);
                    case OpsStructuredLog.KV_SHARD_ID -> {
                        if (pair.value instanceof Number num) {
                            shardId = num.intValue();
                        } else {
                            shardId = parseIntOrNull(String.valueOf(pair.value));
                        }
                    }
                    default -> ctx.put(pair.key, pair.value);
                }
            }
        }

        if (module == null || module.isBlank()) {
            module = inferModule(loggerName);
        }
        if (eventCode == null || eventCode.isBlank()) {
            eventCode = OpsEventCode.GENERAL.name();
        }

        IThrowableProxy throwable = event.getThrowableProxy();
        if (throwable != null) {
            if (throwable.getClassName() != null) {
                ctx.putIfAbsent("errClass", simpleClassName(throwable.getClassName()));
            }
            if (throwable.getMessage() != null && !throwable.getMessage().isBlank()) {
                ctx.putIfAbsent("errMsg", throwable.getMessage());
            }
        }
        if (loggerName != null && !loggerName.isBlank()) {
            ctx.putIfAbsent("logger", compactLoggerName(loggerName));
        }

        String sanitizedMsg = LogSanitizer.sanitizeField(event.getFormattedMessage(), maxFieldBytes);
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ts\":");
        LogSanitizer.appendJsonString(sb, ts);
        sb.append(",\"level\":");
        LogSanitizer.appendJsonString(sb, level);
        sb.append(",\"service\":");
        LogSanitizer.appendJsonString(sb, LogSanitizer.sanitizeField(service, 64));
        sb.append(",\"module\":");
        LogSanitizer.appendJsonString(sb, LogSanitizer.sanitizeField(module, 32));
        sb.append(",\"eventCode\":");
        LogSanitizer.appendJsonString(sb, LogSanitizer.sanitizeField(eventCode, 64));
        if (requestId != null && !requestId.isBlank()) {
            sb.append(",\"requestId\":");
            LogSanitizer.appendJsonString(sb, LogSanitizer.sanitizeField(requestId, 64));
        }
        if (connId != null && !connId.isBlank()) {
            sb.append(",\"connId\":");
            LogSanitizer.appendJsonString(sb, LogSanitizer.sanitizeField(connId, 64));
        }
        if (shardId != null) {
            sb.append(",\"shardId\":").append(shardId.intValue());
        }
        sb.append(",\"msg\":");
        LogSanitizer.appendJsonString(sb, sanitizedMsg);
        sb.append(",\"ctx\":{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : ctx.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            LogSanitizer.appendJsonString(sb, LogSanitizer.sanitizeField(entry.getKey(), 64));
            sb.append(':');
            appendCtxValue(sb, entry.getValue());
        }
        sb.append("}}\n");
        return sb.toString();
    }

    private void appendCtxValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean b) {
            sb.append(b.booleanValue() ? "true" : "false");
        } else if (value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte) {
            sb.append(((Number) value).longValue());
        } else if (value instanceof Double d) {
            if (Double.isFinite(d)) {
                sb.append(d.doubleValue());
            } else {
                LogSanitizer.appendJsonString(sb, String.valueOf(d));
            }
        } else if (value instanceof Float f) {
            if (Float.isFinite(f)) {
                sb.append(f.floatValue());
            } else {
                LogSanitizer.appendJsonString(sb, String.valueOf(f));
            }
        } else {
            LogSanitizer.appendJsonString(sb, LogSanitizer.sanitizeField(String.valueOf(value), maxFieldBytes));
        }
    }

    static String inferModule(String loggerName) {
        if (loggerName == null || loggerName.isBlank()) {
            return "core";
        }
        String lower = loggerName.toLowerCase(Locale.ROOT);
        if (lower.contains(".wal")) {
            return "wal";
        }
        if (lower.contains(".storage") || lower.contains(".cache") || lower.contains(".memory")
                || lower.contains(".vector")) {
            return "storage";
        }
        if (lower.contains(".network") || lower.contains(".protocol") || lower.contains(".command")
                || lower.contains(".pubsub")) {
            return "net";
        }
        if (lower.contains(".security") || lower.contains(".auth") || lower.contains(".acl")) {
            return "auth";
        }
        if (lower.contains(".lifecycle") || lower.endsWith(".main") || lower.contains(".config")) {
            return "lifecycle";
        }
        if (lower.contains(".webconsole")) {
            return "console";
        }
        if (lower.contains(".operator")) {
            return "operator";
        }
        return "core";
    }

    private static String simpleClassName(String fqn) {
        int idx = fqn.lastIndexOf('.');
        return idx >= 0 && idx + 1 < fqn.length() ? fqn.substring(idx + 1) : fqn;
    }

    private static String compactLoggerName(String loggerName) {
        if (loggerName.length() <= 48) {
            return loggerName;
        }
        int idx = loggerName.lastIndexOf('.');
        return idx >= 0 && idx + 1 < loggerName.length() ? loggerName.substring(idx + 1) : loggerName;
    }

    private static Integer parseIntOrNull(String raw) {
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Map<String, String> safeMdc(ILoggingEvent event) {
        try {
            return event.getMDCPropertyMap();
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    private String fallbackLine(ILoggingEvent event) {
        String level = event.getLevel() == null ? "ERROR" : event.getLevel().toString();
        return "{\"ts\":\"" + ISO_UTC_MILLIS.format(Instant.now())
                + "\",\"level\":\"" + level
                + "\",\"service\":\"kv-core\",\"module\":\"core\",\"eventCode\":\"GENERAL\","
                + "\"msg\":\"<log-encode-fallback>\",\"ctx\":{}}\n";
    }
}
