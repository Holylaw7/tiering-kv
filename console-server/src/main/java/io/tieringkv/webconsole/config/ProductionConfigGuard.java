package io.tieringkv.webconsole.config;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 生产配置安全启动门禁（ADR-0368）。
 *
 * <p>只在 prod / production profile 生效，在 bean 初始化阶段校验；Tomcat 在上下文刷新末尾才启动，
 * 因此这里的失败发生在服务对外可用之前。日志只输出配置项名称与原因，绝不输出密钥或口令。
 */
@Component
@Profile({"prod", "production"})
public class ProductionConfigGuard implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(ProductionConfigGuard.class);

    /** 已知开发默认密钥：出现即视为未配置。 */
    public static final String DEFAULT_JWT_SECRET =
            "tiering-kv-console-dev-secret-key-change-me-please-0123456789";

    private static final Set<String> WEAK_DB_PASSWORDS = Set.of(
            "root", "password", "changeme", "change-me", "admin123", "123456", "12345678", "tk_root_pwd");

    private static final Set<String> WEAK_S3_CREDENTIALS = Set.of(
            "minioadmin", "rustfsadmin", "admin", "root", "password", "changeme", "change-me", "12345678");

    /** 示例/模板占位词：命中即视为未替换 .env.example 占位凭据（v7.3.3 M5-P1-06）。 */
    private static final List<String> PLACEHOLDER_MARKERS = List.of(
            "replace_with", "replace-with", "replace_", "change-me", "change_me",
            "changeme", "please-change", "please_change", "placeholder", "example");

    private final ConsoleProperties properties;
    private final Environment environment;

    public ProductionConfigGuard(ConsoleProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /** 一条检查结果：只含配置项名称与原因，不含值。 */
    public record Finding(String level, String key, String message) {
    }

    @Override
    public void afterPropertiesSet() {
        List<Finding> findings = check();
        for (Finding f : findings) {
            switch (f.level()) {
                case "FATAL" -> log.error("生产配置不通过：{} - {}", f.key(), f.message());
                case "WARN" -> log.warn("生产配置提醒：{} - {}", f.key(), f.message());
                default -> log.info("生产配置：{} - {}", f.key(), f.message());
            }
        }
        List<String> fatalKeys = findings.stream()
                .filter(f -> "FATAL".equals(f.level()))
                .map(Finding::key)
                .toList();
        if (!fatalKeys.isEmpty()) {
            OpsStructuredLog.error(log, OpsEventCode.LIFECYCLE_BOOT_GUARD_FAIL, null,
                    "生产配置校验失败，拒绝启动",
                    "fatalKeys", String.join(",", fatalKeys));
            throw new IllegalStateException("生产配置校验失败，拒绝启动：" + String.join(", ", fatalKeys));
        }
        log.info("生产配置校验通过（{} 项）", findings.size());
    }

    /** 纯函数式校验，便于单测；不读取任何需要网络或数据库的资源。 */
    public List<Finding> check() {
        List<Finding> out = new ArrayList<>();
        checkJwt(out);
        checkDatabase(out);
        checkAdmin(out);
        checkEncryptionKey(out);
        checkWebhookSsrf(out);
        checkKubernetesSecurity(out);
        checkOidc(out);
        checkSpringDoc(out);
        checkBackupStorage(out);
        if (out.stream().noneMatch(f -> "FATAL".equals(f.level()))) {
            out.add(new Finding("INFO", "production-gate", "所有强制项通过"));
        }
        return out;
    }

    private void checkJwt(List<Finding> out) {
        String secret = properties.getJwt() == null ? null : properties.getJwt().getSecret();
        String key = "console.jwt.secret";
        if (secret == null || secret.isBlank()) {
            out.add(new Finding("FATAL", key, "未配置"));
            return;
        }
        if (DEFAULT_JWT_SECRET.equals(secret)) {
            out.add(new Finding("FATAL", key, "仍为开发默认值"));
            return;
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            out.add(new Finding("FATAL", key, "长度不足 32 字节，不满足 HS256 密钥要求"));
            return;
        }
        long distinct = secret.chars().distinct().count();
        if (distinct < 10) {
            out.add(new Finding("FATAL", key, "字符多样性不足（疑似重复字符构造的弱密钥）"));
            return;
        }
        if (isPlaceholderValue(secret)) {
            out.add(new Finding("FATAL", key, "包含示例占位文本"));
            return;
        }
        out.add(new Finding("INFO", key, "已配置，长度与多样性满足要求"));
    }

    private void checkDatabase(List<Finding> out) {
        String password = environment.getProperty("spring.datasource.password", "");
        String user = environment.getProperty("spring.datasource.username", "");
        String url = environment.getProperty("spring.datasource.url", "");
        if (password == null || password.isBlank()) {
            out.add(new Finding("FATAL", "spring.datasource.password", "数据库口令为空"));
        } else if (WEAK_DB_PASSWORDS.contains(password.toLowerCase(Locale.ROOT)) || isPlaceholderValue(password)) {
            out.add(new Finding("FATAL", "spring.datasource.password", "使用了示例占位值或弱口令"));
        } else {
            out.add(new Finding("INFO", "spring.datasource.password", "已配置"));
        }
        if ("root".equalsIgnoreCase(user)) {
            out.add(new Finding("WARN", "spring.datasource.username", "使用 root 账户，建议最小权限账户"));
        }
        if (url != null && (url.contains("127.0.0.1") || url.contains("localhost"))) {
            out.add(new Finding("WARN", "spring.datasource.url", "指向本机地址，确认是否符合部署拓扑"));
        }
    }

    private void checkAdmin(List<Finding> out) {
        String password = properties.getBootstrap() == null ? null : properties.getBootstrap().getAdminPassword();
        String key = "CONSOLE_ADMIN_PASSWORD";
        if (password == null || password.isBlank()) {
            out.add(new Finding("FATAL", key, "未配置初始管理员口令"));
            return;
        }
        if (password.equalsIgnoreCase("admin123")) {
            out.add(new Finding("FATAL", key, "仍为默认口令"));
            return;
        }
        if (password.length() < 12) {
            out.add(new Finding("FATAL", key, "长度不足 12 位"));
            return;
        }
        if (isPlaceholderValue(password)) {
            out.add(new Finding("FATAL", key, "使用了示例占位值"));
            return;
        }
        out.add(new Finding("INFO", key, "已配置"));
    }

    private void checkEncryptionKey(List<Finding> out) {
        ConsoleProperties.Security sec = properties.getSecurity();
        String encKey = sec == null ? null : sec.getEncryptionKey();
        boolean required = sec != null && sec.isRequireEncryptionInProd();
        String key = "console.security.encryption-key";
        if (encKey == null || encKey.isBlank()) {
            out.add(new Finding(required ? "FATAL" : "WARN", key,
                    required
                            ? "生产严格模式已开启，但未配置静态加密主密钥（CONSOLE_ENCRYPTION_KEY）"
                            : "未配置实例凭据静态加密主密钥（CONSOLE_ENCRYPTION_KEY），实例口令将以明文落库"));
            return;
        }
        if (encKey.getBytes(StandardCharsets.UTF_8).length < 16) {
            out.add(new Finding("FATAL", key, "静态加密主密钥长度不足 16 字节"));
            return;
        }
        if (isPlaceholderValue(encKey)) {
            out.add(new Finding("FATAL", key, "静态加密主密钥包含示例占位文本"));
            return;
        }
        out.add(new Finding("INFO", key, "已配置"));
    }

    private void checkWebhookSsrf(List<Finding> out) {
        ConsoleProperties.Security sec = properties.getSecurity();
        if (sec == null) {
            return;
        }
        if (!sec.isBlockPrivateWebhookUrls()) {
            out.add(new Finding("WARN", "console.security.block-private-webhook-urls",
                    "生产环境已关闭 Webhook 私网/元数据 SSRF 防护，建议开启并仅通过 webhook-allowed-cidrs 放行必要内网地址"));
        }
        List<String> allowed = sec.getWebhookAllowedCidrs();
        if (allowed != null) {
            for (String entry : allowed) {
                if (isOverlyBroadCidr(entry)) {
                    out.add(new Finding("WARN", "console.security.webhook-allowed-cidrs",
                            "检测到过宽的 Webhook 白名单网段，生产环境禁止放行 /12 及以上大网段（如 10.0.0.0/8、0.0.0.0/0），请收敛为精确网关 IP 或极小网段"));
                    break;
                }
            }
        }
    }

    private static boolean isOverlyBroadCidr(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String trimmed = raw.trim();
        int slash = trimmed.indexOf('/');
        if (slash <= 0 || slash == trimmed.length() - 1) {
            return false;
        }
        String addrPart = trimmed.substring(0, slash).trim();
        try {
            int prefixLen = Integer.parseInt(trimmed.substring(slash + 1).trim());
            boolean isIpv6 = addrPart.contains(":");
            return isIpv6 ? prefixLen <= 32 : prefixLen <= 12;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private void checkKubernetesSecurity(List<Finding> out) {
        ConsoleProperties.Kubernetes k8s = properties.getKubernetes();
        if (k8s == null) {
            return;
        }
        // v6.5.1 P0-17：生产环境严禁开启 K8s 开发/测试放宽开关
        if (k8s.isAllowInsecureHttp()) {
            out.add(new Finding("FATAL", "console.kubernetes.allow-insecure-http",
                    "生产环境禁止允许明文 http:// 连接 Kubernetes API Server（请关闭 CONSOLE_K8S_ALLOW_INSECURE_HTTP）"));
        }
        if (k8s.isAllowLoopback()) {
            out.add(new Finding("FATAL", "console.kubernetes.allow-loopback",
                    "生产环境禁止放行 Kubernetes API Server 环回地址（请关闭 CONSOLE_K8S_ALLOW_LOOPBACK）"));
        }
    }

    private void checkOidc(List<Finding> out) {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        if (oidc == null || !oidc.isEnabled()) {
            return;
        }
        if (oidc.isAllowInsecureHttp()) {
            out.add(new Finding("FATAL", "console.oidc.allow-insecure-http",
                    "生产环境严禁允许明文 http:// 连接 OIDC IdP（请关闭 CONSOLE_OIDC_ALLOW_INSECURE_HTTP）"));
        }
        List<String> errors = OidcConfigValidator.validate(oidc);
        for (String err : errors) {
            out.add(new Finding("FATAL", "console.oidc", err));
        }
        if (errors.isEmpty() && !oidc.isAllowInsecureHttp()) {
            out.add(new Finding("INFO", "console.oidc", "OIDC 已通过安全校验"));
        }
    }

    private void checkSpringDoc(List<Finding> out) {
        boolean apiDocsEnabled = Boolean.parseBoolean(
                environment.getProperty("springdoc.api-docs.enabled", "true"));
        boolean swaggerEnabled = Boolean.parseBoolean(
                environment.getProperty("springdoc.swagger-ui.enabled", "true"));
        if (apiDocsEnabled || swaggerEnabled) {
            out.add(new Finding("WARN", "springdoc",
                    "生产环境建议关闭 /v3/api-docs 与 /swagger-ui.html（springdoc.*.enabled=false）"));
        }
    }

    private void checkBackupStorage(List<Finding> out) {
        if (properties.getBackup() == null
                || !"s3".equalsIgnoreCase(properties.getBackup().getStorageType())) {
            return;
        }
        ConsoleProperties.S3 s3 = properties.getBackup().getS3();
        if (s3 == null || s3.getBucket() == null || s3.getBucket().isBlank()) {
            out.add(new Finding("FATAL", "console.backup.s3.bucket", "启用 storage-type=s3 时必须配置存储桶"));
        }
        if (s3 != null) {
            String accessKey = s3.getAccessKey();
            String secretKey = s3.getSecretKey();
            boolean hasAccess = accessKey != null && !accessKey.isBlank();
            boolean hasSecret = secretKey != null && !secretKey.isBlank();
            if (hasAccess != hasSecret) {
                out.add(new Finding("FATAL", "console.backup.s3.credentials",
                        "access-key 与 secret-key 必须成对配置"));
            } else if (hasAccess && (isWeakOrPlaceholderS3Credential(accessKey)
                    || isWeakOrPlaceholderS3Credential(secretKey))) {
                out.add(new Finding("FATAL", "console.backup.s3.credentials",
                        "S3 对象存储凭据使用了示例占位值或默认弱口令"));
            }
        }
    }

    static boolean isPlaceholderValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        for (String marker : PLACEHOLDER_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWeakOrPlaceholderS3Credential(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return WEAK_S3_CREDENTIALS.contains(lower) || isPlaceholderValue(raw);
    }
}
