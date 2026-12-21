package io.tieringkv.cluster;

import io.tieringkv.cluster.raft.LeaderElection;
import io.tieringkv.cluster.raft.RaftNode;
import io.tieringkv.cluster.raft.RaftState;
import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0404 Batch 2 集群复制回归测试：
 * 验证 {@link ReplicatedStorageEngine} 通过 Raft 日志确定性复制 {@code setConditional} 与 {@code rename}。
 */
class Batch2ReplicatedAtomicOpsTest {

    private static final LeaderElection ELECTION =
            new LeaderElection(120, 220);

    @Test
    void setConditionalAndRenameReplicateAcrossRaftCluster() throws Exception {
        List<RaftNode> peers = new ArrayList<>();
        List<ReplicatedStorageEngine> engines = new ArrayList<>();
        for (String id : List.of("n1", "n2", "n3")) {
            engines.add(ReplicatedStorageEngine.create(
                    id, peers, MemTable.create(), ELECTION, 25, 10));
        }
        peers.addAll(engines.stream().map(ReplicatedStorageEngine::raft).toList());
        try {
            for (ReplicatedStorageEngine engine : engines) {
                engine.raft().start();
            }
            ReplicatedStorageEngine leader = awaitLeader(engines, 5_000L);

            byte[] k1 = "b2:k1".getBytes(StandardCharsets.UTF_8);
            byte[] k2 = "b2:k2".getBytes(StandardCharsets.UTF_8);
            byte[] v1 = TypedValueCodec.encodeString("v1".getBytes(StandardCharsets.UTF_8));
            byte[] v2 = TypedValueCodec.encodeString("v2".getBytes(StandardCharsets.UTF_8));

            // SET NX + PX
            AtomicStringOps.SetResult r1 = leader.setConditional(
                    k1, v1, 30_000L, AtomicStringOps.SetCondition.IF_ABSENT, true);
            assertThat(r1.applied()).isTrue();
            assertThat(r1.previousValue()).isNull();

            // 重复 NX 拒绝并返回旧值
            AtomicStringOps.SetResult r2 = leader.setConditional(
                    k1, v2, 30_000L, AtomicStringOps.SetCondition.IF_ABSENT, true);
            assertThat(r2.applied()).isFalse();
            assertThat(r2.previousValue()).isEqualTo(v1);

            // SET XX + KEEPTTL + GET
            AtomicStringOps.SetResult r3 = leader.setConditional(
                    k1, v2, AtomicStringOps.KEEP_TTL, AtomicStringOps.SetCondition.IF_PRESENT, true);
            assertThat(r3.applied()).isTrue();
            assertThat(r3.previousValue()).isEqualTo(v1);
            assertThat(leader.ttlMillis(k1)).isGreaterThan(0L);

            // RENAME 复制且保留 TTL
            assertThat(leader.rename(k1, k2)).isTrue();
            assertThat(leader.get(k1)).isNull();
            assertThat(leader.get(k2)).isEqualTo(v2);
            assertThat(leader.ttlMillis(k2)).isGreaterThan(0L);

            // 副本收敛校验
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                boolean synced = true;
                for (ReplicatedStorageEngine e : engines) {
                    if (e.get(k1) != null || !java.util.Arrays.equals(e.get(k2), v2)) {
                        synced = false;
                        break;
                    }
                }
                if (synced) {
                    break;
                }
                Thread.sleep(20);
            }
            for (ReplicatedStorageEngine e : engines) {
                assertThat(e.get(k1)).isNull();
                assertThat(e.get(k2)).isEqualTo(v2);
            }

            // 非 String 键触发 WrongValueTypeException 且不修改原键
            byte[] hashKey = "b2:hash".getBytes(StandardCharsets.UTF_8);
            byte[] hashVal = TypedValueCodec.encode(ValueType.HASH, new byte[]{0, 0, 0, 0});
            leader.put(hashKey, hashVal, StorageEngine.NO_TTL);
            assertThatThrownBy(() -> leader.setConditional(
                    hashKey, v1, StorageEngine.NO_TTL, AtomicStringOps.SetCondition.ALWAYS, true))
                    .isInstanceOf(AtomicStringOps.WrongValueTypeException.class);
            assertThat(leader.get(hashKey)).isEqualTo(hashVal);
        } finally {
            for (ReplicatedStorageEngine engine : engines) {
                engine.raft().close();
            }
        }
    }

    private static ReplicatedStorageEngine awaitLeader(
            List<ReplicatedStorageEngine> engines, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            for (ReplicatedStorageEngine e : engines) {
                if (e.raft().state() == RaftState.LEADER) {
                    return e;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no raft leader elected within " + timeoutMillis + "ms");
    }
}
