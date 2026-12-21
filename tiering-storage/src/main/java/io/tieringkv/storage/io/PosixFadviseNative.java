package io.tieringkv.storage.io;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * 纯标准 Java 25 FFM（{@code java.lang.foreign.*}）Linux {@code posix_fadvise} 页缓存管理绑定（Stage 3 / ADR-0405）。
 *
 * <p>工程红线保障：
 * <ul>
 *   <li>零 JNI / 零第三方原生库 / 零 {@code --add-opens} 反射：通过标准 libc {@code open(path, O_RDONLY | O_CLOEXEC, 0)}
 *       （使用 {@link Linker.Option#firstVariadicArg(int)} 严守 {@code linux/amd64} 与 {@code linux/aarch64} C 变参 ABI）
 *       → {@code posix_fadvise(fd, off, len, POSIX_FADV_DONTNEED)} → {@code close(fd)} 完成 inode 级页缓存驱逐，
 *       无常驻额外 FD；</li>
 *   <li>并发 Compaction 删表导致 {@code open()} 返回 {@code ENOENT (2)} 属于正常竞态，静默跳过，不打 WARN、不计错误；</li>
 *   <li>非 Linux OS、不支持架构、缺少 {@code --enable-native-access} 或 libc 符号缺失时全部安全降级为 no-op，
 *       永不抛异常影响数据读写路径；</li>
 *   <li>提供 64 KiB 对齐掩码（{@link #PAGE_ALIGN_MASK}）兼容 4K/16K/64K 内核页大小，规避 Linux {@code mm/fadvise.c}
 *       对非页对齐小区间驱逐 0 页陷阱。</li>
 * </ul>
 */
public final class PosixFadviseNative {

    private static final Logger LOG = LoggerFactory.getLogger(PosixFadviseNative.class);

    /** Linux x86_64 与 aarch64 通用常量（<asm-generic/fcntl.h> & <linux/fadvise.h>）。 */
    public static final int O_RDONLY = 0;
    public static final int O_CLOEXEC = 0x80000;
    public static final int POSIX_FADV_NORMAL = 0;
    public static final int POSIX_FADV_RANDOM = 1;
    public static final int POSIX_FADV_SEQUENTIAL = 2;
    public static final int POSIX_FADV_WILLNEED = 3;
    public static final int POSIX_FADV_DONTNEED = 4;

    public static final int ERRNO_EPERM = 1;
    public static final int ERRNO_ENOENT = 2;
    public static final int ERRNO_EACCES = 13;
    public static final int ERRNO_ENOSYS = 38;

    /** 64 KiB 对齐掩码：同时为 4 KiB / 16 KiB / 64 KiB 内核页大小的整数倍。 */
    public static final long PAGE_ALIGN_BYTES = 64L * 1024L;
    public static final long PAGE_ALIGN_MASK = ~(PAGE_ALIGN_BYTES - 1L);

    private static final StructLayout CAPTURE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO_VH =
            CAPTURE_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("errno"));

    private static final LongAdder ADVISE_CALLS = new LongAdder();
    private static final LongAdder ADVISE_BYTES = new LongAdder();
    private static final LongAdder ADVISE_ERRORS = new LongAdder();

    private static final ProbeResult PROBE = probe(
            System.getProperty("os.name"),
            System.getProperty("os.arch"),
            PosixFadviseNative::bindLibc);

    private PosixFadviseNative() {
    }

    /** 跨平台探测结果（不可变）。 */
    public record ProbeResult(boolean active, String fallbackReason, Bindings bindings) {
    }

    /** 已绑定的 libc 函数句柄集合（包内可见供单测注入验证）。 */
    public record Bindings(MethodHandle openHandle, MethodHandle fadviseHandle, MethodHandle closeHandle) {
    }

    static boolean isLinuxOs(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).contains("linux");
    }

    static boolean isSupportedArch(String osArch) {
        if (osArch == null) {
            return false;
        }
        String norm = osArch.trim().toLowerCase(Locale.ROOT);
        return "amd64".equals(norm) || "x86_64".equals(norm)
                || "aarch64".equals(norm) || "arm64".equals(norm);
    }

    /** 纯函数式探测入口：便于单测在不依赖宿主机的情况下穷尽验证各平台与无权限降级分支。 */
    public static ProbeResult probe(String osName, String osArch, Supplier<Bindings> binder) {
        if (!isLinuxOs(osName)) {
            return new ProbeResult(false, "non_linux_os", null);
        }
        if (!isSupportedArch(osArch)) {
            return new ProbeResult(false, "unsupported_arch", null);
        }
        try {
            Bindings b = binder.get();
            if (b == null || b.openHandle() == null || b.fadviseHandle() == null || b.closeHandle() == null) {
                return new ProbeResult(false, "init_failed", null);
            }
            return new ProbeResult(true, "none", b);
        } catch (IllegalCallerException ex) {
            LOG.warn("Linux posix_fadvise disabled (missing --enable-native-access): {}", ex.getMessage());
            return new ProbeResult(false, "native_access_denied", null);
        } catch (UnsatisfiedLinkError ex) {
            LOG.warn("Linux posix_fadvise disabled (libc symbol unavailable): {}", ex.getMessage());
            return new ProbeResult(false, "symbol_not_found", null);
        } catch (Throwable ex) {
            LOG.warn("Linux posix_fadvise disabled ({}): {}", ex.getClass().getSimpleName(), ex.getMessage());
            return new ProbeResult(false, "init_failed", null);
        }
    }

    private static Bindings bindLibc() {
        Linker linker = Linker.nativeLinker();
        SymbolLookup stdlib = linker.defaultLookup();
        MemorySegment openSym = stdlib.find("open")
                .orElseThrow(() -> new UnsatisfiedLinkError("libc symbol 'open' not found"));
        MemorySegment fadviseSym = stdlib.find("posix_fadvise")
                .orElseThrow(() -> new UnsatisfiedLinkError("libc symbol 'posix_fadvise' not found"));
        MemorySegment closeSym = stdlib.find("close")
                .orElseThrow(() -> new UnsatisfiedLinkError("libc symbol 'close' not found"));

        Linker.Option captureErrno = Linker.Option.captureCallState("errno");
        // ADR-0405 红线 2：严格使用 firstVariadicArg(2) 绑定 3 参 open(path, flags, mode)，遵守 amd64/aarch64 C 变参 ABI
        Linker.Option openVariadic = Linker.Option.firstVariadicArg(2);

        MethodHandle openHandle = linker.downcallHandle(
                openSym,
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT),
                captureErrno,
                openVariadic);
        MethodHandle fadviseHandle = linker.downcallHandle(
                fadviseSym,
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT));
        MethodHandle closeHandle = linker.downcallHandle(
                closeSym,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        return new Bindings(openHandle, fadviseHandle, closeHandle);
    }

    /** 当前运行环境是否已成功激活 Linux FFM {@code posix_fadvise}。 */
    public static boolean isActive() {
        return PROBE.active();
    }

    /** 若未激活，返回结构化降级原因；激活时返回 {@code "none"}。 */
    public static String fallbackReason() {
        return PROBE.fallbackReason();
    }

    public static long adviseCallsTotal() {
        return ADVISE_CALLS.sum();
    }

    public static long adviseBytesTotal() {
        return ADVISE_BYTES.sum();
    }

    public static long adviseErrorsTotal() {
        return ADVISE_ERRORS.sum();
    }

    /**
     * 提示内核丢弃整个文件的干净 OS 页缓存（{@code offset = 0, len = 0, POSIX_FADV_DONTNEED}）。
     *
     * <p>调用方若在写入后调用，须先执行 {@code FileChannel.force(true)} 使脏页落盘变干净。
     *
     * @return 实际向内核成功提交 {@code posix_fadvise} 时返回 {@code true}；降级、文件已删除或失败时返回 {@code false}
     */
    public static boolean adviseDontNeedFile(Path path) {
        return adviseDontNeedFile(path, 0L);
    }

    /** 全文件驱逐并记录近似字节计数（用于指标统计）。 */
    public static boolean adviseDontNeedFile(Path path, long estimatedBytes) {
        return invokeAdvise(PROBE, path, 0L, 0L, Math.max(0L, estimatedBytes), POSIX_FADV_DONTNEED);
    }

    /**
     * 提示内核丢弃文件指定区间 {@code [offset, offset + length)} 的干净 OS 页缓存。
     * 为规避 Linux {@code mm/fadvise.c} 部分页不驱逐陷阱，调用方应尽量传入 64 KiB 对齐区间。
     */
    public static boolean adviseDontNeedRange(Path path, long offset, long length) {
        if (offset < 0L || length <= 0L) {
            return false;
        }
        return invokeAdvise(PROBE, path, offset, length, length, POSIX_FADV_DONTNEED);
    }

    private static boolean invokeAdvise(
            ProbeResult probe, Path path, long offset, long length, long trackedBytes, int advice) {
        if (!probe.active() || path == null) {
            return false;
        }
        Bindings bindings = probe.bindings();
        int fd = -1;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            MemorySegment cPath = arena.allocateFrom(path.toAbsolutePath().toString(), StandardCharsets.UTF_8);
            fd = (int) bindings.openHandle().invokeExact(capture, cPath, O_RDONLY | O_CLOEXEC, 0);
            if (fd < 0) {
                int err = (int) ERRNO_VH.get(capture, 0L);
                // 红线 2：并发 Compaction 删表引发的 ENOENT 属于正常竞态，静默跳过、不打 WARN、不计错误
                if (err == ERRNO_ENOENT) {
                    return false;
                }
                ADVISE_ERRORS.increment();
                return false;
            }
            int rc = (int) bindings.fadviseHandle().invokeExact(fd, offset, length, advice);
            if (rc == 0) {
                ADVISE_CALLS.increment();
                if (trackedBytes > 0L) {
                    ADVISE_BYTES.add(trackedBytes);
                }
                return true;
            }
            ADVISE_ERRORS.increment();
            return false;
        } catch (Throwable ex) {
            ADVISE_ERRORS.increment();
            return false;
        } finally {
            if (fd >= 0) {
                try {
                    int ignored = (int) bindings.closeHandle().invokeExact(fd);
                    if (ignored != 0) {
                        // best-effort close
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
