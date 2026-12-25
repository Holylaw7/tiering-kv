package io.tieringkv.storage.wal;

import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M1-P1-02 Red tests (JUnit 5; expected to FAIL on current v7.3.2).
 *
 * <p>Defect: after a WAL record has been physically appended, an exception raised by
 * {@code WALWriter.applyFsyncAfterAppend}/{@code forceSegment} ({@code "force"} on ALWAYS) or by
 * {@code WALWriter.rotateIfNeeded} ({@code "rotate"}) propagates to the caller as
 * {@link WalWriteException}, the live MemTable is never updated, but the already written bytes stay
 * in the segment file. Reopening the same directory and replaying the WAL then resurrects a PUT the
 * client was told had failed.
 *
 * <p>Sources (v7.3.2):
 * <ul>
 *   <li>{@code WALWriter.appendBuffer} lines 135-149: {@code segment.append(...)} precedes
 *       {@code applyFsyncAfterAppend(...)};</li>
 *   <li>{@code WALWriter.forceSegment} lines 195-204 (invokes the {@code "force"} hook before
 *       {@code segment.force()}) and {@code WALWriter.rotateIfNeeded} lines 226-234 (invokes the
 *       {@code "rotate"} hook before {@code segments.rotate()});</li>
 *   <li>{@code WALShard.appendAlwaysGroupCommit}/{@code drainAndCommitAsLeader} lines 795-908: the
 *       catch block only completes the in-flight token and rethrows; it never rolls back the
 *       physically appended bytes;</li>
 *   <li>{@code WALStorageEngine.putInternal} lines 61-82: a throwing WAL append never reaches
 *       {@code delegate.put(...)}, so the caller sees a failure while the log still holds the
 *       record.</li>
 * </ul>
 *
 * <p>Post-fix expectation: a failed, unacknowledged PUT must not appear when the WAL is replayed
 * after reopening the same directory.
 */
@Timeout(15)
class M1P1_02_WalFailedWriteReplayRedTest {

    @TempDir
    Path tempDir;

    @Test
    @Timeout(15)
    void alwaysForceFailureAfterPhysicalAppendMustNotResurrectUnackedPutOnReplay() throws Exception {
        Path walDir = tempDir.resolve("always-force-fail");
        WALConfig cfg = new WALConfig(walDir, 8L << 20, WALConfig.FsyncPolicy.ALWAYS, 1,
                WALConfig.IoMode.NIO, false);
        byte[] key = "m1p1-02-force-unacked".getBytes(StandardCharsets.UTF_8);
        byte[] value = "unacked-value-force".getBytes(StandardCharsets.UTF_8);
        AtomicBoolean forceFailureArmed = new AtomicBoolean(true);

        try (WALManager wal = new WALManager(cfg);
             MemTable live = MemTable.create(new MemoryManager(64L << 20))) {
            WALStorageEngine engine = new WALStorageEngine(wal, live);
            wal.setDiskIoHookForTesting(op -> {
                if (forceFailureArmed.get() && "force".equals(op)) {
                    throw new IOException("injected force failure after physical append");
                }
            });

            assertThatThrownBy(() -> engine.put(key, value))
                    .as("put must fail when ALWAYS fdatasync fails after the record was physically written")
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("injected force failure after physical append");
            assertThat(live.get(key))
                    .as("a put whose WAL append failed must not be applied to the live MemTable")
                    .isNull();

            // Disarm before close so cleanup cannot be masked by the injected fault.
            forceFailureArmed.set(false);
            wal.setDiskIoHookForTesting(null);
        }

        // The unacknowledged record is already in 000001.log: replay must not surface it as committed state.
        try (MemTable recovered = MemTable.create(new MemoryManager(64L << 20));
             WALManager reopened = new WALManager(cfg)) {
            reopened.recover(recovered);
            assertThat(recovered.get(key))
                    .as("WAL replay after a failed ALWAYS force must not resurrect the unacknowledged PUT")
                    .isNull();
        }
    }

    @Test
    @Timeout(15)
    void alwaysRotateFailureAfterPhysicalAppendMustNotResurrectUnackedPutOnReplay() throws Exception {
        Path walDir = tempDir.resolve("always-rotate-fail");
        // 1 KiB segment cap: the 2 KiB value below pushes currentSize >= maxSegmentBytes, so rotateIfNeeded()
        // is reached only after the record has been appended and fdatasync'd successfully.
        WALConfig cfg = new WALConfig(walDir, 1024L, WALConfig.FsyncPolicy.ALWAYS, 1,
                WALConfig.IoMode.NIO, false);
        byte[] key = "m1p1-02-rotate-unacked".getBytes(StandardCharsets.UTF_8);
        byte[] value = new byte[2048];
        Arrays.fill(value, (byte) 'R');
        AtomicBoolean rotateFailureArmed = new AtomicBoolean(true);

        try (WALManager wal = new WALManager(cfg);
             MemTable live = MemTable.create(new MemoryManager(64L << 20))) {
            WALStorageEngine engine = new WALStorageEngine(wal, live);
            wal.setDiskIoHookForTesting(op -> {
                if (rotateFailureArmed.get() && "rotate".equals(op)) {
                    throw new IOException("injected rotate failure after physical append");
                }
            });

            assertThatThrownBy(() -> engine.put(key, value))
                    .as("put must fail when the post-append segment rotation fails")
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("injected rotate failure after physical append");
            assertThat(live.get(key))
                    .as("a put whose WAL append failed must not be applied to the live MemTable")
                    .isNull();

            rotateFailureArmed.set(false);
            wal.setDiskIoHookForTesting(null);
        }

        try (MemTable recovered = MemTable.create(new MemoryManager(64L << 20));
             WALManager reopened = new WALManager(cfg)) {
            reopened.recover(recovered);
            assertThat(recovered.get(key))
                    .as("WAL replay after a failed post-append rotate must not resurrect the unacknowledged PUT")
                    .isNull();
        }
    }
}
