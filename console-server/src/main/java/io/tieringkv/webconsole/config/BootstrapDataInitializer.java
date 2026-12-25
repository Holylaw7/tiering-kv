package io.tieringkv.webconsole.config;

import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.resp.RespClient;
import io.tieringkv.webconsole.security.InstanceCredentialCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * 首次启动引导：
 * <ol>
 *   <li>无用户时创建默认管理员；</li>
 *   <li>按 {@code console.bootstrap.instance}（形如
 *       {@code name@host:port}）修正默认实例地址——容器部署时数据面在
 *       另一个容器里，127.0.0.1 不可达。</li>
 * </ol>
 */
@Component
@Order(0)
public class BootstrapDataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapDataInitializer.class);

    private final UserRepository userRepository;
    private final DbInstanceRepository instanceRepository;
    private final PasswordEncoder passwordEncoder;
    private final ConsoleProperties properties;
    private final InstanceCredentialCipher cipher;

    public BootstrapDataInitializer(UserRepository userRepository,
                                    DbInstanceRepository instanceRepository,
                                    PasswordEncoder passwordEncoder,
                                    ConsoleProperties properties) {
        this(userRepository, instanceRepository, passwordEncoder, properties,
                new InstanceCredentialCipher((String) null));
    }

    @Autowired
    public BootstrapDataInitializer(UserRepository userRepository,
                                    DbInstanceRepository instanceRepository,
                                    PasswordEncoder passwordEncoder,
                                    ConsoleProperties properties,
                                    InstanceCredentialCipher cipher) {
        this.userRepository = userRepository;
        this.instanceRepository = instanceRepository;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.cipher = cipher == null ? new InstanceCredentialCipher((String) null) : cipher;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureAdmin();
        applyInstanceOverride();
    }

    void ensureAdmin() {
        if (userRepository.count() > 0) {
            return;
        }
        String username = properties.getBootstrap().getAdminUsername();
        String raw = properties.getBootstrap().getAdminPassword();
        boolean customized = raw != null && !raw.isBlank();
        User admin = new User();
        admin.setUsername(username == null || username.isBlank() ? "admin" : username);
        admin.setPassword(passwordEncoder.encode(customized ? raw : "admin123"));
        admin.setNickname("系统管理员");
        admin.setRole(Role.ADMIN);
        admin.setStatus(1);
        try {
            userRepository.save(admin);
        } catch (DataIntegrityViolationException ex) {
            log.info("初始管理员 {} 已由其他副本并发创建，跳过重复引导", admin.getUsername());
            return;
        }
        if (customized) {
            log.info("已创建初始管理员 {}（口令来自配置，不打印）", admin.getUsername());
        } else {
            log.warn("已创建默认管理员 {} / admin123，请立即登录后修改口令", admin.getUsername());
        }
    }

    /**
     * 按配置修正/创建默认实例。配置为空表示沿用 Flyway 种子的本机实例。
     *
     * @return 是否发生了写库
     */
    boolean applyInstanceOverride() {
        String spec = properties.getBootstrap().getInstance();
        if (spec == null || spec.isBlank()) {
            return false;
        }
        String name = "local-6379";
        String hostPort = spec.trim();
        int at = hostPort.indexOf('@');
        if (at > 0) {
            name = hostPort.substring(0, at).trim();
            hostPort = hostPort.substring(at + 1).trim();
        }
        int colon = hostPort.lastIndexOf(':');
        String host = colon > 0 ? hostPort.substring(0, colon) : hostPort;
        int port = 6379;
        if (colon > 0) {
            try {
                port = Integer.parseInt(hostPort.substring(colon + 1));
            } catch (NumberFormatException ex) {
                log.warn("console.bootstrap.instance 端口非法：{}，使用 6379", spec);
            }
        }
        Optional<DbInstance> existing = instanceRepository.findByName(name);
        DbInstance instance = existing.orElseGet(DbInstance::new);
        boolean changed = existing.isEmpty()
                || !host.equals(instance.getHost())
                || port != instance.getPort();
        instance.setName(name);
        instance.setHost(host);
        instance.setPort(port);
        if (existing.isEmpty()) {
            instance.setRemark("容器引导创建");
            instance.setEnabled(true);
        }

        // ADR-0383 幂等边界：仅当对应引导环境变量显式提供时同步口令、TLS 开关与自定义 CA；
        // 未提供时严禁清空或覆盖管理员在控制台手工维护的配置。
        ConsoleProperties.Bootstrap bootstrap = properties.getBootstrap();
        String rawPassword = bootstrap.getInstancePassword();
        if (rawPassword != null && !rawPassword.isBlank()) {
            String currentPlain = safeDecrypt(instance.getPassword());
            boolean needsEncryptUpgrade = cipher.isEnabled()
                    && (instance.getPassword() == null
                        || !instance.getPassword().startsWith(InstanceCredentialCipher.PREFIX));
            if (!Objects.equals(rawPassword, currentPlain) || needsEncryptUpgrade) {
                instance.setPassword(cipher.encrypt(rawPassword));
                changed = true;
            }
        }
        Boolean tlsEnabled = bootstrap.getInstanceTlsEnabled();
        if (tlsEnabled != null && instance.isTlsEnabled() != tlsEnabled) {
            instance.setTlsEnabled(tlsEnabled);
            changed = true;
        }
        Boolean verifyHostname = bootstrap.getInstanceTlsVerifyHostname();
        if (verifyHostname != null && instance.isTlsVerifyHostname() != verifyHostname) {
            instance.setTlsVerifyHostname(verifyHostname);
            changed = true;
        }
        String caCertPath = bootstrap.getInstanceTlsCaCertPath();
        if (caCertPath != null && !caCertPath.isBlank()) {
            String caPem = loadAndValidateCaPem(caCertPath.trim());
            if (!Objects.equals(caPem, instance.getTlsCaCert())) {
                instance.setTlsCaCert(caPem);
                changed = true;
            }
        }

        if (!changed) {
            return false;
        }
        try {
            instanceRepository.save(instance);
        } catch (DataIntegrityViolationException ex) {
            log.info("默认实例 {} 已由其他副本并发引导，跳过重复写入", name);
            return false;
        }
        log.info("默认实例已指向 {}:{}（name={}, tls={}, auth={}）",
                host, port, name, instance.isTlsEnabled(),
                instance.getPassword() != null && !instance.getPassword().isBlank());
        return true;
    }

    private String safeDecrypt(String stored) {
        if (stored == null) {
            return null;
        }
        try {
            return cipher.decrypt(stored);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String loadAndValidateCaPem(String caCertPath) {
        Path path = Path.of(caCertPath);
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalStateException("引导实例 TLS CA 证书文件不存在或不可读：" + path);
        }
        String pem;
        try {
            pem = Files.readString(path, StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("读取引导实例 TLS CA 证书失败：" + path, ex);
        }
        if (pem.isBlank()) {
            throw new IllegalStateException("引导实例 TLS CA 证书文件为空：" + path);
        }
        try {
            RespClient.validateCaCertPem(pem);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("引导实例 TLS CA 证书非法：" + ex.getMessage(), ex);
        }
        return pem;
    }
}