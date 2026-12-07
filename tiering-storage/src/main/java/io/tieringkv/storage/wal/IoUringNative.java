package io.tieringkv.storage.wal;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 纯标准 Java 25 FFM（{@code java.lang.foreign.*}）Linux {@code io_uring} + {@code O_DIRECT} 内核绑定（ADR-0393）。
 *
 * <p>零第三方 native 依赖、零 {@code --enable-preview}，同时适配 {@code linux/amd64}（{@code O_DIRECT=0x4000}）
 * 与 {@code linux/aarch64}（{@code O_DIRECT=0x10000}），并通过 {@link VarHandle#getAcquire}/{@link VarHandle#setRelease}
 * 保证弱内存序架构上的 SQ/CQ 共享环可见性。
 */
final class IoUringNative {

    static final int SYS_IO_URING_SETUP = 425;
    static final int SYS_IO_URING_ENTER = 426;

    static final int AT_FDCWD = -100;
    static final int O_WRONLY = 0x1;
    static final int O_CREAT = 0x40;
    static final int FILE_MODE_0644 = 0644;

    static final int PROT_READ = 0x1;
    static final int PROT_WRITE = 0x2;
    static final int MAP_SHARED = 0x1;
    static final int MAP_POPULATE = 0x8000;
    static final long MAP_FAILED = -1L;

    static final long IORING_OFF_SQ_RING = 0L;
    static final long IORING_OFF_CQ_RING = 0x8000_000L;
    static final long IORING_OFF_SQES = 0x1000_0000L;

    static final int IORING_ENTER_GETEVENTS = 1;
    static final byte IORING_OP_FSYNC = 3;
    static final byte IORING_OP_WRITE = 23;
    static final int IORING_FSYNC_DATASYNC = 1;
    static final int RWF_DSYNC = 0x2;

    static final int ERRNO_EPERM = 1;
    static final int ERRNO_EINTR = 4;
    static final int ERRNO_ENOMEM = 12;
    static final int ERRNO_EACCES = 13;
    static final int ERRNO_EINVAL = 22;
    static final int ERRNO_ENOSYS = 38;
    static final int ERRNO_EOPNOTSUPP = 95;

    static final int PARAMS_SIZE = 120;
    static final int PARAMS_OFF_SQ_ENTRIES = 0;
    static final int PARAMS_OFF_CQ_ENTRIES = 4;
    static final int PARAMS_OFF_SQ_OFF_HEAD = 40;
    static final int PARAMS_OFF_SQ_OFF_TAIL = 44;
    static final int PARAMS_OFF_SQ_OFF_RING_MASK = 48;
    static final int PARAMS_OFF_SQ_OFF_RING_ENTRIES = 52;
    static final int PARAMS_OFF_SQ_OFF_ARRAY = 64;
    static final int PARAMS_OFF_CQ_OFF_HEAD = 80;
    static final int PARAMS_OFF_CQ_OFF_TAIL = 84;
    static final int PARAMS_OFF_CQ_OFF_RING_MASK = 88;
    static final int PARAMS_OFF_CQ_OFF_RING_ENTRIES = 92;
    static final int PARAMS_OFF_CQ_OFF_CQES = 100;

    static final int SQE_SIZE = 64;
    static final int SQE_OFF_OPCODE = 0;
    static final int SQE_OFF_FD = 4;
    static final int SQE_OFF_OFF = 8;
    static final int SQE_OFF_ADDR = 16;
    static final int SQE_OFF_LEN = 24;
    static final int SQE_OFF_RW_FLAGS = 28;
    static final int SQE_OFF_USER_DATA = 32;

    static final int CQE_SIZE = 16;
    static final int CQE_OFF_USER_DATA = 0;
    static final int CQE_OFF_RES = 8;

    static final VarHandle INT_VH = ValueLayout.JAVA_INT.varHandle();

    private static final StructLayout CAPTURE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO_VH =
            CAPTURE_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("errno"));

    record ArchAbi(String archName, int sysOpenAt, int sysClose, int oDirectFlag) {
    }

    static final ArchAbi AMD64_ABI = new ArchAbi("amd64", 257, 3, 0x4000);
    static final ArchAbi AARCH64_ABI = new ArchAbi("aarch64", 56, 57, 0x10000);

    record SyscallResult(long value, int errno) {
        boolean isError() {
            return value < 0L;
        }
    }

    private final ArchAbi abi;
    private final MethodHandle syscall1;
    private final MethodHandle syscall2;
    private final MethodHandle syscall4;
    private final MethodHandle syscall6;
    private final MethodHandle mmapHandle;
    private final MethodHandle munmapHandle;

    private IoUringNative(
            ArchAbi abi,
            MethodHandle syscall1,
            MethodHandle syscall2,
            MethodHandle syscall4,
            MethodHandle syscall6,
            MethodHandle mmapHandle,
            MethodHandle munmapHandle) {
        this.abi = abi;
        this.syscall1 = syscall1;
        this.syscall2 = syscall2;
        this.syscall4 = syscall4;
        this.syscall6 = syscall6;
        this.mmapHandle = mmapHandle;
        this.munmapHandle = munmapHandle;
    }

    static boolean isLinuxOs(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).contains("linux");
    }

    static ArchAbi resolveArchAbi(String osArch) {
        if (osArch == null) {
            return null;
        }
        String norm = osArch.trim().toLowerCase(Locale.ROOT);
        if ("amd64".equals(norm) || "x86_64".equals(norm)) {
            return AMD64_ABI;
        }
        if ("aarch64".equals(norm) || "arm64".equals(norm)) {
            return AARCH64_ABI;
        }
        return null;
    }

    static String classifySetupErrno(int errno) {
        return switch (errno) {
            case ERRNO_ENOSYS -> "kernel_enosys";
            case ERRNO_EPERM, ERRNO_EACCES -> "seccomp_eperm";
            case ERRNO_ENOMEM -> "memlock_enomem";
            default -> "ring_init_failed";
        };
    }

    static boolean isDirectUnsupportedErrno(int errno) {
        return errno == ERRNO_EINVAL
                || errno == ERRNO_EOPNOTSUPP
                || errno == ERRNO_EPERM
                || errno == ERRNO_EACCES;
    }

    static IoUringNative bind(ArchAbi abi) {
        Linker linker = Linker.nativeLinker();
        SymbolLookup stdlib = linker.defaultLookup();
        MemorySegment syscallSym = stdlib.find("syscall")
                .orElseThrow(() -> new UnsatisfiedLinkError("libc symbol 'syscall' not found"));
        MemorySegment mmapSym = stdlib.find("mmap")
                .orElseThrow(() -> new UnsatisfiedLinkError("libc symbol 'mmap' not found"));
        MemorySegment munmapSym = stdlib.find("munmap")
                .orElseThrow(() -> new UnsatisfiedLinkError("libc symbol 'munmap' not found"));

        Linker.Option captureErrno = Linker.Option.captureCallState("errno");
        Linker.Option firstVarArg = Linker.Option.firstVariadicArg(1);

        MethodHandle sc1 = linker.downcallHandle(
                syscallSym,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
                captureErrno, firstVarArg);
        MethodHandle sc2 = linker.downcallHandle(
                syscallSym,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
                captureErrno, firstVarArg);
        MethodHandle sc4 = linker.downcallHandle(
                syscallSym,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
                captureErrno, firstVarArg);
        MethodHandle sc6 = linker.downcallHandle(
                syscallSym,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
                captureErrno, firstVarArg);
        MethodHandle mmap = linker.downcallHandle(
                mmapSym,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG),
                captureErrno);
        MethodHandle munmap = linker.downcallHandle(
                munmapSym,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));

        return new IoUringNative(abi, sc1, sc2, sc4, sc6, mmap, munmap);
    }

    ArchAbi abi() {
        return abi;
    }

    MemorySegment allocateCaptureState(Arena arena) {
        return arena.allocate(CAPTURE_LAYOUT);
    }

    SyscallResult ioUringSetup(int entries, MemorySegment params, MemorySegment captureState) {
        try {
            long ret = (long) syscall2.invokeExact(
                    captureState, (long) SYS_IO_URING_SETUP, (long) entries, params.address());
            int err = ret < 0L ? (int) ERRNO_VH.get(captureState, 0L) : 0;
            return new SyscallResult(ret, err);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    SyscallResult ioUringEnter(
            int ringFd, int toSubmit, int minComplete, int flags, MemorySegment captureState) {
        try {
            long ret = (long) syscall6.invokeExact(
                    captureState,
                    (long) SYS_IO_URING_ENTER,
                    (long) ringFd,
                    (long) toSubmit,
                    (long) minComplete,
                    (long) flags,
                    0L,
                    0L);
            int err = ret < 0L ? (int) ERRNO_VH.get(captureState, 0L) : 0;
            return new SyscallResult(ret, err);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    SyscallResult openDirectWrite(Path path) {
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment capture = tmp.allocate(CAPTURE_LAYOUT);
            MemorySegment cPath = tmp.allocateFrom(path.toAbsolutePath().toString(), StandardCharsets.UTF_8);
            int flags = O_WRONLY | O_CREAT | abi.oDirectFlag();
            long ret = (long) syscall4.invokeExact(
                    capture,
                    (long) abi.sysOpenAt(),
                    (long) AT_FDCWD,
                    cPath.address(),
                    (long) flags,
                    (long) FILE_MODE_0644);
            int err = ret < 0L ? (int) ERRNO_VH.get(capture, 0L) : 0;
            return new SyscallResult(ret, err);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    int closeFd(int fd) {
        if (fd < 0) {
            return 0;
        }
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment capture = tmp.allocate(CAPTURE_LAYOUT);
            long ret = (long) syscall1.invokeExact(capture, (long) abi.sysClose(), (long) fd);
            return ret < 0L ? (int) ERRNO_VH.get(capture, 0L) : 0;
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    SyscallResult mmapShared(long length, int fd, long offset, MemorySegment captureState) {
        try {
            long addr = (long) mmapHandle.invokeExact(
                    captureState, 0L, length, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_POPULATE, fd, offset);
            int err = addr == MAP_FAILED ? (int) ERRNO_VH.get(captureState, 0L) : 0;
            return new SyscallResult(addr, err);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    void munmapQuietly(long addr, long length) {
        if (addr == 0L || addr == MAP_FAILED || length <= 0L) {
            return;
        }
        try {
            int ignored = (int) munmapHandle.invokeExact(addr, length);
            if (ignored != 0) {
                // Best-effort cleanup on close/fallback
            }
        } catch (Throwable ignored) {
        }
    }

    static MemorySegment reinterpretMapped(long addr, long length) {
        return MemorySegment.ofAddress(addr).reinterpret(length);
    }

    static int readIntAcquire(MemorySegment segment, long offset) {
        return (int) INT_VH.getAcquire(segment, offset);
    }

    static void writeIntRelease(MemorySegment segment, long offset, int value) {
        INT_VH.setRelease(segment, offset, value);
    }

    private static RuntimeException propagate(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new IllegalStateException("FFM native invocation failed", t);
    }
}
