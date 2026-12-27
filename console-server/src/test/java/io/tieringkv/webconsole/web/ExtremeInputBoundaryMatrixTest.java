package io.tieringkv.webconsole.web;

import com.sun.net.httpserver.HttpServer;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.RequestBodySizeLimitFilter;
import io.tieringkv.webconsole.support.TestUsers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 统一极端输入边界矩阵测试（console-server）：
 * 覆盖分页溢出（Integer.MAX_VALUE / Integer.MIN_VALUE / -1）、向量检索越界（topK=0/1000、NaN/Infinity）、
 * 非法路径字符、畸形 JSON / 非法 Content-Type (415) / Method (405)、受控 OIDC discovery 失败、
 * 超限请求体（Content-Length > 2 MiB 与无 Content-Length 流式 > 2 MiB 均返 413），断言零 500、零未捕获异常。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExtremeInputBoundaryMatrixTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ConsoleProperties properties;

    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        TestUsers.ensure(userRepository, passwordEncoder, "boundary_admin", "AdminPass123!", Role.ADMIN);
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"boundary_admin\",\"password\":\"AdminPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        adminToken = objectMapper.readTree(body).path("data").path("token").asText();
    }

    @Test
    void paginationOverflowNeverReturns500AcrossAllPagedEndpoints() throws Exception {
        String[] pagedEndpoints = {
                "/api/v1/audit",
                "/api/v1/users",
                "/api/v1/alerts/events",
                "/api/v1/terminal/history",
                "/api/v1/ops/logs"
        };
        int[][] edgePairs = {
                {Integer.MAX_VALUE, 20},
                {Integer.MAX_VALUE, 200},
                {Integer.MIN_VALUE, 20},
                {-1, -1},
                {0, 0},
                {1, Integer.MAX_VALUE}
        };

        for (String path : pagedEndpoints) {
            for (int[] pair : edgePairs) {
                int status = mockMvc.perform(get(path)
                                .param("page", String.valueOf(pair[0]))
                                .param("size", String.valueOf(pair[1]))
                                .header("Authorization", "Bearer " + adminToken))
                        .andReturn().getResponse().getStatus();
                assertThat(status)
                        .as("分页端点 %s (page=%d, size=%d) 不得返回 500", path, pair[0], pair[1])
                        .isEqualTo(200);
            }
        }
    }

    @Test
    void vectorSearchBoundsAndNonFiniteNumbersRejectedWithout500() throws Exception {
        String[] badPayloads = {
                "{\"instanceId\":1,\"vector\":[1.0,0.0],\"topK\":0}",
                "{\"instanceId\":1,\"vector\":[1.0,0.0],\"topK\":1000}",
                "{\"instanceId\":1,\"vector\":[\"NaN\",1.0],\"topK\":5}",
                "{\"instanceId\":1,\"vector\":[\"Infinity\",1.0],\"topK\":5}",
                "{\"instanceId\":1,\"vector\":[NaN,1.0],\"topK\":5}",
                "{\"instanceId\":1,\"vector\":[],\"topK\":5}"
        };
        for (String payload : badPayloads) {
            int status = mockMvc.perform(post("/api/v1/multimodel/vector/search")
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andReturn().getResponse().getStatus();
            assertThat(status)
                    .as("向量检索越界 payload=%s 须返回 400 而非 500", payload)
                    .isEqualTo(400);
        }
    }

    @Test
    void malformedJsonUnsupportedMediaTypeWrongMethodAndIllegalPathReturnClean4xx() throws Exception {
        // 畸形 JSON -> 400
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken_json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40003));

        // 非法 Content-Type -> 415（匿名公开端点与已认证端点均不得返 500）
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(41500));

        mockMvc.perform(post("/api/v1/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_XML)
                        .content("<user/>"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(41500));

        // 非法 HTTP Method -> 405 且带 Allow 头
        mockMvc.perform(delete("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists("Allow"))
                .andExpect(jsonPath("$.code").value(40500));

        mockMvc.perform(patch("/api/v1/users")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists("Allow"));

        // 非法路径字符 / 路径穿越 -> 4xx，绝不 500
        int traversalStatus = mockMvc.perform(get("/api/v1/users/not-a-long")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn().getResponse().getStatus();
        assertThat(traversalStatus).isBetween(400, 499);

        int dotDotStatus = mockMvc.perform(get("/api/v1/backups/..%2F..%2Fetc/download")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn().getResponse().getStatus();
        assertThat(dotDotStatus).isBetween(400, 499);
    }

    @Test
    void controlledOidcDiscoveryFailureReturnsStructured502Not500() throws Exception {
        boolean prevEnabled = properties.getOidc().isEnabled();
        String prevIssuer = properties.getOidc().getIssuerUri();
        boolean prevAllowHttp = properties.getOidc().isAllowInsecureHttp();
        String prevClientId = properties.getOidc().getClientId();
        String prevRedirect = properties.getOidc().getRedirectUri();

        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", ex -> {
            byte[] body = "upstream unavailable".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(503, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stub.start();
        try {
            properties.getOidc().setEnabled(true);
            properties.getOidc().setAllowInsecureHttp(true);
            properties.getOidc().setIssuerUri("http://127.0.0.1:" + stub.getAddress().getPort());
            properties.getOidc().setClientId("boundary-client");
            properties.getOidc().setRedirectUri("http://127.0.0.1:8080/api/v1/auth/oidc/callback");

            MvcResult res = mockMvc.perform(get("/api/v1/auth/oidc/authorize")
                            .with(r -> {
                                r.setRemoteAddr("198.51.100.250");
                                return r;
                            }))
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value(50200))
                    .andReturn();
            assertThat(res.getResponse().getContentAsString()).doesNotContain("Exception");
        } finally {
            stub.stop(0);
            properties.getOidc().setEnabled(prevEnabled);
            properties.getOidc().setIssuerUri(prevIssuer);
            properties.getOidc().setAllowInsecureHttp(prevAllowHttp);
            properties.getOidc().setClientId(prevClientId);
            properties.getOidc().setRedirectUri(prevRedirect);
        }
    }

    @Test
    void requestBodyExceeding2MiBRejectedBeforeAuthForBothDeclaredContentLengthAndChunkedStream() throws Exception {
        int overLimit = (int) RequestBodySizeLimitFilter.DEFAULT_MAX_BODY_BYTES + 1024;
        byte[] hugeJson = ("{\"username\":\"a\",\"password\":\"" + "x".repeat(overLimit) + "\"}")
                .getBytes(StandardCharsets.UTF_8);

        // 1. 显式 Content-Length > 2 MiB，即使未认证访问受保护路由，也在鉴权过滤器之前直接返回 413（而非 401）
        mockMvc.perform(post("/api/v1/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Content-Length", String.valueOf(hugeJson.length))
                        .content(hugeJson))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value(RequestBodySizeLimitFilter.CODE_PAYLOAD_TOO_LARGE));

        // 2. 无 Content-Length（模拟 chunked 流式上传 > 2 MiB）同样拦截返回 413
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(req -> {
                            org.springframework.mock.web.MockHttpServletRequest chunked =
                                    new org.springframework.mock.web.MockHttpServletRequest(
                                            req.getMethod(), req.getRequestURI()) {
                                        @Override
                                        public long getContentLengthLong() {
                                            return -1L;
                                        }

                                        @Override
                                        public int getContentLength() {
                                            return -1;
                                        }
                                    };
                            chunked.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            chunked.addHeader("Transfer-Encoding", "chunked");
                            chunked.setContent(hugeJson);
                            return chunked;
                        }))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value(RequestBodySizeLimitFilter.CODE_PAYLOAD_TOO_LARGE));
    }
}
