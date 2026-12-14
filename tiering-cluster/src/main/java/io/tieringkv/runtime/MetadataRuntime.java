package io.tieringkv.runtime;

import io.tieringkv.cluster.rpc.MultiRaftEndpoint;
import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.cluster.rpc.TxnRpcHandler;
import io.tieringkv.cluster.wal.ClusterWalPreallocator;
import io.tieringkv.mvcc.HybridLogicalClock;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.transaction.metadata.TxnMetaCodec;
import io.tieringkv.transaction.metadata.TxnMetaCommand;
import io.tieringkv.transaction.metadata.TxnMetaEntry;
import io.tieringkv.transaction.metadata.TransactionMetadataService;
import io.tieringkv.transaction.rpc.TxnMessages;
import io.tieringkv.transaction.rpc.TxnRpcCodec;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Metadata 运行时（ADR-0093 + Wave 7A ADR-0386）：
 * 托管事务元数据日志与全局单调持久化 TSO（严格 {@code batch=1} 按需授时，
 * 通过 3s 持久化安全窗口保证跨重启严格单调不回退）。
 */
public final class MetadataRuntime {

    private static final Logger log = LoggerFactory.getLogger(MetadataRuntime.class);
    /** 持久化安全窗口：3 秒 HLC 逻辑空间（3_000 * 1_000_000），重启时跃过已持久化上限绝不回退。 */
    private static final long TSO_PERSIST_WINDOW_HLC = 3_000L * 1_000_000L;

    private MetadataRuntime() {
    }

    public static void start(Map<String, String> options) throws Exception {
        RunningMetadata running = startServer(options);
        log.info("MetadataRuntime {} listening on {} data={} tsoCeiling={}",
                running.nodeId(), running.boundPort(), running.dataDir(), running.persistedTsoCeiling());
        Runtime.getRuntime().addShutdownHook(new Thread(running::close));
        new CountDownLatch(1).await();
    }

