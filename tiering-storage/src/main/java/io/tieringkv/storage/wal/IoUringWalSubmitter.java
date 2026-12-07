package io.tieringkv.storage.wal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * 跨分片集中式 {@code O_DIRECT} {@code io_uring} WAL 提交环（ADR-0393）。
 *
 * <p>架构契约：
 * <ul>
 *   <li>由 {@link WALManager} 独占持有，所有 {@link WALShard} 在持自身 {@code L5a(ioLock)} 期间向无锁 MPSC 队列投递 I/O 任务；</li>
 *   <li>专用守护线程 {@code tiering-wal-iouring-ring} 位于 7 层锁序叶层 {@code L6}，<strong>永不获取任何 Java 锁</strong>，
 *       批量收割并发分片任务后以单次 {@code io_uring_enter(ringFd, N, N, IORING_ENTER_GETEVENTS)} 提交并回填结果；</li>
 *   <li>反永久挂起（Anti-Hang）守卫：无论正常 {@link #close()} 还是任意未预期 {@link Throwable} 退出，
 *       {@code finally} 块强制将全部在途 {@code inflight[]} 与 MPSC 队列内任务标记失败并 {@link LockSupport#unpark(Thread)}；</li>
 *   <li>两级启动探针失败时释放全部 FD / mmap / Arena，仅打印单条结构化 {@code WARN} 并透明降级标准 NIO。</li>
 * </ul>
 */
final class IoUringWalSubmitter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(IoUringWalSubmitter.class);

    static final String FALLBACK_NONE = "none";
    static final int MIN_RING_DEPTH = 64;
    static final int MAX_RING_DEPTH = 256;
    private static final int PROBE_BLOCK_SIZE = 4096;
    private static final int RING_IDLE_SPINS = 64;
    private static final int CALLER_SPINS = 64;
    private static final long CALLER_SAFETY_PARK_NANOS = 1_000_000L;
    private static final AtomicLong PROBE_SEQ = new AtomicLong();

    /** 同包单测注入钩子：强制模拟特定降级原因（默认 null，生产零开销）。 */
    static volatile String testForcedFailureReason;
    /** 同包单测注入钩子：在 Level 2 探针内强制模拟底层 errno（默认 0，生产零开销）。 */
    static volatile int testForcedLevel2ProbeErrno;

    record ProbeResult(IoUringWalSubmitter submitter, String fallbackReason) {
        boolean isActive() {
            return submitter != null;
        }
    }

    @FunctionalInterface
    interface TestBatchExecutor {
        void execute(IoTask[] batch, int count) throws Throwable;
    }

    private enum OpKind {
        WRITE,
        FSYNC
    }

    static final class IoTask {
        final OpKind kind;
        final int fd;
        final long bufAddr;
        final int length;
        final long offset;
        final int rwOrFsyncFlags;
        final Thread waiter;
        volatile boolean done;
        volatile int result;
        volatile Throwable error;

        IoTask(OpKind kind, int fd, long bufAddr, int length, long offset, int rwOrFsyncFlags) {
            this.kind = kind;
            this.fd = fd;
            this.bufAddr = bufAddr;
            this.length = length;
            this.offset = offset;
            this.rwOrFsyncFlags = rwOrFsyncFlags;
            this.waiter = Thread.currentThread();
        }

        void complete(int res) {
            this.result = res;
            this.done = true;
            LockSupport.unpark(waiter);
        }

        void fail(Throwable err) {
            this.error = err;
            this.done = true;
            LockSupport.unpark(waiter);
        }
    }

    private final IoUringNative nativeApi;
    private final Arena ringArena;
    private final MemorySegment ringCaptureState;
    private final int ringFd;
    private final int ringDepth;
    private final long sqRingAddr;
    private final long sqRingSize;
    private final long cqRingAddr;
    private final long cqRingSize;
    private final long sqesAddr;
    private final long sqesSize;
    private final MemorySegment sqRing;
    private final MemorySegment cqRing;
    private final MemorySegment sqes;
    private final int sqOffTail;
    private final int sqOffMask;
    private final int sqOffArray;
    private final int cqOffHead;
    private final int cqOffTail;
    private final int cqOffMask;
    private final int cqOffCqes;
    private final int sqMask;
    private final int cqMask;
    private final int maxBatch;
    private final TestBatchExecutor testExecutor;

    private final ConcurrentLinkedQueue<IoTask> queue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean ringParked = new AtomicBoolean(false);
    private final AtomicBoolean resourcesReleased = new AtomicBoolean(false);
    private final LongAdder submissionsTotal = new LongAdder();
    private final LongAdder sqesTotal = new LongAdder();
    private final Thread ringThread;
    private volatile boolean closed;
    private volatile boolean ringExited;
    private volatile Throwable fatalError;
    private volatile RuntimeException injectedRingFailure;

    private IoUringWalSubmitter(
            IoUringNative nativeApi,
            Arena ringArena,
            MemorySegment ringCaptureState,
            int ringFd,
            int ringDepth,
            long sqRingAddr,
            long sqRingSize,
            long cqRingAddr,
            long cqRingSize,
            long sqesAddr,
            long sqesSize,
            MemorySegment sqRing,
            MemorySegment cqRing,
            MemorySegment sqes,
            int sqOffTail,
            int sqOffMask,
            int sqOffArray,
            int cqOffHead,
            int cqOffTail,
            int cqOffMask,
            int cqOffCqes,
            int sqMask,
            int cqMask,
            TestBatchExecutor testExecutor) {
        this.nativeApi = nativeApi;
        this.ringArena = ringArena;
        this.ringCaptureState = ringCaptureState;
        this.ringFd = ringFd;
        this.ringDepth = ringDepth;
        this.sqRingAddr = sqRingAddr;
        this.sqRingSize = sqRingSize;
        this.cqRingAddr = cqRingAddr;
        this.cqRingSize = cqRingSize;
        this.sqesAddr = sqesAddr;
        this.sqesSize = sqesSize;
        this.sqRing = sqRing;
        this.cqRing = cqRing;
        this.sqes = sqes;
        this.sqOffTail = sqOffTail;
        this.sqOffMask = sqOffMask;
        this.sqOffArray = sqOffArray;
        this.cqOffHead = cqOffHead;
        this.cqOffTail = cqOffTail;
        this.cqOffMask = cqOffMask;
        this.cqOffCqes = cqOffCqes;
        this.sqMask = sqMask;
        this.cqMask = cqMask;
        this.maxBatch = Math.min(ringDepth, 64);
        this.testExecutor = testExecutor;
        this.ringThread = new Thread(this::runLoop, "tiering-wal-iouring-ring");
        this.ringThread.setDaemon(true);
    }

    private void startThread() {
        this.ringThread.start();
    }

    /** 同包测试构造：在不依赖真实内核的前提下确定性验证批处理、指标与反挂起退避防线。 */
    static IoUringWalSubmitter createForTesting(int ringDepth, TestBatchExecutor executor) {
        int depth = Math.max(MIN_RING_DEPTH, Math.min(MAX_RING_DEPTH, ringDepth));
        IoUringWalSubmitter submitter = new IoUringWalSubmitter(
                null, null, null, -1, depth,
                0L, 0L, 0L, 0L, 0L, 0L,
                null, null, null,
                0, 0, 0, 0, 0, 0, 0, 0, 0,
                executor);
        submitter.startThread();
        return submitter;
    }

    static int computeRingDepth(int shardCount) {
        int desired = Math.max(MIN_RING_DEPTH, shardCount * 4);
        int pow2 = Integer.highestOneBit(desired - 1) << 1;
        return Math.max(MIN_RING_DEPTH, Math.min(MAX_RING_DEPTH, pow2));
    }

    /**
     * 两级探针初始化（ADR-0393）：
     * Level 1 校验 OS / 架构 / Native 权限 / {@code io_uring_setup} / {@code mmap}；
     * Level 2 在目标目录执行真实 4 KiB {@code O_DIRECT + RWF_DSYNC} 写并清理探针文件。
     */
    static ProbeResult tryCreate(Path directory, int shardCount) {
        String forced = testForcedFailureReason;
        if (forced != null && !forced.isBlank()) {
            return fallback(directory, forced, "injected test failure");
        }
        String osName = System.getProperty("os.name", "");
        if (!IoUringNative.isLinuxOs(osName)) {
            return fallback(directory, "non_linux_os", "os=" + osName);
        }
        String osArch = System.getProperty("os.arch", "");
        IoUringNative.ArchAbi abi = IoUringNative.resolveArchAbi(osArch);
        if (abi == null) {
            return fallback(directory, "unsupported_arch", "arch=" + osArch);
        }
        IoUringNative api;
        try {
            api = IoUringNative.bind(abi);
        } catch (IllegalCallerException | UnsatisfiedLinkError | UnsupportedOperationException e) {
            return fallback(directory, "native_access_denied", e.getMessage());
        }

        int requestedDepth = computeRingDepth(shardCount);
        Arena arena = null;
        int ringFd = -1;
        long sqRingAddr = 0L;
        long sqRingSize = 0L;
        long cqRingAddr = 0L;
        long cqRingSize = 0L;
        long sqesAddr = 0L;
        long sqesSize = 0L;
        boolean handedOff = false;

        try {
            arena = Arena.ofShared();
            MemorySegment capture = api.allocateCaptureState(arena);
            MemorySegment params = arena.allocate(IoUringNative.PARAMS_SIZE, 8);
            params.fill((byte) 0);

            IoUringNative.SyscallResult setup = api.ioUringSetup(requestedDepth, params, capture);
            if (setup.isError()) {
                String reason = IoUringNative.classifySetupErrno(setup.errno());
                return fallback(directory, reason, "io_uring_setup errno=" + setup.errno());
            }
            ringFd = (int) setup.value();

            int sqEntries = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_SQ_ENTRIES);
            int cqEntries = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_CQ_ENTRIES);
            int sqOffTail = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_SQ_OFF_TAIL);
            int sqOffMask = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_SQ_OFF_RING_MASK);
            int sqOffArray = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_SQ_OFF_ARRAY);
            int cqOffHead = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_CQ_OFF_HEAD);
            int cqOffTail = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_CQ_OFF_TAIL);
            int cqOffMask = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_CQ_OFF_RING_MASK);
            int cqOffCqes = params.get(ValueLayout.JAVA_INT, IoUringNative.PARAMS_OFF_CQ_OFF_CQES);

            sqRingSize = Integer.toUnsignedLong(sqOffArray) + Integer.toUnsignedLong(sqEntries) * 4L;
            cqRingSize = Integer.toUnsignedLong(cqOffCqes) + Integer.toUnsignedLong(cqEntries) * IoUringNative.CQE_SIZE;
            sqesSize = Integer.toUnsignedLong(sqEntries) * IoUringNative.SQE_SIZE;

            IoUringNative.SyscallResult sqMap =
                    api.mmapShared(sqRingSize, ringFd, IoUringNative.IORING_OFF_SQ_RING, capture);
            if (sqMap.value() == IoUringNative.MAP_FAILED) {
                return fallback(directory, "ring_init_failed", "mmap sq_ring errno=" + sqMap.errno());
            }
            sqRingAddr = sqMap.value();

            IoUringNative.SyscallResult cqMap =
                    api.mmapShared(cqRingSize, ringFd, IoUringNative.IORING_OFF_CQ_RING, capture);
            if (cqMap.value() == IoUringNative.MAP_FAILED) {
                return fallback(directory, "ring_init_failed", "mmap cq_ring errno=" + cqMap.errno());
            }
            cqRingAddr = cqMap.value();

            IoUringNative.SyscallResult sqesMap =
                    api.mmapShared(sqesSize, ringFd, IoUringNative.IORING_OFF_SQES, capture);
            if (sqesMap.value() == IoUringNative.MAP_FAILED) {
                return fallback(directory, "ring_init_failed", "mmap sqes errno=" + sqesMap.errno());
            }
            sqesAddr = sqesMap.value();

            MemorySegment sqRing = IoUringNative.reinterpretMapped(sqRingAddr, sqRingSize);
            MemorySegment cqRing = IoUringNative.reinterpretMapped(cqRingAddr, cqRingSize);
            MemorySegment sqes = IoUringNative.reinterpretMapped(sqesAddr, sqesSize);
            int sqMask = sqRing.get(ValueLayout.JAVA_INT, sqOffMask);
            int cqMask = cqRing.get(ValueLayout.JAVA_INT, cqOffMask);

            IoUringWalSubmitter submitter = new IoUringWalSubmitter(
                    api, arena, capture, ringFd, sqEntries,
                    sqRingAddr, sqRingSize, cqRingAddr, cqRingSize, sqesAddr, sqesSize,
                    sqRing, cqRing, sqes,
                    sqOffTail, sqOffMask, sqOffArray,
                    cqOffHead, cqOffTail, cqOffMask, cqOffCqes,
                    sqMask, cqMask, null);

            // Level 2 真实文件系统 4 KiB O_DIRECT + RWF_DSYNC 探针写
            String level2Error = submitter.probeDirectWriteSync(directory);
            if (level2Error != null) {
                return fallback(directory, level2Error, "4 KiB O_DIRECT + RWF_DSYNC probe rejected on " + directory);
            }

            handedOff = true;
            submitter.startThread();
            LOG.info("WAL centralized io_uring_direct ring active on {} (arch={}, ringDepth={}, oDirect=0x{})",
                    directory, abi.archName(), sqEntries, Integer.toHexString(abi.oDirectFlag()));
            return new ProbeResult(submitter, FALLBACK_NONE);
        } catch (Throwable t) {
            return fallback(directory, "ring_init_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (!handedOff) {
                api.munmapQuietly(sqesAddr, sqesSize);
                api.munmapQuietly(cqRingAddr, cqRingSize);
                api.munmapQuietly(sqRingAddr, sqRingSize);
                if (ringFd >= 0) {
                    api.closeFd(ringFd);
                }
                if (arena != null) {
                    arena.close();
                }
            }
        }
    }

    private String probeDirectWriteSync(Path directory) {
        Path probePath = directory.resolve(
                ".wal-iouring-probe-" + ProcessHandle.current().pid() + "-" + PROBE_SEQ.incrementAndGet());
        int fd = -1;
        try {
            Files.createDirectories(directory);
            String fsType = Files.getFileStore(directory).type();
            if (isPseudoFsWithoutDirectIo(fsType)) {
                return "fs_direct_unsupported";
            }
            int forcedErr = testForcedLevel2ProbeErrno;
            if (forcedErr != 0) {
                return IoUringNative.isDirectUnsupportedErrno(forcedErr)
                        ? "fs_direct_unsupported"
                        : "ring_init_failed";
            }
            IoUringNative.SyscallResult openRes = nativeApi.openDirectWrite(probePath);
            if (openRes.isError()) {
                return IoUringNative.isDirectUnsupportedErrno(openRes.errno())
                        ? "fs_direct_unsupported"
                        : "ring_init_failed";
            }
            fd = (int) openRes.value();
            try (Arena probeArena = Arena.ofConfined()) {
                MemorySegment buf = probeArena.allocate(PROBE_BLOCK_SIZE, PROBE_BLOCK_SIZE);
                buf.fill((byte) 0);
                IoTask probeTask = new IoTask(
                        OpKind.WRITE, fd, buf.address(), PROBE_BLOCK_SIZE, 0L, IoUringNative.RWF_DSYNC);
                IoTask[] single = new IoTask[] {probeTask};
                executeNativeBatch(single, 1, false);
                if (probeTask.error != null) {
                    return "ring_init_failed";
                }
                if (probeTask.result != PROBE_BLOCK_SIZE) {
                    int err = probeTask.result < 0 ? -probeTask.result : 0;
                    return IoUringNative.isDirectUnsupportedErrno(err)
                            ? "fs_direct_unsupported"
                            : "ring_init_failed";
                }
                return null;
            }
        } catch (Throwable t) {
            return "ring_init_failed";
        } finally {
            if (fd >= 0) {
                nativeApi.closeFd(fd);
            }
            try {
                Files.deleteIfExists(probePath);
            } catch (IOException ignored) {
            }
        }
    }

    static boolean isPseudoFsWithoutDirectIo(String fsType) {
        if (fsType == null) {
            return false;
        }
        String norm = fsType.trim().toLowerCase(java.util.Locale.ROOT);
        return "tmpfs".equals(norm) || "ramfs".equals(norm) || "9p".equals(norm);
    }

    private static ProbeResult fallback(Path directory, String reason, String detail) {
        LOG.warn("WAL io_uring_direct unavailable on {} (reason={}, detail={}), falling back cleanly to standard NIO",
                directory, reason, detail);
        return new ProbeResult(null, reason);
    }

    int openDirectWrite(Path path) throws IOException {
        if (nativeApi == null) {
            return 1;
        }
        IoUringNative.SyscallResult res = nativeApi.openDirectWrite(path);
        if (res.isError()) {
            throw new IOException("io_uring O_DIRECT open failed for " + path + " (errno=" + res.errno() + ")");
        }
        return (int) res.value();
    }

    void closeFd(int fd) {
        if (nativeApi != null && fd >= 0) {
            nativeApi.closeFd(fd);
        }
    }

    int writeDirect(int fd, long alignedBufAddr, int length, long fileOffset, boolean dsync) throws IOException {
        int rwFlags = dsync ? IoUringNative.RWF_DSYNC : 0;
        IoTask task = new IoTask(OpKind.WRITE, fd, alignedBufAddr, length, fileOffset, rwFlags);
        submitAndAwait(task);
        if (task.result < 0) {
            throw new IOException("io_uring O_DIRECT write failed on fd=" + fd + " (errno=" + (-task.result) + ")");
        }
        return task.result;
    }

    void fsync(int fd, boolean datasync) throws IOException {
        int flags = datasync ? IoUringNative.IORING_FSYNC_DATASYNC : 0;
        IoTask task = new IoTask(OpKind.FSYNC, fd, 0L, 0, 0L, flags);
        submitAndAwait(task);
        if (task.result < 0) {
            throw new IOException("io_uring fsync failed on fd=" + fd + " (errno=" + (-task.result) + ")");
        }
    }

    private void submitAndAwait(IoTask task) throws IOException {
        if (closed) {
            throw toIoException(fatalError);
        }
        queue.offer(task);
        if (closed) {
            if (queue.remove(task)) {
                task.fail(fatalError != null ? fatalError : new IOException("io_uring WAL ring is closed"));
            }
        } else if (ringParked.getAndSet(false)) {
            LockSupport.unpark(ringThread);
        }

        int spins = 0;
        while (!task.done) {
            if (ringExited && !task.done) {
                throw toIoException(fatalError);
            }
            if (spins < CALLER_SPINS) {
                spins++;
                Thread.onSpinWait();
            } else {
                LockSupport.parkNanos(CALLER_SAFETY_PARK_NANOS);
            }
        }
        Throwable err = task.error;
        if (err != null) {
            throw toIoException(err);
        }
    }

    /** L6 叶层专用提交循环：零 Java 锁，任何正常或异常退出均在 finally 中排空并唤醒全部等待者。 */
    private void runLoop() {
        IoTask[] batch = new IoTask[maxBatch];
        int batchCount = 0;
        try {
            while (!closed) {
                IoTask first = pollOrWaitForFirst();
                if (first == null) {
                    break;
                }
                batch[0] = first;
                batchCount = 1;
                while (batchCount < maxBatch) {
                    IoTask next = queue.poll();
                    if (next == null) {
                        break;
                    }
                    batch[batchCount++] = next;
                }

                RuntimeException injected = this.injectedRingFailure;
                if (injected != null) {
                    throw injected;
                }

                if (testExecutor != null) {
                    submissionsTotal.increment();
                    sqesTotal.add(batchCount);
                    testExecutor.execute(batch, batchCount);
                } else {
                    executeNativeBatch(batch, batchCount, true);
                }
                for (int i = 0; i < batchCount; i++) {
                    batch[i] = null;
                }
                batchCount = 0;
            }
        } catch (Throwable t) {
            this.fatalError = t;
            LOG.error("WAL io_uring submission ring terminated unexpectedly; failing pending shard writes", t);
        } finally {
            this.closed = true;
            Throwable reason = this.fatalError != null
                    ? this.fatalError
                    : new IOException("io_uring WAL submission ring closed");
            for (int i = 0; i < batchCount; i++) {
                IoTask pending = batch[i];
                batch[i] = null;
                if (pending != null && !pending.done) {
                    pending.fail(reason);
                }
            }
            IoTask queued;
            while ((queued = queue.poll()) != null) {
                if (!queued.done) {
                    queued.fail(reason);
                }
            }
            this.ringExited = true;
        }
    }

    private IoTask pollOrWaitForFirst() {
        IoTask first = queue.poll();
        if (first != null) {
            return first;
        }
        int spins = 0;
        while (!closed) {
            first = queue.poll();
            if (first != null) {
                return first;
            }
            if (spins < RING_IDLE_SPINS) {
                spins++;
                Thread.onSpinWait();
            } else {
                ringParked.set(true);
                first = queue.poll();
                if (first != null || closed) {
                    ringParked.set(false);
                    return first;
                }
                LockSupport.park();
                ringParked.set(false);
                spins = 0;
            }
        }
        return null;
    }

    private void executeNativeBatch(IoTask[] batch, int count, boolean recordMetrics) throws IOException {
        int sqTail = IoUringNative.readIntAcquire(sqRing, sqOffTail);
        for (int i = 0; i < count; i++) {
            IoTask task = batch[i];
            int sqeIndex = (sqTail + i) & sqMask;
            long sqeOff = (long) sqeIndex * IoUringNative.SQE_SIZE;
            // 零堆分配清零 64B SQE（避免 asSlice 分配临时 MemorySegment）
            sqes.set(ValueLayout.JAVA_LONG, sqeOff, 0L);
            sqes.set(ValueLayout.JAVA_LONG, sqeOff + 40L, 0L);
            sqes.set(ValueLayout.JAVA_LONG, sqeOff + 48L, 0L);
            sqes.set(ValueLayout.JAVA_LONG, sqeOff + 56L, 0L);
            sqes.set(ValueLayout.JAVA_BYTE, sqeOff + IoUringNative.SQE_OFF_OPCODE,
                    task.kind == OpKind.WRITE ? IoUringNative.IORING_OP_WRITE : IoUringNative.IORING_OP_FSYNC);
            sqes.set(ValueLayout.JAVA_INT, sqeOff + IoUringNative.SQE_OFF_FD, task.fd);
            sqes.set(ValueLayout.JAVA_LONG, sqeOff + IoUringNative.SQE_OFF_OFF, task.offset);
            sqes.set(ValueLayout.JAVA_LONG, sqeOff + IoUringNative.SQE_OFF_ADDR, task.bufAddr);
            sqes.set(ValueLayout.JAVA_INT, sqeOff + IoUringNative.SQE_OFF_LEN, task.length);
            sqes.set(ValueLayout.JAVA_INT, sqeOff + IoUringNative.SQE_OFF_RW_FLAGS, task.rwOrFsyncFlags);
            sqes.set(ValueLayout.JAVA_LONG, sqeOff + IoUringNative.SQE_OFF_USER_DATA, i);

            long arrOff = Integer.toUnsignedLong(sqOffArray) + (long) sqeIndex * 4L;
            sqRing.set(ValueLayout.JAVA_INT, arrOff, sqeIndex);
        }
        IoUringNative.writeIntRelease(sqRing, sqOffTail, sqTail + count);

        if (recordMetrics) {
            submissionsTotal.increment();
            sqesTotal.add(count);
        }

        int toSubmit = count;
        int reaped = 0;
        while (reaped < count) {
            int remaining = count - reaped;
            IoUringNative.SyscallResult enter = nativeApi.ioUringEnter(
                    ringFd, toSubmit, remaining, IoUringNative.IORING_ENTER_GETEVENTS, ringCaptureState);
            if (enter.isError()) {
                if (enter.errno() == IoUringNative.ERRNO_EINTR) {
                    toSubmit = 0;
                    continue;
                }
                throw new IOException("io_uring_enter failed (errno=" + enter.errno() + ")");
            }
            toSubmit = Math.max(0, toSubmit - (int) enter.value());

            int cqHead = IoUringNative.readIntAcquire(cqRing, cqOffHead);
            int cqTail = IoUringNative.readIntAcquire(cqRing, cqOffTail);
            while (cqHead != cqTail) {
                int cqeIndex = cqHead & cqMask;
                long cqeOff = Integer.toUnsignedLong(cqOffCqes) + (long) cqeIndex * IoUringNative.CQE_SIZE;
                int slot = (int) cqRing.get(ValueLayout.JAVA_LONG, cqeOff + IoUringNative.CQE_OFF_USER_DATA);
                int res = cqRing.get(ValueLayout.JAVA_INT, cqeOff + IoUringNative.CQE_OFF_RES);
                cqHead++;
                if (slot >= 0 && slot < count) {
                    IoTask completed = batch[slot];
                    if (completed != null) {
                        batch[slot] = null;
                        completed.complete(res);
                        reaped++;
                    }
                }
            }
            IoUringNative.writeIntRelease(cqRing, cqOffHead, cqHead);
        }
    }

    void injectFatalRingErrorForTesting(RuntimeException failure) {
        this.injectedRingFailure = failure;
    }

    long submissionsTotal() {
        return submissionsTotal.sum();
    }

    long sqesTotal() {
        return sqesTotal.sum();
    }

    int ringDepth() {
        return ringDepth;
    }

    boolean isRingExitedForTesting() {
        return ringExited;
    }

    private static IOException toIoException(Throwable t) {
        if (t instanceof IOException ioe) {
            return ioe;
        }
        return new IOException("io_uring WAL submission failed", t);
    }

    @Override
    public void close() {
        closed = true;
        LockSupport.unpark(ringThread);
        try {
            ringThread.join(5_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (resourcesReleased.compareAndSet(false, true)) {
            if (nativeApi != null) {
                nativeApi.munmapQuietly(sqesAddr, sqesSize);
                nativeApi.munmapQuietly(cqRingAddr, cqRingSize);
                nativeApi.munmapQuietly(sqRingAddr, sqRingSize);
                if (ringFd >= 0) {
                    nativeApi.closeFd(ringFd);
                }
            }
            if (ringArena != null) {
                ringArena.close();
            }
        }
    }
}
