package io.tieringkv.webconsole.security;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;

/**
 * IP 固定（IP-Pinned）纯 JDK HTTP/1.1 + TLS/SNI Kubernetes API 客户端（v6.5.2 P1-21）：
 * <ul>
 *   <li>直接将底层 TCP {@link Socket} 连接到 {@link K8sEndpointGuard#verifyForRequest(String)} 返回的
 *       已校验 {@link InetAddress}，彻底消除 {@code java.net.http.HttpClient} 二次 DNS 解析引发的
 *       DNS Rebinding TOCTOU 窗口；</li>
 *   <li>HTTPS 场景下在同一已连接套接字上叠加 {@link SSLSocket}，显式开启 RFC 2818 {@code HTTPS}
 *       证书主机名校验与 RFC 6066 TLS SNI；</li>
 *   <li>永不跟随 3xx 重定向（与 {@code Redirect.NEVER} 等价），并严格限制响应头/响应体上限（4 MiB）。</li>
 * </ul>
 */
public final class PinnedK8sHttpClient {

    private static final int MAX_HEADER_LINE_BYTES = 16 * 1024;
    private static final int MAX_HEADER_COUNT = 128;
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    private PinnedK8sHttpClient() {
    }

    public record HttpResponseData(int statusCode, String body) {
    }

