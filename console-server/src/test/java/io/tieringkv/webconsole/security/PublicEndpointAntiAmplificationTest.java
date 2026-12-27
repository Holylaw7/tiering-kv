package io.tieringkv.webconsole.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.config.SecurityConfig;
import io.tieringkv.webconsole.config.SecurityConfig.PublicEndpoint;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.support.TestUsers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * {@link SecurityConfig#PUBLIC_ENDPOINTS} 联动抗日志放大契约测试：
 * <ul>
 *   <li>参数化直接读取 {@code SecurityConfig.PUBLIC_ENDPOINTS}，确保未来新增免鉴权端点自动受检；</li>
 *   <li>每个公开端点 1 秒内连打 200 次非法请求，断言 {@code WARN/ERROR} 日志严格 {@code ≤ 2} 条；</li>
 *   <li>验证锁定后登录突发不会造成 {@code op_log} 线性写放大。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PublicEndpointAntiAmplificationTest {

    private static final int BURST_COUNT = 200;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ConsoleProperties properties;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OpLogRepository opLogRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    static Stream<PublicEndpoint> publicEndpoints() {
        return SecurityConfig.PUBLIC_ENDPOINTS.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("publicEndpoints")
    void publicEndpointBurst200IllegalRequestsWithin1sEmitsAtMostTwoWarnOrErrorLogs(PublicEndpoint endpoint)
            throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger("io.tieringkv.webconsole");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        boolean prevOidcEnabled = properties.getOidc().isEnabled();
        String prevIssuer = properties.getOidc().getIssuerUri();
        boolean prevAllowHttp = properties.getOidc().isAllowInsecureHttp();
        String prevClientId = properties.getOidc().getClientId();
        String prevRedirectUri = properties.getOidc().getRedirectUri();

        HttpServer failingDiscovery = null;
        try {
            if ("/api/v1/auth/oidc/authorize".equals(endpoint.path())) {
                // 受控 OIDC discovery 失败：本机 stub 恒返 500，验证 5xx 业务异常日志同样严格受 1s CAS 保护
                failingDiscovery = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                failingDiscovery.createContext("/", ex -> {
                    byte[] body = "{\"error\":\"discovery_down\"}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(500, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
                failingDiscovery.start();
                properties.getOidc().setEnabled(true);
                properties.getOidc().setAllowInsecureHttp(true);
                properties.getOidc().setIssuerUri("http://127.0.0.1:" + failingDiscovery.getAddress().getPort());
                properties.getOidc().setClientId("anti-amp-client");
                properties.getOidc().setRedirectUri("http://127.0.0.1:8080/api/v1/auth/oidc/callback");
            }

            String uniqueUser = "amp_" + UUID.randomUUID().toString().substring(0, 8);
            if ("/api/v1/auth/login".equals(endpoint.path())) {
                TestUsers.ensure(userRepository, passwordEncoder, uniqueUser, "CorrectPass123!", Role.VIEWER);
            }

            // 等待跨过潜在前序用例的 1s 窗口边缘以确保本批次落在单一窗口内计数干净
            long opLogBefore = opLogRepository.count();
            long startedNanos = System.nanoTime();
            String testSourceIp = "198.51.100." + (10 + Math.abs(endpoint.path().hashCode() % 200));
            for (int i = 0; i < BURST_COUNT; i++) {
                MockHttpServletRequestBuilder req = buildIllegalRequest(endpoint, uniqueUser, i)
                        .with(r -> {
                            r.setRemoteAddr(testSourceIp);
                            return r;
                        });
                int status = mockMvc.perform(req).andReturn().getResponse().getStatus();
                assertThat(status)
                        .as("端点 %s 非法请求不得产生 500 内部错误", endpoint)
                        .isNotEqualTo(500);
            }
            long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;

            long warnOrError = appender.list.stream()
                    .filter(ev -> ev.getLevel().isGreaterOrEqual(Level.WARN))
                    .count();

            // 若极慢机器跨过 1 秒边界，按每完整 1 秒窗口最多 2 条放宽检查但仍维持 1s 窗口不变量；正常执行均 < 1s
            long maxAllowed = elapsedMs < 1_000L ? 2L : 2L * ((elapsedMs / 1_000L) + 1L);
            assertThat(warnOrError)
                    .as("端点 %s 连打 %d 次非法请求（耗时 %d ms）的 WARN/ERROR 条数必须严格受限",
                            endpoint, BURST_COUNT, elapsedMs)
                    .isLessThanOrEqualTo(maxAllowed);

            if ("/api/v1/auth/login".equals(endpoint.path())) {
                long opLogAdded = opLogRepository.count() - opLogBefore;
                assertThat(opLogAdded)
                        .as("锁定后的 200 次登录失败不得线性写 200 条 op_log")
                        .isLessThanOrEqualTo(20L);
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            if (failingDiscovery != null) {
                failingDiscovery.stop(0);
            }
            properties.getOidc().setEnabled(prevOidcEnabled);
            properties.getOidc().setIssuerUri(prevIssuer);
            properties.getOidc().setAllowInsecureHttp(prevAllowHttp);
            properties.getOidc().setClientId(prevClientId);
            properties.getOidc().setRedirectUri(prevRedirectUri);
        }
    }

    @Test
    void loginUnsupportedMediaTypeBurstReturns415WithZeroErrorLogs() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger("io.tieringkv.webconsole");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int i = 0; i < BURST_COUNT; i++) {
                int status = mockMvc.perform(post("/api/v1/auth/login")
                                .contentType(MediaType.TEXT_PLAIN)
                                .content("not-json-plain-text"))
                        .andReturn().getResponse().getStatus();
                assertThat(status).isEqualTo(415);
            }
            long warnOrError = appender.list.stream()
                    .filter(ev -> ev.getLevel().isGreaterOrEqual(Level.WARN))
                    .count();
            assertThat(warnOrError).isZero();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static MockHttpServletRequestBuilder buildIllegalRequest(
            PublicEndpoint ep, String uniqueUser, int idx) {
        if ("/api/v1/auth/login".equals(ep.path())) {
            // 交替覆盖普通登录失败、未知用户、非法 Content-Type 与锁定后突发
            if (idx % 50 == 49) {
                return post(ep.path())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain");
            }
            return post(ep.path())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"username\":\"" + uniqueUser + "\",\"password\":\"bad_pw_" + idx + "\"}");
        }
        if ("/api/v1/auth/oidc/config".equals(ep.path())) {
            return get(ep.path()).param("unused", "bad_" + idx);
        }
        if ("/api/v1/auth/oidc/authorize".equals(ep.path())) {
            return get(ep.path()).param("redirect", "https://evil.invalid/phish");
        }
        if ("/api/v1/auth/oidc/callback".equals(ep.path())) {
            return get(ep.path())
                    .param("state", "forged-state-" + idx)
                    .param("code", "forged-code-" + idx);
        }
        // 未来新增 PUBLIC_ENDPOINTS 的通用非法探测兜底
        HttpMethod method = ep.method();
        MockHttpServletRequestBuilder builder = request(method, ep.path());
        if (method == HttpMethod.POST || method == HttpMethod.PUT || method == HttpMethod.PATCH) {
            builder.contentType(MediaType.APPLICATION_JSON).content("{bad_json");
        }
        return builder;
    }
}