    /** 可测试启停句柄：启动 Metadata RPC 端点、持久化事务元数据日志与单调 TSO 服务。 */
    public static RunningMetadata startServer(Map<String, String> options) throws Exception {
        String nodeId = TxnRuntimeMain.require(options, "node-id");
        int rpcPort = TxnRuntimeMain.port(options, "rpc-port", 7300);
        String dataDir = options.getOrDefault("data-dir", "/data");
        Path dir = Path.of(dataDir);
        Files.createDirectories(dir);
        Path logPath = dir.resolve("txn-meta.log");
        Path tsoPath = dir.resolve("tso.state");
        ClusterArchiveConfig archiveConfig = ClusterArchiveConfig.fromOptionsAndEnv(options);
        ArchiveStore archiveStore = archiveConfig.openStore();
        MetadataDecisionArchiver decisionArchiver = null;
        TransactionMetadataService service = null;
        try {
            ClusterWalPreallocator.PreallocConfig walPreallocConfig =
                    ClusterWalPreallocator.PreallocConfig.resolve(options, System::getProperty, System::getenv);
            service = TransactionMetadataService.recover(
                    logPath, command -> CompletableFuture.completedFuture(1L), walPreallocConfig);
            PersistentTsoAllocator tso = new PersistentTsoAllocator(tsoPath);
            if (archiveStore != null) {
                decisionArchiver = new MetadataDecisionArchiver(
                        dir.resolve("metadata-archive"), archiveConfig, archiveStore);
                decisionArchiver.start();
            }
            final TransactionMetadataService activeService = service;
            final MetadataDecisionArchiver activeArchiver = decisionArchiver;

            MultiRaftEndpoint endpoint = new MultiRaftEndpoint(nodeId, rpcPort,
                    Map.of(nodeId, new InetSocketAddress("0.0.0.0", rpcPort)));
            endpoint.registerTxnHandler("meta", new TxnRpcHandler() {
                @Override
                public RpcFrame handle(RpcFrame request, String groupId,
                                       byte[] payload) {
                    if (request.type() == RpcMessageType.TXN_TSO) {
                        long ts = tso.allocateOne();
                        return new RpcFrame(request.requestId(),
                                RpcMessageType.TXN_TSO_RESPONSE,
                                TxnRpcCodec.encodeTsoResponse(ts));
                    }
                    if (request.type() == RpcMessageType.TXN_TSO_BATCH) {
                        int count = TxnRpcCodec.decodeTsoBatchRequest(payload);
                        long baseTs = tso.allocateBatch(count);
                        return new RpcFrame(request.requestId(),
                                RpcMessageType.TXN_TSO_BATCH_RESPONSE,
                                TxnRpcCodec.encodeTsoBatchResponse(baseTs, count));
                    }
                    if (request.type() == RpcMessageType.TXN_PITR_FLUSH) {
                        if (activeArchiver == null) {
                            return new RpcFrame(request.requestId(),
                                    RpcMessageType.TXN_PITR_FLUSH_RESPONSE,
                                    TxnRpcCodec.encodeResponse(new TxnMessages.Response(
                                            TxnMessages.Status.OK, "archived=0\nmaxCommitTs=0")));
                        }
                        try {
                            MetadataDecisionArchiver.FlushResult res = activeArchiver.flushAndArchiveNow();
                            return new RpcFrame(request.requestId(),
                                    RpcMessageType.TXN_PITR_FLUSH_RESPONSE,
                                    TxnRpcCodec.encodeResponse(new TxnMessages.Response(
                                            TxnMessages.Status.OK,
                                            "archived=" + res.archivedSegments()
                                                    + "\nmaxCommitTs=" + res.maxArchivedCommitTs())));
                        } catch (IOException ex) {
                            return new RpcFrame(request.requestId(),
                                    RpcMessageType.TXN_PITR_FLUSH_RESPONSE,
                                    TxnRpcCodec.encodeResponse(TxnMessages.Response.error(
                                            "metadata decision flush failed: " + ex.getMessage())));
                        }
                    }
                    if (request.type() == RpcMessageType.TXN_METADATA_COMMIT_BATCH) {
                        java.util.List<TxnMetaCodec.CommitBatchEntry> batch =
                                TxnMetaCodec.decodeCommitBatch(payload);
                        activeService.applyLocalCommitBatch(batch);
                        return new RpcFrame(request.requestId(),
                                RpcMessageType.TXN_METADATA_COMMIT_BATCH_RESPONSE,
                                TxnRpcCodec.encodeResponse(TxnMessages.Response.ok()));
                    }
                    if (request.type() == RpcMessageType.TXN_METADATA_QUERY) {
                        TxnMetaCodec.QueryRequest query =
                                TxnMetaCodec.decodeQueryRequest(payload);
                        TxnMetaEntry entry = activeService.queryOrAbortUnknownLocal(
                                query.txnId(), query.abortIfUnknown());
                        return new RpcFrame(request.requestId(),
                                RpcMessageType.TXN_METADATA_QUERY_RESPONSE,
                                TxnMetaCodec.encodeQueryResponse(entry));
                    }
                    if (request.type() == RpcMessageType.TXN_METADATA_DECIDE_COMMIT) {
                        TxnMetaCommand cmd = TxnMetaCodec.decode(payload);
                        if (cmd.type() != TxnMetaCommand.Type.PREPARE) {
                            throw new IllegalArgumentException(
                                    "TXN_METADATA_DECIDE_COMMIT requires PREPARE command, got " + cmd.type());
                        }
                        long commitTS = tso.allocateOne();
                        TxnMetaCommand withTs = TxnMetaCommand.decideCommit(
                                cmd.txnId(), cmd.primary(), cmd.startTS(), commitTS, cmd.regionMutations());
                        activeService.applyLocal(withTs);
                        if (activeArchiver != null) {
                            activeArchiver.recordDecision(activeService.state().get(withTs.txnId()));
                        }
                        return new RpcFrame(request.requestId(),
                                RpcMessageType.TXN_METADATA_DECIDE_COMMIT_RESPONSE,
                                TxnMetaCodec.encodeDecideCommitResponse(commitTS));
                    }
                    if (request.type() != RpcMessageType.TXN_METADATA) {
                        throw new IllegalArgumentException(
                                "expected TXN_METADATA, TXN_METADATA_COMMIT_BATCH, TXN_METADATA_QUERY, "
                                        + "TXN_METADATA_DECIDE_COMMIT, TXN_TSO, TXN_TSO_BATCH or TXN_PITR_FLUSH, got "
                                        + request.type());
                    }
                    TxnMetaCommand cmd = TxnMetaCodec.decode(payload);
                    activeService.applyLocal(cmd);
                    if (activeArchiver != null
                            && (cmd.type() == TxnMetaCommand.Type.PREPARE
                            || cmd.type() == TxnMetaCommand.Type.COMMIT)) {
                        activeArchiver.recordDecision(activeService.state().get(cmd.txnId()));
                    }
                    return new RpcFrame(request.requestId(),
                            RpcMessageType.TXN_METADATA_RESPONSE,
                            TxnRpcCodec.encodeResponse(TxnMessages.Response.ok()));
                }
            });
            endpoint.start();
            return new RunningMetadata(nodeId, dataDir, endpoint, service, tso,
                    archiveStore, decisionArchiver);
        } catch (Exception ex) {
            if (decisionArchiver != null) {
                decisionArchiver.close();
            }
            if (service != null) {
                try {
                    service.close();
                } catch (IOException ignored) {
                    // 清理句柄
                }
            }
            if (archiveStore != null) {
                try {
                    archiveStore.close();
                } catch (IOException ignored) {
                    // 清理句柄
                }
            }
            throw ex;
        }
    }

