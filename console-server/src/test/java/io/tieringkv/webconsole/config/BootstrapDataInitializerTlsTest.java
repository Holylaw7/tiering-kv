package io.tieringkv.webconsole.config;

import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.InstanceCredentialCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Wave 6A（ADR-0383）证伪测试：验证 {@link BootstrapDataInitializer}
 * 对引导实例口令、TLS 开关、主机名校验与自定义 CA PEM 的加密同步、
 * 重复启动幂等性、未配环境变量时的非破坏性保留（绝不清空管理员手工配置），
 * 以及非法/缺失 CA 文件的 Fail-Closed 阻断。
 */
class BootstrapDataInitializerTlsTest {

    @TempDir
    Path tempDir;

    private Path generateSelfSignedCaPem(String filename) throws Exception {
        Path p12 = tempDir.resolve(filename + ".p12");
        Path pem = tempDir.resolve(filename);
        String pwd = "changeit123";
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();

        Process gen = new ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", "ca",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-storetype", "PKCS12",
                "-keystore", p12.toString(),
                "-storepass", pwd,
                "-dname", "CN=tiering-kv-core",
                "-ext", "SAN=DNS:tiering-kv-core,DNS:localhost,IP:127.0.0.1"
        ).redirectErrorStream(true).start();
        assertThat(gen.waitFor()).as("keytool -genkeypair failed: %s",
                new String(gen.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(0);

        Process export = new ProcessBuilder(
                keytool, "-exportcert", "-rfc",
                "-alias", "ca",
                "-keystore", p12.toString(),
                "-storepass", pwd,
                "-file", pem.toString()
        ).redirectErrorStream(true).start();
        assertThat(export.waitFor()).as("keytool -exportcert failed: %s",
                new String(export.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(0);

        return pem;
    }

    private static InstanceCredentialCipher enabledCipher() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (i + 17);
        }
        return new InstanceCredentialCipher(Base64.getEncoder().encodeToString(key));
    }

    @Test
    void bootstrapsEncryptedPasswordAndTlsCaIdempotentlyWithoutSpuriousSaves() throws Exception {
        Path caPemPath = generateSelfSignedCaPem("ca.crt");
        String expectedCa = Files.readString(caPemPath, StandardCharsets.UTF_8).trim();
        InstanceCredentialCipher cipher = enabledCipher();

        AtomicReference<DbInstance> stored = new AtomicReference<>();
        DbInstanceRepository repo = mock(DbInstanceRepository.class);
        when(repo.findByName("tiering-kv")).thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(repo.save(any(DbInstance.class))).thenAnswer(inv -> {
            DbInstance d = inv.getArgument(0);
            stored.set(d);
            return d;
        });

        ConsoleProperties props = new ConsoleProperties();
        props.getBootstrap().setInstance("tiering-kv@tk-tiering-kv-core:6379");
        props.getBootstrap().setInstancePassword("boot-secret-670");
        props.getBootstrap().setInstanceTlsEnabled(true);
        props.getBootstrap().setInstanceTlsVerifyHostname(true);
        props.getBootstrap().setInstanceTlsCaCertPath(caPemPath.toString());

        BootstrapDataInitializer init = new BootstrapDataInitializer(
                mock(UserRepository.class), repo, mock(PasswordEncoder.class), props, cipher);

        // 1. 首次引导写入加密口令与校验过的自定义 CA PEM
        assertThat(init.applyInstanceOverride()).isTrue();
        DbInstance first = stored.get();
        assertThat(first).isNotNull();
        assertThat(first.getHost()).isEqualTo("tk-tiering-kv-core");
        assertThat(first.getPort()).isEqualTo(6379);
        assertThat(first.getPassword()).startsWith(InstanceCredentialCipher.PREFIX);
        assertThat(cipher.decrypt(first.getPassword())).isEqualTo("boot-secret-670");
        assertThat(first.isTlsEnabled()).isTrue();
        assertThat(first.isTlsVerifyHostname()).isTrue();
        assertThat(first.getTlsCaCert()).isEqualTo(expectedCa);

        // 2. 二次重启（即使 AES-GCM 每次随机 IV）必须严格幂等：不触发重复 save
        assertThat(init.applyInstanceOverride()).isFalse();
        verify(repo, times(1)).save(any(DbInstance.class));

        // 3. 轮换引导口令后应检测到明文变化并更新密文
        props.getBootstrap().setInstancePassword("rotated-secret-671");
        assertThat(init.applyInstanceOverride()).isTrue();
        assertThat(cipher.decrypt(stored.get().getPassword())).isEqualTo("rotated-secret-671");
        verify(repo, times(2)).save(any(DbInstance.class));
    }

    @Test
    void unsetBootstrapSecurityFieldsNeverOverwriteManualAdminConfiguration() throws Exception {
        Path caPemPath = generateSelfSignedCaPem("manual-ca.crt");
        String manualCa = Files.readString(caPemPath, StandardCharsets.UTF_8).trim();
        InstanceCredentialCipher cipher = enabledCipher();

        DbInstance existing = new DbInstance();
        existing.setName("tiering-kv");
        existing.setHost("tk-tiering-kv-core");
        existing.setPort(6379);
        existing.setPassword(cipher.encrypt("admin-manual-pw"));
        existing.setTlsEnabled(true);
        existing.setTlsVerifyHostname(false);
        existing.setTlsCaCert(manualCa);

        DbInstanceRepository repo = mock(DbInstanceRepository.class);
        when(repo.findByName("tiering-kv")).thenReturn(Optional.of(existing));

        // 仅设置 bootstrap.instance 地址，不提供 password / tlsEnabled / verifyHostname / caCertPath
        ConsoleProperties props = new ConsoleProperties();
        props.getBootstrap().setInstance("tiering-kv@tk-tiering-kv-core:6379");

        BootstrapDataInitializer init = new BootstrapDataInitializer(
                mock(UserRepository.class), repo, mock(PasswordEncoder.class), props, cipher);

        assertThat(init.applyInstanceOverride()).isFalse();
        assertThat(cipher.decrypt(existing.getPassword())).isEqualTo("admin-manual-pw");
        assertThat(existing.isTlsEnabled()).isTrue();
        assertThat(existing.isTlsVerifyHostname()).isFalse();
        assertThat(existing.getTlsCaCert()).isEqualTo(manualCa);
        verify(repo, times(0)).save(any(DbInstance.class));
    }

    @Test
    void failsClosedWhenBootstrapCaPathIsMissingOrInvalidPem() throws Exception {
        DbInstanceRepository repo = mock(DbInstanceRepository.class);
        when(repo.findByName("tiering-kv")).thenReturn(Optional.empty());

        // 1. 文件不存在
        ConsoleProperties missingProps = new ConsoleProperties();
        missingProps.getBootstrap().setInstance("tiering-kv@127.0.0.1:6379");
        missingProps.getBootstrap().setInstanceTlsEnabled(true);
        missingProps.getBootstrap().setInstanceTlsCaCertPath(tempDir.resolve("does-not-exist.crt").toString());

        BootstrapDataInitializer missingInit = new BootstrapDataInitializer(
                mock(UserRepository.class), repo, mock(PasswordEncoder.class), missingProps, enabledCipher());
        assertThatThrownBy(missingInit::applyInstanceOverride)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不存在或不可读");

        // 2. 内容非合法 X.509 PEM
        Path corruptCa = Files.writeString(tempDir.resolve("corrupt.crt"), "NOT-A-VALID-PEM");
        ConsoleProperties corruptProps = new ConsoleProperties();
        corruptProps.getBootstrap().setInstance("tiering-kv@127.0.0.1:6379");
        corruptProps.getBootstrap().setInstanceTlsEnabled(true);
        corruptProps.getBootstrap().setInstanceTlsCaCertPath(corruptCa.toString());

        BootstrapDataInitializer corruptInit = new BootstrapDataInitializer(
                mock(UserRepository.class), repo, mock(PasswordEncoder.class), corruptProps, enabledCipher());
        assertThatThrownBy(corruptInit::applyInstanceOverride)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("非法");
    }
}
