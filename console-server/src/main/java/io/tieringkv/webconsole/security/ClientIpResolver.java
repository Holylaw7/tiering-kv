package io.tieringkv.webconsole.security;

import jakarta.servlet.http.HttpServletRequest;

import java.util.List;

/**
 * 来源客户端 IP 提取器（O3-A + v6.5.2 P2）：
 * <ul>
 *   <li>仅当直连对端位于受信任代理列表/CIDR 时才采信 X-Forwarded-For，防止伪造请求头绕过 IP 限流与审计；</li>
 *   <li>严格按 IPv4/IPv6 字面量解析 CIDR，永不对未验证的请求头调用 {@code InetAddress.getByName} 触发 DNS 查询。</li>
 * </ul>
 */
public final class ClientIpResolver {

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request, List<String> trustedProxies) {
        if (request == null) {
            return null;
        }
        String remoteAddr = normalize(request.getRemoteAddr());
        if (remoteAddr == null) {
            return null;
        }
        if (isTrustedProxy(remoteAddr, trustedProxies)) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String[] hops = xff.split(",");
                // 从右向左跳过受信任代理，取第一个非代理客户端 IP
                for (int i = hops.length - 1; i >= 0; i--) {
                    String candidate = normalize(hops[i]);
                    if (candidate != null && !isTrustedProxy(candidate, trustedProxies)) {
                        return candidate;
                    }
                }
                String first = normalize(hops[0]);
                if (first != null) {
                    return first;
                }
            }
            String realIp = normalize(request.getHeader("X-Real-IP"));
            if (realIp != null) {
                return realIp;
            }
        }
        return remoteAddr;
    }

    static boolean isTrustedProxy(String ip, List<String> trustedProxies) {
        if (ip == null || trustedProxies == null || trustedProxies.isEmpty()) {
            return false;
        }
        for (String rule : trustedProxies) {
            if (rule == null || rule.isBlank()) {
                continue;
            }
            String trimmed = rule.trim();
            if (trimmed.equalsIgnoreCase(ip)) {
                return true;
            }
            if (trimmed.contains("/") && matchesCidr(ip, trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesCidr(String ip, String cidr) {
        int slash = cidr.indexOf('/');
        if (slash <= 0 || slash == cidr.length() - 1) {
            return false;
        }
        int prefixLen;
        try {
            prefixLen = Integer.parseInt(cidr.substring(slash + 1).trim());
        } catch (NumberFormatException ex) {
            return false;
        }
        byte[] target = parseIpLiteral(ip);
        byte[] network = parseIpLiteral(cidr.substring(0, slash).trim());
        if (target == null || network == null) {
            return false;
        }
        target = unwrapMappedIpv4(target);
        network = unwrapMappedIpv4(network);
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
    }

    /** 纯字面量解析 IPv4 / IPv6（支持方括号与 IPv6 zone-id 剥离），绝不触发 DNS 查询。 */
    static byte[] parseIpLiteral(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        int zoneIdx = s.indexOf('%');
        if (zoneIdx >= 0) {
            s = s.substring(0, zoneIdx);
        }
        if (s.isEmpty() || s.length() > 64) {
            return null;
        }
        if (s.indexOf(':') < 0) {
            return parseIpv4(s);
        }
        return parseIpv6(s);
    }

    private static byte[] parseIpv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            int val = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return null;
            }
            out[i] = (byte) val;
        }
        return out;
    }

    private static byte[] parseIpv6(String s) {
        int doubleColon = s.indexOf("::");
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) {
            return null;
        }
        String leftPart = doubleColon >= 0 ? s.substring(0, doubleColon) : s;
        String rightPart = doubleColon >= 0 ? s.substring(doubleColon + 2) : null;

        int[] leftGroups = parseIpv6Side(leftPart, rightPart == null);
        if (leftGroups == null) {
            return null;
        }
        int[] rightGroups = rightPart == null ? new int[0] : parseIpv6Side(rightPart, true);
        if (rightGroups == null) {
            return null;
        }
        int totalGroups = leftGroups.length + rightGroups.length;
        if (doubleColon < 0 ? totalGroups != 8 : totalGroups > 8) {
            return null;
        }
        int zeroFill = 8 - totalGroups;
        byte[] out = new byte[16];
        int pos = 0;
        for (int g : leftGroups) {
            out[pos++] = (byte) ((g >>> 8) & 0xFF);
            out[pos++] = (byte) (g & 0xFF);
        }
        pos += zeroFill * 2;
        for (int g : rightGroups) {
            out[pos++] = (byte) ((g >>> 8) & 0xFF);
            out[pos++] = (byte) (g & 0xFF);
        }
        return out;
    }

    private static int[] parseIpv6Side(String side, boolean allowIpv4Tail) {
        if (side.isEmpty()) {
            return new int[0];
        }
        String[] tokens = side.split(":", -1);
        int extra = 0;
        byte[] ipv4Tail = null;
        int hexCount = tokens.length;
        if (allowIpv4Tail && tokens[tokens.length - 1].indexOf('.') >= 0) {
            ipv4Tail = parseIpv4(tokens[tokens.length - 1]);
            if (ipv4Tail == null) {
                return null;
            }
            hexCount = tokens.length - 1;
            extra = 2;
        }
        int[] groups = new int[hexCount + extra];
        for (int i = 0; i < hexCount; i++) {
            String tok = tokens[i];
            if (tok.isEmpty() || tok.length() > 4) {
                return null;
            }
            int val = 0;
            for (int j = 0; j < tok.length(); j++) {
                int d = Character.digit(tok.charAt(j), 16);
                if (d < 0) {
                    return null;
                }
                val = (val << 4) | d;
            }
            groups[i] = val;
        }
        if (ipv4Tail != null) {
            groups[hexCount] = ((ipv4Tail[0] & 0xFF) << 8) | (ipv4Tail[1] & 0xFF);
            groups[hexCount + 1] = ((ipv4Tail[2] & 0xFF) << 8) | (ipv4Tail[3] & 0xFF);
        }
        return groups;
    }

    private static byte[] unwrapMappedIpv4(byte[] bytes) {
        if (bytes.length == 16) {
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    return bytes;
                }
            }
            if (bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF) {
                return new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
            }
        }
        return bytes;
    }

    private static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        return s.isEmpty() ? null : s;
    }
}
