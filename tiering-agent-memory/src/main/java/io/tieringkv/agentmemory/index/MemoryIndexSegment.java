package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.ScoringWeights;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 不可变内存分段（K2 + K3，单段归属单 namespace、固定维度与构建代际）：
 * <ul>
 *   <li>段内记录数超过 {@code hnswExactThreshold} 且启用 ANN 模式时持有 {@link HnswSegmentGraph}；
 *       否则保留扁平精确 {@code float[]} 阵列；</li>
 *   <li>更新/删除仅在段内 {@link BitSet} 置墓碑位（O(1)），绝不原地修改已封存向量或图结构；</li>
 *   <li>精准汇报 {@code segmentBytes}、{@code manifestBytes} 与 {@code tombstoneBytes}。</li>
 * </ul>
 */
public final class MemoryIndexSegment {

    private static final double HIGH_TOMBSTONE_FALLBACK_RATIO = 0.30;
    private static final long PER_SLOT_META_BYTES = 64L; // norms/imps/updated/expires/versions/kinds/refs+slotKeys
    private static final long PER_MAP_ENTRY_BYTES = 64L;
    private static final long ARRAY_HEADER_BYTES = 16L;
    private static final long STRING_OVERHEAD_BYTES = 40L;
    private static final long TAG_SET_BASE_BYTES = 64L;
    private static final long TAG_SET_ENTRY_BYTES = 40L;
    private static final long BASE_MANIFEST_BYTES = 96L;

    private final long segmentId;
    private final long namespaceGeneration;
    private final IndexMode mode;
    private final int dim;
    private final int recordCount;

    private final String[] ids;
    private final byte[] kinds;
    private final String[] sessionIds;
    private final Set<String>[] tags;
    private final String[] slotKeys;
    private final BitSet superseded;
    private int liveSupersededCount;
    private final double[] importances;
    private final long[] updatedAtMs;
    private final long[] expiresAtMs;
    private final long[] versions;
    private final Map<String, Integer> idToSlot;

    // 仅当 EXACT 或小段（<= hnswExactThreshold）时使用扁平数组；大图走 HnswSegmentGraph
    private final float[] flatVectors;
    private final double[] flatNorms;
    private final HnswSegmentGraph hnswGraph;

    private final BitSet tombstones;
    private int tombstoneCount;
    private final long segmentBytes;
    private final long manifestBytes;

