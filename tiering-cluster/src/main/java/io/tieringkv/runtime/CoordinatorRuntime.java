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
import io.tieringkv.transaction.router.DistributedTxnRouter;
import io.tieringkv.transaction.router.RegionTxnClient;
import io.tieringkv.transaction.router.RpcTxnTransport;
import io.tieringkv.transaction.router.TxnParticipantClient;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcCodec;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
                                   AtomicLong lastTsoAllocated) {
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
                // Wave 7A（ADR-0386）：全局单调远端 TSO（严格 batch=1 按需申请，严禁本地预取）
                AtomicLong lastTso = new AtomicLong();
                TimestampOracle oracle = TimestampOracle.remote(
                        () -> {
                            long ts = requestRemoteTimestamp(endpoint, tsoPeer);
                            lastTso.accumulateAndGet(ts, Math::max);
                            return ts;
                        });
                TransactionMetricsRegistry metrics =
                        new TransactionMetricsRegistry();
                // 远程元数据：TXN_METADATA RPC → 远端 apply，本地缓存
                String metadataPeer = metadataPeerKey(metadataNode, metadataPort);
                TransactionMetadataService metadata =
                        new TransactionMetadataService(
                                payload -> endpoint.callTxn(metadataPeer,
                                        "meta", RpcMessageType.TXN_METADATA,
                                        payload)
                                        .thenApply(
                                                CoordinatorRuntime
                                                        ::decodeMetadataDecision));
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
                DistributedTxnRouter router = new DistributedTxnRouter(oracle,
                        key -> regions.get(HashSlotRouter.slot(key.key()) % regions.size()),
                        regions, metadata, metrics,
                        lifecycle, 60_000, 300_000);
                TxnTimeoutScheduler scheduler = new TxnTimeoutScheduler(
                        lifecycle, router, metrics);
                scheduler.start(1_000);
                return new RuntimeCoordinator(nodeId, endpoint, regions, regionEndpoints,
                        oracle, router, metadata, metrics, scheduler, archiveConfig, archiveStore,
                        metadataPeer, lastTso);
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

        private static long requestRemoteTimestamp(MultiRaftEndpoint endpoint, String tsoPeer) {
            RpcFrame reply = endpoint.callTxn(tsoPeer, "meta", RpcMessageType.TXN_TSO, new byte[0])
                    .orTimeout(5, TimeUnit.SECONDS)
                    .join();
            if (reply.type() == RpcMessageType.ERROR) {
                throw new IllegalStateException("remote TSO error: "
                        + new String(reply.payload(), StandardCharsets.UTF_8));
            }
            if (reply.type() != RpcMessageType.TXN_TSO_RESPONSE) {
                throw new IllegalStateException("unexpected TSO response type: " + reply.type());
            }
            return TxnRpcCodec.decodeTsoResponse(reply.payload());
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
}
