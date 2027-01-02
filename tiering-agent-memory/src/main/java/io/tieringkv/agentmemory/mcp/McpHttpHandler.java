package io.tieringkv.agentmemory.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import io.tieringkv.agentmemory.api.AppendEventResult;
import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.ConsolidateResult;
import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.MemoryStats;
import io.tieringkv.agentmemory.api.MemoryStore;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.SearchHit;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.api.SessionEvent;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenPrincipal;
import io.tieringkv.agentmemory.http.JsonApiCodec;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * MCP Streamable HTTP 无状态 JSON-only 处理器（v7.4.0 MVP-2 · S6 / D5-A + 护栏 3）：
 * <ul>
 *   <li>入口强类型要求已鉴权的非空 {@link TokenPrincipal}，全部租户身份严格源自 {@code principal.tenantId()}；</li>
 *   <li>工具参数出现 {@code tenant_id} 一律 403 拒收；校验 {@code Origin}（403）、{@code Content-Type}（415）、
 *       {@code Accept}（406）与 {@code MCP-Protocol-Version}（400）；</li>
 *   <li>护栏 3：全部响应（含 {@code memory_get}、{@code memory_search}、{@code memory_recent_events}、
 *       {@code memory_consolidate}、{@code tools/list} 与 JSON-RPC 错误包）均经过最终 UTF-8
 *       {@code <= maxSearchResponseBytes (32 KiB)} 字节门禁，绝不超限、绝不 500、绝不接入慢日志。</li>
 * </ul>
 */
public final class McpHttpHandler {

    private static final Set<String> GET_ALLOWED_FIELDS = Set.of(
            "agent_id", "id", "session_id", "touch_ttl_ms", "include_embedding");
    private static final Set<String> DELETE_ALLOWED_FIELDS = Set.of(
            "agent_id", "id", "session_id");
    private static final Set<String> STATS_ALLOWED_FIELDS = Set.of("agent_id");
    private static final Set<String> APPEND_EVENT_ALLOWED_FIELDS = Set.of(
            "agent_id", "session_id", "event", "max_events_per_bucket");
    private static final Set<String> RECENT_EVENTS_ALLOWED_FIELDS = Set.of(
            "agent_id", "session_id", "after_id", "limit");

    public record McpResponse(int httpStatus, byte[] body, String negotiatedProtocolVersion, boolean closeConnection) {
    }

    private final AgentMemoryConfig config;
    private final MemoryStore store;

    public McpHttpHandler(AgentMemoryConfig config, MemoryStore store) {
        this.config = Objects.requireNonNull(config, "config required");
        this.store = Objects.requireNonNull(store, "store required");
    }

