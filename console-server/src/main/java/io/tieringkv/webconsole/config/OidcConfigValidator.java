package io.tieringkv.webconsole.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * OIDC 启动期无条件 Fail-Closed 校验器（Wave 8B / ADR-0390，全 profile 生效）：
 * <ul>
 *   <li>OIDC 开启时必须完整提供 {@code issuer-uri} / {@code client-id} / {@code client-secret} / {@code redirect-uri}；</li>
 *   <li>{@code unmapped-role-policy} 仅允许 {@code DENY} 或 {@code VIEWER}，绝不允许未映射用户默认提权为 ADMIN/OPS；</li>
 *   <li>{@code unmapped-role-policy=DENY} 时必须至少配置一组角色映射；</li>
 *   <li>严禁在 OIDC 关闭时关闭本地登录（防止控制台完全锁死）。</li>
 * </ul>
 */
@Component
public class OidcConfigValidator implements InitializingBean {

    private final ConsoleProperties properties;

    public OidcConfigValidator(ConsoleProperties properties) {
        this.properties = properties;
    }

    @Override
    public void afterPropertiesSet() {
        List<String> errors = validate(properties.getOidc());
        if (!errors.isEmpty()) {
            throw new IllegalStateException("OIDC 配置校验失败，拒绝启动：" + String.join("; ", errors));
        }
    }

    public static List<String> validate(ConsoleProperties.Oidc oidc) {
        List<String> errors = new ArrayList<>();
        if (oidc == null) {
            return errors;
        }
        if (!oidc.isEnabled()) {
            if (!oidc.isLocalLoginEnabled()) {
                errors.add("OIDC 未启用时禁止关闭本地口令登录（console.oidc.local-login-enabled）");
            }
            return errors;
        }
        validateUrl(oidc.getIssuerUri(), "console.oidc.issuer-uri", oidc.isAllowInsecureHttp(), errors);
        if (isBlank(oidc.getClientId())) {
            errors.add("console.oidc.client-id 不能为空");
        }
        if (isBlank(oidc.getClientSecret())) {
            errors.add("console.oidc.client-secret 不能为空");
        }
        validateUrl(oidc.getRedirectUri(), "console.oidc.redirect-uri", oidc.isAllowInsecureHttp(), errors);
        if (!isBlank(oidc.getAuthorizationEndpoint())) {
            validateUrl(oidc.getAuthorizationEndpoint(), "console.oidc.authorization-endpoint",
                    oidc.isAllowInsecureHttp(), errors);
        }
        if (!isBlank(oidc.getTokenEndpoint())) {
            validateUrl(oidc.getTokenEndpoint(), "console.oidc.token-endpoint",
                    oidc.isAllowInsecureHttp(), errors);
        }
        if (!isBlank(oidc.getJwksUri())) {
            validateUrl(oidc.getJwksUri(), "console.oidc.jwks-uri",
                    oidc.isAllowInsecureHttp(), errors);
        }
        String policy = oidc.getUnmappedRolePolicy() == null
                ? "" : oidc.getUnmappedRolePolicy().trim().toUpperCase(Locale.ROOT);
        if (!"DENY".equals(policy) && !"VIEWER".equals(policy)) {
            errors.add("console.oidc.unmapped-role-policy 只能为 DENY 或 VIEWER（禁止默认提权）");
        } else if ("DENY".equals(policy)
                && isEmptyGroups(oidc.getAdminGroups())
                && isEmptyGroups(oidc.getOpsGroups())
                && isEmptyGroups(oidc.getViewerGroups())) {
            errors.add("unmapped-role-policy=DENY 时必须至少配置 admin-groups/ops-groups/viewer-groups 之一");
        }
        return errors;
    }

    private static void validateUrl(String raw, String field, boolean allowHttp, List<String> errors) {
        if (isBlank(raw)) {
            errors.add(field + " 不能为空");
            return;
        }
        try {
            URI uri = URI.create(raw.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme) && !(allowHttp && "http".equals(scheme))) {
                errors.add(field + " 必须使用 https://"
                        + (allowHttp ? " 或 http://" : "（明文 http 仅开发测试显式开启 allow-insecure-http 时允许）"));
            }
            if (isBlank(uri.getHost())) {
                errors.add(field + " 缺少合法主机名");
            }
        } catch (IllegalArgumentException ex) {
            errors.add(field + " URL 格式非法");
        }
    }

    private static boolean isEmptyGroups(List<String> groups) {
        if (groups == null || groups.isEmpty()) {
            return true;
        }
        return groups.stream().allMatch(OidcConfigValidator::isBlank);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
