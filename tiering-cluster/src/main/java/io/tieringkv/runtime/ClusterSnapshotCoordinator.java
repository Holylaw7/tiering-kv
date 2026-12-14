package io.tieringkv.runtime;

import io.tieringkv.runtime.CoordinatorRuntime.RuntimeCoordinator;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.transaction.router.DistributedTxnRouter;
import io.tieringkv.transaction.router.RegionTxnClient;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 分布式集群一致快照两阶段协调器（Wave 7A / ADR-0386）：
 * <ol>
 *   <li>Phase 0：从 Metadata 权威 TSO 按需申请全局唯一 {@code safeTs}（严格 {@code batch=1}）；</li>
 *   <li>Phase 1：并行向全部 Region 扇出 {@code TXN_CHECKPOINT(snapshotId, safeTs, archiveToS3)}，
 *       各 Participant 等待 {@code startTS <= safeTs} 锁排空后执行 MVCC 一致扫描并落盘/流式上传；
 *       任一 Region 失败或超时立即中止且绝不写入清单；</li>
 *   <li>Phase 2（启用归档时）：逐 Region 核验对象存在与 {@code region-meta.json} 摘要一致，
 *       最后以 Put-Once 原子写入 {@code cluster-manifest.json} 作为全局唯一提交哨兵。</li>
 * </ol>
 */