    /**
     * 处理已通过 Bearer 鉴权的 {@code POST /mcp} 请求；未携带合法 {@link TokenPrincipal} 无法调用本方法。
     */
    public McpResponse handlePost(
            HttpExchange exchange,
            TokenPrincipal principal,
            byte[] rawBody,
            String requestId) {
        Objects.requireNonNull(exchange, "exchange required");
        Objects.requireNonNull(principal, "principal required");

        Headers headers = exchange.getRequestHeaders();
        validateOrigin(headers);
        validateContentType(headers);
        validateAccept(headers);
        String headerVersion = validateProtocolVersionHeader(headers);

        int maxBytes = config.maxSearchResponseBytes();
        JsonNode root = JsonApiCodec.parseRawJson(rawBody);
        if (root == null) {
            return boundedErrorResponse(400, NullNode.getInstance(), McpProtocol.ERR_PARSE,
                    "request body is not valid JSON", headerVersion, maxBytes);
        }
        if (!root.isObject()) {
            return boundedErrorResponse(400, NullNode.getInstance(), McpProtocol.ERR_INVALID_REQUEST,
                    "JSON-RPC request must be a single JSON object (batch arrays are not supported)",
                    headerVersion, maxBytes);
        }
        ObjectNode req = (ObjectNode) root;
        JsonNode jsonrpcNode = req.get("jsonrpc");
        JsonNode methodNode = req.get("method");
        JsonNode idNode = req.get("id");
        if (jsonrpcNode == null || !McpProtocol.JSONRPC_VERSION.equals(jsonrpcNode.asText())
                || methodNode == null || !methodNode.isTextual()
                || methodNode.asText().isEmpty() || methodNode.asText().length() > 64) {
            return boundedErrorResponse(400, safeId(idNode), McpProtocol.ERR_INVALID_REQUEST,
                    "invalid JSON-RPC 2.0 envelope", headerVersion, maxBytes);
        }
        if (idNode != null && !idNode.isNull() && !idNode.isTextual() && !idNode.isNumber()) {
            return boundedErrorResponse(400, NullNode.getInstance(), McpProtocol.ERR_INVALID_REQUEST,
                    "JSON-RPC id must be string, number, or null", headerVersion, maxBytes);
        }

        String method = methodNode.asText();
        boolean isNotification = (idNode == null);
        if (isNotification && method.startsWith("notifications/")) {
            return new McpResponse(202, new byte[0], headerVersion, false);
        }

        JsonNode replyId = safeId(idNode);
        JsonNode paramsNode = req.get("params");

        return switch (method) {
            case "initialize" -> handleInitialize(replyId, paramsNode, maxBytes);
            case "ping" -> boundedSuccessResponse(replyId, JsonApiCodec.newObject(), headerVersion, maxBytes);
            case "tools/list" -> boundedSuccessResponse(replyId, McpProtocol.toolsListResult(), headerVersion, maxBytes);
            case "tools/call" -> handleToolCall(replyId, paramsNode, principal, headerVersion, maxBytes);
            default -> boundedErrorResponse(200, replyId, McpProtocol.ERR_METHOD_NOT_FOUND,
                    "unknown MCP method", headerVersion, maxBytes);
        };
    }

    private McpResponse handleInitialize(JsonNode id, JsonNode paramsNode, int maxBytes) {
        String requested = null;
        if (paramsNode != null && paramsNode.isObject()) {
            JsonNode pv = paramsNode.get("protocolVersion");
            if (pv != null && pv.isTextual()) {
                requested = pv.asText();
            }
        }
        String negotiated = McpProtocol.negotiateVersion(requested);
        return boundedSuccessResponse(id, McpProtocol.initializeResult(negotiated), negotiated, maxBytes);
    }

