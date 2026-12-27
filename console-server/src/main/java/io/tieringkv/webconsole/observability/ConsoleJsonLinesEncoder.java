package io.tieringkv.webconsole.observability;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.encoder.EncoderBase;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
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
 * 控制台单行 JSONL Logback 编码器（v7.3.4 Phase 1）：
 * <ul>
 *   <li>严格保持 {@code ts -> level -> service -> module -> eventCode -> [requestId] -> msg -> ctx} 字段顺序；</li>
 *   <li>复用 {@link SensitiveValueRedactor} 完成统一脱敏、防换行注入与单字段截断并完整 JSON 转义；</li>
 *   <li>自身异常时降级为最小 JSON 兜底行，绝不递归调用任何 Logger。</li>
 * </ul>
 */
public final class ConsoleJsonLinesEncoder extends EncoderBase<ILoggingEvent> {

    private static final DateTimeFormatter ISO_UTC_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);
    private static final String FALLBACK_LINE =
            "{\"ts\":\"1970-01-01T00:00:00.000Z\",\"level\":\"ERROR\","
                    + "\"service\":\"console-server\",\"module\":\"console\",\"eventCode\":\"GENERAL\","
                    + "\"msg\":\"<log-encode-fallback>\",\"ctx\":{}}\n";

    private String service = "console-server";
    private int maxFieldBytes = SensitiveValueRedactor.DEFAULT_MAX_FIELD_BYTES;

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
            return FALLBACK_LINE.getBytes(StandardCharsets.UTF_8);
        }
    }

    String formatLine(ILoggingEvent event) {
        String ts = ISO_UTC_MILLIS.format(Instant.ofEpochMilli(event.getTimeStamp()));
        String level = event.getLevel() == null ? "INFO" : event.getLevel().toString();
        String loggerName = event.getLoggerName();

        Map<String, String> mdc = safeMdc(event);
        String module = null;
        String eventCode = null;
        String requestId = mdc != null ? mdc.get(RequestCorrelationFilter.MDC_KEY) : null;
        Map<String, Object> ctx = new LinkedHashMap<>();

        if (mdc != null) {
            String actor = mdc.get(RequestCorrelationFilter.MDC_ACTOR_KEY);
            if (actor != null && !actor.isBlank()) {
                ctx.put("actor", actor);
            }
            String clientIp = mdc.get(RequestCorrelationFilter.MDC_CLIENT_IP_KEY);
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
                    case RequestCorrelationFilter.MDC_KEY -> requestId = String.valueOf(pair.value);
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

        String sanitizedMsg = SensitiveValueRedactor.sanitizeField(event.getFormattedMessage(), maxFieldBytes);
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ts\":");
        SensitiveValueRedactor.appendJsonString(sb, ts);
        sb.append(",\"level\":");
        SensitiveValueRedactor.appendJsonString(sb, level);
        sb.append(",\"service\":");
        SensitiveValueRedactor.appendJsonString(sb, SensitiveValueRedactor.sanitizeField(service, 64));
        sb.append(",\"module\":");
        SensitiveValueRedactor.appendJsonString(sb, SensitiveValueRedactor.sanitizeField(module, 32));
        sb.append(",\"eventCode\":");
        SensitiveValueRedactor.appendJsonString(sb, SensitiveValueRedactor.sanitizeField(eventCode, 64));
        if (requestId != null && !requestId.isBlank()) {
            sb.append(",\"requestId\":");
            SensitiveValueRedactor.appendJsonString(sb, SensitiveValueRedactor.sanitizeField(requestId, 64));
        }
        sb.append(",\"msg\":");
        SensitiveValueRedactor.appendJsonString(sb, sanitizedMsg);
        sb.append(",\"ctx\":{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : ctx.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            String rawKey = entry.getKey();
            SensitiveValueRedactor.appendJsonString(sb, SensitiveValueRedactor.sanitizeField(rawKey, 64));
            sb.append(':');
            Object val = entry.getValue();
            if (SensitiveValueRedactor.isSensitiveKey(rawKey) && val != null && !(val instanceof Boolean)) {
                SensitiveValueRedactor.appendJsonString(sb, "***");
            } else {
                appendCtxValue(sb, val);
            }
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
                SensitiveValueRedactor.appendJsonString(sb, String.valueOf(d));
            }
        } else if (value instanceof Float f) {
            if (Float.isFinite(f)) {
                sb.append(f.floatValue());
            } else {
                SensitiveValueRedactor.appendJsonString(sb, String.valueOf(f));
            }
        } else {
            SensitiveValueRedactor.appendJsonString(sb,
                    SensitiveValueRedactor.sanitizeField(String.valueOf(value), maxFieldBytes));
        }
    }

    static String inferModule(String loggerName) {
        if (loggerName == null || loggerName.isBlank()) {
            return "console";
        }
        String lower = loggerName.toLowerCase(Locale.ROOT);
        if (lower.contains(".security") || lower.contains(".auth") || lower.contains(".oidc")) {
            return "auth";
        }
        if (lower.contains(".config") || lower.contains("productionconfigguard")) {
            return "lifecycle";
        }
        if (lower.contains(".resp")) {
            return "net";
        }
        if (lower.contains(".backup") || lower.contains(".pitr")) {
            return "storage";
        }
        return "console";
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

    private static Map<String, String> safeMdc(ILoggingEvent event) {
        try {
            return event.getMDCPropertyMap();
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }
}
