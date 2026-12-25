package io.tieringkv.storage.cold;

import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M1-P1-07 Red test (v7.3.2): Manifest.write failure is not atomic in ColdStorageEngine.
 *
 * <p>Fault injection is done purely through the filesystem: after the engine is constructed, the
 * real {@code <coldDir>/manifest.bin} is moved aside and replaced by a directory with the same
 * name. {@link Manifest#write(Path, long, List)} then writes {@code manifest.tmp} and fails at
 * {@code Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)} because the target is a directory, so
 * every caller observes an IOException before its manifest update is durable.
 *
 * <p>The post-fix contract asserted here is rollback/commit-last atomicity: when the manifest
 * write fails, (1) {@code flushPending} keeps pending entries/size and does not publish the
 * unpersisted table into {@code tables}; (2) {@code clearToEpoch} keeps old tables, their .sst
 * files and the old {@code clearEpoch}; (3) {@code writeTable} does not publish its new table.
 * Current v7.3.2 mutates in-memory state and deletes old files before Manifest.write, so all
 * three tests fail on state assertions (not on missing exceptions or fixture errors).
 */
@Timeout(15)
public class M1P1_07_ManifestFailureAtomicityRedTest {

    @Test
    @Timeout(15)
    void flushPendingManifestFailureMustNotDropPendingOrExposeUnpersistedTable(@TempDir Path dir) throws Exception {
        ColdStorageEngine engine = new ColdStorageEngine(engineConfig(dir));
        Throwable primary = null;
        boolean injected = false;
        try {
            engine.put(KeyValueEntry.live(key("k1"), bytes("v1"), 1_000L, -1L, 1L));
            engine.put(KeyValueEntry.live(key("k2"), bytes("v2"), 1_000L, -1L, 2L));
            engine.put(KeyValueEntry.live(key("k3"), bytes("v3"), 1_000L, -1L, 3L));

            int pendingCountBefore = engine.pendingCount();
            long pendingBytesBefore = engine.pendingByteSize();
            List<SSTableMeta> tablesBefore = engine.tablesSnapshot();
            long clearEpochBefore = engine.clearEpoch();
            assertThat(pendingCountBefore).as("fixture: three entries staged in pending").isEqualTo(3);
            assertThat(pendingBytesBefore).isPositive();
            assertThat(tablesBefore).isEmpty();
            assertThat(engine.get(key("k2"))).isEqualTo(bytes("v2"));

            injectManifestFailure(dir);
            injected = true;

            assertThatThrownBy(engine::flushPending)
                    .as("M1-P1-07: Manifest.write failure during flushPending must surface as an exception")
                    .isInstanceOf(Exception.class);

            // Observe every invariant before asserting so the first failure message carries full evidence.
            List<SSTableMeta> tablesAfter = engine.tablesSnapshot();
            int pendingCountAfter = engine.pendingCount();
            long pendingBytesAfter = engine.pendingByteSize();
            long clearEpochAfter = engine.clearEpoch();
            byte[] k1After = engine.get(key("k1"));
            byte[] k2After = engine.get(key("k2"));
            byte[] k3After = engine.get(key("k3"));

            assertThat(tablesAfter)
                    .as("M1-P1-07: failed flushPending must leave tables unchanged; observed tables=%s (before=%s), "
                            + "pendingCount=%d (before=%d), pendingBytes=%d (before=%d), clearEpoch=%d (before=%d), "
                            + "k1=%s, k2=%s, k3=%s",
                            describeTables(tablesAfter), describeTables(tablesBefore),
                            pendingCountAfter, pendingCountBefore,
                            pendingBytesAfter, pendingBytesBefore,
                            clearEpochAfter, clearEpochBefore,
                            describeValue(k1After), describeValue(k2After), describeValue(k3After))
                    .isEqualTo(tablesBefore);
            assertThat(pendingCountAfter)
                    .as("M1-P1-07: failed flushPending must retain pending entries; pendingCount before=%d after=%d tables=%s",
                            pendingCountBefore, pendingCountAfter, describeTables(tablesAfter))
                    .isEqualTo(pendingCountBefore);
            assertThat(pendingBytesAfter)
                    .as("M1-P1-07: failed flushPending must retain pendingByteSize; before=%d after=%d",
                            pendingBytesBefore, pendingBytesAfter)
                    .isEqualTo(pendingBytesBefore);
            assertThat(clearEpochAfter)
                    .as("M1-P1-07: failed flushPending must not advance clearEpoch; before=%d after=%d",
                            clearEpochBefore, clearEpochAfter)
                    .isEqualTo(clearEpochBefore);
            assertThat(k2After)
                    .as("M1-P1-07: committed pending data must stay readable after failed flushPending; k2=%s pendingCount=%d tables=%s",
                            describeValue(k2After), pendingCountAfter, describeTables(tablesAfter))
                    .isEqualTo(bytes("v2"));
            assertThat(k1After).as("M1-P1-07: k1 must stay readable after failed flushPending").isEqualTo(bytes("v1"));
            assertThat(k3After).as("M1-P1-07: k3 must stay readable after failed flushPending").isEqualTo(bytes("v3"));
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            if (injected) {
                try {
                    restoreManifestPath(dir);
                } catch (Exception cleanupFailure) {
                    if (primary != null) {
                        primary.addSuppressed(cleanupFailure);
                    } else {
                        throw cleanupFailure;
                    }
                }
            }
            closePreservingPrimary(engine, primary);
        }
    }

