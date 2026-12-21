package io.tieringkv.memory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 纯 Java 零 JNI Linux cgroup v2 / v1 内存探测器（Innovation A / ADR-0407）：
 * <ul>
 *   <li>优先探测 cgroup v2（{@code cgroup.controllers}），解析 {@code /proc/self/cgroup} 并沿祖先链
 *       自底向上取最严格有限 {@code memory.max / memory.high}，同时兼容容器 cgroup namespace 与宿主机 {@code systemd-run}；</li>
 *   <li>兼容回退 cgroup v1（{@code memory.limit_in_bytes} 与 {@code hierarchical_memory_limit}，过滤 {@code >= 1 PB} 无限哨兵）；</li>
 *   <li>非 Linux / 无权读取 / 无 cgroup 限额时零异常安全降级；定时采样复用 8 KiB 读缓冲、零正则/零 split 重分配。</li>
 * </ul>
 */
public final class CgroupMemoryDetector {

    /** Linux cgroup v1 无限制哨兵通常为 PAGE_ALIGN(LONG_MAX) ≈ 8 EiB；凡 >= 1 PiB 一律视为无限制。 */
    static final long UNLIMITED_THRESHOLD_BYTES = 1L << 50;

    private static final Path DEFAULT_CGROUP_ROOT = Path.of("/sys/fs/cgroup");
    private static final Path DEFAULT_PROC_SELF_CGROUP = Path.of("/proc/self/cgroup");

    private final Path cgroupRoot;
    private final Path procSelfCgroup;
    private final boolean linuxPlatform;
    private final byte[] readScratch = new byte[8192];

    public CgroupMemoryDetector() {
        this(DEFAULT_CGROUP_ROOT, DEFAULT_PROC_SELF_CGROUP, detectLinuxOs());
    }

    /** 测试与自定义环境构造器：支持注入 {@code @TempDir} 模拟任意 cgroup v2 / v1 目录树。 */
    public CgroupMemoryDetector(Path cgroupRoot, Path procSelfCgroup, boolean linuxPlatform) {
        this.cgroupRoot = cgroupRoot == null ? DEFAULT_CGROUP_ROOT : cgroupRoot.toAbsolutePath().normalize();
        this.procSelfCgroup = procSelfCgroup == null ? DEFAULT_PROC_SELF_CGROUP : procSelfCgroup;
        this.linuxPlatform = linuxPlatform;
    }

