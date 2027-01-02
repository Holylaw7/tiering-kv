package io.tieringkv.webconsole.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.LocatorAdapter;
import io.jsonwebtoken.io.AbstractDeserializer;
import io.jsonwebtoken.io.Deserializer;
import io.jsonwebtoken.security.Jwk;
import io.jsonwebtoken.security.JwkSet;
import io.jsonwebtoken.security.Jwks;
import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.Reader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 零新增依赖 OIDC 客户端与 JWKS ID Token 校验器（Wave 8B / ADR-0390）：
 * <ul>
 *   <li>纯 JDK 21 {@link HttpClient} 拉取 {@code /.well-known/openid-configuration}、JWKS 与执行后端换票；</li>
 *   <li>复用既有 {@code jjwt 0.13.0} 解析 JWKS 公钥并强校验非对称签名（硬拒绝 {@code alg=none} 与 {@code HS*} 算法混淆）；</li>
 *   <li>严格校验 {@code iss}、{@code aud}/{@code azp}、{@code exp}/{@code nbf} 与常量时间 {@code nonce}；</li>
 *   <li>支持 {@code kid} 未命中时带 10 秒冷却的单飞 JWKS 刷新，平滑应对 IdP 密钥轮换且防 DoS。</li>
 * </ul>
 */
@Component
public class OidcClient {

    /** 严格非对称签名算法白名单（杜绝 alg=none 与 HS256 对称密钥混淆）。 */
    private static final Set<String> ALLOWED_ASYMMETRIC_ALGS = Set.of(
            "RS256", "RS384", "RS512",
            "ES256", "ES384", "ES512",
            "PS256", "PS384", "PS512");

    private static final long KID_MISS_REFRESH_COOLDOWN_MS = 10_000L;

    private static final ObjectMapper JSON_MAPPER = JsonMapper.builder()
            .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
            .build();

    private static final Deserializer<Map<String, ?>> JJWT_DESERIALIZER = new AbstractDeserializer<>() {
        @Override
        @SuppressWarnings("unchecked")
        protected Map<String, ?> doDeserialize(Reader reader) {
            return JSON_MAPPER.readValue(reader, Map.class);
        }
    };

    public record DiscoveryMetadata(
            String issuer,
            String authorizationEndpoint,
            String tokenEndpoint,
            String jwksUri) {
    }

    public record OidcIdentity(
            String issuer,
            String subject,
            String username,
            String nickname,
            String email,
            List<String> groups) {
    }

    private final ConsoleProperties properties;
    private final Object discoveryLock = new Object();
    private final Object jwksLock = new Object();

    private volatile DiscoveryMetadata cachedDiscovery;
    private volatile long discoveryExpiresAtMs;
    private volatile Map<String, PublicKey> cachedKeys = Map.of();
    private volatile List<PublicKey> cachedAllKeys = List.of();
    private volatile long jwksExpiresAtMs;
    private volatile long lastForcedRefreshMs;

    public OidcClient(ConsoleProperties properties) {
        this.properties = properties;
    }

    /** 清除内存缓存（供测试或配置变更场景使用）。 */
    public void clearCache() {
        this.cachedDiscovery = null;
        this.discoveryExpiresAtMs = 0L;
        this.cachedKeys = Map.of();
        this.cachedAllKeys = List.of();
        this.jwksExpiresAtMs = 0L;
        this.lastForcedRefreshMs = 0L;
    }

    /** 获取 OIDC 发现元数据（支持显式端点覆盖与定时缓存）。 */
    public DiscoveryMetadata discovery() {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        long now = System.currentTimeMillis();
        DiscoveryMetadata current = cachedDiscovery;
        if (current != null && now < discoveryExpiresAtMs
                && current.issuer().equals(normalizeIssuer(oidc.getIssuerUri()))) {
            return current;
        }
        synchronized (discoveryLock) {
            current = cachedDiscovery;
            if (current != null && now < discoveryExpiresAtMs
                    && current.issuer().equals(normalizeIssuer(oidc.getIssuerUri()))) {
                return current;
            }
            DiscoveryMetadata loaded = loadDiscovery(oidc);
            this.cachedDiscovery = loaded;
            this.discoveryExpiresAtMs = now + Math.max(30L, oidc.getJwksCacheSeconds()) * 1000L;
            return loaded;
        }
    }