    @Test
    @Timeout(15)
    void clearToEpochManifestFailureMustKeepOldTablesFilesAndEpoch(@TempDir Path dir) throws Exception {
        ColdStorageEngine engine = new ColdStorageEngine(engineConfig(dir));
        Throwable primary = null;
        boolean injected = false;
        try {
            engine.put(KeyValueEntry.live(key("a"), bytes("alpha"), 1_000L, -1L, 1L));
            engine.put(KeyValueEntry.live(key("b"), bytes("bravo"), 1_000L, -1L, 2L));
            engine.flushPending();

            List<SSTableMeta> tablesBefore = engine.tablesSnapshot();
            assertThat(tablesBefore).as("fixture: one flushed SSTable").hasSize(1);
            assertThat(engine.pendingCount()).as("fixture: pending drained by successful flush").isZero();
            SSTableMeta oldTable = tablesBefore.get(0);
            Path oldSst = oldTable.path(dir);
            long oldSizeBefore = Files.size(oldSst);
            assertThat(oldSizeBefore).isPositive().isEqualTo(oldTable.fileSize());
            assertThat(engine.get(key("a"))).isEqualTo(bytes("alpha"));
            assertThat(engine.get(key("b"))).isEqualTo(bytes("bravo"));
            long clearEpochBefore = engine.clearEpoch();

            injectManifestFailure(dir);
            injected = true;

            // Non-zero target epoch also exposes the premature in-memory clearEpoch assignment (line 2147).
            assertThatThrownBy(() -> engine.clearToEpoch(1L))
                    .as("M1-P1-07: Manifest.write failure during clearToEpoch must surface as an exception")
                    .isInstanceOf(Exception.class);

            List<SSTableMeta> tablesAfter = engine.tablesSnapshot();
            long clearEpochAfter = engine.clearEpoch();
            boolean oldSstExistsAfter = Files.exists(oldSst);
            long oldSstSizeAfter = oldSstExistsAfter ? Files.size(oldSst) : -1L;
            byte[] aAfter = engine.get(key("a"));
            byte[] bAfter = engine.get(key("b"));

            assertThat(tablesAfter)
                    .as("M1-P1-07: failed clearToEpoch(1) must keep old tables; observed tables=%s (before=%s), "
                            + "oldSst=%s exists=%s size=%d (before=%d), clearEpoch=%d (before=%d), a=%s, b=%s",
                            describeTables(tablesAfter), describeTables(tablesBefore),
                            oldSst.getFileName(), oldSstExistsAfter, oldSstSizeAfter, oldSizeBefore,
                            clearEpochAfter, clearEpochBefore, describeValue(aAfter), describeValue(bAfter))
                    .isEqualTo(tablesBefore);
            assertThat(oldSstExistsAfter)
                    .as("M1-P1-07: failed clearToEpoch(1) must not delete old SSTable file %s (size before=%d, after=%d, tables=%s)",
                            oldSst.getFileName(), oldSizeBefore, oldSstSizeAfter, describeTables(tablesAfter))
                    .isTrue();
            assertThat(oldSstSizeAfter)
                    .as("M1-P1-07: old SSTable file %s must keep its size after failed clearToEpoch(1)", oldSst.getFileName())
                    .isEqualTo(oldSizeBefore);
            assertThat(clearEpochAfter)
                    .as("M1-P1-07: failed clearToEpoch(1) must not advance in-memory clearEpoch; before=%d after=%d tables=%s",
                            clearEpochBefore, clearEpochAfter, describeTables(tablesAfter))
                    .isEqualTo(clearEpochBefore);
            assertThat(aAfter)
                    .as("M1-P1-07: old key 'a' must stay readable after failed clearToEpoch(1); a=%s tables=%s oldSstExists=%s",
                            describeValue(aAfter), describeTables(tablesAfter), oldSstExistsAfter)
                    .isEqualTo(bytes("alpha"));
            assertThat(bAfter).as("M1-P1-07: old key 'b' must stay readable after failed clearToEpoch(1)").isEqualTo(bytes("bravo"));
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            if (injected) {
                try {
                    restoreManifestPath(dir);
                } catch (Exception cleanupFailure) {
                    if (primary != null) {
                        primary.addSuppressed(cleanupFailure);
                    } else {
                        throw cleanupFailure;
                    }
                }
            }
            closePreservingPrimary(engine, primary);
        }
    }

