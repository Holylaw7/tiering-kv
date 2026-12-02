package io.tieringkv.vector.indexfile;

import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.VectorStore;
import io.tieringkv.vector.hnsw.HnswIndex;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 向量索引存储闭环（ADR-0319 + ADR-0376 COW 一致快照）：内存 VectorStore + 文件 checkpoint。
 *
 * <p>put/delete 走低延迟内存路径；{@link #beginSnapshot()} 以 O(1) Copy-on-Write 预像机制
 * 在微秒级屏障内锁死切面，屏障外无阻塞物化；{@link #checkpoint} 原子落盘
 * （temp + fsync + rename）；{@link #load} 校验 CRC 后重建；
 * {@link #rebuildIndex} 从唯一向量集重建 HNSW 分层。
 */
public final class VectorIndexStore {

    private final int maxLevel;
    private final VectorStore store = new VectorStore();
    private final Object snapshotLock = new Object();
    private volatile VectorSnapshotSession activeSnapshot;
    private volatile int dim;

    public VectorIndexStore(int maxLevel) {
        this.maxLevel = Math.max(1, maxLevel);
    }

    public void put(Embedding embedding) {
        if (embedding == null) {
            throw new IllegalArgumentException("embedding required");
        }
        int incomingDim = embedding.values().length;
        if (incomingDim <= 0) {
            throw new IllegalArgumentException("vector dimension must be positive");
        }
        synchronized (snapshotLock) {
            // v6.5.1 P0-13：入库前强校验维度一致性，防止同集合混维破坏 HNSW 检索与快照落盘
            int currentDim = this.dim;
            if (currentDim > 0 && store.size() > 0 && incomingDim != currentDim) {
                throw new IllegalArgumentException(
                        "vector dimension mismatch: expected " + currentDim + ", got " + incomingDim);
            }
            VectorSnapshotSession snap = activeSnapshot;
            if (snap != null) {
                snap.recordPreImage(embedding.id(), store.get(embedding.id()));
            }
            store.put(embedding);
            if (this.dim == 0 || store.size() == 1) {
                this.dim = incomingDim;
            }
        }
    }

    public boolean delete(String id) {
        synchronized (snapshotLock) {
            VectorSnapshotSession snap = activeSnapshot;
            if (snap != null) {
                snap.recordPreImage(id, store.get(id));
            }
            boolean removed = store.delete(id);
            if (removed && store.size() == 0) {
                this.dim = 0;
            }
            return removed;
        }
    }

    public void clear() {
        synchronized (snapshotLock) {
            VectorSnapshotSession snap = activeSnapshot;
            if (snap != null) {
                for (Embedding existing : store.embeddings()) {
                    snap.recordPreImage(existing.id(), existing);
                }
            }
            store.clear();
            this.dim = 0;
        }
    }

    /**
     * 开启 O(1) Copy-on-Write 向量快照会话（ADR-0376）：
     * 绝不遍历向量集合，绝不执行磁盘 I/O；并发写/删/清空自动登记预像。
     */
    public VectorSnapshotSession beginSnapshot() {
        synchronized (snapshotLock) {
            if (activeSnapshot != null) {
                throw new IllegalStateException("vector snapshot session already active");
            }
            VectorSnapshotSession session = new VectorSnapshotSession(this, maxLevel, dim);
            activeSnapshot = session;
            return session;
        }
    }

    /** 向量集合 Copy-on-Write 一致快照会话（ADR-0376）。 */
    public static final class VectorSnapshotSession implements AutoCloseable {

        private final VectorIndexStore owner;
        private final int maxLevel;
        private final int cutDim;
        private final ConcurrentHashMap<String, Optional<Embedding>> preImage = new ConcurrentHashMap<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private VectorSnapshotSession(VectorIndexStore owner, int maxLevel, int cutDim) {
            this.owner = owner;
            this.maxLevel = maxLevel;
            this.cutDim = cutDim;
        }

        void recordPreImage(String id, Embedding existing) {
            if (!closed.get() && id != null) {
                preImage.putIfAbsent(id, Optional.ofNullable(existing));
            }
        }

        /** 在屏障外无阻塞物化切面精确向量集（按 ID 字典序确定性输出）。 */
        public VectorIndexFile.IndexData materialize() {
            if (closed.get()) {
                throw new IllegalStateException("vector snapshot session already closed");
            }
            Map<String, Embedding> entries = owner.store.copyEntries();
            // 预像具有切面权威性：Optional.of(old) 还原旧值，Optional.empty() 剔除切面后新增 ID
            for (Map.Entry<String, Optional<Embedding>> e : preImage.entrySet()) {
                Optional<Embedding> original = e.getValue();
                if (original.isPresent()) {
                    entries.put(e.getKey(), original.get());
                } else {
                    entries.remove(e.getKey());
                }
            }
            List<Embedding> sorted = new ArrayList<>(entries.values());
            sorted.sort(Comparator.comparing(Embedding::id));
            int effectiveDim = sorted.isEmpty() ? cutDim : sorted.get(0).values().length;
            return new VectorIndexFile.IndexData(maxLevel, effectiveDim, sorted);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                synchronized (owner.snapshotLock) {
                    if (owner.activeSnapshot == this) {
                        owner.activeSnapshot = null;
                    }
                }
                preImage.clear();
            }
        }
    }

    public int size() {
        return store.size();
    }

    public int dim() {
        return dim;
    }

    /** 索引最大层级（checkpoint 元数据，ADR-0338）。 */
    public int maxLevel() {
        return maxLevel;
    }

    public VectorStore store() {
        return store;
    }

    public List<Embedding> snapshot() {
        return store.embeddings();
    }

    public synchronized void checkpoint(Path file) throws IOException {
        VectorIndexFile.write(file, new VectorIndexFile.IndexData(
                maxLevel, dim, snapshot()));
    }

    public static VectorIndexStore load(Path file) throws IOException {
        VectorIndexFile.IndexData data = VectorIndexFile.read(file);
        VectorIndexStore loaded = new VectorIndexStore(data.maxLevel());
        for (Embedding embedding : data.embeddings()) {
            loaded.put(embedding);
        }
        return loaded;
    }

    /** 从唯一向量集重建 HNSW 多层图（ADR-0332，确定性层级）。 */
    public HnswIndex rebuildIndex() {
        return rebuildIndex(HnswIndex.QuantizationMode.NONE);
    }

    /** 从唯一向量集按指定量化模式重建 HNSW 多层图（B4：支持 NONE / SQ8 / SQ8_RERANK）。 */
    public HnswIndex rebuildIndex(HnswIndex.QuantizationMode quantizationMode) {
        HnswIndex index = new HnswIndex(maxLevel, quantizationMode);
        index.build(snapshot());
        return index;
    }
}
