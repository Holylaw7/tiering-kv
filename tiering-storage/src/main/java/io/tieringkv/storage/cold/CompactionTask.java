package io.tieringkv.storage.cold;

import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** 合并任务（ADR-0019 / v6.5.1 P1-04 / Wave 11D）：latest-wins；支持 64 KiB 令牌桶限速与毫秒级取消退出。 */
public final class CompactionTask {

    private static final int CANCEL_CHECK_INTERVAL = 256;

    private final ColdStorageEngine.Config config;
    private final List<SSTableMeta> inputs;
    private final long outputId;
    private final boolean dropTombstones;
    private final CompactionRateLimiter rateLimiter;
    private final BooleanSupplier cancelSignal;

    public CompactionTask(ColdStorageEngine.Config config, List<SSTableMeta> inputs, long outputId) {
        this(config, inputs, outputId, true, null, null);
    }

    public CompactionTask(
            ColdStorageEngine.Config config,
            List<SSTableMeta> inputs,
            long outputId,
            boolean dropTombstones) {
        this(config, inputs, outputId, dropTombstones, null, null);
    }

    public CompactionTask(
            ColdStorageEngine.Config config,
            List<SSTableMeta> inputs,
            long outputId,
            boolean dropTombstones,
            CompactionRateLimiter rateLimiter,
            BooleanSupplier cancelSignal) {
        this.config = config;
        this.inputs = inputs;
        this.outputId = outputId;
        this.dropTombstones = dropTombstones;
        this.rateLimiter = rateLimiter;
        this.cancelSignal = cancelSignal;
    }

    public SSTableMeta run() throws IOException {
        long expectedEntries = inputs.stream().mapToLong(SSTableMeta::entryCount).sum();
        int bloomInsertions = (int) Math.max(1L, Math.min(expectedEntries, Integer.MAX_VALUE));
        List<SSTableReader> readers = new ArrayList<>(inputs.size());
        try {
            List<MergingIterator.Source> sources = new ArrayList<>(inputs.size());
            for (int i = 0; i < inputs.size(); i++) {
                SSTableReader reader = SSTableReader.open(
                        inputs.get(i), config.directory(), config.coldFadviseMode());
                readers.add(reader);
                sources.add(new MergingIterator.Source(reader.iterator(), i));
            }
            MergingIterator merged = new MergingIterator(sources);
            long now = System.currentTimeMillis();
            checkNotCancelled();
            try (SSTableWriter writer = new SSTableWriter(config.directory(), outputId,
                    bloomInsertions,
                    config.bloomBitsPerKey(), config.blockTargetBytes(),
                    config.formatOptions(), rateLimiter, config.coldFadviseMode())) {
                long scanned = 0L;
                while (merged.hasNext()) {
                    if ((++scanned & (CANCEL_CHECK_INTERVAL - 1)) == 0L) {
                        checkNotCancelled();
                    }
                    KeyValueEntry entry = merged.next();
                    if (entry.deleted()) {
                        if (dropTombstones) {
                            continue;
                        }
                        writer.writeEntry(entry);
                        continue;
                    }
                    if (entry.isExpired(now)) {
                        if (dropTombstones) {
                            continue;
                        }
                        // 非底层合并：将过期键转为墓碑保留，防止更深层旧值复活
                        writer.writeEntry(KeyValueEntry.tombstone(entry.key(), now, entry.version()));
                        continue;
                    }
                    writer.writeEntry(entry);
                }
                checkNotCancelled();
                return writer.finish();
            }
        } finally {
            IOException firstErr = null;
            for (SSTableReader reader : readers) {
                try {
                    reader.close();
                } catch (IOException ex) {
                    if (firstErr == null) {
                        firstErr = ex;
                    } else {
                        firstErr.addSuppressed(ex);
                    }
                }
                if (config.coldFadviseMode() != ColdIoOptions.ColdFadviseMode.OFF) {
                    PosixFadviseNative.adviseDontNeedFile(reader.path(), reader.meta().fileSize());
                }
            }
            if (firstErr != null) {
                throw firstErr;
            }
        }
    }

    private void checkNotCancelled() throws CompactionCancelledException {
        if ((cancelSignal != null && cancelSignal.getAsBoolean())
                || (rateLimiter != null && rateLimiter.isCancelled())
                || Thread.currentThread().isInterrupted()) {
            throw new CompactionCancelledException("compaction task cancelled");
        }
    }
}
