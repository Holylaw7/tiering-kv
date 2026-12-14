package io.tieringkv.runtime;

import io.tieringkv.cluster.rpc.MultiRaftEndpoint;
import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.cluster.sharding.HashSlotRouter;
import io.tieringkv.mvcc.TimestampOracle;
import io.tieringkv.mvcc.TransactionMetricsRegistry;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.transaction.lifecycle.TransactionLifecycleManager;
import io.tieringkv.transaction.lifecycle.TxnTimeoutScheduler;
import io.tieringkv.transaction.metadata.TransactionMetadataService;
import io.tieringkv.transaction.metadata.TxnMetaCodec;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.router.AsyncTxnFinalizer;
import io.tieringkv.transaction.router.DistributedTxnRouter;
import io.tieringkv.transaction.router.RegionTxnClient;
import io.tieringkv.transaction.router.RpcTxnTransport;
import io.tieringkv.transaction.router.TxnParticipantClient;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcCodec;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 协调器运行时（ADR-0093）：Router + 远程 participant + 远程 metadata。 */
public final class CoordinatorRuntime {

    private static final Logger log = LoggerFactory.getLogger(CoordinatorRuntime.class);

    private CoordinatorRuntime() {
    }

    public static void start(Map<String, String> options) throws Exception {
        RuntimeCoordinator coordinator = RuntimeCoordinator.start(options);
        log.info("CoordinatorRuntime {} ready on {} regions={}",
                coordinator.nodeId(), coordinator.endpoint().boundPort(),
                coordinator.regions().size());
        new CountDownLatch(1).await();
    }

    /** Region 拓扑元数据（供 Gateway INFO # Cluster 与控制面拓扑观测）。 */
    public record RegionEndpoint(String regionId, String host, int port, int index) {
    }

    /** 共享构建：gateway 与 coordinator 复用。 */
    public static final class RuntimeCoordinator {
        private final String nodeId;
        private final MultiRaftEndpoint endpoint;
        private final List<RegionTxnClient> regions;
        private final List<RegionEndpoint> regionEndpoints;
        private final TimestampOracle oracle;
        private final DistributedTxnRouter router;
        private final TransactionMetadataService metadata;
        private final TransactionMetricsRegistry metrics;
        private final TxnTimeoutScheduler scheduler;
        private final ClusterArchiveConfig archiveConfig;
        private final ArchiveStore archiveStore;
        private final String metadataPeer;
        private final AtomicLong lastTsoAllocated;
        private final boolean onePhaseCommitEnabled;
        private final DistributedTxnRouter.Txn2PcOptions twoPcOptions;
        private final AsyncTxnFinalizer asyncFinalizer;

        private RuntimeCoordinator(String nodeId, MultiRaftEndpoint endpoint,
                                   List<RegionTxnClient> regions,
                                   List<RegionEndpoint> regionEndpoints,
                                   TimestampOracle oracle,
                                   DistributedTxnRouter router,
                                   TransactionMetadataService metadata,
                                   TransactionMetricsRegistry metrics,
                                   TxnTimeoutScheduler scheduler,
                                   ClusterArchiveConfig archiveConfig,
                                   ArchiveStore archiveStore,
                                   String metadataPeer,
                                   AtomicLong lastTsoAllocated,
                                   boolean onePhaseCommitEnabled,
                                   DistributedTxnRouter.Txn2PcOptions twoPcOptions,
                                   AsyncTxnFinalizer asyncFinalizer) {
            this.nodeId = nodeId;
            this.endpoint = endpoint;
            this.regions = regions;
            this.regionEndpoints = List.copyOf(regionEndpoints);
            this.oracle = oracle;
            this.router = router;
            this.metadata = metadata;
            this.metrics = metrics;
            this.scheduler = scheduler;
            this.archiveConfig = archiveConfig;
            this.archiveStore = archiveStore;
            this.metadataPeer = metadataPeer;
            this.lastTsoAllocated = lastTsoAllocated;
            this.onePhaseCommitEnabled = onePhaseCommitEnabled;
            this.twoPcOptions = twoPcOptions;
            this.asyncFinalizer = asyncFinalizer;
        }

