package io.tieringkv.agentmemory.mcp;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.tieringkv.agentmemory.http.HttpMemoryServer;
import io.tieringkv.agentmemory.http.JsonApiCodec;

import java.util.List;
import java.util.Set;

/**
 * MCP Streamable HTTP（无状态 JSON-only POST）协议常量与 8 工具 Schema 清单（v7.4.0 MVP-2 · S6 / D5-A）：
 * <ul>
 *   <li>协议主版本 {@code 2025-03-26}，支持 {@code MCP-Protocol-Version} 头协商兼容 {@code 2025-06-18}；</li>
 *   <li>8 工具全覆盖（Working / Episodic / Semantic / Consolidate），全部工具 Schema 明确排除 {@code tenant_id}
 *       （租户由 Bearer {@code TokenPrincipal} 强绑定）。</li>
 * </ul>
 */
public final class McpProtocol {

    public static final String JSONRPC_VERSION = "2.0";
    public static final String PROTOCOL_VERSION_PRIMARY = "2025-03-26";
    public static final String PROTOCOL_VERSION_COMPAT = "2025-06-18";
    public static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of(
            PROTOCOL_VERSION_PRIMARY, PROTOCOL_VERSION_COMPAT);
    public static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";

    public static final int ERR_PARSE = -32700;
    public static final int ERR_INVALID_REQUEST = -32600;
    public static final int ERR_METHOD_NOT_FOUND = -32601;
    public static final int ERR_INVALID_PARAMS = -32602;
    public static final int ERR_INTERNAL = -32603;
    public static final int ERR_RESPONSE_LIMIT = -32000;

    public static final String TOOL_PUT = "memory_put";
    public static final String TOOL_GET = "memory_get";
    public static final String TOOL_DELETE = "memory_delete";
    public static final String TOOL_SEARCH = "memory_search";
    public static final String TOOL_STATS = "memory_stats";
    public static final String TOOL_CONSOLIDATE = "memory_consolidate";
    public static final String TOOL_APPEND_EVENT = "memory_append_event";
    public static final String TOOL_RECENT_EVENTS = "memory_recent_events";

    public static final List<String> ALL_TOOLS = List.of(
            TOOL_PUT,
            TOOL_GET,
            TOOL_DELETE,
            TOOL_SEARCH,
            TOOL_STATS,
            TOOL_CONSOLIDATE,
            TOOL_APPEND_EVENT,
            TOOL_RECENT_EVENTS);

    private McpProtocol() {
    }

    public static String negotiateVersion(String requested) {
        if (PROTOCOL_VERSION_COMPAT.equals(requested)) {
            return PROTOCOL_VERSION_COMPAT;
        }
        return PROTOCOL_VERSION_PRIMARY;
    }

    public static ObjectNode initializeResult(String negotiatedVersion) {
        ObjectNode result = JsonApiCodec.newObject();
        result.put("protocolVersion", negotiatedVersion);
        ObjectNode caps = result.putObject("capabilities");
        ObjectNode toolsCap = caps.putObject("tools");
        toolsCap.put("listChanged", false);
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", HttpMemoryServer.SERVICE_NAME);
        info.put("version", JsonApiCodec.API_VERSION);
        return result;
    }

