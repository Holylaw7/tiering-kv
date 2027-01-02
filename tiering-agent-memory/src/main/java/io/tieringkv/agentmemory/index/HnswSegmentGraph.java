package io.tieringkv.agentmemory.index;

import io.tieringkv.vector.hnsw.ScalarQuantizerSq8;
import io.tieringkv.vector.hnsw.VectorDistanceKernel;

import java.util.Arrays;
import java.util.BitSet;
import java.util.PriorityQueue;
import java.util.SplittableRandom;

/**
 * 不可变分段 HNSW/SQ8 向量候选生成器（v7.4.0 MVP-2 · S3 / D2-A）：
 * <ul>
 *   <li>直接复用 {@code tiering-storage} 无状态公开原语 {@link VectorDistanceKernel#active()}
 *       （纯 Java 25 4 路 {@code Math.fma}）与 {@link ScalarQuantizerSq8#quantizeUnitInto(float[], byte[])}，
 *       零 core 4 模块改动、零 {@code --add-modules}；</li>
 *   <li>支持 {@link IndexMode#HNSW}（纯 FP32）、{@link IndexMode#HNSW_SQ8_RERANK}（SQ8 导航 + FP32 精确重排）
 *       与 {@link IndexMode#HNSW_SQ8}（纯 SQ8 省内存档，向量常驻下降 ~75%）；</li>
 *   <li>精确计算全部向量、SQ8/scale 与图邻接数组常驻字节数供 {@link IndexBudgetManager} 硬账本记账；</li>
 *   <li>查询期只读无锁，支持外部传入段级 {@code tombstones} 与过期时间戳跳过失效节点。</li>
 * </ul>
 */
final class HnswSegmentGraph {

    private static final int MAX_LEVEL = 12;
    private static final long DETERMINISTIC_SEED = 0x9E3779B97F4A7C15L;
    private static final long ARRAY_HEADER_BYTES = 16L;
    private static final long REF_BYTES = 8L;
    private static final int[] EMPTY_NEIGHBORS = new int[0];

    record ScoredSlot(int slot, double similarity) {
    }

    private final int count;
    private final int dim;
    private final IndexMode mode;
    private final int efSearchDefault;
    private final VectorDistanceKernel kernel;

    private final float[][] unitVectors; // non-null for HNSW & HNSW_SQ8_RERANK
    private final byte[][] sq8Vectors;   // non-null for HNSW_SQ8 & HNSW_SQ8_RERANK
    private final float[] sq8Scales;     // non-null for HNSW_SQ8 & HNSW_SQ8_RERANK
    private final int[][][] neighbors;   // neighbors[node][layer] -> trimmed neighbor indices
    private final int entryPoint;
    private final int topLevel;
    private final long graphAndVectorBytes;

    private HnswSegmentGraph(
            int count,
            int dim,
            IndexMode mode,
            int efSearchDefault,
            VectorDistanceKernel kernel,
            float[][] unitVectors,
            byte[][] sq8Vectors,
            float[] sq8Scales,
            int[][][] neighbors,
            int entryPoint,
            int topLevel,
            long graphAndVectorBytes) {
        this.count = count;
        this.dim = dim;
        this.mode = mode;
        this.efSearchDefault = efSearchDefault;
        this.kernel = kernel;
        this.unitVectors = unitVectors;
        this.sq8Vectors = sq8Vectors;
        this.sq8Scales = sq8Scales;
        this.neighbors = neighbors;
        this.entryPoint = entryPoint;
        this.topLevel = topLevel;
        this.graphAndVectorBytes = graphAndVectorBytes;
    }

