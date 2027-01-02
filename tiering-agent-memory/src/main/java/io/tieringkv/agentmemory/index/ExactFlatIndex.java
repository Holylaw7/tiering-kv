package io.tieringkv.agentmemory.index;

import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryQuery;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.ScoringWeights;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * K2 MVP-1 精确向量索引（每 namespace 独立实例，SoA 扁平连续数组布局）：
 * <ul>
 *   <li>向量存储在连续一维 {@code float[] vectors} 中，查询期按偏移只读算余弦，<strong>绝对零 {@code float[]} clone</strong>；</li>
 *   <li>过滤先于 top-K（过期、session、kind、min_importance、since、required_tags 集合查找），小顶堆选 top-K；</li>
 *   <li>精确汇报常驻字节数（含向量、全部标量/引用数组、{@code freeSlots}、{@code idToSlot} 与 id/session/tags 堆对象字节，AM-P1-01）；</li>
 *   <li>写入扩容前主动回收已过期 TTL 槽位，且严守 {@code capacity <= maxCapacity} 硬顶（AM-P1-06）；</li>
 *   <li>线程安全由调用方通过 {@code ScopeLocks} 读写锁保证。</li>
 * </ul>
 */
public final class ExactFlatIndex {

    private static final int INITIAL_CAPACITY = 16;
    // 5*i64/f64(40B) + 3*byte/bool(3B) + 4*ref(ids/sessionIds/tags/slotKeys, 32B) + 1*int(slotObjBytes, 4B) = 79B/slot
    private static final long PER_SLOT_ARRAY_BYTES = 79L;
    private static final long PER_ENTRY_MAP_ESTIMATE_BYTES = 64L;
    private static final long ARRAY_HEADER_BYTES = 16L;
    private static final long STRING_OVERHEAD_BYTES = 40L;
    private static final long TAG_SET_BASE_BYTES = 64L;
    private static final long TAG_SET_ENTRY_OVERHEAD_BYTES = 40L;

    public record Candidate(String id, double score, double similarity, long version, String source) {
        public Candidate(String id, double score, double similarity, long version) {
            this(id, score, similarity, version, "exact_index");
        }
    }

    /** 小顶堆比较器：堆顶为最差元素（低分优先出堆；同分时字典序大的 id 优先出堆以保留 id 更小者）。 */
    public static final Comparator<Candidate> MIN_HEAP_COMPARATOR = (a, b) -> {
        int cmp = Double.compare(a.score(), b.score());
        if (cmp != 0) {
            return cmp;
        }
        return b.id().compareTo(a.id());
    };

    /** 最终输出排序：score 降序，同分 id 升序（严格对齐 gen_dataset.py 真值 tie-break）。 */
    public static final Comparator<Candidate> DESC_COMPARATOR = (a, b) -> {
        int cmp = Double.compare(b.score(), a.score());
        if (cmp != 0) {
            return cmp;
        }
        return a.id().compareTo(b.id());
    };

    private final int maxCapacity;
    private int dim;
    private int capacity;
    private int highWater;
    private int liveCount;

    private float[] vectors;
    private double[] norms;
    private String[] ids;
    private byte[] kinds;
    private String[] sessionIds;
    private Set<String>[] tags;
    private String[] slotKeys;
    private boolean[] superseded;
    private double[] importances;
    private long[] updatedAtMs;
    private long[] expiresAtMs;
    private long[] versions;
    private boolean[] occupied;
    private int[] slotObjectBytes;
    private long liveObjectBytes;

    private final Map<String, Integer> idToSlot = new HashMap<>();
    private int[] freeSlots;
    private int freeTop;
    private volatile boolean dirty;

