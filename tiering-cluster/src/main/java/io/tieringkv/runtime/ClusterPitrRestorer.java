package io.tieringkv.runtime;

import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * 分布式集群离线洁净 PITR 两阶段恢复执行器（Wave 7B / ADR-0387）：
 * <ol>
 *   <li><b>洁净离线门禁</b>：拒绝原地热覆盖非空数据目录（自动忽略 ext4 {@code lost+found}），
 *       仅在空目录或显式 {@code forceClean=true} 时执行洁净恢复；</li>
 *   <li><b>全链路完整性校验</b>：选择 {@code safeTs <= targetTs} 的最新合法 {@code cluster-manifest.json}，
 *       校验每个 Region {@code checkpoint.snap} 的字节数、SHA-256 与 {@code TKVS v2} 尾部摘要，
 *       以及所有参与重放的 {@code .clog}/{@code .mlog} 段的 SHA-256 与逐帧 CRC32；</li>
 *   <li><b>Pass 1 跨 Region 2PC 边界裁决</b>：完整单/多 Region 提交直接准入；部分归档跨 Region 提交优先以
 *       归档 Metadata {@code PREPARED}/{@code COMMITTED} 决策前滚补全缺失 Region，缺失权威决策则 Fail-Closed 全集群排除；</li>
 *   <li><b>Pass 2 确定性重放与比特级幂等输出</b>：按 {@code (commitTS ASC, txnId ASC)} 重放并原子写出
 *       {@code TKVS v2(safeTs = targetTs)}，相同输入多次执行产出 100% 比特级一致 SHA-256。</li>
 * </ol>
 */
public final class ClusterPitrRestorer {

    private static final Logger log = LoggerFactory.getLogger(ClusterPitrRestorer.class);
    private static final long HLC_LOGICAL_MODULO = 1_000_000L;

    public record RestoreRequest(
            String clusterId,
            long targetTs,
            Path outputDir,
            Map<String, Path> regionOutputDirs,
            boolean forceClean) {
        public RestoreRequest {
            Objects.requireNonNull(clusterId, "clusterId");
            if (targetTs <= 0L) {
                throw new IllegalArgumentException("targetTs must be > 0, got: " + targetTs);
            }
            regionOutputDirs = regionOutputDirs == null ? Map.of() : Map.copyOf(regionOutputDirs);
            if (outputDir == null && regionOutputDirs.isEmpty()) {
                throw new IllegalArgumentException("either outputDir or regionOutputDirs must be specified");
            }
        }

        public static long wallMillisToTargetTs(long wallMillis) {
            if (wallMillis <= 0L) {
                throw new IllegalArgumentException("targetTimeMs must be > 0");
            }
            return Math.multiplyExact(wallMillis, HLC_LOGICAL_MODULO) + (HLC_LOGICAL_MODULO - 1L);
        }
    }

    public record RestoredRegionResult(
            String regionId,
            Path snapshotFile,
            int entryCount,
            long sizeBytes,
            String sha256) {
    }

