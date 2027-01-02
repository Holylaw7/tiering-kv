package io.tieringkv.agentmemory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.SearchResult;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.codec.CorruptRecordException;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.codec.RecordCodec;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.core.EpisodicMemoryOps;
import io.tieringkv.agentmemory.core.ScopeLocks;
import io.tieringkv.agentmemory.http.HttpMemoryServer;
import io.tieringkv.agentmemory.http.JsonApiCodec;
import io.tieringkv.agentmemory.index.ExactFlatIndex;
import io.tieringkv.agentmemory.index.NamespaceIndexCatalog;
import io.tieringkv.agentmemory.runtime.AgentMemoryExtension;
import io.tieringkv.agentmemory.store.KvMemoryRepository;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.extension.ServerExtensionContext;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.CRC32C;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 红队审计修复（AM-P0-01 + AM-P1-01..07 + 高价值 P2）Red -> Green 专项回归测试集。
 */
class AuditRemediationRedGreenTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static TieringConfig tieringConfigWithResp(String host, String password) {
        TieringConfig base = TieringConfig.defaults();
        TieringConfig.Server srv = new TieringConfig.Server(
                host, 0, 1000, 0, password, TieringConfig.Server.Tls.disabled(), true);
        return new TieringConfig(
                srv, base.workers(), base.memory(), base.wal(), base.cache(),
                base.tiering(), base.gc(), base.txn(), base.storage(), base.vector(), base.observability());
    }

    private static AgentMemoryConfig simpleCfg(Path tokensFile, Path portFile, long indexBudget, int maxPerNs) {
        return new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokensFile, portFile,
                indexBudget, maxPerNs, 1000,
                2, 16, 256 * 1024, 32 * 1024, 512,
                8, 4, 60_000L, true);
    }

    @Test
    void amP001_respSecurityGuardFailsClosedUnlessLoopbackAndPasswordOrExplicitOverride(@TempDir Path dir)
            throws Exception {
        Path tok = dir.resolve("tokens.json");
        Files.writeString(tok, "{\"t00\":\"tok-0\"}", StandardCharsets.UTF_8);

        try (MemTable mem = MemTable.create()) {
            // 1. 默认 0.0.0.0 无密码 -> Fail-Closed 拒绝
            ServerExtensionContext insecureDefault = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true", "agent-memory.tokens-file", tok.toString()),
                    null, tieringConfigWithResp("0.0.0.0", null), mem, new MetricsRegistry(), k -> null, k -> null);
            assertThatThrownBy(() -> new AgentMemoryExtension().initialize(insecureDefault))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("allow-insecure-resp");

            // 2. loopback 无密码 -> 拒绝
            ServerExtensionContext loopbackNoPass = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true", "agent-memory.tokens-file", tok.toString()),
                    null, tieringConfigWithResp("127.0.0.1", ""), mem, new MetricsRegistry(), k -> null, k -> null);
            assertThatThrownBy(() -> new AgentMemoryExtension().initialize(loopbackNoPass))
                    .isInstanceOf(IllegalStateException.class);

            // 3. 非 loopback 有密码 -> 拒绝
            ServerExtensionContext nonLoopbackWithPass = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true", "agent-memory.tokens-file", tok.toString()),
                    null, tieringConfigWithResp("0.0.0.0", "admin-pass"), mem, new MetricsRegistry(), k -> null, k -> null);
            assertThatThrownBy(() -> new AgentMemoryExtension().initialize(nonLoopbackWithPass))
                    .isInstanceOf(IllegalStateException.class);

            // 4. loopback + 密码 -> 允许
            AgentMemoryExtension secureExt = new AgentMemoryExtension();
            ServerExtensionContext secureCtx = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true", "agent-memory.tokens-file", tok.toString()),
                    null, tieringConfigWithResp("127.0.0.1", "admin-pass"), mem, new MetricsRegistry(), k -> null, k -> null);
            try {
                assertThat(secureExt.initialize(secureCtx)).isTrue();
            } finally {
                secureExt.close();
            }

            // 5. 显式 allow-insecure-resp=true -> 允许（开发/基准测试）
            AgentMemoryExtension devExt = new AgentMemoryExtension();
            ServerExtensionContext devCtx = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true",
                            "agent-memory.tokens-file", tok.toString(),
                            "agent-memory.allow-insecure-resp", "true"),
                    null, tieringConfigWithResp("0.0.0.0", null), mem, new MetricsRegistry(), k -> null, k -> null);
            try {
                assertThat(devExt.initialize(devCtx)).isTrue();
            } finally {
                devExt.close();
            }
        }
    }

    @Test
    void amP101_and_amP214_tagLimitsAndResidentBytesIncludeTagsAndReferenceArrays() {
        // 超过 64 个 tag -> 422 VALIDATION_ERROR
        String tooManyTags = IntStream.range(0, 65).mapToObj(i -> "t" + i).collect(Collectors.joining(","));
        assertThatThrownBy(() -> MemoryLimits.validateMetadata(Map.of("tags", tooManyTags)))
                .isInstanceOf(MemoryException.class)
                .hasMessageContaining("64");

        // 单个 tag > 128 字符 -> 422
        assertThatThrownBy(() -> MemoryLimits.validateMetadata(Map.of("tags", "x".repeat(129))))
                .isInstanceOf(MemoryException.class);

        // required_tags > 64 -> 422
        Set<String> tooManyReq = IntStream.range(0, 65).mapToObj(i -> "t" + i).collect(Collectors.toSet());
        assertThatThrownBy(() -> MemoryLimits.validateRequiredTags(tooManyReq))
                .isInstanceOf(MemoryException.class);

        // 64 个长 tag 纳入 ExactFlatIndex.residentBytes 账本，杜绝低维大 tags 漏计
        String bigValidTags = IntStream.range(0, 60)
                .mapToObj(i -> String.format("tag-%02d-%s", i, "a".repeat(40)))
                .collect(Collectors.joining(","));
        ExactFlatIndex index = new ExactFlatIndex(100);
        MemoryScope scope = new MemoryScope("t00", "a0", "sess-long-name");
        float[] vec = new float[]{1f, 0f, 0f, 0f};
        MemoryRecord withBigTags = new MemoryRecord(
                new MemoryKey(scope, "rec-big-tags"), MemoryKind.SEMANTIC, "body",
                vec, 1.0, Map.of("tags", bigValidTags), 0.5, 1000L, 1000L, MemoryRecord.NO_EXPIRY, 1L, null);
        index.upsert(withBigTags, 1000L);
        index.trimToSize();
        // 仅 4 维向量只有 16B，但 60 个 47 字符 tag + Set/String 对象必须显著计入 residentBytes（> 8 KiB）
        assertThat(index.residentBytes()).isGreaterThan(8_000L);

        // Set-based containsAllTags 正确性
        assertThat(ExactFlatIndex.containsAllTags(ExactFlatIndex.parseTagSet(Map.of("tags", "a,b,c")), Set.of("a", "c")))
                .isTrue();
        assertThat(ExactFlatIndex.containsAllTags(ExactFlatIndex.parseTagSet(Map.of("tags", "a,b")), Set.of("a", "z")))
                .isFalse();
    }

    @Test
    void amP102_and_amP201_versionCheckedStaleCleanupAndVersionRecheckOnSearch() {
        // 1. ExactFlatIndex.removeIfVersionMatches 绝不误删新版本槽位
        ExactFlatIndex idx = new ExactFlatIndex(10);
        MemoryScope scope = new MemoryScope("t00", "agent-00", "s1");
        MemoryRecord v1 = new MemoryRecord(new MemoryKey(scope, "r1"), MemoryKind.SEMANTIC, "v1",
                new float[]{1f, 0f}, 1.0, Map.of(), 0.5, 1000L, 1000L, MemoryRecord.NO_EXPIRY, 1L, null);
        MemoryRecord v2 = new MemoryRecord(new MemoryKey(scope, "r1"), MemoryKind.SEMANTIC, "v2",
                new float[]{0f, 1f}, 1.0, Map.of(), 0.5, 1000L, 2000L, MemoryRecord.NO_EXPIRY, 2L, null);
        idx.upsert(v1, 1000L);
        idx.upsert(v2, 2000L);
        assertThat(idx.removeIfVersionMatches("r1", 1L)).isFalse();
        assertThat(idx.liveCount()).isEqualTo(1);
        assertThat(idx.removeIfVersionMatches("r1", 2L)).isTrue();
        assertThat(idx.liveCount()).isZero();

        // 2. AM-P2-01: 搜索回查发现 live.version != cand.version 时丢弃旧分候选，绝不把新正文与旧相似度混拼
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok-0");
        try (DefaultMemoryStore store = new DefaultMemoryStore(mem, simpleCfg(null, null, 8L << 20, 100), tokens)) {
            store.put(new PutMemory(scope, "r1", MemoryKind.SEMANTIC, "old text",
                    new float[]{1f, 0f}, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            // 触发索引懒加载（记录 version=1, emb=[1,0]）
            SearchResult first = store.search(new MemoryQuery(
                    scope, new float[]{1f, 0f}, 5, null, Map.of(), Set.of(), null, null, true, null));
            assertThat(first.hits()).hasSize(1);
            assertThat(first.hits().get(0).text()).isEqualTo("old text");

            // 模拟底层 KV 并发升级到 version=2（未同步索引），再搜索应丢弃旧分候选
            MemoryRecord kvV2 = new MemoryRecord(new MemoryKey(scope, "r1"), MemoryKind.SEMANTIC, "new text",
                    new float[]{0f, 1f}, 1.0, Map.of(), 0.5, 1000L, 2000L, MemoryRecord.NO_EXPIRY, 2L, null);
            mem.put(NamespaceKeys.recordKey("t00", "agent-00", "r1"), RecordCodec.encode(kvV2));

            SearchResult staleChecked = store.search(new MemoryQuery(
                    scope, new float[]{1f, 0f}, 5, null, Map.of(), Set.of(), null, null, true, null));
            assertThat(staleChecked.hits()).isEmpty();
        }
    }

    @Test
    void amP103_startupDimToctouBlockedForNewAndUpdateAndMixedDimBuildReturnsStructured409() throws Exception {
        MemTable raw = MemTable.create(new MemoryManager(16L << 20));
        MemoryScope ns = new MemoryScope("t00", "agent-00", "s1");
        MemoryRecord dim4 = new MemoryRecord(new MemoryKey(ns, "existing-1"), MemoryKind.SEMANTIC, "d4",
                new float[]{1f, 0f, 0f, 0f}, 1.0, Map.of(), 0.5, 1000L, 1000L, MemoryRecord.NO_EXPIRY, 1L, null);
        raw.put(NamespaceKeys.recordKey("t00", "agent-00", "existing-1"), RecordCodec.encode(dim4));

        CountDownLatch scanEntered = new CountDownLatch(1);
        CountDownLatch releaseScan = new CountDownLatch(1);
        PausingEngine engine = new PausingEngine(raw, scanEntered, releaseScan, false);
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok-0");
        AgentMemoryConfig cfg = simpleCfg(null, null, 8L << 20, 100);

        try (DefaultMemoryStore store = new DefaultMemoryStore(engine, cfg, tokens)) {
            store.startBackgroundReconcile();
            assertThat(scanEntered.await(5, TimeUnit.SECONDS)).isTrue();

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                // 扫描未结束时并发发起：1) 异维新写入；2) 异维更新已有记录 -> 均应等待头扫描并被 422 拒绝
                Future<?> newWrite = pool.submit(() -> store.put(new PutMemory(
                        ns, "new-dim8", MemoryKind.SEMANTIC, "bad new",
                        new float[8], Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null)));
                Future<?> updateWrite = pool.submit(() -> store.put(new PutMemory(
                        ns, "existing-1", MemoryKind.SEMANTIC, "bad update",
                        new float[8], Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null)));

                Thread.sleep(50L);
                releaseScan.countDown();

                assertThatThrownBy(() -> newWrite.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(MemoryException.class)
                        .getCause()
                        .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(422);
                assertThatThrownBy(() -> updateWrite.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(MemoryException.class)
                        .getCause()
                        .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(422);
            } finally {
                pool.shutdownNow();
            }
        }

        // 若外部损坏已在存储中混入异维记录，buildAndRegisterIndex 应返回结构化 409 CONFLICT 而非未捕获 500
        MemoryRecord dim8Corrupt = new MemoryRecord(new MemoryKey(ns, "injected-d8"), MemoryKind.SEMANTIC, "d8",
                new float[]{1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f}, 1.0, Map.of(), 0.5, 1000L, 1000L, MemoryRecord.NO_EXPIRY, 1L, null);
        raw.put(NamespaceKeys.recordKey("t00", "agent-00", "injected-d8"), RecordCodec.encode(dim8Corrupt));
        try (DefaultMemoryStore mixedStore = new DefaultMemoryStore(raw, cfg, tokens)) {
            assertThatThrownBy(() -> mixedStore.search(new MemoryQuery(
                    ns, new float[]{1f, 0f, 0f, 0f}, 5, null, Map.of(), Set.of(), null, null, true, null)))
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(409);
        }
    }

    @Test
    void amP104_portFileFailureRollsBackHttpServerWithoutLeakingThreadsOrPort(@TempDir Path dir) throws Exception {
        Path tok = dir.resolve("tokens.json");
        Files.writeString(tok, "{\"t00\":\"tok-0\"}", StandardCharsets.UTF_8);
        // 让 port-file 的父路径是一个普通文件，必然触发 writePortFileAtomically IOException
        Path blockerFile = dir.resolve("not-a-dir");
        Files.writeString(blockerFile, "file", StandardCharsets.UTF_8);
        Path impossiblePortFile = blockerFile.resolve("am.port");

        long httpThreadsBefore = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().contains("HTTP-Dispatcher") || t.getName().startsWith("agent-memory-http-"))
                .count();

        try (MemTable mem = MemTable.create()) {
            AgentMemoryExtension ext = new AgentMemoryExtension();
            ServerExtensionContext ctx = new ServerExtensionContext(
                    Map.of("agent-memory.enabled", "true",
                            "agent-memory.port", "0",
                            "agent-memory.port-file", impossiblePortFile.toString(),
                            "agent-memory.tokens-file", tok.toString(),
                            "agent-memory.allow-insecure-resp", "true"),
                    null, TieringConfig.defaults(), mem, new MetricsRegistry(), k -> null, k -> null);
            assertThat(ext.initialize(ctx)).isTrue();
            assertThatThrownBy(() -> ext.onStarted(ctx)).isInstanceOf(IOException.class);
            assertThat(ext.boundPort()).isEqualTo(-1);
            ext.close();

            // 等待 dispatcher 退出并断言零线程泄漏
            long deadline = System.currentTimeMillis() + 3_000L;
            long httpThreadsAfter = Long.MAX_VALUE;
            while (System.currentTimeMillis() < deadline) {
                httpThreadsAfter = Thread.getAllStackTraces().keySet().stream()
                        .filter(t -> t.getName().contains("HTTP-Dispatcher") || t.getName().startsWith("agent-memory-http-"))
                        .count();
                if (httpThreadsAfter <= httpThreadsBefore) {
                    break;
                }
                Thread.sleep(25L);
            }
            assertThat(httpThreadsAfter).isLessThanOrEqualTo(httpThreadsBefore);
        }
    }

    @Test
    void amP105_httpDrainReturnsFalseWhenInFlightExceedsTimeoutAndCloseNeverInterruptsWorker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean wasInterrupted = new AtomicBoolean(false);

        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok-0");
        AgentMemoryConfig cfg = simpleCfg(null, null, 8L << 20, 100);
        MemTable mem = MemTable.create();
        DefaultMemoryStore delegate = new DefaultMemoryStore(mem, cfg, tokens);

        io.tieringkv.agentmemory.api.MemoryStore slowStore = new io.tieringkv.agentmemory.api.MemoryStore() {
            @Override public MemoryRecord put(PutMemory request) { return delegate.put(request); }
            @Override public java.util.Optional<MemoryRecord> get(MemoryKey key, boolean includeEmbedding) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    wasInterrupted.set(true);
                    Thread.currentThread().interrupt();
                }
                return delegate.get(key, includeEmbedding);
            }
            @Override public java.util.Optional<MemoryRecord> getAndTouch(MemoryKey key, long t, boolean inc) { return delegate.getAndTouch(key, t, inc); }
            @Override public boolean delete(MemoryKey key) { return delegate.delete(key); }
            @Override public SearchResult search(MemoryQuery query) { return delegate.search(query); }
            @Override public io.tieringkv.agentmemory.api.MemoryStats statsForTenant(String tenantId) { return delegate.statsForTenant(tenantId); }
            @Override public io.tieringkv.agentmemory.api.MemoryStats statsForNamespace(MemoryScope ns) { return delegate.statsForNamespace(ns); }
            @Override public io.tieringkv.agentmemory.api.AppendEventResult appendEvent(MemoryScope s, String e, Integer m) { return delegate.appendEvent(s, e, m); }
            @Override public SessionEventsPage recentEvents(MemoryScope s, String a, int l) { return delegate.recentEvents(s, a, l); }
            @Override public void close() { delegate.close(); }
        };

        try (HttpMemoryServer server = new HttpMemoryServer(cfg, slowStore, tokens)) {
            server.start();
            String base = "http://127.0.0.1:" + server.boundPort();
            ExecutorService clientPool = Executors.newSingleThreadExecutor();
            try {
                Future<?> slowCall = clientPool.submit(() -> {
                    try {
                        HTTP.send(HttpRequest.newBuilder(URI.create(base + "/v1/memory/records/x?agent_id=a"))
                                .header("Authorization", "Bearer tok-0").GET().build(),
                                HttpResponse.BodyHandlers.ofString());
                    } catch (Exception ignored) {
                    }
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                // 50ms 排空超时，应返回 false（向 ShutdownManager 报告未静默）
                assertThat(server.stopAcceptingAndDrain(50L)).isFalse();
                release.countDown();
                slowCall.get(5, TimeUnit.SECONDS);
            } finally {
                clientPool.shutdownNow();
            }
        } finally {
            delegate.close();
        }
        assertThat(wasInterrupted).isFalse();
    }

    @Test
    void amP106_expiredSlotsReclaimedAndCapacityNeverExceedsMaxCapacity() {
        ExactFlatIndex index = new ExactFlatIndex(4);
        MemoryScope scope = new MemoryScope("t00", "agent-00", "s1");
        float[] vec = new float[]{1f, 0f, 0f, 0f};

        for (int i = 0; i < 4; i++) {
            MemoryRecord r = new MemoryRecord(new MemoryKey(scope, "ttl-" + i), MemoryKind.WORKING, "t",
                    vec, 1.0, Map.of(), 0.5, 1000L, 1000L, 2000L, 1L, null);
            index.upsert(r, 1000L);
        }
        assertThat(index.capacity()).isEqualTo(4);
        assertThat(index.liveCount()).isEqualTo(4);

        // 全部未过期时，第 5 条必须硬顶拒绝
        MemoryRecord overflow = new MemoryRecord(new MemoryKey(scope, "overflow"), MemoryKind.WORKING, "t",
                vec, 1.0, Map.of(), 0.5, 1500L, 1500L, 5000L, 1L, null);
        assertThatThrownBy(() -> index.upsert(overflow, 1500L))
                .isInstanceOf(MemoryException.class);
        assertThat(index.capacity()).isEqualTo(4);

        // 时钟推进至 3000ms（全部 4 条过期），循环写入 50 轮新 TTL 记录：过期槽自动回收、capacity 始终 <= 4
        long now = 3000L;
        for (int round = 0; round < 50; round++) {
            for (int j = 0; j < 4; j++) {
                MemoryRecord next = new MemoryRecord(
                        new MemoryKey(scope, "r-" + round + "-" + j), MemoryKind.WORKING, "t",
                        vec, 1.0, Map.of(), 0.5, now, now, now + 100L, 1L, null);
                index.upsert(next, now);
            }
            assertThat(index.capacity()).isLessThanOrEqualTo(4);
            assertThat(index.liveCount()).isEqualTo(4);
            now += 200L;
        }
    }

    @Test
    void amP107_amP213_amP215_amP205_o02_o05_httpAuthBeforeBodyLimitsAndErrorMapping(@TempDir Path dir)
            throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, """
                {
                  "tokens": [
                    {"token": "tok-scoped", "tenant": "t00", "agents": ["agent-00"]},
                    {"token": "tok-wild",   "tenant": "t01", "agents": ["*"]}
                  ]
                }
                """, StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = simpleCfg(tokFile, null, 8L << 20, 100);

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens);
             HttpMemoryServer server = new HttpMemoryServer(cfg, store, tokens)) {
            server.start();
            int port = server.boundPort();
            String base = "http://127.0.0.1:" + port;

            // 1. AM-P1-07: 未认证连接声明 Content-Length: 1000000 却不发任何 body，服务端必须先鉴权立返 401（绝不阻塞）
            try (Socket sock = new Socket("127.0.0.1", port)) {
                sock.setSoTimeout(3_000);
                OutputStream out = sock.getOutputStream();
                out.write(("POST /v1/memory/records HTTP/1.1\r\n"
                        + "Host: 127.0.0.1\r\n"
                        + "Content-Length: 1000000\r\n"
                        + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
                String statusLine = reader.readLine();
                assertThat(statusLine).contains("401");
            }

            // 2. AM-P1-07 + O-05: 超长 Authorization header (> 4 KiB) 立即 401 + 高频 401 限频不抛错
            String hugeAuth = "Bearer " + "x".repeat(5_000);
            for (int i = 0; i < 5; i++) {
                HttpResponse<String> r = HTTP.send(
                        HttpRequest.newBuilder(URI.create(base + "/v1/memory/stats"))
                                .header("Authorization", hugeAuth).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(r.statusCode()).isEqualTo(401);
            }

            // 3. AM-P2-15: 受限 token 无 agent_id 调 /v1/memory/stats -> 403，带允许 agent_id -> 200
            assertThat(send("GET", base + "/v1/memory/stats", "tok-scoped", null).statusCode()).isEqualTo(403);
            assertThat(send("GET", base + "/v1/memory/stats?agent_id=agent-00", "tok-scoped", null).statusCode())
                    .isEqualTo(200);
            assertThat(send("GET", base + "/v1/memory/stats", "tok-wild", null).statusCode()).isEqualTo(200);

            // 4. AM-P2-13: 控制字符 session_id 在 records/search/events/batch 均返 422（绝不 500，batch 不中途逃逸）
            assertThat(send("POST", base + "/v1/memory/records", "tok-wild",
                    "{\"agent_id\":\"a0\",\"session_id\":\"bad\\u0000sess\",\"kind\":\"semantic\",\"text\":\"x\"}")
                    .statusCode()).isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/search", "tok-wild",
                    "{\"agent_id\":\"a0\",\"session_id\":\"bad\\u0000sess\",\"query_embedding\":[1.0]}")
                    .statusCode()).isEqualTo(422);
            assertThat(send("POST", base + "/v1/memory/sessions/bad%00sess/events", "tok-wild",
                    "{\"agent_id\":\"a0\",\"event\":{\"k\":1}}").statusCode()).isEqualTo(422);
            assertThat(send("GET", base + "/v1/memory/sessions/bad%00sess/events?agent_id=a0", "tok-wild", null)
                    .statusCode()).isEqualTo(422);

            HttpResponse<String> batchCtrl = send("POST", base + "/v1/memory/batch", "tok-wild",
                    "{\"atomic\":false,\"records\":["
                            + "{\"id\":\"ok-1\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"ok\"},"
                            + "{\"id\":\"bad-2\",\"agent_id\":\"a0\",\"session_id\":\"x\\u0000y\",\"kind\":\"semantic\",\"text\":\"bad\"},"
                            + "{\"id\":\"ok-3\",\"agent_id\":\"a0\",\"kind\":\"semantic\",\"text\":\"ok3\"}"
                            + "]}");
            assertThat(batchCtrl.statusCode()).isEqualTo(200);
            JsonNode bRes = MAPPER.readTree(batchCtrl.body()).get("results");
            assertThat(bRes.get(0).get("status").asInt()).isEqualTo(201);
            assertThat(bRes.get(1).get("status").asInt()).isEqualTo(422);
            assertThat(bRes.get(2).get("status").asInt()).isEqualTo(201);

            // 5. AM-P2-05 + O-02 + AM-P2-06:
            // (a) max_events_per_bucket 高于服务端配置 (8) -> 422
            assertThat(send("POST", base + "/v1/memory/sessions/s1/events", "tok-wild",
                    "{\"agent_id\":\"a0\",\"event\":\"e\",\"max_events_per_bucket\":9}").statusCode()).isEqualTo(422);
            // (b) limit=4294967297（防 long->int 窄化回绕成 1）-> 422
            assertThat(send("GET", base + "/v1/memory/sessions/s1/events?agent_id=a0&limit=4294967297",
                    "tok-wild", null).statusCode()).isEqualTo(422);
            // (c) after_id 超 64 字符 -> 422；前导零规范化不反射原串
            assertThat(send("GET", base + "/v1/memory/sessions/s1/events?agent_id=a0&after_id=" + "0".repeat(70) + "-1",
                    "tok-wild", null).statusCode()).isEqualTo(422);
            HttpResponse<String> normCur = send("GET",
                    base + "/v1/memory/sessions/s1/events?agent_id=a0&after_id=000100-0002", "tok-wild", null);
            assertThat(normCur.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(normCur.body()).get("cursor").asText()).isEqualTo("100-2");
            // (d) 8,192 个 \u0001 转义后 > 32 KiB：取消首条豁免，响应严格 <= 32 KiB 且 truncated=true
            String escapedBoom = "\\u0001".repeat(8_192);
            assertThat(send("POST", base + "/v1/memory/sessions/s-big/events", "tok-wild",
                    "{\"agent_id\":\"a0\",\"event\":\"" + escapedBoom + "\"}").statusCode()).isEqualTo(201);
            HttpResponse<String> evBig = send("GET",
                    base + "/v1/memory/sessions/s-big/events?agent_id=a0&limit=50", "tok-wild", null);
            assertThat(evBig.statusCode()).isEqualTo(200);
            assertThat(evBig.body().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1024);
            JsonNode evBigJson = MAPPER.readTree(evBig.body());
            assertThat(evBigJson.get("truncated").asBoolean()).isTrue();
            assertThat(evBigJson.get("items").size()).isZero();
        }
    }

    @Test
    void amP203_amP208_amP209_amP210_amP216_catalogClockCodecAndTokenRedaction() throws Exception {
        // 1. AM-P2-16: 畸形未加引号 token JSON 必须剥离 Jackson cause，绝不泄露明文 token
        String secret = "SUPER_SECRET_UNQUOTED_TOKEN_987654";
        assertThatThrownBy(() -> TokenRegistry.fromJson("{\"t00\": " + secret + "}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasNoCause()
                .hasMessageNotContaining(secret);

        // 2. AM-P2-09: headerDim != tailDim、includeEmbedding=false 遇到 NaN、decoded.id != key.id
        MemoryScope ns = new MemoryScope("t00", "a0", "s1");
        MemoryRecord valid = new MemoryRecord(new MemoryKey(ns, "id-A"), MemoryKind.SEMANTIC, "body",
                new float[]{1f, 2f}, Math.sqrt(5.0), Map.of(), 0.5, 1000L, 1000L, MemoryRecord.NO_EXPIRY, 1L, null);
        byte[] raw = RecordCodec.encode(valid);
        // 篡改 headerDim（offset 48）并重算 CRC32C -> 必须拒绝
        byte[] badHeaderDim = raw.clone();
        ByteBuffer.wrap(badHeaderDim).order(ByteOrder.BIG_ENDIAN).putInt(48, 3);
        recomputeCrc(badHeaderDim);
        assertThatThrownBy(() -> RecordCodec.decode(badHeaderDim, true)).isInstanceOf(CorruptRecordException.class);
        assertThatThrownBy(() -> RecordCodec.decode(badHeaderDim, false)).isInstanceOf(CorruptRecordException.class);

        // 篡改尾部 float 为 NaN 并重算 CRC32C -> includeEmbedding=false 也必须拒绝
        byte[] nanVec = raw.clone();
        int floatOffset = nanVec.length - 4 - 8;
        ByteBuffer.wrap(nanVec, floatOffset, 4).order(ByteOrder.LITTLE_ENDIAN).putFloat(Float.NaN);
        recomputeCrc(nanVec);
        assertThatThrownBy(() -> RecordCodec.decode(nanVec, false)).isInstanceOf(CorruptRecordException.class);

        // 将 payload(id-A) 写入键 id-B -> KvMemoryRepository.getRecord 必须拒绝返回 empty
        MemTable mem = MemTable.create();
        mem.put(NamespaceKeys.recordKey("t00", "a0", "id-B"), raw);
        KvMemoryRepository repo = new KvMemoryRepository(mem, () -> 1000L);
        assertThat(repo.getRecord(new MemoryKey(ns, "id-B"), false)).isEmpty();

        // 3. AM-P2-08: 时钟恰好跨过 TTL 边界续活时，liveCount 精确为 1 不漂移
        AtomicLong clock = new AtomicLong(1_000L);
        MemTable ttlMem = MemTable.create();
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok-0");
        try (DefaultMemoryStore store = new DefaultMemoryStore(
                ttlMem, simpleCfg(null, null, 8L << 20, 100), tokens, clock::get)) {
            MemoryRecord created = store.put(new PutMemory(ns, "ttl-edge", MemoryKind.WORKING, "x",
                    new float[]{1f, 0f}, Map.of(), 0.5, 100L, null));
            assertThat(store.statsForTenant("t00").records()).isEqualTo(1L);
            // 模拟在 expiresAt=1100 时刻被目录 purge 后同毫秒 renew
            clock.set(1_100L);
            MemoryRecord renewed = new MemoryRecord(created.key(), MemoryKind.WORKING, "x",
                    new float[]{1f, 0f}, 1.0, Map.of(), 0.5, 1_000L, 1_100L, 5_000L, 2L, null);
            store.catalog().onRecordPut(renewed, false, 1_100L);
            assertThat(store.statsForTenant("t00").records()).isEqualTo(1L);
        }

        // 4. AM-P2-03 + AM-P2-10: 头扫描超时 fail-closed，且 close() 停止并 join 扫描线程不回填
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MemTable scanMem = MemTable.create();
        scanMem.put(NamespaceKeys.recordKey("t00", "a0", "r1"), raw);
        PausingEngine slowScan = new PausingEngine(scanMem, entered, release, false);
        NamespaceIndexCatalog timeoutCatalog = new NamespaceIndexCatalog(
                new KvMemoryRepository(slowScan, () -> 1000L), simpleCfg(null, null, 8L << 20, 100), tokens, 50L);
        timeoutCatalog.startBackgroundHeaderScan();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(timeoutCatalog.awaitHeaderScan()).isFalse();
        assertThatThrownBy(timeoutCatalog::requireHeaderScanComplete)
                .isInstanceOf(MemoryException.class)
                .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(503);
        // close() 中断并 join 扫描线程，finally 跳过回填
        release.countDown();
        timeoutCatalog.close();
        assertThat(timeoutCatalog.totalLiveRecordsApprox()).isZero();

        // 扫描异常时 fail-closed
        PausingEngine failingScan = new PausingEngine(scanMem, new CountDownLatch(1), new CountDownLatch(0), true);
        try (NamespaceIndexCatalog failCatalog = new NamespaceIndexCatalog(
                new KvMemoryRepository(failingScan, () -> 1000L), simpleCfg(null, null, 8L << 20, 100), tokens, 2_000L)) {
            failCatalog.runHeaderScanSync();
            assertThat(failCatalog.awaitHeaderScan()).isFalse();
            assertThatThrownBy(failCatalog::requireHeaderScanComplete)
                    .isInstanceOf(MemoryException.class)
                    .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(503);
        }
    }

    private static void recomputeCrc(byte[] bytes) {
        int payloadEnd = bytes.length - 4;
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, payloadEnd);
        int val = (int) crc.getValue();
        bytes[payloadEnd] = (byte) (val >>> 24);
        bytes[payloadEnd + 1] = (byte) (val >>> 16);
        bytes[payloadEnd + 2] = (byte) (val >>> 8);
        bytes[payloadEnd + 3] = (byte) val;
    }

    private static HttpResponse<String> send(String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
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

    private static final class PausingEngine implements StorageEngine {
        private final StorageEngine delegate;
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private final boolean throwOnScan;

        PausingEngine(StorageEngine delegate, CountDownLatch entered, CountDownLatch release, boolean throwOnScan) {
            this.delegate = delegate;
            this.entered = entered;
            this.release = release;
            this.throwOnScan = throwOnScan;
        }

        @Override public void put(byte[] key, byte[] value) { delegate.put(key, value); }
        @Override public void put(byte[] key, byte[] value, long ttlMillis) { delegate.put(key, value, ttlMillis); }
        @Override public byte[] get(byte[] key) { return delegate.get(key); }
        @Override public boolean delete(byte[] key) { return delegate.delete(key); }
        @Override public boolean exists(byte[] key) { return delegate.exists(key); }
        @Override public long size() { return delegate.size(); }

        @Override
        public StorageIterator iterator() {
            if (throwOnScan) {
                throw new IllegalStateException("simulated storage scan failure");
            }
            StorageIterator inner = delegate.iterator();
            return new StorageIterator() {
                private boolean paused;
                @Override public boolean hasNext() {
                    if (!paused) {
                        paused = true;
                        entered.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return inner.hasNext();
                }
                @Override public KeyValueEntry next() { return inner.next(); }
                @Override public void close() { inner.close(); }
            };
        }
    }
}
