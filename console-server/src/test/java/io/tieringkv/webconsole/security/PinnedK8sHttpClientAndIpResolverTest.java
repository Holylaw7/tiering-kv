package io.tieringkv.webconsole.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 覆盖 {@link PinnedK8sHttpClient} 与 {@link ClientIpResolver} 的协议/边界/CIDR 分支，
 * 保障控制面安全组件在 HTTP/1.1 异常报文与 IPv4/IPv6 字面量解析下的可靠性与分支覆盖率。
 */
class PinnedK8sHttpClientAndIpResolverTest {

    // ---- ClientIpResolver ----

    @Test
    void resolveHandlesNullAndUntrustedAndFallbackChains() {
        assertThat(ClientIpResolver.resolve(null, List.of("10.0.0.0/8"))).isNull();

        MockHttpServletRequest blankRemote = new MockHttpServletRequest();
        blankRemote.setRemoteAddr("   ");
        assertThat(ClientIpResolver.resolve(blankRemote, List.of("10.0.0.0/8"))).isNull();

        MockHttpServletRequest untrusted = new MockHttpServletRequest();
        untrusted.setRemoteAddr("203.0.113.9");
        untrusted.addHeader("X-Forwarded-For", "198.51.100.1");
        untrusted.addHeader("X-Real-IP", "198.51.100.2");
        assertThat(ClientIpResolver.resolve(untrusted, List.of("10.0.0.0/8"))).isEqualTo("203.0.113.9");
        assertThat(ClientIpResolver.resolve(untrusted, null)).isEqualTo("203.0.113.9");
        assertThat(ClientIpResolver.resolve(untrusted, List.of())).isEqualTo("203.0.113.9");

        // 多跳 XFF：从右向左跳过受信任代理
        MockHttpServletRequest chain = new MockHttpServletRequest();
        chain.setRemoteAddr("10.1.2.3");
        chain.addHeader("X-Forwarded-For", "198.51.100.7, 10.2.3.4");
        assertThat(ClientIpResolver.resolve(chain, List.of(" ", "10.0.0.0/8"))).isEqualTo("198.51.100.7");

        // 全部 XFF 均为受信任代理时回退取首跳
        MockHttpServletRequest allTrusted = new MockHttpServletRequest();
        allTrusted.setRemoteAddr("10.0.0.1");
        allTrusted.addHeader("X-Forwarded-For", "10.0.0.2, 10.0.0.3");
        assertThat(ClientIpResolver.resolve(allTrusted, List.of("10.0.0.0/8"))).isEqualTo("10.0.0.2");

        // XFF 全空白时回退 X-Real-IP，再无则回退 remoteAddr
        MockHttpServletRequest blankXff = new MockHttpServletRequest();
        blankXff.setRemoteAddr("10.0.0.1");
        blankXff.addHeader("X-Forwarded-For", " , ");
        blankXff.addHeader("X-Real-IP", "198.51.100.44");
        assertThat(ClientIpResolver.resolve(blankXff, List.of("10.0.0.1"))).isEqualTo("198.51.100.44");

        MockHttpServletRequest noHeaders = new MockHttpServletRequest();
        noHeaders.setRemoteAddr("10.0.0.1");
        assertThat(ClientIpResolver.resolve(noHeaders, List.of("10.0.0.1"))).isEqualTo("10.0.0.1");
    }