        public static RuntimeCoordinator start(Map<String, String> options)
                throws Exception {
            String nodeId = TxnRuntimeMain.require(options, "node-id");
            int rpcPort = TxnRuntimeMain.port(options, "rpc-port", 7200);
            String metadataNode = TxnRuntimeMain.require(options,
                    "metadata-node");
            int metadataPort = TxnRuntimeMain.port(options,
                    "metadata-port", 7300);
            String tsoNode = options.getOrDefault("tso-node", metadataNode);
            if (tsoNode == null || tsoNode.isBlank()) {
                tsoNode = metadataNode;
            }
            int tsoPort = TxnRuntimeMain.port(options, "tso-port", metadataPort);
            String regionsSpec = TxnRuntimeMain.require(options, "regions");
            ClusterArchiveConfig archiveConfig = ClusterArchiveConfig.fromOptionsAndEnv(options);
            ArchiveStore archiveStore = archiveConfig.openStore();
            try {
                // ADR-0343 + ADR-0386：地址表包含 metadata、tso 与全部 region host
                Map<String, InetSocketAddress> addresses = buildRpcAddresses(
                        nodeId, rpcPort, metadataNode, metadataPort, regionsSpec);
                String tsoPeer = metadataPeerKey(tsoNode, tsoPort);
                InetSocketAddress tsoAddr = InetSocketAddress.createUnresolved(tsoNode, tsoPort);
                addresses.putIfAbsent(tsoNode, tsoAddr);
                addresses.putIfAbsent(tsoPeer, tsoAddr);

                MultiRaftEndpoint endpoint = new MultiRaftEndpoint(nodeId, rpcPort, addresses);
                endpoint.start();
                RpcTxnTransport transport = new RpcTxnTransport(endpoint);
                // Wave 7A（ADR-0386）+ Wave 10B（ADR-0395）：全局单调远端 TSO（在途并发合批、零本地预取）
                AtomicLong lastTso = new AtomicLong();
                InFlightTsoBatcher tsoBatcher = new InFlightTsoBatcher(endpoint, tsoPeer, lastTso);
                TimestampOracle oracle = TimestampOracle.remote(tsoBatcher::nextTimestamp);
                boolean onePhaseEnabled = resolveOnePhaseCommitEnabled(
                        options, System::getenv, System::getProperty);
                boolean presumedAbortEnabled = resolvePresumedAbortEnabled(
                        options, System::getProperty, System::getenv);
                boolean asyncFinalizeEnabled = resolveAsyncFinalizeEnabled(
                        options, System::getProperty, System::getenv);
                DistributedTxnRouter.Txn2PcOptions twoPcOptions =
                        new DistributedTxnRouter.Txn2PcOptions(
                                presumedAbortEnabled, asyncFinalizeEnabled);
                TransactionMetricsRegistry metrics =
                        new TransactionMetricsRegistry();
                // 远程元数据：TXN_METADATA / TXN_METADATA_COMMIT_BATCH / TXN_METADATA_QUERY / 融合 DECIDE_COMMIT
                String metadataPeer = metadataPeerKey(metadataNode, metadataPort);
                Function<byte[], CompletableFuture<Long>> fusedDecideCommitSender =
                        tsoPeer.equals(metadataPeer)
                                ? payload -> endpoint.callTxn(metadataPeer,
                                        "meta", RpcMessageType.TXN_METADATA_DECIDE_COMMIT, payload)
                                        .thenApply(frame -> decodeFusedDecideCommit(frame, lastTso))
                                : null;
                TransactionMetadataService metadata =
                        new TransactionMetadataService(
                                payload -> endpoint.callTxn(metadataPeer,
                                        "meta", RpcMessageType.TXN_METADATA,
                                        payload)
                                        .thenApply(CoordinatorRuntime::decodeMetadataDecision),
                                null,
                                batch -> endpoint.callTxn(metadataPeer,
                                        "meta", RpcMessageType.TXN_METADATA_COMMIT_BATCH,
                                        TxnMetaCodec.encodeCommitBatch(batch))
                                        .thenAccept(CoordinatorRuntime::decodeMetadataDecision),
                                (txnId, abortIfUnknown) -> endpoint.callTxn(metadataPeer,
                                        "meta", RpcMessageType.TXN_METADATA_QUERY,
                                        TxnMetaCodec.encodeQueryRequest(txnId, abortIfUnknown))
                                        .thenApply(CoordinatorRuntime::decodeMetadataQuery),
                                fusedDecideCommitSender);
                String[] specs = regionsSpec.split(",");
                int regionCount = specs.length;
                List<RegionTxnClient> regions = new ArrayList<>(regionCount);
                List<RegionEndpoint> regionEndpoints = new ArrayList<>(regionCount);
                for (int i = 0; i < regionCount; i++) {
                    String spec = specs[i];
                    String[] parts = spec.split("@");
                    String regionId = parts[0];
                    String[] hostPort = parts[1].split(":");
                    int regionIndex = i;
                    int regionPort = Integer.parseInt(hostPort[1]);
                    String peerKey = regionPeerKey(regionId, hostPort[0], regionPort);
                    RegionTxnClient region = new RegionTxnClient(regionId,
                            new TxnParticipantClient(peerKey, regionId, transport),
                            key -> HashSlotRouter.slot(key.key()) % regionCount == regionIndex);
                    regions.add(region);
                    regionEndpoints.add(new RegionEndpoint(regionId, hostPort[0], regionPort, regionIndex));
                }
                metrics.recordRegionCount(regions.size());
                // ADR-0394：CoordinatorRuntime 生命周期采用纯内存管理，避免每笔事务在 REGISTER/PREPARE/COMMIT
                // 之外额外触发 2 次同步 TXN_METADATA fsync（事务决策已完整持久化于 TransactionMetadataService）。
                TransactionLifecycleManager lifecycle =
                        new TransactionLifecycleManager();
                AsyncTxnFinalizer asyncFinalizer = asyncFinalizeEnabled
                        ? new AsyncTxnFinalizer(metadata::commitBatch) : null;
                DistributedTxnRouter router = new DistributedTxnRouter(oracle,
                        key -> regions.get(HashSlotRouter.slot(key.key()) % regions.size()),
                        regions, metadata, metrics,
                        lifecycle, 60_000, 300_000, onePhaseEnabled,
                        twoPcOptions, asyncFinalizer);
                TxnTimeoutScheduler scheduler = new TxnTimeoutScheduler(
                        lifecycle, router, metrics);
                scheduler.start(1_000);
                return new RuntimeCoordinator(nodeId, endpoint, regions, regionEndpoints,
                        oracle, router, metadata, metrics, scheduler, archiveConfig, archiveStore,
                        metadataPeer, lastTso, onePhaseEnabled, twoPcOptions, asyncFinalizer);
            } catch (Exception ex) {
                if (archiveStore != null) {
                    try {
                        archiveStore.close();
                    } catch (IOException ignored) {
                        // 启动失败路径尽力关闭归档客户端
                    }
                }
                throw ex;
            }
        }