    /** 基于预构建扁平向量数组构建不可变分段 HNSW 图（调用方在锁外执行）。 */
    static HnswSegmentGraph build(
            float[] flatVectors,
            double[] flatNorms,
            int count,
            int dim,
            IndexMode mode,
            int m,
            int efConstruction,
            int efSearch) {
        if (count <= 0 || dim <= 0) {
            throw new IllegalArgumentException("count and dim must be positive");
        }
        VectorDistanceKernel kernel = VectorDistanceKernel.active();
        int effM = Math.max(4, m);
        int mMax0 = effM * 2;
        int effEfConst = Math.max(effM, efConstruction);
        double mL = 1.0 / Math.log(effM);

        boolean retainFp32 = mode.retainsFloat32();
        boolean useSq8 = mode.usesSq8();

        float[][] unitVecs = new float[count][];
        byte[][] sq8Vecs = useSq8 ? new byte[count][] : null;
        float[] scales = useSq8 ? new float[count] : null;

        for (int i = 0; i < count; i++) {
            float[] unit = normalizeFlat(flatVectors, i * dim, dim, flatNorms[i]);
            unitVecs[i] = unit;
            if (useSq8) {
                byte[] q = new byte[dim];
                scales[i] = ScalarQuantizerSq8.quantizeUnitInto(unit, q);
                sq8Vecs[i] = q;
            }
        }

        SplittableRandom rng = new SplittableRandom(DETERMINISTIC_SEED ^ ((long) count << 20) ^ dim);
        int[] levels = new int[count];
        int[][][] adj = new int[count][][];
        int[][] adjSize = new int[count][];

        int ep = -1;
        int maxLvl = -1;
        int[] visited = new int[count];
        int visitToken = 0;

        for (int u = 0; u < count; u++) {
            int lvl = sampleLevel(rng, mL);
            levels[u] = lvl;
            adj[u] = new int[lvl + 1][];
            adjSize[u] = new int[lvl + 1];
            for (int l = 0; l <= lvl; l++) {
                adj[u][l] = new int[l == 0 ? mMax0 : effM];
            }

            if (ep < 0) {
                ep = u;
                maxLvl = lvl;
                continue;
            }

            float[] uVec = unitVecs[u];
            int curr = ep;
            float currSim = navSim(uVec, curr, unitVecs, sq8Vecs, scales, useSq8, kernel);

            // 上层贪心下降
            for (int l = maxLvl; l > lvl; l--) {
                boolean improved = true;
                while (improved) {
                    improved = false;
                    int[] nb = adj[curr][l];
                    int nbCount = adjSize[curr][l];
                    for (int k = 0; k < nbCount; k++) {
                        int cand = nb[k];
                        float s = navSim(uVec, cand, unitVecs, sq8Vecs, scales, useSq8, kernel);
                        if (s > currSim) {
                            curr = cand;
                            currSim = s;
                            improved = true;
                        }
                    }
                }
            }

            int startLayer = Math.min(lvl, maxLvl);
            for (int l = startLayer; l >= 0; l--) {
                visitToken = nextVisitToken(visited, visitToken);
                int[] candidates = searchLayerForBuild(
                        curr, l, uVec, effEfConst, adj, adjSize,
                        unitVecs, sq8Vecs, scales, useSq8, kernel, visited, visitToken);
                int maxConn = (l == 0) ? mMax0 : effM;
                int selectedCount = Math.min(maxConn, candidates.length);
                if (selectedCount > 0) {
                    System.arraycopy(candidates, 0, adj[u][l], 0, selectedCount);
                    adjSize[u][l] = selectedCount;
                    curr = candidates[0];
                }
                for (int k = 0; k < selectedCount; k++) {
                    int nbId = candidates[k];
                    addBidirectionalLink(nbId, u, l, maxConn, adj, adjSize,
                            unitVecs, sq8Vecs, scales, useSq8, kernel);
                }
            }

            if (lvl > maxLvl) {
                ep = u;
                maxLvl = lvl;
            }
        }

        // 收缩邻接数组至精确长度并计算精确常驻字节
        long bytes = ARRAY_HEADER_BYTES + (long) count * REF_BYTES; // neighbors[][][]
        for (int u = 0; u < count; u++) {
            int layerCount = adj[u].length;
            bytes += ARRAY_HEADER_BYTES + (long) layerCount * REF_BYTES;
            for (int l = 0; l < layerCount; l++) {
                int sz = adjSize[u][l];
                if (sz == 0) {
                    adj[u][l] = EMPTY_NEIGHBORS;
                } else if (sz < adj[u][l].length) {
                    adj[u][l] = Arrays.copyOf(adj[u][l], sz);
                }
                if (sz > 0) {
                    bytes += ARRAY_HEADER_BYTES + (long) sz * 4L;
                }
            }
        }

        float[][] retainedUnits = retainFp32 ? unitVecs : null;
        if (retainedUnits != null) {
            bytes += ARRAY_HEADER_BYTES + (long) count * (REF_BYTES + ARRAY_HEADER_BYTES + (long) dim * 4L);
        }
        if (sq8Vecs != null) {
            bytes += ARRAY_HEADER_BYTES + (long) count * (REF_BYTES + ARRAY_HEADER_BYTES + dim);
            bytes += ARRAY_HEADER_BYTES + (long) count * 4L; // sq8Scales
        }

        return new HnswSegmentGraph(
                count, dim, mode, Math.max(8, efSearch), kernel,
                retainedUnits, sq8Vecs, scales, adj, ep, maxLvl, bytes);
    }

