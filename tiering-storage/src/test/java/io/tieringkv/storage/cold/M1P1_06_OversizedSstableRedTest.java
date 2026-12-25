package io.tieringkv.storage.cold;

import io.tieringkv.storage.memory.KeyValueEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * M1-P1-06 Red test (v7.3.2): asymmetric oversized-block handling.
 *
 * <p>SSTableWriter accepts a single entry whose Block v2 uncompressed body exceeds
 * {@link Block#MAX_UNCOMPRESSED_BLOCK_BYTES} (64 MiB) and persists it, while the read path
 * rejects the very same block with ColdCorruptionException. The post-fix contract asserted here
 * is that the writer rejects the oversized entry symmetrically inside {@code writeEntry}
 * (before {@code Block.encodeV2} allocates/copies the oversized block), so no unreadable SSTable
 * is ever produced.
 *
 * <p>Current v7.3.2: {@code writeEntry} and {@code finish} succeed; the stored block v2 header
 * declares uncompressedLen = 67108887 (&gt; 67108864), and {@code SSTableReader.get} throws
 * {@code ColdCorruptionException: invalid block v2 uncompressed length: 67108887}
 * (Block.java:960-963), which fails this test.
 */
@Timeout(15)
public class M1P1_06_OversizedSstableRedTest {

    private static final int VALUE_BYTES = 64 << 20; // 67,108,864 B = 64 MiB
    private static final int RESTART_INTERVAL = 8;
    private static final int BLOCK_TARGET_BYTES = 4096;
    private static final byte[] KEY = new byte[] {'k'};

    @Test
    @Timeout(15)
    void singleEntryOver64MiBBlockMustBeRejectedByWriterNotPersistedUnreadable(@TempDir Path dir) throws Exception {
        EncodeOutcome outcome = writeSingleOversizedEntry(dir);

        // Both the 64 MiB value and the 64 MiB encode buffer are garbage now; reclaim before the
        // read-path probe allocates its own 64 MiB block buffer (JVM ceiling is -Xmx256m).
        System.gc();
        Thread.sleep(50L);
        System.gc();

        if (outcome.rejection() == null) {
            assertThat(outcome.meta())
                    .as("M1-P1-06 fixture: current writer should have produced SSTable metadata for the accepted entry")
                    .isNotNull();
            Path sst = outcome.meta().path(dir);
            assertThat(sst).as("M1-P1-06 fixture: accepted oversized entry should have been persisted").exists();
            int storedUncompressedLen = readStoredV2UncompressedLen(sst);
            assertThat(storedUncompressedLen)
                    .as("M1-P1-06 fixture: persisted Block v2 header must declare an uncompressed body above the 64 MiB read limit")
                    .isGreaterThan(Block.MAX_UNCOMPRESSED_BLOCK_BYTES);
            String readFailure = probeRead(dir, outcome.meta(), KEY);
            fail("M1-P1-06: SSTableWriter accepted and persisted a single entry whose Block v2 uncompressed body exceeds 64 MiB "
                    + "(valueLength=" + VALUE_BYTES + " B, stored block v2 uncompressedLen=" + storedUncompressedLen
                    + " B, MAX_UNCOMPRESSED_BLOCK_BYTES=" + Block.MAX_UNCOMPRESSED_BLOCK_BYTES + " B, sst="
                    + outcome.meta().fileName() + ", sstSize=" + Files.size(sst) + " B); "
                    + "SSTableReader.get then rejected the persisted block: " + readFailure);
        }

        // Post-fix contract: rejected as an Exception inside writeEntry, before encoding, and nothing readable is persisted.
        assertThat(outcome.rejection())
                .as("M1-P1-06: an oversized single entry must be rejected by SSTableWriter with an Exception (never accepted, never Error/OOM)")
                .isInstanceOf(Exception.class);
        assertThat(outcome.stage())
                .as("M1-P1-06: rejection must happen in writeEntry before Block.encodeV2 allocates the oversized block; "
                        + "actual rejection=" + outcome.rejection())
                .isEqualTo("writeEntry");
        assertThat(outcome.meta())
                .as("M1-P1-06: rejected oversized entry must not yield SSTable metadata")
                .isNull();
        assertThat(dir.resolve("00000001.sst"))
                .as("M1-P1-06: rejected oversized entry must not leave a persisted .sst behind")
                .doesNotExist();
    }

    /**
     * Writes one v2/COMPRESSION_NONE entry with a 64 MiB value and captures whether the writer rejects it.
     * The large value and encode arrays stay local to this helper so they become collectible before reading.
     */
    private static EncodeOutcome writeSingleOversizedEntry(Path dir) throws IOException {
        byte[] value = new byte[VALUE_BYTES];
        value[0] = 0x11;
        value[value.length - 1] = 0x22;
        KeyValueEntry entry = KeyValueEntry.liveOwned(new byte[] {'k'}, value, 1_700_000_000_000L, -1L, 1L);
        value = null; // ownership transferred to the entry

        SstableFormatOptions options = SstableFormatOptions.v2(SstableFormatOptions.COMPRESSION_NONE, RESTART_INTERVAL);
        SSTableMeta meta = null;
        Exception rejection = null;
        String stage = null;
        try (SSTableWriter writer = new SSTableWriter(dir, 1L, 1, 10.0, BLOCK_TARGET_BYTES, options)) {
            try {
                writer.writeEntry(entry);
            } catch (Exception e) {
                // Expected post-fix: symmetric rejection before Block.encodeV2 allocates/copies the 64 MiB block.
                rejection = e;
                stage = "writeEntry";
            }
            if (rejection == null) {
                try {
                    meta = writer.finish();
                } catch (Exception e) {
                    rejection = e;
                    stage = "finish";
                }
            }
        }
        return new EncodeOutcome(meta, rejection, stage);
    }

    /** Opens the persisted SSTable and exercises the real read path, returning a short failure summary. */
    private static String probeRead(Path dir, SSTableMeta meta, byte[] key) {
        try (SSTableReader reader = SSTableReader.open(meta, dir)) {
            KeyValueEntry entry = reader.get(key);
            return "no exception; read returned "
                    + (entry == null ? "null" : "entry with valueLength=" + entry.value().length);
        } catch (Exception e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    /** Reads the 4-byte big-endian UNCOMPRESSED_LEN field at offset 19 of the first Block v2 header. */
    private static int readStoredV2UncompressedLen(Path sst) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(Block.HEADER_SIZE_V2).order(ByteOrder.BIG_ENDIAN);
        try (FileChannel channel = FileChannel.open(sst, StandardOpenOption.READ)) {
            long position = 0L;
            while (header.hasRemaining()) {
                int read = channel.read(header, position);
                if (read < 0) {
                    break;
                }
                position += read;
            }
        }
        if (header.position() < Block.HEADER_SIZE_V2
                || header.getInt(0) != Block.MAGIC
                || header.get(4) != Block.VERSION_V2) {
            return -1;
        }
        return header.getInt(19);
    }

    private record EncodeOutcome(SSTableMeta meta, Exception rejection, String stage) {
    }
}
