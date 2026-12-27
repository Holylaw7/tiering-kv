package io.tieringkv.logging;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 统一日志脱敏、防注入与单字段截断工具（v7.3.4 Phase 1）：
 * <ul>
 *   <li>屏蔽凭据键值、{@code Authorization} 头、{@code tkv_*} API Key 明文与 URL 凭据/令牌；</li>
 *   <li>清洗 {@code \r}/{@code \n} 及 ASCII 控制字符防止日志行伪造注入；</li>
 *   <li>按 UTF-8 字节长度截断超长字段（默认 512 B），确保零拆半码点或代理对；</li>
 *   <li>提供零三方依赖的 JSON 字符串转义写入器。</li>
 * </ul>
 */
public final class LogSanitizer {

    public static final int DEFAULT_MAX_FIELD_BYTES = 512;
    private static final String MASK = "***";
    private static final String TRUNCATED_SUFFIX = "...(truncated)";
    private static final int TRUNCATED_SUFFIX_BYTES = TRUNCATED_SUFFIX.getBytes(StandardCharsets.UTF_8).length;

    private static final List<Pattern> SECRET_PATTERNS = List.of(
            Pattern.compile(
                    "(?i)((?:password|passwd|pwd|secret|token|"
                            + "api[_-]?key|access[_-]?key|"
                            + "key|credential)\\s*=\\s*)"
                            + "([^&\\s,;]+)"),
            Pattern.compile(
                    "(?i)(authorization\\s*[:=]\\s*"
                            + "(?:bearer|basic|digest)\\s+)"
                            + "(\\S+)"),
            Pattern.compile("(://[^:/\\s@]+:)([^@\\s]+)(@)"),
            Pattern.compile("\\b(tkv_[A-Za-z0-9]{8})_[A-Za-z0-9_-]{8,}\\b"));

    private LogSanitizer() {
    }

    /** 凭据与敏感值脱敏（保留语义前后缀，屏蔽真实秘钥）。 */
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

    /** 剥离 URL 凭据段、路径令牌、查询参数与片段，仅保留 {@code scheme://host[:port]}。 */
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

    /** 脱敏 + 防换行/控制字符日志注入 + 单字段默认 512 B UTF-8 截断。 */
    public static String sanitizeField(String raw) {
        return sanitizeField(raw, DEFAULT_MAX_FIELD_BYTES);
    }

    /** 脱敏 + 防换行/控制字符日志注入 + 自定义上限 UTF-8 截断。 */
    public static String sanitizeField(String raw, int maxBytes) {
        if (raw == null) {
            return "";
        }
        if (raw.isEmpty()) {
            return "";
        }
        String masked = maskSecrets(raw);
        String singleLine = stripControlChars(masked);
        return truncateUtf8(singleLine, Math.max(16, maxBytes));
    }

    /** 将 {@code \r}/{@code \n}/{@code \t} 与控制字符折叠为单个空格，杜绝伪造多行日志。 */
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

    /** 按 UTF-8 字节上限安全截断（永不切碎多字节码点或 UTF-16 代理对）。 */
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

    /** 零三方依赖写入合法 JSON 字符串字面量（完整转义引号、反斜杠与全部 {@code < 0x20} 控制字符）。 */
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

    private static final char[] HEX = "0123456789abcdef".toCharArray();
}
