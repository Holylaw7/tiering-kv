package io.tieringkv.webconsole.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 敏感凭据、URL、Header 与运行日志统一脱敏与防注入工具（v7.3.3 M4-P1-02 + v7.3.4 Phase 1 + Hotfix F-05/F-06）。
 *
 * <p>集中收敛所有面向 API DTO、审计日志、JSONL 运维日志与诊断包的脱敏、key-aware JSON 字段级脱敏、
 * 防换行注入与单字段截断策略。</p>
 */
public final class SensitiveValueRedactor {

    public static final int DEFAULT_MAX_FIELD_BYTES = 512;
    private static final String MASK = "***";
    private static final String TRUNCATED_SUFFIX = "...(truncated)";
    private static final int TRUNCATED_SUFFIX_BYTES = TRUNCATED_SUFFIX.getBytes(StandardCharsets.UTF_8).length;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "x-api-key", "cookie", "set-cookie", "x-xsrf-token");

    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");

    private static final Pattern SENSITIVE_KEY_PATTERN = Pattern.compile(
            "(?i)(?:^|[_.-])(?:"
                    + "requirepass|masterauth|pass(?:word|wd|phrase)?|pwd|secret|token|"
                    + "signature|sig|credentials?|authorization|proxy[_.-]?authorization|"
                    + "set[_.-]?cookie|cookie|apikey|privatekey|accesskey|secretkey|encryptionkey|"
                    + "(?:private|secret|access|api|auth|encrypt(?:ion)?|tls|ssl|signing|master|x[_.-]?api)[_.-]key|"
                    + "client[_.-]?secret|x[_.-]?xsrf[_.-]?token"
                    + ")(?:$|[_.-])");

    private static final String KEY_TOKEN =
            "(?:requirepass|masterauth|client[_-]?secret|api[_-]?key|access[_-]?key|secret[_-]?key|"
                    + "encryption[_-]?key|private[_-]?key|signing[_-]?key|master[_-]?key|"
                    + "password|passwd|pwd|passphrase|secret|token|signature|sig|credentials|credential)";

    /** 大小写不敏感 HTTP(S) URL，匹配后委托 {@link #redactUrl} 剥离 userinfo、路径令牌、查询串与片段。 */
    private static final Pattern HTTP_URL_PATTERN =
            Pattern.compile("(?i)\\bhttps?://[^\\s\"'\\\\<>\\]\\)},]+");

    /** 嵌套转义 JSON 凭据：{\"password\":\"secret\"}。 */
    private static final Pattern ESCAPED_JSON_SECRET_PATTERN = Pattern.compile(
            "(?i)(\\\\\"[A-Za-z0-9_.-]{0,32}" + KEY_TOKEN + "\\\\\"\\s*:\\s*\\\\\")([^\"\\\\]{1,512})(\\\\\")");

    /** JSON / 双引号凭据："password":"secret" 或 password="secret"。 */
    private static final Pattern DOUBLE_QUOTED_SECRET_PATTERN = Pattern.compile(
            "(?i)((?:[\"']?[A-Za-z0-9_.-]{0,32}" + KEY_TOKEN + "[\"']?\\s*[:=]\\s*\"))((?:\\\\.|[^\"\\\\])*)(\")");

    /** 单引号凭据：password='secret' 或 'credential': 'secret'。 */
    private static final Pattern SINGLE_QUOTED_SECRET_PATTERN = Pattern.compile(
            "(?i)((?:[\"']?[A-Za-z0-9_.-]{0,32}" + KEY_TOKEN + "[\"']?\\s*[:=]\\s*'))((?:\\\\.|[^'\\\\])*)(')");

    /** JSON 敏感键 + 非字符串标量值（例如 {"password":12345}），替换为 JSON 合法字符串 "***"。 */
    private static final Pattern JSON_UNQUOTED_SECRET_PATTERN = Pattern.compile(
            "(?i)(\"[A-Za-z0-9_.-]{0,32}" + KEY_TOKEN + "\"\\s*:\\s*)(?!(?:true|false|null)\\b)([^\\s,;}\\]\"']+)");

    /** 普通键值凭据（含未闭合引号如 password="foo）：password=secret / token: secret。 */
    private static final Pattern UNQUOTED_SECRET_PATTERN = Pattern.compile(
            "(?i)(\\b[A-Za-z0-9_.-]{0,32}" + KEY_TOKEN + "\\s*[:=]\\s*[\"']?)([^&\\s,;}\\]\"']+)");

    /** Authorization / Proxy-Authorization 头（含 JSON 与纯文本形式）。 */
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile(
            "(?i)([\"']?(?:proxy[_-]?)?authorization[\"']?\\s*[:=]\\s*[\"']?(?:bearer|basic|digest)\\s+)([^\"'\\s,;}\\]]+)");

    /** 非 HTTP 连接串凭据段（jdbc:mysql://user:pass@host、s3://ak:sk@bucket 等）。 */
    private static final Pattern NON_HTTP_USERINFO_PATTERN =
            Pattern.compile("(://[^:/\\s@\"']{1,128}:)([^@\\s\"']{1,256})(@)");

    /** 平台 API Key 明文（保留安全前缀 tkv_XXXXXXXX_***）。 */
    private static final Pattern API_KEY_PATTERN =
            Pattern.compile("\\b(tkv_[A-Za-z0-9]{8})_[A-Za-z0-9_-]{8,}\\b");

    private SensitiveValueRedactor() {
    }

    /** 判断字段键名是否属于凭据/密钥/令牌类敏感键（排除布尔状态/统计/TTL 类元数据字段）。 */
    public static boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String normalized = CAMEL_BOUNDARY.matcher(key.trim()).replaceAll("$1_$2");
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.startsWith("has_")
                || lower.endsWith("_configured")
                || lower.endsWith("_enabled")
                || lower.endsWith("_count")
                || lower.endsWith("_version")
                || lower.endsWith("_prefix")
                || lower.endsWith("_ttl")
                || lower.endsWith("_ttl_ms")
                || lower.endsWith("_ttl_seconds")
                || lower.endsWith("_seconds")
                || lower.endsWith("_millis")) {
            return false;
        }
        return SENSITIVE_KEY_PATTERN.matcher(normalized).find();
    }

    /** 剥离路径令牌、查询参数、片段与凭据段，仅保留小写 {@code scheme://host[:port]}。 */
    public static String redactUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "<empty>";
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return "<redacted>";
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            return uri.getPort() > 0
                    ? lowerScheme + "://" + host + ":" + uri.getPort()
                    : lowerScheme + "://" + host;
        } catch (IllegalArgumentException ex) {
            return "<redacted>";
        }
    }

    /** Header 脱敏：敏感头仅输出掩码（API Key 仅留安全前缀）。 */
    public static String redactHeader(String headerName, String value) {
        if (value == null || value.isBlank()) {
            return "<empty>";
        }
        if (headerName != null && SENSITIVE_HEADERS.contains(headerName.trim().toLowerCase(Locale.ROOT))) {
            String trimmed = value.trim();
            if (trimmed.startsWith("tkv_") && trimmed.length() >= 12) {
                return trimmed.substring(0, 12) + "_***";
            }
            return MASK;
        }
        return sanitizeField(value, DEFAULT_MAX_FIELD_BYTES);
    }

    /** 对进入 MDC 的 actor 标识做防注入与长度约束（API Key 仅留前缀，不含明文秘钥）。 */
    public static String sanitizeActor(String rawActor) {
        if (rawActor == null || rawActor.isBlank()) {
            return "anonymous";
        }
        return sanitizeField(rawActor.trim(), 64);
    }

    /**
     * 文本凭据脱敏：屏蔽 HTTP(S) URL 凭据/路径令牌/查询串、JSON/带引号/普通键值凭据、
     * {@code Authorization} 头、非 HTTP 连接串口令与 {@code tkv_*} API Key 原文。
     */
    public static String maskSecrets(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String masked = text;
        masked = HTTP_URL_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(redactUrl(m.group(0))));
        masked = ESCAPED_JSON_SECRET_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(m.group(1) + MASK + m.group(3)));
        masked = DOUBLE_QUOTED_SECRET_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(m.group(1) + MASK + m.group(3)));
        masked = SINGLE_QUOTED_SECRET_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(m.group(1) + MASK + m.group(3)));
        masked = JSON_UNQUOTED_SECRET_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(m.group(1) + "\"" + MASK + "\""));
        masked = UNQUOTED_SECRET_PATTERN.matcher(masked).replaceAll(m -> {
            String val = m.group(2);
            if ("true".equalsIgnoreCase(val) || "false".equalsIgnoreCase(val) || "null".equalsIgnoreCase(val)) {
                return Matcher.quoteReplacement(m.group(0));
            }
            return Matcher.quoteReplacement(m.group(1) + MASK);
        });
        masked = AUTH_HEADER_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(m.group(1) + MASK));
        masked = NON_HTTP_USERINFO_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(m.group(1) + MASK + m.group(3)));
        masked = API_KEY_PATTERN.matcher(masked).replaceAll(m ->
                Matcher.quoteReplacement(m.group(1) + "_" + MASK));
        return masked;
    }

    /**
     * 结构化 {@link JsonNode} 字段级 key-aware 脱敏（F-05/F-06）：
     * <ul>
     *   <li>敏感键的非布尔/非空值整体遮罩为 {@code "***"}；</li>
     *   <li>所有字符串叶子节点先经 {@link #maskSecrets} 再经 {@link #stripControlChars}；</li>
     *   <li>永不在已序列化 JSON 文本上做扁平正则，从根源避免破坏引号与 JSON 结构。</li>
     * </ul>
     */
    public static JsonNode redactJsonNode(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String cleanKey = stripControlChars(entry.getKey());
                JsonNode val = entry.getValue();
                if (isSensitiveKey(cleanKey) && val != null && !val.isNull() && !val.isBoolean()) {
                    out.put(cleanKey, MASK);
                } else if (val != null && val.isString()) {
                    out.put(cleanKey, stripControlChars(maskSecrets(val.asString())));
                } else {
                    out.set(cleanKey, redactJsonNode(val, mapper));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode child : node) {
                if (child != null && child.isString()) {
                    out.add(stripControlChars(maskSecrets(child.asString())));
                } else {
                    out.add(redactJsonNode(child, mapper));
                }
            }
            return out;
        }
        return node;
    }

    /** 脱敏 + 过滤 {@code \r}/{@code \n}/控制字符防日志注入 + 默认 512 B UTF-8 截断。 */
    public static String sanitizeField(String raw) {
        return sanitizeField(raw, DEFAULT_MAX_FIELD_BYTES);
    }

    /** 脱敏 + 过滤控制字符防日志注入 + 自定义字节上限截断。 */
    public static String sanitizeField(String raw, int maxBytes) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String masked = maskSecrets(raw);
        String singleLine = stripControlChars(masked);
        return truncateUtf8(singleLine, Math.max(16, maxBytes));
    }

    /** 过滤 {@code \r}/{@code \n}/{@code \t} 与控制字符防止伪造多行日志。 */
    public static String stripControlChars(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        int len = text.length();
        boolean dirty = false;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                dirty = true;
                break;
            }
        }
        if (!dirty) {
            return text;
        }
        StringBuilder sb = new StringBuilder(len);
        boolean prevSpace = false;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = (c == ' ');
            }
        }
        return sb.toString();
    }

    /** UTF-8 安全字节截断（不切碎多字节码点与代理对）。 */
    public static String truncateUtf8(String text, int maxBytes) {
        if (text == null || text.isEmpty() || maxBytes <= 0) {
            return text == null ? "" : text;
        }
        if (text.length() * 3 <= maxBytes) {
            return text;
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= maxBytes) {
            return text;
        }
        if (maxBytes <= TRUNCATED_SUFFIX_BYTES) {
            return cutUtf8Prefix(text, maxBytes);
        }
        return cutUtf8Prefix(text, maxBytes - TRUNCATED_SUFFIX_BYTES) + TRUNCATED_SUFFIX;
    }

    /** 纯前缀 UTF-8 安全字节截断（无尾缀，适用于文本/Prometheus 预算截断）。 */
    public static String truncateUtf8Raw(String text, int maxBytes) {
        if (text == null || text.isEmpty() || maxBytes <= 0) {
            return "";
        }
        if (text.length() * 3 <= maxBytes) {
            return text;
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= maxBytes) {
            return text;
        }
        return cutUtf8Prefix(text, maxBytes);
    }

    private static String cutUtf8Prefix(String text, int byteBudget) {
        StringBuilder out = new StringBuilder(Math.min(text.length(), byteBudget));
        int used = 0;
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            int cpBytes = utf8Length(cp);
            if (used + cpBytes > byteBudget) {
                break;
            }
            out.appendCodePoint(cp);
            used += cpBytes;
            i += charCount;
        }
        return out.toString();
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    /** 完整转义 {@code "}、{@code \}、{@code \r}、{@code \n}、{@code \t} 与 {@code < 0x20} 控制字符并写入 JSON 字符串。 */
    public static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        if (value != null) {
            int len = value.length();
            for (int i = 0; i < len; i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\r' -> sb.append("\\r");
                    case '\n' -> sb.append("\\n");
                    case '\t' -> sb.append("\\t");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    default -> {
                        if (c < 0x20) {
                            sb.append("\\u00");
                            sb.append(HEX[(c >>> 4) & 0x0F]);
                            sb.append(HEX[c & 0x0F]);
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
        }
        sb.append('"');
    }
}
