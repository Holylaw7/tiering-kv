package io.tieringkv.storage.wal;

import io.tieringkv.storage.WriteOp;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M1-P1-03 Red tests (JUnit 5; expected to FAIL on current v7.3.2).
 *
 * <p>Defect: every WAL-write fast path that physically appends bytes rethrows an I/O failure
 * without resynchronising the logical staging cursor {@code (stageBaseSeq, stageBaseOff)} from
 * {@code WALWriter.currentSequence()/currentSize()}. Once the writer has advanced past the
 * cursor, the next staged write is detached with a stale expected offset and the FIFO drain
 * fails with {@code WAL FIFO pending chunk offset mismatch} (or the position vector silently
 * lies). The three affected branches are:
 * <ul>
 *   <li>{@code WALShard.appendImmediateHoldingBothLocks} lines 416-451 — the catch at 445-450 has
 *       no {@code syncStageBaseFromWriterLocked()} (compare the staged-slow catch at 388-407);</li>
 *   <li>{@code WALShard.appendBatchAndTrack} lines 615-642 — the large/ALWAYS direct-write catch
 *       at 639-642 has no {@code syncStageBaseFromWriterLocked()};</li>
 *   <li>{@code WALShard.appendClearBarrierLocked} lines 1092-1112 — no catch at all, so a
 *       {@code force} failure after the 46 B CLEAR_ALL record leaves the cursor 46 B behind.</li>
 * </ul>
 *
 * <p>{@code syncStageBaseFromWriterLocked} is defined at {@code WALShard} lines 719-722; the
 * fields {@code stageBaseSeq}/{@code stageBaseOff} are at lines 80-81 and the FIFO mismatch is
 * raised at lines 725-741. This test reads those private fields reflectively (no shared helper).
 *
 * <p>Post-fix expectation, for each scenario after the injected fault is disarmed:
 * <ol>
 *   <li>{@code flushAndForce()} succeeds and clears the latched background error;</li>
 *   <li>{@code stageBaseSeq/stageBaseOff} equal {@code writer.currentSequence()/currentSize()};</li>
 *   <li>a subsequent acknowledged PUT appends and flushes cleanly and is present after
 *       close + reopen + replay.</li>
 * </ol>
 */
@Timeout(15)
class M1P1_03_StageBaseResyncRedTest {

    private static final int MAX_SEGMENT_BYTES = 32 << 10;
    private static final long NO_TTL = -1L;

    @TempDir
    Path tempDir;

    private static WALConfig config(Path walDir) {
        return new WALConfig(walDir, MAX_SEGMENT_BYTES, WALConfig.FsyncPolicy.EVERY_SEC, 1,
                WALConfig.IoMode.NIO, false);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] filled(int length, char fill) {
        byte[] value = new byte[length];
        Arrays.fill(value, (byte) fill);
        return value;
    }

    private static WALShard onlyShard(WALManager wal) throws Exception {
        Field shardsField = WALManager.class.getDeclaredField("shards");
        shardsField.setAccessible(true);
        WALShard[] shards = (WALShard[]) shardsField.get(wal);
        assertThat(shards).as("WALManager.shards must be open").isNotNull().hasSize(1);
        return shards[0];
    }

    private static WALWriter writerOf(WALShard shard) throws Exception {
        Field writerField = WALShard.class.getDeclaredField("writer");
        writerField.setAccessible(true);
        return (WALWriter) writerField.get(shard);
    }

    private static long stageBaseSeq(WALShard shard) throws Exception {
        Field field = WALShard.class.getDeclaredField("stageBaseSeq");
        field.setAccessible(true);
        return field.getLong(shard);
    }

    private static long stageBaseOff(WALShard shard) throws Exception {
        Field field = WALShard.class.getDeclaredField("stageBaseOff");
        field.setAccessible(true);
        return field.getLong(shard);
    }