        public String nodeId() {
            return nodeId;
        }

        public MultiRaftEndpoint endpoint() {
            return endpoint;
        }

        public List<RegionTxnClient> regions() {
            return regions;
        }

        public List<RegionEndpoint> regionEndpoints() {
            return regionEndpoints;
        }

        /** 按 CRC16 HashSlot 定位键归属的 Region 客户端。 */
        public RegionTxnClient regionFor(byte[] key) {
            return regions.get(HashSlotRouter.slot(key) % regions.size());
        }

        public TimestampOracle oracle() {
            return oracle;
        }

        public ClusterArchiveConfig archiveConfig() {
            return archiveConfig;
        }

        public ArchiveStore archiveStore() {
            return archiveStore;
        }

        public long lastTsoAllocated() {
            return lastTsoAllocated.get();
        }

        /** 单 Region 1PC 一键回退开关状态（Wave 10B / ADR-0395，默认 true）。 */
        public boolean onePhaseCommitEnabled() {
            return onePhaseCommitEnabled;
        }

        /** 跨 Region 2PC 优化配置（Wave 10E / ADR-0398：Presumed Abort + Async Finalize）。 */
        public DistributedTxnRouter.Txn2PcOptions twoPcOptions() {
            return twoPcOptions;
        }

        /** 异步批量 Finalize 执行器（未启用时为 null）。 */
        public AsyncTxnFinalizer asyncFinalizer() {
            return asyncFinalizer;
        }

