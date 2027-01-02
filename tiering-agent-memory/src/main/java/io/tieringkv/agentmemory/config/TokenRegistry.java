package io.tieringkv.agentmemory.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Bearer Token 注册表与常量时间鉴权器（IB-6 + Fail-Closed 防暗坑细则 #3）：
 * <ul>
 *   <li>同时兼容简化格式 {@code {"t00": "<token>"}}（直接对齐 bench-kit {@code --tokens-file}）
 *       与细粒度扩展格式 {@code {"tokens": [{"token": "...", "tenant": "t00", "agents": ["agent-00"]}]}}；</li>
 *   <li>同一 token 重复映射到相同或不同 tenant 时直接 Fail-Closed 拒绝启动，异常与日志严禁打印明文 token；</li>
 *   <li>鉴权采用全表 {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比对。</li>
 * </ul>
 */
public final class TokenRegistry {

    public static final int MAX_AUTHORIZATION_HEADER_CHARS = 4_096;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final List<Entry> entries;
    private final List<String> sortedTenants;

    private TokenRegistry(List<Entry> entries) {
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("tokens configuration must define at least one bearer token");
        }
        this.entries = List.copyOf(entries);
        TreeSet<String> tenants = new TreeSet<>();
        for (Entry e : entries) {
            tenants.add(e.principal.tenantId());
        }
        this.sortedTenants = List.copyOf(tenants);
    }

    public static TokenRegistry fromFile(Path path) {
        if (path == null) {
            throw new IllegalArgumentException("agent-memory.tokens-file is required when agent-memory.enabled=true");
        }
        if (!Files.exists(path) || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException(
                    "agent-memory.tokens-file does not exist or is not readable: " + path.getFileName());
        }
        String content;
        try {
            content = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            // AM-P2-16: 剥离底层 IOException cause，防止未捕获异常向 stderr 泄露完整磁盘路径
            throw new IllegalArgumentException(
                    "failed to read agent-memory.tokens-file: " + path.getFileName());
        }
        return fromJson(content);
    }

    public static TokenRegistry fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("tokens JSON must not be blank");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (IOException ex) {
            // AM-P2-16: 剥离 Jackson JsonParseException cause，严禁未加引号 token 字面量泄露至 stderr
            throw new IllegalArgumentException("tokens configuration is not valid JSON");
        }
        if (root == null || !root.isObject() || root.isEmpty()) {
            throw new IllegalArgumentException("tokens configuration must be a non-empty JSON object");
        }

        List<Entry> parsed = new ArrayList<>();
        Map<String, String> seenDigestsToTenant = new HashMap<>();

        if (root.size() == 1 && root.has("tokens") && root.get("tokens").isArray()) {
            JsonNode arr = root.get("tokens");
            if (arr.isEmpty()) {
                throw new IllegalArgumentException("tokens array must not be empty");
            }
            for (int i = 0; i < arr.size(); i++) {
                JsonNode item = arr.get(i);
                if (!item.isObject()) {
                    throw new IllegalArgumentException("tokens[" + i + "] must be a JSON object");
                }
                String token = requireToken(item.get("token"), "tokens[" + i + "].token");
                String tenant = requireIdentifier(item.get("tenant"), "tokens[" + i + "].tenant");
                JsonNode agentsNode = item.get("agents");
                TokenPrincipal principal = parseAgents(tenant, agentsNode, i);
                registerUnique(parsed, seenDigestsToTenant, token, principal);
            }
        } else {
            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String tenant = field.getKey();
                validateIdentifier(tenant, "tenant");
                String token = requireToken(field.getValue(), "token for tenant '" + tenant + "'");
                registerUnique(parsed, seenDigestsToTenant, token, TokenPrincipal.allAgents(tenant));
            }
        }
        return new TokenRegistry(parsed);
    }

    public static TokenRegistry ofSingleTenant(String tenantId, String token) {
        validateIdentifier(tenantId, "tenant");
        validateRawToken(token, "token");
        return new TokenRegistry(List.of(
                new Entry(token.getBytes(StandardCharsets.UTF_8), TokenPrincipal.allAgents(tenantId))));
    }

    private static TokenPrincipal parseAgents(String tenant, JsonNode agentsNode, int index) {
        if (agentsNode == null || agentsNode.isNull()) {
            throw new IllegalArgumentException("tokens[" + index + "].agents is required");
        }
        if (!agentsNode.isArray() || agentsNode.isEmpty()) {
            throw new IllegalArgumentException("tokens[" + index + "].agents must be a non-empty array");
        }
        Set<String> allowed = new HashSet<>();
        boolean wildcard = false;
        for (int j = 0; j < agentsNode.size(); j++) {
            JsonNode n = agentsNode.get(j);
            if (!n.isTextual()) {
                throw new IllegalArgumentException("tokens[" + index + "].agents[" + j + "] must be a string");
            }
            String val = n.asText();
            if ("*".equals(val)) {
                wildcard = true;
            } else {
                validateIdentifier(val, "tokens[" + index + "].agents[" + j + "]");
                allowed.add(val);
            }
        }
        return new TokenPrincipal(tenant, allowed, wildcard);
    }

    private static void registerUnique(
            List<Entry> target,
            Map<String, String> seenDigestsToTenant,
            String token,
            TokenPrincipal principal) {
        byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
        String digest = sha256Hex(bytes);
        String existingTenant = seenDigestsToTenant.putIfAbsent(digest, principal.tenantId());
        if (existingTenant != null) {
            // 严禁在异常或日志中暴露明文 token，仅输出摘要前 8 位辅助排障
            throw new IllegalArgumentException(
                    "duplicate bearer token detected (digest=" + digest.substring(0, 8)
                            + "): token must uniquely bind to a single principal");
        }
        target.add(new Entry(bytes, principal));
    }

    private static String requireToken(JsonNode node, String field) {
        if (node == null || !node.isTextual()) {
            throw new IllegalArgumentException(field + " must be a non-empty string");
        }
        String token = node.asText();
        validateRawToken(token, field);
        return token;
    }

    private static void validateRawToken(String token, String field) {
        if (token == null || token.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        for (int i = 0; i < token.length(); i++) {
            if (Character.isWhitespace(token.charAt(i)) || token.charAt(i) < 0x20 || token.charAt(i) == 0x7F) {
                throw new IllegalArgumentException(field + " must not contain whitespace or control characters");
            }
        }
    }

    private static String requireIdentifier(JsonNode node, String field) {
        if (node == null || !node.isTextual()) {
            throw new IllegalArgumentException(field + " must be a non-empty string");
        }
        String val = node.asText();
        validateIdentifier(val, field);
        return val;
    }

    private static void validateIdentifier(String value, String field) {
        if (value == null || value.isEmpty() || value.length() > 128) {
            throw new IllegalArgumentException(field + " must be a non-empty string of at most 128 characters");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException(field + " must not contain control characters");
            }
        }
    }

    /** 解析 {@code Authorization: Bearer <token>} 并执行全表常量时间匹配（限长 ≤ 4 KiB）。 */
    public Optional<TokenPrincipal> authenticate(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.length() > MAX_AUTHORIZATION_HEADER_CHARS) {
            return Optional.empty();
        }
        String trimmed = authorizationHeader.trim();
        int spaceIdx = -1;
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                spaceIdx = i;
                break;
            }
        }
        if (spaceIdx <= 0) {
            return Optional.empty();
        }
        String scheme = trimmed.substring(0, spaceIdx);
        if (!"bearer".equals(scheme.toLowerCase(Locale.ROOT))) {
            return Optional.empty();
        }
        String candidate = trimmed.substring(spaceIdx + 1).trim();
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        byte[] candidateBytes = candidate.getBytes(StandardCharsets.UTF_8);
        TokenPrincipal matched = null;
        for (Entry entry : entries) {
            if (MessageDigest.isEqual(candidateBytes, entry.tokenUtf8)) {
                matched = entry.principal;
            }
        }
        return Optional.ofNullable(matched);
    }

    public int tokenCount() {
        return entries.size();
    }

    public List<String> tenants() {
        return sortedTenants;
    }

    public int tenantCount() {
        return sortedTenants.size();
    }

    /**
     * 将全局索引预算按租户稳定均分（余数依次分配给排序靠前租户），
     * 保证跨全部已配置租户聚合 {@code sum(tenantBudgetBytes) == globalBudgetBytes}。
     */
    public long budgetShareForTenant(String tenantId, long globalBudgetBytes) {
        if (globalBudgetBytes <= 0L) {
            return 0L;
        }
        int count = sortedTenants.size();
        if (count <= 1) {
            return globalBudgetBytes;
        }
        long base = globalBudgetBytes / count;
        long remainder = globalBudgetBytes % count;
        int idx = sortedTenants.indexOf(tenantId);
        if (idx < 0) {
            return base;
        }
        return base + (idx < remainder ? 1L : 0L);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record Entry(byte[] tokenUtf8, TokenPrincipal principal) {
    }
}