    /** (i) of the post-fix contract: the logical staging cursor must equal the physical writer position. */
    private static void assertStageBaseSyncedWithWriter(WALManager wal, String scenario) throws Exception {
        WALShard shard = onlyShard(wal);
        WALWriter writer = writerOf(shard);
        long writerSeq = writer.currentSequence();
        long writerSize = writer.currentSize();
        assertThat(stageBaseSeq(shard))
                .as("%s: stageBaseSeq must be resynchronised from WALWriter.currentSequence()", scenario)
                .isEqualTo(writerSeq);
        assertThat(stageBaseOff(shard))
                .as("%s: stageBaseOff must equal WALWriter.currentSize() (writer seq=%d off=%d)",
                        scenario, writerSeq, writerSize)
                .isEqualTo(writerSize);
        // Public symptom of the same cursor: position() must not report the stale pre-failure offset.
        WALManager.WALPosition position = wal.position();
        assertThat(position.sequence())
                .as("%s: WALManager.position().sequence() must expose the writer sequence", scenario)
                .isEqualTo(writerSeq);
        assertThat(position.offset())
                .as("%s: WALManager.position().offset() must equal the writer size after flushAndForce",
                        scenario)
                .isEqualTo(writerSize);
    }

    @Test
    @Timeout(15)
    void appendImmediateRotateFailureMustResyncStageBaseSoNextAckedWriteSurvivesRecovery() throws Exception {
        Path walDir = tempDir.resolve("stage-base-immediate");
        WALConfig cfg = config(walDir);
        byte[] failedKey = bytes("m1p1-03-immediate-unacked");
        // 80 KiB value > 64 KiB stageBuffer capacity and > 32 KiB segment cap: appendStagedSlow() delegates
        // to appendImmediateHoldingBothLocks(), whose rotateIfNeeded() then reaches the injected hook.
        byte[] bigValue = filled(80 * 1024, 'I');
        AtomicBoolean rotateFailureArmed = new AtomicBoolean(true);
        byte[] afterKey = bytes("m1p1-03-immediate-ack-after");
        byte[] afterValue = bytes("acked-after-immediate");

        try (WALManager wal = new WALManager(cfg)) {
            wal.setDiskIoHookForTesting(op -> {
                if (rotateFailureArmed.get() && "rotate".equals(op)) {
                    throw new IOException("injected rotate failure after appendImmediate physical write");
                }
            });

            assertThatThrownBy(() -> wal.append(WALEntry.put(
                    System.currentTimeMillis(), failedKey, bigValue, NO_TTL, 1L)))
                    .as("appendImmediate must surface the rotate failure as WalWriteException")
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("injected rotate failure after appendImmediate physical write");

            rotateFailureArmed.set(false);
            wal.setDiskIoHookForTesting(null);
            assertThatCode(wal::flushAndForce)
                    .as("flushAndForce after removing the rotate fault must succeed and clear the latch")
                    .doesNotThrowAnyException();

            assertStageBaseSyncedWithWriter(wal, "appendImmediate rotate failure");

            wal.append(WALEntry.put(System.currentTimeMillis(), afterKey, afterValue, NO_TTL, 2L));
            assertThatCode(wal::flushAndForce)
                    .as("the next acknowledged write must not fail with WAL FIFO pending chunk offset mismatch")
                    .doesNotThrowAnyException();
        }

        try (MemTable recovered = MemTable.create(new MemoryManager(64L << 20));
             WALManager reopened = new WALManager(cfg)) {
            reopened.recover(recovered);
            assertThat(recovered.get(afterKey))
                    .as("an acknowledged write issued after the failed appendImmediate must survive recovery")
                    .isNotNull()
                    .isEqualTo(afterValue);
        }
    }

