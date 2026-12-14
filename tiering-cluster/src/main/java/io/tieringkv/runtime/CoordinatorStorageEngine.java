package io.tieringkv.runtime;

import io.tieringkv.mvcc.Transaction;
import io.tieringkv.runtime.CoordinatorRuntime.RuntimeCoordinator;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.BatchWriteRequest;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.Mutation;
import io.tieringkv.transaction.router.RegionTxnClient;
import io.tieringkv.transaction.rpc.TxnMessages;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * 分布式事务网关存储适配器（v6.1.0 A1）：将标准 {@link StorageEngine} 操作桥接到
 * {@link RuntimeCoordinator} 的 2PC 事务路由器、跨 Region 扫描/计数与分布式快照。
 */
public final class CoordinatorStorageEngine implements StorageEngine {

    private static final long SCAN_TIMEOUT_SECONDS = 5;

    private final RuntimeCoordinator coordinator;
    private final ClusterSnapshotCoordinator snapshotCoordinator;
    private final boolean asyncGetEnabled;

    public CoordinatorStorageEngine(RuntimeCoordinator coordinator) {
        this(coordinator, true);
    }

    public CoordinatorStorageEngine(RuntimeCoordinator coordinator, boolean asyncGetEnabled) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.snapshotCoordinator = new ClusterSnapshotCoordinator(coordinator);
        this.asyncGetEnabled = asyncGetEnabled;
    }

    @Override
    public void put(byte[] key, byte[] value) {
        put(key, value, NO_TTL);
    }

    @Override
    public void put(byte[] key, byte[] value, long ttlMillis) {
        if (coordinator.onePhaseCommitEnabled()) {
            RegionTxnClient region = coordinator.regionFor(key);
            coordinator.router().commitSingleRegion1pc(region,
                    List.of(new TxnMessages.Mutation(key, value, false)));
            return;
        }
        Transaction txn = coordinator.router().begin();
        txn.put(key, value);
        coordinator.router().commit(txn);
    }

    @Override
    public byte[] get(byte[] key) {
        return coordinator.regionFor(key).getRaw(key).join();
    }

    @Override
    public boolean supportsAsyncGet() {
        return asyncGetEnabled;
    }

    @Override
    public CompletableFuture<byte[]> getAsync(byte[] key) {
        return coordinator.regionFor(key).getRaw(key);
    }

    @Override
    public void getAsync(byte[] key, BiConsumer<byte[], Throwable> callback) {
        coordinator.regionFor(key).getRawAsync(key, callback);
    }

    @Override
    public boolean delete(byte[] key) {
        if (coordinator.onePhaseCommitEnabled()) {
            RegionTxnClient region = coordinator.regionFor(key);
            coordinator.router().commitSingleRegion1pc(region,
                    List.of(new TxnMessages.Mutation(key, null, true)));
            return true;
        }
        Transaction txn = coordinator.router().begin();
        txn.delete(key);
        coordinator.router().commit(txn);
        return true;
    }

    @Override
    public boolean exists(byte[] key) {
        return get(key) != null;
    }

    @Override
    public int applyBatch(BatchWriteRequest request) {
        List<Mutation> rawMutations = request.mutations();
        if (rawMutations.isEmpty()) {
            return 0;
        }
        if (coordinator.onePhaseCommitEnabled()) {
            RegionTxnClient firstRegion = coordinator.regionFor(rawMutations.get(0).key());
            boolean singleRegion = true;
            for (int i = 1; i < rawMutations.size(); i++) {
                if (coordinator.regionFor(rawMutations.get(i).key()) != firstRegion) {
                    singleRegion = false;
                    break;
                }
            }
            if (singleRegion) {
                List<TxnMessages.Mutation> txnMutations = new ArrayList<>(rawMutations.size());
                for (int i = 0; i < rawMutations.size(); i++) {
                    Mutation m = rawMutations.get(i);
                    boolean del = m.type() != Mutation.Type.PUT;
                    txnMutations.add(new TxnMessages.Mutation(
                            m.key(), del ? null : m.value(), del));
                }
                coordinator.router().commitSingleRegion1pc(firstRegion, txnMutations);
                return rawMutations.size();
            }
        }
        Transaction txn = coordinator.router().begin();
        for (Mutation mutation : rawMutations) {
            if (mutation.type() == Mutation.Type.PUT) {
                txn.put(mutation.key(), mutation.value());
            } else {
                txn.delete(mutation.key());
            }
        }
        coordinator.router().commit(txn);
        return rawMutations.size();
    }

    @Override
    public StorageIterator iterator() {
        List<RegionTxnClient> regions = coordinator.regions();
        List<CompletableFuture<List<TxnMessages.ScanEntry>>> futures = new ArrayList<>(regions.size());
        for (RegionTxnClient region : regions) {
            futures.add(region.scan().orTimeout(SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
        TreeMap<byte[], byte[]> merged = new TreeMap<>(Arrays::compareUnsigned);
        for (CompletableFuture<List<TxnMessages.ScanEntry>> future : futures) {
            List<TxnMessages.ScanEntry> entries = future.join();
            for (TxnMessages.ScanEntry entry : entries) {
                merged.put(entry.key(), entry.value());
            }
        }
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<byte[], byte[]>> it = merged.entrySet().iterator();
        return new StorageIterator() {
            @Override
            public boolean hasNext() {
                return it.hasNext();
            }

            @Override
            public KeyValueEntry next() {
                if (!it.hasNext()) {
                    throw new NoSuchElementException();
                }
                Map.Entry<byte[], byte[]> next = it.next();
                return KeyValueEntry.live(next.getKey(), next.getValue(), now, -1L, 1L);
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public long size() {
        List<RegionTxnClient> regions = coordinator.regions();
        List<CompletableFuture<List<TxnMessages.ScanEntry>>> futures = new ArrayList<>(regions.size());
        for (RegionTxnClient region : regions) {
            futures.add(region.scan()
                    .orTimeout(SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .exceptionally(ex -> List.of()));
        }
        long total = 0L;
        for (CompletableFuture<List<TxnMessages.ScanEntry>> future : futures) {
            total += future.join().size();
        }
        return total;
    }

    /** 跨全部 Region 执行全局 Safe-TS 一致快照落盘与原子 S3 清单提交；任一 Region 失败均抛出 IOException。 */
    public void checkpointAll() throws IOException {
        snapshotCoordinator.executeConsistentSnapshot();
    }

    public ClusterSnapshotCoordinator snapshotCoordinator() {
        return snapshotCoordinator;
    }
}
