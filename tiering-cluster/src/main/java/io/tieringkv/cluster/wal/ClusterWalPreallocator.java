package io.tieringkv.cluster.wal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * 集群持久化日志通用渐进预分配与零尾工具（Wave 11B / ADR-0400）：
 * <ul>
 *   <li><b>实写物理零块（严禁稀疏文件）</b>：使用 64 KiB 静态只读 {@code DirectByteBuffer} 切片实写清零扩容区间，
 *       并单次 {@code force(true)} 固化 {@code inode.i_size} 与物理 extent，确保后续前台 {@code force(false)}
 *       退化为纯原地数据刷盘（消除 {@code ext4 jbd2} 元数据提交）；</li>
 *   <li><b>渐进定长步进</b>：首次写惰性触发 {@code 256 KiB -> 1 MiB -> 4 MiB}（此后固定 {@code +4 MiB}），
 *       兼顾单测/64 MiB 混沌盘小空间与高吞吐稳态分摊；</li>
 *   <li><b>Fail-Closed 回滚</b>：{@code ENOSPC} 扩容失败立即 {@code truncate(prevAllocated)} 恢复原尺寸；
 *       已预分配区内写盘失败尽力清零写区间；正常封口/关闭精确截断零尾。</li>
 * </ul>
 */
public final class ClusterWalPreallocator {

    public static final String PREALLOCATE_CLI_KEY = "cluster-wal-preallocate";
    public static final String PREALLOCATE_PROP = "tieringkv.cluster.wal.preallocate";
    public static final String PREALLOCATE_ENV = "TIERING_CLUSTER_WAL_PREALLOCATE";

    public static final String PREALLOC_BYTES_CLI_KEY = "cluster-wal-prealloc-bytes";
    public static final String PREALLOC_BYTES_PROP = "tieringkv.cluster.wal.prealloc-bytes";
    public static final String PREALLOC_BYTES_ENV = "TIERING_CLUSTER_WAL_PREALLOC_BYTES";

    public static final long INITIAL_STEP_BYTES = 256L * 1024L;
    public static final long MID_STEP_BYTES = 1024L * 1024L;
    public static final long DEFAULT_MAX_STEP_BYTES = 4L * 1024L * 1024L;
    public static final long MIN_MAX_STEP_BYTES = 64L * 1024L;
    public static final long MAX_MAX_STEP_BYTES = 64L * 1024L * 1024L;
    public static final int BLOCK_ALIGN_BYTES = 4 * 1024;
    public static final int ZERO_CHUNK_BYTES = 64 * 1024;

    /** 64 KiB 只读 Direct 零缓冲（包内安全共享，绝不对外逃逸，严守 P0-10 零 UAF）。 */
    private static final ByteBuffer ZERO_CHUNK =
            ByteBuffer.allocateDirect(ZERO_CHUNK_BYTES).asReadOnlyBuffer();

    private ClusterWalPreallocator() {
    }

    /** 集群 WAL 预分配配置（Wave 11B / ADR-0400 一键回退开关）。 */
    public record PreallocConfig(boolean enabled, long maxStepBytes) {
        public PreallocConfig {
            if (maxStepBytes < MIN_MAX_STEP_BYTES || maxStepBytes > MAX_MAX_STEP_BYTES) {
                throw new IllegalArgumentException(
                        "invalid " + PREALLOC_BYTES_CLI_KEY + ": " + maxStepBytes
                                + " (expected [" + MIN_MAX_STEP_BYTES + ", " + MAX_MAX_STEP_BYTES + "])");
            }
            maxStepBytes = alignUp(maxStepBytes, BLOCK_ALIGN_BYTES);
        }

        public static PreallocConfig defaults() {
            return resolve(Map.of(), System::getProperty, System::getenv);
        }

        public static PreallocConfig enabledDefault() {
            return new PreallocConfig(true, DEFAULT_MAX_STEP_BYTES);
        }

        public static PreallocConfig disabled() {
            return new PreallocConfig(false, DEFAULT_MAX_STEP_BYTES);
        }

        public static PreallocConfig of(boolean enabled, long maxStepBytes) {
            return new PreallocConfig(enabled, maxStepBytes);
        }

        /** 按 {@code CLI > JVM -D > ENV > 默认(true, 4 MiB)} 解析，非法值 Fail-Closed。 */
        public static PreallocConfig resolve(Map<String, String> options,
                                             Function<String, String> sysProps,
                                             Function<String, String> env) {
            boolean enabled = parseBooleanOption(
                    firstNonBlank(options, PREALLOCATE_CLI_KEY, sysProps, PREALLOCATE_PROP, env, PREALLOCATE_ENV),
                    true, PREALLOCATE_CLI_KEY);
            long maxStep = parseLongOption(
                    firstNonBlank(options, PREALLOC_BYTES_CLI_KEY, sysProps, PREALLOC_BYTES_PROP,
                            env, PREALLOC_BYTES_ENV),
                    DEFAULT_MAX_STEP_BYTES, PREALLOC_BYTES_CLI_KEY);
            return new PreallocConfig(enabled, maxStep);
        }
    }