    /** 向已固定 IP 的目标发送一次 HTTP/1.1 请求并返回状态码与 UTF-8 响应体。 */
    public static HttpResponseData send(InetAddress pinnedAddress,
                                        URI uri,
                                        String method,
                                        String bearerToken,
                                        String patchJsonBody,
                                        SSLContext sslContext,
                                        int connectTimeoutMs,
                                        int readTimeoutMs) throws IOException {
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() != -1 ? uri.getPort() : (https ? 443 : 80);
        String originalHost = stripBrackets(uri.getHost());
        String hostHeader = formatHostHeader(originalHost, port, https);
        String pathAndQuery = buildPathAndQuery(uri);
        byte[] bodyBytes = patchJsonBody == null ? new byte[0] : patchJsonBody.getBytes(StandardCharsets.UTF_8);

        int safeConnectMs = Math.max(200, connectTimeoutMs);
        int safeReadMs = Math.max(200, readTimeoutMs);

        try (Socket socket = openPinnedSocket(pinnedAddress, originalHost, port, https,
                sslContext, safeConnectMs, safeReadMs)) {
            BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());
            StringBuilder req = new StringBuilder(256);
            req.append(sanitizeHeaderPart(method)).append(' ').append(pathAndQuery).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(sanitizeHeaderPart(hostHeader)).append("\r\n");
            req.append("Authorization: Bearer ").append(sanitizeHeaderPart(bearerToken)).append("\r\n");
            req.append("Accept: application/json\r\n");
            req.append("User-Agent: TieringKV-Console-K8s/1.0\r\n");
            req.append("Connection: close\r\n");
            if ("PATCH".equalsIgnoreCase(method)) {
                req.append("Content-Type: application/merge-patch+json\r\n");
                req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            }
            req.append("\r\n");
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (bodyBytes.length > 0) {
                out.write(bodyBytes);
            }
            out.flush();

            return readResponse(new BufferedInputStream(socket.getInputStream()));
        }
    }

    private static Socket openPinnedSocket(InetAddress pinnedAddress,
                                           String originalHost,
                                           int port,
                                           boolean https,
                                           SSLContext sslContext,
                                           int connectTimeoutMs,
                                           int readTimeoutMs) throws IOException {
        Socket rawSocket = new Socket();
        try {
            rawSocket.connect(new InetSocketAddress(pinnedAddress, port), connectTimeoutMs);
            rawSocket.setSoTimeout(readTimeoutMs);
            if (!https) {
                return rawSocket;
            }
            SSLContext effectiveCtx = sslContext != null ? sslContext : defaultSslContext();
            SSLSocketFactory factory = effectiveCtx.getSocketFactory();
            SSLSocket sslSocket = (SSLSocket) factory.createSocket(rawSocket, originalHost, port, true);
            sslSocket.setSoTimeout(readTimeoutMs);
            SSLParameters params = sslSocket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            if (!OutboundUrlGuard.looksLikeIpLiteral(originalHost)) {
                params.setServerNames(List.of(new SNIHostName(originalHost)));
            }
            sslSocket.setSSLParameters(params);
            sslSocket.startHandshake();
            return sslSocket;
        } catch (IOException | RuntimeException ex) {
            try {
                rawSocket.close();
            } catch (IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    private static HttpResponseData readResponse(InputStream in) throws IOException {
        String statusLine = readHeaderLine(in);
        if (statusLine == null || !statusLine.startsWith("HTTP/")) {
            throw new IOException("对端返回非法 HTTP 响应状态行");
        }
        int statusCode = parseStatusCode(statusLine);
        long contentLength = -1L;
        boolean chunked = false;
        int headers = 0;
        while (true) {
            String line = readHeaderLine(in);
            if (line == null || line.isEmpty()) {
                break;
            }
            if (++headers > MAX_HEADER_COUNT) {
                throw new IOException("HTTP 响应头数量超出上限");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("content-length".equals(name)) {
                try {
                    contentLength = Long.parseLong(value);
                } catch (NumberFormatException ex) {
                    throw new IOException("非法 Content-Length 响应头");
                }
            } else if ("transfer-encoding".equals(name)
                    && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            }
        }
        byte[] body;
        if (statusCode == 204 || statusCode == 304) {
            body = new byte[0];
        } else if (chunked) {
            body = readChunkedBody(in);
        } else if (contentLength >= 0) {
            body = readFixedBody(in, contentLength);
        } else {
            body = readUntilEof(in);
        }
        return new HttpResponseData(statusCode, new String(body, StandardCharsets.UTF_8));
    }

    private static byte[] readFixedBody(InputStream in, long length) throws IOException {
        if (length > MAX_BODY_BYTES) {
            throw new IOException("HTTP 响应体超出 4 MiB 上限");
        }
        int expected = (int) length;
        byte[] buf = new byte[expected];
        int offset = 0;
        while (offset < expected) {
            int n = in.read(buf, offset, expected - offset);
            if (n == -1) {
                break;
            }
            offset += n;
        }
        if (offset == expected) {
            return buf;
        }
        byte[] truncated = new byte[offset];
        System.arraycopy(buf, 0, truncated, 0, offset);
        return truncated;
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readHeaderLine(in);
            if (sizeLine == null) {
                throw new EOFException("Chunked 响应意外结束");
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize;
            try {
                chunkSize = Integer.parseInt(hex, 16);
            } catch (NumberFormatException ex) {
                throw new IOException("非法 Chunk 大小：" + hex, ex);
            }
            if (chunkSize < 0) {
                throw new IOException("非法负 Chunk 大小");
            }
            if (chunkSize == 0) {
                // 消耗尾部 trailers 直到空行
                while (true) {
                    String trailer = readHeaderLine(in);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                break;
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) {
                throw new IOException("HTTP Chunked 响应体超出 4 MiB 上限");
            }
            byte[] buf = new byte[Math.min(chunkSize, 8192)];
            int remaining = chunkSize;
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n == -1) {
                    throw new EOFException("Chunk 数据截断");
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
            // 读取 chunk 尾部 CRLF
            readHeaderLine(in);
        }
        return out.toByteArray();
    }

    private static byte[] readUntilEof(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > MAX_BODY_BYTES) {
                throw new IOException("HTTP 响应体超出 4 MiB 上限");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(64);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                if (line.size() >= MAX_HEADER_LINE_BYTES) {
                    throw new IOException("HTTP 响应行过长");
                }
                line.write(b);
            }
        }
        return any ? line.toString(StandardCharsets.ISO_8859_1) : null;
    }

    private static int parseStatusCode(String statusLine) throws IOException {
        int firstSpace = statusLine.indexOf(' ');
        if (firstSpace <= 0 || firstSpace + 4 > statusLine.length()) {
            throw new IOException("对端响应缺少状态码");
        }
        int secondSpace = statusLine.indexOf(' ', firstSpace + 1);
        String codeText = secondSpace > 0
                ? statusLine.substring(firstSpace + 1, secondSpace)
                : statusLine.substring(firstSpace + 1);
        try {
            int code = Integer.parseInt(codeText.trim());
            if (code < 100 || code > 599) {
                throw new IOException("对端返回越界 HTTP 状态码");
            }
            return code;
        } catch (NumberFormatException ex) {
            throw new IOException("对端响应状态码格式非法", ex);
        }
    }

    private static String buildPathAndQuery(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String query = uri.getRawQuery();
        return (query == null || query.isEmpty()) ? path : path + "?" + query;
    }

    private static String formatHostHeader(String host, int port, boolean https) {
        String formattedHost = host.contains(":") ? "[" + host + "]" : host;
        if ((https && port == 443) || (!https && port == 80)) {
            return formattedHost;
        }
        return formattedHost + ":" + port;
    }

    private static String stripBrackets(String host) {
        if (host != null && host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host == null ? "" : host;
    }

    private static String sanitizeHeaderPart(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.trim();
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '\r' || c == '\n') {
                throw new IllegalArgumentException("HTTP 请求头包含非法换行符");
            }
        }
        return cleaned;
    }

    private static SSLContext defaultSslContext() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("默认 SSLContext 不可用", ex);
        }
    }
}
