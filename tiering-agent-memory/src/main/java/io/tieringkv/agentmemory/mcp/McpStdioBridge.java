package io.tieringkv.agentmemory.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.http.JsonApiCodec;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;

/**
 * MCP stdio → 回环 HTTP/JSON 薄代理（v7.4.0 MVP-2 · S6 / D5-A）：
 * <ul>
 *   <li>绝不直连 KV 或 {@code MemoryStore}，严格校验目标 URL 为 loopback；</li>
 *   <li>严禁通过 CLI {@code --token} 传递凭据（防止泄露至 {@code ps}/命令行历史），仅从环境变量
 *       {@code TIERING_AGENT_MEMORY_TOKEN} 或 {@code --token-file} 读取；</li>
 *   <li>{@code stdout} 仅输出纯净单行 JSON-RPC 响应，{@code stderr} 严禁打印 token、记忆正文或敏感完整路径。</li>
 * </ul>
 */
public final class McpStdioBridge {

    public static final String ENV_TOKEN = "TIERING_AGENT_MEMORY_TOKEN";
    private static final int MAX_LINE_CHARS = AgentMemoryConfig.DEFAULT_MAX_REQUEST_BYTES;
    private static final long DEFAULT_TIMEOUT_MS = 10_000L;

    public record BridgeOptions(URI endpointUri, String bearerToken, long timeoutMillis) {
    }

    private final URI endpointUri;
    private final String bearerToken;
    private final long timeoutMillis;
    private final HttpClient httpClient;

