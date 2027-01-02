package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenPrincipal;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.mcp.McpHttpHandler;
import io.tieringkv.agentmemory.mcp.McpProtocol;
import io.tieringkv.logging.LogSanitizer;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 独立 Loopback HTTP/JSON 与 MCP Streamable HTTP 数据面（基于 JDK 内置 {@link HttpServer}，零三方依赖）：
 * <ul>
 *   <li>全部端点声明式收敛至唯一事实源 {@link #ROUTES}，除 {@code GET /v1/healthz} 外一律前置执行
 *       {@link #authenticate(HttpExchange)} 与 {@code checkQueryTenantNotOverridden}；</li>
 *   <li>严格校验 loopback 绑定地址，绝不复用 {@code management-port}；</li>
 *   <li>独立有界工作线程池 + 并发信号量限流，不占用 Netty IO 或 RESP {@code KeyShardExecutor}；</li>
 *   <li>全程复用 {@link OpsStructuredLog} 与 {@code X-Request-Id}，严禁打印 token、记忆正文或向量，绝不接入慢日志。</li>
 * </ul>
 */
public final class HttpMemoryServer implements AutoCloseable {

    public static final String SERVICE_NAME = "tiering-agent-memory";

    public enum RouteAuth {
        PUBLIC,
        BEARER_PRINCIPAL
    }

    public record RouteSpec(
            String id,
            String pathPattern,
            boolean prefix,
            String suffix,
            Set<String> allowedMethods,
            String allowHeader,
            RouteAuth auth) {

        public boolean matches(String rawPath) {
            if (!prefix) {
                return pathPattern.equals(rawPath);
            }
            if (!rawPath.startsWith(pathPattern)) {
                return false;
            }
            if (suffix != null && !suffix.isEmpty()) {
                if (!rawPath.endsWith(suffix) || rawPath.length() <= pathPattern.length() + suffix.length()) {
                    return false;
                }
                String middle = rawPath.substring(pathPattern.length(), rawPath.length() - suffix.length());
                return !middle.isEmpty() && middle.indexOf('/') < 0;
            }
            String tail = rawPath.substring(pathPattern.length());
            return !tail.isEmpty() && tail.indexOf('/') < 0;
        }

        public String extractSegment(String rawPath) {
            int end = (suffix != null && !suffix.isEmpty())
                    ? rawPath.length() - suffix.length() : rawPath.length();
            return rawPath.substring(pathPattern.length(), end);
        }
    }

    /** 唯一声明式路由事实源（D5-A）：新增路由必须显式登记并受 {@code AgentMemoryRouteAuthInvariantTest} 门禁锁定。 */
    public static final List<RouteSpec> ROUTES = List.of(
            new RouteSpec("healthz", "/v1/healthz", false, "", Set.of("GET"), "GET", RouteAuth.PUBLIC),
            new RouteSpec("records_put", "/v1/memory/records", false, "", Set.of("POST"), "POST", RouteAuth.BEARER_PRINCIPAL),
            new RouteSpec("records_batch", "/v1/memory/batch", false, "", Set.of("POST"), "POST", RouteAuth.BEARER_PRINCIPAL),
            new RouteSpec("records_search", "/v1/memory/search", false, "", Set.of("POST"), "POST", RouteAuth.BEARER_PRINCIPAL),
            new RouteSpec("stats", "/v1/memory/stats", false, "", Set.of("GET"), "GET", RouteAuth.BEARER_PRINCIPAL),
            new RouteSpec("consolidate", "/v1/memory/consolidate", false, "", Set.of("POST"), "POST", RouteAuth.BEARER_PRINCIPAL),
            new RouteSpec("record_item", "/v1/memory/records/", true, "", Set.of("GET", "DELETE"), "GET, DELETE", RouteAuth.BEARER_PRINCIPAL),
            new RouteSpec("session_events", "/v1/memory/sessions/", true, "/events", Set.of("GET", "POST"), "GET, POST", RouteAuth.BEARER_PRINCIPAL),
            new RouteSpec("mcp", "/mcp", false, "", Set.of("POST"), "POST", RouteAuth.BEARER_PRINCIPAL)
    );

    private static final Logger log = LoggerFactory.getLogger(HttpMemoryServer.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final long AUTH_DENIED_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);
    // RFC 9112 §9.6 413 早断优雅收尾：仅在 flush 413 响应后做极小有界窗口排空（32 KiB，绝不全量排空超大请求体）
    // 与短宽限等待（100 ms），避免 Linux 内核因接收队列非空立即 close(fd) 发出 TCP RST 冲掉客户端尚未读走的 413 响应头。
    private static final int EARLY_CLOSE_DRAIN_LIMIT_BYTES = 32 * 1024;
    private static final int EARLY_CLOSE_DRAIN_CHUNK_BYTES = 8 * 1024;
    private static final long EARLY_CLOSE_LINGER_MS = 100L;
    private static final long EARLY_CLOSE_LINGER_SLICE_MS = 10L;

    static {
        // AM-P1-07: 为 JDK 内置 HttpServer 配置默认有界请求/响应超时（用户显式指定时保持其值），防未认证慢连接耗尽 worker
        setDefaultSysPropIfAbsent("sun.net.httpserver.maxReqTime", "30");
        setDefaultSysPropIfAbsent("sun.net.httpserver.maxRspTime", "30");
        setDefaultSysPropIfAbsent("sun.net.httpserver.nodelay", "true");
    }

    private final AgentMemoryConfig config;
    private final MemoryStore store;
    private final TokenRegistry tokenRegistry;
    private final McpHttpHandler mcpHandler;
    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final ThreadPoolExecutor heavyExecutor;
    private final Semaphore concurrencyLimiter;
    private final Semaphore heavyConcurrencyLimiter;
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger inFlight = new AtomicInteger(0);

    private final AtomicLong requestsTotal = new AtomicLong();
    private final AtomicLong authDeniedTotal = new AtomicLong();
    private final AtomicLong errorsTotal = new AtomicLong();
    // O-05: 401/403 WARN 日志 1s CAS 限频器（覆盖全部 /v1 与 /mcp 认证/鉴权/Origin 拒绝）
    private final AtomicLong lastAuthWarnNanos = new AtomicLong(0L);
    private final AtomicLong suppressedAuthWarns = new AtomicLong(0L);

    public HttpMemoryServer(
            AgentMemoryConfig config,
            MemoryStore store,
            TokenRegistry tokenRegistry) throws IOException {
        this.config = Objects.requireNonNull(config, "config required");
        this.store = Objects.requireNonNull(store, "store required");
        this.tokenRegistry = Objects.requireNonNull(tokenRegistry, "tokenRegistry required");
        this.mcpHandler = new McpHttpHandler(config, store);

        InetAddress bindAddress = AgentMemoryConfig.validateLoopbackHost(config.host());
        this.server = HttpServer.create(new InetSocketAddress(bindAddress, config.port()), 128);
        int heavyWorkers = config.httpWorkerThreads();
        int lightWorkers = Math.max(2, Math.min(4, heavyWorkers));
        int maxConcurrent = config.httpMaxConcurrentRequests();
        int lightReserve = maxConcurrent <= 1
                ? 0
                : Math.min(lightWorkers, Math.max(1, maxConcurrent / 4));
        int heavyMaxConcurrent = Math.max(1, maxConcurrent - lightReserve);
        int lightMaxQueue = Math.max(16, maxConcurrent * 2);
        int heavyMaxQueue = Math.max(16, heavyMaxConcurrent * 2);
        AtomicInteger lightTid = new AtomicInteger(1);
        this.executor = new ThreadPoolExecutor(
                lightWorkers,
                lightWorkers,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(lightMaxQueue),
                r -> {
                    Thread t = new Thread(r, "agent-memory-http-" + lightTid.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        AtomicInteger heavyTid = new AtomicInteger(1);
        this.heavyExecutor = new ThreadPoolExecutor(
                heavyWorkers,
                heavyWorkers,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(heavyMaxQueue),
                r -> {
                    Thread t = new Thread(r, "agent-memory-http-heavy-" + heavyTid.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.concurrencyLimiter = new Semaphore(maxConcurrent);
        this.heavyConcurrencyLimiter = new Semaphore(heavyMaxConcurrent);
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handleExchange);
    }

    public void start() throws IOException {
        server.start();
        try {
            Path portFile = config.portFile();
            if (portFile != null) {
                writePortFileAtomically(portFile, boundPort());
            }
        } catch (Throwable t) {
            close();
            if (t instanceof IOException ioe) {
                throw ioe;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new IOException("failed to initialize agent memory HTTP server", t);
        }
        OpsStructuredLog.info(log, OpsEventCode.GENERAL,
                "Agent memory loopback HTTP server started",
                OpsStructuredLog.KV_MODULE, "agent-memory",
                "host", config.host(),
                "port", boundPort());
    }

    public int boundPort() {
        return server.getAddress().getPort();
    }

    public long requestsTotal() {
        return requestsTotal.get();
    }

    public long authDeniedTotal() {
        return authDeniedTotal.get();
    }

    public long errorsTotal() {
        return errorsTotal.get();
    }

    int lightWorkerThreads() {
        return executor.getMaximumPoolSize();
    }

    int heavyWorkerThreads() {
        return heavyExecutor.getMaximumPoolSize();
    }

    int availableGlobalPermits() {
        return concurrencyLimiter.availablePermits();
    }

    int availableHeavyPermits() {
        return heavyConcurrencyLimiter.availablePermits();
    }

    int inFlightCount() {
        return inFlight.get();
    }

    public boolean stopAcceptingAndDrain(long drainTimeoutMillis) {
        accepting.set(false);
        long deadline = System.currentTimeMillis() + Math.max(0L, drainTimeoutMillis);
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        boolean drained = inFlight.get() == 0;
        server.stop(0);
        return drained;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        accepting.set(false);
        server.stop(0);
        executor.shutdown();
        heavyExecutor.shutdown();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
        try {
            boolean lightDone = awaitPoolTermination(executor, deadlineNanos);
            boolean heavyDone = awaitPoolTermination(heavyExecutor, deadlineNanos);
            if (!lightDone || !heavyDone) {
                OpsStructuredLog.warn(log, OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT,
                        "Agent memory HTTP executor still has active tasks on close; skipping interrupt to protect WAL I/O",
                        OpsStructuredLog.KV_MODULE, "agent-memory",
                        "activeCount", executor.getActiveCount() + heavyExecutor.getActiveCount(),
                        "lightActiveCount", executor.getActiveCount(),
                        "heavyActiveCount", heavyExecutor.getActiveCount());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean awaitPoolTermination(ThreadPoolExecutor pool, long deadlineNanos)
            throws InterruptedException {
        if (pool.isTerminated()) {
            return true;
        }
        long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
        return pool.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS);
    }

    @FunctionalInterface
    private interface IoExchangeTask {
        void run() throws IOException;
    }

    private void handleExchange(HttpExchange exchange) {
        String requestId = resolveRequestId(exchange.getRequestHeaders());
        requestsTotal.incrementAndGet();
        boolean acquired = false;
        boolean countedInFlight = false;
        boolean[] handedOff = new boolean[1];
        try {
            if (!concurrencyLimiter.tryAcquire()) {
                errorsTotal.incrementAndGet();
                sendError(exchange, new MemoryException(MemoryException.Code.RATE_LIMITED,
                        "too many concurrent requests"), requestId, null);
                return;
            }
            acquired = true;
            inFlight.incrementAndGet();
            countedInFlight = true;
            dispatch(exchange, requestId, handedOff);
        } catch (MemoryException ex) {
            handleRequestFailure(exchange, requestId, ex);
        } catch (Throwable t) {
            handleUnexpectedFailure(exchange, requestId, t);
        } finally {
            if (!handedOff[0]) {
                if (countedInFlight) {
                    inFlight.decrementAndGet();
                }
                if (acquired) {
                    concurrencyLimiter.release();
                }
                exchange.close();
            }
        }
    }

    private void offloadHeavy(
            HttpExchange exchange,
            String requestId,
            boolean[] handedOff,
            IoExchangeTask task) {
        if (!heavyConcurrencyLimiter.tryAcquire()) {
            throw new MemoryException(MemoryException.Code.RATE_LIMITED,
                    "too many concurrent heavy requests");
        }
        boolean submitted = false;
        try {
            heavyExecutor.execute(() -> runHeavyTask(exchange, requestId, task));
            submitted = true;
            handedOff[0] = true;
        } catch (RejectedExecutionException ex) {
            if (!accepting.get()) {
                throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE,
                        "server is shutting down", true);
            }
            throw new MemoryException(MemoryException.Code.RATE_LIMITED,
                    "too many concurrent heavy requests");
        } finally {
            if (!submitted) {
                heavyConcurrencyLimiter.release();
            }
        }
    }

    private void runHeavyTask(HttpExchange exchange, String requestId, IoExchangeTask task) {
        try {
            task.run();
        } catch (MemoryException ex) {
            handleRequestFailure(exchange, requestId, ex);
        } catch (Throwable t) {
            handleUnexpectedFailure(exchange, requestId, t);
        } finally {
            inFlight.decrementAndGet();
            heavyConcurrencyLimiter.release();
            concurrencyLimiter.release();
            exchange.close();
        }
    }

    private void handleRequestFailure(HttpExchange exchange, String requestId, MemoryException ex) {
        errorsTotal.incrementAndGet();
        if (ex.httpStatus() == 401 || ex.httpStatus() == 403) {
            authDeniedTotal.incrementAndGet();
            logAuthDeniedRateLimited(exchange, requestId, ex);
        }
        sendError(exchange, ex, requestId, null);
    }

    private void handleUnexpectedFailure(HttpExchange exchange, String requestId, Throwable t) {
        if (t instanceof VirtualMachineError vme) {
            throw vme;
        }
        errorsTotal.incrementAndGet();
        OpsStructuredLog.error(log, OpsEventCode.GENERAL, t,
                "Unexpected error handling agent memory HTTP request",
                OpsStructuredLog.KV_MODULE, "agent-memory",
                OpsStructuredLog.KV_REQUEST_ID, requestId,
                "path", safeLogPath(exchange.getRequestURI()));
        sendError(exchange, new MemoryException(MemoryException.Code.INTERNAL_ERROR,
                "internal server error"), requestId, null);
    }

    private void dispatch(HttpExchange exchange, String requestId, boolean[] handedOff) throws IOException {
        URI uri = exchange.getRequestURI();
        String rawPath = uri.getRawPath();
        if (rawPath == null) {
            rawPath = "/";
        }
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        Map<String, List<String>> query = parseQuery(uri.getRawQuery());

        RouteSpec matched = matchRoute(rawPath);
        if (matched == null) {
            throw new MemoryException(MemoryException.Code.NOT_FOUND, "endpoint not found");
        }
        if ("mcp".equals(matched.id()) && !config.mcpEnabled()) {
            throw new MemoryException(MemoryException.Code.NOT_FOUND, "endpoint not found");
        }
        if (!matched.allowedMethods().contains(method)) {
            sendMethodNotAllowed(exchange, matched.allowHeader(), requestId);
            return;
        }

        if (matched.auth() == RouteAuth.PUBLIC) {
            handleHealthz(exchange, requestId);
            return;
        }

        if (!accepting.get()) {
            throw new MemoryException(MemoryException.Code.SERVICE_UNAVAILABLE,
                    "server is shutting down", true);
        }

        // 统一不可绕过前置门禁：所有非 PUBLIC 路由必先通过 Bearer 鉴权与 query tenant_id 防伪造校验，再读请求体
        TokenPrincipal principal = authenticate(exchange);
        checkQueryTenantNotOverridden(query, principal.tenantId());

        switch (matched.id()) {
            case "records_put" -> handlePutRecord(exchange, principal, requestId);
            case "records_batch" -> offloadHeavy(exchange, requestId, handedOff,
                    () -> handleBatchPut(exchange, principal, requestId));
            case "records_search" -> offloadHeavy(exchange, requestId, handedOff,
                    () -> handleSearch(exchange, principal, requestId));
            case "stats" -> handleStats(exchange, query, principal, requestId);
            case "consolidate" -> offloadHeavy(exchange, requestId, handedOff,
                    () -> handleConsolidate(exchange, principal, requestId));
            case "record_item" -> handleRecordItem(exchange, method, matched.extractSegment(rawPath),
                    query, principal, requestId);
            case "session_events" -> handleSessionEvents(exchange, method, matched.extractSegment(rawPath),
                    query, principal, requestId);
            case "mcp" -> offloadHeavy(exchange, requestId, handedOff,
                    () -> handleMcp(exchange, principal, requestId));
            default -> throw new MemoryException(MemoryException.Code.NOT_FOUND, "endpoint not found");
        }
    }

    private static RouteSpec matchRoute(String rawPath) {
        for (RouteSpec spec : ROUTES) {
            if (spec.matches(rawPath)) {
                return spec;
            }
        }
        return null;
    }

    private void handleHealthz(HttpExchange exchange, String requestId) throws IOException {
        ObjectNode health = JsonApiCodec.newObject();
        boolean ok = accepting.get();
        health.put("status", ok ? "ok" : "draining");
        health.put("service", SERVICE_NAME);
        health.put("api_version", JsonApiCodec.API_VERSION);
        health.set("features", JsonApiCodec.featuresObject(config.mcpEnabled()));
        sendJson(exchange, ok ? 200 : 503, JsonApiCodec.toJsonBytes(health), requestId, false);
    }

    private void handlePutRecord(HttpExchange exchange, TokenPrincipal principal, String requestId) throws IOException {
        byte[] rawBody = readBoundedBody(exchange, true);
        ObjectNode json = JsonApiCodec.parseJsonObject(rawBody);
        PutMemory put = JsonApiCodec.parsePutMemory(json, principal);
        MemoryRecord stored = store.put(put);
        sendJson(exchange, 201, JsonApiCodec.toJsonBytes(JsonApiCodec.recordPutResponse(stored)),
                requestId, false);
    }

    private void handleBatchPut(HttpExchange exchange, TokenPrincipal principal, String requestId) throws IOException {
        byte[] rawBody = readBoundedBody(exchange, true);
        ObjectNode json = JsonApiCodec.parseJsonObject(rawBody);
        List<JsonNode> items = JsonApiCodec.parseBatchItems(json, principal);
        ObjectNode resp = JsonApiCodec.newObject();
        ArrayNode results = resp.putArray("results");
        for (int i = 0; i < items.size(); i++) {
            JsonNode rawItem = items.get(i);
            try {
                if (rawItem == null || !rawItem.isObject()) {
                    throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                            "each batch record must be a JSON object");
                }
                PutMemory put = JsonApiCodec.parsePutMemory((ObjectNode) rawItem, principal);
                MemoryRecord stored = store.put(put);
                ObjectNode itemOut = JsonApiCodec.recordPutResponse(stored);
                itemOut.put("index", i);
                itemOut.put("status", 201);
                results.add(itemOut);
            } catch (MemoryException itemEx) {
                appendBatchError(results, i, itemEx);
            } catch (IllegalArgumentException argEx) {
                appendBatchError(results, i, new MemoryException(
                        MemoryException.Code.VALIDATION_ERROR, argEx.getMessage()));
            }
        }
        resp.put("atomic", false);
        sendJson(exchange, 200, JsonApiCodec.toJsonBytes(resp), requestId, false);
    }

    private void handleSearch(HttpExchange exchange, TokenPrincipal principal, String requestId) throws IOException {
        byte[] rawBody = readBoundedBody(exchange, true);
        ObjectNode json = JsonApiCodec.parseJsonObject(rawBody);
        MemoryQuery searchQuery = JsonApiCodec.parseSearchQuery(json, principal);
        SearchResult result = store.search(searchQuery);
        byte[] payload = JsonApiCodec.encodeSearchResponseBounded(
                result, config.maxSearchResponseBytes(), searchQuery.maxContextBytes());
        sendJson(exchange, 200, payload, requestId, false);
    }

    private void handleStats(
            HttpExchange exchange,
            Map<String, List<String>> query,
            TokenPrincipal principal,
            String requestId) throws IOException {
        String agentId = firstParam(query, "agent_id");
        MemoryStats stats;
        if (agentId != null && !agentId.isEmpty()) {
            validateAuthorizedQueryAgent(agentId, principal);
            MemoryScope nsScope = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, null);
            drainOptionalBody(exchange);
            stats = store.statsForNamespace(nsScope);
        } else {
            if (!principal.wildcardAgents()) {
                throw new MemoryException(MemoryException.Code.FORBIDDEN,
                        "agent_id query parameter is required for agent-scoped tokens");
            }
            drainOptionalBody(exchange);
            stats = store.statsForTenant(principal.tenantId());
        }
        sendJson(exchange, 200,
                JsonApiCodec.toJsonBytes(JsonApiCodec.statsResponse(stats, config.mcpEnabled())),
                requestId, true);
    }

    private void handleConsolidate(
            HttpExchange exchange,
            TokenPrincipal principal,
            String requestId) throws IOException {
        byte[] rawBody = readBoundedBody(exchange, true);
        ObjectNode json = JsonApiCodec.parseJsonObject(rawBody);
        ConsolidateRequest req = JsonApiCodec.parseConsolidateRequest(json, principal);
        ConsolidateResult res = store.consolidate(req);
        byte[] payload = JsonApiCodec.encodeConsolidateResponseBounded(res, config.maxSearchResponseBytes());
        sendJson(exchange, 200, payload, requestId, false);
    }

    private void handleRecordItem(
            HttpExchange exchange,
            String method,
            String rawId,
            Map<String, List<String>> query,
            TokenPrincipal principal,
            String requestId) throws IOException {
        drainOptionalBody(exchange);
        String recordId = urlDecodeStrict(rawId);
        String agentId = requireAuthorizedQueryAgent(query, principal);
        String sessionId = optionalQuerySession(query);
        MemoryScope scope = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, sessionId);
        MemoryKey key;
        try {
            key = new MemoryKey(scope, recordId);
        } catch (IllegalArgumentException ex) {
            throw new MemoryException(MemoryException.Code.NOT_FOUND, "record not found");
        }
        if ("GET".equals(method)) {
            boolean includeEmbedding = parseBooleanFlag(firstParam(query, "include_embedding"));
            String touchRaw = firstParam(query, "touch_ttl_ms");
            Optional<MemoryRecord> found;
            if (touchRaw != null && !touchRaw.isBlank()) {
                long touchTtl = parsePositiveLongParam(touchRaw, "touch_ttl_ms");
                found = store.getAndTouch(key, touchTtl, includeEmbedding);
            } else {
                found = store.get(key, includeEmbedding);
            }
            if (found.isEmpty()) {
                throw new MemoryException(MemoryException.Code.NOT_FOUND, "record not found");
            }
            sendJson(exchange, 200,
                    JsonApiCodec.toJsonBytes(JsonApiCodec.recordGetResponse(found.get(), includeEmbedding)),
                    requestId, false);
        } else {
            boolean deleted = store.delete(key);
            ObjectNode out = JsonApiCodec.newObject();
            out.put("deleted", deleted ? 1 : 0);
            sendJson(exchange, 200, JsonApiCodec.toJsonBytes(out), requestId, false);
        }
    }

    private void handleSessionEvents(
            HttpExchange exchange,
            String method,
            String rawSession,
            Map<String, List<String>> query,
            TokenPrincipal principal,
            String requestId) throws IOException {
        String sessionId = urlDecodeStrict(rawSession);
        if ("POST".equals(method)) {
            byte[] rawBody = readBoundedBody(exchange, true);
            ObjectNode json = JsonApiCodec.parseJsonObject(rawBody);
            JsonApiCodec.ParsedEventInput input = JsonApiCodec.parseAppendEvent(json, principal);
            MemoryScope scope = JsonApiCodec.createValidatedScope(
                    principal.tenantId(), input.agentId(), sessionId);
            AppendEventResult res = store.appendEvent(scope, input.eventJson(), input.maxEventsPerBucket());
            sendJson(exchange, 201, JsonApiCodec.toJsonBytes(JsonApiCodec.appendEventResponse(res)),
                    requestId, false);
            return;
        }
        drainOptionalBody(exchange);
        String agentId = requireAuthorizedQueryAgent(query, principal);
        String afterId = firstParam(query, "after_id");
        String limitRaw = firstParam(query, "limit");
        int limit = limitRaw == null || limitRaw.isBlank()
                ? MemoryLimits.DEFAULT_RECENT_EVENTS_LIMIT
                : parseBoundedIntParam(limitRaw, "limit", 1, MemoryLimits.MAX_RECENT_EVENTS_LIMIT);
        MemoryScope scope = JsonApiCodec.createValidatedScope(principal.tenantId(), agentId, sessionId);
        SessionEventsPage page = store.recentEvents(scope, afterId, limit);
        byte[] payload = JsonApiCodec.encodeSessionEventsResponseBounded(
                page, config.maxSearchResponseBytes());
        sendJson(exchange, 200, payload, requestId, false);
    }

    private void handleMcp(
            HttpExchange exchange,
            TokenPrincipal principal,
            String requestId) throws IOException {
        byte[] rawBody = readBoundedBody(exchange, true);
        McpHttpHandler.McpResponse resp = mcpHandler.handlePost(exchange, principal, rawBody, requestId);
        Headers headers = exchange.getResponseHeaders();
        if (resp.negotiatedProtocolVersion() != null) {
            headers.set(McpProtocol.HEADER_PROTOCOL_VERSION, resp.negotiatedProtocolVersion());
        }
        if (resp.httpStatus() == 202 && resp.body().length == 0) {
            headers.set("X-Request-Id", requestId);
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        sendJson(exchange, resp.httpStatus(), resp.body(), requestId, resp.closeConnection());
    }

    private TokenPrincipal authenticate(HttpExchange exchange) {
        List<String> authHeaders = exchange.getRequestHeaders().get("Authorization");
        if (authHeaders == null || authHeaders.size() != 1) {
            throw new MemoryException(MemoryException.Code.UNAUTHENTICATED,
                    "missing or invalid bearer token", true);
        }
        String rawHeader = authHeaders.get(0);
        if (rawHeader == null || rawHeader.length() > TokenRegistry.MAX_AUTHORIZATION_HEADER_CHARS) {
            throw new MemoryException(MemoryException.Code.UNAUTHENTICATED,
                    "missing or invalid bearer token", true);
        }
        return tokenRegistry.authenticate(rawHeader)
                .orElseThrow(() -> new MemoryException(MemoryException.Code.UNAUTHENTICATED,
                        "missing or invalid bearer token", true));
    }

    private void logAuthDeniedRateLimited(HttpExchange exchange, String requestId, MemoryException ex) {
        long now = System.nanoTime();
        long token = now == 0L ? 1L : now;
        long prev = lastAuthWarnNanos.get();
        if (prev != 0L && (token - prev) < AUTH_DENIED_LOG_INTERVAL_NANOS) {
            suppressedAuthWarns.incrementAndGet();
            return;
        }
        if (lastAuthWarnNanos.compareAndSet(prev, token)) {
            long suppressed = suppressedAuthWarns.getAndSet(0L);
            OpsStructuredLog.warn(log, OpsEventCode.AUTH_APIKEY_DENIED,
                    "Agent memory request authentication/authorization rejected",
                    OpsStructuredLog.KV_MODULE, "agent-memory",
                    OpsStructuredLog.KV_REQUEST_ID, requestId,
                    "status", ex.httpStatus(),
                    "code", ex.errorCode(),
                    "path", safeLogPath(exchange.getRequestURI()),
                    "suppressed", suppressed);
        } else {
            suppressedAuthWarns.incrementAndGet();
        }
    }

    private static void appendBatchError(ArrayNode results, int index, MemoryException itemEx) {
        ObjectNode errItem = results.addObject();
        errItem.put("index", index);
        errItem.put("status", itemEx.httpStatus());
        ObjectNode errObj = errItem.putObject("error");
        errObj.put("code", itemEx.errorCode());
        errObj.put("message", itemEx.getMessage());
        errObj.put("retryable", itemEx.retryable());
    }

    private static int parseBoundedIntParam(String raw, String name, int min, int max) {
        try {
            int val = Integer.parseInt(raw.trim());
            if (val < min || val > max) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        name + " must be an integer between " + min + " and " + max);
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    name + " must be an integer between " + min + " and " + max);
        }
    }

    private static void setDefaultSysPropIfAbsent(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }

    private static void checkQueryTenantNotOverridden(Map<String, List<String>> query, String boundTenant) {
        List<String> values = query.get("tenant_id");
        if (values == null) {
            return;
        }
        for (String v : values) {
            if (!boundTenant.equals(v)) {
                throw new MemoryException(MemoryException.Code.FORBIDDEN,
                        "tenant_id does not match the authenticated tenant");
            }
        }
    }

    private static String requireAuthorizedQueryAgent(Map<String, List<String>> query, TokenPrincipal principal) {
        String agentId = firstParam(query, "agent_id");
        if (agentId == null) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "agent_id query parameter is required");
        }
        validateAuthorizedQueryAgent(agentId, principal);
        return agentId;
    }

    private static void validateAuthorizedQueryAgent(String agentId, TokenPrincipal principal) {
        if (agentId.isEmpty() || agentId.length() > MemoryScope.MAX_ID_LENGTH) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "agent_id must be a non-empty string of at most " + MemoryScope.MAX_ID_LENGTH + " characters");
        }
        if (!principal.allowsAgent(agentId)) {
            throw new MemoryException(MemoryException.Code.FORBIDDEN,
                    "agent_id is not permitted for this token");
        }
    }

    private static String optionalQuerySession(Map<String, List<String>> query) {
        String sid = firstParam(query, "session_id");
        if (sid == null) {
            return null;
        }
        if (sid.length() > MemoryScope.MAX_ID_LENGTH) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "session_id must be at most " + MemoryScope.MAX_ID_LENGTH + " characters");
        }
        return sid;
    }

    private static long parsePositiveLongParam(String raw, String name) {
        try {
            long val = Long.parseLong(raw.trim());
            if (val < 1L) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        name + " must be a positive integer");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    name + " must be a positive integer");
        }
    }

    private static boolean parseBooleanFlag(String raw) {
        if (raw == null) {
            return false;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(norm) || "1".equals(norm);
    }

    private byte[] readBoundedBody(HttpExchange exchange, boolean required) throws IOException {
        int maxBytes = config.maxRequestBytes();
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null) {
            long declared;
            try {
                declared = Long.parseLong(contentLengthHeader.trim());
            } catch (NumberFormatException ex) {
                throw new MemoryException(MemoryException.Code.PAYLOAD_TOO_LARGE,
                        "invalid Content-Length header", true);
            }
            if (declared < 0L || declared > maxBytes) {
                throw new MemoryException(MemoryException.Code.PAYLOAD_TOO_LARGE,
                        "request body exceeds " + maxBytes + " bytes", true);
            }
        }
        try (InputStream in = exchange.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) {
                    continue;
                }
                total += n;
                if (total > maxBytes) {
                    throw new MemoryException(MemoryException.Code.PAYLOAD_TOO_LARGE,
                            "request body exceeds " + maxBytes + " bytes", true);
                }
                out.write(buf, 0, n);
            }
            if (required && total == 0) {
                throw new MemoryException(MemoryException.Code.INVALID_JSON,
                        "request body must be a JSON object");
            }
            return out.toByteArray();
        }
    }

    private void drainOptionalBody(HttpExchange exchange) throws IOException {
        readBoundedBody(exchange, false);
    }

    private void sendMethodNotAllowed(HttpExchange exchange, String allow, String requestId) {
        errorsTotal.incrementAndGet();
        sendError(exchange,
                new MemoryException(MemoryException.Code.METHOD_NOT_ALLOWED,
                        "method not allowed for this endpoint"),
                requestId,
                allow);
    }

    private void sendError(HttpExchange exchange, MemoryException ex, String requestId, String allowHeader) {
        ObjectNode env = JsonApiCodec.errorEnvelope(
                ex.errorCode(),
                ex.getMessage() == null ? ex.errorCode() : ex.getMessage(),
                ex.retryable(),
                requestId);
        if (allowHeader != null) {
            exchange.getResponseHeaders().set("Allow", allowHeader);
        }
        try {
            sendJson(exchange, ex.httpStatus(), JsonApiCodec.toJsonBytes(env), requestId, ex.closeConnection());
        } catch (IOException ignored) {
            // 客户端已断开
        }
    }

    private void sendJson(
            HttpExchange exchange,
            int status,
            byte[] body,
            String requestId,
            boolean forceClose) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("X-Request-Id", requestId);
        if (forceClose) {
            headers.set("Connection", "close");
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
            out.flush();
            if (forceClose && status == 413) {
                gracefulEarlyCloseBeforeSocketTeardown(exchange);
            }
        }
    }

    private void gracefulEarlyCloseBeforeSocketTeardown(HttpExchange exchange) {
        boolean clientClosed = false;
        try {
            InputStream reqBody = exchange.getRequestBody();
            byte[] discard = new byte[EARLY_CLOSE_DRAIN_CHUNK_BYTES];
            int drained = 0;
            while (drained < EARLY_CLOSE_DRAIN_LIMIT_BYTES) {
                int toRead = Math.min(discard.length, EARLY_CLOSE_DRAIN_LIMIT_BYTES - drained);
                int n = reqBody.read(discard, 0, toRead);
                if (n < 0) {
                    clientClosed = true;
                    break;
                }
                drained += n;
            }
        } catch (IOException ex) {
            // 流式/chunked 超限时 readBoundedBody 已提前关闭 LeftOverInputStream，不视为对端已读完关闭，继续短宽限；
            // 其余网络 I/O 异常表明对端已断开，可立即结束宽限。
            String msg = ex.getMessage();
            if (msg == null || !msg.toLowerCase(Locale.ROOT).contains("closed")) {
                clientClosed = true;
            }
        }
        if (clientClosed || !accepting.get()) {
            return;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(EARLY_CLOSE_LINGER_MS);
        while (accepting.get()) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) {
                break;
            }
            try {
                Thread.sleep(Math.min(EARLY_CLOSE_LINGER_SLICE_MS, remainingMs));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static Map<String, List<String>> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> out = new HashMap<>();
        int start = 0;
        while (start <= rawQuery.length()) {
            int amp = rawQuery.indexOf('&', start);
            String pair = amp < 0 ? rawQuery.substring(start) : rawQuery.substring(start, amp);
            if (!pair.isEmpty()) {
                int eq = pair.indexOf('=');
                String k = eq < 0 ? urlDecodeStrict(pair) : urlDecodeStrict(pair.substring(0, eq));
                String v = eq < 0 ? "" : urlDecodeStrict(pair.substring(eq + 1));
                out.computeIfAbsent(k, ignored -> new ArrayList<>()).add(v);
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return out;
    }

    private static String firstParam(Map<String, List<String>> query, String name) {
        List<String> list = query.get(name);
        return (list == null || list.isEmpty()) ? null : list.get(0);
    }

    private static String urlDecodeStrict(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new MemoryException(MemoryException.Code.BAD_REQUEST, "malformed URL encoding");
        }
    }

    private static String resolveRequestId(Headers headers) {
        String incoming = headers == null ? null : headers.getFirst("X-Request-Id");
        if (incoming != null && !incoming.isBlank() && incoming.length() <= 64) {
            boolean safe = true;
            for (int i = 0; i < incoming.length(); i++) {
                char c = incoming.charAt(i);
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.')) {
                    safe = false;
                    break;
                }
            }
            if (safe) {
                return incoming;
            }
        }
        byte[] bytes = new byte[6];
        RANDOM.nextBytes(bytes);
        char[] hex = new char[12];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = HEX[v >>> 4];
            hex[i * 2 + 1] = HEX[v & 0x0F];
        }
        return "req-" + new String(hex);
    }

    private static String safeLogPath(URI uri) {
        if (uri == null || uri.getRawPath() == null) {
            return "/";
        }
        return LogSanitizer.sanitizeField(uri.getRawPath(), 128);
    }

    private static void writePortFileAtomically(Path target, int port) throws IOException {
        Path abs = target.toAbsolutePath();
        Path parent = abs.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent != null ? parent : Path.of("."), ".am-port-", ".tmp");
        boolean moved = false;
        try {
            Files.writeString(tmp, Integer.toString(port), StandardCharsets.US_ASCII);
            try {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 尽力清理临时文件
                }
            }
        }
    }
}
