package io.tieringkv.storage.snapshot;

import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.cold.ColdTombstoneReconciler;
import io.tieringkv.storage.cold.Manifest;
import io.tieringkv.storage.cold.SSTableMeta;
import io.tieringkv.storage.cold.SSTableWriter;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.ShardedRecoveryManager;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * 存储内核真一致物理快照管理器（Wave 4 K3-1，ADR-0376）：
 * <ol>
 *   <li>Phase 1（微秒级写屏障，零磁盘 I/O）：按 {@code L1.W -> L2 -> L3[0..255] -> L4.W -> registryLock}
 *       捕获同一逻辑切面的 WAL 分片位点向量、{@code clearEpoch}、{@link MemTable.SnapshotSession}、
 *       {@link ColdStorageEngine.ColdSnapshotPin} 与 {@link VectorCollectionRegistry.RegistrySnapshotSession}；</li>
 *   <li>Phase 2（屏障外异步落盘）：冲刷 WAL、物化热层 {@code checkpoint.bin}、零拷贝硬链/流式复制已 Pin 冷表、
 *       以快照局部表号独立落盘冷层 {@code pending}、物化全部向量集合 {@code .tvif}、计算全文件 SHA-256 写出
 *       {@code snapshot-manifest.json}；</li>
 *   <li>原子提交与收尾：逐层 {@code fsyncDirectory} 后原子重命名 {@code .tmp-* -> snap-*}、原子更新 {@code LATEST}、
 *       零二次物化复用已落盘文件同步兼容 {@code walDir/checkpoint.bin}（与可选 {@code default.vidx}），
 *       并在 {@code LATEST} 持久化后再清理超限旧快照（硬性排除 {@code LATEST}，失败只记 WARN）。</li>
 * </ol>
 */
public final class ConsistentSnapshotManager {

    private static final Logger log = LoggerFactory.getLogger(ConsistentSnapshotManager.class);
    public static final int DEFAULT_MAX_RETAINED_SNAPSHOTS = 5;
    private static final int COPY_BUFFER_BYTES = 64 * 1024;

    public record SnapshotResult(
            String snapshotId,
            Path snapshotDir,
            SnapshotManifest manifest) {
    }

    /** 包内故障注入钩子：仅用于 K3-1 证伪测试（模拟 Pin 期间并发 Compaction、中途崩溃等）。 */
    public interface FaultInjector {
        default void afterBarrierCaptured(ColdStorageEngine.ColdSnapshotPin coldPin) throws IOException {
        }

        default void afterCheckpointWritten(Path tmpDir) throws IOException {
        }

        default void beforeColdManifestWritten(Path tmpDir) throws IOException {
        }

        default void beforeAtomicCommit(Path tmpDir) throws IOException {
        }

        FaultInjector NOOP = new FaultInjector() {
        };
    }

    private final Path snapshotRootDir;
    private final WALManager wal;
    private final MemTable memTable;
    private final ColdStorageEngine cold;
    private final VectorCollectionRegistry vectorRegistry;
    private final Path compatVectorCheckpointFile;
    private final int maxRetainedSnapshots;
    private final boolean syncWalCheckpointCompat;
    private final FaultInjector faultInjector;
    private final Object snapshotMutex = new Object();
    private final AtomicLong sequenceGenerator;
    private final int startupOrphansCleaned;

    public ConsistentSnapshotManager(
            Path snapshotRootDir,
            WALManager wal,
            MemTable memTable,
            ColdStorageEngine cold,
            VectorCollectionRegistry vectorRegistry,
            Path compatVectorCheckpointFile,
            int maxRetainedSnapshots,
            boolean syncWalCheckpointCompat) throws IOException {
        this(snapshotRootDir, wal, memTable, cold, vectorRegistry, compatVectorCheckpointFile,
                maxRetainedSnapshots, syncWalCheckpointCompat, FaultInjector.NOOP);
    }