    @SuppressWarnings("unchecked")
    public static MemoryIndexSegment build(
            long segmentId,
            long namespaceGeneration,
            List<MemoryRecord> records,
            int dim,
            IndexMode mode,
            int hnswM,
            int hnswEfConstruction,
            int hnswEfSearch,
            int hnswExactThreshold) {
        int n = records.size();
        if (n == 0 || dim <= 0) {
            throw new IllegalArgumentException("segment requires non-empty records and positive dim");
        }
        String[] ids = new String[n];
        byte[] kinds = new byte[n];
        String[] sessionIds = new String[n];
        Set<String>[] tags = (Set<String>[]) new Set<?>[n];
        String[] slotKeys = new String[n];
        BitSet superseded = new BitSet(n);
        int supersededCount = 0;
        double[] importances = new double[n];
        long[] updatedAtMs = new long[n];
        long[] expiresAtMs = new long[n];
        long[] versions = new long[n];
        Map<String, Integer> idToSlot = new HashMap<>(Math.max(16, (int) (n / 0.75f) + 1));
        float[] flatVec = new float[n * dim];
        double[] flatNorm = new double[n];

        long objBytes = 0L;
        for (int i = 0; i < n; i++) {
            MemoryRecord rec = records.get(i);
            ids[i] = rec.id();
            kinds[i] = rec.kind().code();
            sessionIds[i] = rec.scope().sessionId();
            Set<String> tagSet = ExactFlatIndex.parseTagSet(rec.metadata());
            tags[i] = tagSet;
            slotKeys[i] = rec.slotKey();
            if (rec.isSuperseded()) {
                superseded.set(i);
                supersededCount++;
            }
            importances[i] = rec.importance();
            updatedAtMs[i] = rec.updatedAtMillis();
            expiresAtMs[i] = rec.expiresAtMillis();
            versions[i] = rec.version();
            idToSlot.put(rec.id(), i);
            rec.copyEmbeddingInto(flatVec, i * dim);
            flatNorm[i] = rec.embeddingNorm();
            objBytes += estimateObjBytes(ids[i], sessionIds[i], tagSet, slotKeys[i]);
        }

        boolean buildGraph = mode.isAnnEnabled() && n > hnswExactThreshold;
        HnswSegmentGraph graph = null;
        float[] retainedFlat = flatVec;
        double[] retainedNorms = flatNorm;
        long vecAndGraphBytes;
        if (buildGraph) {
            graph = HnswSegmentGraph.build(flatVec, flatNorm, n, dim, mode, hnswM, hnswEfConstruction, hnswEfSearch);
            retainedFlat = null;
            retainedNorms = null;
            vecAndGraphBytes = graph.residentBytes();
        } else {
            vecAndGraphBytes = ARRAY_HEADER_BYTES + (long) flatVec.length * 4L
                    + ARRAY_HEADER_BYTES + (long) flatNorm.length * 8L;
        }

        long supersededBitSetBytes = supersededCount == 0
                ? 0L : (ARRAY_HEADER_BYTES + ((long) ((n + 63) / 64) * 8L));
        long metaBytes = (long) n * PER_SLOT_META_BYTES + (long) n * PER_MAP_ENTRY_BYTES
                + objBytes + supersededBitSetBytes;
        long segBytes = vecAndGraphBytes + metaBytes;
        long manifestBytes = BASE_MANIFEST_BYTES;

        return new MemoryIndexSegment(
                segmentId, namespaceGeneration, mode, dim, n,
                ids, kinds, sessionIds, tags, slotKeys, superseded, supersededCount,
                importances, updatedAtMs, expiresAtMs, versions,
                idToSlot, retainedFlat, retainedNorms, graph, segBytes, manifestBytes);
    }

    private MemoryIndexSegment(
            long segmentId,
            long namespaceGeneration,
            IndexMode mode,
            int dim,
            int recordCount,
            String[] ids,
            byte[] kinds,
            String[] sessionIds,
            Set<String>[] tags,
            String[] slotKeys,
            BitSet superseded,
            int supersededCount,
            double[] importances,
            long[] updatedAtMs,
            long[] expiresAtMs,
            long[] versions,
            Map<String, Integer> idToSlot,
            float[] flatVectors,
            double[] flatNorms,
            HnswSegmentGraph hnswGraph,
            long segmentBytes,
            long manifestBytes) {
        this.segmentId = segmentId;
        this.namespaceGeneration = namespaceGeneration;
        this.mode = mode;
        this.dim = dim;
        this.recordCount = recordCount;
        this.ids = ids;
        this.kinds = kinds;
        this.sessionIds = sessionIds;
        this.tags = tags;
        this.slotKeys = slotKeys;
        this.superseded = superseded;
        this.liveSupersededCount = supersededCount;
        this.importances = importances;
        this.updatedAtMs = updatedAtMs;
        this.expiresAtMs = expiresAtMs;
        this.versions = versions;
        this.idToSlot = idToSlot;
        this.flatVectors = flatVectors;
        this.flatNorms = flatNorms;
        this.hnswGraph = hnswGraph;
        this.tombstones = new BitSet(recordCount);
        this.tombstoneCount = 0;
        this.segmentBytes = segmentBytes;
        this.manifestBytes = manifestBytes;
    }

    public long segmentId() {
        return segmentId;
    }

    public long namespaceGeneration() {
        return namespaceGeneration;
    }

    public IndexMode mode() {
        return mode;
    }

    public int dim() {
        return dim;
    }

    public int recordCount() {
        return recordCount;
    }

    public int liveCount() {
        return Math.max(0, recordCount - tombstoneCount);
    }

    public int tombstoneCount() {
        return tombstoneCount;
    }

    public double tombstoneRatio() {
        return recordCount == 0 ? 0.0 : (double) tombstoneCount / (double) recordCount;
    }

    public boolean usesHnswGraph() {
        return hnswGraph != null;
    }

