package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.api.ScoringWeights;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.codec.CorruptRecordException;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.codec.RecordCodec;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenPrincipal;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.index.ExactFlatIndex;
import io.tieringkv.agentmemory.index.HybridScorer;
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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EdgeCasesAndCoverageTest {

    @Test
    void hybridScorerAndScoringWeightsCoverExactOverflowAndRecency() {
        MemoryScope scope = new MemoryScope("t00", "a", null);
        // Zero-norm query / vector -> cosine 0.0
        MemoryQuery zeroQ = new MemoryQuery(scope, new float[]{0f, 0f}, 5, null, Map.of(), Set.of(), null, null, true, null);
        assertThat(HybridScorer.cosineFlat(zeroQ, 0.0, new float[]{1f, 0f}, 0, 2, 1.0)).isEqualTo(0.0);
        MemoryQuery unitQ = new MemoryQuery(scope, new float[]{1f, 0f}, 5, null, Map.of(), Set.of(), null, null, true, null);
        assertThat(HybridScorer.cosineFlat(unitQ, 1.0, new float[]{0f, 0f}, 0, 2, 0.0)).isEqualTo(0.0);

        // Scaled fallback on Float.MAX_VALUE / infinite norm
        MemoryQuery hugeQ = new MemoryQuery(scope, new float[]{Float.MAX_VALUE, 0f}, 5, null, Map.of(), Set.of(), null, null, true, null);
        double qNorm = HybridScorer.queryNorm(hugeQ);
        double simHuge = HybridScorer.cosineFlat(hugeQ, qNorm, new float[]{Float.MAX_VALUE, 0f}, 0, 2, Double.POSITIVE_INFINITY);
        assertThat(simHuge).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(HybridScorer.cosineFlat(hugeQ, Double.POSITIVE_INFINITY, new float[]{0f, 0f}, 0, 2, Double.POSITIVE_INFINITY))
                .isEqualTo(0.0);

        // Combined score: pure cosine vs hybrid with/without recency
        assertThat(HybridScorer.combinedScore(0.8, 0.5, 1000L, 2000L, null)).isEqualTo(0.8);
        assertThat(HybridScorer.combinedScore(0.8, 0.5, 1000L, 2000L, ScoringWeights.PURE_COSINE)).isEqualTo(0.8);
        ScoringWeights noRec = new ScoringWeights(0.7, 0.3, 0.0, 1000L);
        assertThat(HybridScorer.combinedScore(0.8, 0.5, 1000L, 2000L, noRec))
                .isCloseTo(0.7 * 0.8 + 0.3 * 0.5, org.assertj.core.data.Offset.offset(1e-9));
        ScoringWeights withRec = new ScoringWeights(0.5, 0.2, 0.3, 1000L);
        double fresh = HybridScorer.combinedScore(0.8, 0.5, 2000L, 2000L, withRec);
        double stale = HybridScorer.combinedScore(0.8, 0.5, 1000L, 2000L, withRec);
        assertThat(fresh).isGreaterThan(stale);

        // ScoringWeights validation failures
        assertThatThrownBy(() -> new ScoringWeights(-0.1, 1.0, 0.0, 1000L)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> new ScoringWeights(0.0, 0.0, 0.0, 1000L)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> new ScoringWeights(Double.NaN, 1.0, 0.0, 1000L)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> new ScoringWeights(0.5, 0.0, 0.5, 0L)).isInstanceOf(MemoryException.class);
    }

    private static MemoryRecord rec(MemoryKey key, MemoryKind kind, String text, float[] emb,
                                    Map<String, String> meta, double imp, long ts, long exp, long ver, String idem) {
        double norm = 0.0;
        if (emb != null) {
            double s = 0.0;
            for (float v : emb) {
                s += (double) v * (double) v;
            }
            norm = Math.sqrt(s);
        }
        return new MemoryRecord(key, kind, text, emb, norm, meta, imp, ts, ts, exp, ver, idem);
    }

    @Test
    void exactFlatIndexUpsertGrowRemoveFiltersAndCapacityBounds() {
        ExactFlatIndex index = new ExactFlatIndex(3);
        MemoryScope s1 = new MemoryScope("t00", "a", "s1");
        MemoryScope s2 = new MemoryScope("t00", "a", "s2");

        MemoryRecord r1 = rec(new MemoryKey(s1, "r1"), MemoryKind.SEMANTIC, "a",
                new float[]{1f, 0f, 0f, 0f}, Map.of("tags", "t1,t2", "env", "prod"), 0.9, 1000L, 5000L, 1L, null);
        MemoryRecord r2 = rec(new MemoryKey(s2, "r2"), MemoryKind.PROFILE, "b",
                new float[]{0.8f, 0.6f, 0f, 0f}, Map.of("tags", "t2", "env", "dev"), 0.3, 2000L, MemoryRecord.NO_EXPIRY, 1L, null);
        MemoryRecord r3 = rec(new MemoryKey(s1, "r3"), MemoryKind.WORKING, "c",
                new float[]{0f, 1f, 0f, 0f}, Map.of(), 0.5, 3000L, MemoryRecord.NO_EXPIRY, 1L, null);
        MemoryRecord r4 = rec(new MemoryKey(s1, "r4"), MemoryKind.SEMANTIC, "d",
                new float[]{0f, 0f, 1f, 0f}, Map.of(), 0.5, 4000L, MemoryRecord.NO_EXPIRY, 1L, null);

        index.upsert(r1);
        index.upsert(r2);
        // Upsert existing id updates in place
        MemoryRecord r1Updated = rec(new MemoryKey(s1, "r1"), MemoryKind.SEMANTIC, "a",
                new float[]{1f, 0f, 0f, 0f}, Map.of("tags", "t1,t2", "env", "prod"), 0.95, 1500L, 5000L, 2L, null);
        index.upsert(r1Updated);
        assertThat(index.liveCount()).isEqualTo(2);

        index.upsert(r3);
        // AM-P1-06: 达到 maxCapacity=3 硬顶时拒绝越顶扩容（杜绝 +1 O(N^2) 复制）
        assertThatThrownBy(() -> index.upsert(r4))
                .isInstanceOf(MemoryException.class)
                .extracting(ex -> ((MemoryException) ex).httpStatus()).isEqualTo(422);
        assertThat(index.capacity()).isEqualTo(3);
        index.trimToSize();
        assertThat(index.liveCount()).isEqualTo(3);

        // Wrong dim on upsert & search
        MemoryRecord wrongDim = rec(new MemoryKey(s1, "r5"), MemoryKind.SEMANTIC, "x",
                new float[]{1f, 0f}, Map.of(), 0.5, 1000L, MemoryRecord.NO_EXPIRY, 1L, null);
        assertThatThrownBy(() -> index.upsert(wrongDim))
                .isInstanceOf(IllegalArgumentException.class);

        MemoryQuery badDimQ = new MemoryQuery(new MemoryScope("t00", "a", null), new float[]{1f, 0f},
                5, null, Map.of(), Set.of(), null, null, true, null);
        assertThatThrownBy(() -> index.search(badDimQ, 2000L, 5))
                .isInstanceOf(IllegalArgumentException.class);

        // Filters: kinds + metadataEquals + requiredTags + minImportance + sinceMs + expiry
        MemoryQuery filtered = new MemoryQuery(new MemoryScope("t00", "a", null), new float[]{1f, 0f, 0f, 0f},
                5, Set.of(MemoryKind.SEMANTIC), Map.of("env", "prod"), Set.of("t1"), 0.8, 1200L, true, null);
        assertThat(index.search(filtered, 2000L, 5)).hasSize(1);
        // After r1 expiry (6000L > 5000L), r1 is skipped
        assertThat(index.search(filtered, 6000L, 5)).isEmpty();

        // Remove existing + remove missing + re-insert frees slot + dirty flag + empty trimToSize
        assertThat(index.remove("missing")).isFalse();
        assertThat(index.remove("r3")).isTrue();
        index.upsert(r4);
        assertThat(index.liveCount()).isEqualTo(3);
        // Record without embedding removes existing vector slot
        MemoryRecord noEmb = rec(new MemoryKey(s1, "r4"), MemoryKind.SEMANTIC, "d",
                null, Map.of(), 0.5, 4500L, MemoryRecord.NO_EXPIRY, 2L, null);
        index.upsert(noEmb);
        assertThat(index.liveCount()).isEqualTo(2);
        index.markDirty();
        assertThat(index.isDirty()).isTrue();
        index.clearDirty();
        assertThat(index.isDirty()).isFalse();
        index.remove("r1");
        index.remove("r2");
        index.trimToSize();
        assertThat(index.residentBytes()).isEqualTo(0L);
        assertThat(index.search(new MemoryQuery(new MemoryScope("t00", "a", null), new float[]{1f, 0f, 0f, 0f},
                5, null, Map.of(), Set.of(), null, null, true, null), 2000L, 5)).isEmpty();
    }

    @Test
    void catalogLruEvictionAndGuaranteedConcurrentScanDeltaReconcile() throws Exception {
        // 1. Multi-namespace LRU eviction: 10 recs x 16d -> ~3.3KB trimmed after AM-P1-01 full accounting; budget 5000B holds 1 ns, evicts on 2nd
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        TokenRegistry tokens = TokenRegistry.ofSingleTenant("t00", "tok-0");
        AgentMemoryConfig tightBudget = new AgentMemoryConfig(
                true, "127.0.0.1", 0, null, null,
                5000L, 1000, 100, 2, 16, 1024 * 1024, 32 * 1024, 512, 64, 8, 3_600_000L);
        try (DefaultMemoryStore store = new DefaultMemoryStore(mem, tightBudget, tokens)) {
            MemoryScope ns0 = new MemoryScope("t00", "agent-00", "s0");
            MemoryScope ns1 = new MemoryScope("t00", "agent-01", "s0");
            float[] v = new float[16];
            v[0] = 1f;
            for (int i = 0; i < 10; i++) {
                store.put(new PutMemory(ns0, "a-" + i, MemoryKind.SEMANTIC, "ns0 " + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
                store.put(new PutMemory(ns1, "b-" + i, MemoryKind.SEMANTIC, "ns1 " + i, v, Map.of(), 0.5, MemoryRecord.NO_EXPIRY, null));
            }
            assertThat(store.search(new MemoryQuery(ns0, v, 4, null, Map.of(), Set.of(), null, null, true, null)).hits()).hasSize(4);
            assertThat(store.catalog().loadedNamespaceCount()).isEqualTo(1);
            // Searching ns1 triggers LRU eviction of ns0
            assertThat(store.search(new MemoryQuery(ns1, v, 4, null, Map.of(), Set.of(), null, null, true, null)).hits()).hasSize(4);
            assertThat(store.catalog().evictionsTotal()).isGreaterThanOrEqualTo(1L);
            assertThat(store.catalog().totalResidentBytes()).isLessThanOrEqualTo(5000L);
        }

        // 2. Guaranteed concurrent DeltaMutation during active header scan
        CountDownLatch scanEntered = new CountDownLatch(1);
        CountDownLatch releaseScan = new CountDownLatch(1);
        StorageEngine pausingEngine = new PausingIteratorStorageEngine(mem, scanEntered, releaseScan);
        KvMemoryRepository repo = new KvMemoryRepository(pausingEngine, System::currentTimeMillis);
        AgentMemoryConfig normalCfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, null, null,
                16L << 20, 1000, 100, 2, 16, 1024 * 1024, 32 * 1024, 512, 64, 8, 3_600_000L);
        try (NamespaceIndexCatalog catalog = new NamespaceIndexCatalog(repo, normalCfg, tokens)) {
            catalog.startBackgroundHeaderScan();
            assertThat(scanEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // Perform concurrent put + delete while scanInProgress == true -> populates scanDelta!
            MemoryScope ns0 = new MemoryScope("t00", "agent-00", "s0");
            MemoryRecord added = rec(new MemoryKey(ns0, "concurrent-add"), MemoryKind.SEMANTIC, "x",
                    new float[16], Map.of(), 0.5, System.currentTimeMillis(), System.currentTimeMillis() + 60_000L, 1L, null);
            catalog.onRecordPut(added, true);
            catalog.onRecordDelete("t00", "agent-00", "a-0", true);
            releaseScan.countDown();
            catalog.awaitHeaderScan();
            // Initially 20 records (10 in ns0 + 10 in ns1), +1 added, -1 deleted => exact 20
            assertThat(catalog.statsForTenant("t00").records()).isEqualTo(20L);
        }
    }

    @Test
    void configTokenCodecAndEpisodicCoverAllErrorAndBoundaryPaths(@TempDir Path dir) throws Exception {
        // AgentMemoryConfig invalid values & YAML error paths (AM-P2-11: enabled=true triggers full parsing)
        Path badYaml = dir.resolve("bad.yaml");
        Files.writeString(badYaml, "agent-memory: not-a-map\n");
        assertThatThrownBy(() -> AgentMemoryConfig.resolve(Map.of(), badYaml, k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentMemoryConfig.resolve(Map.of("agent-memory.enabled", "maybe"), null, k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentMemoryConfig.resolve(
                Map.of("agent-memory.enabled", "true", "agent-memory.port", "nan"), null, k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentMemoryConfig.resolve(
                Map.of("agent-memory.enabled", "true", "agent-memory.index-budget-bytes", "nan"), null, k -> null, k -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentMemoryConfig.validateLoopbackHost("  ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentMemoryConfig.validateLoopbackHost("0.0.0.0")).isInstanceOf(IllegalArgumentException.class);

        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t00\":\"tok\"}");
        // Validate each range check when enabled=true
        List<AgentMemoryConfig> invalidConfigs = List.of(
                new AgentMemoryConfig(true, "127.0.0.1", -1, tokFile, null, 1024, 10, 10, 2, 4, 2048, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, null, null, 1024, 10, 10, 2, 4, 2048, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 0, 10, 10, 2, 4, 2048, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 0, 10, 2, 4, 2048, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 0, 2, 4, 2048, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 0, 4, 2048, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 2, 0, 2048, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 2, 4, 512, 2048, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 2, 4, 2048, 65536, 64, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 2, 4, 2048, 2048, 16, 10, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 2, 4, 2048, 2048, 64, 0, 2, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 2, 4, 2048, 2048, 64, 10, 0, 5000),
                new AgentMemoryConfig(true, "127.0.0.1", 0, tokFile, null, 1024, 10, 10, 2, 4, 2048, 2048, 64, 10, 2, 100)
        );
        for (AgentMemoryConfig bad : invalidConfigs) {
            assertThatThrownBy(bad::validateWhenEnabled).isInstanceOf(IllegalArgumentException.class);
        }

        // TokenRegistry error paths
        assertThatThrownBy(() -> TokenRegistry.fromFile(dir.resolve("missing.json"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("{bad")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("[]")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("{}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("{\"t00\":\"\"}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("{\"t00\":123}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("{\"tokens\":[{\"tenant\":\"t00\",\"token\":\"tk\",\"agents\":\"not-array\"}]}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TokenRegistry.fromJson("{\"tokens\":[{\"tenant\":\"t00\",\"token\":\"tk\",\"agents\":[1]}]}")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new TokenPrincipal("t00", Set.of("a1"), false).allowsAgent("a1")).isTrue();
        assertThat(new TokenPrincipal("t00", Set.of("a1"), false).allowsAgent("a2")).isFalse();

        // RecordCodec corruption & header-only paths
        assertThatThrownBy(() -> RecordCodec.encode(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecordCodec.decode(null, true)).isInstanceOf(CorruptRecordException.class);
        assertThatThrownBy(() -> RecordCodec.decode(new byte[10], true)).isInstanceOf(CorruptRecordException.class);
        MemoryRecord valid = rec(
                new MemoryKey(new MemoryScope("t00", "a", null), "r1"),
                MemoryKind.SEMANTIC, "body", new float[]{1f, 0f}, Map.of("k", "v"),
                0.5, 1000L, 5000L, 1L, "idem-1");
        byte[] encoded = RecordCodec.encode(valid);
        RecordCodec.RecordHeader headerNoSession = RecordCodec.decodeHeaderOnly(encoded);
        assertThat(headerNoSession.isExpiredAt(4000L)).isFalse();
        assertThat(headerNoSession.isExpiredAt(6000L)).isTrue();
        assertThat(headerNoSession.embeddingDim()).isEqualTo(2);

        byte[] badMagic = encoded.clone();
        badMagic[0] = 'X';
        assertThatThrownBy(() -> RecordCodec.decode(badMagic, false)).isInstanceOf(CorruptRecordException.class);
        byte[] badVer = encoded.clone();
        badVer[2] = 9;
        assertThatThrownBy(() -> RecordCodec.decode(badVer, false)).isInstanceOf(CorruptRecordException.class);
        assertThatThrownBy(() -> RecordCodec.encodeWithExtension(valid, new byte[70_000]))
                .isInstanceOf(IllegalArgumentException.class);

        // MemoryLimits, MemoryKind, MemoryScope, MemoryKey, NamespaceKeys bounds
        assertThatThrownBy(() -> MemoryKind.fromCode((byte) 99)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MemoryKind.parse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(MemoryKind.parse("PROFILE")).isEqualTo(MemoryKind.PROFILE);
        assertThatThrownBy(() -> new MemoryScope("", "a", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MemoryScope("t", "", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MemoryKey.validateRecordId("bad/id")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MemoryLimits.validateText("")).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> MemoryLimits.validateText("x".repeat(MemoryLimits.MAX_TEXT_CHARS + 1))).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> MemoryLimits.validateImportance(Double.NaN, "imp")).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> MemoryLimits.validateImportance(1.5, "imp")).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> MemoryLimits.validateTtlMillis(0L)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> MemoryLimits.validateTtlMillis(MemoryLimits.MAX_TTL_MILLIS + 1L)).isInstanceOf(MemoryException.class);
        assertThat(NamespaceKeys.recordNamespacePrefix("t00", "a")).isNotEmpty();

        // EpisodicMemoryOps: bucket rotation + maxBuckets eviction + cursor pagination + validation errors
        AtomicLong clock = new AtomicLong(10_000L);
        MemTable mem = MemTable.create(new MemoryManager(16L << 20));
        AgentMemoryConfig epCfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                8L << 20, 1000, 100, 2, 8, 64 * 1024, 1000, 512, 2, 2, 60_000L);
        EpisodicMemoryOps ep = new EpisodicMemoryOps(new KvMemoryRepository(mem, clock::get), new ScopeLocks(), epCfg);
        MemoryScope sess = new MemoryScope("t00", "agent-00", "s1");
        // Empty session read
        assertThat(ep.recentEvents(sess, null, 10).items()).isEmpty();
        // Validation errors
        assertThatThrownBy(() -> ep.appendEvent(new MemoryScope("t00", "a", null), "{}", null)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> ep.appendEvent(sess, "", null)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> ep.appendEvent(sess, "x".repeat(MemoryLimits.MAX_EVENT_JSON_BYTES + 1), null)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> ep.appendEvent(sess, "{}", 0)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> ep.recentEvents(sess, null, 0)).isInstanceOf(MemoryException.class);
        assertThatThrownBy(() -> ep.recentEvents(sess, "bad-cursor", 10)).isInstanceOf(MemoryException.class);
        // Append 5 events (2 per bucket, max 2 buckets -> bucket 0 evicted, buckets 1 & 2 retained)
        String id1 = ep.appendEvent(sess, "{\"n\":1,\"pad\":\"" + "p".repeat(300) + "\"}", null).eventId();
        ep.appendEvent(sess, "{\"n\":2,\"pad\":\"" + "p".repeat(300) + "\"}", null); // same ms -> seq++
        clock.addAndGet(10L);
        String id3 = ep.appendEvent(sess, "{\"n\":3,\"pad\":\"" + "p".repeat(300) + "\"}", null).eventId();
        ep.appendEvent(sess, "{\"n\":4,\"pad\":\"" + "p".repeat(300) + "\"}", null);
        ep.appendEvent(sess, "{\"n\":5,\"pad\":\"" + "p".repeat(300) + "\"}", null);
        SessionEventsPage after = ep.recentEvents(sess, id3, 10);
        assertThat(after.items()).hasSize(2);
        // Byte-budget truncation on recentEvents
        SessionEventsPage truncated = ep.recentEvents(sess, null, 10);
        assertThat(truncated.truncated()).isTrue();
        assertThat(id1).isNotBlank();

        // AgentMemoryExtension disabled vs enabled prometheusMetrics
        AgentMemoryExtension ext = new AgentMemoryExtension();
        assertThat(ext.id()).isEqualTo("tiering-agent-memory");
        assertThat(ext.prometheusMetrics()).isEmpty();
        assertThat(ext.boundPort()).isEqualTo(-1);
        ext.stopAccepting(100L);
        ext.close();
        ext.close(); // idempotent close

        // Enable extension via ServerExtensionContext (with allow-insecure-resp=true for unit test) and verify Prometheus metrics string
        AgentMemoryExtension activeExt = new AgentMemoryExtension();
        ServerExtensionContext ctx = new ServerExtensionContext(
                Map.of("agent-memory.enabled", "true",
                        "agent-memory.tokens-file", tokFile.toString(),
                        "agent-memory.allow-insecure-resp", "true"),
                null,
                TieringConfig.defaults(),
                mem,
                new MetricsRegistry(),
                k -> null,
                k -> null);
        assertThat(activeExt.initialize(ctx)).isTrue();
        activeExt.onStarted(ctx);
        assertThat(activeExt.boundPort()).isGreaterThan(0);
        assertThat(activeExt.prometheusMetrics())
                .contains("tieringkv_agent_memory_enabled 1")
                .contains("tieringkv_agent_memory_http_requests_total");
        activeExt.stopAccepting(500L);
        activeExt.close();
    }

    /** 仅用于测试启动头扫描期间发生并发 put/delete 的确定性同步包装器。 */
    private static final class PausingIteratorStorageEngine implements StorageEngine {
        private final StorageEngine delegate;
        private final CountDownLatch entered;
        private final CountDownLatch release;

        PausingIteratorStorageEngine(StorageEngine delegate, CountDownLatch entered, CountDownLatch release) {
            this.delegate = delegate;
            this.entered = entered;
            this.release = release;
        }

        @Override public void put(byte[] key, byte[] value) { delegate.put(key, value); }
        @Override public void put(byte[] key, byte[] value, long ttlMillis) { delegate.put(key, value, ttlMillis); }
        @Override public byte[] get(byte[] key) { return delegate.get(key); }
        @Override public boolean delete(byte[] key) { return delegate.delete(key); }
        @Override public boolean exists(byte[] key) { return delegate.exists(key); }
        @Override public long size() { return delegate.size(); }

        @Override
        public StorageIterator iterator() {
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
