package io.tieringkv.storage.cold;

import io.tieringkv.storage.io.PosixFadviseNative;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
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
    private long lastOutputTombstoneCount;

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
        SSTableMeta finishedOutput = null;
        Throwable primaryFailure = null;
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
            ColdIoOptions.ColdFadviseMode outputFadvise =
                    config.coldFadviseMode() == ColdIoOptions.ColdFadviseMode.ALWAYS
                            ? ColdIoOptions.ColdFadviseMode.ALWAYS
                            : ColdIoOptions.ColdFadviseMode.OFF;
            try (SSTableWriter writer = new SSTableWriter(config.directory(), outputId,
                    bloomInsertions,
                    config.bloomBitsPerKey(), config.blockTargetBytes(),
                    config.formatOptions(), rateLimiter, outputFadvise)) {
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
                finishedOutput = writer.finish();
                this.lastOutputTombstoneCount = writer.tombstoneCount();
                return finishedOutput;
            }
        } catch (CompactionCancelledException cancelled) {
            primaryFailure = cancelled;
            throw cancelled;
        } catch (ClosedByInterruptException interruptedIo) {
            CompactionCancelledException cancelled = new CompactionCancelledException("compaction interrupted during disk I/O");
            primaryFailure = cancelled;
            throw cancelled;
        } catch (ColdCorruptionException corruption) {
            // ADR-0405（根治 Wave11D 中断抖动 #2）：FileChannel.read 遭线程中断抛出 ClosedByInterruptException
            // 被 DiskIterator 包装为 ColdCorruptionException，若为中断/取消态须准确还原为 CompactionCancelledException
            if (isCancellationCause(corruption)) {
                CompactionCancelledException cancelled = new CompactionCancelledException("compaction cancelled during block read");
                primaryFailure = cancelled;
                throw cancelled;
            }
            primaryFailure = corruption;
            throw corruption;
        } catch (IOException io) {
            if (isCancellationCause(io)) {
                CompactionCancelledException cancelled = new CompactionCancelledException("compaction cancelled during I/O");
                primaryFailure = cancelled;
                throw cancelled;
            }
            primaryFailure = io;
            throw io;
        } catch (RuntimeException | Error err) {
            primaryFailure = err;
            throw err;
        } finally {
            for (SSTableReader reader : readers) {
                try {
                    reader.close();
                } catch (IOException ex) {
                    // v7.3.3 M1-P2-06：已落盘输出表绝不可因输入 reader.close() 异常被吞掉而沦为孤儿 .sst；
                    // 若已有主异常则 addSuppressed 保留主因，否则仅记录不影响返回 finishedOutput
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(ex);
                    }
                }
                if (config.coldFadviseMode() != ColdIoOptions.ColdFadviseMode.OFF) {
                    PosixFadviseNative.adviseDontNeedFile(reader.path(), reader.meta().fileSize());
                }
            }
        }
    }

    /** 最近一次成功产出的输出 SSTable 内部墓碑数（dropTombstones=true 时恒为 0）。 */
    public long lastOutputTombstoneCount() {
        return lastOutputTombstoneCount;
    }

    private boolean isCancellationCause(Throwable err) {
        if ((cancelSignal != null && cancelSignal.getAsBoolean())
                || (rateLimiter != null && rateLimiter.isCancelled())
                || Thread.currentThread().isInterrupted()) {
            return true;
        }
        Throwable cursor = err;
        while (cursor != null) {
            if (cursor instanceof ClosedByInterruptException || cursor instanceof CompactionCancelledException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void checkNotCancelled() throws CompactionCancelledException {
        if ((cancelSignal != null && cancelSignal.getAsBoolean())
                || (rateLimiter != null && rateLimiter.isCancelled())
                || Thread.currentThread().isInterrupted()) {
            throw new CompactionCancelledException("compaction task cancelled");
        }
    }
}