    public static boolean detectLinuxOs() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("linux");
    }

    /** 采集一次当前进程的 cgroup 内存快照（线程安全、永不抛异常）。 */
    public synchronized CgroupMemorySnapshot sample() {
        if (!linuxPlatform) {
            return CgroupMemorySnapshot.unavailable("non-linux");
        }
        try {
            if (!Files.isDirectory(cgroupRoot)) {
                return CgroupMemorySnapshot.unavailable("cgroup-root-missing");
            }
            if (Files.exists(cgroupRoot.resolve("cgroup.controllers"))) {
                return sampleV2();
            }
            return sampleV1();
        } catch (RuntimeException ex) {
            return CgroupMemorySnapshot.unavailable("probe-error");
        }
    }

    private CgroupMemorySnapshot sampleV2() {
        String relPath = parseV2RelPath();
        Path leaf = resolveSubdirOrRoot(cgroupRoot, relPath);

        long minMax = -1L;
        Path maxOwner = null;
        long minHigh = -1L;
        Path highOwner = null;

        Path cursor = leaf;
        int guard = 0;
        while (cursor != null && cursor.startsWith(cgroupRoot) && guard++ < 64) {
            long maxVal = readLimitFile(cursor.resolve("memory.max"));
            if (maxVal > 0L && (minMax < 0L || maxVal < minMax)) {
                minMax = maxVal;
                maxOwner = cursor;
            }
            long highVal = readLimitFile(cursor.resolve("memory.high"));
            if (highVal > 0L && (minHigh < 0L || highVal < minHigh)) {
                minHigh = highVal;
                highOwner = cursor;
            }
            if (cursor.equals(cgroupRoot)) {
                break;
            }
            cursor = cursor.getParent();
        }

        Path statDir;
        if (minMax > 0L && (minHigh < 0L || minMax <= minHigh)) {
            statDir = maxOwner;
        } else if (minHigh > 0L) {
            statDir = highOwner;
        } else {
            statDir = leaf;
        }

        long current = readNonNegativeLongFile(statDir.resolve("memory.current"));
        long anon = -1L;
        long file = -1L;
        long inactiveFile = -1L;
        int statLen = readSmallFile(statDir.resolve("memory.stat"));
        if (statLen > 0) {
            anon = parseKeyValue(readScratch, statLen, "anon");
            file = parseKeyValue(readScratch, statLen, "file");
            inactiveFile = parseKeyValue(readScratch, statLen, "inactive_file");
        }

        long oomEvents = 0L;
        long highEvents = 0L;
        int evLen = readSmallFile(statDir.resolve("memory.events"));
        if (evLen > 0) {
            long oom = parseKeyValue(readScratch, evLen, "oom");
            long oomKill = parseKeyValue(readScratch, evLen, "oom_kill");
            long high = parseKeyValue(readScratch, evLen, "high");
            oomEvents = Math.max(0L, Math.max(oom, oomKill));
            highEvents = Math.max(0L, high);
        }

        long workingSet = current < 0L ? -1L : Math.max(0L, current - Math.max(0L, inactiveFile));
        String displayPath = relativeLabel(cgroupRoot, statDir);
        String fallbackReason = (minMax <= 0L && minHigh <= 0L) ? "unlimited" : null;
        return new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V2,
                minMax, minHigh, current, workingSet,
                anon, file, inactiveFile,
                oomEvents, highEvents,
                displayPath, fallbackReason);
    }

    private CgroupMemorySnapshot sampleV1() {
        Path memRoot = cgroupRoot.resolve("memory");
        if (!Files.isDirectory(memRoot)) {
            if (Files.exists(cgroupRoot.resolve("memory.limit_in_bytes"))) {
                memRoot = cgroupRoot;
            } else {
                return CgroupMemorySnapshot.unavailable("cgroup-memory-missing");
            }
        }
        String relPath = parseV1MemoryRelPath();
        Path dir = resolveSubdirOrRoot(memRoot, relPath);
        if (!Files.exists(dir.resolve("memory.limit_in_bytes"))) {
            dir = memRoot;
        }
        if (!Files.exists(dir.resolve("memory.limit_in_bytes"))) {
            return CgroupMemorySnapshot.unavailable("cgroup-v1-unreadable");
        }

        long directLimit = readLimitFile(dir.resolve("memory.limit_in_bytes"));
        long current = readNonNegativeLongFile(dir.resolve("memory.usage_in_bytes"));
        long hierLimit = -1L;
        long anon = -1L;
        long file = -1L;
        long inactiveFile = -1L;

        int statLen = readSmallFile(dir.resolve("memory.stat"));
        if (statLen > 0) {
            long rawHier = parseKeyValue(readScratch, statLen, "hierarchical_memory_limit");
            if (rawHier > 0L && rawHier < UNLIMITED_THRESHOLD_BYTES) {
                hierLimit = rawHier;
            }
            anon = parseKeyValue(readScratch, statLen, "total_rss");
            if (anon < 0L) {
                anon = parseKeyValue(readScratch, statLen, "rss");
            }
            file = parseKeyValue(readScratch, statLen, "total_cache");
            if (file < 0L) {
                file = parseKeyValue(readScratch, statLen, "cache");
            }
            inactiveFile = parseKeyValue(readScratch, statLen, "total_inactive_file");
            if (inactiveFile < 0L) {
                inactiveFile = parseKeyValue(readScratch, statLen, "inactive_file");
            }
        }

        long effectiveLimit;
        if (directLimit > 0L && hierLimit > 0L) {
            effectiveLimit = Math.min(directLimit, hierLimit);
        } else {
            effectiveLimit = directLimit > 0L ? directLimit : hierLimit;
        }

        long oomEvents = 0L;
        int oomLen = readSmallFile(dir.resolve("memory.oom_control"));
        if (oomLen > 0) {
            long kills = parseKeyValue(readScratch, oomLen, "oom_kill");
            if (kills > 0L) {
                oomEvents = kills;
            }
        }

        long workingSet = current < 0L ? -1L : Math.max(0L, current - Math.max(0L, inactiveFile));
        String displayPath = relativeLabel(memRoot, dir);
        String fallbackReason = effectiveLimit <= 0L ? "unlimited" : null;
        return new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V1,
                effectiveLimit, -1L, current, workingSet,
                anon, file, inactiveFile,
                oomEvents, 0L,
                displayPath, fallbackReason);
    }

    private String parseV2RelPath() {
        int len = readSmallFile(procSelfCgroup);
        if (len <= 0) {
            return "";
        }
        String content = new String(readScratch, 0, len, StandardCharsets.UTF_8);
        int start = 0;
        while (start < content.length()) {
            int nl = content.indexOf('\n', start);
            int end = nl < 0 ? content.length() : nl;
            if (end - start >= 3 && content.charAt(start) == '0'
                    && content.charAt(start + 1) == ':' && content.charAt(start + 2) == ':') {
                return sanitizeRelPath(content.substring(start + 3, end));
            }
            if (nl < 0) {
                break;
            }
            start = nl + 1;
        }
        return "";
    }

    private String parseV1MemoryRelPath() {
        int len = readSmallFile(procSelfCgroup);
        if (len <= 0) {
            return "";
        }
        String content = new String(readScratch, 0, len, StandardCharsets.UTF_8);
        int start = 0;
        while (start < content.length()) {
            int nl = content.indexOf('\n', start);
            int end = nl < 0 ? content.length() : nl;
            int firstColon = content.indexOf(':', start);
            if (firstColon > start && firstColon < end) {
                int secondColon = content.indexOf(':', firstColon + 1);
                if (secondColon > firstColon && secondColon < end) {
                    String controllers = content.substring(firstColon + 1, secondColon);
                    if (containsController(controllers, "memory")) {
                        return sanitizeRelPath(content.substring(secondColon + 1, end));
                    }
                }
            }
            if (nl < 0) {
                break;
            }
            start = nl + 1;
        }
        return "";
    }

    private static boolean containsController(String controllers, String target) {
        int pos = 0;
        while (pos < controllers.length()) {
            int comma = controllers.indexOf(',', pos);
            int end = comma < 0 ? controllers.length() : comma;
            if (end - pos == target.length() && controllers.regionMatches(pos, target, 0, target.length())) {
                return true;
            }
            if (comma < 0) {
                break;
            }
            pos = comma + 1;
        }
        return false;
    }

    private static String sanitizeRelPath(String raw) {
        String s = raw == null ? "" : raw.trim();
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    private static Path resolveSubdirOrRoot(Path root, String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return root;
        }
        Path candidate = root.resolve(relPath).normalize();
        if (!candidate.startsWith(root) || !Files.isDirectory(candidate)) {
            return root;
        }
        return candidate;
    }

    private static String relativeLabel(Path root, Path target) {
        if (target == null || root == null || target.equals(root)) {
            return "/";
        }
        try {
            return "/" + root.relativize(target).toString().replace('\\', '/');
        } catch (IllegalArgumentException ex) {
            return "/";
        }
    }

    private long readLimitFile(Path path) {
        int len = readSmallFile(path);
        if (len <= 0) {
            return -1L;
        }
        long val = parseUnsignedLong(readScratch, 0, len);
        if (val <= 0L || val >= UNLIMITED_THRESHOLD_BYTES) {
            return -1L;
        }
        return val;
    }

    private long readNonNegativeLongFile(Path path) {
        int len = readSmallFile(path);
        if (len <= 0) {
            return -1L;
        }
        return parseUnsignedLong(readScratch, 0, len);
    }

    private int readSmallFile(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return -1;
        }
        try (InputStream in = Files.newInputStream(path)) {
            int total = 0;
            while (total < readScratch.length) {
                int n = in.read(readScratch, total, readScratch.length - total);
                if (n < 0) {
                    break;
                }
                total += n;
            }
            return total;
        } catch (IOException | SecurityException ex) {
            return -1;
        }
    }

    /** 零分配解析单个非负 ASCII 十进制整数（遇到 "max"/非数字/溢出返回 -1）。 */
    static long parseUnsignedLong(byte[] buf, int offset, int length) {
        int i = offset;
        int end = offset + length;
        while (i < end && isSpace(buf[i])) {
            i++;
        }
        while (end > i && isSpace(buf[end - 1])) {
            end--;
        }
        if (i >= end) {
            return -1L;
        }
        long acc = 0L;
        for (int p = i; p < end; p++) {
            int d = buf[p] - '0';
            if (d < 0 || d > 9) {
                return -1L;
            }
            if (acc > (Long.MAX_VALUE - d) / 10L) {
                return -1L;
            }
            acc = acc * 10L + d;
        }
        return acc;
    }

    /** 零分配解析 {@code key value\n} 格式的 cgroup stat/events 文件。 */
    static long parseKeyValue(byte[] buf, int length, String key) {
        int keyLen = key.length();
        int lineStart = 0;
        while (lineStart < length) {
            int lineEnd = lineStart;
            while (lineEnd < length && buf[lineEnd] != '\n') {
                lineEnd++;
            }
            if (lineEnd - lineStart > keyLen + 1 && isSpace(buf[lineStart + keyLen])) {
                boolean match = true;
                for (int k = 0; k < keyLen; k++) {
                    if (buf[lineStart + k] != (byte) key.charAt(k)) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return parseUnsignedLong(buf, lineStart + keyLen + 1, lineEnd - (lineStart + keyLen + 1));
                }
            }
            lineStart = lineEnd + 1;
        }
        return -1L;
    }

    private static boolean isSpace(byte b) {
        return b == ' ' || b == '\t' || b == '\r' || b == '\n';
    }
}