    /** 若该段启用纯 SQ8（无 FP32），则在过滤/混合权重下需由调用方回退流式精确扫描保证 recall=1.0。 */
    public boolean requiresStreamingExactForFilteredOrHybrid() {
        return hnswGraph != null && !hnswGraph.hasFloat32Vectors();
    }

    public long segmentBytes() {
        return segmentBytes;
    }

    public long manifestBytes() {
        return manifestBytes;
    }

    public long tombstoneBytes() {
        if (tombstoneCount == 0) {
            return 0L;
        }
        return ARRAY_HEADER_BYTES + ((long) ((recordCount + 63) / 64) * 8L);
    }

    /** 标记某记录 ID 为墓碑（调用方持写锁或 catalog 锁）；返回是否为新打上的墓碑。 */
    public boolean markTombstone(String recordId) {
        Integer slot = idToSlot.get(recordId);
        if (slot == null) {
            return false;
        }
        int idx = slot;
        if (tombstones.get(idx)) {
            return false;
        }
        tombstones.set(idx);
        tombstoneCount++;
        if (superseded.get(idx) && liveSupersededCount > 0) {
            liveSupersededCount--;
        }
        return true;
    }

    /** 版本条件墓碑标记（供 stale 清理使用，绝不误伤并发新写版本）。 */
    public boolean markTombstoneIfVersionMatches(String recordId, long expectedVersion) {
        Integer slot = idToSlot.get(recordId);
        if (slot == null) {
            return false;
        }
        int idx = slot;
        if (tombstones.get(idx) || versions[idx] != expectedVersion) {
            return false;
        }
        tombstones.set(idx);
        tombstoneCount++;
        if (superseded.get(idx) && liveSupersededCount > 0) {
            liveSupersededCount--;
        }
        return true;
    }