    /** 后端用 authorization_code + PKCE code_verifier 换取 id_token 并严格验签与解析身份。 */
    public OidcIdentity exchangeCodeAndVerify(String code, String codeVerifier, String expectedNonce) {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        DiscoveryMetadata meta = discovery();
        String idToken = exchangeTokenEndpoint(oidc, meta.tokenEndpoint(), code, codeVerifier);
        return verifyIdToken(idToken, expectedNonce, oidc, meta);
    }

    /** 严格验证 OIDC ID Token（JWKS 非对称验签 + iss + aud/azp + exp/nbf + 常量时间 nonce）。 */
    public OidcIdentity verifyIdToken(String idToken, String expectedNonce) {
        ConsoleProperties.Oidc oidc = properties.getOidc();
        return verifyIdToken(idToken, expectedNonce, oidc, discovery());
    }

    OidcIdentity verifyIdToken(String idToken, String expectedNonce,
                               ConsoleProperties.Oidc oidc, DiscoveryMetadata meta) {
        if (idToken == null || idToken.isBlank()) {
            throw BusinessException.unauthorized("OIDC 提供商未返回合法的 id_token");
        }
        if (expectedNonce == null || expectedNonce.isBlank()) {
            throw BusinessException.unauthorized("OIDC nonce 校验失败");
        }
        Claims claims;
        try {
            claims = Jwts.parser()
                    .json(JJWT_DESERIALIZER)
                    .clockSkewSeconds(Math.max(0L, oidc.getClockSkewSeconds()))
                    .keyLocator(new LocatorAdapter<>() {
                        @Override
                        protected Key locate(JwsHeader header) {
                            String alg = header.getAlgorithm();
                            if (alg == null || !ALLOWED_ASYMMETRIC_ALGS.contains(alg)) {
                                throw new io.jsonwebtoken.security.SecurityException(
                                        "不允许的 ID Token 签名算法：" + alg);
                            }
                            return resolvePublicKey(header.getKeyId(), oidc, meta.jwksUri());
                        }
                    })
                    .build()
                    .parseSignedClaims(idToken)
                    .getPayload();
        } catch (JwtException | IllegalArgumentException ex) {
            throw BusinessException.unauthorized("OIDC ID Token 验签失败：" + ex.getMessage());
        }

        // 1. 严格校验 iss（OIDC Core 3.1.3.7 要求精确匹配）
        String expectedIssuer = normalizeIssuer(oidc.getIssuerUri());
        String actualIssuer = claims.getIssuer();
        if (actualIssuer == null || !expectedIssuer.equals(actualIssuer)) {
            throw BusinessException.unauthorized("OIDC ID Token 签发方（iss）不匹配");
        }

        // 2. 严格校验 aud 与多受众 azp
        String clientId = oidc.getClientId();
        Set<String> audiences = claims.getAudience();
        if (audiences == null || !audiences.contains(clientId)) {
            throw BusinessException.unauthorized("OIDC ID Token 受众（aud）不匹配");
        }
        if (audiences.size() > 1) {
            String azp = claims.get("azp", String.class);
            if (azp == null || !clientId.equals(azp)) {
                throw BusinessException.unauthorized("OIDC ID Token 授权方（azp）不匹配");
            }
        }

        // 3. 强校验 exp 存在（防止无过期时间的永久令牌）
        if (claims.getExpiration() == null) {
            throw BusinessException.unauthorized("OIDC ID Token 缺少 exp 过期时间声明");
        }

        // 4. 常量时间校验 nonce
        String actualNonce = claims.get("nonce", String.class);
        if (actualNonce == null || !MessageDigest.isEqual(
                expectedNonce.getBytes(StandardCharsets.UTF_8),
                actualNonce.getBytes(StandardCharsets.UTF_8))) {
            throw BusinessException.unauthorized("OIDC ID Token nonce 不匹配");
        }

        // 5. 提取 sub / username / nickname / email / groups
        String subject = claims.getSubject();
        if (subject == null || subject.isBlank()) {
            throw BusinessException.unauthorized("OIDC ID Token 缺少 sub 用户标识");
        }
        String username = extractStringClaim(claims, oidc.getUsernameClaim());
        if (username == null || username.isBlank()) {
            username = extractStringClaim(claims, "email");
        }
        if (username == null || username.isBlank()) {
            username = subject;
        }
        String nickname = extractStringClaim(claims, "name");
        if (nickname == null || nickname.isBlank()) {
            nickname = username;
        }
        String email = extractStringClaim(claims, "email");
        List<String> groups = extractGroupsClaim(claims, oidc.getGroupsClaim());
        return new OidcIdentity(actualIssuer, subject, username, nickname, email, groups);
    }