    public record RestoreReport(
            String clusterId,
            String baseSnapshotId,
            long baseSafeTs,
            long targetTs,
            int appliedTxns,
            int reconstructedTxns,
            int rejectedPartialTxns,
            int appliedMutations,
            List<RestoredRegionResult> regions) {
        public RestoreReport {
            regions = List.copyOf(regions);
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append("{\n");
            sb.append("  \"clusterId\": \"").append(escape(clusterId)).append("\",\n");
            sb.append("  \"baseSnapshotId\": \"").append(escape(baseSnapshotId)).append("\",\n");
            sb.append("  \"baseSafeTs\": ").append(baseSafeTs).append(",\n");
            sb.append("  \"targetTs\": ").append(targetTs).append(",\n");
            sb.append("  \"appliedTxns\": ").append(appliedTxns).append(",\n");
            sb.append("  \"reconstructedTxns\": ").append(reconstructedTxns).append(",\n");
            sb.append("  \"rejectedPartialTxns\": ").append(rejectedPartialTxns).append(",\n");
            sb.append("  \"appliedMutations\": ").append(appliedMutations).append(",\n");
            sb.append("  \"regions\": [\n");
            for (int i = 0; i < regions.size(); i++) {
                RestoredRegionResult r = regions.get(i);
                sb.append("    {\n");
                sb.append("      \"regionId\": \"").append(escape(r.regionId())).append("\",\n");
                sb.append("      \"snapshotFile\": \"").append(escape(r.snapshotFile().toString())).append("\",\n");
                sb.append("      \"entryCount\": ").append(r.entryCount()).append(",\n");
                sb.append("      \"sizeBytes\": ").append(r.sizeBytes()).append(",\n");
                sb.append("      \"sha256\": \"").append(escape(r.sha256())).append("\"\n");
                sb.append("    }").append(i + 1 < regions.size() ? ",\n" : "\n");
            }
            sb.append("  ]\n");
            sb.append("}\n");
            return sb.toString();
        }

        private static String escape(String raw) {
            return raw.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }

    private static final class TxnCandidate {
        final String txnId;
        long startTS;
        long commitTS;
        final Set<String> declaredInvolvedRegions = new TreeSet<>();
        final Map<String, List<TxnMessages.Mutation>> regionMutations = new TreeMap<>();

        TxnCandidate(String txnId, long startTS, long commitTS) {
            this.txnId = txnId;
            this.startTS = startTS;
            this.commitTS = commitTS;
        }
    }

    private record ApprovedTxn(
            String txnId,
            long commitTS,
            Map<String, List<TxnMessages.Mutation>> regionMutations) {
    }

    private final ArchiveStore store;

    public ClusterPitrRestorer(ArchiveStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /** 执行完整离线两阶段 PITR 恢复并产出各 Region 比特级一致 {@code TKVS v2} 快照。 */
    public RestoreReport restore(RestoreRequest request) throws IOException {
        Objects.requireNonNull(request, "request");

        // Step 1: 筛选 safeTs <= targetTs 的最新合法原子快照清单
        ClusterSnapshotManifest baseManifest = selectBaseManifest(request.clusterId(), request.targetTs());
        long baseSafeTs = baseManifest.safeTs();
        List<ClusterSnapshotManifest.RegionEntry> manifestRegions = baseManifest.regions();

        // 解析每个 Region 的目标落盘目录并先执行离线洁净门禁
        Map<String, Path> resolvedRegionDirs = new LinkedHashMap<>();
        for (ClusterSnapshotManifest.RegionEntry r : manifestRegions) {
            Path targetDir = resolveRegionTargetDir(request, r.regionId());
            resolvedRegionDirs.put(r.regionId(), targetDir);
        }
        verifyOrCleanTargets(resolvedRegionDirs, request.outputDir(), request.forceClean());

        // Step 2: 下载并双层校验每个 Region 基线 TKVS v2 快照
        Map<String, TreeMap<byte[], byte[]>> regionStates = new TreeMap<>();
        for (ClusterSnapshotManifest.RegionEntry r : manifestRegions) {
            TreeMap<byte[], byte[]> state = loadVerifiedBaseSnapshot(r, baseSafeTs);
            regionStates.put(r.regionId(), state);
        }

        // Step 3: 加载并校验归档 Metadata 决策段（decisions-*.mlog）
        Map<String, MetadataDecisionArchiver.DecisionRecord> metadataDecisions =
                loadVerifiedMetadataDecisions(request.clusterId(), baseSafeTs, request.targetTs());

        // Step 4: 加载并校验每个 Region 的增量提交日志段（seg-*.clog）
        Map<String, TxnCandidate> candidates = new LinkedHashMap<>();
        for (String regionId : regionStates.keySet()) {
            loadVerifiedRegionCommitLogs(request.clusterId(), regionId, baseSafeTs, request.targetTs(), candidates);
        }

        // Step 5 (Pass 1): 跨 Region 2PC 边界裁决
        List<ApprovedTxn> approved = new ArrayList<>();
        int reconstructedTxns = 0;
        int rejectedPartialTxns = 0;
        for (TxnCandidate candidate : candidates.values()) {
            Set<String> requiredRegions = new TreeSet<>(candidate.declaredInvolvedRegions);
            if (requiredRegions.isEmpty()) {
                requiredRegions.addAll(candidate.regionMutations.keySet());
            }
            if (requiredRegions.size() <= 1 || candidate.regionMutations.keySet().containsAll(requiredRegions)) {
                approved.add(new ApprovedTxn(
                        candidate.txnId, candidate.commitTS, new TreeMap<>(candidate.regionMutations)));
                continue;
            }
            // 临界部分多 Region 提交：查 Metadata 权威决策尝试前滚补全
            MetadataDecisionArchiver.DecisionRecord decision = metadataDecisions.get(candidate.txnId);
            if (decision != null
                    && (decision.state() == TxnMetaEntry.State.PREPARED
                    || decision.state() == TxnMetaEntry.State.COMMITTED)
                    && decision.commitTS() > baseSafeTs
                    && decision.commitTS() <= request.targetTs()
                    && decision.regionMutations().keySet().containsAll(requiredRegions)) {
                Map<String, List<TxnMessages.Mutation>> completed = new TreeMap<>(candidate.regionMutations);
                for (String reqRegion : requiredRegions) {
                    if (!completed.containsKey(reqRegion)) {
                        completed.put(reqRegion, decision.regionMutations().get(reqRegion));
                    }
                }
                approved.add(new ApprovedTxn(candidate.txnId, decision.commitTS(), completed));
                reconstructedTxns++;
                log.info("PITR forward-reconstructed borderline cross-region txn={} commitTS={} via metadata decision",
                        candidate.txnId, decision.commitTS());
            } else {
                // Fail-Closed：无权威决策时从全部 Region 整笔排除
                rejectedPartialTxns++;
                log.warn("PITR fail-closed excluded incomplete cross-region txn={} commitTS={} observed={} required={}",
                        candidate.txnId, candidate.commitTS,
                        candidate.regionMutations.keySet(), requiredRegions);
            }
        }

        // Step 6 (Pass 2): 按 (commitTS ASC, txnId ASC) 确定性重放
        approved.sort(Comparator.comparingLong(ApprovedTxn::commitTS).thenComparing(ApprovedTxn::txnId));
        int appliedMutations = 0;
        for (ApprovedTxn txn : approved) {
            for (Map.Entry<String, List<TxnMessages.Mutation>> entry : txn.regionMutations().entrySet()) {
                TreeMap<byte[], byte[]> state = regionStates.get(entry.getKey());
                if (state == null) {
                    continue;
                }
                for (TxnMessages.Mutation m : entry.getValue()) {
                    if (m.deleted()) {
                        state.remove(m.key());
                    } else {
                        state.put(m.key(), m.value() == null ? new byte[0] : m.value());
                    }
                    appliedMutations++;
                }
            }
        }

        // Step 7: 原子落盘各 Region 的 TKVS v2(safeTs = targetTs) 快照（比特级确定）
        List<RestoredRegionResult> restoredRegions = new ArrayList<>(regionStates.size());
        for (Map.Entry<String, TreeMap<byte[], byte[]>> entry : regionStates.entrySet()) {
            String regionId = entry.getKey();
            Path regionDir = resolvedRegionDirs.get(regionId);
            Files.createDirectories(regionDir);
            Path targetSnap = ParticipantRuntime.snapshotPath(regionDir, regionId);
            ParticipantRuntime.SnapshotWriteResult written = ParticipantRuntime.writeSnapshotV2Atomically(
                    targetSnap, regionId, request.targetTs(), entry.getValue());
            restoredRegions.add(new RestoredRegionResult(
                    regionId, targetSnap, written.entryCount(), written.sizeBytes(), written.sha256()));
        }

        RestoreReport report = new RestoreReport(
                request.clusterId(),
                baseManifest.snapshotId(),
                baseSafeTs,
                request.targetTs(),
                approved.size(),
                reconstructedTxns,
                rejectedPartialTxns,
                appliedMutations,
                restoredRegions);

        if (request.outputDir() != null) {
            Files.createDirectories(request.outputDir());
            writeFileAtomically(
                    request.outputDir().resolve("restore-receipt.json"),
                    report.toJson().getBytes(StandardCharsets.UTF_8));
        }
        return report;
    }

    private ClusterSnapshotManifest selectBaseManifest(String clusterId, long targetTs) throws IOException {
        List<ClusterSnapshotManifest> manifests = ClusterSnapshotCoordinator.listValidManifests(store, clusterId);
        ClusterSnapshotManifest chosen = null;
        for (ClusterSnapshotManifest m : manifests) {
            if (m.safeTs() <= targetTs) {
                chosen = m;
            }
        }
        if (chosen == null) {
            throw new IOException("no valid cluster snapshot manifest found for clusterId=" + clusterId
                    + " with safeTs <= targetTs=" + targetTs);
        }
        return chosen;
    }

    private static Path resolveRegionTargetDir(RestoreRequest request, String regionId) throws IOException {
        Path explicit = request.regionOutputDirs().get(regionId);
        if (explicit != null) {
            return explicit;
        }
        if (request.outputDir() != null) {
            return request.outputDir().resolve(regionId);
        }
        throw new IOException("missing target output directory mapping for region=" + regionId);
    }

    private static void verifyOrCleanTargets(Map<String, Path> regionDirs,
                                             Path outputDir,
                                             boolean forceClean) throws IOException {
        Set<Path> uniqueDirs = new LinkedHashSet<>(regionDirs.values());
        if (outputDir != null) {
            uniqueDirs.add(outputDir);
        }
        for (Path dir : uniqueDirs) {
            if (!Files.exists(dir)) {
                continue;
            }
            if (!Files.isDirectory(dir)) {
                throw new IOException("target restore path exists and is not a directory: " + dir);
            }
            if (!forceClean && hasUserEntries(dir)) {
                throw new IOException(
                        "target restore directory is not empty (offline clean-cluster restore required; "
                                + "pass --force-clean to wipe): " + dir);
            }
        }
        if (forceClean) {
            for (Path dir : uniqueDirs) {
                if (Files.isDirectory(dir)) {
                    cleanDirectoryPreservingRootAndLostFound(dir);
                }
            }
        }
    }

    private static boolean hasUserEntries(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.anyMatch(p -> !isIgnoredSystemEntry(p));
        }
    }

    private static void cleanDirectoryPreservingRootAndLostFound(Path dir) throws IOException {
        List<Path> children;
        try (Stream<Path> stream = Files.list(dir)) {
            children = stream.filter(p -> !isIgnoredSystemEntry(p)).toList();
        }
        for (Path child : children) {
            deleteRecursively(child);
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        if (Files.isDirectory(root)) {
            List<Path> paths;
            try (Stream<Path> walk = Files.walk(root)) {
                paths = walk.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        } else {
            Files.deleteIfExists(root);
        }
    }

    private static boolean isIgnoredSystemEntry(Path path) {
        Path name = path.getFileName();
        return name != null && "lost+found".equals(name.toString()) && Files.isDirectory(path);
    }

    private TreeMap<byte[], byte[]> loadVerifiedBaseSnapshot(ClusterSnapshotManifest.RegionEntry entry,
                                                             long expectedSafeTs) throws IOException {
        Path tmp = Files.createTempFile("tkv-pitr-snap-" + entry.regionId() + "-", ".snap");
        try {
            MessageDigest md = sha256();
            long copied = 0L;
            byte[] buf = new byte[8192];
            try (InputStream raw = store.openObject(entry.s3Key());
                 DigestInputStream din = new DigestInputStream(raw, md);
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                int n;
                while ((n = din.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    copied += n;
                }
            }
            if (copied != entry.sizeBytes()) {
                throw new IOException("base snapshot size mismatch for region=" + entry.regionId()
                        + ": expected=" + entry.sizeBytes() + " actual=" + copied);
            }
            String actualSha = HexFormat.of().formatHex(md.digest());
            if (!actualSha.equalsIgnoreCase(entry.sha256())) {
                throw new IOException("base snapshot sha256 mismatch for region=" + entry.regionId()
                        + ": expected=" + entry.sha256() + " actual=" + actualSha);
            }
            ParticipantRuntime.LoadedSnapshot loaded = ParticipantRuntime.readSnapshot(tmp);
            if (loaded.safeTs() != expectedSafeTs) {
                throw new IOException("base snapshot safeTs mismatch for region=" + entry.regionId()
                        + ": manifest=" + expectedSafeTs + " file=" + loaded.safeTs());
            }
            if (!entry.regionId().equals(loaded.regionId())) {
                throw new IOException("base snapshot regionId mismatch: manifest=" + entry.regionId()
                        + " file=" + loaded.regionId());
            }
            TreeMap<byte[], byte[]> state = new TreeMap<>(Arrays::compareUnsigned);
            state.putAll(loaded.entries());
            return state;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private Map<String, MetadataDecisionArchiver.DecisionRecord> loadVerifiedMetadataDecisions(
            String clusterId, long baseSafeTs, long targetTs) throws IOException {
        String prefix = ClusterArchiveConfig.metadataDecisionsPrefix(clusterId);
        List<String> keys = store.listKeys(prefix);
        List<MetadataDecisionArchiver.DecisionSegmentMeta> metas = new ArrayList<>();
        for (String key : keys) {
            if (!key.endsWith(".mlog.meta.json")) {
                continue;
            }
            String json;
            try (InputStream in = store.openObject(key)) {
                json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            metas.add(MetadataDecisionArchiver.metaFromJson(json));
        }
        metas.sort(Comparator.comparingLong(MetadataDecisionArchiver.DecisionSegmentMeta::segmentSeq));

        Map<String, MetadataDecisionArchiver.DecisionRecord> decisions = new LinkedHashMap<>();
        for (MetadataDecisionArchiver.DecisionSegmentMeta meta : metas) {
            if (meta.maxCommitTs() <= baseSafeTs || meta.minCommitTs() > targetTs) {
                continue;
            }
            byte[] data;
            try (InputStream in = store.openObject(meta.s3Key())) {
                data = in.readAllBytes();
            }
            if (data.length != meta.sizeBytes()) {
                throw new IOException("metadata decision segment size mismatch at " + meta.s3Key()
                        + ": expected=" + meta.sizeBytes() + " actual=" + data.length);
            }
            String actualSha = ClusterSnapshotManifest.sha256Hex(data);
            if (!actualSha.equalsIgnoreCase(meta.sha256())) {
                throw new IOException("metadata decision segment sha256 mismatch at " + meta.s3Key());
            }
            List<MetadataDecisionArchiver.DecisionRecord> records =
                    MetadataDecisionArchiver.readDecisions(new ByteArrayInputStream(data));
            for (MetadataDecisionArchiver.DecisionRecord rec : records) {
                MetadataDecisionArchiver.DecisionRecord existing = decisions.get(rec.txnId());
                if (existing == null || existing.state() != TxnMetaEntry.State.COMMITTED) {
                    decisions.put(rec.txnId(), rec);
                }
            }
        }
        return decisions;
    }

    private void loadVerifiedRegionCommitLogs(String clusterId,
                                              String regionId,
                                              long baseSafeTs,
                                              long targetTs,
                                              Map<String, TxnCandidate> candidates) throws IOException {
        String prefix = ClusterArchiveConfig.regionWalPrefix(clusterId, regionId);
        List<String> keys = store.listKeys(prefix);
        List<RegionCommitLogArchiver.SegmentMeta> metas = new ArrayList<>();
        for (String key : keys) {
            if (!key.endsWith(".clog.meta.json")) {
                continue;
            }
            String json;
            try (InputStream in = store.openObject(key)) {
                json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            metas.add(RegionCommitLogArchiver.segmentMetaFromJson(json));
        }
        metas.sort(Comparator.comparingLong(RegionCommitLogArchiver.SegmentMeta::segmentSeq));

        for (RegionCommitLogArchiver.SegmentMeta meta : metas) {
            if (meta.maxCommitTs() <= baseSafeTs || meta.minCommitTs() > targetTs) {
                continue;
            }
            byte[] data;
            try (InputStream in = store.openObject(meta.s3Key())) {
                data = in.readAllBytes();
            }
            if (data.length != meta.sizeBytes()) {
                throw new IOException("commit log segment size mismatch at " + meta.s3Key()
                        + ": expected=" + meta.sizeBytes() + " actual=" + data.length);
            }
            String actualSha = ClusterSnapshotManifest.sha256Hex(data);
            if (!actualSha.equalsIgnoreCase(meta.sha256())) {
                throw new IOException("commit log segment sha256 mismatch at " + meta.s3Key());
            }
            List<RegionCommitLog.CommitRecord> records =
                    RegionCommitLog.readSegment(new ByteArrayInputStream(data));
            for (RegionCommitLog.CommitRecord r : records) {
                if (r.commitTS() <= baseSafeTs || r.commitTS() > targetTs) {
                    continue;
                }
                TxnCandidate candidate = candidates.computeIfAbsent(
                        r.txnId(), id -> new TxnCandidate(id, r.startTS(), r.commitTS()));
                if (candidate.commitTS != r.commitTS()) {
                    throw new IOException("inconsistent commitTS across regions for txn=" + r.txnId()
                            + ": " + candidate.commitTS + " vs " + r.commitTS());
                }
                candidate.declaredInvolvedRegions.addAll(r.involvedRegions());
                candidate.regionMutations.put(regionId, r.mutations());
            }
        }
    }

    private static void writeFileAtomically(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