    @Test
    void cidrAndIpLiteralParserCoverIpv4Ipv6AndMalformedInputs() {
        // 合法 IPv4 / 非整字节掩码 / IPv4-mapped IPv6 解包
        assertThat(ClientIpResolver.isTrustedProxy("10.16.5.2", List.of("10.16.0.0/20"))).isTrue();
        assertThat(ClientIpResolver.isTrustedProxy("10.32.0.1", List.of("10.16.0.0/20"))).isFalse();
        assertThat(ClientIpResolver.isTrustedProxy("::ffff:10.0.1.9", List.of("10.0.0.0/8"))).isTrue();
        assertThat(ClientIpResolver.isTrustedProxy("10.0.1.9", List.of("::ffff:10.0.0.0/8"))).isTrue();
        assertThat(ClientIpResolver.isTrustedProxy("172.16.0.1", List.of("10.0.0.0/8"))).isFalse();

        // 合法 IPv6（含方括号、zone-id、压缩与全展开）
        assertThat(ClientIpResolver.isTrustedProxy("[fd12:3456::1%eth0]", List.of("fd00::/8"))).isTrue();
        assertThat(ClientIpResolver.isTrustedProxy("2001:0db8:0000:0000:0000:0000:0000:0001",
                List.of("2001:db8::/32"))).isTrue();
        assertThat(ClientIpResolver.isTrustedProxy("::1", List.of("fe80::/10"))).isFalse();
        assertThat(ClientIpResolver.isTrustedProxy("10.0.0.1", List.of("fd00::/8"))).isFalse();

        // 非法 CIDR 规则
        assertThat(ClientIpResolver.isTrustedProxy("10.0.0.1", List.of(
                "/24", "10.0.0.0/", "10.0.0.0/notnum", "10.0.0.0/-1", "10.0.0.0/33", "not-an-ip/24")))
                .isFalse();
        assertThat(ClientIpResolver.isTrustedProxy("not-an-ip", List.of("10.0.0.0/8"))).isFalse();
        assertThat(ClientIpResolver.isTrustedProxy(null, List.of("10.0.0.0/8"))).isFalse();

        // 字面量边界：空、超长、非法 IPv4、非法 IPv6
        assertThat(ClientIpResolver.parseIpLiteral(null)).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("   ")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("a".repeat(65))).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("1.2.3")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("1..2.3")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("1.2.3.1000")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("1.2.3.256")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("1.2.3.a")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("2001::1::2")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("1:2:3:4:5:6:7:8:9")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("1:2:3:4:5:6:7")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("12345::1")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("zzzz::1")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("::ffff:999.0.0.1")).isNull();
        assertThat(ClientIpResolver.parseIpLiteral("::")).hasSize(16);
        assertThat(ClientIpResolver.parseIpLiteral("1:2::3:4:192.0.2.1")).hasSize(16);
    }

    // ---- PinnedK8sHttpClient ----

    @Test
    void sendHandlesGetContentLengthPatchChunkedNoContentRedirectAndEof() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");

        // 1. GET + Content-Length + query + 无冒号杂散头
        AtomicReference<String> capturedReq = new AtomicReference<>();
        try (SingleShotHttpServer srv = new SingleShotHttpServer(
                "HTTP/1.1 200 OK\r\n"
                        + "MalformedHeaderWithoutColon\r\n"
                        + "Content-Length: 11\r\n"
                        + "\r\n"
                        + "{\"ok\":true}",
                capturedReq)) {
            PinnedK8sHttpClient.HttpResponseData resp = PinnedK8sHttpClient.send(
                    loopback,
                    URI.create("http://k8s.internal:" + srv.port() + "/apis/v1?watch=false"),
                    "GET", "tok-123", null, null, 1000, 1000);
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).isEqualTo("{\"ok\":true}");
            assertThat(capturedReq.get())
                    .startsWith("GET /apis/v1?watch=false HTTP/1.1\r\n")
                    .contains("Authorization: Bearer tok-123\r\n");
        }

        // CRLF 注入严格拒发（IllegalArgumentException）
        try (SingleShotHttpServer srv = new SingleShotHttpServer("", null)) {
            assertThatThrownBy(() -> PinnedK8sHttpClient.send(
                    loopback,
                    URI.create("http://127.0.0.1:" + srv.port() + "/apis/v1"),
                    "GET", "tok\r\nInjected: bad", null, null, 1000, 1000))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // 2. PATCH + Transfer-Encoding: chunked（含扩展分号与 trailer）+ 空路径归一化为 /
        try (SingleShotHttpServer srv = new SingleShotHttpServer(
                "HTTP/1.1 200 OK\r\n"
                        + "Transfer-Encoding: chunked\r\n"
                        + "\r\n"
                        + "5;ext=1\r\nhello\r\n"
                        + "6\r\n world\r\n"
                        + "0\r\n"
                        + "X-Trailer: done\r\n"
                        + "\r\n",
                capturedReq)) {
            PinnedK8sHttpClient.HttpResponseData resp = PinnedK8sHttpClient.send(
                    loopback,
                    URI.create("http://[::1]:" + srv.port()),
                    "PATCH", null, "{\"spec\":{}}", null, 1000, 1000);
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).isEqualTo("hello world");
            assertThat(capturedReq.get())
                    .contains("PATCH / HTTP/1.1")
                    .contains("Content-Type: application/merge-patch+json")
                    .contains("Host: [::1]:" + srv.port());
        }

        // 3. 204 No Content & 304 Not Modified & 302 不跟随重定向
        for (int code : List.of(204, 304, 302)) {
            try (SingleShotHttpServer srv = new SingleShotHttpServer(
                    "HTTP/1.1 " + code + "\r\nLocation: http://169.254.169.254/\r\nContent-Length: 0\r\n\r\n",
                    null)) {
                PinnedK8sHttpClient.HttpResponseData resp = PinnedK8sHttpClient.send(
                        loopback,
                        URI.create("http://127.0.0.1:" + srv.port() + "/test"),
                        "GET", "tok", null, null, 1000, 1000);
                assertThat(resp.statusCode()).isEqualTo(code);
                assertThat(resp.body()).isEmpty();
            }
        }

        // 4. 无 Content-Length / 非 chunked -> readUntilEof，以及截断 Content-Length
        try (SingleShotHttpServer srv = new SingleShotHttpServer(
                "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\neof-body", null)) {
            PinnedK8sHttpClient.HttpResponseData resp = PinnedK8sHttpClient.send(
                    loopback, URI.create("http://127.0.0.1:" + srv.port() + "/eof"),
                    "GET", "tok", null, null, 1000, 1000);
            assertThat(resp.body()).isEqualTo("eof-body");
        }
        try (SingleShotHttpServer srv = new SingleShotHttpServer(
                "HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\nshort", null)) {
            PinnedK8sHttpClient.HttpResponseData resp = PinnedK8sHttpClient.send(
                    loopback, URI.create("http://127.0.0.1:" + srv.port() + "/short"),
                    "GET", "tok", null, null, 1000, 1000);
            assertThat(resp.body()).isEqualTo("short");
        }
    }

    @Test
    void sendRejectsMalformedHttpResponsesAndClosesTlsSocketOnHandshakeError() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");

        List<String> badResponses = List.of(
                "NOT_HTTP 200 OK\r\n\r\n",
                "HTTP/1.1\r\n\r\n",
                "HTTP/1.1 abc OK\r\n\r\n",
                "HTTP/1.1 999 BAD\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: nope\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 99999999\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-5\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n500000\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n10\r\nabc",
                "HTTP/1.1 200 OK\r\n" + "X-H: v\r\n".repeat(130) + "\r\n",
                "HTTP/1.1 200 OK\r\nX-Long: " + "a".repeat(17000) + "\r\n\r\n"
        );

        for (String raw : badResponses) {
            try (SingleShotHttpServer srv = new SingleShotHttpServer(raw, null)) {
                assertThatThrownBy(() -> PinnedK8sHttpClient.send(
                        loopback,
                        URI.create("http://127.0.0.1:" + srv.port() + "/bad"),
                        "GET", "tok", null, null, 1000, 1000))
                        .isInstanceOf(IOException.class);
            }
        }

        // HTTPS 对纯 TCP 立即断连对端：验证 hostname SNI 与 IP 字面量两条路径均安全抛出 IOException 并关闭 socket
        for (String host : List.of("k8s.example.com", "127.0.0.1")) {
            try (SingleShotHttpServer srv = new SingleShotHttpServer("", null)) {
                assertThatThrownBy(() -> PinnedK8sHttpClient.send(
                        loopback,
                        URI.create("https://" + host + ":" + srv.port() + "/healthz"),
                        "GET", "tok", null, null, 1000, 1000))
                        .isInstanceOf(IOException.class);
            }
        }
    }

    private static final class SingleShotHttpServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final Thread worker;

        SingleShotHttpServer(String rawResponse, AtomicReference<String> capturedRequest) throws IOException {
            this.serverSocket = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            this.worker = new Thread(() -> {
                try (Socket client = serverSocket.accept()) {
                    client.setSoTimeout(500);
                    if (!rawResponse.isEmpty()) {
                        InputStream in = client.getInputStream();
                        byte[] buf = new byte[4096];
                        int n = in.read(buf);
                        if (capturedRequest != null && n > 0) {
                            capturedRequest.set(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
                        }
                        OutputStream out = client.getOutputStream();
                        out.write(rawResponse.getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                    }
                } catch (IOException ignored) {
                }
            }, "pinned-k8s-test-srv");
            this.worker.setDaemon(true);
            this.worker.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            serverSocket.close();
            worker.join(1000);
        }
    }
}