    private DiscoveryMetadata loadDiscovery(ConsoleProperties.Oidc oidc) {
        String issuer = normalizeIssuer(oidc.getIssuerUri());
        boolean allOverridden = notBlank(oidc.getAuthorizationEndpoint())
                && notBlank(oidc.getTokenEndpoint())
                && notBlank(oidc.getJwksUri());
        if (allOverridden) {
            return new DiscoveryMetadata(
                    issuer,
                    oidc.getAuthorizationEndpoint().trim(),
                    oidc.getTokenEndpoint().trim(),
                    oidc.getJwksUri().trim());
        }
        String discoveryUrl = issuer.endsWith("/")
                ? issuer + ".well-known/openid-configuration"
                : issuer + "/.well-known/openid-configuration";
        String body = httpGet(discoveryUrl, oidc);
        JsonNode root = JSON_MAPPER.readTree(body);
        String discoveredIssuer = textOrNull(root, "issuer");
        if (discoveredIssuer != null && !issuer.equals(discoveredIssuer)) {
            throw BusinessException.upstream("OIDC Discovery issuer 与配置不一致");
        }
        String authEndpoint = firstNonBlank(oidc.getAuthorizationEndpoint(), textOrNull(root, "authorization_endpoint"));
        String tokenEndpoint = firstNonBlank(oidc.getTokenEndpoint(), textOrNull(root, "token_endpoint"));
        String jwksUri = firstNonBlank(oidc.getJwksUri(), textOrNull(root, "jwks_uri"));
        if (!notBlank(authEndpoint) || !notBlank(tokenEndpoint) || !notBlank(jwksUri)) {
            throw BusinessException.upstream("OIDC Discovery 文档缺少必要端点（authorization/token/jwks）");
        }
        return new DiscoveryMetadata(issuer, authEndpoint, tokenEndpoint, jwksUri);
    }