    public ConsistentSnapshotManager(
            Path snapshotRootDir,
            WALManager wal,
            MemTable memTable,
            ColdStorageEngine cold,
            VectorCollectionRegistry vectorRegistry,
            Path compatVectorCheckpointFile,
            int maxRetainedSnapshots,
            boolean syncWalCheckpointCompat,
            FaultInjector faultInjector) throws IOException {
        this.snapshotRootDir = Objects.requireNonNull(snapshotRootDir, "snapshotRootDir").toAbsolutePath().normalize();
        this.wal = wal;
        this.memTable = memTable;
        this.cold = cold;
        this.vectorRegistry = vectorRegistry;
        this.compatVectorCheckpointFile = compatVectorCheckpointFile;
        this.maxRetainedSnapshots = maxRetainedSnapshots;
        this.syncWalCheckpointCompat = syncWalCheckpointCompat;
        this.faultInjector = faultInjector == null ? FaultInjector.NOOP : faultInjector;
        Files.createDirectories(this.snapshotRootDir);
        this.startupOrphansCleaned = cleanupOrphanTempEntries();
        this.sequenceGenerator = new AtomicLong(detectHighestSequence());
    }

    public Path snapshotRootDir() {
        return snapshotRootDir;
    }

    public int startupOrphansCleaned() {
        return startupOrphansCleaned;
    }

    /** 启动期或按需清扫残留 {@code .tmp-*} 目录与 {@code LATEST.tmp}，绝不触碰已提交快照。 */
    public int cleanupOrphanTempEntries() throws IOException {
        if (!Files.isDirectory(snapshotRootDir)) {
            return 0;
        }
        int cleaned = 0;
        try (Stream<Path> entries = Files.list(snapshotRootDir)) {
            List<Path> list = entries.toList();
            for (Path entry : list) {
                Path fileNamePath = entry.getFileName();
                if (fileNamePath == null) {
                    continue;
                }
                String name = fileNamePath.toString();
                if (name.startsWith(SnapshotManifest.TMP_PREFIX)
                        || name.equals(SnapshotManifest.LATEST_FILE_NAME + ".tmp")) {
                    deleteRecursively(entry);
                    cleaned++;
                }
            }
        }
        if (cleaned > 0) {
            log.info("Cleaned {} orphan temporary snapshot artifact(s) under {}", cleaned, snapshotRootDir);
        }
        return cleaned;
    }