    long residentBytes() {
        return graphAndVectorBytes;
    }

    boolean hasFloat32Vectors() {
        return unitVectors != null;
    }

    double exactCosineForSlot(float[] queryUnit, int slot) {
        if (unitVectors != null) {
            float[] v = unitVectors[slot];
            return v == null ? 0.0 : kernel.dotProduct(queryUnit, v);
        }
        return sq8CosineForSlot(queryUnit, slot);
    }

    double sq8CosineForSlot(float[] queryUnit, int slot) {
        if (sq8Vectors == null) {
            return 0.0;
        }
        float scale = sq8Scales[slot];
        if (scale == 0.0f) {
            return 0.0;
        }
        return (double) kernel.dotProductFloatSq8(queryUnit, sq8Vectors[slot]) * (double) scale;
    }

    /**
     * 无过滤纯余弦 HNSW/SQ8 近似召回；自动跳过墓碑、被覆盖记录与过期槽位，{@code HNSW_SQ8_RERANK} 阶段二精确重排。
     */
    ScoredSlot[] searchUnfiltered(
            float[] queryUnit,
            int limit,
            BitSet tombstones,
            long[] expiresAtMs,
            long nowMillis,
            int tombstoneCount) {
        return searchUnfiltered(queryUnit, limit, tombstones, null, expiresAtMs, nowMillis, tombstoneCount);
    }

