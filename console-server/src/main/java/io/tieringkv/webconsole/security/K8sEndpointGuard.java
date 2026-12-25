package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 面向多 Kubernetes API Server 联邦出站的专用 SSRF 防护校验器（Wave 4 U2，ADR-0380）：
 * <ul>
 *   <li>默认强制 {@code https://}（仅在显式开启 {@code console.kubernetes.allow-insecure-http=true} 时允许 {@code http://}），
 *       严禁内嵌认证凭据、控制字符、冗余 query/fragment；</li>
 *   <li>硬拦截云元数据网段（{@code 169.254.0.0/16}、{@code 100.100.100.200/32}、{@code fe80::/10} 及 NAT64/6to4/Teredo 隧道与元数据主机名）、
 *       未指定地址（{@code 0.0.0.0/8}、{@code ::/128}）、多播/广播/保留地址（{@code 224.0.0.0/4}、{@code 240.0.0.0/4}、{@code ff00::/8}）
 *       与环回地址（{@code 127.0.0.0/8}、{@code ::1}、{@code localhost}，仅测试开关 {@code allow-loopback=true} 可放行环回）；</li>
 *   <li>默认放行标准 RFC1918 VPC 私有网段（{@code 10.0.0.0/8}、{@code 172.16.0.0/12}、{@code 192.168.0.0/16}）、
 *       IPv6 ULA（{@code fc00::/7}）及集群内部 DNS（如 {@code kubernetes.default.svc}），确保 VPC 内网 K8s 集群正常接入；</li>
 *   <li>注册/更新期与每次出站发包前双阶段解析并校验全部 A/AAAA 记录（fail-closed 防 DNS Rebinding），
 *       可选配置 {@code console.kubernetes.allowed-api-cidrs} 进一步收窄允许接入的 VPC CIDR/主机名范围。</li>
 * </ul>
 */
@Component
public class K8sEndpointGuard {

    static final long DEFAULT_DNS_TIMEOUT_MS = 2_000L;

    private static final AtomicInteger DNS_THREAD_SEQ = new AtomicInteger(1);
    private static final ExecutorService DNS_EXECUTOR = new ThreadPoolExecutor(
            0, 8, 30L, TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            runnable -> {
                Thread t = new Thread(runnable, "k8s-endpoint-dns-" + DNS_THREAD_SEQ.getAndIncrement());
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    private static final Set<String> METADATA_HOSTS = Set.of(
            "metadata.google.internal",
            "metadata.goog",
            "metadata",
            "instance-data"
    );

    private static final Set<String> LOOPBACK_HOSTS = Set.of(
            "localhost",
            "localhost.localdomain",
            "ip6-localhost",
            "ip6-loopback"
    );

    /** 云元数据及链路本地高危段（永不放行）。 */
    private static final String[] HARD_BLOCKED_METADATA_IPV4 = {
            "169.254.0.0/16",
            "100.100.100.200/32",
            "168.63.129.16/32"     // Azure WireServer metadata / host agent endpoint (v7.3.3 M4-P2-16)
    };

    private static final String[] HARD_BLOCKED_METADATA_IPV6 = {
            "fd00:ec2::254/128",   // AWS EC2 IPv6 IMDS（位于 fc00::/7 ULA 内，必须显式硬拦截，v6.5.1 P0-17）
            "fe80::/10",           // Link-local
            "::/96",               // IPv4-compatible IPv6
            "::ffff:0:0:0/96",     // RFC 2765 IPv4-translated IPv6（v6.5.1 P0-17）
            "64:ff9b::/96",        // NAT64 well-known
            "64:ff9b:1::/48",      // NAT64 local-use
            "2002::/16",           // 6to4
            "2001::/32"            // Teredo
    };

    /** 除环回与元数据外的其他非法出站段（未指定/多播/保留/广播）。 */
    private static final String[] HARD_BLOCKED_OTHER_IPV4 = {
            "0.0.0.0/8",
            "224.0.0.0/4",
            "240.0.0.0/4"
    };

    private static final String[] HARD_BLOCKED_OTHER_IPV6 = {
            "ff00::/8"
    };

    private final boolean allowInsecureHttp;
    private final boolean allowLoopback;
    private final List<String> allowedApiCidrs;
    private final OutboundUrlGuard.HostResolver resolver;
    private final long dnsTimeoutMs;

    @Autowired
    public K8sEndpointGuard(ConsoleProperties properties) {
        this(properties != null && properties.getKubernetes() != null
                        && properties.getKubernetes().isAllowInsecureHttp(),
                properties != null && properties.getKubernetes() != null
                        && properties.getKubernetes().isAllowLoopback(),
                properties == null || properties.getKubernetes() == null
                        ? List.of()
                        : properties.getKubernetes().getAllowedApiCidrs(),
                InetAddress::getAllByName,
                DEFAULT_DNS_TIMEOUT_MS);
    }

    public K8sEndpointGuard(boolean allowInsecureHttp,
                            boolean allowLoopback,
                            List<String> allowedApiCidrs,
                            OutboundUrlGuard.HostResolver resolver) {
        this(allowInsecureHttp, allowLoopback, allowedApiCidrs, resolver, DEFAULT_DNS_TIMEOUT_MS);
    }

    public K8sEndpointGuard(boolean allowInsecureHttp,
                            boolean allowLoopback,
                            List<String> allowedApiCidrs,
                            OutboundUrlGuard.HostResolver resolver,
                            long dnsTimeoutMs) {
        this.allowInsecureHttp = allowInsecureHttp;
        this.allowLoopback = allowLoopback;
        this.allowedApiCidrs = allowedApiCidrs == null ? List.of() : List.copyOf(allowedApiCidrs);
        this.resolver = resolver == null ? InetAddress::getAllByName : resolver;
        this.dnsTimeoutMs = Math.max(50L, dnsTimeoutMs);
    }

    /** 注册或更新联邦目标时校验并规范化 API Server 根地址（移除末尾斜杠）。 */
    public String validateForRegistration(String rawUrl) {
        String normalized = normalizeBaseUrl(rawUrl);
        URI uri = parseAndValidateSyntax(normalized);
        String host = normalizeHost(uri.getHost());
        checkForbiddenHostname(host);

        boolean isLiteral = OutboundUrlGuard.looksLikeIpLiteral(host);
        // IP 字面量必须立即 fail-closed 检验；域名执行带超时预检（离线环境暂不可解析交由发包期 fail-closed 拦截）
        resolveAndValidateAll(host, isLiteral);
        return normalized;
    }

    /** 每次真正发起 K8s API 出站请求前执行 fail-closed 解析与全记录校验（防 DNS Rebinding）。 */
    public List<InetAddress> verifyForRequest(String rawUrl) {
        String normalized = normalizeBaseUrl(rawUrl);
        URI uri = parseAndValidateSyntax(normalized);
        String host = normalizeHost(uri.getHost());
        checkForbiddenHostname(host);
        return resolveAndValidateAll(host, true);
    }

    private URI parseAndValidateSyntax(String url) {
        if (url.isEmpty()) {
            throw BusinessException.badRequest("Kubernetes API Server 地址不能为空");
        }
        if (containsControlChars(url)) {
            throw BusinessException.badRequest("Kubernetes API Server 地址包含非法控制字符");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            throw BusinessException.badRequest("Kubernetes API Server 地址格式非法：" + ex.getMessage());
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw BusinessException.badRequest("Kubernetes API Server 必须包含协议头（https://）");
        }
        boolean isHttps = "https".equalsIgnoreCase(scheme);
        boolean isHttp = "http".equalsIgnoreCase(scheme);
        if (!isHttps && !(isHttp && allowInsecureHttp)) {
            throw BusinessException.badRequest("Kubernetes API Server 必须使用 https:// 协议");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw BusinessException.badRequest("Kubernetes API Server 缺少合法主机名或 IP");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isBlank()) {
            throw BusinessException.badRequest("Kubernetes API Server 不允许包含内嵌认证凭据");
        }
        if (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535)) {
            throw BusinessException.badRequest("Kubernetes API Server 端口范围非法");
        }
        if ((uri.getRawQuery() != null && !uri.getRawQuery().isEmpty())
                || (uri.getRawFragment() != null && !uri.getRawFragment().isEmpty())) {
            throw BusinessException.badRequest("Kubernetes API Server 根地址不允许包含查询参数或锚点");
        }
        return uri;
    }

    private void checkForbiddenHostname(String normalizedHost) {
        String lower = normalizedHost.toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            throw BusinessException.badRequest("Kubernetes API Server 主机名为空");
        }
        if (METADATA_HOSTS.contains(lower)) {
            throw BusinessException.badRequest("Kubernetes API Server 指向云元数据端点，已被 SSRF 策略拦截");
        }
        if (!allowLoopback && (LOOPBACK_HOSTS.contains(lower)
                || lower.endsWith(".localhost")
                || lower.endsWith(".localdomain"))) {
            throw BusinessException.badRequest("Kubernetes API Server 指向本机环回主机名，已被 SSRF 策略拦截");
        }
    }

    private List<InetAddress> resolveAndValidateAll(String normalizedHost, boolean failOnResolutionError) {
        List<InetAddress> addresses = resolveAllWithTimeout(normalizedHost, failOnResolutionError);
        if (addresses.isEmpty()) {
            return List.of();
        }
        boolean hostAllowedByWhitelist = !allowedApiCidrs.isEmpty() && matchesAllowedHost(normalizedHost);
        for (InetAddress address : addresses) {
            validateResolvedAddress(address, hostAllowedByWhitelist);
        }
        return addresses;
    }

    private void validateResolvedAddress(InetAddress address, boolean hostAllowedByWhitelist) {
        byte[] raw = unwrapMappedIpv4(address.getAddress());

        // 1. 环回地址（含 IPv4 127.0.0.0/8 与 IPv6 ::1）
        boolean isLoopback = address.isLoopbackAddress()
                || (raw.length == 4 && matchesCidr(raw, "127.0.0.0/8"))
                || (raw.length == 16 && isIpv6Loopback(raw));
        if (isLoopback) {
            if (!allowLoopback) {
                throw BusinessException.badRequest("Kubernetes API Server 解析到本机环回地址，已被 SSRF 策略拦截");
            }
            return;
        }

        // 2. 云元数据与 Link-Local（硬拦截，绝不允许绕过）
        if (address.isLinkLocalAddress() || isHardBlockedMetadata(raw)) {
            throw BusinessException.badRequest("Kubernetes API Server 解析到云元数据或链路本地地址，已被 SSRF 策略拦截");
        }

        // 3. 未指定地址、多播、广播与保留段（硬拦截）
        if (address.isAnyLocalAddress() || address.isMulticastAddress() || isHardBlockedOther(raw)) {
            throw BusinessException.badRequest("Kubernetes API Server 解析到未指定、多播或保留地址，已被 SSRF 策略拦截");
        }

        // 4. 若服务端显式配置了 allowed-api-cidrs，进一步校验命中白名单（默认空：放行 RFC1918 VPC 私网与公网）
        if (!allowedApiCidrs.isEmpty() && !hostAllowedByWhitelist && !matchesAllowedIpOrCidr(address, raw)) {
            throw BusinessException.badRequest("Kubernetes API Server 不在 console.kubernetes.allowed-api-cidrs 允许网段内");
        }
    }

    private List<InetAddress> resolveAllWithTimeout(String host, boolean failOnError) {
        Future<InetAddress[]> future;
        try {
            future = DNS_EXECUTOR.submit(() -> resolver.resolveAll(host));
        } catch (RejectedExecutionException ex) {
            if (failOnError) {
                throw BusinessException.badRequest("Kubernetes API Server DNS 解析队列繁忙，拒绝出站请求");
            }
            return List.of();
        }
        InetAddress[] addresses;
        try {
            addresses = future.get(dnsTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            if (failOnError) {
                throw BusinessException.badRequest("Kubernetes API Server 主机 DNS 解析超时，拒绝出站请求");
            }
            return List.of();
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            if (failOnError) {
                throw BusinessException.badRequest("Kubernetes API Server 主机 DNS 解析被中断，拒绝出站请求");
            }
            return List.of();
        } catch (ExecutionException ex) {
            if (failOnError) {
                throw BusinessException.badRequest("Kubernetes API Server 主机无法解析，拒绝出站请求");
            }
            return List.of();
        }
        if (addresses == null || addresses.length == 0) {
            if (failOnError) {
                throw BusinessException.badRequest("Kubernetes API Server 未返回有效解析地址，拒绝出站请求");
            }
            return List.of();
        }
        List<InetAddress> nonNull = Arrays.stream(addresses).filter(Objects::nonNull).toList();
        if (nonNull.isEmpty() && failOnError) {
            throw BusinessException.badRequest("Kubernetes API Server 未返回有效解析地址，拒绝出站请求");
        }
        return nonNull;
    }

    private boolean matchesAllowedHost(String normalizedHost) {
        for (String rule : allowedApiCidrs) {
            if (rule == null || rule.isBlank()) {
                continue;
            }
            String trimmed = normalizeHost(rule.trim());
            if (!trimmed.contains("/") && !OutboundUrlGuard.looksLikeIpLiteral(trimmed)
                    && trimmed.equalsIgnoreCase(normalizedHost)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesAllowedIpOrCidr(InetAddress address, byte[] unwrapped) {
        String hostIp = address.getHostAddress();
        for (String rule : allowedApiCidrs) {
            if (rule == null || rule.isBlank()) {
                continue;
            }
            String trimmed = rule.trim();
            if (trimmed.equalsIgnoreCase(hostIp)) {
                return true;
            }
            if (trimmed.contains("/") && matchesCidr(unwrapped, trimmed)) {
                return true;
            }
            if (!trimmed.contains("/") && OutboundUrlGuard.looksLikeIpLiteral(stripBrackets(trimmed))) {
                try {
                    byte[] ruleBytes = unwrapMappedIpv4(
                            InetAddress.getByName(stripBrackets(trimmed)).getAddress());
                    if (Arrays.equals(unwrapped, ruleBytes)) {
                        return true;
                    }
                } catch (UnknownHostException ignored) {
                }
            }
        }
        return false;
    }

    private static boolean isHardBlockedMetadata(byte[] raw) {
        if (raw.length == 4) {
            for (String cidr : HARD_BLOCKED_METADATA_IPV4) {
                if (matchesCidr(raw, cidr)) {
                    return true;
                }
            }
            return false;
        }
        if (raw.length == 16) {
            for (String cidr : HARD_BLOCKED_METADATA_IPV6) {
                if (matchesCidr(raw, cidr)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isHardBlockedOther(byte[] raw) {
        if (raw.length == 4) {
            for (String cidr : HARD_BLOCKED_OTHER_IPV4) {
                if (matchesCidr(raw, cidr)) {
                    return true;
                }
            }
            return false;
        }
        if (raw.length == 16) {
            for (String cidr : HARD_BLOCKED_OTHER_IPV6) {
                if (matchesCidr(raw, cidr)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isIpv6Loopback(byte[] raw) {
        for (int i = 0; i < 15; i++) {
            if (raw[i] != 0) {
                return false;
            }
        }
        return raw[15] == 1;
    }

    private static byte[] unwrapMappedIpv4(byte[] bytes) {
        if (bytes.length == 16) {
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF) {
                return new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
            }
        }
        return bytes;
    }

    private static boolean matchesCidr(byte[] target, String cidr) {
        int slash = cidr.indexOf('/');
        if (slash <= 0 || slash == cidr.length() - 1) {
            return false;
        }
        try {
            int prefixLen = Integer.parseInt(cidr.substring(slash + 1).trim());
            byte[] network = unwrapMappedIpv4(InetAddress.getByName(cidr.substring(0, slash).trim()).getAddress());
            if (target.length != network.length || prefixLen < 0 || prefixLen > target.length * 8) {
                return false;
            }
            int fullBytes = prefixLen / 8;
            int remBits = prefixLen % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (target[i] != network[i]) {
                    return false;
                }
            }
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (target[fullBytes] & mask) == (network[fullBytes] & mask);
            }
            return true;
        } catch (UnknownHostException | NumberFormatException ex) {
            return false;
        }
    }

    private static String normalizeBaseUrl(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        return rawUrl.trim().replaceAll("/+$", "");
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String normalizeHost(String host) {
        String bare = stripBrackets(host);
        int end = bare.length();
        while (end > 0 && bare.charAt(end - 1) == '.') {
            end--;
        }
        return bare.substring(0, end);
    }

    private static boolean containsControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return true;
            }
        }
        return false;
    }
}