    /**
     * 在段内检索候选：
     * <ul>
     *   <li>仅当启用 HNSW 图、纯余弦、零过滤且墓碑率 {@code <= 30%} 时走 HNSW/SQ8 图导航；</li>
     *   <li>其余情况（小段、EXACT、过滤、混合权重或高墓碑率）自动走精确扫描（保留 FP32 时 100% 精确）。</li>
     * </ul>
     */
    public List<ExactFlatIndex.Candidate> search(MemoryQuery query, long nowMillis, int candidateLimit) {
        if (recordCount == 0 || liveCount() == 0 || candidateLimit <= 0) {
            return List.of();
        }
        if (query.embeddingDim() != dim) {
            throw new IllegalArgumentException(
                    "query_embedding length " + query.embeddingDim() + " does not match established dimension " + dim);
        }
        boolean hasFilter = hasNonVectorFilter(query);
        boolean pureCosine = query.weights().isPureCosine();
        boolean includeSuperseded = query.includeSuperseded();
        int effectiveSkipped = tombstoneCount + (includeSuperseded ? 0 : liveSupersededCount);
        double skipRatio = (double) effectiveSkipped / (double) recordCount;
        if (hnswGraph != null && !hasFilter && pureCosine && skipRatio <= HIGH_TOMBSTONE_FALLBACK_RATIO) {
            float[] queryUnit = HnswSegmentGraph.normalizeQuery(query.queryEmbeddingCopy());
            HnswSegmentGraph.ScoredSlot[] hits = hnswGraph.searchUnfiltered(
                    queryUnit, candidateLimit, tombstones,
                    includeSuperseded ? null : superseded,
                    expiresAtMs, nowMillis, effectiveSkipped);
            if (hits.length == 0) {
                return List.of();
            }
            String source = mode.configValue();
            List<ExactFlatIndex.Candidate> out = new ArrayList<>(hits.length);
            for (HnswSegmentGraph.ScoredSlot ss : hits) {
                int slot = ss.slot();
                out.add(new ExactFlatIndex.Candidate(ids[slot], ss.similarity(), ss.similarity(), versions[slot], source));
            }
            out.sort(ExactFlatIndex.DESC_COMPARATOR);
            return out;
        }

        // 精确扫描分支（EXACT / 小段 / 过滤 / 混合权重 / 高墓碑率回退）
        String filterSession = query.scope().sessionId();
        String filterSlotKey = query.slotKey();
        int kindMask = ExactFlatIndex.buildKindMask(query.kinds());
        boolean hasMinImp = query.minImportance() != null;
        double minImp = hasMinImp ? query.minImportance() : 0.0;
        boolean hasSince = query.sinceMillis() != null;
        long sinceMs = hasSince ? query.sinceMillis() : Long.MIN_VALUE;
        Set<String> reqTags = query.requiredTags();
        boolean hasReqTags = !reqTags.isEmpty();
        ScoringWeights weights = query.weights();
        double qNorm = HybridScorer.queryNorm(query);
        float[] queryUnit = (hnswGraph != null) ? HnswSegmentGraph.normalizeQuery(query.queryEmbeddingCopy()) : null;
        String exactSource = (hnswGraph != null) ? "segment_exact_fallback" : "exact_index";

        PriorityQueue<ExactFlatIndex.Candidate> heap =
                new PriorityQueue<>(candidateLimit + 1, ExactFlatIndex.MIN_HEAP_COMPARATOR);
        for (int slot = 0; slot < recordCount; slot++) {
            if (tombstones.get(slot)) {
                continue;
            }
            if (!includeSuperseded && superseded.get(slot)) {
                continue;
            }
            long exp = expiresAtMs[slot];
            if (exp != MemoryRecord.NO_EXPIRY && exp <= nowMillis) {
                continue;
            }
            if (filterSession != null && !filterSession.equals(sessionIds[slot])) {
                continue;
            }
            if (filterSlotKey != null && !filterSlotKey.equals(slotKeys[slot])) {
                continue;
            }
            if (kindMask != 0 && (kindMask & (1 << kinds[slot])) == 0) {
                continue;
            }
            if (hasMinImp && importances[slot] < minImp) {
                continue;
            }
            if (hasSince && updatedAtMs[slot] < sinceMs) {
                continue;
            }
            if (hasReqTags && !ExactFlatIndex.containsAllTags(tags[slot], reqTags)) {
                continue;
            }
            double sim = (flatVectors != null)
                    ? HybridScorer.cosineFlat(query, qNorm, flatVectors, slot * dim, dim, flatNorms[slot])
                    : hnswGraph.exactCosineForSlot(queryUnit, slot);
            double score = HybridScorer.combinedScore(sim, importances[slot], updatedAtMs[slot], nowMillis, weights);
            ExactFlatIndex.Candidate cand = new ExactFlatIndex.Candidate(
                    ids[slot], score, sim, versions[slot], exactSource);
            if (heap.size() < candidateLimit) {
                heap.offer(cand);
            } else if (ExactFlatIndex.MIN_HEAP_COMPARATOR.compare(cand, heap.peek()) > 0) {
                heap.poll();
                heap.offer(cand);
            }
        }
        if (heap.isEmpty()) {
            return List.of();
        }
        List<ExactFlatIndex.Candidate> ordered = new ArrayList<>(heap);
        ordered.sort(ExactFlatIndex.DESC_COMPARATOR);
        return ordered;
    }

    static boolean hasNonVectorFilter(MemoryQuery query) {
        return query.scope().sessionId() != null
                || query.slotKey() != null
                || (query.kinds() != null && !query.kinds().isEmpty())
                || query.minImportance() != null
                || query.sinceMillis() != null
                || !query.requiredTags().isEmpty()
                || !query.metadataEquals().isEmpty();
    }

    private static long estimateObjBytes(String id, String sessionId, Set<String> tagSet, String slotKey) {
        long total = estimateStr(id) + estimateStr(sessionId) + estimateStr(slotKey);
        if (tagSet != null && !tagSet.isEmpty()) {
            total += TAG_SET_BASE_BYTES + (long) tagSet.size() * TAG_SET_ENTRY_BYTES;
            for (String t : tagSet) {
                total += estimateStr(t);
            }
        }
        return total;
    }

    private static long estimateStr(String s) {
        return s == null ? 0L : (STRING_OVERHEAD_BYTES + (long) s.length() * 2L);
    }
}