        /**
         * 并行刷新 Metadata 决策归档与全部 Region 的增量 Commit Log 归档（Wave 7B / ADR-0387）。
         * 任一节点返回错误均 Fail-Closed 抛出 {@link IOException}。
         */
        public String flushPitrArchives() throws IOException {
            CompletableFuture<RpcFrame> metaFuture = endpoint.callTxn(
                            metadataPeer, "meta", RpcMessageType.TXN_PITR_FLUSH, new byte[0])
                    .orTimeout(30, TimeUnit.SECONDS);
            List<CompletableFuture<TxnMessages.Response>> regionFutures = new ArrayList<>(regions.size());
            for (RegionTxnClient region : regions) {
                regionFutures.add(region.pitrFlush().orTimeout(30, TimeUnit.SECONDS));
            }

            int metaArchived = 0;
            try {
                RpcFrame metaFrame = metaFuture.join();
                if (metaFrame.type() == RpcMessageType.ERROR) {
                    throw new IOException("metadata pitr flush error: "
                            + new String(metaFrame.payload(), StandardCharsets.UTF_8));
                }
                TxnMessages.Response metaResp = TxnRpcCodec.decodeResponse(metaFrame.payload());
                if (!metaResp.succeeded()) {
                    throw new IOException("metadata pitr flush failed: " + metaResp.message());
                }
                metaArchived = parseArchivedCount(metaResp.message());
            } catch (RuntimeException ex) {
                throw new IOException("metadata pitr flush RPC failed: " + ex.getMessage(), ex);
            }

            int regionsArchived = 0;
            for (int i = 0; i < regions.size(); i++) {
                String regionId = regions.get(i).regionId();
                TxnMessages.Response resp;
                try {
                    resp = regionFutures.get(i).join();
                } catch (RuntimeException ex) {
                    throw new IOException("region " + regionId + " pitr flush RPC failed: "
                            + ex.getMessage(), ex);
                }
                if (resp == null || !resp.succeeded()) {
                    throw new IOException("region " + regionId + " pitr flush failed: "
                            + (resp == null ? "null" : resp.message()));
                }
                regionsArchived += parseArchivedCount(resp.message());
            }
            return "OK metadata_archived=" + metaArchived
                    + " regions=" + regions.size()
                    + " regions_archived=" + regionsArchived;
        }

        private static int parseArchivedCount(String msg) {
            if (msg == null || msg.isBlank()) {
                return 0;
            }
            for (String line : msg.split("\\R")) {
                if (line.startsWith("archived=")) {
                    try {
                        return Integer.parseInt(line.substring("archived=".length()).trim());
                    } catch (NumberFormatException ignored) {
                        return 0;
                    }
                }
            }
            return 0;
        }

        public DistributedTxnRouter router() {
            return router;
        }

        public TransactionMetadataService metadata() {
            return metadata;
        }

        public TransactionMetricsRegistry metrics() {
            return metrics;
        }

        public void close() throws Exception {
            scheduler.close();
            if (asyncFinalizer != null) {
                asyncFinalizer.close();
            }
            metadata.close();
            endpoint.close();
            if (archiveStore != null) {
                archiveStore.close();
            }
        }
    }

