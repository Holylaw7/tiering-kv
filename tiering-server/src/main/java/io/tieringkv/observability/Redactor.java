package io.tieringkv.observability;

import io.tieringkv.logging.LogSanitizer;

/**
 * 敏感信息脱敏（ADR-0263 + v7.3.4 统一脱敏收口）：凭据/密钥/token/连接串密码在任何日志
 * 输出前统一替换为 ***，并支持防日志注入清洗与单字段截断。
 */
public final class Redactor {

    private static final String MASK = "***";

    private Redactor() {
    }

    /** 脱敏文本：匹配到的凭据值替换为 ***。 */
    public static String mask(String text) {
        return LogSanitizer.maskSecrets(text);
    }

    /** 脱敏 + 防换行/控制字符日志注入 + 单字段截断（默认 512 B）。 */
    public static String sanitizeForLog(String text) {
        return LogSanitizer.sanitizeField(text);
    }

    /** URL 脱敏：剥离 userinfo、路径令牌、查询参数与片段。 */
    public static String redactUrl(String url) {
        return LogSanitizer.redactUrl(url);
    }

    /** URL 脱敏：user:pass@ 形式。 */
    public static String maskUrl(String url) {
        return mask(url);
    }

    /** 凭据整体脱敏。 */
    public static String maskCredential(String credential) {
        return credential == null || credential.isBlank()
                ? credential : MASK;
    }

    /** 检查文本是否泄露了明文凭据（测试与门禁用）。 */
    public static boolean containsSecret(String text,
                                         String secret) {
        return text != null && secret != null
                && !secret.isBlank()
                && text.contains(secret);
    }
}