    public static ObjectNode toolsListResult() {
        ObjectNode result = JsonApiCodec.newObject();
        ArrayNode tools = result.putArray("tools");

        // 1. memory_put
        ObjectNode putProps = JsonApiCodec.newObject();
        prop(putProps, "agent_id", "string");
        prop(putProps, "kind", "string");
        prop(putProps, "text", "string");
        prop(putProps, "id", "string");
        prop(putProps, "session_id", "string");
        prop(putProps, "embedding", "array");
        prop(putProps, "metadata", "object");
        prop(putProps, "importance", "number");
        prop(putProps, "ttl_ms", "integer");
        prop(putProps, "idempotency_key", "string");
        prop(putProps, "slot_key", "string");
        prop(putProps, "supersedes_id", "string");
        addTool(tools, TOOL_PUT, "Store or update a memory record (tenant derived from bearer token)",
                putProps, List.of("agent_id", "kind", "text"));

        // 2. memory_get
        ObjectNode getProps = JsonApiCodec.newObject();
        prop(getProps, "agent_id", "string");
        prop(getProps, "id", "string");
        prop(getProps, "session_id", "string");
        prop(getProps, "touch_ttl_ms", "integer");
        prop(getProps, "include_embedding", "boolean");
        addTool(tools, TOOL_GET, "Fetch a memory record by id with optional extend-only sliding TTL",
                getProps, List.of("agent_id", "id"));

        // 3. memory_delete
        ObjectNode delProps = JsonApiCodec.newObject();
        prop(delProps, "agent_id", "string");
        prop(delProps, "id", "string");
        prop(delProps, "session_id", "string");
        addTool(tools, TOOL_DELETE, "Delete a memory record by id",
                delProps, List.of("agent_id", "id"));

        // 4. memory_search
        ObjectNode searchProps = JsonApiCodec.newObject();
        prop(searchProps, "agent_id", "string");
        prop(searchProps, "query_embedding", "array");
        prop(searchProps, "session_id", "string");
        prop(searchProps, "top_k", "integer");
        prop(searchProps, "kinds", "array");
        prop(searchProps, "metadata_equals", "object");
        prop(searchProps, "required_tags", "array");
        prop(searchProps, "min_importance", "number");
        prop(searchProps, "since_ms", "integer");
        prop(searchProps, "include_cold", "boolean");
        prop(searchProps, "scoring", "object");
        prop(searchProps, "slot_key", "string");
        prop(searchProps, "include_superseded", "boolean");
        prop(searchProps, "explain", "boolean");
        prop(searchProps, "max_context_bytes", "integer");
        addTool(tools, TOOL_SEARCH, "Vector similarity and hybrid memory search (bounded <= 32 KiB)",
                searchProps, List.of("agent_id", "query_embedding"));

        // 5. memory_stats
        ObjectNode statsProps = JsonApiCodec.newObject();
        prop(statsProps, "agent_id", "string");
        addTool(tools, TOOL_STATS, "Return tenant or namespace memory and index budget stats",
                statsProps, List.of());

        // 6. memory_consolidate
        ObjectNode consProps = JsonApiCodec.newObject();
        prop(consProps, "agent_id", "string");
        prop(consProps, "session_id", "string");
        prop(consProps, "kinds", "array");
        prop(consProps, "dry_run", "boolean");
        prop(consProps, "max_groups", "integer");
        addTool(tools, TOOL_CONSOLIDATE, "Deterministically deduplicate and merge identical records in a namespace",
                consProps, List.of("agent_id"));

        // 7. memory_append_event
        ObjectNode appendProps = JsonApiCodec.newObject();
        prop(appendProps, "agent_id", "string");
        prop(appendProps, "session_id", "string");
        prop(appendProps, "event", "object");
        prop(appendProps, "max_events_per_bucket", "integer");
        addTool(tools, TOOL_APPEND_EVENT, "Append an episodic event to a session stream bucket",
                appendProps, List.of("agent_id", "session_id", "event"));

        // 8. memory_recent_events
        ObjectNode recentProps = JsonApiCodec.newObject();
        prop(recentProps, "agent_id", "string");
        prop(recentProps, "session_id", "string");
        prop(recentProps, "after_id", "string");
        prop(recentProps, "limit", "integer");
        addTool(tools, TOOL_RECENT_EVENTS, "Read recent episodic session events (bounded <= 32 KiB)",
                recentProps, List.of("agent_id", "session_id"));

        return result;
    }

    private static void addTool(
            ArrayNode tools,
            String name,
            String description,
            ObjectNode properties,
            List<String> required) {
        ObjectNode tool = tools.addObject();
        tool.put("name", name);
        tool.put("description", description);
        ObjectNode schema = tool.putObject("inputSchema");
        schema.put("type", "object");
        schema.set("properties", properties);
        schema.put("additionalProperties", false);
        if (!required.isEmpty()) {
            ArrayNode req = schema.putArray("required");
            for (String r : required) {
                req.add(r);
            }
        }
    }

    private static void prop(ObjectNode props, String name, String type) {
        ObjectNode p = props.putObject(name);
        p.put("type", type);
    }
}