    /** 读取 {@code LATEST} 指向的已提交快照目录；缺失或损坏时返回 empty。 */
    public Optional<Path> latestSnapshotDir() {
        Path latestFile = snapshotRootDir.resolve(SnapshotManifest.LATEST_FILE_NAME);
        if (!Files.isRegularFile(latestFile)) {
            return Optional.empty();
        }
        try {
            String id = Files.readString(latestFile, StandardCharsets.UTF_8).trim();
            if (id.isEmpty() || id.contains("/") || id.contains("\\") || id.contains("..")) {
                return Optional.empty();
            }
            Path dir = snapshotRootDir.resolve(id).normalize();
            if (!dir.startsWith(snapshotRootDir) || !Files.isDirectory(dir)) {
                return Optional.empty();
            }
            return Optional.of(dir);
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    /** 按时间/序号升序返回当前已提交的全部快照目录。 */
    public List<Path> listCommittedSnapshots() throws IOException {
        if (!Files.isDirectory(snapshotRootDir)) {
            return List.of();
        }
        List<Path> dirs = new ArrayList<>();
        try (Stream<Path> entries = Files.list(snapshotRootDir)) {
            entries.filter(Files::isDirectory).forEach(dir -> {
                Path fileNamePath = dir.getFileName();
                if (fileNamePath != null
                        && fileNamePath.toString().startsWith(SnapshotManifest.SNAPSHOT_PREFIX)
                        && Files.isRegularFile(dir.resolve(SnapshotManifest.MANIFEST_FILE_NAME))) {
                    dirs.add(dir);
                }
            });
        }
        dirs.sort(Comparator.comparing(p -> {
            Path fn = p.getFileName();
            return fn == null ? "" : fn.toString();
        }));
        return List.copyOf(dirs);
    }

    /** 执行一次端到端真一致物理快照。 */
    public SnapshotResult createSnapshot() throws IOException {
        synchronized (snapshotMutex) {
            long totalStartNanos = System.nanoTime();

            // Phase 1: 微秒级写屏障捕获跨层一致逻辑切面（严禁任何磁盘 I/O；仅统计 L3 实际阻塞热写耗时）
            // v6.5.1 P0-09：createdAtMillis 必须在持 L1.W -> L2 -> L3 写屏障期间采样，杜绝屏障前采样泄露未来写入
            TimedCut timedCut = captureConsistentCut();
            CapturedCut cut = timedCut.cut();
            long createdAtMillis = cut.cutEpochMillis();
            long seq = sequenceGenerator.incrementAndGet();
            String snapshotId = String.format(Locale.ROOT, "%s%013d-%06d",
                    SnapshotManifest.SNAPSHOT_PREFIX, createdAtMillis, seq);
            long barrierDurationMicros = timedCut.barrierHoldMicros();
            long effectiveClearEpoch = resolveClearEpoch(cut);

            Path tmpDir = snapshotRootDir.resolve(SnapshotManifest.TMP_PREFIX + snapshotId + "-" + UUID.randomUUID());
            boolean committed = false;
            try (WALManager.WalSegmentPin walPin = cut.walPin();
                 ColdStorageEngine.ColdSnapshotPin coldPin = cut.coldPin();
                 MemTable.SnapshotSession memSession = cut.memSession();
                 VectorCollectionRegistry.RegistrySnapshotSession vecSession = cut.vecSession()) {

                faultInjector.afterBarrierCaptured(coldPin);

                // Phase 2: 屏障外按严格 FIFO 排空全部切面前暂存缓冲并强制 fdatasync，
                // 保证 cut 位点之前的所有 WAL 记录均已落盘固化（Wave 5B-2 / P1-07）
                if (wal != null) {
                    wal.flushPendingCutBuffersAndForce();
                }

                Files.createDirectories(tmpDir);

                // 2.1 物化热层 MemTable（仅此一次）→ tmpDir/checkpoint.bin (+ META)
                int memEntryCount = 0;
                if (memSession != null) {
                    List<KeyValueEntry> memEntries = memSession.materializeEntries();
                    memEntryCount = memEntries.size();
                    memSession.close(); // 尽早释放热层 COW 预像
                    writeCheckpointFiles(tmpDir, cut.walState(), memEntries);
                }
                faultInjector.afterCheckpointWritten(tmpDir);

                // 2.2 物化冷层：硬链接/流式复制已 Pin SSTable + 局部编号独立落盘 pending + 写快照专属 MANIFEST
                int coldTableCount = 0;
                int coldPendingCount = 0;
                Path coldTmpDir = tmpDir.resolve("cold");
                if (coldPin != null) {
                    Files.createDirectories(coldTmpDir);
                    List<SSTableMeta> snapshotTables = new ArrayList<>(coldPin.pinnedTables().size() + 1);
                    long maxPinnedId = 0L;
                    for (SSTableMeta meta : coldPin.pinnedTables()) {
                        maxPinnedId = Math.max(maxPinnedId, meta.id());
                        Path src = meta.path(coldPin.coldDirectory());
                        Path dst = coldTmpDir.resolve(meta.fileName());
                        linkOrCopyDurable(src, dst);
                        snapshotTables.add(meta);
                    }
                    // 所有已 Pin 源表完成硬链/复制后立刻释放 Pin，允许后台 Compaction 立即回收退休表
                    coldPendingCount = coldPin.pendingSnapshot().size();
                    List<KeyValueEntry> pendingEntries = coldPin.pendingSnapshot();
                    double bloomBits = coldPin.bloomBitsPerKey();
                    int blockBytes = coldPin.blockTargetBytes();
                    var formatOptions = coldPin.formatOptions();
                    coldPin.close();

                    if (!pendingEntries.isEmpty()) {
                        // 严禁推进活跃 ColdStorageEngine.nextTableId：使用快照局部编号
                        long localPendingId = maxPinnedId + 1L;
                        SSTableMeta pendingMeta;
                        try (SSTableWriter writer = new SSTableWriter(
                                coldTmpDir, localPendingId, Math.max(1, pendingEntries.size()),
                                bloomBits, blockBytes, formatOptions)) {
                            for (KeyValueEntry entry : pendingEntries) {
                                writer.writeEntry(entry);
                            }
                            pendingMeta = writer.finish();
                        }
                        fsyncFile(pendingMeta.path(coldTmpDir));
                        snapshotTables.add(pendingMeta);
                    }
                    coldTableCount = snapshotTables.size();
                    faultInjector.beforeColdManifestWritten(tmpDir);
                    Manifest.write(coldTmpDir, effectiveClearEpoch, snapshotTables);
                }

                // 2.3 物化多集合向量 COW 切面 → tmpDir/vector/<collection>.tvif
                List<SnapshotManifest.VectorCollectionEntry> vectorEntries = new ArrayList<>();
                Path vectorTmpDir = tmpDir.resolve("vector");
                boolean defaultVectorPresent = false;
                if (vecSession != null) {
                    Map<String, VectorIndexFile.IndexData> materialized = vecSession.materializeAll();
                    vecSession.close(); // 尽早释放向量 COW 预像
                    for (Map.Entry<String, VectorIndexFile.IndexData> entry : materialized.entrySet()) {
                        String collectionName = entry.getKey();
                        VectorIndexFile.IndexData data = entry.getValue();
                        if (data.embeddings().isEmpty()) {
                            continue;
                        }
                        validateSafeFileNameSegment(collectionName);
                        Files.createDirectories(vectorTmpDir);
                        String relFile = "vector/" + collectionName + ".tvif";
                        Path target = tmpDir.resolve(relFile);
                        VectorIndexFile.write(target, data);
                        vectorEntries.add(new SnapshotManifest.VectorCollectionEntry(
                                collectionName, data.embeddings().size(), data.dim(), relFile));
                        if (VectorCollectionRegistry.DEFAULT_COLLECTION.equals(collectionName)) {
                            defaultVectorPresent = true;
                        }
                    }
                }

                // 2.4 统计全部文件 SHA-256 并写出 snapshot-manifest.json + force(true)
                List<SnapshotManifest.FileChecksum> fileChecksums = collectFileChecksums(tmpDir);
                long totalDurationMillis = Math.max(0L, (System.nanoTime() - totalStartNanos) / 1_000_000L);
                List<SnapshotManifest.WalShardPosition> manifestPositions = toManifestPositions(cut.walState());
                int effectiveShardCount = cut.walState() == null ? 0 : cut.walState().shardCount();

                SnapshotManifest manifest = new SnapshotManifest(
                        SnapshotManifest.FORMAT_VERSION,
                        snapshotId,
                        createdAtMillis,
                        effectiveClearEpoch,
                        effectiveShardCount,
                        manifestPositions,
                        barrierDurationMicros,
                        totalDurationMillis,
                        memEntryCount,
                        coldTableCount,
                        coldPendingCount,
                        vectorEntries,
                        fileChecksums);
                SnapshotManifestCodec.write(tmpDir.resolve(SnapshotManifest.MANIFEST_FILE_NAME), manifest);

                // 2.5 逐层目录 fsync（所有文件句柄均已关闭，Windows NTFS / Linux 均安全）
                if (Files.isDirectory(coldTmpDir)) {
                    CheckpointManager.fsyncDirectory(coldTmpDir);
                }
                if (Files.isDirectory(vectorTmpDir)) {
                    CheckpointManager.fsyncDirectory(vectorTmpDir);
                }
                CheckpointManager.fsyncDirectory(tmpDir);

                faultInjector.beforeAtomicCommit(tmpDir);

                // 2.6 原子提交目录 + 更新 LATEST 指针
                Path finalDir = snapshotRootDir.resolve(snapshotId);
                atomicMoveDirectory(tmpDir, finalDir);
                committed = true;
                CheckpointManager.fsyncDirectory(snapshotRootDir);
                writeLatestAtomically(snapshotId);

                // 2.7 兼容刷新 walDir/checkpoint.bin (+ META) 与 default.vidx（零二次物化，直接字节级复用；
                //     两者统一在 L2(checkpointLock) 内串行：校验 clearEpoch 未推进，且绝不把较新 Flush checkpoint
                //     回退覆盖为较旧快照切面位点，保证 WAL 裁剪与恢复严格一致，P1-02 + v7.2.1）
                if (wal != null) {
                    if (syncWalCheckpointCompat || compatVectorCheckpointFile != null) {
                        final long snapshotClearEpoch = effectiveClearEpoch;
                        final int snapshotShardCount = effectiveShardCount;
                        final boolean vectorPresent = defaultVectorPresent;
                        final List<WALManager.WALPosition> snapshotWalPositions =
                                cut.walState() == null ? List.of() : cut.walState().shardPositions();
                        if (syncWalCheckpointCompat) {
                            // ADR-0403 B1-P0-2：覆写活跃 walDir/checkpoint.bin 前必须先把活跃冷层 pending 墓碑/条目持久化，
                            // 杜绝 checkpoint 位点超前于易失冷层 pending 导致窗口崩溃丢数或旧冷值复活
                            if (cold != null) {
                                ColdTombstoneReconciler.reconcileTombstonesAndFlush(memTable, cold);
                            }
                            wal.syncCompatCheckpointIfNotOlder(
                                    snapshotClearEpoch,
                                    snapshotWalPositions,
                                    () -> syncWalCheckpointCompatFiles(finalDir, wal.directory(), snapshotShardCount));
                        }
                        if (compatVectorCheckpointFile != null) {
                            wal.runUnderCheckpointLock(() -> {
                                if (wal.committedClearEpoch() == snapshotClearEpoch) {
                                    syncCompatVectorFile(finalDir, vectorPresent);
                                }
                            });
                        }
                    }
                } else if (compatVectorCheckpointFile != null) {
                    syncCompatVectorFile(finalDir, defaultVectorPresent);
                }

                // 2.8 LATEST 落盘后再清理超限旧快照（硬性排除当前 LATEST；失败只记 WARN）
                pruneOldSnapshotsSafely(snapshotId);

                return new SnapshotResult(snapshotId, finalDir, manifest);
            } finally {
                if (!committed && Files.exists(tmpDir)) {
                    try {
                        deleteRecursively(tmpDir);
                    } catch (IOException cleanupEx) {
                        log.warn("Failed to clean aborted snapshot staging directory {}: {}",
                                tmpDir, cleanupEx.getMessage());
                    }
                }
            }
        }
    }

    private TimedCut captureConsistentCut() throws IOException {
        if (wal != null) {
            WALManager.ConsistentCutResult<CapturedCut> timed =
                    wal.runUnderConsistentCutBarrierTimed(this::captureSubsystemsInBarrier);
            return new TimedCut(timed.value(), timed.barrierHoldMicros());
        }
        long startNanos = System.nanoTime();
        CapturedCut cut = captureSubsystemsInBarrier(null);
        long holdMicros = Math.max(0L, (System.nanoTime() - startNanos) / 1_000L);
        return new TimedCut(cut, holdMicros);
    }

    private CapturedCut captureSubsystemsInBarrier(WALManager.WalCutState walState) {
        WALManager.WalSegmentPin walPin = null;
        ColdStorageEngine.ColdSnapshotPin coldPin = null;
        MemTable.SnapshotSession memSession = null;
        VectorCollectionRegistry.RegistrySnapshotSession vecSession = null;
        try {
            if (wal != null && walState != null) {
                walPin = wal.pinSegmentsFrom(walState.shardPositions());
            }
            if (cold != null) {
                coldPin = cold.acquireSnapshotPin();
            }
            if (memTable != null) {
                memSession = memTable.beginSnapshot();
            }
            if (vectorRegistry != null) {
                vecSession = vectorRegistry.beginSnapshot();
            }
            long cutEpochMillis = System.currentTimeMillis();
            return new CapturedCut(walState, walPin, coldPin, memSession, vecSession, cutEpochMillis);
        } catch (RuntimeException ex) {
            closeQuietly(vecSession);
            closeQuietly(memSession);
            closeQuietly(coldPin);
            if (walPin != null) {
                walPin.releaseWithoutIo();
            }
            throw ex;
        }
    }

    private static void writeCheckpointFiles(
            Path targetDir,
            WALManager.WalCutState walState,
            List<KeyValueEntry> entries) throws IOException {
        if (walState == null || walState.shardCount() <= 1) {
            WALManager.WALPosition pos = (walState == null || walState.shardPositions().isEmpty())
                    ? new WALManager.WALPosition(1L, 0L)
                    : walState.shardPositions().get(0);
            CheckpointManager.write(targetDir, pos, entries);
        } else {
            CheckpointManager.writeSharded(targetDir, walState.shardPositions(), entries);
            ShardedRecoveryManager.writeMeta(targetDir, walState.shardCount());
        }
    }

    private static void syncWalCheckpointCompatFiles(Path committedSnapshotDir, Path walDir, int shardCount)
            throws IOException {
        Path srcCp = committedSnapshotDir.resolve("checkpoint.bin");
        if (Files.isRegularFile(srcCp)) {
            copyFileAtomically(srcCp, walDir.resolve("checkpoint.bin"));
        }
        if (shardCount > 1) {
            Path srcMeta = committedSnapshotDir.resolve(ShardedRecoveryManager.META_FILE);
            if (Files.isRegularFile(srcMeta)) {
                copyFileAtomically(srcMeta, walDir.resolve(ShardedRecoveryManager.META_FILE));
            }
        }
        CheckpointManager.fsyncDirectory(walDir);
    }

    private void syncCompatVectorFile(Path committedSnapshotDir, boolean defaultVectorPresent) throws IOException {
        Path srcDefault = committedSnapshotDir.resolve("vector")
                .resolve(VectorCollectionRegistry.DEFAULT_COLLECTION + ".tvif");
        if (defaultVectorPresent && Files.isRegularFile(srcDefault)) {
            Path parent = compatVectorCheckpointFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            copyFileAtomically(srcDefault, compatVectorCheckpointFile);
            if (parent != null) {
                CheckpointManager.fsyncDirectory(parent);
            }
        } else if (!defaultVectorPresent && Files.exists(compatVectorCheckpointFile)) {
            // 若默认集合已清空（例如 FLUSHALL），同步更新兼容向量文件为安全空索引防止重启复活
            int maxLevel = vectorRegistry != null && vectorRegistry.collectionIfPresent(
                    VectorCollectionRegistry.DEFAULT_COLLECTION) != null
                    ? vectorRegistry.collectionIfPresent(VectorCollectionRegistry.DEFAULT_COLLECTION).maxLevel()
                    : 6;
            VectorIndexFile.write(compatVectorCheckpointFile, new VectorIndexFile.IndexData(maxLevel, 0, List.of()));
            Path parent = compatVectorCheckpointFile.toAbsolutePath().getParent();
            if (parent != null) {
                CheckpointManager.fsyncDirectory(parent);
            }
        }
    }

    private void writeLatestAtomically(String snapshotId) throws IOException {
        Path tmp = snapshotRootDir.resolve(SnapshotManifest.LATEST_FILE_NAME + ".tmp");
        Path target = snapshotRootDir.resolve(SnapshotManifest.LATEST_FILE_NAME);
        byte[] bytes = (snapshotId + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(tmp,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer src = ByteBuffer.wrap(bytes);
            while (src.hasRemaining()) {
                ch.write(src);
            }
            ch.force(true);
        }
        atomicReplaceFile(tmp, target);
        CheckpointManager.fsyncDirectory(snapshotRootDir);
    }

    private void pruneOldSnapshotsSafely(String protectedLatestId) {
        if (maxRetainedSnapshots <= 0) {
            return;
        }
        try {
            List<Path> committed = new ArrayList<>(listCommittedSnapshots());
            // v6.5.2 P1-11：按单调递增快照序列号（snap-<ts>-<seq>）排序淘汰，杜绝系统时钟回拨误删较新快照
            committed.sort(java.util.Comparator
                    .comparingLong(ConsistentSnapshotManager::parseSnapshotSequence)
                    .thenComparing(p -> p.getFileName() == null ? "" : p.getFileName().toString()));
            int toDelete = committed.size() - maxRetainedSnapshots;
            if (toDelete <= 0) {
                return;
            }
            int deleted = 0;
            for (Path candidate : committed) {
                if (deleted >= toDelete) {
                    break;
                }
                Path fn = candidate.getFileName();
                if (fn == null || protectedLatestId.equals(fn.toString())) {
                    continue;
                }
                try {
                    deleteRecursively(candidate);
                    deleted++;
                } catch (IOException ex) {
                    log.warn("Failed to prune old snapshot {}: {}", candidate, ex.getMessage());
                }
            }
            if (deleted > 0) {
                CheckpointManager.fsyncDirectory(snapshotRootDir);
            }
        } catch (IOException ex) {
            log.warn("Failed to enumerate snapshots for retention pruning under {}: {}",
                    snapshotRootDir, ex.getMessage());
        }
    }

    private long detectHighestSequence() throws IOException {
        long highest = 0L;
        for (Path dir : listCommittedSnapshots()) {
            long seq = parseSnapshotSequence(dir);
            if (seq > highest) {
                highest = seq;
            }
        }
        return highest;
    }

    static long parseSnapshotSequence(Path dir) {
        if (dir == null) {
            return -1L;
        }
        Path fn = dir.getFileName();
        if (fn == null) {
            return -1L;
        }
        String name = fn.toString();
        int dash = name.lastIndexOf('-');
        if (dash > 0 && dash < name.length() - 1) {
            try {
                return Long.parseLong(name.substring(dash + 1));
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    private static long resolveClearEpoch(CapturedCut cut) {
        long walEpoch = cut.walState() == null ? 0L : cut.walState().clearEpoch();
        long coldEpoch = cut.coldPin() == null ? 0L : cut.coldPin().clearEpoch();
        return Math.max(walEpoch, coldEpoch);
    }

    private static List<SnapshotManifest.WalShardPosition> toManifestPositions(WALManager.WalCutState walState) {
        if (walState == null) {
            return List.of();
        }
        List<WALManager.WALPosition> src = walState.shardPositions();
        List<SnapshotManifest.WalShardPosition> out = new ArrayList<>(src.size());
        for (int i = 0; i < src.size(); i++) {
            WALManager.WALPosition p = src.get(i);
            out.add(new SnapshotManifest.WalShardPosition(i, p.sequence(), p.offset()));
        }
        return out;
    }

    private static List<SnapshotManifest.FileChecksum> collectFileChecksums(Path rootDir) throws IOException {
        List<Path> regularFiles = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(rootDir)) {
            walk.filter(Files::isRegularFile).forEach(regularFiles::add);
        }
        List<SnapshotManifest.FileChecksum> entries = new ArrayList<>(regularFiles.size());
        for (Path file : regularFiles) {
            String rel = rootDir.relativize(file).toString().replace('\\', '/');
            if (SnapshotManifest.MANIFEST_FILE_NAME.equals(rel)) {
                continue;
            }
            entries.add(new SnapshotManifest.FileChecksum(rel, Files.size(file), SnapshotVerifier.sha256Hex(file)));
        }
        entries.sort(Comparator.comparing(SnapshotManifest.FileChecksum::path));
        return entries;
    }

    private static void linkOrCopyDurable(Path src, Path dst) throws IOException {
        try {
            Files.createLink(dst, src);
            return;
        } catch (UnsupportedOperationException | IOException ignored) {
            // 跨分区或无硬链权限时降级为流式复制 + fsync
        }
        streamCopyAndFsync(src, dst);
    }

    private static void copyFileAtomically(Path src, Path target) throws IOException {
        Path absTarget = target.toAbsolutePath();
        Path parent = absTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path fn = absTarget.getFileName();
        Path tmp = absTarget.resolveSibling((fn == null ? "file" : fn.toString())
                + "." + UUID.randomUUID() + ".tmp");
        try {
            streamCopyAndFsync(src, tmp);
            atomicReplaceFile(tmp, absTarget);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void streamCopyAndFsync(Path src, Path dst) throws IOException {
        byte[] buf = new byte[COPY_BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(src);
             FileChannel out = FileChannel.open(dst,
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            int read;
            while ((read = in.read(buf)) != -1) {
                ByteBuffer bb = ByteBuffer.wrap(buf, 0, read);
                while (bb.hasRemaining()) {
                    out.write(bb);
                }
            }
            out.force(true);
        }
    }

    private static void fsyncFile(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
    }

    private static void atomicMoveDirectory(Path tmpDir, Path finalDir) throws IOException {
        try {
            Files.move(tmpDir, finalDir, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmpDir, finalDir);
        }
    }

    private static void atomicReplaceFile(Path tmpFile, Path targetFile) throws IOException {
        try {
            Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void validateSafeFileNameSegment(String name) throws IOException {
        if (name == null || name.isBlank()
                || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new IOException("unsafe vector collection name for snapshot file: " + name);
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private record TimedCut(CapturedCut cut, long barrierHoldMicros) {
    }

    private record CapturedCut(
            WALManager.WalCutState walState,
            WALManager.WalSegmentPin walPin,
            ColdStorageEngine.ColdSnapshotPin coldPin,
            MemTable.SnapshotSession memSession,
            VectorCollectionRegistry.RegistrySnapshotSession vecSession,
            long cutEpochMillis) {
    }
}