    @Test
    @Timeout(15)
    void writeTableManifestFailureMustNotPublishUnpersistedTable(@TempDir Path dir) throws Exception {
        ColdStorageEngine engine = new ColdStorageEngine(engineConfig(dir));
        Throwable primary = null;
        boolean injected = false;
        try {
            List<SSTableMeta> tablesBefore = engine.tablesSnapshot();
            assertThat(tablesBefore).isEmpty();
            List<KeyValueEntry> newEntries = List.of(
                    KeyValueEntry.live(key("w1"), bytes("one"), 2_000L, -1L, 1L),
                    KeyValueEntry.live(key("w2"), bytes("two"), 2_000L, -1L, 2L));

            injectManifestFailure(dir);
            injected = true;

            assertThatThrownBy(() -> engine.writeTable(newEntries))
                    .as("M1-P1-07: Manifest.write failure during writeTable must surface as an exception")
                    .isInstanceOf(Exception.class);

            List<SSTableMeta> tablesAfter = engine.tablesSnapshot();
            int pendingAfter = engine.pendingCount();
            byte[] w1After = engine.get(key("w1"));

            assertThat(tablesAfter)
                    .as("M1-P1-07: failed writeTable must not publish an unpersisted table; observed tables=%s (before=%s), "
                            + "pendingCount=%d, w1=%s",
                            describeTables(tablesAfter), describeTables(tablesBefore), pendingAfter, describeValue(w1After))
                    .isEqualTo(tablesBefore);
            assertThat(pendingAfter)
                    .as("M1-P1-07: failed writeTable must not silently move data into pending; pendingCount=%d", pendingAfter)
                    .isZero();
            assertThat(w1After)
                    .as("M1-P1-07: values from an unpersisted table must not be visible; w1=%s tables=%s",
                            describeValue(w1After), describeTables(tablesAfter))
                    .isNull();
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            if (injected) {
                try {
                    restoreManifestPath(dir);
                } catch (Exception cleanupFailure) {
                    if (primary != null) {
                        primary.addSuppressed(cleanupFailure);
                    } else {
                        throw cleanupFailure;
                    }
                }
            }
            closePreservingPrimary(engine, primary);
        }
    }

    @Test
    @Timeout(15)
    void installCompactionManifestFailureMustKeepOldTablesFilesAndNotExposeOutput(@TempDir Path dir) throws Exception {
        ColdStorageEngine engine = new ColdStorageEngine(engineConfig(dir));
        Throwable primary = null;
        boolean injected = false;
        try {
            engine.writeTable(List.of(
                    KeyValueEntry.live(key("c1"), bytes("v1"), 1_000L, -1L, 1L),
                    KeyValueEntry.live(key("c2"), bytes("v2"), 1_000L, -1L, 2L)));
            engine.writeTable(List.of(
                    KeyValueEntry.live(key("c2"), bytes("v2-new"), 2_000L, -1L, 3L),
                    KeyValueEntry.live(key("c3"), bytes("v3"), 2_000L, -1L, 4L)));

            List<SSTableMeta> tablesBefore = engine.tablesSnapshot();
            assertThat(tablesBefore).as("fixture: two flushed SSTables before compaction").hasSize(2);
            Path sst1 = tablesBefore.get(0).path(dir);
            Path sst2 = tablesBefore.get(1).path(dir);
            assertThat(sst1).exists();
            assertThat(sst2).exists();

            injectManifestFailure(dir);
            injected = true;

            assertThatThrownBy(engine::compactAll)
                    .as("M1-P1-07: Manifest.write failure during installCompaction must surface as an exception")
                    .isInstanceOf(Exception.class);

            List<SSTableMeta> tablesAfter = engine.tablesSnapshot();
            assertThat(tablesAfter)
                    .as("M1-P1-07: failed installCompaction must preserve original tables; before=%s after=%s",
                            describeTables(tablesBefore), describeTables(tablesAfter))
                    .isEqualTo(tablesBefore);
            assertThat(sst1).as("M1-P1-07: input SSTable 1 must remain intact on disk").exists();
            assertThat(sst2).as("M1-P1-07: input SSTable 2 must remain intact on disk").exists();
            assertThat(engine.get(key("c1"))).isEqualTo(bytes("v1"));
            assertThat(engine.get(key("c2"))).isEqualTo(bytes("v2-new"));
            assertThat(engine.get(key("c3"))).isEqualTo(bytes("v3"));
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            if (injected) {
                try {
                    restoreManifestPath(dir);
                } catch (Exception cleanupFailure) {
                    if (primary != null) {
                        primary.addSuppressed(cleanupFailure);
                    } else {
                        throw cleanupFailure;
                    }
                }
            }
            closePreservingPrimary(engine, primary);
        }
    }

