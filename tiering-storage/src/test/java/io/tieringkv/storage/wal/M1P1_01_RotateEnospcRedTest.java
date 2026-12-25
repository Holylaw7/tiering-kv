package io.tieringkv.storage.wal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M1-P1-01 Red tests: {@link SegmentManager#rotate()} closes the current segment BEFORE opening
 * the next one. When opening the next segment fails (ENOSPC / unusable path), the shard is left
 * with an already-closed segment as {@code current}; the next EVERY_SEC tick then NPEs in
 * {@link LogSegment#force()} (channel == null), kills the "wal-fsync" daemon thread and leaves
 * the background error latch stuck forever.
 *
 * <p>Fault injection is deterministic and mock-free: the next segment path (000002.log) is
 * created as a directory, so {@link LogSegment#openOrCreate} fails with a real IOException.
 *
 * <p>Post-fix expectations asserted here:
 * <ul>
 *   <li>a failed rotate keeps the previous segment open, current and usable (flush / append /
 *       force), and a retry after the blocker is removed succeeds;</li>
 *   <li>the "wal-fsync" thread survives the single-shard failure and the error latch self-heals
 *       so appends are accepted again.</li>
 * </ul>
 */
@Timeout(15)
class M1P1_01_RotateEnospcRedTest {

    @TempDir
    Path tempDir;

    private static WALConfig config(Path walDir) {
        return new WALConfig(walDir, 1_048_576L, WALConfig.FsyncPolicy.EVERY_SEC, 1,
                WALConfig.IoMode.NIO, false);
    }

    private static void appendRecord(WALManager wal, String key, String value) {
        wal.append(WALEntry.put(System.currentTimeMillis(),
                key.getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8),
                -1L, 1L));
    }

    /** Makes the next segment (000002.log) a directory so openOrCreate() fails with a real IOException. */
    private static Path blockNextSegment(Path walDir) throws IOException {
        Path blocker = walDir.resolve("000002.log");
        Files.createDirectory(blocker);
        return blocker;
    }

    private static void closeQuietly(WALManager wal) {
        try {
            wal.close();
        } catch (Exception ignored) {
            // Never let cleanup mask the primary Red assertion failure.
        }
    }

    private static Set<Thread> liveFlusherThreads() {
        Set<Thread> result = new HashSet<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if ("wal-fsync".equals(t.getName()) && t.isAlive()) {
                result.add(t);
            }
        }
        return result;
    }

    private static Thread awaitNewFlusherThread(Set<Thread> before, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (true) {
            for (Thread t : liveFlusherThreads()) {
                if (!before.contains(t)) {
                    return t;
                }
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            Thread.sleep(10L);
        }
    }

    private static boolean awaitCondition(BooleanSupplier condition, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(25L);
        }
        return condition.getAsBoolean();
    }

    /**
     * M1-P1-01 (a): a failed rotate must leave the old segment as the live current segment,
     * still flushable and writable; retrying rotate after the blocker is removed must succeed.
     * On buggy v7.3.2 the current segment is already closed, so flushAndForce() dies with an NPE
     * from LogSegment.force() (channel == null).
     */
    @Test
    @Timeout(15)
    void failedRotateMustLeaveOldSegmentCurrentAndUsable() throws Exception {
        Path walDir = tempDir.resolve("old-segment-usable");
        WALManager wal = new WALManager(config(walDir));
        try {
            appendRecord(wal, "k1", "v1");
            assertThat(wal.position().sequence()).isEqualTo(1L);

            Path blocker = blockNextSegment(walDir);
            assertThatThrownBy(wal::rotate)
                    .as("rotate must report the failed next-segment open as WalWriteException")
                    .isInstanceOf(WalWriteException.class);

            assertThat(wal.position().sequence())
                    .as("a failed rotate must not leave an advanced/closed current segment behind")
                    .isEqualTo(1L);
            assertThat(walDir.resolve("000001.log"))
                    .as("the old segment file must still exist after the failed rotate")
                    .exists();

            // Buggy v7.3.2: current is the already-closed 000001 segment while writer.dirty is true,
            // so flushAndForce() -> LogSegment.force() sees channel == null and throws NPE.
            assertThatCode(wal::flushAndForce)
                    .as("after a failed rotate the old current segment must still be open and flushable")
                    .doesNotThrowAnyException();

            assertThatCode(() -> {
                appendRecord(wal, "k2", "v2");
                wal.flushAndForce();
            }).as("after a failed rotate the old current segment must keep accepting and flushing writes")
                    .doesNotThrowAnyException();

            // Buggy v7.3.2: re-entry dies in current.forceMetadata() with an NPE on the null channel.
            Files.delete(blocker);
            assertThatCode(wal::rotate)
                    .as("retrying rotate after removing the blocking path must succeed")
                    .doesNotThrowAnyException();

            assertThat(wal.position().sequence())
                    .as("a successful retry must advance to a new segment")
                    .isGreaterThan(1L);
            assertThatCode(() -> {
                appendRecord(wal, "k3", "v3");
                wal.flushAndForce();
            }).as("the segment opened by the retried rotate must accept and flush writes")
                    .doesNotThrowAnyException();
        } finally {
            closeQuietly(wal);
        }
    }

    /**
     * M1-P1-01 (a) retry-only witness: after a failed rotate the very next rotate() must reopen
     * from a clean current-segment state once the blocking path is removed. On buggy v7.3.2 the
     * retry immediately throws NPE in current.forceMetadata() because current was closed.
     */
    @Test
    @Timeout(15)
    void rotateRetryAfterBlockerRemovedMustSucceed() throws Exception {
        Path walDir = tempDir.resolve("rotate-retry");
        WALManager wal = new WALManager(config(walDir));
        try {
            appendRecord(wal, "k1", "v1");
            Path blocker = blockNextSegment(walDir);
            assertThatThrownBy(wal::rotate)
                    .as("first rotate must fail because 000002.log is a directory")
                    .isInstanceOf(WalWriteException.class);

            Files.delete(blocker);
            assertThatCode(wal::rotate)
                    .as("the next rotate() after the open failure must not reuse a closed current segment")
                    .doesNotThrowAnyException();
            assertThat(wal.position().sequence()).isGreaterThan(1L);

            wal.flushAndForce();
            appendRecord(wal, "k2", "v2");
            wal.flushAndForce();
            assertThat(wal.position().sequence()).isGreaterThan(1L);
        } finally {
            closeQuietly(wal);
        }
    }

    /**
     * M1-P1-01 (b): the EVERY_SEC "wal-fsync" daemon thread must survive a single-shard rotate
     * failure instead of dying on an uncaught RuntimeException (NPE in LogSegment.force()), and after
     * the flusher recovers it must clear the background error latch so appends are accepted again.
     */
    @Test
    @Timeout(15)
    void walFsyncThreadMustSurviveRotateFailureAndRecover() throws Exception {
        Path walDir = tempDir.resolve("flusher-survival");
        Set<Thread> before = liveFlusherThreads();
        WALManager wal = new WALManager(config(walDir));
        try {
            Thread flusher = awaitNewFlusherThread(before, 2_000L);
            assertThat(flusher)
                    .as("WALManager(EVERY_SEC) must start a live thread named 'wal-fsync'")
                    .isNotNull();

            appendRecord(wal, "k1", "v1");
            blockNextSegment(walDir);
            assertThatThrownBy(wal::rotate)
                    .as("rotate must fail because 000002.log is a directory")
                    .isInstanceOf(WalWriteException.class);

            // Let at least two 500 ms EVERY_SEC ticks run. Buggy v7.3.2: the first tick enters
            // flushQuietly() -> writer.force() -> LogSegment.force() NPE and the thread dies.
            awaitCondition(() -> !flusher.isAlive(), 2_500L);

            assertAll("wal-fsync must survive a single-shard rotate failure and self-heal",
                    () -> assertThat(flusher.isAlive())
                            .as("wal-fsync thread died after its EVERY_SEC tick hit the closed current segment")
                            .isTrue(),
                    () -> assertThatCode(() -> appendRecord(wal, "k2", "v2"))
                            .as("appends must be accepted again after the flusher recovers and clears the error latch")
                            .doesNotThrowAnyException());

            assertThat(flusher.isAlive())
                    .as("wal-fsync must remain alive after recovery")
                    .isTrue();
        } finally {
            closeQuietly(wal);
        }
    }
}