    @Test
    @Timeout(15)
    void largeBatchRotateFailureMustResyncStageBaseSoNextAckedWriteSurvivesRecovery() throws Exception {
        Path walDir = tempDir.resolve("stage-base-large-batch");
        WALConfig cfg = config(walDir);
        byte[] batchKeyA = bytes("m1p1-03-batch-unacked-a");
        byte[] batchKeyB = bytes("m1p1-03-batch-unacked-b");
        byte[] batchValueA = filled(40 * 1024, 'A');
        byte[] batchValueB = filled(40 * 1024, 'B');
        AtomicBoolean rotateFailureArmed = new AtomicBoolean(true);
        byte[] afterKey = bytes("m1p1-03-batch-ack-after");
        byte[] afterValue = bytes("acked-after-large-batch");

        try (WALManager wal = new WALManager(cfg)) {
            wal.setDiskIoHookForTesting(op -> {
                if (rotateFailureArmed.get() && "rotate".equals(op)) {
                    throw new IOException("injected rotate failure after large-batch physical write");
                }
            });

            // 2 x ~40 KiB records: total > 64 KiB stageBuffer capacity, forcing the large direct-write
            // branch at WALShard.appendBatchAndTrack lines 615-642.
            List<WriteOp> ops = List.of(
                    WriteOp.put(batchKeyA, batchValueA, NO_TTL),
                    WriteOp.put(batchKeyB, batchValueB, NO_TTL));
            assertThatThrownBy(() -> wal.appendBatchAndTrack(0, ops, System.currentTimeMillis()))
                    .as("the large direct-write batch path must surface the rotate failure as WalWriteException")
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("injected rotate failure after large-batch physical write");

            rotateFailureArmed.set(false);
            wal.setDiskIoHookForTesting(null);
            assertThatCode(wal::flushAndForce)
                    .as("flushAndForce after removing the rotate fault must succeed and clear the latch")
                    .doesNotThrowAnyException();

            assertStageBaseSyncedWithWriter(wal, "large-batch rotate failure");

            wal.append(WALEntry.put(System.currentTimeMillis(), afterKey, afterValue, NO_TTL, 2L));
            assertThatCode(wal::flushAndForce)
                    .as("the next acknowledged write must not fail with WAL FIFO pending chunk offset mismatch")
                    .doesNotThrowAnyException();
        }

        try (MemTable recovered = MemTable.create(new MemoryManager(64L << 20));
             WALManager reopened = new WALManager(cfg)) {
            reopened.recover(recovered);
            assertThat(recovered.get(afterKey))
                    .as("an acknowledged write issued after the failed large batch must survive recovery")
                    .isNotNull()
                    .isEqualTo(afterValue);
        }
    }

    @Test
    @Timeout(15)
    void clearAllBarrierForceFailureMustResyncStageBaseSoNextAckedWriteSurvivesRecovery() throws Exception {
        Path walDir = tempDir.resolve("stage-base-clear-all");
        WALConfig cfg = config(walDir);
        byte[] preKeyA = bytes("m1p1-03-clear-pre-a");
        byte[] preKeyB = bytes("m1p1-03-clear-pre-b");
        AtomicBoolean forceFailureArmed = new AtomicBoolean(true);
        byte[] afterKey = bytes("m1p1-03-clear-ack-after");
        byte[] afterValue = bytes("acked-after-clear-barrier");

        try (WALManager wal = new WALManager(cfg)) {
            // Two small puts are staged (fast path); the CLEAR_ALL barrier drains them first and then
            // appends its 46 B record, after which the force hook throws (WALShard lines 1092-1112).
            wal.append(WALEntry.put(System.currentTimeMillis(), preKeyA, bytes("pre-a"), NO_TTL, 1L));
            wal.append(WALEntry.put(System.currentTimeMillis(), preKeyB, bytes("pre-b"), NO_TTL, 2L));

            wal.setDiskIoHookForTesting(op -> {
                if (forceFailureArmed.get() && "force".equals(op)) {
                    throw new IOException("injected force failure during CLEAR_ALL barrier");
                }
            });

            assertThatThrownBy(() -> wal.appendClearBarrierAllShards(System.currentTimeMillis()))
                    .as("the CLEAR_ALL barrier must surface the force failure as WalWriteException")
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("injected force failure during CLEAR_ALL barrier");

            forceFailureArmed.set(false);
            wal.setDiskIoHookForTesting(null);
            assertThatCode(wal::flushAndForce)
                    .as("flushAndForce after removing the force fault must succeed and clear the latch")
                    .doesNotThrowAnyException();

            assertStageBaseSyncedWithWriter(wal, "CLEAR_ALL barrier force failure");

            wal.append(WALEntry.put(System.currentTimeMillis(), afterKey, afterValue, NO_TTL, 3L));
            assertThatCode(wal::flushAndForce)
                    .as("the next acknowledged write must not fail with WAL FIFO pending chunk offset mismatch")
                    .doesNotThrowAnyException();
        }

        try (MemTable recovered = MemTable.create(new MemoryManager(64L << 20));
             WALManager reopened = new WALManager(cfg)) {
            reopened.recover(recovered);
            assertThat(recovered.get(afterKey))
                    .as("an acknowledged write issued after the failed CLEAR_ALL barrier must survive recovery")
                    .isNotNull()
                    .isEqualTo(afterValue);
        }
    }
}