    /**
     * 构建 RPC 地址表（ADR-0343）：自身监听地址 + metadata +
     * 每个 region 的 participant host（createUnresolved，连接时
     * 由 Docker DNS 解析，避免启动期 DNS 未就绪即失败）。
     */
    static Map<String, InetSocketAddress> buildRpcAddresses(
            String nodeId, int rpcPort, String metadataNode,
            int metadataPort, String regionsSpec) {
        Map<String, InetSocketAddress> addresses = new HashMap<>();
        addresses.put(nodeId, new InetSocketAddress("0.0.0.0", rpcPort));
        InetSocketAddress metaAddr = InetSocketAddress.createUnresolved(
                metadataNode, metadataPort);
        addresses.put(metadataNode, metaAddr);
        addresses.put(metadataPeerKey(metadataNode, metadataPort), metaAddr);
        for (String spec : regionsSpec.split(",")) {
            String[] parts = spec.split("@");
            if (parts.length != 2) {
                throw new IllegalArgumentException(
                        "invalid region spec: " + spec);
            }
            String[] hostPort = parts[1].split(":");
            if (hostPort.length != 2) {
                throw new IllegalArgumentException(
                        "invalid region endpoint: " + parts[1]);
            }
            int regionPort = Integer.parseInt(hostPort[1]);
            InetSocketAddress regionAddr = InetSocketAddress.createUnresolved(
                    hostPort[0], regionPort);
            addresses.put(hostPort[0], regionAddr);
            addresses.put(regionPeerKey(parts[0], hostPort[0], regionPort), regionAddr);
        }
        return addresses;
    }

    static String metadataPeerKey(String metadataNode, int metadataPort) {
        return "meta@" + metadataNode + ":" + metadataPort;
    }

    static String regionPeerKey(String regionId, String host, int port) {
        return regionId + "@" + host + ":" + port;
    }

    /**
     * 元数据提案响应校验（ADR-0350 容器级演练发现）：RPC ERROR 帧
     * 必须失败而非视为成功，否则磁盘满/元数据故障下事务静默提交。
     */
    static long decodeMetadataDecision(RpcFrame frame) {
        if (frame.type() == RpcMessageType.ERROR) {
            String message = new String(frame.payload(),
                    StandardCharsets.UTF_8);
            throw new CompletionException(new IOException(
                    "metadata proposal failed: " + message));
        }
        return 1L;
    }

    static TxnMetaEntry decodeMetadataQuery(RpcFrame frame) {
        if (frame.type() == RpcMessageType.ERROR) {
            String message = new String(frame.payload(), StandardCharsets.UTF_8);
            throw new CompletionException(new IOException(
                    "metadata query failed: " + message));
        }
        return TxnMetaCodec.decodeQueryResponse(frame.payload());
    }

    static long decodeFusedDecideCommit(RpcFrame frame, AtomicLong lastTso) {
        if (frame.type() == RpcMessageType.ERROR) {
            String message = new String(frame.payload(), StandardCharsets.UTF_8);
            throw new CompletionException(new IOException(
                    "metadata decideCommit failed: " + message));
        }
        if (frame.type() != RpcMessageType.TXN_METADATA_DECIDE_COMMIT_RESPONSE) {
            throw new CompletionException(new IOException(
                    "unexpected decideCommit response type: " + frame.type()));
        }
        long commitTS = TxnMetaCodec.decodeDecideCommitResponse(frame.payload());
        if (lastTso != null) {
            lastTso.accumulateAndGet(commitTS, Math::max);
        }
        return commitTS;
    }

    /**
     * 解析跨 Region 2PC Presumed Abort 开关（Wave 10E / ADR-0398）：
     * 严格优先级 {@code CLI > JVM -D > ENV > 默认(true)}，非法布尔值 Fail-Closed 抛 {@link IllegalArgumentException}。
     */
    static boolean resolvePresumedAbortEnabled(Map<String, String> options,
                                               Function<String, String> propLookup,
                                               Function<String, String> envLookup) {
        return resolveStrictBooleanOption(
                options, "presumed-abort", "tiering.txn.presumed-abort",
                propLookup, "tiering.txn.presumed-abort",
                envLookup, "TIERING_TXN_PRESUMED_ABORT",
                true);
    }

