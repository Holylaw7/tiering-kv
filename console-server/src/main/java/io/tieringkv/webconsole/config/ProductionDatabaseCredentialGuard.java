package io.tieringkv.webconsole.config;

import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 生产环境存量数据库管理员弱口令启动门禁（v7.3.3 M4-P2-13）。
 *
 * <p>在 {@link BootstrapDataInitializer} 之后运行：若从开发/演示库直接切换至 {@code prod} profile，
 * 且数据库中仍存在使用默认口令 {@code admin123} 的启用管理员账号，立即阻断启动，防止
 * {@code CONSOLE_ADMIN_PASSWORD} 仅在首启生效而掩盖存量弱口令风险。</p>
 */
@Component
@Profile({"prod", "production"})
@Order(Ordered.LOWEST_PRECEDENCE)
public class ProductionDatabaseCredentialGuard implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ProductionDatabaseCredentialGuard.class);
    private static final String DEFAULT_ADMIN_PASSWORD = "admin123";

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    public ProductionDatabaseCredentialGuard(UserRepository userRepository,
                                             PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        verifyNoDefaultAdminPassword();
    }

    public void verifyNoDefaultAdminPassword() {
        List<User> activeAdmins = userRepository.findByRoleAndStatus(Role.ADMIN, 1);
        for (User admin : activeAdmins) {
            String storedHash = admin.getPassword();
            if (storedHash != null && !storedHash.isBlank()
                    && passwordEncoder.matches(DEFAULT_ADMIN_PASSWORD, storedHash)) {
                OpsStructuredLog.error(log, OpsEventCode.LIFECYCLE_BOOT_GUARD_FAIL, null,
                        "生产安全门禁拒绝启动：存量启用管理员仍在使用默认弱口令",
                        "username", admin.getUsername());
                throw new IllegalStateException(
                        "生产安全门禁拒绝启动：检测到存量启用管理员仍在使用默认口令");
            }
        }
    }
}