    /**
     * 持久化单调 TSO 分配器（ADR-0386）：
     * 每次 RPC 严格分配 1 个 HLC 时间戳；通过持久化的 {@code persistedCeiling} 安全窗口
     * 保证 Metadata 崩溃重启后单调递增、永不重发旧时间戳。
     */
    static final class PersistentTsoAllocator {
        private final Path stateFile;
        private final HybridLogicalClock clock = new HybridLogicalClock();
        private long persistedCeiling;
        private long lastAllocated;

        PersistentTsoAllocator(Path stateFile) throws IOException {
            this.stateFile = stateFile;
            long previousCeiling = readCeilingIfPresent(stateFile);
            if (previousCeiling > 0L) {
                clock.update(previousCeiling + 1L);
            }
            long bootNow = clock.now();
            this.lastAllocated = bootNow;
            this.persistedCeiling = Math.max(previousCeiling, bootNow) + TSO_PERSIST_WINDOW_HLC;
            persistCeiling(stateFile, this.persistedCeiling);
        }

        synchronized long allocateOne() {
            return allocateBatch(1);
        }

        /**
         * 批量分配连续单调时间戳区间 {@code [base, base + count - 1]}（Wave 10B / ADR-0395）：
         * 仅服务于服务端/网关同时在途等待者，区间上界触及安全窗前同步持久化 {@code persistedCeiling}。
         */
        synchronized long allocateBatch(int count) {
            int n = Math.max(1, Math.min(4096, count));
            long base = clock.now();
            if (base <= lastAllocated) {
                base = lastAllocated + 1L;
            }
            long last = base + n - 1L;
            if (last >= persistedCeiling) {
                long nextCeiling = last + TSO_PERSIST_WINDOW_HLC;
                try {
                    persistCeiling(stateFile, nextCeiling);
                } catch (IOException ex) {
                    throw new IllegalStateException("failed to advance persistent TSO ceiling", ex);
                }
                persistedCeiling = nextCeiling;
            }
            clock.update(last);
            lastAllocated = last;
            return base;
        }

        synchronized long lastAllocated() {
            return lastAllocated;
        }

        synchronized long persistedCeiling() {
            return persistedCeiling;
        }

        private static long readCeilingIfPresent(Path file) throws IOException {
            if (!Files.isRegularFile(file)) {
                return 0L;
            }
            try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
                return in.readLong();
            }
        }

        private static void persistCeiling(Path target, long ceiling) throws IOException {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
                 DataOutputStream out = new DataOutputStream(fos)) {
                out.writeLong(ceiling);
                out.flush();
                fos.getFD().sync();
            }
            try {
                Files.move(tmp, target,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    public static final class RunningMetadata implements AutoCloseable {
        private final String nodeId;
        private final String dataDir;
        private final MultiRaftEndpoint endpoint;
        private final TransactionMetadataService service;
        private final PersistentTsoAllocator tso;
        private final ArchiveStore archiveStore;
        private final MetadataDecisionArchiver decisionArchiver;

        RunningMetadata(String nodeId, String dataDir, MultiRaftEndpoint endpoint,
                        TransactionMetadataService service, PersistentTsoAllocator tso,
                        ArchiveStore archiveStore, MetadataDecisionArchiver decisionArchiver) {
            this.nodeId = nodeId;
            this.dataDir = dataDir;
            this.endpoint = endpoint;
            this.service = service;
            this.tso = tso;
            this.archiveStore = archiveStore;
            this.decisionArchiver = decisionArchiver;
        }

        public String nodeId() {
            return nodeId;
        }

        public String dataDir() {
            return dataDir;
        }

        public int boundPort() {
            return endpoint.boundPort();
        }

        public long lastAllocatedTs() {
            return tso.lastAllocated();
        }

        public long persistedTsoCeiling() {
            return tso.persistedCeiling();
        }

        public TransactionMetadataService service() {
            return service;
        }

        public MetadataDecisionArchiver decisionArchiver() {
            return decisionArchiver;
        }

        @Override
        public void close() {
            if (decisionArchiver != null) {
                decisionArchiver.close();
            }
            try {
                endpoint.close();
            } catch (Exception ignored) {
                // 停机路径尽力释放
            }
            try {
                service.close();
            } catch (Exception ignored) {
                // 停机路径尽力关闭
            }
            if (archiveStore != null) {
                try {
                    archiveStore.close();
                } catch (Exception ignored) {
                    // 停机路径尽力关闭
                }
            }
        }
    }
}
