package io.tieringkv.runtime;

import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.transaction.metadata.TransactionMetadataService;
import io.tieringkv.transaction.metadata.TxnMetaCommand;
import io.tieringkv.transaction.rpc.TxnMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证 O(1) RpcMessageType.fromWire 与元数据/提交日志并发 Leader-Follower Group Commit 持久化语义（v7.0.1）。 */
class GroupCommitAndRpcLookupTest {

    @Test
    void rpcMessageTypeFromWireMatchesAllConstantsAndRejectsUnknown() {
        for (RpcMessageType type : RpcMessageType.values()) {
            assertThat(RpcMessageType.fromWire(type.wireValue())).isSameAs(type);
        }
        assertThatThrownBy(() -> RpcMessageType.fromWire(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RpcMessageType.fromWire(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RpcMessageType.fromWire(9999))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void metadataServiceGroupCommitPersistsAllConcurrentWrites(@TempDir Path dir) throws Exception {
        Path logPath = dir.resolve("txn-meta.log");
        int threads = 12;
        int perThread = 20;
        int total = threads * perThread;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try (TransactionMetadataService service = new TransactionMetadataService(
                cmd -> CompletableFuture.completedFuture(1L), logPath)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        String txnId = "tx-" + tid + "-" + i;
                        byte[] pk = ("k-" + tid + "-" + i).getBytes(StandardCharsets.UTF_8);
                        service.applyLocal(TxnMetaCommand.register(txnId, pk, 1000L + tid * 100L + i, Map.of()));
                    }
                    return null;
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        try (TransactionMetadataService recovered = TransactionMetadataService.recover(
                logPath, cmd -> CompletableFuture.completedFuture(1L))) {
            assertThat(recovered.state().size()).isEqualTo(total);
            for (int t = 0; t < threads; t++) {
                for (int i = 0; i < perThread; i++) {
                    assertThat(recovered.state().get("tx-" + t + "-" + i)).isNotNull();
                }
            }
        }
    }

    @Test
    void regionCommitLogGroupCommitPreservesCrcAndMonotonicSeq(@TempDir Path dir) throws Exception {
        int threads = 12;
        int perThread = 20;
        int total = threads * perThread;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        Set<Long> seenSeqs = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        RegionCommitLog.SealedSegment sealed;
        try (RegionCommitLog clog = RegionCommitLog.open(dir, "r1")) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        long ts = 10_000_000L + tid * 1000L + i;
                        TxnMessages.Mutation m = new TxnMessages.Mutation(
                                ("k-" + tid + "-" + i).getBytes(StandardCharsets.UTF_8),
                                ("v-" + tid + "-" + i).getBytes(StandardCharsets.UTF_8),
                                false);
                        RegionCommitLog.CommitRecord rec = clog.appendCommitted(
                                "tx-" + tid + "-" + i, ts, ts + 1, List.of("r1"), List.of(m));
                        seenSeqs.add(rec.seq());
                    }
                    return null;
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
            sealed = clog.rotateAndSeal();
        } finally {
            pool.shutdownNow();
        }

        assertThat(seenSeqs).hasSize(total);
        assertThat(sealed).isNotNull();
        assertThat(sealed.recordCount()).isEqualTo(total);
        List<RegionCommitLog.CommitRecord> records = RegionCommitLog.readSegment(sealed.path());
        assertThat(records).hasSize(total);
        for (int i = 0; i < total; i++) {
            assertThat(records.get(i).seq()).isEqualTo(i + 1L);
        }
    }
}
