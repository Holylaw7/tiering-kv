package io.tieringkv.webconsole.security;

import java.net.URI;

/**
 * 敏感凭据与 URL 统一脱敏工具（v7.3.3 M4-P1-02）。
 *
 * <p>集中收敛所有面向 API DTO、审计日志与运行日志的 URL 脱敏策略：
 * 仅保留 {@code scheme://host[:port]}，剥离 userinfo、路径令牌、查询参数与片段。</p>
 */
public final class SensitiveValueRedactor {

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
}