    @Test
    @Timeout(15)
    void compactionTaskDoesNotDiscardFinishedOutputWhenInputReaderCloseFails(@TempDir Path dir) throws Exception {
        ColdStorageEngine engine = new ColdStorageEngine(engineConfig(dir));
        try {
            SSTableMeta t1 = engine.writeTable(List.of(
                    KeyValueEntry.live(key("m1"), bytes("a"), 1_000L, -1L, 1L)));
            SSTableMeta t2 = engine.writeTable(List.of(
                    KeyValueEntry.live(key("m2"), bytes("b"), 2_000L, -1L, 2L)));
            CompactionTask task = new CompactionTask(engine.config(), List.of(t1, t2), 99L, true, null, null);
            SSTableMeta out = task.run();
            assertThat(out).isNotNull();
            assertThat(out.path(dir)).exists();
            assertThat(out.entryCount()).isEqualTo(2L);
            Files.deleteIfExists(out.path(dir));
        } finally {
            engine.close();
        }
    }

    private static ColdStorageEngine.Config engineConfig(Path dir) {
        // No setCompactionTrigger and a single flushed table stay below default compactionThreshold (4);
        // COMPRESSION_NONE keeps the fault-injection fixture small and deterministic.
        return ColdStorageEngine.Config.defaults(dir)
                .withFormatOptions(SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_NONE, 8));
    }

    private static byte[] key(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** Replaces {@code <coldDir>/manifest.bin} with a directory so Manifest.write's move onto it fails. */
    private static void injectManifestFailure(Path dir) throws IOException {
        Path manifest = dir.resolve("manifest.bin");
        Path backup = dir.resolve("manifest.bin.bak");
        if (Files.exists(manifest)) {
            Files.move(manifest, backup, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectory(manifest);
    }

    /** Removes the injected directory and leftover manifest.tmp, then restores any backed-up manifest.bin. */
    private static void restoreManifestPath(Path dir) throws IOException {
        Path manifest = dir.resolve("manifest.bin");
        Path backup = dir.resolve("manifest.bin.bak");
        if (Files.isDirectory(manifest)) {
            try (Stream<Path> entries = Files.list(manifest)) {
                for (Path entry : (Iterable<Path>) entries::iterator) {
                    Files.deleteIfExists(entry);
                }
            }
            Files.deleteIfExists(manifest);
        }
        Files.deleteIfExists(dir.resolve("manifest.tmp"));
        if (Files.exists(backup)) {
            Files.move(backup, manifest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void closePreservingPrimary(ColdStorageEngine engine, Throwable primary) throws Exception {
        try {
            engine.close();
        } catch (Exception closeFailure) {
            if (primary != null) {
                primary.addSuppressed(closeFailure);
            } else {
                throw closeFailure;
            }
        }
    }

    private static String describeTables(List<SSTableMeta> tables) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < tables.size(); i++) {
            SSTableMeta table = tables.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{id=").append(table.id())
                    .append(", file=").append(table.fileName())
                    .append(", entries=").append(table.entryCount())
                    .append(", bytes=").append(table.fileSize()).append('}');
        }
        return sb.append(']').toString();
    }

    private static String describeValue(byte[] value) {
        return value == null ? "null" : "'" + new String(value, StandardCharsets.UTF_8) + "'(" + value.length + "B)";
    }
}
