package io.tieringkv.storage.cold;

import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 3 storage P2 falsification tests for ColdStorageEngine & Manifest:
 * M1-P2-04 (adviseOldestOpenTablesDontNeedAsync skips false enqueue and advances prefix cursor),
 * M1-P2-05 (Manifest v3 persists tombstoneCount across restart while preserving v2 read compatibility).
 */
class Wave3ColdStorageP2FalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void m1_p2_04_adviseOldestAdvancesOffsetCursorAndStopsWhenEnqueueFails() throws Exception {
        Path dir = tempDir.resolve("cold-fadvise-cursor");
        ColdStorageEngine.Config cfg = new ColdStorageEngine.Config(
                dir, 1024 * 1024, 16, 10, 4096);
        try (ColdStorageEngine engine = new ColdStorageEngine(cfg)) {
            java.util.Random rng = new java.util.Random(42L);
            List<KeyValueEntry> batch = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                byte[] payload = new byte[4096];
                rng.nextBytes(payload);
                String k = String.format("k-%04d", i);
                batch.add(new KeyValueEntry(b(k), payload, 1L, 1L, -1L, i + 1L, false,
                        KeyValueEntry.sizeOf(b(k), payload)));
            }
            SSTableMeta meta = engine.writeTable(batch);
            assertThat(meta.fileSize()).isGreaterThan(131072L);

            record Call(boolean wholeFile, long offset, long length) {}
            List<Call> calls = new ArrayList<>();
            AtomicBoolean accept = new AtomicBoolean(false);

            // 1) When enqueue returns false, return 0 and do NOT advance cursor or inflate bytesEnqueued
            int rejected = engine.adviseOldestOpenTablesDontNeedAsync(65536L, (path, whole, off, len) -> {
                calls.add(new Call(whole, off, len));
                return accept.get();
            });
            assertThat(rejected).isZero();
            assertThat(calls).hasSize(1);
            assertThat(calls.get(0).offset()).isZero();

            // 2) Now allow enqueue: first tick advises [0, 65536), second tick advances to [65536, 131072)
            calls.clear();
            accept.set(true);
            int first = engine.adviseOldestOpenTablesDontNeedAsync(65536L, (path, whole, off, len) -> {
                calls.add(new Call(whole, off, len));
                return true;
            });
            int second = engine.adviseOldestOpenTablesDontNeedAsync(65536L, (path, whole, off, len) -> {
                calls.add(new Call(whole, off, len));
                return true;
            });
            assertThat(first).isEqualTo(1);
            assertThat(second).isEqualTo(1);
            assertThat(calls).hasSize(2);
            assertThat(calls.get(0).offset()).isZero();
            assertThat(calls.get(0).length()).isEqualTo(65536L);
            assertThat(calls.get(1).offset()).isEqualTo(65536L);
            assertThat(calls.get(1).length()).isEqualTo(65536L);
        }
    }

    @Test
    void m1_p2_05_tombstoneCountsSurviveRestartAndManifestV2RemainsReadable() throws Exception {
        Path dir = tempDir.resolve("cold-tombstones");
        ColdStorageEngine.Config cfg = new ColdStorageEngine.Config(
                dir, 1024 * 1024, 16, 10, 4096);
        try (ColdStorageEngine engine = new ColdStorageEngine(cfg)) {
            List<KeyValueEntry> entries = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                String k = String.format("live-%02d", i);
                entries.add(new KeyValueEntry(b(k), b("v"), 1L, 1L, -1L, 1L, false,
                        KeyValueEntry.sizeOf(b(k), b("v"))));
            }
            for (int i = 0; i < 20; i++) {
                String k = String.format("tomb-%02d", i);
                entries.add(new KeyValueEntry(b(k), null, 1L, 1L, -1L, 1L, true,
                        KeyValueEntry.sizeOf(b(k), null)));
            }
            SSTableMeta meta = engine.writeTable(entries);
            assertThat(meta.tombstoneCount()).isEqualTo(20L);
            assertThat(engine.trackedTombstoneCount()).isEqualTo(20L);
        }

        // Reopen: Manifest v3 must restore tombstoneCount=20 and liveCount estimation=10 (not 30!)
        Manifest.ManifestState state = Manifest.readState(dir);
        assertThat(state.tables()).hasSize(1);
        assertThat(state.tables().get(0).tombstoneCount()).isEqualTo(20L);

        try (ColdStorageEngine reopened = new ColdStorageEngine(cfg)) {
            assertThat(reopened.trackedTombstoneCount()).isEqualTo(20L);
            assertThat(reopened.liveCount()).isEqualTo(10L);
        }

        // Backward compatibility: legacy Manifest v2 without tombstoneCount still reads cleanly (defaults to 0)
        Path v2Dir = tempDir.resolve("manifest-v2-compat");
        SSTableMeta v2Meta = new SSTableMeta(1L, "00000001.sst", 5L, 128L, b("a"), b("z"));
        Manifest.writeV2ForTest(v2Dir, 7L, List.of(v2Meta));
        Manifest.ManifestState v2Read = Manifest.readState(v2Dir);
        assertThat(v2Read.clearEpoch()).isEqualTo(7L);
        assertThat(v2Read.tables()).hasSize(1);
        assertThat(v2Read.tables().get(0).tombstoneCount()).isZero();
    }
}