    /** 计算下次扩容目标大小（4 KiB 对齐，渐进 {@code 256 KiB -> 1 MiB -> maxStep -> +maxStep}）。 */
    public static long nextTargetSize(long currentAllocated, long requiredEnd, long maxStepBytes) {
        if (requiredEnd <= currentAllocated) {
            return currentAllocated;
        }
        long stepTarget;
        if (currentAllocated < INITIAL_STEP_BYTES) {
            stepTarget = Math.min(INITIAL_STEP_BYTES, maxStepBytes);
        } else if (currentAllocated < MID_STEP_BYTES) {
            stepTarget = Math.min(MID_STEP_BYTES, maxStepBytes);
        } else if (currentAllocated < maxStepBytes) {
            stepTarget = maxStepBytes;
        } else {
            stepTarget = Math.addExact(currentAllocated, maxStepBytes);
        }
        return alignUp(Math.max(stepTarget, requiredEnd), BLOCK_ALIGN_BYTES);
    }

    /**
     * 确保底层文件已实际分配至少 {@code requiredEnd} 字节物理零块（非稀疏文件）。
     * 若扩容期间遭遇 {@code ENOSPC}/{@code EROFS}，立即截断回退至 {@code currentAllocated} 并原样抛异常。
     */
    public static long ensureCapacity(FileChannel channel,
                                      long currentAllocated,
                                      long requiredEnd,
                                      long maxStepBytes) throws IOException {
        if (requiredEnd <= currentAllocated) {
            return currentAllocated;
        }
        long target = nextTargetSize(currentAllocated, requiredEnd, maxStepBytes);
        long pos = currentAllocated;
        try {
            while (pos < target) {
                int chunk = (int) Math.min(ZERO_CHUNK_BYTES, target - pos);
                ByteBuffer zeros = ZERO_CHUNK.duplicate();
                zeros.position(0).limit(chunk);
                while (zeros.hasRemaining()) {
                    int written = channel.write(zeros, pos);
                    if (written <= 0) {
                        throw new IOException("short zero-fill write during preallocation at offset=" + pos);
                    }
                    pos += written;
                }
            }
            // 固化本次扩容的物理 extent 与 inode.i_size，使后续高频 force(false) 零元数据刷盘
            channel.force(true);
            return target;
        } catch (IOException ex) {
            try {
                channel.truncate(currentAllocated);
                channel.force(true);
            } catch (IOException ignored) {
                // ENOSPC/EROFS 回退尽力而为，不掩盖原始 I/O 异常
            }
            throw ex;
        }
    }

    /** 定位写入整个 {@code buf}（从 {@code startPos} 起循环写完，不依赖共享通道游标）。 */
    public static long writeFullyAt(FileChannel channel, ByteBuffer buf, long startPos) throws IOException {
        long pos = startPos;
        while (buf.hasRemaining()) {
            int written = channel.write(buf, pos);
            if (written <= 0) {
                throw new IOException("short positional write at offset=" + pos);
            }
            pos += written;
        }
        return pos;
    }

    /** 已预分配区内写盘失败后的尽力清零回滚（防止半写帧在重启时被误读）。 */
    public static void zeroRangeBestEffort(FileChannel channel, long startOffset, long length) {
        if (length <= 0L) {
            return;
        }
        try {
            long pos = startOffset;
            long end = startOffset + length;
            while (pos < end) {
                int chunk = (int) Math.min(ZERO_CHUNK_BYTES, end - pos);
                ByteBuffer zeros = ZERO_CHUNK.duplicate();
                zeros.position(0).limit(chunk);
                while (zeros.hasRemaining()) {
                    int written = channel.write(zeros, pos);
                    if (written <= 0) {
                        return;
                    }
                    pos += written;
                }
            }
            channel.force(false);
        } catch (IOException ignored) {
            // 磁盘故障回滚尽力而为，不掩盖原始 I/O 异常
        }
    }

    /** 封口或正常关闭时精确截断预分配尾零至 {@code logicalPos} 并 {@code force(true)}。 */
    public static void compactAndForce(FileChannel channel,
                                       long logicalPos,
                                       long currentAllocated) throws IOException {
        long physicalSize = Math.max(currentAllocated, channel.size());
        if (physicalSize > logicalPos) {
            channel.truncate(logicalPos);
        }
        channel.force(true);
    }

    /** 校验输入流剩余字节是否 100% 为 {@code 0x00}（预分配零尾识别；遇任意非零字节即返回 {@code false}）。 */
    public static boolean isRemainingAllZero(InputStream in) throws IOException {
        byte[] buf = new byte[8192];
        int read;
        while ((read = in.read(buf)) != -1) {
            for (int i = 0; i < read; i++) {
                if (buf[i] != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    public static long alignUp(long value, int alignment) {
        long mask = alignment - 1L;
        return (value + mask) & ~mask;
    }

    private static String firstNonBlank(Map<String, String> options, String cliKey,
                                        Function<String, String> sysProps, String propKey,
                                        Function<String, String> env, String envKey) {
        String cli = options == null ? null : options.get(cliKey);
        if (cli != null && !cli.isBlank()) {
            return cli.trim();
        }
        String prop = sysProps == null ? null : sysProps.apply(propKey);
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String envVal = env == null ? null : env.apply(envKey);
        if (envVal != null && !envVal.isBlank()) {
            return envVal.trim();
        }
        return null;
    }

    private static boolean parseBooleanOption(String raw, boolean defaultVal, String name) {
        if (raw == null) {
            return defaultVal;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if ("true".equals(lower)) {
            return true;
        }
        if ("false".equals(lower)) {
            return false;
        }
        throw new IllegalArgumentException(
                "invalid boolean option " + name + ": '" + raw + "' (expected true or false)");
    }

    private static long parseLongOption(String raw, long defaultVal, String name) {
        if (raw == null) {
            return defaultVal;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid numeric option " + name + ": '" + raw + "'", ex);
        }
    }
}
