package io.tieringkv.storage.pitr;

import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.SnapshotArchiver;
import io.tieringkv.storage.archive.WalArchiveChainValidator;
import io.tieringkv.storage.archive.WalArchiveGapException;
import io.tieringkv.storage.archive.WalArchiveMetaCodec;
import io.tieringkv.storage.archive.WalArchiveSegmentMeta;
import io.tieringkv.storage.cold.ColdStorageEngine;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.snapshot.SnapshotManifest;
import io.tieringkv.storage.snapshot.SnapshotManifestCodec;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(PitrRecoveryCoordinator.class);
    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    private static final int DEFAULT_VECTOR_MAX_LEVEL = 6;

    public PitrRecoveryReport recover(PitrRecoveryRequest request) throws IOException {
        Objects.requireNonNull(request, "request");
        long startedNanos = System.nanoTime();

        Path localBaseSnapDir = request.baseSnapshotDir() == null
                ? null
                : request.baseSnapshotDir().toAbsolutePath().normalize();
        Path targetDir = request.targetDataDir().toAbsolutePath().normalize();
        long cutoffMillis = request.target().effectiveCutoffMillis();

        // Step 0: 严格隔离校验（严禁覆盖活跃目录、基线快照或非空目录）
        validateIsolatedTargetDirectory(targetDir, localBaseSnapDir, request.archiveStore(),
                request.forbiddenOverlapPaths());

        // Step 1: 基线快照定位与先验校验（支持本地快照目录或直接从 ArchiveStore 拉取异地基线）
        String archivedSnapshotIdToDownload = null;
        SnapshotManifest baseManifest;
        if (localBaseSnapDir != null) {
            SnapshotVerifier.VerificationResult snapVerify = SnapshotVerifier.verify(localBaseSnapDir);
            if (!snapVerify.valid() || snapVerify.manifest() == null) {
                throw new IOException("BASE_SNAPSHOT_INVALID: " + String.join("; ", snapVerify.errors()));
            }
            baseManifest = snapVerify.manifest();
        } else {
            archivedSnapshotIdToDownload = resolveArchivedSnapshotId(
                    request.archiveStore(), request.archivedSnapshotId(), cutoffMillis);
            SnapshotVerifier.VerificationResult remoteVerify = SnapshotArchiver.verifyArchivedSnapshotMetadata(
                    request.archiveStore(), archivedSnapshotIdToDownload);
            if (!remoteVerify.valid() || remoteVerify.manifest() == null) {
                throw new IOException("ARCHIVED_SNAPSHOT_INVALID: " + String.join("; ", remoteVerify.errors()));
            }
            baseManifest = remoteVerify.manifest();
        }

        // Step 2: 多分片 WAL 归档链严格连续性与 SHA-256 先验校验（先验失败绝不创建 targetDir）
        WalArchiveChainValidator.ValidatedArchiveChain validatedChain = WalArchiveChainValidator.validate(
                request.archiveStore(), baseManifest, cutoffMillis);

        // Step 3: 在独立暂存目录中下载基线/归档段、执行两阶段 CLEAR_ALL 屏障回放并落盘目标数据目录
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

            Path baseSnapDir = localBaseSnapDir;
            Path downloadedBaseDir = null;
            if (baseSnapDir == null) {
                downloadedBaseDir = stagingDir.resolve(".base-snapshot");
                SnapshotArchiver.downloadArchivedSnapshot(
                        request.archiveStore(), archivedSnapshotIdToDownload, downloadedBaseDir);
                baseSnapDir = downloadedBaseDir;
            }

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
                        restoreCheckpointAtClock(
                                targetMem, targetCold, defaultVectorStore, baseCp, ttlReferenceTimeMillis);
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
            deleteRecursively(downloadedBaseDir);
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

    /**
     * 只读查询当前可恢复时间窗口与可用基线快照列表（合并本地快照目录与远端归档存储，零写入）。
     */
    public PitrWindow inspectWindow(Path localSnapshotRootDir, ArchiveStore archiveStore) throws IOException {
        Map<String, SnapshotManifest> localManifests = listLocalSnapshotManifests(localSnapshotRootDir);
        Map<String, SnapshotManifest> archivedManifests = new LinkedHashMap<>();
        long latestWalTs = 0L;
        if (archiveStore != null) {
            for (SnapshotManifest m : SnapshotArchiver.listArchivedSnapshots(archiveStore)) {
                archivedManifests.put(m.snapshotId(), m);
            }
            latestWalTs = findLatestArchivedWalTimestamp(archiveStore);
        }

        Map<String, SnapshotManifest> merged = new LinkedHashMap<>(localManifests);
        for (Map.Entry<String, SnapshotManifest> entry : archivedManifests.entrySet()) {
            merged.putIfAbsent(entry.getKey(), entry.getValue());
        }

        List<PitrWindow.SnapshotSummary> summaries = new ArrayList<>(merged.size());
        long earliestTs = Long.MAX_VALUE;
        long latestSnapTs = 0L;
        for (SnapshotManifest m : merged.values()) {
            summaries.add(new PitrWindow.SnapshotSummary(
                    m.snapshotId(),
                    m.createdAtEpochMillis(),
                    m.clearEpoch(),
                    m.walShardCount(),
                    m.memTableEntries(),
                    m.coldTableCount(),
                    localManifests.containsKey(m.snapshotId()),
                    archivedManifests.containsKey(m.snapshotId())));
            if (m.createdAtEpochMillis() < earliestTs) {
                earliestTs = m.createdAtEpochMillis();
            }
            if (m.createdAtEpochMillis() > latestSnapTs) {
                latestSnapTs = m.createdAtEpochMillis();
            }
        }
        summaries.sort(Comparator.comparingLong(PitrWindow.SnapshotSummary::createdAtEpochMillis)
                .thenComparing(PitrWindow.SnapshotSummary::snapshotId));

        long effectiveEarliest = summaries.isEmpty() ? 0L : earliestTs;
        long effectiveLatest = Math.max(latestSnapTs, latestWalTs);
        boolean archiveEnabled = archiveStore != null;
        return new PitrWindow(
                true,
                archiveEnabled,
                archiveEnabled ? archiveStore.backendType() : "disabled",
                archiveEnabled ? archiveStore.locationDescription() : "",
                effectiveEarliest,
                effectiveLatest,
                PitrRecoveryReport.VECTOR_SCOPE,
                summaries);
    }

    /**
     * 严格只读 Dry-Run 预演 PITR 恢复计划（绝不写目标数据目录）。
     *
     * @param localSnapshotRootDir 本地快照根目录（纯异地恢复可传 {@code null}）
     * @param archiveStore         WAL/快照归档存储
     * @param target               恢复目标（时间点或 {@code LATEST}）
     * @param requestedSnapshotId  可选指定基线快照 ID（为空或 {@code LATEST} 时自动选择不晚于目标时刻的最近快照）
     */
    public PitrPlan plan(
            Path localSnapshotRootDir,
            ArchiveStore archiveStore,
            PitrTarget target,
            String requestedSnapshotId) throws IOException {
        Objects.requireNonNull(target, "target");
        String backend = archiveStore == null ? "disabled" : archiveStore.backendType();
        String location = archiveStore == null ? "" : archiveStore.locationDescription();
        long reportedTargetTs = target.mode() == PitrTarget.Mode.TIMESTAMP
                ? target.targetTimestampMillis()
                : System.currentTimeMillis();

        if (archiveStore == null) {
            return PitrPlan.invalid(
                    null, null, target.mode().name(), reportedTargetTs, backend, location,
                    List.of(), "WAL_ARCHIVE_DISABLED: wal.archive.enabled is false");
        }

        long cutoffMillis = target.effectiveCutoffMillis();
        Map<String, Path> localDirs = listLocalSnapshotDirs(localSnapshotRootDir);
        Map<String, SnapshotManifest> localManifests = listLocalSnapshotManifests(localSnapshotRootDir);
        Map<String, SnapshotManifest> archivedManifests = new LinkedHashMap<>();
        for (SnapshotManifest m : SnapshotArchiver.listArchivedSnapshots(archiveStore)) {
            archivedManifests.put(m.snapshotId(), m);
        }

        SelectedCandidate selected = selectCandidateSnapshot(
                localManifests, archivedManifests, requestedSnapshotId, cutoffMillis);
        if (selected == null) {
            return PitrPlan.invalid(
                    null, null, target.mode().name(), reportedTargetTs, backend, location,
                    List.of(),
                    "NO_ELIGIBLE_BASE_SNAPSHOT: no committed snapshot exists at or before target");
        }

        SnapshotManifest baseManifest = selected.manifest();
        String source = selected.local() ? "LOCAL" : "ARCHIVE";
        SnapshotVerifier.VerificationResult snapVerify = selected.local()
                ? SnapshotVerifier.verify(localDirs.get(baseManifest.snapshotId()))
                : SnapshotArchiver.verifyArchivedSnapshotMetadata(archiveStore, baseManifest.snapshotId());
        if (!snapVerify.valid()) {
            return PitrPlan.invalid(
                    baseManifest.snapshotId(), source, target.mode().name(), reportedTargetTs, backend, location,
                    List.of(), "BASE_SNAPSHOT_INVALID: " + String.join("; ", snapVerify.errors()));
        }

        WalArchiveChainValidator.ValidatedArchiveChain validatedChain;
        try {
            validatedChain = WalArchiveChainValidator.validate(archiveStore, baseManifest, cutoffMillis);
        } catch (WalArchiveGapException gapEx) {
            return PitrPlan.invalid(
                    baseManifest.snapshotId(), source, target.mode().name(), reportedTargetTs, backend, location,
                    gapEx.gaps(), gapEx.getMessage());
        } catch (IOException ex) {
            return PitrPlan.invalid(
                    baseManifest.snapshotId(), source, target.mode().name(), reportedTargetTs, backend, location,
                    List.of(), ex.getMessage());
        }

        PlanClearEstimate clearEstimate = estimateClearBarriers(
                archiveStore, validatedChain, baseManifest.clearEpoch(), cutoffMillis);
        long effectiveTargetTs = target.mode() == PitrTarget.Mode.TIMESTAMP
                ? target.targetTimestampMillis()
                : Math.max(baseManifest.createdAtEpochMillis(), clearEstimate.maxSegmentTimestampMillis());

        return new PitrPlan(
                true,
                baseManifest.snapshotId(),
                source,
                target.mode().name(),
                effectiveTargetTs,
                baseManifest.createdAtEpochMillis(),
                baseManifest.clearEpoch(),
                clearEstimate.effectiveClearEpoch(),
                clearEstimate.clearBarriersCrossed(),
                baseManifest.walShardCount(),
                validatedChain.totalSegmentsValidated(),
                validatedChain.totalBytesValidated(),
                PitrRecoveryReport.VECTOR_SCOPE,
                backend,
                location,
                List.of(),
                null);
    }

    private static String resolveArchivedSnapshotId(
            ArchiveStore store, String selector, long cutoffMillis) throws IOException {
        if (!PitrRecoveryRequest.LATEST_SNAPSHOT_SELECTOR.equalsIgnoreCase(selector)) {
            return selector;
        }
        List<SnapshotManifest> archived = SnapshotArchiver.listArchivedSnapshots(store);
        SnapshotManifest best = null;
        for (SnapshotManifest m : archived) {
            if (m.createdAtEpochMillis() <= cutoffMillis) {
                if (best == null || m.createdAtEpochMillis() >= best.createdAtEpochMillis()) {
                    best = m;
                }
            }
        }
        if (best == null) {
            throw new IOException("NO_ELIGIBLE_ARCHIVED_SNAPSHOT: no archived snapshot at or before cutoffMillis="
                    + cutoffMillis);
        }
        return best.snapshotId();
    }

    private static SelectedCandidate selectCandidateSnapshot(
            Map<String, SnapshotManifest> localManifests,
            Map<String, SnapshotManifest> archivedManifests,
            String requestedSnapshotId,
            long cutoffMillis) {
        if (requestedSnapshotId != null && !requestedSnapshotId.isBlank()
                && !PitrRecoveryRequest.LATEST_SNAPSHOT_SELECTOR.equalsIgnoreCase(requestedSnapshotId.trim())) {
            String id = requestedSnapshotId.trim();
            if (localManifests.containsKey(id)) {
                return new SelectedCandidate(localManifests.get(id), true);
            }
            if (archivedManifests.containsKey(id)) {
                return new SelectedCandidate(archivedManifests.get(id), false);
            }
            return null;
        }
        SelectedCandidate best = null;
        for (SnapshotManifest m : localManifests.values()) {
            if (m.createdAtEpochMillis() <= cutoffMillis) {
                if (best == null || isNewerCandidate(m, best.manifest())) {
                    best = new SelectedCandidate(m, true);
                }
            }
        }
        for (SnapshotManifest m : archivedManifests.values()) {
            if (m.createdAtEpochMillis() <= cutoffMillis) {
                if (best == null || isNewerCandidate(m, best.manifest())) {
                    best = new SelectedCandidate(m, false);
                }
            }
        }
        return best;
    }

    private static boolean isNewerCandidate(SnapshotManifest candidate, SnapshotManifest currentBest) {
        if (candidate.createdAtEpochMillis() != currentBest.createdAtEpochMillis()) {
            return candidate.createdAtEpochMillis() > currentBest.createdAtEpochMillis();
        }
        return candidate.snapshotId().compareTo(currentBest.snapshotId()) > 0;
    }

    private static PlanClearEstimate estimateClearBarriers(
            ArchiveStore store,
            WalArchiveChainValidator.ValidatedArchiveChain chain,
            long baseClearEpoch,
            long cutoffMillis) throws IOException {
        List<Set<Long>> perShardEpochs = new ArrayList<>(chain.shardCount());
        long maxTs = 0L;
        for (WalArchiveChainValidator.ValidatedShardChain shard : chain.shards()) {
            Set<Long> shardClears = new HashSet<>();
            for (WalArchiveSegmentMeta meta : shard.segments()) {
                if (meta.maxTimestampMillis() > maxTs) {
                    maxTs = meta.maxTimestampMillis();
                }
                if (meta.clearEpochs().isEmpty()) {
                    continue;
                }
                if (cutoffMillis == Long.MAX_VALUE || meta.maxTimestampMillis() <= cutoffMillis) {
                    shardClears.addAll(meta.clearEpochs());
                } else if (meta.minTimestampMillis() <= cutoffMillis) {
                    // 仅当段横跨目标截止时间且包含 CLEAR_ALL 时，在临时文件扫描精确屏障时间戳（用完即删，绝不触碰目标目录）
                    long skip = meta.sequence() == shard.baseSequence() ? shard.baseOffset() : 0L;
                    shardClears.addAll(scanClearEpochsBeforeCutoff(store, meta, skip, cutoffMillis));
                }
            }
            perShardEpochs.add(shardClears);
        }

        Set<Long> common = null;
        for (Set<Long> epochs : perShardEpochs) {
            if (common == null) {
                common = new HashSet<>(epochs);
            } else {
                common.retainAll(epochs);
            }
        }
        long effective = baseClearEpoch;
        int crossed = 0;
        if (common != null) {
            for (Long epoch : new TreeSet<>(common)) {
                if (epoch > baseClearEpoch) {
                    crossed++;
                    if (epoch > effective) {
                        effective = epoch;
                    }
                }
            }
        }
        return new PlanClearEstimate(effective, crossed, maxTs);
    }

    private static Set<Long> scanClearEpochsBeforeCutoff(
            ArchiveStore store, WalArchiveSegmentMeta meta, long skipOffset, long cutoffMillis) throws IOException {
        Path tmp = Files.createTempFile("tiering-pitr-plan-", ".log");
        try {
            byte[] buf = new byte[COPY_BUFFER_BYTES];
            try (InputStream in = store.openObject(meta.logObjectKey());
                 FileChannel out = FileChannel.open(tmp,
                         StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                    while (bb.hasRemaining()) {
                        out.write(bb);
                    }
                }
            }
            Set<Long> clears = new HashSet<>();
            try (WALReader reader = new WALReader(tmp, skipOffset)) {
                WALEntry entry;
                while ((entry = reader.next()) != null) {
                    if (entry.timestamp() <= cutoffMillis && entry.operation() == WALEntry.Operation.CLEAR_ALL) {
                        clears.add(entry.version());
                    }
                }
            }
            return clears;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Map<String, Path> listLocalSnapshotDirs(Path localSnapshotRootDir) throws IOException {
        Map<String, Path> result = new LinkedHashMap<>();
        if (localSnapshotRootDir == null || !Files.isDirectory(localSnapshotRootDir)) {
            return result;
        }
        try (Stream<Path> entries = Files.list(localSnapshotRootDir)) {
            entries.filter(Files::isDirectory).forEach(dir -> {
                Path fn = dir.getFileName();
                if (fn != null
                        && fn.toString().startsWith(SnapshotManifest.SNAPSHOT_PREFIX)
                        && Files.isRegularFile(dir.resolve(SnapshotManifest.MANIFEST_FILE_NAME))) {
                    result.put(fn.toString(), dir);
                }
            });
        }
        return result;
    }

    private static Map<String, SnapshotManifest> listLocalSnapshotManifests(Path localSnapshotRootDir)
            throws IOException {
        Map<String, SnapshotManifest> result = new LinkedHashMap<>();
        for (Map.Entry<String, Path> entry : listLocalSnapshotDirs(localSnapshotRootDir).entrySet()) {
            try {
                SnapshotManifest manifest = SnapshotManifestCodec.read(
                        entry.getValue().resolve(SnapshotManifest.MANIFEST_FILE_NAME));
                result.put(manifest.snapshotId(), manifest);
            } catch (IOException ignored) {
                // 跳过损坏清单，由 SNAPSHOT.VERIFY 单独报错
            }
        }
        return result;
    }

    private static long findLatestArchivedWalTimestamp(ArchiveStore archiveStore) throws IOException {
        long latestTs = 0L;
        List<String> keys = archiveStore.listKeys(WalArchiveSegmentMeta.WAL_PREFIX);
        for (String key : keys) {
            if (!key.endsWith(WalArchiveSegmentMeta.META_SUFFIX)) {
                continue;
            }
            try {
                WalArchiveSegmentMeta meta = WalArchiveMetaCodec.readFromStore(archiveStore, key);
                if (meta.maxTimestampMillis() > latestTs) {
                    latestTs = meta.maxTimestampMillis();
                }
            } catch (IOException ignored) {
            }
        }
        return latestTs;
    }

    private static void validateIsolatedTargetDirectory(
            Path targetDir,
            Path baseSnapDir,
            ArchiveStore archiveStore,
            Set<Path> extraForbidden) throws IOException {
        List<Path> forbidden = new ArrayList<>();
        if (baseSnapDir != null) {
            forbidden.add(baseSnapDir);
        }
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
                if (entry.ttlMillis() == 0L) {
                    // v6.5.1 P0-08：兼容旧 WAL 中的 ttl=0 立即过期记录，按删除回放，绝不永久复活
                    applyDeleteReplay(key, previousValue, targetMem, targetCold, defaultVectorStore);
                } else if (entry.ttlMillis() > 0L) {
                    long expireAt = entry.timestamp() > Long.MAX_VALUE - entry.ttlMillis()
                            ? Long.MAX_VALUE : entry.timestamp() + entry.ttlMillis();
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
            try {
                defaultVectorStore.put(new Embedding(keyStr, MultiModelCodec.decodeVector(newVal)));
            } catch (IllegalArgumentException e) {
                log.warn("Skipping invalid VECTOR payload during PITR recovery: key={} reason={}",
                        keyStr, e.getMessage());
            }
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
            MemTable targetMem,
            ColdStorageEngine targetCold,
            VectorIndexStore defaultVectorStore,
            CheckpointManager.Checkpoint checkpoint,
            long clockMillis) {
        for (KeyValueEntry entry : checkpoint.entries()) {
            if (entry.expireTimestamp() >= 0L) {
                long remaining = entry.expireTimestamp() - clockMillis;
                if (remaining <= 0L) {
                    // v6.5.1 P1-01：基线 Checkpoint 中的带 TTL 键在目标恢复时刻前已过期时，须同步清除冷层旧值与 Path A 向量
                    targetMem.putTombstone(entry.key());
                    if (targetCold != null && targetCold.entry(entry.key()) != null) {
                        targetCold.delete(entry.key());
                    }
                    if (defaultVectorStore != null && isVector(entry.value())) {
                        defaultVectorStore.delete(new String(entry.key(), StandardCharsets.UTF_8));
                    }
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

    private record SelectedCandidate(SnapshotManifest manifest, boolean local) {
    }

    private record PlanClearEstimate(long effectiveClearEpoch, int clearBarriersCrossed, long maxSegmentTimestampMillis) {
    }
}