    private McpResponse handleToolCall(
            JsonNode id,
            JsonNode paramsNode,
            TokenPrincipal principal,
            String protocolVersion,
            int maxBytes) {
        if (paramsNode == null || !paramsNode.isObject()) {
            return boundedErrorResponse(200, id, McpProtocol.ERR_INVALID_PARAMS,
                    "tools/call params must be a JSON object", protocolVersion, maxBytes);
        }
        ObjectNode params = (ObjectNode) paramsNode;
        if (params.has("tenant_id")) {
            throw new MemoryException(MemoryException.Code.FORBIDDEN,
                    "tenant_id is bound to the bearer token and must not be passed in MCP arguments");
        }
        JsonNode nameNode = params.get("name");
        if (nameNode == null || !nameNode.isTextual() || nameNode.asText().isEmpty()) {
            return boundedErrorResponse(200, id, McpProtocol.ERR_INVALID_PARAMS,
                    "tools/call params.name must be a non-empty string", protocolVersion, maxBytes);
        }
        JsonNode argsNode = params.get("arguments");
        ObjectNode args;
        if (argsNode == null || argsNode.isNull()) {
            args = JsonApiCodec.newObject();
        } else if (argsNode.isObject()) {
            args = (ObjectNode) argsNode;
        } else {
            return boundedErrorResponse(200, id, McpProtocol.ERR_INVALID_PARAMS,
                    "tools/call params.arguments must be a JSON object", protocolVersion, maxBytes);
        }
        // S6 安全红线：工具参数出现 tenant_id（不论是否匹配）一律 403 拒收并计入 1s CAS 鉴权审计
        if (args.has("tenant_id")) {
            throw new MemoryException(MemoryException.Code.FORBIDDEN,
                    "tenant_id is bound to the bearer token and must not be passed in MCP tool arguments");
        }

        String toolName = nameNode.asText();
        try {
            return switch (toolName) {
                case McpProtocol.TOOL_PUT -> callPut(id, args, principal, protocolVersion, maxBytes);
                case McpProtocol.TOOL_GET -> callGet(id, args, principal, protocolVersion, maxBytes);
                case McpProtocol.TOOL_DELETE -> callDelete(id, args, principal, protocolVersion, maxBytes);
                case McpProtocol.TOOL_SEARCH -> callSearch(id, args, principal, protocolVersion, maxBytes);
                case McpProtocol.TOOL_STATS -> callStats(id, args, principal, protocolVersion, maxBytes);
                case McpProtocol.TOOL_CONSOLIDATE -> callConsolidate(id, args, principal, protocolVersion, maxBytes);
                case McpProtocol.TOOL_APPEND_EVENT -> callAppendEvent(id, args, principal, protocolVersion, maxBytes);
                case McpProtocol.TOOL_RECENT_EVENTS -> callRecentEvents(id, args, principal, protocolVersion, maxBytes);
                default -> boundedErrorResponse(200, id, McpProtocol.ERR_METHOD_NOT_FOUND,
                        "unknown MCP tool", protocolVersion, maxBytes);
            };
        } catch (MemoryException ex) {
            // 401/403 认证鉴权失败向上抛由 HttpMemoryServer 返回 HTTP 401/403 并走 1s CAS 限频日志
            if (ex.httpStatus() == 401 || ex.httpStatus() == 403) {
                throw ex;
            }
            return boundedToolErrorResponse(id, ex.errorCode(), ex.getMessage(), protocolVersion, maxBytes);
        } catch (IllegalArgumentException ex) {
            return boundedToolErrorResponse(id, "validation_error", ex.getMessage(), protocolVersion, maxBytes);
        }
    }

    private McpResponse callPut(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        PutMemory put = JsonApiCodec.parsePutMemory(args, principal);
        MemoryRecord stored = store.put(put);
        return boundedToolSuccessResponse(id, JsonApiCodec.recordPutResponse(stored), protoVer, maxBytes);
    }

