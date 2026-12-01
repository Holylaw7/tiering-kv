package io.tieringkv.storage.pitr;

import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.WalArchiveChainValidator;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.snapshot.SnapshotVerifier;
import io.tieringkv.storage.types.MultiModelCodec;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import io.tieringkv.storage.wal.CheckpointManager;
import io.tieringkv.storage.wal.ShardedRecoveryManager;
import io.tieringkv.storage.wal.WALEntry;
import io.tieringkv.storage.wal.WALManager;
import io.tieringkv.storage.wal.WALReader;
import io.tieringkv.vector.Embedding;
import io.tieringkv.vector.collection.VectorCollectionRegistry;
import io.tieringkv.vector.indexfile.VectorIndexFile;
import io.tieringkv.vector.indexfile.VectorIndexStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 存储内核 PITR（按时间点恢复）隔离目录协调器（Wave 4 K3-2，ADR-0377）：
 * <ol>
 *   <li>隔离校验：强校验 {@code targetDataDir} 不存在或为空且不与基线快照/归档目录/活跃数据目录重叠；</li>
 *   <li>基线验真：调用 {@link SnapshotVerifier#verify(Path)} 全文件验签，失败即停；</li>
 *   <li>归档强检：调用 {@link WalArchiveChainValidator} 校验全分片序号零空洞与每段 SHA-256；</li>
 *   <li>两阶段回放与原子发布：按全分片提交的 {@code CLEAR_ALL} 屏障重建热层、冷层与路径 A Typed KV 向量，
 *       保留路径 B 多集合向量于基线切面，落盘标准 {@code wal/ + cold/ + vector/ + pitr-recovery-report.json}。</li>
 * </ol>
 */
public final class PitrRecoveryCoordinator {

    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    private static final int DEFAULT_VECTOR_MAX_LEVEL = 6;

    public PitrRecoveryReport recover(PitrRecoveryRequest request) throws IOException {
        Objects.requireNonNull(request, "request");
        long startedNanos = System.nanoTime();

        Path baseSnapDir = request.baseSnapshotDir().toAbsolutePath().normalize();
        Path targetDir = request.targetDataDir().toAbsolutePath().normalize();

        // Step 0: 严格隔离校验（严禁覆盖活跃目录、基线快照或非空目录）
        validateIsolatedTargetDirectory(targetDir, baseSnapDir, request.archiveStore(),
                request.forbiddenOverlapPaths());

        // Step 1: 基线快照全量 SHA-256 与结构先验校验
        SnapshotVerifier.VerificationResult snapVerify = SnapshotVerifier.verify(baseSnapDir);
        if (!snapVerify.valid() || snapVerify.manifest() == null) {
            throw new IOException("BASE_SNAPSHOT_INVALID: " + String.join("; ", snapVerify.errors()));
        }
        SnapshotManifest baseManifest = snapVerify.manifest();

        // Step 2: 多分片 WAL 归档链严格连续性与 SHA-256 先验校验
        long cutoffMillis = request.target().effectiveCutoffMillis();
        WalArchiveChainValidator.ValidatedArchiveChain validatedChain = WalArchiveChainValidator.validate(
                request.archiveStore(), baseManifest, cutoffMillis);

        // Step 3: 在独立暂存目录中下载归档段、执行两阶段 CLEAR_ALL 屏障回放并落盘目标数据目录
        boolean targetExistedBefore = Files.exists(targetDir);
        Files.createDirectories(targetDir);
        Path stagingDir = targetDir.resolve(".pitr-staging-" + UUID.randomUUID());
        boolean published = false;
        try {
            Path stagingWal = stagingDir.resolve("wal");
            Path stagingCold = stagingDir.resolve("cold");
            Path stagingVector = stagingDir.resolve("vector");
            Path stagingDownloads = stagingDir.resolve(".wal-downloads");
            Files.createDirectories(stagingWal);
            Files.createDirectories(stagingCold);
            Files.createDirectories(stagingVector);
            Files.createDirectories(stagingDownloads);

            // 3.1 从 ArchiveStore 流式物化校验通过的 WAL 段至临时下载目录
            Map<Integer, Map<Long, Path>> downloadedSegments = materializeArchiveSegments(
                    request.archiveStore(), validatedChain, stagingDownloads);

            // 3.2 Phase A: 扫描全分片目标截止时间内的全部合法 CLEAR_ALL 屏障与最大记录时间戳
            PhaseAScan phaseA = scanCommittedClearBarriers(
                    validatedChain, downloadedSegments, baseManifest.clearEpoch(), cutoffMillis);

            long ttlReferenceTimeMillis = request.target().mode() == PitrTarget.Mode.TIMESTAMP
                    ? request.target().targetTimestampMillis()
                    : Math.max(System.currentTimeMillis(),
                            Math.max(baseManifest.createdAtEpochMillis(), phaseA.maxObservedRecordTs()));

            // 3.3 拷贝基线冷层与向量至隔离暂存目录（绝不硬链基线，防止回放改动基线快照）
            copyBaseColdToStaging(baseSnapDir, stagingCold);
            copyBaseVectorsToStaging(baseSnapDir, stagingVector);

            VectorIndexStore defaultVectorStore = loadOrCreateDefaultVectorStore(stagingVector);
            MemTable targetMem = MemTable.createForTest(() -> ttlReferenceTimeMillis,
                    new MemoryManager(Long.MAX_VALUE));
            long recordsApplied = 0L;
            long segmentsReplayed = 0L;
            long recoveredHotKeys;
            int recoveredColdTables;

            try (ColdStorageEngine targetCold = new ColdStorageEngine(
                    ColdStorageEngine.Config.defaults(stagingCold))) {

                if (phaseA.effectiveClearEpoch() > baseManifest.clearEpoch()) {
                    // 跨越全局 CLEAR_ALL 屏障：先清除基线 KV 对应的默认向量键（不误删独立多集合向量），再清空冷层
                    removeBaseKvVectorsFromDefaultStore(baseSnapDir, targetCold, defaultVectorStore);
                    targetCold.clearToEpoch(phaseA.effectiveClearEpoch());
                } else {
                    // 未跨越 CLEAR_ALL：按目标参考时钟载入基线 checkpoint.bin
                    CheckpointManager.Checkpoint baseCp = CheckpointManager.read(baseSnapDir);
                    if (baseCp != null) {
                        restoreCheckpointAtClock(targetMem, baseCp, ttlReferenceTimeMillis);
                    }
                }

                // 3.4 Phase B: 逐分片自确定起点重放所有 timestamp <= cutoffMillis 的记录
                ReplaySummary replaySummary = replayValidatedChain(
                        validatedChain,
                        downloadedSegments,
                        phaseA,
                        baseManifest.clearEpoch(),
                        cutoffMillis,
                        ttlReferenceTimeMillis,
                        targetMem,
                        targetCold,
                        defaultVectorStore);
                recordsApplied = replaySummary.recordsApplied();
                segmentsReplayed = replaySummary.segmentsReplayed();

                // 将回放产生的冷层墓碑/变更刷盘固化为冷表 + MANIFEST v2
                targetCold.flushPending();
                recoveredColdTables = targetCold.tablesSnapshot().size();
            }

            try {
                // 3.5 落盘目标 wal/checkpoint.bin (+ META + clear.epoch)，使新实例启动从干净起点直接恢复
                List<KeyValueEntry> finalHotEntries = collectSortedLiveEntries(targetMem);
                recoveredHotKeys = finalHotEntries.size();
                writeRecoveredWalState(stagingWal, baseManifest.walShardCount(),
                        phaseA.effectiveClearEpoch(), finalHotEntries);
            } finally {
                targetMem.close();
            }

            // 3.6 落盘更新后的默认向量文件（default.tvif + 兼容 default.vidx），并汇总全部集合审计清单
            List<SnapshotManifest.VectorCollectionEntry> vectorCollections =
                    persistAndAuditVectors(stagingVector, defaultVectorStore);

            // 3.7 清除临时下载目录，原子移交 wal/ cold/ vector/ 至目标数据目录
            deleteRecursively(stagingDownloads);
            Files.move(stagingWal, targetDir.resolve("wal"));
            Files.move(stagingCold, targetDir.resolve("cold"));
            Files.move(stagingVector, targetDir.resolve("vector"));
            deleteRecursively(stagingDir);

            long durationMillis = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            PitrRecoveryReport report = new PitrRecoveryReport(
                    PitrRecoveryReport.FORMAT_VERSION,
                    baseManifest.snapshotId(),
                    request.target().mode().name(),
                    request.target().mode() == PitrTarget.Mode.TIMESTAMP
                            ? request.target().targetTimestampMillis()
                            : ttlReferenceTimeMillis,
                    baseManifest.clearEpoch(),
                    phaseA.effectiveClearEpoch(),
                    phaseA.clearBarriersCrossed(),
                    baseManifest.walShardCount(),
                    validatedChain.totalSegmentsValidated(),
                    segmentsReplayed,
                    phaseA.recordsScanned(),
                    recordsApplied,
                    recoveredHotKeys,
                    recoveredColdTables,
                    PitrRecoveryReport.VECTOR_SCOPE,
                    vectorCollections,
                    durationMillis);

            writeReportDurable(targetDir.resolve(PitrRecoveryReport.REPORT_FILE_NAME), report);
            CheckpointManager.fsyncDirectory(targetDir);
            published = true;
            return report;
        } finally {
            if (!published) {
                try {
                    deleteRecursively(stagingDir);
                    if (!targetExistedBefore) {
                        deleteRecursively(targetDir);
                    }
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void validateIsolatedTargetDirectory(
            Path targetDir,
            Path baseSnapDir,
            ArchiveStore archiveStore,
            Set<Path> extraForbidden) throws IOException {
        List<Path> forbidden = new ArrayList<>();
        forbidden.add(baseSnapDir);
        if (archiveStore instanceof LocalFilesystemArchiveStore local) {
            forbidden.add(local.rootDir());
        }
        for (Path p : extraForbidden) {
            if (p != null) {
                forbidden.add(p.toAbsolutePath().normalize());
            }
        }
        for (Path blocked : forbidden) {
            if (targetDir.equals(blocked) || targetDir.startsWith(blocked) || blocked.startsWith(targetDir)) {
                throw new IOException("TARGET_DIR_OVERLAPS_SOURCE: target=" + targetDir + " overlaps " + blocked);
            }
        }
        if (Files.exists(targetDir)) {
            if (!Files.isDirectory(targetDir)) {
                throw new IOException("TARGET_DIR_NOT_DIRECTORY: " + targetDir);
            }
            try (Stream<Path> entries = Files.list(targetDir)) {
                if (entries.findAny().isPresent()) {
                    throw new IOException("TARGET_DIR_NOT_EMPTY: " + targetDir);
                }
            }
        }
    }

    private static Map<Integer, Map<Long, Path>> materializeArchiveSegments(
            ArchiveStore store,
            WalArchiveChainValidator.ValidatedArchiveChain chain,
            Path downloadRoot) throws IOException {
        Map<Integer, Map<Long, Path>> result = new HashMap<>();
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        for (WalArchiveChainValidator.ValidatedShardChain shard : chain.shards()) {
            Path shardDir = downloadRoot.resolve(String.format(Locale.ROOT, "shard-%02d", shard.shardId()));
            Files.createDirectories(shardDir);
            Map<Long, Path> seqPaths = new LinkedHashMap<>();
            for (WalArchiveSegmentMeta meta : shard.segments()) {
                Path dst = shardDir.resolve(String.format(Locale.ROOT, "%06d.log", meta.sequence()));
                try (InputStream in = store.openObject(meta.logObjectKey());
                     FileChannel out = FileChannel.open(dst,
                             StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        ByteBuffer bb = ByteBuffer.wrap(buffer, 0, n);
                        while (bb.hasRemaining()) {
                            out.write(bb);
                        }
                    }
                }
                seqPaths.put(meta.sequence(), dst);
            }
            result.put(shard.shardId(), seqPaths);
        }
        return result;
    }

    private static PhaseAScan scanCommittedClearBarriers(
            WalArchiveChainValidator.ValidatedArchiveChain chain,
            Map<Integer, Map<Long, Path>> downloadedSegments,
            long baseClearEpoch,
            long cutoffMillis) throws IOException {
        int shardCount = chain.shardCount();
        List<Map<Long, WALManager.WALPosition>> perShardClears = new ArrayList<>(shardCount);
        long recordsScanned = 0L;
        long maxObservedTs = 0L;

        for (WalArchiveChainValidator.ValidatedShardChain shard : chain.shards()) {
            Map<Long, WALManager.WALPosition> clearEnds = new LinkedHashMap<>();
            Map<Long, Path> seqFiles = downloadedSegments.getOrDefault(shard.shardId(), Map.of());
            for (WalArchiveSegmentMeta meta : shard.segments()) {
                Path logFile = seqFiles.get(meta.sequence());
                long skip = meta.sequence() == shard.baseSequence() ? shard.baseOffset() : 0L;
                try (WALReader reader = new WALReader(logFile, skip)) {
                    WALEntry entry;
                    while ((entry = reader.next()) != null) {
                        recordsScanned++;
                        if (entry.timestamp() <= cutoffMillis) {
                            if (entry.timestamp() > maxObservedTs) {
                                maxObservedTs = entry.timestamp();
                            }
                            if (entry.operation() == WALEntry.Operation.CLEAR_ALL) {
                                clearEnds.put(entry.version(),
                                        new WALManager.WALPosition(meta.sequence(), reader.offset()));
                            }
                        }
                    }
                }
            }
            perShardClears.add(clearEnds);
        }

        // 仅当同一 clearEpoch (> baseClearEpoch) 在全部 S 分片均存在且 <= cutoffMillis 时才视为已提交屏障
        Set<Long> commonEpochs = null;
        for (Map<Long, WALManager.WALPosition> shardMap : perShardClears) {
            if (commonEpochs == null) {
                commonEpochs = new HashSet<>(shardMap.keySet());
            } else {
                commonEpochs.retainAll(shardMap.keySet());
            }
        }
        long effectiveEpoch = baseClearEpoch;
        int crossed = 0;
        if (commonEpochs != null) {
            for (Long epoch : new TreeSet<>(commonEpochs)) {
                if (epoch > baseClearEpoch) {
                    crossed++;
                    if (epoch > effectiveEpoch) {
                        effectiveEpoch = epoch;
                    }
                }
            }
        }
        return new PhaseAScan(effectiveEpoch, crossed, perShardClears, recordsScanned, maxObservedTs);
    }

    private static ReplaySummary replayValidatedChain(
            WalArchiveChainValidator.ValidatedArchiveChain chain,
            Map<Integer, Map<Long, Path>> downloadedSegments,
            PhaseAScan phaseA,
            long baseClearEpoch,
            long cutoffMillis,
            long ttlRefMillis,
            MemTable targetMem,
            ColdStorageEngine targetCold,
            VectorIndexStore defaultVectorStore) throws IOException {
        boolean cleared = phaseA.effectiveClearEpoch() > baseClearEpoch;
        long recordsApplied = 0L;
        long segmentsReplayed = 0L;

        for (WalArchiveChainValidator.ValidatedShardChain shard : chain.shards()) {
            WALManager.WALPosition startPos = cleared
                    ? phaseA.perShardClearEnds().get(shard.shardId()).get(phaseA.effectiveClearEpoch())
                    : new WALManager.WALPosition(shard.baseSequence(), shard.baseOffset());
            Map<Long, Path> seqFiles = downloadedSegments.getOrDefault(shard.shardId(), Map.of());

            for (WalArchiveSegmentMeta meta : shard.segments()) {
                if (meta.sequence() < startPos.sequence()) {
                    continue;
                }
                Path logFile = seqFiles.get(meta.sequence());
                long skip = meta.sequence() == startPos.sequence() ? startPos.offset() : 0L;
                segmentsReplayed++;
                try (WALReader reader = new WALReader(logFile, skip)) {
                    WALEntry entry;
                    while ((entry = reader.next()) != null) {
                        if (entry.timestamp() > cutoffMillis) {
                            continue;
                        }
                        if (entry.operation() == WALEntry.Operation.CLEAR_ALL) {
                            continue; // 已由 Phase A 处理或为未提交撕裂屏障
                        }
                        applyReplayEntry(entry, ttlRefMillis, targetMem, targetCold, defaultVectorStore);
                        recordsApplied++;
                    }
                }
            }
        }
        return new ReplaySummary(segmentsReplayed, recordsApplied);
    }

    private static void applyReplayEntry(
            WALEntry entry,
            long ttlRefMillis,
            MemTable targetMem,
            ColdStorageEngine targetCold,
            VectorIndexStore defaultVectorStore) {
        byte[] key = entry.key();
        byte[] previousValue = currentLiveValue(key, targetMem, targetCold);
        switch (entry.operation()) {
            case PUT -> {
                if (entry.ttlMillis() > 0L) {
                    long expireAt = entry.timestamp() + entry.ttlMillis();
                    long remaining = expireAt - ttlRefMillis;
                    if (remaining <= 0L) {
                        // 目标恢复时刻前已过期：写热层与冷层墓碑防旧值复活
                        applyDeleteReplay(key, previousValue, targetMem, targetCold, defaultVectorStore);
                        return;
                    }
                    if (targetCold.entry(key) != null) {
                        targetCold.delete(key);
                    }
                    targetMem.put(key, entry.value(), remaining);
                    syncVectorOnValueChange(key, previousValue, entry.value(), defaultVectorStore);
                } else {
                    if (targetCold.entry(key) != null) {
                        targetCold.delete(key);
                    }
                    targetMem.put(key, entry.value());
                    syncVectorOnValueChange(key, previousValue, entry.value(), defaultVectorStore);
                }
            }
            case DELETE -> applyDeleteReplay(key, previousValue, targetMem, targetCold, defaultVectorStore);
            case CLEAR_ALL -> {
                // Phase B 忽略
            }
        }
    }

    private static void applyDeleteReplay(
            byte[] key,
            byte[] previousValue,
            MemTable targetMem,
            ColdStorageEngine targetCold,
            VectorIndexStore defaultVectorStore) {
        targetMem.putTombstone(key);
        if (targetCold.entry(key) != null) {
            targetCold.delete(key);
        }
        if (isVector(previousValue)) {
            defaultVectorStore.delete(new String(key, StandardCharsets.UTF_8));
        }
    }

    private static byte[] currentLiveValue(byte[] key, MemTable mem, ColdStorageEngine cold) {
        byte[] hot = mem.get(key);
        if (hot != null) {
            return hot;
        }
        if (mem.hasTombstone(key)) {
            return null;
        }
        return cold.get(key);
    }

    private static void syncVectorOnValueChange(
            byte[] key, byte[] oldVal, byte[] newVal, VectorIndexStore defaultVectorStore) {
        String keyStr = new String(key, StandardCharsets.UTF_8);
        if (isVector(oldVal)) {
            defaultVectorStore.delete(keyStr);
        }
        if (isVector(newVal)) {
            defaultVectorStore.put(new Embedding(keyStr, MultiModelCodec.decodeVector(newVal)));
        }
    }

    private static void removeBaseKvVectorsFromDefaultStore(
            Path baseSnapDir,
            ColdStorageEngine baseCold,
            VectorIndexStore defaultVectorStore) {
        CheckpointManager.Checkpoint baseCp = CheckpointManager.read(baseSnapDir);
        if (baseCp != null) {
            for (KeyValueEntry entry : baseCp.entries()) {
                if (isVector(entry.value())) {
                    defaultVectorStore.delete(new String(entry.key(), StandardCharsets.UTF_8));
                }
            }
        }
        try (StorageIterator it = baseCold.iterator()) {
            while (it.hasNext()) {
                KeyValueEntry entry = it.next();
                if (isVector(entry.value())) {
                    defaultVectorStore.delete(new String(entry.key(), StandardCharsets.UTF_8));
                }
            }
        }
    }

    private static void restoreCheckpointAtClock(
            MemTable targetMem, CheckpointManager.Checkpoint checkpoint, long clockMillis) {
        for (KeyValueEntry entry : checkpoint.entries()) {
            if (entry.expireTimestamp() >= 0L) {
                long remaining = entry.expireTimestamp() - clockMillis;
                if (remaining <= 0L) {
                    continue;
                }
                targetMem.put(entry.key(), entry.value(), remaining);
            } else {
                targetMem.put(entry.key(), entry.value());
            }
        }
    }

    private static List<KeyValueEntry> collectSortedLiveEntries(MemTable mem) {
        List<KeyValueEntry> entries = new ArrayList<>();
        try (StorageIterator it = mem.iterator()) {
            while (it.hasNext()) {
                entries.add(it.next());
            }
        }
        return entries;
    }

    private static void writeRecoveredWalState(
            Path walDir, int shardCount, long clearEpoch, List<KeyValueEntry> entries) throws IOException {
        if (shardCount <= 1) {
            CheckpointManager.write(walDir, new WALManager.WALPosition(1L, 0L), entries);
        } else {
            List<WALManager.WALPosition> cleanStarts = new ArrayList<>(shardCount);
            for (int i = 0; i < shardCount; i++) {
                cleanStarts.add(new WALManager.WALPosition(1L, 0L));
            }
            CheckpointManager.writeSharded(walDir, cleanStarts, entries);
            ShardedRecoveryManager.writeMeta(walDir, shardCount);
        }
        if (clearEpoch > 0L) {
            WALManager.writeClearEpochFile(walDir, clearEpoch);
        }
        CheckpointManager.fsyncDirectory(walDir);
    }

    private static void copyBaseColdToStaging(Path baseSnapDir, Path stagingCold) throws IOException {
        Path baseCold = baseSnapDir.resolve("cold");
        if (!Files.isDirectory(baseCold)) {
            return;
        }
        try (Stream<Path> files = Files.list(baseCold)) {
            for (Path src : files.toList()) {
                if (Files.isRegularFile(src)) {
                    Path fn = src.getFileName();
                    if (fn != null) {
                        Files.copy(src, stagingCold.resolve(fn.toString()), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    private static void copyBaseVectorsToStaging(Path baseSnapDir, Path stagingVector) throws IOException {
        Path baseVec = baseSnapDir.resolve("vector");
        if (!Files.isDirectory(baseVec)) {
            return;
        }
        try (Stream<Path> files = Files.list(baseVec)) {
            for (Path src : files.toList()) {
                if (Files.isRegularFile(src)) {
                    Path fn = src.getFileName();
                    if (fn != null && fn.toString().endsWith(".tvif")) {
                        Files.copy(src, stagingVector.resolve(fn.toString()), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    private static VectorIndexStore loadOrCreateDefaultVectorStore(Path stagingVector) throws IOException {
        Path defaultTvif = stagingVector.resolve(VectorCollectionRegistry.DEFAULT_COLLECTION + ".tvif");
        if (Files.isRegularFile(defaultTvif)) {
            return VectorIndexStore.load(defaultTvif);
        }
        return new VectorIndexStore(DEFAULT_VECTOR_MAX_LEVEL);
    }

    private static List<SnapshotManifest.VectorCollectionEntry> persistAndAuditVectors(
            Path stagingVector, VectorIndexStore defaultVectorStore) throws IOException {
        Path defaultTvif = stagingVector.resolve(VectorCollectionRegistry.DEFAULT_COLLECTION + ".tvif");
        Path defaultVidx = stagingVector.resolve("default.vidx");
        if (defaultVectorStore.size() > 0) {
            List<Embedding> sorted = new ArrayList<>(defaultVectorStore.snapshot());
            sorted.sort(Comparator.comparing(Embedding::id));
            int dim = sorted.get(0).values().length;
            VectorIndexFile.IndexData data = new VectorIndexFile.IndexData(
                    defaultVectorStore.maxLevel(), dim, sorted);
            VectorIndexFile.write(defaultTvif, data);
            VectorIndexFile.write(defaultVidx, data);
        } else {
            Files.deleteIfExists(defaultTvif);
            Files.deleteIfExists(defaultVidx);
        }

        List<SnapshotManifest.VectorCollectionEntry> audit = new ArrayList<>();
        try (Stream<Path> files = Files.list(stagingVector)) {
            List<Path> tvifs = files.filter(Files::isRegularFile)
                    .filter(p -> {
                        Path fnPath = p.getFileName();
                        return fnPath != null && fnPath.toString().endsWith(".tvif");
                    })
                    .sorted(Comparator.comparing(p -> {
                        Path fnPath = p.getFileName();
                        return fnPath == null ? "" : fnPath.toString();
                    }))
                    .toList();
            for (Path tvif : tvifs) {
                Path fnPath = tvif.getFileName();
                if (fnPath == null) {
                    continue;
                }
                String fn = fnPath.toString();
                String colName = fn.substring(0, fn.length() - ".tvif".length());
                VectorIndexFile.IndexData data = VectorIndexFile.read(tvif);
                audit.add(new SnapshotManifest.VectorCollectionEntry(
                        colName, data.embeddings().size(), data.dim(), "vector/" + fn));
            }
        }
        CheckpointManager.fsyncDirectory(stagingVector);
        return List.copyOf(audit);
    }

    private static void writeReportDurable(Path reportFile, PitrRecoveryReport report) throws IOException {
        byte[] bytes = report.toJson().getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(reportFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer src = ByteBuffer.wrap(bytes);
            while (src.hasRemaining()) {
                ch.write(src);
            }
            ch.force(true);
        }
    }

    private static boolean isVector(byte[] value) {
        return value != null && TypedValueCodec.typeOf(value) == ValueType.VECTOR;
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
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

    private record PhaseAScan(
            long effectiveClearEpoch,
            int clearBarriersCrossed,
            List<Map<Long, WALManager.WALPosition>> perShardClearEnds,
            long recordsScanned,
            long maxObservedRecordTs) {
    }

    private record ReplaySummary(long segmentsReplayed, long recordsApplied) {
    }
}
