package io.tieringkv.vector.collection;

import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.indexfile.VectorIndexFile;
import io.tieringkv.vector.indexfile.VectorIndexStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 向量多集合命名空间（ADR-0338）：collection → VectorIndexStore，
 * dirty 跟踪 + 原子 checkpoint + 自动刷盘。
 *
 * <p>写入/删除标记集合 dirty；{@link #checkpoint}/{@link #checkpointAll}
 * 以 VectorIndexFile 既有格式原子落盘（`<collection>.tvif`）；
 * {@link #startAutoCheckpoint} 后台 daemon 定时刷脏，{@link #close}
 * 停调度并兜底全量 checkpoint（与水位周期模式一致）。
 */
public final class VectorCollectionRegistry implements AutoCloseable {

    public static final String DEFAULT_COLLECTION = "default";
    /** 集合名白名单正则（v6.5.1 P0-13）：仅允许安全文件名字符，严禁路径分隔符、控制字符及 ".."。 */
    private static final Pattern SAFE_COLLECTION_NAME = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");

    private final int defaultMaxLevel;
    private final Map<String, VectorIndexStore> collections =
            new ConcurrentHashMap<>();
    private final Set<String> dirty = ConcurrentHashMap.newKeySet();
    /** 轻量集合管理锁（ADR-0376）：保护多集合增删与 Phase 1 快照切面互斥，锁序位于 L4 之后且绝不反向回调存储层。 */
    private final Object registryLock = new Object();
    private volatile Path checkpointDir;
    private volatile ScheduledExecutorService scheduler;

    public VectorCollectionRegistry() {
        this(6);
    }

    public VectorCollectionRegistry(int defaultMaxLevel) {
        this.defaultMaxLevel = Math.max(1, defaultMaxLevel);
    }

    /** 兼容既有单 store 接线：默认集合指向注入实例。 */
    public static VectorCollectionRegistry ofDefault(
            VectorIndexStore store) {
        if (store == null) {
            throw new IllegalArgumentException("store required");
        }
        VectorCollectionRegistry registry = new VectorCollectionRegistry(
                store.maxLevel());
        registry.collections.put(DEFAULT_COLLECTION, store);
        return registry;
    }

    public VectorIndexStore collection(String name) {
        String normalized = normalize(name);
        synchronized (registryLock) {
            return collections.computeIfAbsent(normalized,
                    ignored -> new VectorIndexStore(defaultMaxLevel));
        }
    }

    /** 非创建读取：缺失返回 null（搜索空集合/错误判定）。 */
    public VectorIndexStore collectionIfPresent(String name) {
        return collections.get(normalize(name));
    }

    public boolean hasCollection(String name) {
        return collections.containsKey(normalize(name));
    }

    public boolean drop(String name) {
        String normalized = normalize(name);
        synchronized (registryLock) {
            boolean removed = collections.remove(normalized) != null;
            dirty.remove(normalized);
            return removed;
        }
    }

    /** 集合名（字典序，含 default）。 */
    public List<String> names() {
        return new ArrayList<>(new TreeSet<>(collections.keySet()));
    }

    public int size() {
        return collections.size();
    }

    public int size(String name) {
        VectorIndexStore store = collectionIfPresent(name);
        return store == null ? 0 : store.size();
    }

    /** 全部集合向量总数（checkpoint 水位用，ADR-0344 收口）。 */
    public long totalVectors() {
        long total = 0;
        for (VectorIndexStore store : collections.values()) {
            total += store.size();
        }
        return total;
    }

    public Set<String> dirtyNames() {
        return Set.copyOf(dirty);
    }

    public void put(String collection, Embedding embedding) {
        String name = normalize(collection);
        if (embedding == null || embedding.values().length == 0) {
            throw new IllegalArgumentException("embedding with positive dimension required");
        }
        synchronized (registryLock) {
            VectorIndexStore existing = collections.get(name);
            if (existing != null) {
                existing.put(embedding);
            } else {
                VectorIndexStore created = new VectorIndexStore(defaultMaxLevel);
                created.put(embedding);
                collections.put(name, created);
            }
            dirty.add(name);
        }
    }

    public boolean delete(String collection, String id) {
        String name = normalize(collection);
        synchronized (registryLock) {
            VectorIndexStore store = collections.get(name);
            if (store == null) {
                return false;
            }
            boolean removed = store.delete(id);
            dirty.add(name);
            return removed;
        }
    }

    /**
     * 在轻量集合管理锁下以 O(集合数) 纯内存开销捕获全部向量集合的 COW 切面（ADR-0376）：
     * 防止 Phase 1 切面遍历集合表期间与并发 {@code VECTOR.ADD / DROP} 竞态；
     * 释放锁后由后台线程无阻塞物化各集合 {@code .tvif}。
     */
    public RegistrySnapshotSession beginSnapshot() {
        synchronized (registryLock) {
            Map<String, VectorIndexStore.VectorSnapshotSession> sessions = new TreeMap<>();
            try {
                for (Map.Entry<String, VectorIndexStore> entry : collections.entrySet()) {
                    sessions.put(entry.getKey(), entry.getValue().beginSnapshot());
                }
            } catch (RuntimeException ex) {
                for (VectorIndexStore.VectorSnapshotSession opened : sessions.values()) {
                    opened.close();
                }
                throw ex;
            }
            return new RegistrySnapshotSession(sessions);
        }
    }

    /** 多集合向量 COW 一致快照会话（ADR-0376）。 */
    public static final class RegistrySnapshotSession implements AutoCloseable {

        private final Map<String, VectorIndexStore.VectorSnapshotSession> sessions;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private RegistrySnapshotSession(Map<String, VectorIndexStore.VectorSnapshotSession> sessions) {
            this.sessions = Map.copyOf(sessions);
        }

        /** 按集合名字典序在屏障外无阻塞物化全部集合向量快照。 */
        public Map<String, VectorIndexFile.IndexData> materializeAll() {
            if (closed.get()) {
                throw new IllegalStateException("vector registry snapshot session already closed");
            }
            Map<String, VectorIndexFile.IndexData> result = new LinkedHashMap<>();
            for (String name : new TreeSet<>(sessions.keySet())) {
                result.put(name, sessions.get(name).materialize());
            }
            return Collections.unmodifiableMap(result);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                for (VectorIndexStore.VectorSnapshotSession session : sessions.values()) {
                    session.close();
                }
            }
        }
    }

    public void configureCheckpoint(Path directory) {
        this.checkpointDir = directory;
    }

    public Path checkpointDir() {
        return checkpointDir;
    }

    public synchronized void checkpoint(String collection, Path directory)
            throws IOException {
        String name = normalize(collection);
        VectorIndexStore store = collections.get(name);
        if (store == null) {
            throw new IOException("no collection " + name);
        }
        Path target = directory != null ? directory : checkpointDir;
        if (target == null) {
            throw new IOException("checkpoint dir not configured");
        }
        Files.createDirectories(target);
        Path normalizedDir = target.toAbsolutePath().normalize();
        Path outputFile = normalizedDir.resolve(name + ".tvif").normalize();
        if (!outputFile.startsWith(normalizedDir)) {
            throw new IOException("unsafe checkpoint path for collection: " + name);
        }
        VectorIndexFile.write(outputFile,
                new VectorIndexFile.IndexData(store.maxLevel(),
                        store.dim(), store.snapshot()));
        dirty.remove(name);
    }

    public synchronized void checkpointAll(Path directory)
            throws IOException {
        Path target = directory != null ? directory : checkpointDir;
        if (target == null) {
            throw new IOException("checkpoint dir not configured");
        }
        for (String name : collections.keySet()) {
            checkpoint(name, target);
        }
    }

    public static VectorCollectionRegistry loadAll(Path directory)
            throws IOException {
        VectorCollectionRegistry registry = new VectorCollectionRegistry();
        if (!Files.isDirectory(directory)) {
            return registry;
        }
        try (var paths = Files.list(directory)) {
            List<Path> files = paths
                    .filter(path -> path.getFileName().toString()
                            .endsWith(".tvif"))
                    .toList();
            for (Path file : files) {
                String fileName = file.getFileName().toString();
                String name = fileName.substring(0,
                        fileName.length() - ".tvif".length());
                if (!isSafeCollectionName(name)) {
                    continue;
                }
                registry.collections.put(name,
                        VectorIndexStore.load(file));
            }
        }
        return registry;
    }

    /**
     * 冷启动加载目录中全部非 default 持久化向量集合（*.tvif），保留已注入的 default 集合映射（v6.5.1 P0-02）。
     *
     * @return 本次成功加载的命名集合数量
     */
    public int loadPersistedCollections(Path directory) throws IOException {
        if (directory == null || !Files.isDirectory(directory)) {
            return 0;
        }
        int loaded = 0;
        try (var paths = Files.list(directory)) {
            List<Path> files = paths
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName() != null
                            && path.getFileName().toString().endsWith(".tvif"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                String fileName = file.getFileName().toString();
                String name = fileName.substring(0, fileName.length() - ".tvif".length());
                if (!isSafeCollectionName(name) || DEFAULT_COLLECTION.equals(name)) {
                    continue;
                }
                VectorIndexStore store = VectorIndexStore.load(file);
                synchronized (registryLock) {
                    collections.put(name, store);
                }
                loaded++;
            }
        }
        return loaded;
    }

    /** 定时刷脏集合（intervalMillis > 0）；重复调用幂等。 */
    public synchronized void startAutoCheckpoint(long intervalMillis) {
        if (intervalMillis <= 0) {
            throw new IllegalArgumentException(
                    "intervalMillis must be positive");
        }
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                runnable -> {
                    Thread thread = new Thread(runnable,
                            "vector-collection-checkpoint");
                    thread.setDaemon(true);
                    return thread;
                });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                for (String name : dirtyNames()) {
                    checkpoint(name, null);
                }
            } catch (IOException ignored) {
                // 下次周期重试；close 兜底
            }
        }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    public boolean autoCheckpointRunning() {
        return scheduler != null;
    }

    @Override
    public synchronized void close() throws IOException {
        ScheduledExecutorService executor = scheduler;
        if (executor != null) {
            executor.shutdownNow();
            scheduler = null;
        }
        if (checkpointDir != null) {
            checkpointAll(checkpointDir);
        }
    }

    private static boolean isSafeCollectionName(String name) {
        return name != null
                && !name.isBlank()
                && SAFE_COLLECTION_NAME.matcher(name).matches()
                && !".".equals(name)
                && !name.contains("..");
    }

    private static String normalize(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException(
                    "collection name required");
        }
        if (!isSafeCollectionName(name)) {
            throw new IllegalArgumentException(
                    "invalid collection name: must match ^[a-zA-Z0-9._-]{1,64}$ and must not contain '..'");
        }
        return name;
    }
}
