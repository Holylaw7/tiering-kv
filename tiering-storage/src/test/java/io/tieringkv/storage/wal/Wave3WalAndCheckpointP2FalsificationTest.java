package io.tieringkv.storage.wal;

import io.tieringkv.storage.MutableClock;
import io.tieringkv.storage.memory.KeyValueEntry;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 3 WAL & Checkpoint P2 falsification tests:
 * M1-P2-07 (single-shard checkpoint writes CRC32C v2 and rejects payload bit-flips while still reading v1),
 * M1-P2-08 (multi-shard WALManager.append(CLEAR_ALL) fails fast instead of silently writing single-shard torn barrier),
 * M1-P2-09 (WALShard localSequence survives restart and wins same-millisecond isNewer tie-breaks).
 */
class Wave3WalAndCheckpointP2FalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void m1_p2_07_singleShardCheckpointWritesV2WithCrcAndReadsLegacyV1() throws Exception {
        Path dir = tempDir.resolve("ckpt-single-v2");
        WALConfig cfg = new WALConfig(dir, 1 << 20, WALConfig.FsyncPolicy.NO, 1);
        MemTable mem = MemTable.createForTest(new MutableClock(1000L), new MemoryManager(32L << 20));
        try (WALManager wal = new WALManager(cfg)) {
            WALStorageEngine engine = new WALStorageEngine(wal, mem);
            engine.put(b("k1"), b("value-alpha"));
            engine.put(b("k2"), b("value-beta"));
            wal.checkpoint(mem);
        }

        Path cpFile = dir.resolve("checkpoint.bin");
        byte[] raw = Files.readAllBytes(cpFile);
        assertThat(raw[4]).isEqualTo(CheckpointManager.VERSION_V2);

        CheckpointManager.Checkpoint valid = CheckpointManager.read(dir);
        assertThat(valid).isNotNull();
        assertThat(valid.isSharded()).isFalse();
        assertThat(valid.entries()).hasSize(2);

        // Single-bit flip in payload MUST be detected by CRC32C and return null
        raw[raw.length - 12] ^= 0x01;
        Files.write(cpFile, raw);
        assertThat(CheckpointManager.read(dir)).isNull();

        // Backward compatibility: legacy v1 checkpoint remains readable
        Path v1Dir = tempDir.resolve("ckpt-legacy-v1");
        KeyValueEntry e = new KeyValueEntry(b("legacy"), b("ok"), 1L, 1L, -1L, 1L, false,
                KeyValueEntry.sizeOf(b("legacy"), b("ok")));
        CheckpointManager.writeLegacyV1ForTest(v1Dir, new WALManager.WALPosition(1L, 64L), List.of(e));
        CheckpointManager.Checkpoint readV1 = CheckpointManager.read(v1Dir);
        assertThat(readV1).isNotNull();
        assertThat(readV1.entries()).hasSize(1);
        assertThat(readV1.entries().get(0).value()).isEqualTo(b("ok"));
    }

    @Test
    void m1_p2_08_multiShardDirectAppendClearAllIsRejectedFailFast() throws Exception {
        Path dir = tempDir.resolve("wal-clear-reject");
        WALConfig cfg = new WALConfig(dir, 1 << 20, WALConfig.FsyncPolicy.NO, 4);
        try (WALManager wal = new WALManager(cfg)) {
            assertThatThrownBy(() -> wal.append(WALEntry.clearAll(System.currentTimeMillis(), 1L)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("CLEAR_ALL");
        }
    }

    @Test
    void m1_p2_09_walLocalSequenceInheritsHistoryAcrossRestartAndWinsSameMillisecondTieBreak() throws Exception {
        Path dir = tempDir.resolve("wal-seq-inherit");
        WALConfig cfg = new WALConfig(dir, 1 << 20, WALConfig.FsyncPolicy.ALWAYS, 4);
        long fixedTs = 1_700_000_000_000L;

        // First run: advance sequence well past 1 on the target shard, writing old value at fixedTs
        try (WALManager wal1 = new WALManager(cfg)) {
            for (int i = 0; i < 20; i++) {
                wal1.append(WALEntry.put(fixedTs, b("target-key"), b("old-v-" + i), -1L, 0L));
            }
            wal1.flushAndForce();
        }

        // Second run: reopen WAL and write new value at the EXACT same millisecond fixedTs
        try (WALManager wal2 = new WALManager(cfg)) {
            wal2.append(WALEntry.put(fixedTs, b("target-key"), b("new-after-restart"), -1L, 0L));
            wal2.flushAndForce();
        }

        // Recovery must select "new-after-restart" (version 21 > 20), NOT "old-v-19"
        MemTable restored = MemTable.create(new MemoryManager(32L << 20));
        try (WALManager wal3 = new WALManager(cfg)) {
            wal3.recover(restored);
        }
        assertThat(restored.get(b("target-key"))).isEqualTo(b("new-after-restart"));
    }
}
