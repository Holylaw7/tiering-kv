package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.BusinessException;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 4 U2（ADR-0380）K8s API Server 专用 SSRF 防护证伪测试：
 * 验证默认放行 RFC1918 VPC 私网与集群内 DNS，同时硬拦截云元数据、环回、非 HTTPS、多播与 DNS Rebinding。
 */
class K8sEndpointGuardTest {

    private static InetAddress ip(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    @Test
    void allowsRfc1918VpcPrivateAndClusterInternalDnsByDefault() {
        OutboundUrlGuard.HostResolver resolver = host -> switch (host) {
            case "kubernetes.default.svc" -> new InetAddress[]{ip("10.96.0.1")};
            case "k8s-east.vpc.internal" -> new InetAddress[]{ip("172.16.20.8")};
            case "k8s-onprem.local" -> new InetAddress[]{ip("192.168.50.10")};
            default -> new InetAddress[]{ip(host)};
        };
        K8sEndpointGuard guard = new K8sEndpointGuard(false, false, List.of(), resolver);

        assertThat(guard.validateForRegistration("https://10.96.0.1:443/"))
                .isEqualTo("https://10.96.0.1:443");
        assertThat(guard.validateForRegistration("https://172.16.20.8:6443"))
                .isEqualTo("https://172.16.20.8:6443");
        assertThat(guard.validateForRegistration("https://192.168.50.10:6443"))
                .isEqualTo("https://192.168.50.10:6443");
        assertThat(guard.validateForRegistration("https://[fd00::1]:6443"))
                .isEqualTo("https://[fd00::1]:6443");
        assertThat(guard.validateForRegistration("https://kubernetes.default.svc"))
                .isEqualTo("https://kubernetes.default.svc");
        assertThat(guard.verifyForRequest("https://k8s-east.vpc.internal:6443"))
                .containsExactly(ip("172.16.20.8"));
        assertThat(guard.verifyForRequest("https://k8s-onprem.local:6443"))
                .containsExactly(ip("192.168.50.10"));
    }

    @Test
    void hardBlocksCloudMetadataLoopbackNonHttpsMulticastAndSyntaxAbuse() {
        OutboundUrlGuard.HostResolver resolver = host -> new InetAddress[]{ip(host)};
        K8sEndpointGuard guard = new K8sEndpointGuard(false, false, List.of(), resolver);

        // 非 HTTPS / 内嵌凭据 / query / fragment
        assertThatThrownBy(() -> guard.validateForRegistration("http://10.96.0.1:6443"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("https://");
        assertThatThrownBy(() -> guard.validateForRegistration("https://admin:secret@10.96.0.1:6443"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("内嵌认证");
        assertThatThrownBy(() -> guard.validateForRegistration("https://10.96.0.1:6443?foo=bar"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("查询参数");

        // 云元数据 IP 与主机名（AWS/GCP/Azure/阿里云/IPv6 Link-Local/映射 IPv6/NAT64）
        for (String blocked : List.of(
                "https://169.254.169.254",
                "https://100.100.100.200",
                "https://[fe80::1]:6443",
                "https://[::ffff:169.254.169.254]:443",
                "https://[64:ff9b::169.254.169.254]:443",
                "https://metadata.google.internal",
                "https://metadata.goog",
                "https://instance-data")) {
            assertThatThrownBy(() -> guard.validateForRegistration(blocked))
                    .as("must block cloud metadata: %s", blocked)
                    .isInstanceOf(BusinessException.class);
        }

        // 环回 / 未指定 / 多播 / 保留地址
        for (String blocked : List.of(
                "https://127.0.0.1:6443",
                "https://[::1]:6443",
                "https://localhost:6443",
                "https://api.localhost:6443",
                "https://0.0.0.0:6443",
                "https://224.0.0.1:6443",
                "https://240.0.0.1:6443",
                "https://[ff02::1]:6443")) {
            assertThatThrownBy(() -> guard.validateForRegistration(blocked))
                    .as("must block loopback/multicast/reserved: %s", blocked)
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void defeatsDnsRebindingBetweenRegistrationAndRequestTime() {
        AtomicBoolean rebindToMetadata = new AtomicBoolean(false);
        OutboundUrlGuard.HostResolver dynamicResolver = host -> {
            if (!rebindToMetadata.get()) {
                return new InetAddress[]{ip("10.96.0.15")};
            }
            return new InetAddress[]{ip("10.96.0.15"), ip("169.254.169.254")};
        };
        K8sEndpointGuard guard = new K8sEndpointGuard(false, false, List.of(), dynamicResolver);

        // 注册期返回合法 VPC IP
        assertThat(guard.validateForRegistration("https://rebind-k8s.example.com:6443"))
                .isEqualTo("https://rebind-k8s.example.com:6443");

        // 发包期 DNS 突变夹带云元数据 IP -> fail-closed 拦截
        rebindToMetadata.set(true);
        assertThatThrownBy(() -> guard.verifyForRequest("https://rebind-k8s.example.com:6443"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("云元数据");
    }

    @Test
    void respectsOptionalAllowedApiCidrsWhileKeepingCloudMetadataHardBlocked() {
        OutboundUrlGuard.HostResolver resolver = host -> switch (host) {
            case "k8s-allowed.internal" -> new InetAddress[]{ip("10.20.1.5")};
            case "k8s-other-vpc.internal" -> new InetAddress[]{ip("10.30.1.5")};
            case "evil-meta.internal" -> new InetAddress[]{ip("169.254.169.254")};
            default -> new InetAddress[]{ip(host)};
        };
        K8sEndpointGuard guard = new K8sEndpointGuard(
                false, false, List.of("10.20.0.0/16", "evil-meta.internal"), resolver);

        assertThat(guard.verifyForRequest("https://k8s-allowed.internal:6443"))
                .containsExactly(ip("10.20.1.5"));
        assertThatThrownBy(() -> guard.verifyForRequest("https://k8s-other-vpc.internal:6443"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("allowed-api-cidrs");
        // 即便主机名在白名单中，解析到云元数据仍硬拦截
        assertThatThrownBy(() -> guard.verifyForRequest("https://evil-meta.internal:6443"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("云元数据");
    }

    @Test
    void failsClosedOnDnsResolutionErrorAtRequestTimeAndAllowsLoopbackOnlyWhenFlagged() {
        OutboundUrlGuard.HostResolver failing = host -> {
            throw new UnknownHostException("NXDOMAIN: " + host);
        };
        K8sEndpointGuard strict = new K8sEndpointGuard(false, false, List.of(), failing);
        // 注册期对暂不可解析域名放行，发包期 fail-closed
        assertThat(strict.validateForRegistration("https://offline-cluster.internal:6443"))
                .isEqualTo("https://offline-cluster.internal:6443");
        assertThatThrownBy(() -> strict.verifyForRequest("https://offline-cluster.internal:6443"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无法解析");

        // 显式测试开关允许 http + loopback，但仍硬拦截云元数据
        K8sEndpointGuard testMode = new K8sEndpointGuard(true, true, List.of(), host -> new InetAddress[]{ip(host)});
        assertThat(testMode.validateForRegistration("http://127.0.0.1:18443"))
                .isEqualTo("http://127.0.0.1:18443");
        assertThatThrownBy(() -> testMode.validateForRegistration("http://169.254.169.254"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("云元数据");
    }
}