public final class ClusterSnapshotCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ClusterSnapshotCoordinator.class);
    private static final long DEFAULT_LOCK_WAIT_MILLIS = 5_000L;
    private static final long DEFAULT_RPC_TIMEOUT_SECONDS = 30L;
    private static final AtomicLong SNAPSHOT_SEQ = new AtomicLong();

    private final RuntimeCoordinator coordinator;

    public ClusterSnapshotCoordinator(RuntimeCoordinator coordinator) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    public ClusterSnapshotManifest executeConsistentSnapshot() throws IOException {
        String snapshotId = "snap-" + System.currentTimeMillis() + "-" + SNAPSHOT_SEQ.incrementAndGet();
        return executeConsistentSnapshot(snapshotId, DEFAULT_LOCK_WAIT_MILLIS);
    }

    public ClusterSnapshotManifest executeConsistentSnapshot(String snapshotId,
                                                             long lockWaitTimeoutMillis) throws IOException {
        if (snapshotId == null || snapshotId.isBlank()) {
            throw new IllegalArgumentException("snapshotId must not be blank");
        }
        List<RegionTxnClient> regions = coordinator.regions();
        if (regions.isEmpty()) {
            throw new IOException("cannot execute cluster snapshot with 0 regions");
        }
        ArchiveStore archiveStore = coordinator.archiveStore();
        ClusterArchiveConfig archiveConfig = coordinator.archiveConfig();
        boolean archiveEnabled = archiveStore != null && archiveConfig != null && archiveConfig.enabled();
        String clusterId = archiveConfig == null ? "default" : archiveConfig.clusterId();

        // Phase 0: 申请全局单调 safeTs（严格 batch=1 来自 Metadata TSO）
        long safeTs = coordinator.oracle().nextTimestamp();

        // Phase 1: 并行扇出 Safe-TS 快照至全部 Region
        TxnMessages.CheckpointRequest req = new TxnMessages.CheckpointRequest(
                snapshotId, safeTs, lockWaitTimeoutMillis, archiveEnabled);
        long rpcTimeoutSec = Math.max(DEFAULT_RPC_TIMEOUT_SECONDS, (lockWaitTimeoutMillis / 1000L) + 15L);
        List<CompletableFuture<TxnMessages.Response>> futures = new ArrayList<>(regions.size());
        for (RegionTxnClient region : regions) {
            futures.add(region.checkpoint(req).orTimeout(rpcTimeoutSec, TimeUnit.SECONDS));
        }

        List<ClusterSnapshotManifest.RegionEntry> regionEntries = new ArrayList<>(regions.size());
        for (int i = 0; i < regions.size(); i++) {
            String regionId = regions.get(i).regionId();
            TxnMessages.Response response;
            try {
                response = futures.get(i).join();
            } catch (RuntimeException ex) {
                throw new IOException("region " + regionId + " safe-ts checkpoint RPC failed: "
                        + ex.getMessage(), ex);
            }
            if (response == null || !response.succeeded()) {
                String msg = response == null ? "null response" : response.message();
                DistributedTxnRouter.ExpiredLockHint hint =
                        DistributedTxnRouter.parseExpiredLockHint(msg);
                if (hint != null) {
                    try {
                        coordinator.router().resolveExpiredLock(hint.txnId(), hint.startTS());
                    } catch (RuntimeException ignored) {
                        // 尽力释放过期孤儿锁，当前快照仍 Fail-Closed 报错由上层重试
                    }
                }
                throw new IOException("region " + regionId + " safe-ts checkpoint failed: " + msg);
            }
            TxnMessages.CheckpointReceipt receipt =
                    TxnRpcCodec.decodeCheckpointReceiptMessage(response.message());
            if (receipt.safeTs() != safeTs) {
                throw new IOException("region " + regionId + " returned mismatched safeTs: expected="
                        + safeTs + " actual=" + receipt.safeTs());
            }
            if (receipt.sha256() == null || receipt.sha256().isBlank()) {
                throw new IOException("region " + regionId + " returned empty snapshot sha256");
            }
            String s3Key = archiveEnabled
                    ? ClusterArchiveConfig.snapshotRegionKey(clusterId, snapshotId, regionId)
                    : receipt.archiveKey();
            if (archiveEnabled) {
                if (!s3Key.equals(receipt.archiveKey())) {
                    throw new IOException("region " + regionId + " archiveKey mismatch: expected="
                            + s3Key + " actual=" + receipt.archiveKey());
                }
                verifyArchivedRegionObject(archiveStore, clusterId, snapshotId, regionId, receipt);
            }
            regionEntries.add(new ClusterSnapshotManifest.RegionEntry(
                    regionId,
                    s3Key,
                    receipt.sha256(),
                    receipt.sizeBytes(),
                    receipt.entryCount(),
                    receipt.commitLogWatermarkSeq()));
        }

        // Phase 2: 全部 Region 成功且归档校验通过后，最后 Put-Once 原子写入 cluster-manifest.json
        ClusterSnapshotManifest manifest = ClusterSnapshotManifest.create(
                clusterId, snapshotId, safeTs, regionEntries);
        if (archiveEnabled) {
            byte[] manifestBytes = manifest.toJson().getBytes(StandardCharsets.UTF_8);
            String manifestKey = ClusterArchiveConfig.snapshotManifestKey(clusterId, snapshotId);
            archiveStore.putObject(
                    manifestKey,
                    new ByteArrayInputStream(manifestBytes),
                    manifestBytes.length,
                    ClusterSnapshotManifest.sha256Hex(manifestBytes));
            log.info("Cluster consistent snapshot committed to {} (snapshotId={}, safeTs={}, regions={})",
                    archiveStore.backendType(), snapshotId, safeTs, regionEntries.size());
        }
        return manifest;
    }

    private static void verifyArchivedRegionObject(ArchiveStore store,
                                                   String clusterId,
                                                   String snapshotId,
                                                   String regionId,
                                                   TxnMessages.CheckpointReceipt receipt) throws IOException {
        String snapKey = ClusterArchiveConfig.snapshotRegionKey(clusterId, snapshotId, regionId);
        if (!store.exists(snapKey)) {
            throw new IOException("archived snapshot object missing in store: " + snapKey);
        }
        String metaKey = ClusterArchiveConfig.snapshotRegionMetaKey(clusterId, snapshotId, regionId);
        if (!store.exists(metaKey)) {
            throw new IOException("archived region-meta.json missing in store: " + metaKey);
        }
        String metaJson;
        try (InputStream in = store.openObject(metaKey)) {
            metaJson = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        ClusterSnapshotManifest.RegionEntry meta = ClusterSnapshotManifest.regionMetaFromJson(metaJson);
        if (!receipt.sha256().equalsIgnoreCase(meta.sha256())
                || receipt.sizeBytes() != meta.sizeBytes()
                || receipt.entryCount() != meta.entryCount()) {
            throw new IOException("archived region-meta.json digest/size mismatch for region=" + regionId);
        }
    }

    /**
     * 列举归档中所有已原子提交且通过 {@code manifestSha256} 校验的合法集群快照（按 {@code safeTs} 升序）。
     * 缺少 {@code cluster-manifest.json} 的中途失败残余目录或被篡改的清单严格不可见（防脏读）。
     */
    public static List<ClusterSnapshotManifest> listValidManifests(ArchiveStore store,
                                                                   String clusterId) throws IOException {
        Objects.requireNonNull(store, "store");
        List<String> keys = store.listKeys(ClusterArchiveConfig.snapshotsPrefix(clusterId));
        List<ClusterSnapshotManifest> manifests = new ArrayList<>();
        for (String key : keys) {
            if (!key.endsWith("/cluster-manifest.json")) {
                continue;
            }
            try (InputStream in = store.openObject(key)) {
                String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                manifests.add(ClusterSnapshotManifest.fromJson(json));
            } catch (RuntimeException | IOException corrupted) {
                log.warn("Ignoring invalid or corrupted cluster manifest at {}: {}",
                        key, corrupted.getMessage());
            }
        }
        manifests.sort(Comparator.comparingLong(ClusterSnapshotManifest::safeTs)
                .thenComparing(ClusterSnapshotManifest::snapshotId));
        return manifests;
    }
}
