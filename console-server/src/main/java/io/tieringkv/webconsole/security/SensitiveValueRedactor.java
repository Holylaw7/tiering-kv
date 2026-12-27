package io.tieringkv.webconsole.security;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 敏感凭据、URL、Header 与运行日志统一脱敏与防注入工具（v7.3.3 M4-P1-02 + v7.3.4 Phase 1）。
 *
 * <p>集中收敛所有面向 API DTO、审计日志、JSONL 运维日志与诊断包的脱敏、防换行注入与单字段截断策略。</p>
 */
public final class SensitiveValueRedactor {

    public static final int DEFAULT_MAX_FIELD_BYTES = 512;
    private static final String MASK = "***";
    private static final String TRUNCATED_SUFFIX = "...(truncated)";
    private static final int TRUNCATED_SUFFIX_BYTES = TRUNCATED_SUFFIX.getBytes(StandardCharsets.UTF_8).length;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "x-api-key", "cookie", "set-cookie", "x-xsrf-token");

    private static final List<Pattern> SECRET_PATTERNS = List.of(
            Pattern.compile(
                    "(?i)((?:password|passwd|pwd|secret|token|signature|sig|"
                            + "api[_-]?key|access[_-]?key|client[_-]?secret|"
                            + "encryption[_-]?key|credential)\\s*[:=]\\s*)"
                            + "([^&\\s,;\"']+)"),
            Pattern.compile(
                    "(?i)(authorization\\s*[:=]\\s*"
                            + "(?:bearer|basic|digest)\\s+)"
                            + "(\\S+)"),
            Pattern.compile("(://[^:/\\s@]+:)([^@\\s]+)(@)"),
            Pattern.compile("\\b(tkv_[A-Za-z0-9]{8})_[A-Za-z0-9_-]{8,}\\b"),
            Pattern.compile("(https?://[^\\s?#]+)\\?([^\\s#]+)"));

    private SensitiveValueRedactor() {
    }

    /** 剥离路径令牌、查询参数、片段与凭据段，仅保留 {@code scheme://host[:port]}。 */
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
            return uri.getPort() > 0
                    ? scheme + "://" + host + ":" + uri.getPort()
                    : scheme + "://" + host;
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

    /** 文本凭据脱敏：屏蔽口令、Token、Authorization 头、API Key 原文、URL 凭据与查询串。 */
    public static String maskSecrets(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String masked = text;
        for (int idx = 0; idx < SECRET_PATTERNS.size(); idx++) {
            Pattern pattern = SECRET_PATTERNS.get(idx);
            if (idx == 2) {
                masked = pattern.matcher(masked).replaceAll("$1" + MASK + "$3");
            } else if (idx == 3) {
                masked = pattern.matcher(masked).replaceAll("$1_" + MASK);
            } else if (idx == 4) {
                masked = pattern.matcher(masked).replaceAll("$1?<redacted>");
            } else {
                masked = pattern.matcher(masked).replaceAll(matcher -> {
                    if (matcher.groupCount() >= 2 && matcher.group(2) != null) {
                        return matcher.group(1) + MASK;
                    }
                    return matcher.group(0);
                });
            }
        }
        return masked;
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