    /**
     * 解析跨 Region 2PC 异步批量 Finalize 开关（Wave 10E / ADR-0398）：
     * 严格优先级 {@code CLI > JVM -D > ENV > 默认(true)}，非法布尔值 Fail-Closed 抛 {@link IllegalArgumentException}。
     */
    static boolean resolveAsyncFinalizeEnabled(Map<String, String> options,
                                               Function<String, String> propLookup,
                                               Function<String, String> envLookup) {
        return resolveStrictBooleanOption(
                options, "async-finalize", "tiering.txn.async-finalize",
                propLookup, "tiering.txn.async-finalize",
                envLookup, "TIERING_TXN_ASYNC_FINALIZE",
                true);
    }

    private static boolean resolveStrictBooleanOption(Map<String, String> options,
                                                      String cliKey,
                                                      String cliAltKey,
                                                      Function<String, String> propLookup,
                                                      String sysPropKey,
                                                      Function<String, String> envLookup,
                                                      String envKey,
                                                      boolean defaultValue) {
        String raw = options == null ? null : options.get(cliKey);
        if (raw == null || raw.isBlank()) {
            raw = options == null ? null : options.get(cliAltKey);
        }
        if ((raw == null || raw.isBlank()) && propLookup != null) {
            raw = propLookup.apply(sysPropKey);
        }
        if ((raw == null || raw.isBlank()) && envLookup != null) {
            raw = envLookup.apply(envKey);
        }
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String norm = raw.trim();
        if ("true".equalsIgnoreCase(norm)) {
            return true;
        }
        if ("false".equalsIgnoreCase(norm)) {
            return false;
        }
        throw new IllegalArgumentException(
                "invalid boolean value for " + cliKey + ": '" + raw + "' (expected true or false)");
    }

    /**
     * 解析单 Region 1PC 开关（ADR-0395）：
     * 优先级 CLI {@code --one-phase-commit} / {@code --tiering.txn.one-phase-commit}
     * → 环境变量 {@code TIERING_TXN_ONE_PHASE_COMMIT}
     * → 系统属性 {@code tiering.txn.one-phase-commit}，缺省 {@code true}。
     */
    static boolean resolveOnePhaseCommitEnabled(Map<String, String> options,
                                                Function<String, String> envLookup,
                                                Function<String, String> propLookup) {
        String raw = options == null ? null : options.get("one-phase-commit");
        if (raw == null || raw.isBlank()) {
            raw = options == null ? null : options.get("tiering.txn.one-phase-commit");
        }
        if ((raw == null || raw.isBlank()) && envLookup != null) {
            raw = envLookup.apply("TIERING_TXN_ONE_PHASE_COMMIT");
        }
        if ((raw == null || raw.isBlank()) && propLookup != null) {
            raw = propLookup.apply("tiering.txn.one-phase-commit");
        }
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return !"false".equalsIgnoreCase(raw.trim());
    }

    /**
     * Gateway 侧在途 TSO 合批器（Wave 10B / ADR-0395，对标 TiKV PD Batch TSO）：
     * 仅合并同一时刻已到达的并发等待者为单次 {@code TXN_TSO_BATCH(K)} RPC，
     * 绝不在本地缓存/预取未分配时间戳，100% 遵守 {@code ADR-0386} 外部一致性，
     * 且全程使用 {@link ReentrantLock} + {@link CompletableFuture} 避免虚拟线程 carrier pinning。
     */
    static final class InFlightTsoBatcher {
        private static final int MAX_BATCH_SIZE = 256;

