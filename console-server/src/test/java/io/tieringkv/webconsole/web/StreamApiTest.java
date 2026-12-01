package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.service.DashboardSseHub;
import io.tieringkv.webconsole.support.TestUsers;
import org.junit.jupiter.api.AfterEach;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Wave 4 U1-b：SSE 端点鉴权（禁用 ?token=）、防缓冲响应头与 429 配额限流集成测试。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class StreamApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private DashboardSseHub sseHub;

    @Autowired
    private ConsoleProperties properties;

    private String userToken;
    private int originalMaxPerUser;

    @BeforeEach
    void setUp() throws Exception {
        originalMaxPerUser = properties.getStream().getMaxConnectionsPerUser();
        TestUsers.ensure(userRepository, passwordEncoder, "sse_viewer", "viewer123", Role.VIEWER);
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"sse_viewer\",\"password\":\"viewer123\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        userToken = objectMapper.readTree(body).path("data").path("token").asText();
    }

    @AfterEach
    void tearDown() {
        sseHub.shutdown();
        properties.getStream().setMaxConnectionsPerUser(originalMaxPerUser);
    }

    @Test
    void rejectsAnonymousAndNeverAcceptsQueryStringToken() throws Exception {
        mockMvc.perform(get("/api/v1/stream/dashboard"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));

        // 严禁 URL Query 传 Token（防止 JWT 进入 Nginx 与代理访问日志）
        mockMvc.perform(get("/api/v1/stream/dashboard").param("token", userToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
    }

    @Test
    void streamsConnectedEventWithNoBufferingHeadersAndEnforces429Quota() throws Exception {
        properties.getStream().setMaxConnectionsPerUser(1);

        MvcResult result = mockMvc.perform(get("/api/v1/stream/dashboard")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(request().asyncStarted())
                .andExpect(status().isOk())
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andReturn();

        assertThat(sseHub.activeConnectionCount()).isEqualTo(1);
        assertThat(result.getResponse().getContentAsString()).contains("event:connected");

        // 超出单用户配额时即使请求头为 Accept: text/event-stream 也必须准确返回 429 JSON（不出现 406）
        mockMvc.perform(get("/api/v1/stream/dashboard")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(42900));
    }
}