    ScoredSlot[] searchUnfiltered(
            float[] queryUnit,
            int limit,
            BitSet tombstones,
            BitSet excludedSlots,
            long[] expiresAtMs,
            long nowMillis,
            int skippedCount) {
        if (count == 0 || entryPoint < 0 || limit <= 0 || queryUnit == null) {
            return new ScoredSlot[0];
        }
        boolean useSq8Nav = mode.usesSq8();
        int curr = entryPoint;
        float currSim = navSimQuery(queryUnit, curr, useSq8Nav);

        for (int l = topLevel; l > 0; l--) {
            boolean improved = true;
            while (improved) {
                improved = false;
                int[] nb = neighbors[curr][l];
                for (int cand : nb) {
                    float s = navSimQuery(queryUnit, cand, useSq8Nav);
                    if (s > currSim) {
                        curr = cand;
                        currSim = s;
                        improved = true;
                    }
                }
            }
        }

        int baseEf = Math.max(efSearchDefault, mode == IndexMode.HNSW_SQ8_RERANK ? limit * 4 : limit * 2);
        if (skippedCount > 0) {
            baseEf = Math.min(count, baseEf + Math.min(skippedCount * 2, baseEf));
        }
        int effEf = Math.min(count, Math.max(baseEf, limit));

        BitSet visited = new BitSet(count);
        // candidates: 最大堆（优先扩展最高相似度）
        PriorityQueue<NodeScore> candidates = new PriorityQueue<>(effEf + 1,
                (a, b) -> Float.compare(b.sim, a.sim));
        // topResults: 最小堆（堆顶为当前最差候选）
        PriorityQueue<NodeScore> topResults = new PriorityQueue<>(effEf + 1,
                (a, b) -> Float.compare(a.sim, b.sim));

        visited.set(curr);
        NodeScore epScore = new NodeScore(curr, currSim);
        candidates.offer(epScore);
        topResults.offer(epScore);

        while (!candidates.isEmpty()) {
            NodeScore best = candidates.poll();
            float worstTop = topResults.peek().sim;
            if (best.sim < worstTop && topResults.size() >= effEf) {
                break;
            }
            int[] nb = neighbors[best.node][0];
            for (int next : nb) {
                if (visited.get(next)) {
                    continue;
                }
                visited.set(next);
                float sim = navSimQuery(queryUnit, next, useSq8Nav);
                if (topResults.size() < effEf || sim > topResults.peek().sim) {
                    NodeScore ns = new NodeScore(next, sim);
                    candidates.offer(ns);
                    topResults.offer(ns);
                    if (topResults.size() > effEf) {
                        topResults.poll();
                    }
                }
            }
        }

        // 过滤墓碑/被覆盖/过期并按需要执行 Stage-2 FP32 重排
        ScoredSlot[] collected = new ScoredSlot[topResults.size()];
        int outCount = 0;
        for (NodeScore ns : topResults) {
            int slot = ns.node;
            if (tombstones != null && tombstones.get(slot)) {
                continue;
            }
            if (excludedSlots != null && excludedSlots.get(slot)) {
                continue;
            }
            long exp = expiresAtMs[slot];
            if (exp != -1L && exp <= nowMillis) {
                continue;
            }
            double finalSim = (mode == IndexMode.HNSW_SQ8_RERANK && unitVectors != null)
                    ? exactCosineForSlot(queryUnit, slot)
                    : ns.sim;
            collected[outCount++] = new ScoredSlot(slot, finalSim);
        }
        if (outCount == 0) {
            return new ScoredSlot[0];
        }
        Arrays.sort(collected, 0, outCount, (a, b) -> Double.compare(b.similarity, a.similarity));
        int keep = Math.min(limit, outCount);
        return keep == collected.length ? collected : Arrays.copyOf(collected, keep);
    }