        private final MultiRaftEndpoint endpoint;
        private final String tsoPeer;
        private final AtomicLong lastTso;
        private final ReentrantLock lock = new ReentrantLock();
        private final ArrayDeque<CompletableFuture<Long>> pending = new ArrayDeque<>(32);
        private boolean inFlight;

        InFlightTsoBatcher(MultiRaftEndpoint endpoint, String tsoPeer, AtomicLong lastTso) {
            this.endpoint = endpoint;
            this.tsoPeer = tsoPeer;
            this.lastTso = lastTso;
        }

        long nextTimestamp() {
            CompletableFuture<Long> ticket = new CompletableFuture<>();
            List<CompletableFuture<Long>> toDispatch = null;
            lock.lock();
            try {
                pending.addLast(ticket);
                if (!inFlight) {
                    inFlight = true;
                    toDispatch = drainPendingLocked();
                }
            } finally {
                lock.unlock();
            }
            if (toDispatch != null) {
                dispatchBatch(toDispatch);
            }
            return ticket.orTimeout(5, TimeUnit.SECONDS).join();
        }

        private List<CompletableFuture<Long>> drainPendingLocked() {
            int n = Math.min(MAX_BATCH_SIZE, pending.size());
            List<CompletableFuture<Long>> batch = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                batch.add(pending.pollFirst());
            }
            return batch;
        }

        private void dispatchBatch(List<CompletableFuture<Long>> batch) {
            int count = batch.size();
            CompletableFuture<RpcFrame> rpc;
            if (count == 1) {
                rpc = endpoint.callTxn(tsoPeer, "meta", RpcMessageType.TXN_TSO, new byte[0])
                        .orTimeout(5, TimeUnit.SECONDS);
            } else {
                rpc = endpoint.callTxn(tsoPeer, "meta", RpcMessageType.TXN_TSO_BATCH,
                                TxnRpcCodec.encodeTsoBatchRequest(count))
                        .orTimeout(5, TimeUnit.SECONDS);
            }
            rpc.whenComplete((reply, error) -> {
                try {
                    if (error != null) {
                        failAll(batch, error);
                    } else if (reply.type() == RpcMessageType.ERROR) {
                        failAll(batch, new IllegalStateException("remote TSO error: "
                                + new String(reply.payload(), StandardCharsets.UTF_8)));
                    } else if (count == 1 && reply.type() == RpcMessageType.TXN_TSO_RESPONSE) {
                        long ts = TxnRpcCodec.decodeTsoResponse(reply.payload());
                        lastTso.accumulateAndGet(ts, Math::max);
                        batch.get(0).complete(ts);
                    } else if (reply.type() == RpcMessageType.TXN_TSO_BATCH_RESPONSE) {
                        TxnMessages.TsoBatch tsoBatch =
                                TxnRpcCodec.decodeTsoBatchResponse(reply.payload());
                        if (tsoBatch.count() < count) {
                            failAll(batch, new IllegalStateException(
                                    "short TSO batch response: expected " + count
                                            + " got " + tsoBatch.count()));
                        } else {
                            long base = tsoBatch.baseTs();
                            lastTso.accumulateAndGet(base + count - 1L, Math::max);
                            for (int i = 0; i < count; i++) {
                                batch.get(i).complete(base + i);
                            }
                        }
                    } else {
                        failAll(batch, new IllegalStateException(
                                "unexpected TSO response type: " + reply.type()));
                    }
                } catch (Throwable ex) {
                    failAll(batch, ex);
                } finally {
                    List<CompletableFuture<Long>> nextBatch = null;
                    lock.lock();
                    try {
                        if (!pending.isEmpty()) {
                            nextBatch = drainPendingLocked();
                        } else {
                            inFlight = false;
                        }
                    } finally {
                        lock.unlock();
                    }
                    if (nextBatch != null) {
                        dispatchBatch(nextBatch);
                    }
                }
            });
        }

        private static void failAll(List<CompletableFuture<Long>> batch, Throwable error) {
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).completeExceptionally(error);
            }
        }
    }
}
