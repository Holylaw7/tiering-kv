package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.tieringkv.agentmemory.api.AppendEventResult;
import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.ConsolidateResult;
import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.MemoryStats;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.ScoringWeights;
import io.tieringkv.agentmemory.api.SearchHit;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.api.SessionEvent;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenPrincipal;
import io.tieringkv.agentmemory.index.IndexBudgetManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * HTTP/JSON 契约请求校验与响应序列化器（严格对齐 proposal §2.4 与 bench-kit）。
 */
public final class JsonApiCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter ISO_UTC_MS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);

    public static final String API_VERSION = "1.1";
    public static final int STATS_SCHEMA_VERSION = 2;

    private static final Set<String> RECORD_ALLOWED_FIELDS = Set.of(
            "tenant_id", "agent_id", "session_id", "id", "kind", "text",
            "embedding", "metadata", "importance", "ttl_ms", "idempotency_key",
            "slot_key", "supersedes_id");
    private static final Set<String> BATCH_ALLOWED_FIELDS = Set.of(
            "tenant_id", "records", "atomic");
    private static final Set<String> SEARCH_ALLOWED_FIELDS = Set.of(
            "tenant_id", "agent_id", "session_id", "query_embedding", "query_text",
            "top_k", "kinds", "filters", "metadata_equals", "required_tags",
            "min_importance", "since_ms", "include_cold", "scoring",
            "slot_key", "include_superseded", "explain", "max_context_bytes");
    private static final Set<String> FILTER_ALLOWED_FIELDS = Set.of("session_id");
    private static final Set<String> SCORING_ALLOWED_FIELDS = Set.of(
            "sim_weight", "importance_weight", "recency_weight", "half_life_ms");
    private static final Set<String> EVENT_ALLOWED_FIELDS = Set.of(
            "tenant_id", "agent_id", "event", "max_events_per_bucket");
    private static final Set<String> CONSOLIDATE_ALLOWED_FIELDS = Set.of(
            "tenant_id", "agent_id", "session_id", "kinds", "dry_run", "max_groups");

    private static final int MAX_UNKNOWN_SHOWN = 8;

    private JsonApiCodec() {
    }

    public static ObjectNode parseJsonObject(byte[] raw) {
        if (raw == null || raw.length == 0) {
            throw new MemoryException(MemoryException.Code.INVALID_JSON,
                    "request body must be a JSON object");
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        if (text.isBlank()) {
            throw new MemoryException(MemoryException.Code.INVALID_JSON,
                    "request body must be a JSON object");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(text);
        } catch (IOException ex) {
            throw new MemoryException(MemoryException.Code.INVALID_JSON,
                    "request body is not valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw new MemoryException(MemoryException.Code.BAD_REQUEST,
                    "request body must be a JSON object");
        }
        return (ObjectNode) node;
    }

    public static PutMemory parsePutMemory(ObjectNode body, TokenPrincipal principal) {
        checkTenantNotOverridden(body, principal.tenantId());
        rejectUnknownFields(body, RECORD_ALLOWED_FIELDS, "request body");

        String agentId = requireAuthorizedAgent(body.get("agent_id"), principal);
        String sessionId = optionalNullableString(body.get("session_id"), "session_id", MemoryScope.MAX_ID_LENGTH);
        String recordId = optionalNullableRecordId(body.get("id"));
        MemoryKind kind = parseRequiredKind(body.get("kind"));
        String text = requireText(body.get("text"));
        float[] embedding = parseOptionalEmbedding(body.get("embedding"), "embedding");
        Map<String, String> metadata = parseOptionalMetadata(body.get("metadata"));
        double importance = parseOptionalImportance(body.get("importance"), "importance", 0.0);
        long ttlMillis = parseOptionalTtl(body.get("ttl_ms"));
        String idemKey = optionalNullableString(
                body.get("idempotency_key"), "idempotency_key", MemoryLimits.MAX_IDEMPOTENCY_KEY_CHARS);
        String slotKey = optionalNullableSlotKey(body.get("slot_key"));
        String supersedesId = optionalNullableSupersedesId(body.get("supersedes_id"));

        MemoryScope scope = createValidatedScope(principal.tenantId(), agentId, sessionId);
        return new PutMemory(
                scope, recordId, kind, text, embedding, metadata,
                importance, ttlMillis, idemKey, slotKey, supersedesId);
    }

    public static List<JsonNode> parseBatchItems(ObjectNode body, TokenPrincipal principal) {
        checkTenantNotOverridden(body, principal.tenantId());
        rejectUnknownFields(body, BATCH_ALLOWED_FIELDS, "request body");

        JsonNode recordsNode = body.get("records");
        if (recordsNode == null || !recordsNode.isArray()
                || recordsNode.isEmpty() || recordsNode.size() > MemoryLimits.MAX_BATCH_RECORDS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "records must be an array of 1 to " + MemoryLimits.MAX_BATCH_RECORDS + " items");
        }
        JsonNode atomicNode = body.get("atomic");
        if (atomicNode != null && !atomicNode.isNull()) {
            if (!atomicNode.isBoolean() || atomicNode.asBoolean()) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "atomic batches are not supported");
            }
        }
        List<JsonNode> items = new ArrayList<>(recordsNode.size());
        for (JsonNode n : recordsNode) {
            items.add(n);
        }
        return items;
    }

    public static MemoryQuery parseSearchQuery(ObjectNode body, TokenPrincipal principal) {
        checkTenantNotOverridden(body, principal.tenantId());
        rejectUnknownFields(body, SEARCH_ALLOWED_FIELDS, "request body");

        JsonNode queryText = body.get("query_text");
        if (queryText != null && !queryText.isNull()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "query_text is not supported; pass query_embedding");
        }
        String agentId = requireAuthorizedAgent(body.get("agent_id"), principal);
        JsonNode qEmbNode = body.get("query_embedding");
        if (qEmbNode == null || qEmbNode.isNull()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "query_embedding is required");
        }
        float[] queryEmbedding = parseRequiredEmbedding(qEmbNode, "query_embedding");
        int topK = parseOptionalIntRange(body.get("top_k"), "top_k",
                MemoryLimits.DEFAULT_TOP_K, 1, MemoryLimits.MAX_TOP_K);
        Set<MemoryKind> kinds = parseOptionalKinds(body.get("kinds"));
        Set<String> requiredTags = parseOptionalStringSet(body.get("required_tags"), "required_tags");
        Double minImp = body.has("min_importance") && !body.get("min_importance").isNull()
                ? parseOptionalImportance(body.get("min_importance"), "min_importance", 0.0) : null;
        Long sinceMs = parseOptionalLong(body.get("since_ms"), "since_ms");
        boolean includeCold = parseOptionalBoolean(body.get("include_cold"), "include_cold", true);
        Map<String, String> metadataEquals = parseOptionalMetadata(body.get("metadata_equals"));
        ScoringWeights weights = parseOptionalScoring(body.get("scoring"));
        String slotKey = optionalNullableSlotKey(body.get("slot_key"));
        boolean includeSuperseded = parseOptionalBoolean(body.get("include_superseded"), "include_superseded", false);
        boolean explain = parseOptionalBoolean(body.get("explain"), "explain", false);
        Integer maxContextBytes = parseOptionalMaxContextBytes(body.get("max_context_bytes"));

        String topSession = optionalNullableString(body.get("session_id"), "session_id", MemoryScope.MAX_ID_LENGTH);
        String filterSession = null;
        JsonNode filtersNode = body.get("filters");
        if (filtersNode != null && !filtersNode.isNull()) {
            if (!filtersNode.isObject()) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "filters must be a JSON object");
            }
            ObjectNode filtersObj = (ObjectNode) filtersNode;
            rejectUnknownFields(filtersObj, FILTER_ALLOWED_FIELDS, "filters");
            filterSession = optionalNullableString(
                    filtersObj.get("session_id"), "filters.session_id", MemoryScope.MAX_ID_LENGTH);
        }
        if (topSession != null && filterSession != null && !topSession.equals(filterSession)) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "session_id and filters.session_id must be equal when both are provided");
        }
        String effectiveSession = topSession != null ? topSession : filterSession;
        MemoryScope scope = createValidatedScope(principal.tenantId(), agentId, effectiveSession);
        return new MemoryQuery(
                scope, queryEmbedding, topK, kinds, metadataEquals,
                requiredTags, minImp, sinceMs, includeCold, weights,
                slotKey, includeSuperseded, explain, maxContextBytes);
    }

    public record ParsedEventInput(String agentId, String eventJson, Integer maxEventsPerBucket) {
    }

    public static ParsedEventInput parseAppendEvent(ObjectNode body, TokenPrincipal principal) {
        checkTenantNotOverridden(body, principal.tenantId());
        rejectUnknownFields(body, EVENT_ALLOWED_FIELDS, "request body");

        String agentId = requireAuthorizedAgent(body.get("agent_id"), principal);
        JsonNode eventNode = body.get("event");
        if (eventNode == null || eventNode.isNull()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "event is required");
        }
        String eventJson;
        if (eventNode.isTextual()) {
            eventJson = eventNode.asText();
        } else {
            try {
                eventJson = MAPPER.writeValueAsString(eventNode);
            } catch (JsonProcessingException ex) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "event is not serializable JSON");
            }
        }
        Integer maxEvents = null;
        JsonNode maxNode = body.get("max_events_per_bucket");
        if (maxNode != null && !maxNode.isNull()) {
            maxEvents = parseStrictInt(maxNode, "max_events_per_bucket");
        }
        return new ParsedEventInput(agentId, eventJson, maxEvents);
    }

    public static ConsolidateRequest parseConsolidateRequest(ObjectNode body, TokenPrincipal principal) {
        checkTenantNotOverridden(body, principal.tenantId());
        rejectUnknownFields(body, CONSOLIDATE_ALLOWED_FIELDS, "request body");

        String agentId = requireAuthorizedAgent(body.get("agent_id"), principal);
        String sessionId = optionalNullableString(body.get("session_id"), "session_id", MemoryScope.MAX_ID_LENGTH);
        Set<MemoryKind> kinds = parseOptionalKinds(body.get("kinds"));
        boolean dryRun = parseOptionalBoolean(body.get("dry_run"), "dry_run", false);
        int maxGroups = parseOptionalIntRange(body.get("max_groups"), "max_groups",
                ConsolidateRequest.DEFAULT_MAX_GROUPS,
                ConsolidateRequest.MIN_MAX_GROUPS,
                ConsolidateRequest.MAX_MAX_GROUPS);
        MemoryScope scope = createValidatedScope(principal.tenantId(), agentId, sessionId);
        return new ConsolidateRequest(scope, kinds, dryRun, maxGroups);
    }

    // ---------- 响应序列化 ----------

    public static ObjectNode featuresObject(boolean mcpEnabled) {
        ObjectNode f = MAPPER.createObjectNode();
        f.put("hnsw_sq8", true);
        f.put("segmented_budget", true);
        f.put("consolidate", true);
        f.put("mcp_http", mcpEnabled);
        f.put("ext_tlv_roundtrip", true);
        // E4（v7.4.1 PR-1 已完整落地语义）
        f.put("slot_evolution", true);
        f.put("explain", true);
        f.put("max_context_bytes", true);
        return f;
    }

    public static ObjectNode consolidateResponse(ConsolidateResult res, int maxGroupsShown) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("dry_run", res.dryRun());
        out.put("scanned_records", res.scannedRecords());
        out.put("duplicate_groups", res.duplicateGroups());
        out.put("merged_records", res.mergedRecords());
        out.put("deleted_records", res.deletedRecords());
        out.put("namespace_generation", res.namespaceGeneration());
        ArrayNode groupsArr = out.putArray("groups");
        int limit = Math.min(res.groups().size(), Math.max(0, maxGroupsShown));
        for (int i = 0; i < limit; i++) {
            ConsolidateResult.MergedGroup g = res.groups().get(i);
            ObjectNode item = groupsArr.addObject();
            item.put("winner_id", g.winnerId());
            ArrayNode losers = item.putArray("loser_ids");
            for (String lid : g.loserIds()) {
                losers.add(lid);
            }
            item.put("kind", g.kind().apiName());
            if (g.sessionId() == null) {
                item.putNull("session_id");
            } else {
                item.put("session_id", g.sessionId());
            }
            item.put("winner_version", g.winnerVersion());
            item.put("merged_importance", g.mergedImportance());
        }
        out.put("truncated", limit < res.groups().size());
        return out;
    }

    public static byte[] encodeConsolidateResponseBounded(ConsolidateResult res, int maxResponseBytes) {
        int limit = res.groups().size();
        while (limit >= 0) {
            byte[] encoded = toJsonBytes(consolidateResponse(res, limit));
            if (encoded.length <= maxResponseBytes) {
                return encoded;
            }
            limit = limit == 0 ? -1 : limit / 2;
        }
        throw new MemoryException(MemoryException.Code.INTERNAL_ERROR, "internal server error");
    }

    public static ObjectNode recordPutResponse(MemoryRecord rec) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("id", rec.id());
        out.put("version", rec.version());
        out.put("created_at", formatUtcMs(rec.createdAtMillis()));
        if (rec.expiresAtMillis() == MemoryRecord.NO_EXPIRY) {
            out.putNull("expires_at");
        } else {
            out.put("expires_at", formatUtcMs(rec.expiresAtMillis()));
        }
        if (rec.slotKey() != null) {
            out.put("slot_key", rec.slotKey());
        }
        if (rec.supersedesId() != null) {
            out.put("supersedes_id", rec.supersedesId());
        }
        return out;
    }

    public static ObjectNode recordGetResponse(MemoryRecord rec, boolean includeEmbedding) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("id", rec.id());
        out.put("version", rec.version());
        out.put("agent_id", rec.scope().agentId());
        if (rec.scope().sessionId() == null) {
            out.putNull("session_id");
        } else {
            out.put("session_id", rec.scope().sessionId());
        }
        out.put("kind", rec.kind().apiName());
        out.put("text", rec.text());
        ObjectNode meta = out.putObject("metadata");
        for (Map.Entry<String, String> e : rec.metadata().entrySet()) {
            meta.put(e.getKey(), e.getValue());
        }
        out.put("importance", rec.importance());
        out.put("created_at", formatUtcMs(rec.createdAtMillis()));
        out.put("updated_at", formatUtcMs(rec.updatedAtMillis()));
        if (rec.expiresAtMillis() == MemoryRecord.NO_EXPIRY) {
            out.putNull("expires_at");
        } else {
            out.put("expires_at", formatUtcMs(rec.expiresAtMillis()));
        }
        if (rec.slotKey() != null) {
            out.put("slot_key", rec.slotKey());
        }
        if (rec.supersedesId() != null) {
            out.put("supersedes_id", rec.supersedesId());
        }
        if (rec.isSuperseded()) {
            out.put("superseded", true);
            out.put("superseded_by", rec.supersededById());
        }
        if (includeEmbedding) {
            float[] emb = rec.embeddingCopy();
            if (emb == null) {
                out.putNull("embedding");
            } else {
                ArrayNode arr = out.putArray("embedding");
                for (float v : emb) {
                    arr.add(v);
                }
            }
        }
        return out;
    }

    /** 经过 {@code max_context_bytes} 预裁切的搜索命中条目（供 REST 与 MCP 共享编码与 <= 32 KiB 门禁）。 */
    public record PreparedSearchItem(
            SearchHit hit,
            String text,
            boolean textTruncated,
            int textUtf8Bytes) {

        public PreparedSearchItem withTrimmedText(String trimmedText) {
            int bytes = trimmedText.getBytes(StandardCharsets.UTF_8).length;
            return new PreparedSearchItem(hit, trimmedText, true, bytes);
        }
    }

    /** 经 {@code max_context_bytes} 处理后的结果集视图。 */
    public record PreparedSearchResult(
            List<PreparedSearchItem> items,
            boolean includeContextMeta,
            boolean contextTruncatedByBudget,
            boolean anyTextTruncated) {
    }

    /**
     * 按 UTF-8 码点安全口径应用 {@code max_context_bytes}（取 {@code min(max_context_bytes, maxResponseBytes)}），
     * 供 REST 与 MCP 统一调用，绝不劈裂多字节 UTF-8 字符或 UTF-16 代理对。
     */
    public static PreparedSearchResult prepareSearchItems(
            SearchResult result, int maxResponseBytes, Integer maxContextBytes) {
        boolean hasBudget = maxContextBytes != null;
        int effectiveContextCap = hasBudget ? Math.min(maxContextBytes, maxResponseBytes) : Integer.MAX_VALUE;
        List<PreparedSearchItem> prepared = new ArrayList<>(result.hits().size());
        boolean anyTextTruncated = result.truncated();
        boolean contextTruncated = false;
        int usedContextBytes = 0;

        for (int i = 0; i < result.hits().size(); i++) {
            SearchHit hit = result.hits().get(i);
            String text = hit.text();
            boolean textTrunc = hit.textTruncated();
            int textBytes = text.getBytes(StandardCharsets.UTF_8).length;

            if (!hasBudget) {
                if (textTrunc) {
                    anyTextTruncated = true;
                }
                prepared.add(new PreparedSearchItem(hit, text, textTrunc, textBytes));
                continue;
            }

            if (usedContextBytes + textBytes <= effectiveContextCap) {
                if (textTrunc) {
                    anyTextTruncated = true;
                }
                prepared.add(new PreparedSearchItem(hit, text, textTrunc, textBytes));
                usedContextBytes += textBytes;
            } else {
                int remaining = effectiveContextCap - usedContextBytes;
                String trimmed = truncateUtf8Safe(text, remaining);
                int trimmedBytes = trimmed.getBytes(StandardCharsets.UTF_8).length;
                contextTruncated = true;
                anyTextTruncated = true;
                if (trimmedBytes > 0) {
                    prepared.add(new PreparedSearchItem(hit, trimmed, true, trimmedBytes));
                    usedContextBytes += trimmedBytes;
                }
                break;
            }
        }
        return new PreparedSearchResult(prepared, hasBudget, contextTruncated, anyTextTruncated);
    }

    /** 构造 REST 与 MCP 共享的标准搜索 JSON 载荷（含可选 {@code explain}、slot 演化与 context 预算元信息）。 */
    public static ObjectNode buildSearchEnvelope(
            List<PreparedSearchItem> items,
            SearchResult result,
            boolean includeContextMeta,
            boolean contextTruncatedByBudget,
            boolean anyTextTruncated,
            boolean droppedForSize) {
        boolean truncated = anyTextTruncated || contextTruncatedByBudget || droppedForSize;
        ObjectNode envelope = MAPPER.createObjectNode();
        ArrayNode arr = envelope.putArray("items");
        int usedContextBytes = 0;
        for (PreparedSearchItem pi : items) {
            SearchHit hit = pi.hit();
            usedContextBytes += pi.textUtf8Bytes();
            ObjectNode item = arr.addObject();
            item.put("id", hit.id());
            item.put("score", hit.score());
            item.put("similarity", hit.similarity());
            item.put("kind", hit.kind().apiName());
            item.put("text", pi.text());
            item.put("text_truncated", pi.textTruncated());
            ObjectNode meta = item.putObject("metadata");
            for (Map.Entry<String, String> e : hit.metadata().entrySet()) {
                meta.put(e.getKey(), e.getValue());
            }
            item.put("importance", hit.importance());
            item.put("created_at", formatUtcMs(hit.createdAtMillis()));
            item.put("updated_at", formatUtcMs(hit.updatedAtMillis()));
            if (hit.slotKey() != null) {
                item.put("slot_key", hit.slotKey());
            }
            if (hit.supersedesId() != null) {
                item.put("supersedes_id", hit.supersedesId());
            }
            if (hit.superseded()) {
                item.put("superseded", true);
            }
            SearchHit.Explain exp = hit.explain();
            if (exp != null) {
                ObjectNode expNode = item.putObject("explain");
                expNode.put("similarity", exp.similarity());
                expNode.put("similarity_term", exp.similarityTerm());
                expNode.put("importance_term", exp.importanceTerm());
                expNode.put("recency_term", exp.recencyTerm());
                expNode.put("total_score", exp.totalScore());
                expNode.put("source", exp.source());
            }
        }
        envelope.put("truncated", truncated);
        envelope.put("degraded", result.degraded());
        if (includeContextMeta) {
            envelope.put("context_bytes", usedContextBytes);
            envelope.put("context_truncated", contextTruncatedByBudget || droppedForSize);
        }
        String notice = buildNotice(result.degraded(), truncated, result.notice());
        if (notice != null) {
            envelope.put("notice", notice);
        }
        return envelope;
    }

    /** 按 UTF-8 字节上限安全截断字符串，绝不切碎多字节码点或 UTF-16 代理对。 */
    public static String truncateUtf8Safe(String text, int maxUtf8Bytes) {
        if (text == null || text.isEmpty() || maxUtf8Bytes <= 0) {
            return "";
        }
        int used = 0;
        int i = 0;
        int len = text.length();
        while (i < len) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            int utf8Len;
            if (cp <= 0x7F || (cp >= 0xD800 && cp <= 0xDFFF)) {
                utf8Len = 1;
            } else if (cp <= 0x7FF) {
                utf8Len = 2;
            } else if (cp <= 0xFFFF) {
                utf8Len = 3;
            } else {
                utf8Len = 4;
            }
            if (used + utf8Len > maxUtf8Bytes) {
                break;
            }
            used += utf8Len;
            i += charCount;
        }
        return i == len ? text : text.substring(0, i);
    }

    /** 向后兼容 2 参搜索编码（不施加额外 {@code max_context_bytes}，严格钳制 <= {@code maxResponseBytes}）。 */
    public static byte[] encodeSearchResponseBounded(SearchResult result, int maxResponseBytes) {
        return encodeSearchResponseBounded(result, maxResponseBytes, null);
    }

    /** 构造搜索响应并在同一循环内严格执行 {@code max_context_bytes} 与 <= {@code maxResponseBytes}（≤ 32 KiB）硬顶。 */
    public static byte[] encodeSearchResponseBounded(
            SearchResult result, int maxResponseBytes, Integer maxContextBytes) {
        PreparedSearchResult prep = prepareSearchItems(result, maxResponseBytes, maxContextBytes);
        List<PreparedSearchItem> items = new ArrayList<>(prep.items());
        boolean dropped = false;
        boolean contextTrunc = prep.contextTruncatedByBudget();
        boolean anyTextTrunc = prep.anyTextTruncated();
        while (true) {
            ObjectNode envelope = buildSearchEnvelope(
                    items, result, prep.includeContextMeta(), contextTrunc, anyTextTrunc, dropped);
            byte[] bytes = toJsonBytes(envelope);
            if (bytes.length <= maxResponseBytes) {
                return bytes;
            }
            if (items.isEmpty()) {
                throw new MemoryException(MemoryException.Code.INTERNAL_ERROR, "internal server error");
            }
            items.remove(items.size() - 1);
            dropped = true;
        }
    }

    public static ObjectNode statsResponse(MemoryStats stats) {
        return statsResponse(stats, true);
    }

    public static ObjectNode statsResponse(MemoryStats stats, boolean mcpEnabled) {
        ObjectNode out = MAPPER.createObjectNode();
        // 严格保留既有 5 个顶层字段名与语义（向后 100% 兼容）
        out.put("records", stats.records());
        out.put("index_resident_bytes", stats.indexResidentBytes());
        out.put("index_budget_bytes", stats.indexBudgetBytes());
        out.put("namespaces", stats.namespaces());
        out.put("degraded", stats.degraded());
        // E2/E3 additive 观测扩展（仅真实可计算指标）
        MemoryStats.Details d = stats.details();
        if (d != null) {
            out.put("schema_version", STATS_SCHEMA_VERSION);
            out.put("as_of", formatUtcMs(d.asOfMillis()));
            out.put("scope", d.scope());
            out.put("index_mode", d.indexMode());
            out.put("index_scan_state", d.indexScanState());
            out.set("features", featuresObject(mcpEnabled));

            IndexBudgetManager.Snapshot b = d.budget();
            if (b != null) {
                ObjectNode budgetObj = out.putObject("budget");
                budgetObj.put("global_budget_bytes", b.globalBudgetBytes());
                budgetObj.put("global_accounted_bytes", b.globalAccountedBytes());
                budgetObj.put("peak_accounted_bytes", b.peakAccountedBytes());
                budgetObj.put("tenant_quota_bytes", b.tenantQuotaBytes());
                budgetObj.put("tenant_accounted_bytes", b.tenantAccountedBytes());
                budgetObj.put("enforce_tenant_quota", b.enforceTenantQuota());
                ObjectNode byCat = budgetObj.putObject("by_category");
                for (IndexBudgetManager.BudgetCategory cat : IndexBudgetManager.BudgetCategory.values()) {
                    byCat.put(cat.apiName(), b.byCategory().getOrDefault(cat, 0L));
                }

                ObjectNode evictionObj = out.putObject("eviction");
                evictionObj.put("evictions_total", b.evictionsTotal());
                evictionObj.put("budget_rejections_total", b.budgetRejectionsTotal());
                evictionObj.put("pinned_deferrals_total", b.pinnedDeferralsTotal());
                evictionObj.put("streaming_fallbacks_total", d.streamingFallbacksTotal());
            }

            ObjectNode segObj = out.putObject("segments");
            segObj.put("loaded_namespaces", d.loadedNamespaces());
            segObj.put("tracked_namespaces", d.trackedNamespaces());
            segObj.put("resident_segments", d.residentSegments());
            segObj.put("cold_evicted_namespaces", d.coldEvictedNamespaces());
            segObj.put("tombstone_entries", d.tombstoneEntries());

            ObjectNode consObj = out.putObject("consolidate");
            consObj.put("supported", true);
            consObj.put("runs_total", d.consolidateRunsTotal());
            consObj.put("merged_records_total", d.consolidateMergedTotal());
            consObj.put("deleted_records_total", d.consolidateDeletedTotal());
        }
        return out;
    }

    public static ObjectNode appendEventResponse(AppendEventResult res) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("event_id", res.eventId());
        out.put("bucket", res.bucket());
        out.put("cursor", res.cursor());
        return out;
    }

    public static ObjectNode sessionEventsResponse(SessionEventsPage page) {
        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode arr = out.putArray("items");
        for (SessionEvent ev : page.items()) {
            ObjectNode item = arr.addObject();
            item.put("event_id", ev.eventId());
            item.put("timestamp", formatUtcMs(ev.timestampMillis()));
            item.put("event", ev.payloadJson());
        }
        if (page.cursor() == null) {
            out.putNull("cursor");
        } else {
            out.put("cursor", page.cursor());
        }
        out.put("truncated", page.truncated());
        return out;
    }

    /** 按实际 JSON 序列化字节严格钳制会话事件响应 ≤ {@code maxResponseBytes}（AM-P2-05，取消首条豁免）。 */
    public static byte[] encodeSessionEventsResponseBounded(SessionEventsPage page, int maxResponseBytes) {
        List<SessionEvent> retained = new ArrayList<>(page.items());
        boolean truncated = page.truncated();
        while (true) {
            String cursor = retained.isEmpty()
                    ? (page.items().isEmpty() ? page.cursor() : null)
                    : retained.get(retained.size() - 1).eventId();
            SessionEventsPage candidate = new SessionEventsPage(retained, cursor, truncated);
            byte[] encoded = toJsonBytes(sessionEventsResponse(candidate));
            if (encoded.length <= maxResponseBytes) {
                return encoded;
            }
            if (retained.isEmpty()) {
                // 极端情况下连空包+cursor 都超限时清空 cursor 兜底
                SessionEventsPage minimal = new SessionEventsPage(List.of(), null, true);
                byte[] fallback = toJsonBytes(sessionEventsResponse(minimal));
                if (fallback.length <= maxResponseBytes) {
                    return fallback;
                }
                throw new MemoryException(MemoryException.Code.INTERNAL_ERROR, "internal server error");
            }
            retained.remove(retained.size() - 1);
            truncated = true;
        }
    }

    public static MemoryScope createValidatedScope(String tenantId, String agentId, String sessionId) {
        try {
            return new MemoryScope(tenantId, agentId, sessionId);
        } catch (IllegalArgumentException ex) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, ex.getMessage());
        }
    }

    public static ObjectNode errorEnvelope(String code, String message, boolean retryable, String requestId) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode err = root.putObject("error");
        err.put("code", code);
        err.put("message", message);
        err.put("retryable", retryable);
        err.put("request_id", requestId);
        return root;
    }

    public static ObjectNode newObject() {
        return MAPPER.createObjectNode();
    }

    public static JsonNode parseRawJson(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        try {
            return MAPPER.readTree(new String(raw, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            return null;
        }
    }

    public static String toJsonString(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new MemoryException(MemoryException.Code.INTERNAL_ERROR, "internal server error");
        }
    }

    public static byte[] toJsonBytes(JsonNode node) {
        try {
            return MAPPER.writeValueAsBytes(node);
        } catch (JsonProcessingException ex) {
            throw new MemoryException(MemoryException.Code.INTERNAL_ERROR, "internal server error");
        }
    }

    public static String formatUtcMs(long epochMillis) {
        return ISO_UTC_MS.format(Instant.ofEpochMilli(epochMillis));
    }

    // ---------- 内部严格字段校验 ----------

    private static void checkTenantNotOverridden(ObjectNode body, String boundTenant) {
        JsonNode tenantNode = body.get("tenant_id");
        if (tenantNode != null) {
            if (!tenantNode.isTextual() || !boundTenant.equals(tenantNode.asText())) {
                throw new MemoryException(MemoryException.Code.FORBIDDEN,
                        "tenant_id does not match the authenticated tenant");
            }
        }
    }

    public static void rejectUnknownFields(ObjectNode obj, Set<String> allowed, String context) {
        TreeSet<String> unknown = new TreeSet<>();
        Iterator<String> names = obj.fieldNames();
        while (names.hasNext()) {
            String field = names.next();
            if (!allowed.contains(field)) {
                unknown.add(field);
            }
        }
        if (unknown.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String name : unknown) {
            if (shown >= MAX_UNKNOWN_SHOWN) {
                sb.append(", ...");
                break;
            }
            if (shown > 0) {
                sb.append(", ");
            }
            sb.append(name.length() > 64 ? name.substring(0, 64) : name);
            shown++;
        }
        throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                "unknown field(s) in " + context + ": " + sb);
    }

    public static String requireAuthorizedAgent(JsonNode node, TokenPrincipal principal) {
        if (node == null || !node.isTextual()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "agent_id must be a non-empty string of at most " + MemoryScope.MAX_ID_LENGTH + " characters");
        }
        String agentId = node.asText();
        if (agentId.isEmpty() || agentId.length() > MemoryScope.MAX_ID_LENGTH) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "agent_id must be a non-empty string of at most " + MemoryScope.MAX_ID_LENGTH + " characters");
        }
        if (!principal.allowsAgent(agentId)) {
            throw new MemoryException(MemoryException.Code.FORBIDDEN,
                    "agent_id is not permitted for this token");
        }
        return agentId;
    }

    public static String optionalNullableString(JsonNode node, String field, int maxLen) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual() || node.asText().length() > maxLen) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be null or a string of at most " + maxLen + " characters");
        }
        return node.asText();
    }

    public static String optionalNullableRecordId(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "id must match [A-Za-z0-9._:-]{1,128}");
        }
        String id = node.asText();
        try {
            MemoryKey.validateRecordId(id);
        } catch (IllegalArgumentException ex) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, ex.getMessage());
        }
        return id;
    }

    public static String optionalNullableSlotKey(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "slot_key must match [A-Za-z0-9._:/-]{1," + MemoryLimits.MAX_SLOT_KEY_CHARS + "}");
        }
        return MemoryLimits.validateSlotKey(node.asText());
    }

    public static String optionalNullableSupersedesId(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "supersedes_id must match [A-Za-z0-9._:-]{1,128}");
        }
        String id = node.asText();
        try {
            MemoryKey.validateRecordId(id);
        } catch (IllegalArgumentException ex) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "supersedes_id must match [A-Za-z0-9._:-]{1,128}");
        }
        return id;
    }

    private static Integer parseOptionalMaxContextBytes(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        int val = parseStrictInt(node, "max_context_bytes");
        return MemoryLimits.validateMaxContextBytes(val);
    }

    private static MemoryKind parseRequiredKind(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "kind must be one of: working, episodic, semantic, profile");
        }
        try {
            return MemoryKind.parse(node.asText());
        } catch (IllegalArgumentException ex) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, ex.getMessage());
        }
    }

    private static String requireText(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "text must be a non-empty string of at most " + MemoryLimits.MAX_TEXT_CHARS + " characters");
        }
        return MemoryLimits.validateText(node.asText());
    }

    private static float[] parseOptionalEmbedding(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return null;
        }
        return parseRequiredEmbedding(node, field);
    }

    private static float[] parseRequiredEmbedding(JsonNode node, String field) {
        if (!node.isArray() || node.isEmpty() || node.size() > MemoryLimits.MAX_EMBEDDING_DIM) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must contain between 1 and " + MemoryLimits.MAX_EMBEDDING_DIM + " finite numbers");
        }
        float[] vec = new float[node.size()];
        for (int i = 0; i < vec.length; i++) {
            JsonNode item = node.get(i);
            if (!item.isNumber()) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        field + " elements must be finite numbers");
            }
            double val = item.asDouble();
            float f = (float) val;
            if (!Double.isFinite(val) || !Float.isFinite(f)) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        field + " elements must be finite numbers");
            }
            vec[i] = f;
        }
        return vec;
    }

    private static Map<String, String> parseOptionalMetadata(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "metadata must be a JSON object whose values are all strings");
        }
        Map<String, String> map = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            if (!e.getValue().isTextual()) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "metadata must be a JSON object whose values are all strings");
            }
            map.put(e.getKey(), e.getValue().asText());
        }
        byte[] encoded = toJsonBytes(node);
        if (encoded.length > MemoryLimits.MAX_METADATA_BYTES) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "metadata must serialize to at most " + MemoryLimits.MAX_METADATA_BYTES + " UTF-8 bytes");
        }
        return MemoryLimits.validateMetadata(map);
    }

    private static double parseOptionalImportance(JsonNode node, String field, double fallback) {
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (!node.isNumber()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be a finite number between 0 and 1");
        }
        return MemoryLimits.validateImportance(node.asDouble(), field);
    }

    public static long parseOptionalTtl(JsonNode node) {
        if (node == null || node.isNull()) {
            return MemoryRecord.NO_EXPIRY;
        }
        if (!node.isIntegralNumber()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "ttl_ms must be an integer between 1 and " + MemoryLimits.MAX_TTL_MILLIS);
        }
        return MemoryLimits.validateTtlMillis(node.asLong());
    }

    private static int parseStrictInt(JsonNode node, String field) {
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be an integer");
        }
        return node.asInt();
    }

    public static int parseOptionalIntRange(JsonNode node, String field, int fallback, int min, int max) {
        if (node == null || node.isNull()) {
            return fallback;
        }
        int val = parseStrictInt(node, field);
        if (val < min || val > max) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be an integer between " + min + " and " + max);
        }
        return val;
    }

    private static Long parseOptionalLong(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be an integer");
        }
        return node.asLong();
    }

    public static boolean parseOptionalBoolean(JsonNode node, String field, boolean fallback) {
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (!node.isBoolean()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be a boolean");
        }
        return node.asBoolean();
    }

    private static Set<MemoryKind> parseOptionalKinds(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "kinds must be a list of allowed record kinds");
        }
        EnumSet<MemoryKind> set = EnumSet.noneOf(MemoryKind.class);
        for (JsonNode item : node) {
            set.add(parseRequiredKind(item));
        }
        return set;
    }

    private static Set<String> parseOptionalStringSet(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return Set.of();
        }
        if (!node.isArray()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be a list of strings");
        }
        if (node.size() > MemoryLimits.MAX_REQUIRED_TAGS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must contain at most " + MemoryLimits.MAX_REQUIRED_TAGS + " items");
        }
        Set<String> set = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        field + " must be a list of strings");
            }
            String val = item.asText();
            if (val.isEmpty() || val.length() > MemoryLimits.MAX_TAG_CHARS) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        field + " items must be non-empty strings of at most " + MemoryLimits.MAX_TAG_CHARS + " characters");
            }
            set.add(val);
        }
        return set;
    }

    private static ScoringWeights parseOptionalScoring(JsonNode node) {
        if (node == null || node.isNull()) {
            return ScoringWeights.PURE_COSINE;
        }
        if (!node.isObject()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "scoring must be a JSON object");
        }
        ObjectNode obj = (ObjectNode) node;
        rejectUnknownFields(obj, SCORING_ALLOWED_FIELDS, "scoring");
        double simW = parseOptionalDouble(obj.get("sim_weight"), "scoring.sim_weight", 1.0);
        double impW = parseOptionalDouble(obj.get("importance_weight"), "scoring.importance_weight", 0.0);
        double recW = parseOptionalDouble(obj.get("recency_weight"), "scoring.recency_weight", 0.0);
        long halfLife = obj.has("half_life_ms") && !obj.get("half_life_ms").isNull()
                ? parseOptionalLong(obj.get("half_life_ms"), "scoring.half_life_ms")
                : AgentMemoryConfig.DEFAULT_RECENCY_HALF_LIFE_MILLIS;
        return new ScoringWeights(simW, impW, recW, halfLife);
    }

    private static double parseOptionalDouble(JsonNode node, String field, double fallback) {
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (!node.isNumber()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    field + " must be a finite number");
        }
        return node.asDouble();
    }

    private static String buildNotice(boolean degraded, boolean truncated, String baseNotice) {
        if (degraded && truncated) {
            return "index budget exceeded; search results truncated";
        }
        if (degraded) {
            return baseNotice != null ? baseNotice : "index budget exceeded; streaming exact fallback";
        }
        if (truncated) {
            return "search results truncated";
        }
        return (baseNotice != null && !baseNotice.isBlank()) ? baseNotice : null;
    }
}
