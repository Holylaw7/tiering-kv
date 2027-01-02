package io.tieringkv.agentmemory.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.api.AppendEventResult;
import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.ConsolidateResult;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.MemoryStats;
import io.tieringkv.agentmemory.api.MemoryStore;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PR #14 轻重双池通道隔离门禁测试：
 * <ul>
 *   <li>8 路并发 search 全部占满重池时，{@code GET /records/{id}}、{@code /v1/healthz}、{@code /v1/memory/stats}
 *       零 HOL 阻塞且全量请求 0 errors；</li>
 *   <li>重通道并发许可打满时，超额重请求立即返 429，同时预留的轻通道许可与线程持续放行 GET/healthz/stats；</li>
 *   <li>{@code consolidate}、{@code batch} 与 {@code /mcp} 均在重池执行，异常（403/422/500）后零信号量/inFlight 泄漏；</li>
 *   <li>{@code stopAcceptingAndDrain} 精确覆盖重池在途请求，且 {@code close()} 绝不中断在途重池线程（AM-P1-05）。</li>
 * </ul>
 */
class HttpMemoryServerLaneIsolationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void eightBlockedSearchesDoNotBlockGetHealthzOrStatsAndCompleteWithZeroErrors(@TempDir Path dir)
            throws Exception {
        Path tokFile = writeTokens(dir, "tok-lane-8");
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000,
                8, 64, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);

        CountDownLatch allEightEntered = new CountDownLatch(8);
        CountDownLatch releaseSearches = new CountDownLatch(1);
        Set<String> searchThreads = ConcurrentHashMap.newKeySet();
        Set<String> getThreads = ConcurrentHashMap.newKeySet();

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore delegate = new DefaultMemoryStore(mem, cfg, tokens)) {
            seedRecord(delegate, "hot-1", "hot working payload");
            MemoryStore gated = new DelegatingMemoryStore(delegate) {
                @Override
                public SearchResult search(MemoryQuery query) {
                    searchThreads.add(Thread.currentThread().getName());
                    allEightEntered.countDown();
                    awaitQuietly(releaseSearches);
                    return super.search(query);
                }

                @Override
                public Optional<MemoryRecord> get(MemoryKey key, boolean includeEmbedding) {
                    getThreads.add(Thread.currentThread().getName());
                    return super.get(key, includeEmbedding);
                }
            };

            try (HttpMemoryServer server = new HttpMemoryServer(cfg, gated, tokens)) {
                server.start();
                assertThat(server.lightWorkerThreads()).isEqualTo(4);
                assertThat(server.heavyWorkerThreads()).isEqualTo(8);

                String base = "http://127.0.0.1:" + server.boundPort();
                String searchBody = "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5}";

                ExecutorService clientPool = Executors.newFixedThreadPool(10);
                try {
                    List<Future<HttpResponse<String>>> searchFutures = new ArrayList<>();
                    for (int i = 0; i < 8; i++) {
                        searchFutures.add(clientPool.submit(
                                () -> send("POST", base + "/v1/memory/search", "tok-lane-8", searchBody)));
                    }
                    assertThat(allEightEntered.await(5, TimeUnit.SECONDS))
                            .as("all 8 search requests must enter heavy workers concurrently")
                            .isTrue();

                    // 全部 8 个重池 worker 被占满期间，轻请求必须毫秒级返回且零报错
                    long lightStartNs = System.nanoTime();
                    for (int i = 0; i < 10; i++) {
                        HttpResponse<String> getResp = send("GET",
                                base + "/v1/memory/records/hot-1?agent_id=a0", "tok-lane-8", null);
                        assertThat(getResp.statusCode()).isEqualTo(200);
                        assertThat(MAPPER.readTree(getResp.body()).path("id").asText()).isEqualTo("hot-1");
                    }
                    assertThat(send("GET", base + "/v1/healthz", null, null).statusCode()).isEqualTo(200);
                    assertThat(send("GET", base + "/v1/memory/stats?agent_id=a0", "tok-lane-8", null).statusCode())
                            .isEqualTo(200);
                    long lightElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lightStartNs);
                    assertThat(lightElapsedMs)
                            .as("light lane requests must not queue behind blocked heavy searches")
                            .isLessThan(1_000L);

                    releaseSearches.countDown();
                    for (Future<HttpResponse<String>> f : searchFutures) {
                        HttpResponse<String> r = f.get(5, TimeUnit.SECONDS);
                        assertThat(r.statusCode()).isEqualTo(200);
                        assertThat(MAPPER.readTree(r.body()).path("items")).hasSize(1);
                    }
                } finally {
                    releaseSearches.countDown();
                    clientPool.shutdownNow();
                }

                assertThat(searchThreads).isNotEmpty().allMatch(n -> n.startsWith("agent-memory-http-heavy-"));
                assertThat(getThreads).isNotEmpty().allMatch(
                        n -> n.startsWith("agent-memory-http-") && !n.startsWith("agent-memory-http-heavy-"));
                awaitZeroInFlight(server);
                assertThat(server.availableGlobalPermits()).isEqualTo(64);
                assertThat(server.availableHeavyPermits()).isEqualTo(60);
                assertThat(server.errorsTotal()).isZero();
            }
        }
    }

    @Test
    void heavyLaneSaturationRejectsExcessHeavyWith429WhilePreservingLightLaneReserve(@TempDir Path dir)
            throws Exception {
        Path tokFile = writeTokens(dir, "tok-sat");
        // workers=2, maxConcurrent=8 -> lightWorkers=2, lightReserve=2, heavyMaxConcurrent=6
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000,
                2, 8, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);

        CountDownLatch twoActive = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore delegate = new DefaultMemoryStore(mem, cfg, tokens)) {
            seedRecord(delegate, "hot-sat", "reserved light payload");
            MemoryStore gated = new DelegatingMemoryStore(delegate) {
                @Override
                public SearchResult search(MemoryQuery query) {
                    twoActive.countDown();
                    awaitQuietly(release);
                    return super.search(query);
                }
            };

            try (HttpMemoryServer server = new HttpMemoryServer(cfg, gated, tokens)) {
                server.start();
                String base = "http://127.0.0.1:" + server.boundPort();
                String searchBody = "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5}";

                ExecutorService clientPool = Executors.newFixedThreadPool(8);
                try {
                    List<Future<HttpResponse<String>>> queuedSearches = new ArrayList<>();
                    for (int i = 0; i < 6; i++) {
                        queuedSearches.add(clientPool.submit(
                                () -> send("POST", base + "/v1/memory/search", "tok-sat", searchBody)));
                    }
                    assertThat(twoActive.await(5, TimeUnit.SECONDS)).isTrue();
                    awaitCondition(() -> server.availableHeavyPermits() == 0, 5_000L);

                    // 重通道许可耗尽：第 7 路 search / consolidate / batch / mcp 全部立即 429
                    assertThat(send("POST", base + "/v1/memory/search", "tok-sat", searchBody).statusCode())
                            .isEqualTo(429);
                    assertThat(send("POST", base + "/v1/memory/consolidate", "tok-sat",
                            "{\"agent_id\":\"a0\",\"dry_run\":true}").statusCode())
                            .isEqualTo(429);
                    assertThat(send("POST", base + "/v1/memory/batch", "tok-sat",
                            "{\"atomic\":false,\"records\":[{\"id\":\"b1\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"x\"}]}")
                            .statusCode())
                            .isEqualTo(429);
                    assertThat(send("POST", base + "/mcp", "tok-sat",
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").statusCode())
                            .isEqualTo(429);

                    // 预留轻通道许可始终畅通：healthz / GET / stats 全部 200
                    assertThat(send("GET", base + "/v1/healthz", null, null).statusCode()).isEqualTo(200);
                    assertThat(send("GET", base + "/v1/memory/records/hot-sat?agent_id=a0", "tok-sat", null).statusCode())
                            .isEqualTo(200);
                    assertThat(send("GET", base + "/v1/memory/stats?agent_id=a0", "tok-sat", null).statusCode())
                            .isEqualTo(200);

                    release.countDown();
                    for (Future<HttpResponse<String>> f : queuedSearches) {
                        assertThat(f.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
                    }
                } finally {
                    release.countDown();
                    clientPool.shutdownNow();
                }

                awaitZeroInFlight(server);
                assertThat(server.availableGlobalPermits()).isEqualTo(8);
                assertThat(server.availableHeavyPermits()).isEqualTo(6);
            }
        }
    }

    @Test
    void consolidateBatchAndMcpRunOnHeavyLaneAndRestorePermitsAfterErrors(@TempDir Path dir) throws Exception {
        Path tokFile = writeTokens(dir, "tok-heavy-routes");
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000,
                2, 16, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);

        AtomicReference<String> consolidateThread = new AtomicReference<>();
        AtomicReference<String> batchPutThread = new AtomicReference<>();
        AtomicReference<String> mcpSearchThread = new AtomicReference<>();
        AtomicBoolean failSearchUnexpectedly = new AtomicBoolean(false);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore delegate = new DefaultMemoryStore(mem, cfg, tokens)) {
            MemoryStore spy = new DelegatingMemoryStore(delegate) {
                @Override
                public MemoryRecord put(PutMemory request) {
                    batchPutThread.set(Thread.currentThread().getName());
                    return super.put(request);
                }

                @Override
                public SearchResult search(MemoryQuery query) {
                    mcpSearchThread.set(Thread.currentThread().getName());
                    if (failSearchUnexpectedly.get()) {
                        throw new IllegalStateException("synthetic heavy failure");
                    }
                    return super.search(query);
                }

                @Override
                public ConsolidateResult consolidate(ConsolidateRequest request) {
                    consolidateThread.set(Thread.currentThread().getName());
                    return super.consolidate(request);
                }
            };

            try (HttpMemoryServer server = new HttpMemoryServer(cfg, spy, tokens)) {
                server.start();
                String base = "http://127.0.0.1:" + server.boundPort();
                int initialHeavy = server.availableHeavyPermits();

                // 1. batch / consolidate / mcp 均落入重池线程
                assertThat(send("POST", base + "/v1/memory/batch", "tok-heavy-routes",
                        "{\"atomic\":false,\"records\":[{\"id\":\"b1\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"hello\",\"embedding\":[1.0,0.0]}]}")
                        .statusCode()).isEqualTo(200);
                assertThat(batchPutThread.get()).startsWith("agent-memory-http-heavy-");

                assertThat(send("POST", base + "/v1/memory/consolidate", "tok-heavy-routes",
                        "{\"agent_id\":\"a0\",\"dry_run\":true}").statusCode()).isEqualTo(200);
                assertThat(consolidateThread.get()).startsWith("agent-memory-http-heavy-");

                assertThat(send("POST", base + "/mcp", "tok-heavy-routes",
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\",\"arguments\":{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5}}}")
                        .statusCode()).isEqualTo(200);
                assertThat(mcpSearchThread.get()).startsWith("agent-memory-http-heavy-");

                // 2. 重池 422 / 403 / 500 异常路径均必须准确计数并释放双信号量与 inFlight
                assertThat(send("POST", base + "/v1/memory/search", "tok-heavy-routes",
                        "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":0}").statusCode())
                        .isEqualTo(422);
                assertThat(send("POST", base + "/mcp", "tok-heavy-routes",
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_stats\",\"arguments\":{\"tenant_id\":\"t0\",\"agent_id\":\"a0\"}}}")
                        .statusCode()).isEqualTo(403);
                assertThat(server.authDeniedTotal()).isEqualTo(1L);

                failSearchUnexpectedly.set(true);
                assertThat(send("POST", base + "/v1/memory/search", "tok-heavy-routes",
                        "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5}").statusCode())
                        .isEqualTo(500);

                awaitZeroInFlight(server);
                assertThat(server.availableGlobalPermits()).isEqualTo(16);
                assertThat(server.availableHeavyPermits()).isEqualTo(initialHeavy);
            }
        }
    }

    @Test
    void drainTracksHeavyInFlightCloseNeverInterruptsHeavyWorkerAndSinglePermitConfigWorks(@TempDir Path dir)
            throws Exception {
        Path tokFile = writeTokens(dir, "tok-drain");
        // 同时覆盖 maxConcurrent=1 边界分支（lightReserve=0, heavyMaxConcurrent=1）
        AgentMemoryConfig singleCfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                16L << 20, 10_000, 1_000,
                1, 1, 256 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean heavyInterrupted = new AtomicBoolean(false);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore delegate = new DefaultMemoryStore(mem, singleCfg, tokens)) {
            seedRecord(delegate, "k-drain", "drain payload");
            MemoryStore slowHeavy = new DelegatingMemoryStore(delegate) {
                @Override
                public SearchResult search(MemoryQuery query) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        heavyInterrupted.set(true);
                        Thread.currentThread().interrupt();
                    }
                    return super.search(query);
                }
            };

            try (HttpMemoryServer server = new HttpMemoryServer(singleCfg, slowHeavy, tokens)) {
                server.start();
                assertThat(server.availableGlobalPermits()).isEqualTo(1);
                assertThat(server.availableHeavyPermits()).isEqualTo(1);

                String base = "http://127.0.0.1:" + server.boundPort();
                ExecutorService clientPool = Executors.newSingleThreadExecutor();
                try {
                    Future<HttpResponse<String>> call = clientPool.submit(() -> send(
                            "POST", base + "/v1/memory/search", "tok-drain",
                            "{\"agent_id\":\"a0\",\"query_embedding\":[1.0,0.0],\"top_k\":5}"));
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

                    // 重请求仍在执行，短排空必须返回 false
                    assertThat(server.stopAcceptingAndDrain(50L)).isFalse();
                    release.countDown();
                    try {
                        call.get(5, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        // stop(0) 关闭连接可能引发客户端 IO 异常，属预期
                    }
                } finally {
                    release.countDown();
                    clientPool.shutdownNow();
                }
            }
            assertThat(heavyInterrupted).isFalse();
        }
    }

    private static Path writeTokens(Path dir, String token) throws Exception {
        Path file = dir.resolve("tokens-" + token + ".json");
        Files.writeString(file, "{\"t0\":\"" + token + "\"}", StandardCharsets.UTF_8);
        return file;
    }

    private static void seedRecord(DefaultMemoryStore store, String id, String text) {
        MemoryScope scope = new MemoryScope("t0", "a0", "s0");
        store.put(new PutMemory(scope, id, MemoryKind.SEMANTIC, text,
                new float[]{1.0f, 0.0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitZeroInFlight(HttpMemoryServer server) throws Exception {
        awaitCondition(() -> server.inFlightCount() == 0, 5_000L);
        assertThat(server.inFlightCount()).isZero();
    }

    private static void awaitCondition(java.util.function.BooleanSupplier cond, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(cond.getAsBoolean()).isTrue();
    }

    private static HttpResponse<String> send(String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            b.header("Content-Type", "application/json; charset=utf-8");
            b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static class DelegatingMemoryStore implements MemoryStore {
        private final MemoryStore delegate;

        DelegatingMemoryStore(MemoryStore delegate) {
            this.delegate = delegate;
        }

        @Override public MemoryRecord put(PutMemory request) { return delegate.put(request); }
        @Override public Optional<MemoryRecord> get(MemoryKey key, boolean includeEmbedding) { return delegate.get(key, includeEmbedding); }
        @Override public Optional<MemoryRecord> getAndTouch(MemoryKey key, long t, boolean inc) { return delegate.getAndTouch(key, t, inc); }
        @Override public boolean delete(MemoryKey key) { return delegate.delete(key); }
        @Override public SearchResult search(MemoryQuery query) { return delegate.search(query); }
        @Override public MemoryStats statsForTenant(String tenantId) { return delegate.statsForTenant(tenantId); }
        @Override public MemoryStats statsForNamespace(MemoryScope ns) { return delegate.statsForNamespace(ns); }
        @Override public AppendEventResult appendEvent(MemoryScope s, String e, Integer m) { return delegate.appendEvent(s, e, m); }
        @Override public SessionEventsPage recentEvents(MemoryScope s, String a, int l) { return delegate.recentEvents(s, a, l); }
        @Override public ConsolidateResult consolidate(ConsolidateRequest request) { return delegate.consolidate(request); }
        @Override public void close() { delegate.close(); }
    }
}