    public McpStdioBridge(URI endpointUri, String bearerToken, long timeoutMillis) {
        this.endpointUri = validateLoopbackEndpoint(endpointUri);
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new IllegalArgumentException(
                    "bearer token is required via " + ENV_TOKEN + " or --token-file");
        }
        this.bearerToken = bearerToken.trim();
        this.timeoutMillis = Math.max(500L, timeoutMillis);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(this.timeoutMillis))
                .build();
    }

    public static void main(String[] args) {
        try {
            BridgeOptions opts = parseOptions(args, System::getenv);
            McpStdioBridge bridge = new McpStdioBridge(opts.endpointUri(), opts.bearerToken(), opts.timeoutMillis());
            bridge.runLoop(System.in, System.out, System.err);
        } catch (IllegalArgumentException ex) {
            System.err.println("mcp-stdio-bridge error: " + ex.getMessage());
            System.exit(2);
        } catch (IOException ex) {
            System.err.println("mcp-stdio-bridge io_error");
            System.exit(1);
        }
    }

    /** 解析并校验命令行选项与 token 来源（显式禁止 {@code --token}/{@code -t}）。 */
    public static BridgeOptions parseOptions(String[] args, Function<String, String> env) {
        String rawUrl = null;
        String tokenFileRaw = null;
        long timeoutMs = DEFAULT_TIMEOUT_MS;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--token".equals(arg) || "-t".equals(arg)
                        || arg.startsWith("--token=") || arg.startsWith("-t=")) {
                    throw new IllegalArgumentException(
                            "passing bearer token via CLI arguments is forbidden; use "
                                    + ENV_TOKEN + " or --token-file");
                }
                if ("--url".equals(arg) && i + 1 < args.length) {
                    rawUrl = args[++i];
                } else if (arg.startsWith("--url=")) {
                    rawUrl = arg.substring("--url=".length());
                } else if ("--token-file".equals(arg) && i + 1 < args.length) {
                    tokenFileRaw = args[++i];
                } else if (arg.startsWith("--token-file=")) {
                    tokenFileRaw = arg.substring("--token-file=".length());
                } else if ("--timeout-ms".equals(arg) && i + 1 < args.length) {
                    timeoutMs = parseTimeout(args[++i]);
                } else if (arg.startsWith("--timeout-ms=")) {
                    timeoutMs = parseTimeout(arg.substring("--timeout-ms=".length()));
                } else {
                    throw new IllegalArgumentException("unknown argument");
                }
            }
        }
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("--url is required");
        }
        URI uri = validateLoopbackEndpoint(URI.create(rawUrl.trim()));
        String token = env == null ? null : env.apply(ENV_TOKEN);
        if ((token == null || token.isBlank()) && tokenFileRaw != null && !tokenFileRaw.isBlank()) {
            token = readTokenFile(Path.of(tokenFileRaw.trim()));
        }
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException(
                    "bearer token not found in " + ENV_TOKEN + " or --token-file");
        }
        return new BridgeOptions(uri, token.trim(), timeoutMs);
    }

    /** 持续读取 {@code in} 每行 JSON-RPC 并转发至回环 {@code POST /mcp}，{@code out} 仅写协议行。 */
    public void runLoop(InputStream in, PrintStream out, PrintStream err) throws IOException {
        Objects.requireNonNull(in, "in required");
        Objects.requireNonNull(out, "out required");
        Objects.requireNonNull(err, "err required");

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                if (line.length() > MAX_LINE_CHARS) {
                    err.println("mcp-stdio-bridge: request_too_large");
                    out.println(buildRpcErrorLine(NullNode.getInstance(), McpProtocol.ERR_INVALID_REQUEST,
                            "request exceeds maximum line size"));
                    out.flush();
                    continue;
                }
                forwardSingleLine(line, out, err);
            }
        }
    }

    private void forwardSingleLine(String line, PrintStream out, PrintStream err) {
        JsonNode parsedReq = JsonApiCodec.parseRawJson(line.getBytes(StandardCharsets.UTF_8));
        JsonNode reqId = (parsedReq != null && parsedReq.isObject()) ? parsedReq.get("id") : null;
        boolean hasId = (reqId != null);

        HttpRequest httpReq = HttpRequest.newBuilder(endpointUri)
                .timeout(Duration.ofMillis(timeoutMillis))
                .header("Authorization", "Bearer " + bearerToken)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json")
                .header(McpProtocol.HEADER_PROTOCOL_VERSION, McpProtocol.PROTOCOL_VERSION_PRIMARY)
                .POST(HttpRequest.BodyPublishers.ofString(line, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp;
        try {
            resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            err.println("mcp-stdio-bridge: interrupted");
            return;
        } catch (IOException ex) {
            // 严禁打印底层异常 message 中可能携带的敏感信息或正文，仅输出固定类别码
            err.println("mcp-stdio-bridge: transport_error");
            if (hasId) {
                out.println(buildRpcErrorLine(reqId, McpProtocol.ERR_INTERNAL, "loopback transport error"));
                out.flush();
            }
            return;
        }

        int status = resp.statusCode();
        String body = resp.body();
        if (status == 202) {
            return;
        }
        if (status == 200 && body != null && !body.isBlank()) {
            // 归一化为单行输出保证 stdio NDJSON 协议洁净
            JsonNode respNode = JsonApiCodec.parseRawJson(body.getBytes(StandardCharsets.UTF_8));
            if (respNode != null) {
                out.println(JsonApiCodec.toJsonString(respNode));
                out.flush();
                return;
            }
        }
        err.println("mcp-stdio-bridge: http_error status=" + status);
        if (hasId) {
            int rpcCode = (status == 400) ? McpProtocol.ERR_INVALID_REQUEST : McpProtocol.ERR_INTERNAL;
            String msg = (status == 401 || status == 403)
                    ? "authentication or authorization rejected (http " + status + ")"
                    : "upstream MCP HTTP error (http " + status + ")";
            out.println(buildRpcErrorLine(reqId, rpcCode, msg));
            out.flush();
        }
    }

    private static URI validateLoopbackEndpoint(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("endpoint URI required");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("endpoint URL must use http or https");
        }
        String host = uri.getHost();
        if (host == null || !AgentMemoryConfig.isStrictlyLoopbackHost(host)) {
            throw new IllegalArgumentException("endpoint URL must target a loopback host");
        }
        return uri;
    }

    private static long parseTimeout(String raw) {
        try {
            long ms = Long.parseLong(raw.trim());
            if (ms < 500L || ms > 300_000L) {
                throw new IllegalArgumentException("--timeout-ms must be in [500, 300000]");
            }
            return ms;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("--timeout-ms must be an integer");
        }
    }

    private static String readTokenFile(Path path) {
        if (!Files.exists(path) || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException("token file is not readable: " + path.getFileName());
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                throw new IllegalArgumentException("token file is empty");
            }
            return raw;
        } catch (IOException ex) {
            throw new IllegalArgumentException("failed to read token file: " + path.getFileName());
        }
    }

    private static String buildRpcErrorLine(JsonNode id, int code, String message) {
        ObjectNode env = JsonApiCodec.newObject();
        env.put("jsonrpc", McpProtocol.JSONRPC_VERSION);
        env.set("id", id == null ? NullNode.getInstance() : id);
        ObjectNode err = env.putObject("error");
        err.put("code", code);
        err.put("message", message);
        return JsonApiCodec.toJsonString(env);
    }
}
