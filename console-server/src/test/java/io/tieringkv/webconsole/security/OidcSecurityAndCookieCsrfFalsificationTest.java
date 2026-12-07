package io.tieringkv.webconsole.security;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.AbstractSerializer;
import io.jsonwebtoken.io.Serializer;
import io.jsonwebtoken.security.Jwks;
import io.jsonwebtoken.security.Keys;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.config.OidcConfigValidator;
import io.tieringkv.webconsole.config.ProductionConfigGuard;
import io.tieringkv.webconsole.domain.AuthSource;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.ApiKeyRepository;
import io.tieringkv.webconsole.repository.OidcAuthStateRepository;
import io.tieringkv.webconsole.repository.OpLogRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.service.OidcAuthService;
import io.tieringkv.webconsole.web.OidcController;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 8B 证伪测试（ADR-0390）：
 * 使用真实本地 HTTP OIDC IdP（真实 Discovery、RSA-2048 JWKS、密钥轮换与 PKCE S256 校验），
 * 证伪 OIDC 登录全链路、HttpOnly 会话 Cookie + 严格边界 CSRF、算法混淆/伪造/重放攻击、
 * Claim→RBAC 最小权限映射、防撞名劫持、角色降权即时吊销与 Fail-Closed 启动门禁。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OidcSecurityAndCookieCsrfFalsificationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConsoleProperties properties;

    @Autowired
    private OidcClient oidcClient;

    @Autowired
    private OidcAuthService oidcAuthService;

    @Autowired
    private OidcAuthStateRepository stateRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ApiKeyRepository apiKeyRepository;

    @Autowired
    private OpLogRepository opLogRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    private HttpServer idpServer;
    private String issuerUrl;
    private KeyPair rsaKey1;
    private KeyPair rsaKey2;
    private KeyPair untrustedRsaKey;
    private volatile String activeKid = "kid-1";
    private volatile boolean publishKey2InJwks = false;
    private final AtomicInteger jwksFetchCount = new AtomicInteger(0);
    private final AtomicReference<String> expectedCodeChallenge = new AtomicReference<>();
    private final AtomicReference<String> expectedNonce = new AtomicReference<>();
    private final AtomicReference<String> nextSub = new AtomicReference<>("sub-alice-001");
    private final AtomicReference<String> nextUsername = new AtomicReference<>("alice");
    private final AtomicReference<String> nextEmail = new AtomicReference<>("alice@corp.local");
    private final AtomicReference<List<String>> nextGroups = new AtomicReference<>(List.of("tiering-admins"));
    private volatile boolean useNestedKeycloakClaim = false;
    private volatile int tokenEndpointStatus = 200;

    @BeforeEach
    void setUp() throws Exception {
        stateRepository.deleteAll();
        apiKeyRepository.deleteAll();
        userRepository.findAll().stream()
                .filter(u -> u.getAuthSource() == AuthSource.OIDC)
                .forEach(userRepository::delete);

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        rsaKey1 = kpg.generateKeyPair();
        rsaKey2 = kpg.generateKeyPair();
        untrustedRsaKey = kpg.generateKeyPair();
        activeKid = "kid-1";
        publishKey2InJwks = false;
        jwksFetchCount.set(0);
        useNestedKeycloakClaim = false;
        tokenEndpointStatus = 200;

        idpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = idpServer.getAddress().getPort();
        issuerUrl = "http://127.0.0.1:" + port + "/dex";
        idpServer.createContext("/dex/.well-known/openid-configuration", this::handleDiscovery);
        idpServer.createContext("/dex/keys", this::handleJwks);
        idpServer.createContext("/dex/token", this::handleToken);
        idpServer.start();

        configureDefaultTestOidc();
        oidcClient.clearCache();
    }

    @AfterEach
    void tearDown() {
        if (idpServer != null) {
            idpServer.stop(0);
        }
        resetOidcProperties();
        oidcClient.clearCache();
    }

    private void configureDefaultTestOidc() {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        oidc.setEnabled(true);
        oidc.setProviderName("Corp Dex");
        oidc.setIssuerUri(issuerUrl);
        oidc.setAuthorizationEndpoint(null);
        oidc.setTokenEndpoint(null);
        oidc.setJwksUri(null);
        oidc.setClientId("tiering-kv-console");
        oidc.setClientSecret("super-secret-client-cred");
        oidc.setRedirectUri("http://127.0.0.1:8080/api/v1/auth/oidc/callback");
        oidc.setScopes(List.of("openid", "profile", "email", "groups"));
        oidc.setGroupsClaim("groups");
        oidc.setUsernameClaim("preferred_username");
        oidc.setAdminGroups(List.of("tiering-admins"));
        oidc.setOpsGroups(List.of("tiering-ops"));
        oidc.setViewerGroups(List.of("tiering-viewers"));
        oidc.setUnmappedRolePolicy("DENY");
        oidc.setLocalLoginEnabled(true);
        oidc.setAllowInsecureHttp(true);
        oidc.setStateTtlSeconds(300);
        oidc.setJwksCacheSeconds(300);
        oidc.setClockSkewSeconds(30);
    }

    private void resetOidcProperties() {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        oidc.setEnabled(false);
        oidc.setProviderName("SSO");
        oidc.setIssuerUri(null);
        oidc.setAuthorizationEndpoint(null);
        oidc.setTokenEndpoint(null);
        oidc.setJwksUri(null);
        oidc.setClientId(null);
        oidc.setClientSecret(null);
        oidc.setRedirectUri(null);
        oidc.setGroupsClaim("groups");
        oidc.setUsernameClaim("preferred_username");
        oidc.setAdminGroups(List.of());
        oidc.setOpsGroups(List.of());
        oidc.setViewerGroups(List.of());
        oidc.setUnmappedRolePolicy("DENY");
        oidc.setLocalLoginEnabled(true);
        oidc.setAllowInsecureHttp(false);
    }

    private void handleDiscovery(HttpExchange ex) throws IOException {
        Map<String, Object> doc = Map.of(
                "issuer", issuerUrl,
                "authorization_endpoint", issuerUrl + "/auth",
                "token_endpoint", issuerUrl + "/token",
                "jwks_uri", issuerUrl + "/keys");
        sendJson(ex, 200, objectMapper.writeValueAsString(doc));
    }

    private void handleJwks(HttpExchange ex) throws IOException {
        jwksFetchCount.incrementAndGet();
        List<Map<String, Object>> keys = new java.util.ArrayList<>();
        keys.add(toPublicJwkMap(rsaKey1, "kid-1"));
        if (publishKey2InJwks) {
            keys.add(toPublicJwkMap(rsaKey2, "kid-2"));
        }
        sendJson(ex, 200, objectMapper.writeValueAsString(Map.of("keys", keys)));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toPublicJwkMap(KeyPair kp, String kid) {
        var jwk = Jwks.builder().key(kp.getPublic()).id(kid).build();
        return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) jwk);
    }

    private void handleToken(HttpExchange ex) throws IOException {
        String rawBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> form = parseForm(rawBody);
        if (tokenEndpointStatus != 200) {
            sendJson(ex, tokenEndpointStatus, "{\"error\":\"invalid_grant\"}");
            return;
        }
        if (!"authorization_code".equals(form.get("grant_type"))
                || !"tiering-kv-console".equals(form.get("client_id"))
                || !"super-secret-client-cred".equals(form.get("client_secret"))) {
            sendJson(ex, 401, "{\"error\":\"invalid_client\"}");
            return;
        }
        String verifier = form.get("code_verifier");
        if (verifier == null || !sha256Base64Url(verifier).equals(expectedCodeChallenge.get())) {
            sendJson(ex, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"pkce_mismatch\"}");
            return;
        }
        String idToken = signIdToken(
                "kid-2".equals(activeKid) ? rsaKey2 : rsaKey1,
                activeKid,
                issuerUrl,
                "tiering-kv-console",
                null,
                nextSub.get(),
                nextUsername.get(),
                nextEmail.get(),
                expectedNonce.get(),
                nextGroups.get(),
                useNestedKeycloakClaim,
                Date.from(Instant.now().plusSeconds(300)));
        sendJson(ex, 200, objectMapper.writeValueAsString(Map.of(
                "access_token", "mock-access-token",
                "token_type", "Bearer",
                "id_token", idToken)));
    }

    private final Serializer<Map<String, ?>> jjwtSerializer = new AbstractSerializer<>() {
        @Override
        protected void doSerialize(Map<String, ?> map, OutputStream out) throws Exception {
            out.write(objectMapper.writeValueAsBytes(map));
        }
    };

    private String signIdToken(KeyPair kp, String kid, String iss, Object aud, String azp,
                               String sub, String username, String email, String nonce,
                               List<String> groups, boolean nestedKeycloak, Date exp) {
        var builder = Jwts.builder()
                .json(jjwtSerializer)
                .header().keyId(kid).and()
                .issuer(iss)
                .subject(sub)
                .issuedAt(Date.from(Instant.now()))
                .claim("preferred_username", username)
                .claim("name", username + " Display")
                .claim("email", email)
                .claim("nonce", nonce);
        if (exp != null) {
            builder.expiration(exp);
        }
        if (aud instanceof String s) {
            builder.audience().add(s).and();
        } else if (aud instanceof List<?> list) {
            for (Object item : list) {
                builder.audience().add(item.toString());
            }
            builder.audience().and();
        }
        if (azp != null) {
            builder.claim("azp", azp);
        }
        if (nestedKeycloak) {
            builder.claim("realm_access", Map.of("roles", groups));
        } else {
            builder.claim("groups", groups);
        }
        return builder.signWith(kp.getPrivate(), Jwts.SIG.RS256).compact();
    }

    private record AuthorizeFlow(String state, String txCookie, String nonce, String codeChallenge) {
    }

    private AuthorizeFlow startAuthorize(String redirectParam) throws Exception {
        String url = redirectParam == null
                ? "/api/v1/auth/oidc/authorize"
                : "/api/v1/auth/oidc/authorize?redirect=" + redirectParam;
        MvcResult res = mockMvc.perform(get(url))
                .andExpect(status().isFound())
                .andReturn();
        String location = res.getResponse().getHeader(HttpHeaders.LOCATION);
        assertThat(location).startsWith(issuerUrl + "/auth?");
        Map<String, String> query = parseForm(URI.create(location).getRawQuery());
        assertThat(query.get("code_challenge_method")).isEqualTo("S256");
        assertThat(query.get("client_id")).isEqualTo("tiering-kv-console");
        String txCookie = extractCookieValue(res.getResponse().getHeaders(HttpHeaders.SET_COOKIE),
                OidcController.OIDC_TX_COOKIE);
        assertThat(txCookie).isNotBlank();
        String txSetCookie = findSetCookieHeader(res.getResponse().getHeaders(HttpHeaders.SET_COOKIE),
                OidcController.OIDC_TX_COOKIE);
        assertThat(txSetCookie).contains("HttpOnly").contains("SameSite=Lax");
        expectedCodeChallenge.set(query.get("code_challenge"));
        expectedNonce.set(query.get("nonce"));
        return new AuthorizeFlow(query.get("state"), txCookie, query.get("nonce"), query.get("code_challenge"));
    }

    @Test
    void fullPkceFlow_issuesHttpOnlySessionAndXsrfCookies_zeroUrlTokens_andEnforcesStrictCookieCsrfBoundary()
            throws Exception {
        // 1. 公开配置查询
        mockMvc.perform(get("/api/v1/auth/oidc/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.providerName").value("Corp Dex"))
                .andExpect(jsonPath("$.data.localLoginEnabled").value(true));

        // 2. 发起 PKCE S256 授权并完成回调
        AuthorizeFlow flow = startAuthorize("/instances");
        MvcResult cb = mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "auth-code-001")
                        .param("state", flow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, flow.txCookie())))
                .andExpect(status().isFound())
                .andReturn();

        String redirectLoc = cb.getResponse().getHeader(HttpHeaders.LOCATION);
        assertThat(redirectLoc).isEqualTo("/#/instances");
        assertThat(redirectLoc).doesNotContain("token=").doesNotContain("eyJ");

        List<String> setCookies = cb.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        String sessionCookieHeader = findSetCookieHeader(setCookies, JwtAuthenticationFilter.SESSION_COOKIE);
        String xsrfCookieHeader = findSetCookieHeader(setCookies, CookieCsrfFilter.XSRF_COOKIE);
        String clearTxHeader = findSetCookieHeader(setCookies, OidcController.OIDC_TX_COOKIE);
        assertThat(sessionCookieHeader).contains("HttpOnly").contains("SameSite=Lax");
        assertThat(xsrfCookieHeader).doesNotContain("HttpOnly").contains("SameSite=Lax");
        assertThat(clearTxHeader).contains("Max-Age=0");

        String sessionToken = extractCookieValue(setCookies, JwtAuthenticationFilter.SESSION_COOKIE);
        String xsrfToken = extractCookieValue(setCookies, CookieCsrfFilter.XSRF_COOKIE);
        assertThat(sessionToken).isNotBlank();
        assertThat(xsrfToken).isNotBlank();

        // 3. 仅携带 HttpOnly 会话 Cookie 访问安全 GET 接口（免 XSRF 头）
        mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, sessionToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("alice"))
                .andExpect(jsonPath("$.data.role").value("ADMIN"))
                .andExpect(jsonPath("$.data.authSource").value("OIDC"));

        mockMvc.perform(get("/api/v1/instances")
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, sessionToken)))
                .andExpect(status().isOk());

        // 4. 严格边界 Cookie CSRF 防护：Cookie 写请求缺头或错误头必须 40302
        String createKeyPayload = "{\"name\":\"cookie-csrf-key\",\"scopes\":[\"metrics:read\"]}";
        mockMvc.perform(post("/api/v1/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createKeyPayload)
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, sessionToken),
                                new Cookie(CookieCsrfFilter.XSRF_COOKIE, xsrfToken)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40302));

        mockMvc.perform(post("/api/v1/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createKeyPayload)
                        .header(CookieCsrfFilter.XSRF_HEADER, "tampered-xsrf")
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, sessionToken),
                                new Cookie(CookieCsrfFilter.XSRF_COOKIE, xsrfToken)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40302));

        // 携带匹配的 X-XSRF-TOKEN 放行成功
        MvcResult createdKeyRes = mockMvc.perform(post("/api/v1/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createKeyPayload)
                        .header(CookieCsrfFilter.XSRF_HEADER, xsrfToken)
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, sessionToken),
                                new Cookie(CookieCsrfFilter.XSRF_COOKIE, xsrfToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.plaintextKey").isNotEmpty())
                .andReturn();
        String apiKeyPlain = objectMapper.readTree(createdKeyRes.getResponse().getContentAsString())
                .path("data").path("plaintextKey").asString();

        // 5. Bearer JWT 与 X-API-Key 写请求豁免 XSRF 校验（向后兼容 CLI/API/既有测试）
        mockMvc.perform(post("/api/v1/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bearer-exempt-key\",\"scopes\":[\"instance:probe\"]}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionToken))
                .andExpect(status().isOk());

        // 用刚签发的 instance:probe API Key 发 POST 写请求，无 X-XSRF-TOKEN 绝不触发 40302（会进入控制器返回 404/400）
        MvcResult probeKeyRes = mockMvc.perform(post("/api/v1/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"probe-exempt-key\",\"scopes\":[\"instance:probe\"]}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionToken))
                .andExpect(status().isOk())
                .andReturn();
        String probePlain = objectMapper.readTree(probeKeyRes.getResponse().getContentAsString())
                .path("data").path("plaintextKey").asString();
        mockMvc.perform(post("/api/v1/instances/999999/probe")
                        .header(JwtAuthenticationFilter.API_KEY_HEADER, probePlain))
                .andExpect(status().isNotFound());
        assertThat(apiKeyPlain).startsWith("tkv_");

        // 6. 主动登出（Cookie + XSRF）清 Cookie 并递增 token_version，旧 Cookie 立刻 401
        MvcResult logoutRes = mockMvc.perform(post("/api/v1/auth/logout")
                        .header(CookieCsrfFilter.XSRF_HEADER, xsrfToken)
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, sessionToken),
                                new Cookie(CookieCsrfFilter.XSRF_COOKIE, xsrfToken)))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(findSetCookieHeader(logoutRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE),
                JwtAuthenticationFilter.SESSION_COOKIE)).contains("Max-Age=0");
        assertThat(findSetCookieHeader(logoutRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE),
                CookieCsrfFilter.XSRF_COOKIE)).contains("Max-Age=0");

        mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, sessionToken)))
                .andExpect(status().isUnauthorized());

        assertThat(opLogRepository.findAll()).anyMatch(l -> "OIDC_LOGIN".equals(l.getAction()) && l.isSuccess());
    }

    @Test
    void loginCsrf_stateReplay_andIdpErrors_areRejectedFailClosed() throws Exception {
        AuthorizeFlow flow = startAuthorize("https://evil.example.com/phish");

        // 1. 缺失 tk_oidc_tx Cookie -> 拒登
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-1")
                        .param("state", flow.state()))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));

        // 2. 伪造 tk_oidc_tx Cookie -> Login CSRF 拦截
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-1")
                        .param("state", flow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, "attacker-forged-tx")))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));

        // 3. 首次正常消费（顺带验证开放重定向 https://evil.example.com 被归一化为 /dashboard）
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-1")
                        .param("state", flow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, flow.txCookie())))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/dashboard"));

        // 4. 重放同一个 state + txCookie -> 原子单次消费拦截
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-1")
                        .param("state", flow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, flow.txCookie())))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));

        // 5. IdP 返回 error=access_denied
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("error", "access_denied")
                        .param("error_description", "user cancelled"))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));

        // 6. Token 端点返回 HTTP 400
        tokenEndpointStatus = 400;
        AuthorizeFlow flow2 = startAuthorize("/dashboard");
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "bad-code")
                        .param("state", flow2.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, flow2.txCookie())))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));
    }

    @Test
    void idTokenVerification_rejectsAlgConfusionTamperedSigWrongClaims_andSupportsJwksRotation() throws Exception {
        String nonce = "nonce-crypto-check-123";
        Date validExp = Date.from(Instant.now().plusSeconds(300));

        // 1. alg=none 未签名伪造令牌 -> 拒绝
        String unsignedJwt = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                + "."
                + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"iss\":\"" + issuerUrl + "\",\"sub\":\"x\",\"aud\":\"tiering-kv-console\",\"nonce\":\""
                        + nonce + "\",\"exp\":" + (Instant.now().getEpochSecond() + 300) + "}")
                        .getBytes(StandardCharsets.UTF_8))
                + ".";
        assertThatThrownBy(() -> oidcClient.verifyIdToken(unsignedJwt, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("验签失败");

        // 2. HS256 对称密钥算法混淆攻击 -> 拒绝
        String hs256Token = Jwts.builder()
                .json(jjwtSerializer)
                .issuer(issuerUrl)
                .subject("attacker")
                .audience().add("tiering-kv-console").and()
                .claim("nonce", nonce)
                .expiration(validExp)
                .signWith(Keys.hmacShaKeyFor("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)))
                .compact();
        assertThatThrownBy(() -> oidcClient.verifyIdToken(hs256Token, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("验签失败");

        // 3. 非受信 RSA 私钥签名伪造 -> 拒绝
        String tamperedSig = signIdToken(untrustedRsaKey, "kid-1", issuerUrl, "tiering-kv-console", null,
                "attacker", "attacker", "a@b.com", nonce, List.of("tiering-admins"), false, validExp);
        assertThatThrownBy(() -> oidcClient.verifyIdToken(tamperedSig, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("验签失败");

        // 4. 错误 iss -> 拒绝
        String wrongIss = signIdToken(rsaKey1, "kid-1", "https://evil-idp.example.com", "tiering-kv-console", null,
                "u1", "u1", "u1@corp.local", nonce, List.of("tiering-admins"), false, validExp);
        assertThatThrownBy(() -> oidcClient.verifyIdToken(wrongIss, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("iss");

        // 5. 错误 aud -> 拒绝
        String wrongAud = signIdToken(rsaKey1, "kid-1", issuerUrl, "other-client", null,
                "u1", "u1", "u1@corp.local", nonce, List.of("tiering-admins"), false, validExp);
        assertThatThrownBy(() -> oidcClient.verifyIdToken(wrongAud, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("aud");

        // 6. 多 aud 但 azp 不匹配 -> 拒绝；匹配时通过
        String multiAudBadAzp = signIdToken(rsaKey1, "kid-1", issuerUrl,
                List.of("tiering-kv-console", "other-service"), "other-service",
                "u1", "u1", "u1@corp.local", nonce, List.of("tiering-admins"), false, validExp);
        assertThatThrownBy(() -> oidcClient.verifyIdToken(multiAudBadAzp, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("azp");

        String multiAudGoodAzp = signIdToken(rsaKey1, "kid-1", issuerUrl,
                List.of("tiering-kv-console", "other-service"), "tiering-kv-console",
                "u1", "u1", "u1@corp.local", nonce, List.of("tiering-admins"), false, validExp);
        assertThat(oidcClient.verifyIdToken(multiAudGoodAzp, nonce).subject()).isEqualTo("u1");

        // 7. 缺少 exp 或已过期 -> 拒绝
        String missingExp = signIdToken(rsaKey1, "kid-1", issuerUrl, "tiering-kv-console", null,
                "u1", "u1", "u1@corp.local", nonce, List.of("tiering-admins"), false, null);
        assertThatThrownBy(() -> oidcClient.verifyIdToken(missingExp, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("exp");

        String expiredToken = signIdToken(rsaKey1, "kid-1", issuerUrl, "tiering-kv-console", null,
                "u1", "u1", "u1@corp.local", nonce, List.of("tiering-admins"), false,
                Date.from(Instant.now().minusSeconds(120)));
        assertThatThrownBy(() -> oidcClient.verifyIdToken(expiredToken, nonce))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("验签失败");

        // 8. 错误 nonce -> 拒绝
        String goodToken = signIdToken(rsaKey1, "kid-1", issuerUrl, "tiering-kv-console", null,
                "u1", "u1", "u1@corp.local", nonce, List.of("tiering-admins"), false, validExp);
        assertThatThrownBy(() -> oidcClient.verifyIdToken(goodToken, "different-nonce"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("nonce");

        // 9. JWKS 密钥轮换（kid-2 未命中触发单飞刷新）+ 嵌套 Keycloak realm_access.roles 提取
        int fetchesBefore = jwksFetchCount.get();
        publishKey2InJwks = true;
        properties.getOidc().setGroupsClaim("realm_access.roles");
        String rotatedToken = signIdToken(rsaKey2, "kid-2", issuerUrl, "tiering-kv-console", null,
                "u-kc", "kcuser", "kc@corp.local", nonce, List.of("tiering-ops"), true, validExp);
        OidcClient.OidcIdentity identity = oidcClient.verifyIdToken(rotatedToken, nonce);
        assertThat(identity.subject()).isEqualTo("u-kc");
        assertThat(identity.groups()).containsExactly("tiering-ops");
        assertThat(jwksFetchCount.get()).isGreaterThan(fetchesBefore);

        // 字符串分隔 groups 兼容提取
        assertThat(OidcClient.extractGroupsClaim(Map.of("groups", "a, b  c"), "groups"))
                .containsExactly("a", "b", "c");
    }

    @Test
    void roleMapping_unmappedDeny_antiUsernameHijack_roleDowngrade_andOidcLocalPasswordBlock() throws Exception {
        // 1. 未映射用户默认 DENY 拒登，且不自动建号，记录 OIDC_LOGIN_DENIED 审计
        nextSub.set("sub-outsider");
        nextUsername.set("outsider");
        nextGroups.set(List.of("unrelated-group"));
        AuthorizeFlow outsiderFlow = startAuthorize("/dashboard");
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-outsider")
                        .param("state", outsiderFlow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, outsiderFlow.txCookie())))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=unmapped_role"));
        assertThat(userRepository.findByExternalIssuerAndExternalSubject(issuerUrl, "sub-outsider")).isEmpty();
        assertThat(opLogRepository.findAll()).anyMatch(l -> "OIDC_LOGIN_DENIED".equals(l.getAction()) && !l.isSuccess());

        // 2. 防撞名劫持：外部用户 preferred_username=admin 绝不关联本地 admin 账号
        User localAdmin = userRepository.findByUsername("admin").orElseGet(() -> {
            User u = new User();
            u.setUsername("admin");
            u.setPassword(passwordEncoder.encode("LocalAdmin!123"));
            u.setNickname("Local Admin");
            u.setRole(Role.ADMIN);
            u.setStatus(1);
            u.setAuthSource(AuthSource.LOCAL);
            return userRepository.save(u);
        });
        nextSub.set("sub-ext-admin");
        nextUsername.set("admin");
        nextGroups.set(List.of("tiering-admins"));
        AuthorizeFlow collideFlow = startAuthorize("/dashboard");
        MvcResult collideCb = mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-collide")
                        .param("state", collideFlow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, collideFlow.txCookie())))
                .andExpect(status().isFound())
                .andReturn();
        String extAdminCookie = extractCookieValue(collideCb.getResponse().getHeaders(HttpHeaders.SET_COOKIE),
                JwtAuthenticationFilter.SESSION_COOKIE);
        User extAdmin = userRepository.findByExternalIssuerAndExternalSubject(issuerUrl, "sub-ext-admin")
                .orElseThrow();
        assertThat(extAdmin.getId()).isNotEqualTo(localAdmin.getId());
        assertThat(extAdmin.getUsername()).startsWith("admin_sso_");
        assertThat(extAdmin.getAuthSource()).isEqualTo(AuthSource.OIDC);
        assertThat(userRepository.findById(localAdmin.getId()).orElseThrow().getAuthSource())
                .isEqualTo(AuthSource.LOCAL);

        // 3. OIDC 账号禁止通过本地 /login 或 /password 登录/改密
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + extAdmin.getUsername() + "\",\"password\":\"anything123\"}"))
                .andExpect(status().isUnauthorized());

        String extAdminJwt = jwtService.issue(extAdmin);
        mockMvc.perform(post("/api/v1/auth/password")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + extAdminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"oldPass123\",\"newPassword\":\"NewPass123!\"}"))
                .andExpect(status().isBadRequest());

        // 4. 角色降权（ADMIN -> VIEWER）：下次 OIDC 登录自动递增 token_version 吊销旧 Cookie，新 Cookie 丧失管理员权限
        nextGroups.set(List.of("tiering-viewers"));
        AuthorizeFlow downgradeFlow = startAuthorize("/dashboard");
        MvcResult downgradeCb = mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-downgrade")
                        .param("state", downgradeFlow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, downgradeFlow.txCookie())))
                .andExpect(status().isFound())
                .andReturn();
        String downgradedCookie = extractCookieValue(downgradeCb.getResponse().getHeaders(HttpHeaders.SET_COOKIE),
                JwtAuthenticationFilter.SESSION_COOKIE);

        // 旧 ADMIN Cookie 立即 401
        mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, extAdminCookie)))
                .andExpect(status().isUnauthorized());

        // 新 VIEWER Cookie 访问 /me=VIEWER，访问 /users=403
        mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, downgradedCookie)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("VIEWER"));
        mockMvc.perform(get("/api/v1/users")
                        .cookie(new Cookie(JwtAuthenticationFilter.SESSION_COOKIE, downgradedCookie)))
                .andExpect(status().isForbidden());

        // 5. 关闭本地登录开关 -> 本地 /login 返回 403
        properties.getOidc().setLocalLoginEnabled(false);
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"LocalAdmin!123\"}"))
                .andExpect(status().isForbidden());
        properties.getOidc().setLocalLoginEnabled(true);

        // 6. OIDC 账号被管理员禁用 -> 再次 OIDC 回调拒登
        extAdmin = userRepository.findById(extAdmin.getId()).orElseThrow();
        extAdmin.setStatus(0);
        userRepository.save(extAdmin);
        AuthorizeFlow disabledFlow = startAuthorize("/dashboard");
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-disabled")
                        .param("state", disabledFlow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, disabledFlow.txCookie())))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));

        // 7. unmappedRolePolicy=VIEWER 回退验证 + OPS 映射 + 空值/空白边界
        ConsoleProperties.Oidc viewerFallback = new ConsoleProperties.Oidc();
        viewerFallback.setOpsGroups(List.of(" ", "tiering-ops"));
        viewerFallback.setViewerGroups(List.of("tiering-viewers"));
        viewerFallback.setUnmappedRolePolicy("VIEWER");
        assertThat(OidcAuthService.mapGroupsToRole(List.of(" ", "tiering-ops"), viewerFallback)).contains(Role.OPS);
        assertThat(OidcAuthService.mapGroupsToRole(List.of("unknown"), viewerFallback)).contains(Role.VIEWER);
        assertThat(OidcAuthService.mapGroupsToRole(null, viewerFallback)).contains(Role.VIEWER);
        viewerFallback.setUnmappedRolePolicy(null);
        assertThat(OidcAuthService.mapGroupsToRole(List.of(), viewerFallback)).isEmpty();

        // 8. OIDC 公开配置关闭态、未启用时 authorize 404、未知 state 与重登保持原角色路径
        properties.getOidc().setProviderName("  ");
        assertThat(oidcAuthService.publicConfig().providerName()).isEqualTo("SSO");
        properties.getOidc().setEnabled(false);
        assertThat(oidcAuthService.publicConfig().enabled()).isFalse();
        assertThatThrownBy(() -> oidcAuthService.initiateAuthorize("/dashboard"))
                .isInstanceOf(BusinessException.class);
        properties.getOidc().setEnabled(true);
        properties.getOidc().setProviderName("Corp Dex");

        // 未知 state + 缺失 code/state
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "c1")
                        .param("state", "never-issued-state")
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, "some-tx")))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));
        mockMvc.perform(get("/api/v1/auth/oidc/callback").param("code", " "))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/login?oidc_error=oidc_failed"));

        // 特殊字符用户名、超长跳转路径、重复登录同角色不触发 token_version 变更
        nextSub.set("sub-symbols-only");
        nextUsername.set("!!!");
        nextEmail.set("");
        nextGroups.set(List.of("tiering-ops"));
        String longRedirect = "/" + "a".repeat(300);
        AuthorizeFlow symFlow = startAuthorize(longRedirect);
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-sym-1")
                        .param("state", symFlow.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, symFlow.txCookie())))
                .andExpect(status().isFound());
        User symUser = userRepository.findByExternalIssuerAndExternalSubject(issuerUrl, "sub-symbols-only")
                .orElseThrow();
        long versionBefore = symUser.getTokenVersion();
        assertThat(symUser.getRole()).isEqualTo(Role.OPS);
        assertThat(symUser.getUsername()).startsWith("oidc_user");

        // 再次登录相同角色与空 redirect/双斜杠 redirect，token_version 保持不变
        AuthorizeFlow symFlow2 = startAuthorize("//evil.example.com");
        mockMvc.perform(get("/api/v1/auth/oidc/callback")
                        .param("code", "code-sym-2")
                        .param("state", symFlow2.state())
                        .cookie(new Cookie(OidcController.OIDC_TX_COOKIE, symFlow2.txCookie())))
                .andExpect(status().isFound())
                .andExpect(res -> assertThat(res.getResponse().getHeader(HttpHeaders.LOCATION))
                        .isEqualTo("/#/dashboard"));
        assertThat(userRepository.findById(symUser.getId()).orElseThrow().getTokenVersion())
                .isEqualTo(versionBefore);
    }

    @Test
    void failClosedConfigValidatorAndProductionGuard_enforceStrictSecurityInvariants() {
        // 1. OIDC 关闭且关闭本地登录 -> 拒绝（防止控制台完全锁死）
        ConsoleProperties.Oidc lockedOut = new ConsoleProperties.Oidc();
        lockedOut.setEnabled(false);
        lockedOut.setLocalLoginEnabled(false);
        assertThat(OidcConfigValidator.validate(lockedOut)).isNotEmpty();

        // 2. OIDC 开启但缺必填项 / 非法 URL / 非法 unmapped-role-policy=ADMIN / DENY 缺角色组 -> 全部拒绝
        ConsoleProperties.Oidc broken = new ConsoleProperties.Oidc();
        broken.setEnabled(true);
        broken.setIssuerUri("http://idp.internal/dex"); // 未开启 allowInsecureHttp 禁明文 http
        broken.setClientId("");
        broken.setClientSecret("");
        broken.setRedirectUri("not a url://bad");
        broken.setUnmappedRolePolicy("ADMIN");
        List<String> errs = OidcConfigValidator.validate(broken);
        assertThat(errs).anyMatch(e -> e.contains("issuer-uri"))
                .anyMatch(e -> e.contains("client-id"))
                .anyMatch(e -> e.contains("client-secret"))
                .anyMatch(e -> e.contains("unmapped-role-policy"));

        ConsoleProperties.Oidc denyNoGroups = validHttpsOidc();
        denyNoGroups.setAdminGroups(List.of());
        denyNoGroups.setOpsGroups(List.of());
        denyNoGroups.setViewerGroups(List.of());
        denyNoGroups.setUnmappedRolePolicy("DENY");
        assertThat(OidcConfigValidator.validate(denyNoGroups))
                .anyMatch(e -> e.contains("至少配置"));

        // 3. 合法 HTTPS OIDC 配置通过启动校验
        ConsoleProperties validProps = new ConsoleProperties();
        populateValidHttpsOidc(validProps.getOidc());
        assertThat(OidcConfigValidator.validate(validProps.getOidc())).isEmpty();
        new OidcConfigValidator(validProps).afterPropertiesSet();

        // 4. ProductionConfigGuard 在 prod profile 下严禁 allowInsecureHttp=true
        ConsoleProperties prodProps = validProdProps();
        populateValidHttpsOidc(prodProps.getOidc());
        prodProps.getOidc().setAllowInsecureHttp(true);
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.password", "SuperStrongDbPass!2026")
                .withProperty("spring.datasource.username", "tkv_app")
                .withProperty("spring.datasource.url", "jdbc:mysql://db.internal:3306/tkv");
        ProductionConfigGuard guard = new ProductionConfigGuard(prodProps, env);
        assertThat(guard.check()).anyMatch(f -> "FATAL".equals(f.level())
                && "console.oidc.allow-insecure-http".equals(f.key()));

        // 关闭 allowInsecureHttp 后 prod OIDC 校验全绿
        prodProps.getOidc().setAllowInsecureHttp(false);
        assertThat(guard.check()).noneMatch(f -> "FATAL".equals(f.level()));
    }

    private ConsoleProperties.Oidc validHttpsOidc() {
        ConsoleProperties.Oidc oidc = new ConsoleProperties.Oidc();
        populateValidHttpsOidc(oidc);
        return oidc;
    }

    private void populateValidHttpsOidc(ConsoleProperties.Oidc oidc) {
        oidc.setEnabled(true);
        oidc.setIssuerUri("https://idp.corp.example.com/dex");
        oidc.setClientId("tiering-kv");
        oidc.setClientSecret("oidc-prod-secret-value");
        oidc.setRedirectUri("https://console.corp.example.com/api/v1/auth/oidc/callback");
        oidc.setAdminGroups(List.of("corp-admins"));
        oidc.setUnmappedRolePolicy("DENY");
        oidc.setAllowInsecureHttp(false);
    }

    private ConsoleProperties validProdProps() {
        ConsoleProperties p = new ConsoleProperties();
        p.getJwt().setSecret("Prod-Jwt-Secret-With-High-Entropy-2026-XyZ!@#");
        p.getBootstrap().setAdminPassword("SuperStrongAdmin!2026");
        p.getSecurity().setEncryptionKey("Prod-Enc-Key-High-Entropy-2026");
        return p;
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static String sha256Base64Url(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String findSetCookieHeader(List<String> headers, String cookieName) {
        return headers.stream()
                .filter(h -> h.startsWith(cookieName + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing Set-Cookie: " + cookieName));
    }

    private static String extractCookieValue(List<String> headers, String cookieName) {
        String header = findSetCookieHeader(headers, cookieName);
        int start = cookieName.length() + 1;
        int semi = header.indexOf(';');
        return semi < 0 ? header.substring(start) : header.substring(start, semi);
    }
}
