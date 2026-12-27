package io.tieringkv.storage.wal;

import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * WAL 写入器（ADR-0014 / B3 Group Commit / v6.5.0 堆外直写与 fsync 耗时观测）：
 * 负责记录编码、零拷贝整批段追加与 fsync 策略执行。
 */
public final class WALWriter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(WALWriter.class);
    public static final String SYSPROP_SLOW_FSYNC_MS = "tieringkv.wal.slow-fsync-ms";
    private static final long DEFAULT_SLOW_FSYNC_MS = 200L;
    private static final long SLOW_FSYNC_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);
    private static final AtomicLong LAST_SLOW_FSYNC_LOG_NANOS = new AtomicLong(0L);
    private static final AtomicLong SUPPRESSED_SLOW_FSYNC_LOGS = new AtomicLong(0L);
    /** 类初始化期一次性解析并缓存的默认慢 fsync 阈值（纳秒），热路径零 System.getProperty 查找（Hotfix F-11）。 */
    private static volatile long defaultSlowFsyncThresholdNanos =
            parseSlowFsyncThresholdNanos(System.getProperty(SYSPROP_SLOW_FSYNC_MS));

    /** 同包测试故障/慢盘注入钩子（默认 null，生产热路径零开销）。 */
    @FunctionalInterface
    interface DiskIoHook {
        void beforeIo(String operation) throws IOException;
    }

    private final SegmentManager segments;
    private volatile WALConfig.FsyncPolicy fsyncPolicy;
    private volatile DiskIoHook diskIoHook;
    private volatile long slowFsyncThresholdNanos;
    private long lastForceMillis;
    /** 自上次 force 以来是否有新写入（TD-106）：空闲时跳过无意义的 fsync。 */
    private volatile boolean dirty;
    private final LongAdder bytesWritten = new LongAdder();
    private final LongAdder fsyncCount = new LongAdder();
    private final LongAdder fsyncTotalNanos = new LongAdder();
    private final AtomicLong fsyncMaxNanos = new AtomicLong();
    private final WalFsyncLatencyWindow fsyncLatencyWindow;

    public WALWriter(SegmentManager segments, WALConfig.FsyncPolicy fsyncPolicy) {
        this(segments, fsyncPolicy, new WalFsyncLatencyWindow());
    }

    public WALWriter(
            SegmentManager segments,
            WALConfig.FsyncPolicy fsyncPolicy,
            WalFsyncLatencyWindow fsyncLatencyWindow) {
        this(segments, fsyncPolicy, fsyncLatencyWindow, null);
    }

    WALWriter(
            SegmentManager segments,
            WALConfig.FsyncPolicy fsyncPolicy,
            WalFsyncLatencyWindow fsyncLatencyWindow,
            Supplier<String> slowFsyncPropertySupplier) {
        this.segments = segments;
        this.fsyncPolicy = fsyncPolicy;
        this.fsyncLatencyWindow = fsyncLatencyWindow == null ? new WalFsyncLatencyWindow() : fsyncLatencyWindow;
        this.slowFsyncThresholdNanos = slowFsyncPropertySupplier == null
                ? defaultSlowFsyncThresholdNanos
                : parseSlowFsyncThresholdNanos(slowFsyncPropertySupplier.get());
    }

    /** 显式刷新类默认慢 fsync 阈值缓存（仅在运维或测试更新系统属性后按需调用，不进入 fsync 热路径）。 */
    public static void refreshDefaultSlowFsyncThreshold() {
        defaultSlowFsyncThresholdNanos = parseSlowFsyncThresholdNanos(System.getProperty(SYSPROP_SLOW_FSYNC_MS));
    }

    public static long defaultSlowFsyncThresholdNanos() {
        return defaultSlowFsyncThresholdNanos;
    }

    public long slowFsyncThresholdNanos() {
        return slowFsyncThresholdNanos;
    }

    public void setSlowFsyncThresholdMillis(long thresholdMillis) {
        this.slowFsyncThresholdNanos = thresholdMillis < 0L
                ? TimeUnit.MILLISECONDS.toNanos(DEFAULT_SLOW_FSYNC_MS)
                : TimeUnit.MILLISECONDS.toNanos(thresholdMillis);
    }

    public WALConfig.FsyncPolicy fsyncPolicy() {
        return fsyncPolicy;
    }

    void setDiskIoHook(DiskIoHook diskIoHook) {
        this.diskIoHook = diskIoHook;
    }

    private void invokeIoHook(String operation) throws IOException {
        DiskIoHook hook = this.diskIoHook;
        if (hook != null) {
            hook.beforeIo(operation);
        }
    }

    public void setFsyncPolicy(WALConfig.FsyncPolicy fsyncPolicy) {
        if (fsyncPolicy == null) {
            throw new IllegalArgumentException("fsyncPolicy required");
        }
        this.fsyncPolicy = fsyncPolicy;
    }

    public void append(WALEntry entry) throws IOException {
        byte[] record = WALRecord.encode(entry);
        appendRecord(record);
    }

    /** 批量追加（ADR-0048）：N 条编码记录一次段追加（单锁/单 fsync 决策）。 */
    public void appendBatch(List<WALEntry> entries) throws IOException {
        if (entries.isEmpty()) {
            return;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (WALEntry entry : entries) {
            out.write(WALRecord.encode(entry));
        }
        appendRecord(out.toByteArray());
    }

    /**
     * 预编码帧批量追加（B3 Group Commit 专用）：合并全部帧连续追加并仅执行单次 fsync 决策。
     */
    void appendEncodedBatch(List<byte[]> encodedRecords) throws IOException {
        if (encodedRecords.isEmpty()) {
            return;
        }
        LogSegment segment = segments.current();
        ByteBuffer payload;
        int total;
        if (encodedRecords.size() == 1) {
            byte[] only = encodedRecords.get(0);
            payload = ByteBuffer.wrap(only);
            total = only.length;
        } else {
            total = 0;
            for (int i = 0; i < encodedRecords.size(); i++) {
                total += encodedRecords.get(i).length;
            }
            ByteBuffer merged = ByteBuffer.allocate(total);
            for (int i = 0; i < encodedRecords.size(); i++) {
                merged.put(encodedRecords.get(i));
            }
            merged.flip();
            payload = merged;
        }
        if (this.fsyncPolicy == WALConfig.FsyncPolicy.ALWAYS && segment.supportsAtomicDsyncWrite()) {
            appendAtomicDsync(segment, payload, total);
            return;
        }
        segment.append(payload);
        bytesWritten.add(total);
        applyFsyncAfterAppend(segment);
    }

    /**
     * 零拷贝堆外缓冲区整批追加（v6.5.0 Phase 1/2 核心热路径 + v7.0.0 io_uring_direct 原子 RWF_DSYNC）：
     * 直接将 [position, limit) 写入当前段文件（1 次 write 系统调用 + ≤1 次 fdatasync；
     * {@code io_uring_direct + ALWAYS} 下合并为单 SQE {@code IORING_OP_WRITE(RWF_DSYNC)}）。
     */
    void appendBuffer(ByteBuffer encodedBatch) throws IOException {
        appendBuffer(encodedBatch, true);
    }

    /**
     * 支持由调用方（如 {@link WALShard} 后台异步刷盘）关闭内联 {@code EVERY_SEC} 同步 {@code fdatasync}，
     * 仅执行快速 {@code pwrite64} 落入 OS 页缓存，把 {@code fdatasync} 统一留给后台定时节奏；
     * {@code ALWAYS} 策略下始终同步 {@code fdatasync}，零语义退化。
     */
    void appendBuffer(ByteBuffer encodedBatch, boolean allowInlineEverySecForce) throws IOException {
        int bytes = encodedBatch.remaining();
        if (bytes == 0) {
            return;
        }
        invokeIoHook("appendBuffer");
        LogSegment segment = segments.current();
        if (this.fsyncPolicy == WALConfig.FsyncPolicy.ALWAYS && segment.supportsAtomicDsyncWrite()) {
            appendAtomicDsync(segment, encodedBatch, bytes);
            return;
        }
        segment.append(encodedBatch);
        bytesWritten.add(bytes);
        applyFsyncAfterAppend(segment, allowInlineEverySecForce);
    }

    private void appendRecord(byte[] record) throws IOException {
        LogSegment segment = segments.current();
        if (this.fsyncPolicy == WALConfig.FsyncPolicy.ALWAYS && segment.supportsAtomicDsyncWrite()) {
            appendAtomicDsync(segment, ByteBuffer.wrap(record), record.length);
            return;
        }
        segment.append(record);
        bytesWritten.add(record.length);
        applyFsyncAfterAppend(segment);
    }

    private void appendAtomicDsync(LogSegment segment, ByteBuffer payload, int bytes) throws IOException {
        invokeIoHook("force");
        long start = System.nanoTime();
        segment.appendAndSync(payload);
        long elapsed = System.nanoTime() - start;
        bytesWritten.add(bytes);
        dirty = false;
        fsyncCount.increment();
        fsyncTotalNanos.add(elapsed);
        fsyncMaxNanos.accumulateAndGet(elapsed, Math::max);
        fsyncLatencyWindow.record(elapsed);
        maybeLogSlowFsync(elapsed, segment.sequence());
    }

    private void applyFsyncAfterAppend(LogSegment segment) throws IOException {
        applyFsyncAfterAppend(segment, true);
    }

    private void applyFsyncAfterAppend(LogSegment segment, boolean allowInlineEverySecForce) throws IOException {
        dirty = true;
        WALConfig.FsyncPolicy policy = this.fsyncPolicy;
        if (policy == WALConfig.FsyncPolicy.ALWAYS) {
            forceSegment(segment);
            dirty = false;
        } else if (policy == WALConfig.FsyncPolicy.EVERY_SEC && allowInlineEverySecForce) {
            long now = System.currentTimeMillis();
            if (now - lastForceMillis >= 1000) {
                forceSegment(segment);
                dirty = false;
                lastForceMillis = now;
            }
        }
    }

    private void forceSegment(LogSegment segment) throws IOException {
        invokeIoHook("force");
        long start = System.nanoTime();
        segment.force();
        long elapsed = System.nanoTime() - start;
        fsyncCount.increment();
        fsyncTotalNanos.add(elapsed);
        fsyncMaxNanos.accumulateAndGet(elapsed, Math::max);
        fsyncLatencyWindow.record(elapsed);
        maybeLogSlowFsync(elapsed, segment.sequence());
    }

    /** 慢 fsync 观测（热路径仅单次 volatile primitive long 比较即返回，零 System.getProperty 查找与零分配；超阈值按 1s CAS 限频）。 */
    private void maybeLogSlowFsync(long elapsedNanos, long segmentSeq) {
        long thresholdNanos = this.slowFsyncThresholdNanos;
        if (thresholdNanos <= 0L || elapsedNanos < thresholdNanos) {
            return;
        }
        long now = System.nanoTime();
        long prev = LAST_SLOW_FSYNC_LOG_NANOS.get();
        if (prev != 0L && (now - prev) < SLOW_FSYNC_LOG_INTERVAL_NANOS) {
            SUPPRESSED_SLOW_FSYNC_LOGS.incrementAndGet();
            return;
        }
        if (LAST_SLOW_FSYNC_LOG_NANOS.compareAndSet(prev, now)) {
            long suppressed = SUPPRESSED_SLOW_FSYNC_LOGS.getAndSet(0L);
            OpsStructuredLog.warn(LOG, OpsEventCode.STORAGE_FSYNC_SLOW,
                    "WAL fsync exceeded slow threshold",
                    "segmentSeq", segmentSeq,
                    "latencyMs", elapsedNanos / 1_000_000L,
                    "thresholdMs", thresholdNanos / 1_000_000L,
                    "suppressed", suppressed);
        } else {
            SUPPRESSED_SLOW_FSYNC_LOGS.incrementAndGet();
        }
    }

    static long parseSlowFsyncThresholdNanos(String raw) {
        long millis = DEFAULT_SLOW_FSYNC_MS;
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= 0L) {
                    millis = parsed;
                }
            } catch (NumberFormatException ignored) {
                // 保持默认 200ms 阈值
            }
        }
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    /** 是否有未落盘的写入（供后台调度判断是否需要 force）。 */
    public boolean hasPendingWrites() {
        return dirty;
    }

    public void force() throws IOException {
        if (!dirty) {
            return; // 空闲期不做无意义的 flush + fsync
        }
        forceSegment(segments.current());
        dirty = false;
        lastForceMillis = System.currentTimeMillis();
    }

    /** 故障自愈探测（供 {@code FsyncPolicy.NO} / {@code EVERY_SEC} 在锁存故障且无脏写时探测磁盘恢复并解除 Fail-Closed）。 */
    void forceForHealthCheck() throws IOException {
        invokeIoHook("force");
        segments.current().force();
    }

    /**
     * 回滚当前段上未确认的物理追加字节（v7.3.3 M1-P1-02）：
     * 仅在当前活跃段仍等于 {@code segmentSequence} 且偏移超过 {@code targetSize} 时截断/清零，
     * 避免 force/rotate 失败后未确认写留在段文件并在重放时复活。
     */
    void rollbackUnackedAppend(long segmentSequence, long targetSize) throws IOException {
        LogSegment current = segments.current();
        if (current != null && current.sequence() == segmentSequence && current.size() > targetSize) {
            current.truncateTo(targetSize);
            dirty = false;
        }
    }

    public void rotateIfNeeded(long maxSegmentBytes) throws IOException {
        if (segments.current().size() >= maxSegmentBytes) {
            invokeIoHook("rotate");
            segments.rotate();
            // rotate() 已对旧段执行 forceMetadata() 且新段为空，清零 dirty 避免紧随其后的定时 flush 二次冗余 fsync
            dirty = false;
            lastForceMillis = System.currentTimeMillis();
        }
    }

    public long currentSize() {
        return segments.current().size();
    }

    public long currentSequence() {
        return segments.current().sequence();
    }

    public long bytesWritten() {
        return bytesWritten.sum();
    }

    public long fsyncCount() {
        return fsyncCount.sum();
    }

    public long fsyncTotalNanos() {
        return fsyncTotalNanos.sum();
    }

    public long fsyncMaxNanos() {
        return fsyncMaxNanos.get();
    }

    /** 最近 5s 滑动窗口 WAL fsync P99 耗时（纳秒）。 */
    public long recentFsyncP99Nanos() {
        return fsyncLatencyWindow.p99Nanos();
    }

    @Override
    public void close() throws IOException {
        segments.close();
    }
}