    private McpResponse callGet(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        JsonApiCodec.rejectUnknownFields(args, GET_ALLOWED_FIELDS, "arguments");
        String agentId = JsonApiCodec.requireAuthorizedAgent(args.get("agent_id"), principal);
        String recordId = JsonApiCodec.optionalNullableRecordId(args.get("id"));
        if (recordId == null) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "id is required");
        }
        String sessionId = JsonApiCodec.optionalNullableString(
                args.get("session_id"), "session_id", MemoryScope.MAX_ID_LENGTH);
        boolean includeEmbedding = JsonApiCodec.parseOptionalBoolean(
                args.get("include_embedding"), "include_embedding", false);
        // 护栏 3：MCP 工具面禁止回传无界原始 embedding 数组（防止绕过 32 KiB 响应硬上限）
        if (includeEmbedding) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "include_embedding=true is not supported over MCP to guarantee bounded <= 32 KiB responses");
        }
        MemoryScope scope = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, sessionId);
        MemoryKey key = new MemoryKey(scope, recordId);
        Optional<MemoryRecord> found;
        JsonNode touchNode = args.get("touch_ttl_ms");
        if (touchNode != null && !touchNode.isNull()) {
            long touchTtl = JsonApiCodec.parseOptionalTtl(touchNode);
            found = store.getAndTouch(key, touchTtl, false);
        } else {
            found = store.get(key, false);
        }
        if (found.isEmpty()) {
            throw new MemoryException(MemoryException.Code.NOT_FOUND, "record not found");
        }
        ObjectNode recObj = JsonApiCodec.recordGetResponse(found.get(), false);
        McpResponse candidate = tryBuildToolSuccessResponse(id, recObj, protoVer, maxBytes);
        if (candidate != null) {
            return candidate;
        }
        // 极端大 text/metadata 超 32 KiB 时结构化截断 text 并标注 text_truncated=true，绝不 500
        String fullText = found.get().text();
        int keepChars = Math.min(fullText.length(), config.snippetMaxChars());
        recObj.put("text", fullText.substring(0, keepChars));
        recObj.put("text_truncated", true);
        McpResponse trimmed = tryBuildToolSuccessResponse(id, recObj, protoVer, maxBytes);
        if (trimmed != null) {
            return trimmed;
        }
        return boundedToolErrorResponse(id, "response_too_large",
                "record payload exceeds MCP 32 KiB response limit", protoVer, maxBytes);
    }

    private McpResponse callDelete(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        JsonApiCodec.rejectUnknownFields(args, DELETE_ALLOWED_FIELDS, "arguments");
        String agentId = JsonApiCodec.requireAuthorizedAgent(args.get("agent_id"), principal);
        String recordId = JsonApiCodec.optionalNullableRecordId(args.get("id"));
        if (recordId == null) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "id is required");
        }
        String sessionId = JsonApiCodec.optionalNullableString(
                args.get("session_id"), "session_id", MemoryScope.MAX_ID_LENGTH);
        MemoryScope scope = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, sessionId);
        boolean deleted = store.delete(new MemoryKey(scope, recordId));
        ObjectNode out = JsonApiCodec.newObject();
        out.put("deleted", deleted ? 1 : 0);
        return boundedToolSuccessResponse(id, out, protoVer, maxBytes);
    }

    private McpResponse callSearch(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        MemoryQuery query = JsonApiCodec.parseSearchQuery(args, principal);
        SearchResult res = store.search(query);
        // 护栏 3：连同完整 JSON-RPC 2.0 + MCP content/structuredContent 外壳一并严格钳制在 <= 32 KiB
        List<SearchHit> retained = new ArrayList<>(res.hits());
        boolean dropped = false;
        while (true) {
            boolean truncated = res.truncated() || dropped;
            ObjectNode payload = buildSearchPayload(retained, truncated, res.degraded(), res.notice());
            McpResponse built = tryBuildToolSuccessResponse(id, payload, protoVer, maxBytes);
            if (built != null) {
                return built;
            }
            if (retained.isEmpty()) {
                return boundedErrorResponse(200, id, McpProtocol.ERR_RESPONSE_LIMIT,
                        "MCP response exceeds 32 KiB limit", protoVer, maxBytes);
            }
            retained.remove(retained.size() - 1);
            dropped = true;
        }
    }

    private McpResponse callStats(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        JsonApiCodec.rejectUnknownFields(args, STATS_ALLOWED_FIELDS, "arguments");
        JsonNode agentNode = args.get("agent_id");
        MemoryStats stats;
        if (agentNode != null && !agentNode.isNull()) {
            String agentId = JsonApiCodec.requireAuthorizedAgent(agentNode, principal);
            MemoryScope ns = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, null);
            stats = store.statsForNamespace(ns);
        } else {
            if (!principal.wildcardAgents()) {
                throw new MemoryException(MemoryException.Code.FORBIDDEN,
                        "agent_id argument is required for agent-scoped tokens");
            }
            stats = store.statsForTenant(principal.tenantId());
        }
        return boundedToolSuccessResponse(id, JsonApiCodec.statsResponse(stats, config.mcpEnabled()), protoVer, maxBytes);
    }

    private McpResponse callConsolidate(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        ConsolidateRequest req = JsonApiCodec.parseConsolidateRequest(args, principal);
        ConsolidateResult res = store.consolidate(req);
        int limit = res.groups().size();
        while (limit >= 0) {
            ObjectNode payload = JsonApiCodec.consolidateResponse(res, limit);
            McpResponse built = tryBuildToolSuccessResponse(id, payload, protoVer, maxBytes);
            if (built != null) {
                return built;
            }
            limit = limit == 0 ? -1 : limit / 2;
        }
        return boundedErrorResponse(200, id, McpProtocol.ERR_RESPONSE_LIMIT,
                "MCP response exceeds 32 KiB limit", protoVer, maxBytes);
    }

    private McpResponse callAppendEvent(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        JsonApiCodec.rejectUnknownFields(args, APPEND_EVENT_ALLOWED_FIELDS, "arguments");
        String agentId = JsonApiCodec.requireAuthorizedAgent(args.get("agent_id"), principal);
        String sessionId = JsonApiCodec.optionalNullableString(
                args.get("session_id"), "session_id", MemoryScope.MAX_ID_LENGTH);
        if (sessionId == null || sessionId.isEmpty()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "session_id is required");
        }
        ObjectNode delegated = args.deepCopy();
        delegated.remove("session_id");
        JsonApiCodec.ParsedEventInput input = JsonApiCodec.parseAppendEvent(delegated, principal);
        MemoryScope scope = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, sessionId);
        AppendEventResult res = store.appendEvent(scope, input.eventJson(), input.maxEventsPerBucket());
        return boundedToolSuccessResponse(id, JsonApiCodec.appendEventResponse(res), protoVer, maxBytes);
    }

    private McpResponse callRecentEvents(
            JsonNode id, ObjectNode args, TokenPrincipal principal, String protoVer, int maxBytes) {
        JsonApiCodec.rejectUnknownFields(args, RECENT_EVENTS_ALLOWED_FIELDS, "arguments");
        String agentId = JsonApiCodec.requireAuthorizedAgent(args.get("agent_id"), principal);
        String sessionId = JsonApiCodec.optionalNullableString(
                args.get("session_id"), "session_id", MemoryScope.MAX_ID_LENGTH);
        if (sessionId == null || sessionId.isEmpty()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "session_id is required");
        }
        String afterId = JsonApiCodec.optionalNullableString(
                args.get("after_id"), "after_id", 64);
        int limit = JsonApiCodec.parseOptionalIntRange(args.get("limit"), "limit",
                MemoryLimits.DEFAULT_RECENT_EVENTS_LIMIT, 1, MemoryLimits.MAX_RECENT_EVENTS_LIMIT);
        MemoryScope scope = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, sessionId);
        SessionEventsPage page = store.recentEvents(scope, afterId, limit);

        List<SessionEvent> retained = new ArrayList<>(page.items());
        boolean truncated = page.truncated();
        while (true) {
            String cursor = retained.isEmpty()
                    ? (page.items().isEmpty() ? page.cursor() : null)
                    : retained.get(retained.size() - 1).eventId();
            ObjectNode payload = JsonApiCodec.sessionEventsResponse(
                    new SessionEventsPage(retained, cursor, truncated));
            McpResponse built = tryBuildToolSuccessResponse(id, payload, protoVer, maxBytes);
            if (built != null) {
                return built;
            }
            if (retained.isEmpty()) {
                return boundedErrorResponse(200, id, McpProtocol.ERR_RESPONSE_LIMIT,
                        "MCP response exceeds 32 KiB limit", protoVer, maxBytes);
            }
            retained.remove(retained.size() - 1);
            truncated = true;
        }
    }

    // ---------- 传输与安全头校验 ----------

    private void validateOrigin(Headers headers) {
        String origin = headers == null ? null : headers.getFirst("Origin");
        if (origin == null || origin.isBlank()) {
            return;
        }
        String trimmed = origin.trim();
        if (config.mcpAllowedOrigins().contains(trimmed)) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new MemoryException(MemoryException.Code.FORBIDDEN, "origin not allowed");
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || host == null || host.isBlank()
                || !AgentMemoryConfig.isStrictlyLoopbackHost(host)) {
            throw new MemoryException(MemoryException.Code.FORBIDDEN, "origin not allowed");
        }
    }

    private static void validateContentType(Headers headers) {
        String ct = headers == null ? null : headers.getFirst("Content-Type");
        if (ct == null || ct.isBlank()) {
            throw new MemoryException(MemoryException.Code.UNSUPPORTED_MEDIA_TYPE,
                    "Content-Type must be application/json");
        }
        int semi = ct.indexOf(';');
        String mediaType = (semi >= 0 ? ct.substring(0, semi) : ct).trim().toLowerCase(Locale.ROOT);
        if (!"application/json".equals(mediaType)) {
            throw new MemoryException(MemoryException.Code.UNSUPPORTED_MEDIA_TYPE,
                    "Content-Type must be application/json");
        }
    }

    private static void validateAccept(Headers headers) {
        List<String> accepts = headers == null ? null : headers.get("Accept");
        if (accepts == null || accepts.isEmpty()) {
            return;
        }
        boolean anySpecified = false;
        for (String raw : accepts) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            anySpecified = true;
            for (String part : raw.split(",")) {
                int semi = part.indexOf(';');
                String media = (semi >= 0 ? part.substring(0, semi) : part).trim().toLowerCase(Locale.ROOT);
                if ("application/json".equals(media) || "application/*".equals(media) || "*/*".equals(media)) {
                    return;
                }
            }
        }
        if (anySpecified) {
            throw new MemoryException(MemoryException.Code.NOT_ACCEPTABLE,
                    "Accept header must include application/json (SSE streaming is not enabled)");
        }
    }

    private static String validateProtocolVersionHeader(Headers headers) {
        String raw = headers == null ? null : headers.getFirst(McpProtocol.HEADER_PROTOCOL_VERSION);
        if (raw == null || raw.isBlank()) {
            return McpProtocol.PROTOCOL_VERSION_PRIMARY;
        }
        String trimmed = raw.trim();
        if (!McpProtocol.SUPPORTED_PROTOCOL_VERSIONS.contains(trimmed)) {
            throw new MemoryException(MemoryException.Code.BAD_REQUEST,
                    "unsupported MCP-Protocol-Version header");
        }
        return trimmed;
    }

    // ---------- 统一 ≤ 32 KiB 最终字节门禁（护栏 3） ----------

    private static ObjectNode buildSearchPayload(
            List<SearchHit> hits, boolean truncated, boolean degraded, String baseNotice) {
        ObjectNode out = JsonApiCodec.newObject();
        ArrayNode arr = out.putArray("items");
        for (SearchHit hit : hits) {
            ObjectNode item = arr.addObject();
            item.put("id", hit.id());
            item.put("score", hit.score());
            item.put("similarity", hit.similarity());
            item.put("kind", hit.kind().apiName());
            item.put("text", hit.text());
            item.put("text_truncated", hit.textTruncated());
            ObjectNode meta = item.putObject("metadata");
            hit.metadata().forEach(meta::put);
            item.put("importance", hit.importance());
            item.put("created_at", JsonApiCodec.formatUtcMs(hit.createdAtMillis()));
            item.put("updated_at", JsonApiCodec.formatUtcMs(hit.updatedAtMillis()));
        }
        out.put("truncated", truncated);
        out.put("degraded", degraded);
        if (degraded && truncated) {
            out.put("notice", "index budget exceeded; search results truncated");
        } else if (degraded) {
            out.put("notice", baseNotice != null ? baseNotice : "index budget exceeded; streaming exact fallback");
        } else if (truncated) {
            out.put("notice", "search results truncated");
        } else if (baseNotice != null) {
            out.put("notice", baseNotice);
        }
        return out;
    }

    private static McpResponse tryBuildToolSuccessResponse(
            JsonNode id, ObjectNode structured, String protoVer, int maxBytes) {
        ObjectNode result = JsonApiCodec.newObject();
        ArrayNode content = result.putArray("content");
        ObjectNode textPart = content.addObject();
        textPart.put("type", "text");
        textPart.put("text", JsonApiCodec.toJsonString(structured));
        result.set("structuredContent", structured);
        result.put("isError", false);

        ObjectNode env = jsonRpcResultEnvelope(id, result);
        byte[] bytes = JsonApiCodec.toJsonBytes(env);
        if (bytes.length <= maxBytes) {
            return new McpResponse(200, bytes, protoVer, false);
        }
        return null;
    }

    private static McpResponse boundedToolSuccessResponse(
            JsonNode id, ObjectNode structured, String protoVer, int maxBytes) {
        McpResponse resp = tryBuildToolSuccessResponse(id, structured, protoVer, maxBytes);
        if (resp != null) {
            return resp;
        }
        return boundedErrorResponse(200, id, McpProtocol.ERR_RESPONSE_LIMIT,
                "MCP response exceeds 32 KiB limit", protoVer, maxBytes);
    }

    private static McpResponse boundedToolErrorResponse(
            JsonNode id, String code, String message, String protoVer, int maxBytes) {
        String safeMsg = truncateMessage(message, 256);
        ObjectNode errPayload = JsonApiCodec.newObject();
        errPayload.put("code", code == null ? "error" : code);
        errPayload.put("message", safeMsg);

        ObjectNode result = JsonApiCodec.newObject();
        ArrayNode content = result.putArray("content");
        ObjectNode textPart = content.addObject();
        textPart.put("type", "text");
        textPart.put("text", JsonApiCodec.toJsonString(errPayload));
        result.put("isError", true);

        ObjectNode env = jsonRpcResultEnvelope(id, result);
        byte[] bytes = JsonApiCodec.toJsonBytes(env);
        if (bytes.length <= maxBytes) {
            return new McpResponse(200, bytes, protoVer, false);
        }
        return boundedErrorResponse(200, id, McpProtocol.ERR_RESPONSE_LIMIT,
                "MCP error response exceeds limit", protoVer, maxBytes);
    }

    private static McpResponse boundedSuccessResponse(
            JsonNode id, ObjectNode result, String protoVer, int maxBytes) {
        ObjectNode env = jsonRpcResultEnvelope(id, result);
        byte[] bytes = JsonApiCodec.toJsonBytes(env);
        if (bytes.length <= maxBytes) {
            return new McpResponse(200, bytes, protoVer, false);
        }
        return boundedErrorResponse(200, id, McpProtocol.ERR_RESPONSE_LIMIT,
                "MCP response exceeds 32 KiB limit", protoVer, maxBytes);
    }

    private static McpResponse boundedErrorResponse(
            int httpStatus, JsonNode id, int rpcCode, String message, String protoVer, int maxBytes) {
        ObjectNode env = JsonApiCodec.newObject();
        env.put("jsonrpc", McpProtocol.JSONRPC_VERSION);
        env.set("id", safeId(id));
        ObjectNode err = env.putObject("error");
        err.put("code", rpcCode);
        err.put("message", truncateMessage(message, 256));
        byte[] bytes = JsonApiCodec.toJsonBytes(env);
        if (bytes.length <= maxBytes) {
            return new McpResponse(httpStatus, bytes, protoVer, false);
        }
        ObjectNode minimal = JsonApiCodec.newObject();
        minimal.put("jsonrpc", McpProtocol.JSONRPC_VERSION);
        minimal.set("id", NullNode.getInstance());
        ObjectNode minErr = minimal.putObject("error");
        minErr.put("code", McpProtocol.ERR_RESPONSE_LIMIT);
        minErr.put("message", "response exceeds limit");
        return new McpResponse(httpStatus, JsonApiCodec.toJsonBytes(minimal), protoVer, false);
    }

    private static ObjectNode jsonRpcResultEnvelope(JsonNode id, ObjectNode result) {
        ObjectNode env = JsonApiCodec.newObject();
        env.put("jsonrpc", McpProtocol.JSONRPC_VERSION);
        env.set("id", safeId(id));
        env.set("result", result);
        return env;
    }

    private static JsonNode safeId(JsonNode id) {
        if (id == null || id.isNull()) {
            return NullNode.getInstance();
        }
        if (id.isTextual() && id.asText().length() > 128) {
            return NullNode.getInstance();
        }
        return id;
    }

    private static String truncateMessage(String msg, int maxLen) {
        if (msg == null || msg.isBlank()) {
            return "request failed";
        }
        return msg.length() <= maxLen ? msg : msg.substring(0, maxLen);
    }
}