    static float[] normalizeQuery(float[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        double sumSq = 0.0;
        for (float v : raw) {
            sumSq += (double) v * (double) v;
        }
        if (!Double.isFinite(sumSq) || sumSq == 0.0) {
            return new float[raw.length];
        }
        double inv = 1.0 / Math.sqrt(sumSq);
        float[] unit = new float[raw.length];
        for (int i = 0; i < raw.length; i++) {
            unit[i] = (float) (raw[i] * inv);
        }
        return unit;
    }

    private float navSimQuery(float[] queryUnit, int slot, boolean useSq8Nav) {
        if (useSq8Nav && sq8Vectors != null) {
            float scale = sq8Scales[slot];
            if (scale == 0.0f) {
                return 0.0f;
            }
            return kernel.dotProductFloatSq8(queryUnit, sq8Vectors[slot]) * scale;
        }
        return kernel.dotProduct(queryUnit, unitVectors[slot]);
    }

    private static float navSim(
            float[] queryUnit,
            int target,
            float[][] unitVecs,
            byte[][] sq8Vecs,
            float[] scales,
            boolean useSq8,
            VectorDistanceKernel kernel) {
        if (useSq8 && sq8Vecs != null) {
            float scale = scales[target];
            if (scale == 0.0f) {
                return 0.0f;
            }
            return kernel.dotProductFloatSq8(queryUnit, sq8Vecs[target]) * scale;
        }
        return kernel.dotProduct(queryUnit, unitVecs[target]);
    }

    private static int[] searchLayerForBuild(
            int ep,
            int layer,
            float[] targetUnit,
            int ef,
            int[][][] adj,
            int[][] adjSize,
            float[][] unitVecs,
            byte[][] sq8Vecs,
            float[] scales,
            boolean useSq8,
            VectorDistanceKernel kernel,
            int[] visited,
            int visitToken) {
        PriorityQueue<NodeScore> candidates = new PriorityQueue<>(ef + 1,
                (a, b) -> Float.compare(b.sim, a.sim));
        PriorityQueue<NodeScore> results = new PriorityQueue<>(ef + 1,
                (a, b) -> Float.compare(a.sim, b.sim));

        visited[ep] = visitToken;
        float epSim = navSim(targetUnit, ep, unitVecs, sq8Vecs, scales, useSq8, kernel);
        NodeScore epNode = new NodeScore(ep, epSim);
        candidates.offer(epNode);
        results.offer(epNode);

        while (!candidates.isEmpty()) {
            NodeScore best = candidates.poll();
            if (best.sim < results.peek().sim && results.size() >= ef) {
                break;
            }
            int[] nb = adj[best.node][layer];
            int nbCount = adjSize[best.node][layer];
            for (int k = 0; k < nbCount; k++) {
                int next = nb[k];
                if (visited[next] == visitToken) {
                    continue;
                }
                visited[next] = visitToken;
                float sim = navSim(targetUnit, next, unitVecs, sq8Vecs, scales, useSq8, kernel);
                if (results.size() < ef || sim > results.peek().sim) {
                    NodeScore ns = new NodeScore(next, sim);
                    candidates.offer(ns);
                    results.offer(ns);
                    if (results.size() > ef) {
                        results.poll();
                    }
                }
            }
        }

        int sz = results.size();
        int[] ordered = new int[sz];
        for (int i = sz - 1; i >= 0; i--) {
            ordered[i] = results.poll().node;
        }
        return ordered;
    }

    private static void addBidirectionalLink(
            int owner,
            int newNeighbor,
            int layer,
            int maxConn,
            int[][][] adj,
            int[][] adjSize,
            float[][] unitVecs,
            byte[][] sq8Vecs,
            float[] scales,
            boolean useSq8,
            VectorDistanceKernel kernel) {
        int[] list = adj[owner][layer];
        int sz = adjSize[owner][layer];
        for (int i = 0; i < sz; i++) {
            if (list[i] == newNeighbor) {
                return;
            }
        }
        if (sz < maxConn) {
            list[sz] = newNeighbor;
            adjSize[owner][layer] = sz + 1;
            return;
        }
        // 替换当前最远邻居（仅当新邻居更近）
        float[] ownerVec = unitVecs[owner];
        float newSim = navSim(ownerVec, newNeighbor, unitVecs, sq8Vecs, scales, useSq8, kernel);
        int worstIdx = -1;
        float worstSim = newSim;
        for (int i = 0; i < sz; i++) {
            float s = navSim(ownerVec, list[i], unitVecs, sq8Vecs, scales, useSq8, kernel);
            if (s < worstSim) {
                worstSim = s;
                worstIdx = i;
            }
        }
        if (worstIdx >= 0) {
            list[worstIdx] = newNeighbor;
        }
    }

    private static float[] normalizeFlat(float[] flat, int offset, int dim, double norm) {
        float[] unit = new float[dim];
        if (!Double.isFinite(norm) || norm <= 0.0) {
            double sumSq = 0.0;
            for (int i = 0; i < dim; i++) {
                double v = flat[offset + i];
                sumSq += v * v;
            }
            if (!Double.isFinite(sumSq) || sumSq <= 0.0) {
                return unit;
            }
            norm = Math.sqrt(sumSq);
        }
        double inv = 1.0 / norm;
        for (int i = 0; i < dim; i++) {
            unit[i] = (float) (flat[offset + i] * inv);
        }
        return unit;
    }

    private static int sampleLevel(SplittableRandom rng, double mL) {
        double u = Math.max(1e-9, rng.nextDouble());
        int lvl = (int) (-Math.log(u) * mL);
        return Math.min(MAX_LEVEL, Math.max(0, lvl));
    }

    private static int nextVisitToken(int[] visited, int currentToken) {
        int next = currentToken + 1;
        if (next == Integer.MAX_VALUE || next <= 0) {
            Arrays.fill(visited, 0);
            return 1;
        }
        return next;
    }

    private record NodeScore(int node, float sim) {
    }
}