    private String exchangeTokenEndpoint(ConsoleProperties.Oidc oidc, String tokenEndpoint,
                                         String code, String codeVerifier) {
        String formBody = "grant_type=authorization_code"
                + "&code=" + urlEncode(code)
                + "&redirect_uri=" + urlEncode(oidc.getRedirectUri().trim())
                + "&client_id=" + urlEncode(oidc.getClientId().trim())
                + "&client_secret=" + urlEncode(oidc.getClientSecret())
                + "&code_verifier=" + urlEncode(codeVerifier);
        HttpRequest req = HttpRequest.newBuilder(URI.create(tokenEndpoint))
                .timeout(Duration.ofMillis(Math.max(1000, oidc.getReadTimeoutMs())))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                .build();
        try (HttpClient client = newHttpClient(oidc)) {
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw BusinessException.unauthorized("OIDC 授权码换票失败（HTTP " + resp.statusCode() + "）");
            }
            JsonNode json = JSON_MAPPER.readTree(resp.body());
            String idToken = textOrNull(json, "id_token");
            if (!notBlank(idToken)) {
                throw BusinessException.unauthorized("OIDC 令牌端点响应缺少 id_token");
            }
            return idToken;
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw BusinessException.upstream("OIDC 换票请求被中断");
        } catch (Exception ex) {
            throw BusinessException.upstream("OIDC 换票请求异常：" + ex.getMessage());
        }
    }

    private PublicKey resolvePublicKey(String kid, ConsoleProperties.Oidc oidc, String jwksUri) {
        ensureJwksLoaded(oidc, jwksUri, false);
        PublicKey key = findKey(kid);
        if (key != null) {
            return key;
        }
        // kid 未命中时触发带冷却的单飞刷新（平滑应对 IdP 密钥轮换）
        ensureJwksLoaded(oidc, jwksUri, true);
        key = findKey(kid);
        if (key == null) {
            throw new io.jsonwebtoken.security.SecurityException("JWKS 中未找到匹配的公钥 kid=" + kid);
        }
        return key;
    }

    private PublicKey findKey(String kid) {
        if (kid != null && !kid.isBlank()) {
            return cachedKeys.get(kid);
        }
        List<PublicKey> all = cachedAllKeys;
        return all.size() == 1 ? all.get(0) : null;
    }

    private void ensureJwksLoaded(ConsoleProperties.Oidc oidc, String jwksUri, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && !cachedAllKeys.isEmpty() && now < jwksExpiresAtMs) {
            return;
        }
        synchronized (jwksLock) {
            now = System.currentTimeMillis();
            if (!force && !cachedAllKeys.isEmpty() && now < jwksExpiresAtMs) {
                return;
            }
            if (force && now - lastForcedRefreshMs < KID_MISS_REFRESH_COOLDOWN_MS && !cachedAllKeys.isEmpty()) {
                return;
            }
            String jwksJson = httpGet(jwksUri, oidc);
            JwkSet jwkSet = Jwks.setParser().json(JJWT_DESERIALIZER).build().parse(jwksJson);
            Map<String, PublicKey> byKid = new LinkedHashMap<>();
            List<PublicKey> all = new ArrayList<>();
            for (Jwk<?> jwk : jwkSet.getKeys()) {
                Key k = jwk.toKey();
                if (k instanceof PublicKey pk) {
                    all.add(pk);
                    if (jwk.getId() != null && !jwk.getId().isBlank()) {
                        byKid.put(jwk.getId(), pk);
                    }
                }
            }
            if (all.isEmpty()) {
                throw new io.jsonwebtoken.security.SecurityException("JWKS 不包含任何非对称公钥");
            }
            this.cachedKeys = Map.copyOf(byKid);
            this.cachedAllKeys = List.copyOf(all);
            this.jwksExpiresAtMs = now + Math.max(30L, oidc.getJwksCacheSeconds()) * 1000L;
            if (force) {
                this.lastForcedRefreshMs = now;
            }
        }
    }

    private String httpGet(String url, ConsoleProperties.Oidc oidc) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(Math.max(1000, oidc.getReadTimeoutMs())))
                .header("Accept", "application/json")
                .GET()
                .build();
        try (HttpClient client = newHttpClient(oidc)) {
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw BusinessException.upstream("OIDC 上游请求失败："
                        + SensitiveValueRedactor.redactUrl(url) + " (HTTP " + resp.statusCode() + ")");
            }
            return resp.body();
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw BusinessException.upstream("OIDC 上游请求被中断");
        } catch (Exception ex) {
            throw BusinessException.upstream("OIDC 上游请求异常："
                    + SensitiveValueRedactor.sanitizeField(ex.getMessage(), 200));
        }
    }

    private static HttpClient newHttpClient(ConsoleProperties.Oidc oidc) {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1000, oidc.getConnectTimeoutMs())))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    static List<String> extractGroupsClaim(Map<String, Object> claims, String claimPath) {
        if (claims == null || !notBlank(claimPath)) {
            return List.of();
        }
        Object current = claims;
        for (String segment : claimPath.trim().split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(segment);
            } else {
                return List.of();
            }
        }
        if (current instanceof Collection<?> col) {
            List<String> out = new ArrayList<>();
            for (Object item : col) {
                if (item != null && !item.toString().isBlank()) {
                    out.add(item.toString().trim());
                }
            }
            return List.copyOf(out);
        }
        if (current instanceof String s && !s.isBlank()) {
            List<String> out = new ArrayList<>();
            for (String token : s.split("[,\\s]+")) {
                if (!token.isBlank()) {
                    out.add(token.trim());
                }
            }
            return List.copyOf(out);
        }
        return List.of();
    }

    private static String extractStringClaim(Map<String, Object> claims, String key) {
        if (claims == null || !notBlank(key)) {
            return null;
        }
        Object val = claims.get(key.trim());
        return val instanceof String s ? s : null;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asString();
    }

    private static String firstNonBlank(String a, String b) {
        return notBlank(a) ? a.trim() : (notBlank(b) ? b.trim() : null);
    }

    private static String normalizeIssuer(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    public static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