    @SuppressWarnings("unchecked")
    public ExactFlatIndex(int maxCapacity) {
        this.maxCapacity = Math.max(1, maxCapacity);
        this.dim = 0;
        this.capacity = 0;
        this.highWater = 0;
        this.liveCount = 0;
        this.vectors = new float[0];
        this.norms = new double[0];
        this.ids = new String[0];
        this.kinds = new byte[0];
        this.sessionIds = new String[0];
        this.tags = (Set<String>[]) new Set<?>[0];
        this.slotKeys = new String[0];
        this.superseded = new boolean[0];
        this.importances = new double[0];
        this.updatedAtMs = new long[0];
        this.expiresAtMs = new long[0];
        this.versions = new long[0];
        this.occupied = new boolean[0];
        this.slotObjectBytes = new int[0];
        this.liveObjectBytes = 0L;
        this.freeSlots = new int[0];
        this.freeTop = 0;
    }

    public int dim() {
        return dim;
    }

    public int capacity() {
        return capacity;
    }

    public int maxCapacity() {
        return maxCapacity;
    }

    public int liveCount() {
        return liveCount;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void markDirty() {
        this.dirty = true;
    }

    public void clearDirty() {
        this.dirty = false;
    }

    /**
     * 真实估算当前索引在堆内的常驻字节数（AM-P1-01）：
     * 计入扁平 {@code float[]}、全部标量/引用数组、{@code freeSlots}、{@code idToSlot} 与全部存活字符串/tag 集合开销。
     */
    public long residentBytes() {
        if (capacity == 0 && liveCount == 0) {
            return 0L;
        }
        long vectorBytes = (long) vectors.length * 4L + ARRAY_HEADER_BYTES;
        long slotArrayBytes = (long) capacity * PER_SLOT_ARRAY_BYTES;
        long freeSlotBytes = freeSlots.length == 0 ? 0L : ((long) freeSlots.length * 4L + ARRAY_HEADER_BYTES);
        long mapBytes = (long) idToSlot.size() * PER_ENTRY_MAP_ESTIMATE_BYTES;
        return vectorBytes + slotArrayBytes + freeSlotBytes + mapBytes + liveObjectBytes;
    }

    public void upsert(MemoryRecord record) {
        upsert(record, Long.MIN_VALUE);
    }

    /**
     * 写入或更新索引槽位（AM-P1-06）：
     * 新增记录触及当前容量上限时，优先回收 {@code expiresAtMs <= nowMillis} 的过期槽位；
     * 扩容严守 {@code capacity <= maxCapacity} 硬顶，杜绝越顶后 +1 的 O(N²) 复制。
     */
    public void upsert(MemoryRecord record, long nowMillis) {
        if (!record.hasEmbedding()) {
            remove(record.id());
            return;
        }
        int recDim = record.embeddingDim();
        if (dim == 0) {
            dim = recDim;
        } else if (dim != recDim) {
            throw new IllegalArgumentException(
                    "embedding length " + recDim + " does not match established dimension " + dim);
        }

        Integer existingSlot = idToSlot.get(record.id());
        int slot;
        if (existingSlot != null) {
            slot = existingSlot;
            liveObjectBytes = Math.max(0L, liveObjectBytes - slotObjectBytes[slot]);
        } else {
            if (freeTop == 0 && highWater >= capacity) {
                if (nowMillis != Long.MIN_VALUE) {
                    reclaimExpiredSlots(nowMillis);
                }
                if (freeTop == 0) {
                    if (capacity >= maxCapacity) {
                        throw new MemoryException(MemoryException.Code.CAPACITY_EXCEEDED,
                                "namespace index capacity exceeds limit " + maxCapacity);
                    }
                    grow();
                }
            }
            if (freeTop > 0) {
                slot = freeSlots[--freeTop];
            } else {
                slot = highWater++;
            }
            liveCount++;
            idToSlot.put(record.id(), slot);
        }

        Set<String> parsedTags = parseTagSet(record.metadata());
        String slotKey = record.slotKey();
        int objBytes = estimateSlotObjectBytes(record.id(), record.scope().sessionId(), parsedTags, slotKey);

        record.copyEmbeddingInto(vectors, slot * dim);
        norms[slot] = record.embeddingNorm();
        ids[slot] = record.id();
        kinds[slot] = record.kind().code();
        sessionIds[slot] = record.scope().sessionId();
        tags[slot] = parsedTags;
        slotKeys[slot] = slotKey;
        superseded[slot] = record.isSuperseded();
        importances[slot] = record.importance();
        updatedAtMs[slot] = record.updatedAtMillis();
        expiresAtMs[slot] = record.expiresAtMillis();
        versions[slot] = record.version();
        occupied[slot] = true;
        slotObjectBytes[slot] = objBytes;
        liveObjectBytes += objBytes;
    }

    /** 回收全部已过期的 TTL 槽位以供复用，返回回收条数（调用方持有写锁）。 */
    public int reclaimExpiredSlots(long nowMillis) {
        int reclaimed = 0;
        for (int slot = 0; slot < highWater; slot++) {
            if (!occupied[slot]) {
                continue;
            }
            long exp = expiresAtMs[slot];
            if (exp != MemoryRecord.NO_EXPIRY && exp <= nowMillis) {
                String expiredId = ids[slot];
                if (expiredId != null) {
                    idToSlot.remove(expiredId);
                }
                clearSlot(slot);
                reclaimed++;
            }
        }
        return reclaimed;
    }

    public boolean remove(String id) {
        Integer slotObj = idToSlot.remove(id);
        if (slotObj == null) {
            return false;
        }
        clearSlot(slotObj);
        return true;
    }

    /** 条件删除（AM-P1-02）：仅当槽位存在且版本精确匹配 {@code expectedVersion} 时移除，避免误删并发新写槽位。 */
    public boolean removeIfVersionMatches(String id, long expectedVersion) {
        Integer slotObj = idToSlot.get(id);
        if (slotObj == null) {
            return false;
        }
        int slot = slotObj;
        if (!occupied[slot] || versions[slot] != expectedVersion) {
            return false;
        }
        idToSlot.remove(id);
        clearSlot(slot);
        return true;
    }

    private void clearSlot(int slot) {
        liveObjectBytes = Math.max(0L, liveObjectBytes - slotObjectBytes[slot]);
        slotObjectBytes[slot] = 0;
        occupied[slot] = false;
        ids[slot] = null;
        sessionIds[slot] = null;
        tags[slot] = null;
        slotKeys[slot] = null;
        superseded[slot] = false;
        liveCount--;
        if (freeTop >= freeSlots.length) {
            int nextFreeLen = Math.min(maxCapacity, Math.max(16, freeSlots.length * 2));
            if (nextFreeLen <= freeTop) {
                nextFreeLen = freeTop + 1;
            }
            freeSlots = Arrays.copyOf(freeSlots, nextFreeLen);
        }
        freeSlots[freeTop++] = slot;
    }

    /** 重建完成后收缩多余槽位，避免 2x 扩容造成无谓常驻内存虚高。 */
    @SuppressWarnings("unchecked")
    public void trimToSize() {
        if (dim == 0 || capacity == liveCount) {
            return;
        }
        if (liveCount == 0) {
            capacity = 0;
            highWater = 0;
            vectors = new float[0];
            norms = new double[0];
            ids = new String[0];
            kinds = new byte[0];
            sessionIds = new String[0];
            tags = (Set<String>[]) new Set<?>[0];
            slotKeys = new String[0];
            superseded = new boolean[0];
            importances = new double[0];
            updatedAtMs = new long[0];
            expiresAtMs = new long[0];
            versions = new long[0];
            occupied = new boolean[0];
            slotObjectBytes = new int[0];
            liveObjectBytes = 0L;
            freeSlots = new int[0];
            freeTop = 0;
            idToSlot.clear();
            return;
        }
        int newCap = liveCount;
        float[] newVec = new float[newCap * dim];
        double[] newNorms = new double[newCap];
        String[] newIds = new String[newCap];
        byte[] newKinds = new byte[newCap];
        String[] newSessions = new String[newCap];
        Set<String>[] newTags = (Set<String>[]) new Set<?>[newCap];
        String[] newSlotKeys = new String[newCap];
        boolean[] newSuperseded = new boolean[newCap];
        double[] newImps = new double[newCap];
        long[] newUpdated = new long[newCap];
        long[] newExpires = new long[newCap];
        long[] newVersions = new long[newCap];
        boolean[] newOccupied = new boolean[newCap];
        int[] newSlotObjBytes = new int[newCap];

        int dst = 0;
        long recomputedObjBytes = 0L;
        idToSlot.clear();
        for (int src = 0; src < highWater; src++) {
            if (!occupied[src]) {
                continue;
            }
            System.arraycopy(vectors, src * dim, newVec, dst * dim, dim);
            newNorms[dst] = norms[src];
            newIds[dst] = ids[src];
            newKinds[dst] = kinds[src];
            newSessions[dst] = sessionIds[src];
            newTags[dst] = tags[src];
            newSlotKeys[dst] = slotKeys[src];
            newSuperseded[dst] = superseded[src];
            newImps[dst] = importances[src];
            newUpdated[dst] = updatedAtMs[src];
            newExpires[dst] = expiresAtMs[src];
            newVersions[dst] = versions[src];
            newOccupied[dst] = true;
            newSlotObjBytes[dst] = slotObjectBytes[src];
            recomputedObjBytes += slotObjectBytes[src];
            idToSlot.put(newIds[dst], dst);
            dst++;
        }
        this.capacity = newCap;
        this.highWater = dst;
        this.vectors = newVec;
        this.norms = newNorms;
        this.ids = newIds;
        this.kinds = newKinds;
        this.sessionIds = newSessions;
        this.tags = newTags;
        this.slotKeys = newSlotKeys;
        this.superseded = newSuperseded;
        this.importances = newImps;
        this.updatedAtMs = newUpdated;
        this.expiresAtMs = newExpires;
        this.versions = newVersions;
        this.occupied = newOccupied;
        this.slotObjectBytes = newSlotObjBytes;
        this.liveObjectBytes = recomputedObjBytes;
        this.freeSlots = new int[0];
        this.freeTop = 0;
    }

    /**
     * Filter-before-TopK 零 clone 扫描；返回按 {@code score desc, id asc} 排序的最多 {@code candidateLimit} 条候选。
     */
    public List<Candidate> search(MemoryQuery query, long nowMillis, int candidateLimit) {
        if (liveCount == 0 || dim == 0 || candidateLimit <= 0) {
            return List.of();
        }
        if (query.embeddingDim() != dim) {
            throw new IllegalArgumentException(
                    "query_embedding length " + query.embeddingDim() + " does not match established dimension " + dim);
        }
        String filterSession = query.scope().sessionId();
        String filterSlotKey = query.slotKey();
        boolean includeSuperseded = query.includeSuperseded();
        int kindMask = buildKindMask(query.kinds());
        boolean hasMinImp = query.minImportance() != null;
        double minImp = hasMinImp ? query.minImportance() : 0.0;
        boolean hasSince = query.sinceMillis() != null;
        long sinceMs = hasSince ? query.sinceMillis() : Long.MIN_VALUE;
        Set<String> reqTags = query.requiredTags();
        boolean hasReqTags = !reqTags.isEmpty();
        ScoringWeights weights = query.weights();
        double qNorm = HybridScorer.queryNorm(query);

        PriorityQueue<Candidate> heap = new PriorityQueue<>(candidateLimit + 1, MIN_HEAP_COMPARATOR);
        for (int slot = 0; slot < highWater; slot++) {
            String slotId = ids[slot];
            if (!occupied[slot] || slotId == null) {
                continue;
            }
            if (!includeSuperseded && superseded[slot]) {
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
            if (hasReqTags && !containsAllTags(tags[slot], reqTags)) {
                continue;
            }

            double sim = HybridScorer.cosineFlat(query, qNorm, vectors, slot * dim, dim, norms[slot]);
            double score = HybridScorer.combinedScore(sim, importances[slot], updatedAtMs[slot], nowMillis, weights);
            Candidate cand = new Candidate(slotId, score, sim, versions[slot], "exact_index");
            if (heap.size() < candidateLimit) {
                heap.offer(cand);
            } else if (MIN_HEAP_COMPARATOR.compare(cand, heap.peek()) > 0) {
                heap.poll();
                heap.offer(cand);
            }
        }
        if (heap.isEmpty()) {
            return List.of();
        }
        List<Candidate> ordered = new ArrayList<>(heap);
        ordered.sort(DESC_COMPARATOR);
        return ordered;
    }

    /** 解析逗号分隔的 {@code metadata.tags} 为有界不可变集合（用于 O(|required|) 匹配与精确内存计费）。 */
    public static Set<String> parseTagSet(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Set.of();
        }
        String raw = metadata.get("tags");
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> unique = new HashSet<>();
        int start = 0;
        int len = raw.length();
        while (start <= len) {
            int comma = raw.indexOf(',', start);
            String part = comma < 0 ? raw.substring(start) : raw.substring(start, comma);
            String t = part.trim();
            if (!t.isEmpty()) {
                if (t.length() > MemoryLimits.MAX_TAG_CHARS) {
                    t = t.substring(0, MemoryLimits.MAX_TAG_CHARS);
                }
                unique.add(t);
                if (unique.size() >= MemoryLimits.MAX_RECORD_TAGS) {
                    break;
                }
            }
            if (comma < 0) {
                break;
            }
            start = comma + 1;
        }
        return unique.isEmpty() ? Set.of() : Set.copyOf(unique);
    }

    /** O(|requiredTags|) 集合包含判定（AM-P2-14）。 */
    public static boolean containsAllTags(Set<String> recordTags, Set<String> requiredTags) {
        if (requiredTags == null || requiredTags.isEmpty()) {
            return true;
        }
        if (recordTags == null || recordTags.size() < requiredTags.size()) {
            return false;
        }
        for (String req : requiredTags) {
            if (!recordTags.contains(req)) {
                return false;
            }
        }
        return true;
    }

    public static int buildKindMask(Set<MemoryKind> kinds) {
        if (kinds == null || kinds.isEmpty()) {
            return 0;
        }
        int mask = 0;
        for (MemoryKind k : kinds) {
            mask |= (1 << k.code());
        }
        return mask;
    }

    private static int estimateSlotObjectBytes(String id, String sessionId, Set<String> tagSet, String slotKey) {
        long total = estimateStringBytes(id) + estimateStringBytes(sessionId) + estimateStringBytes(slotKey);
        if (tagSet != null && !tagSet.isEmpty()) {
            total += TAG_SET_BASE_BYTES + (long) tagSet.size() * TAG_SET_ENTRY_OVERHEAD_BYTES;
            for (String tag : tagSet) {
                total += estimateStringBytes(tag);
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static long estimateStringBytes(String s) {
        if (s == null) {
            return 0L;
        }
        return STRING_OVERHEAD_BYTES + (long) s.length() * 2L;
    }

    private void grow() {
        int nextCap;
        if (capacity == 0) {
            nextCap = Math.min(INITIAL_CAPACITY, maxCapacity);
        } else {
            long doubled = (long) capacity * 2L;
            nextCap = (int) Math.min(doubled, maxCapacity);
        }
        if (nextCap <= capacity) {
            throw new MemoryException(MemoryException.Code.CAPACITY_EXCEEDED,
                    "namespace index capacity exceeds limit " + maxCapacity);
        }
        vectors = Arrays.copyOf(vectors, nextCap * dim);
        norms = Arrays.copyOf(norms, nextCap);
        ids = Arrays.copyOf(ids, nextCap);
        kinds = Arrays.copyOf(kinds, nextCap);
        sessionIds = Arrays.copyOf(sessionIds, nextCap);
        tags = Arrays.copyOf(tags, nextCap);
        slotKeys = Arrays.copyOf(slotKeys, nextCap);
        superseded = Arrays.copyOf(superseded, nextCap);
        importances = Arrays.copyOf(importances, nextCap);
        updatedAtMs = Arrays.copyOf(updatedAtMs, nextCap);
        expiresAtMs = Arrays.copyOf(expiresAtMs, nextCap);
        versions = Arrays.copyOf(versions, nextCap);
        occupied = Arrays.copyOf(occupied, nextCap);
        slotObjectBytes = Arrays.copyOf(slotObjectBytes, nextCap);
        capacity = nextCap;
    }
}
