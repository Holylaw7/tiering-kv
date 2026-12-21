package io.tieringkv.memory;

/**
 * Linux cgroup v2/v1 内存快照（Innovation A / ADR-0407，零 JNI 纯 JDK 探测结果）。
 *
 * <p>核心口径：
 * <ul>
 *   <li>{@code effectiveLimitBytes()} 取 {@code memory.max} 与 {@code memory.high} 中的最小有限正值；</li>
 *   <li>{@code workingSetBytes = max(0, currentBytes - inactiveFileBytes)}，与 Kubernetes
 *       {@code container_memory_working_set_bytes} 同口径，规避 ZGC 多重虚拟映射虚高与可回收干净页缓存干扰。</li>
 * </ul>
 */
public record CgroupMemorySnapshot(
        CgroupVersion version,
        long limitBytes,
        long highBytes,
        long currentBytes,
        long workingSetBytes,
        long anonBytes,
        long fileBytes,
        long inactiveFileBytes,
        long oomEvents,
        long highEvents,
        String cgroupPath,
        String fallbackReason) {

    public enum CgroupVersion {
        V2("v2"),
        V1("v1"),
        NONE("none");

        private final String label;

        CgroupVersion(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public static CgroupMemorySnapshot unavailable(String reason) {
        return new CgroupMemorySnapshot(
                CgroupVersion.NONE,
                -1L, -1L, -1L, -1L, -1L, -1L, -1L,
                0L, 0L,
                "none",
                reason == null || reason.isBlank() ? "unavailable" : reason);
    }

    /** 有效容器内存上限（取 memory.max 与 memory.high 中最小有限正值；无限/不可用返回 -1）。 */
    public long effectiveLimitBytes() {
        if (limitBytes > 0L && highBytes > 0L) {
            return Math.min(limitBytes, highBytes);
        }
        if (limitBytes > 0L) {
            return limitBytes;
        }
        if (highBytes > 0L) {
            return highBytes;
        }
        return -1L;
    }

    /** 是否检测到真实有限的容器内存配额。 */
    public boolean hasFiniteLimit() {
        return version != CgroupVersion.NONE && effectiveLimitBytes() > 0L;
    }

    /** 不可回收工作集占有效容器限额的比例（{@code workingSet / effectiveLimit}）。 */
    public double workingSetRatio() {
        long eff = effectiveLimitBytes();
        if (eff <= 0L || workingSetBytes < 0L) {
            return 0.0;
        }
        return workingSetBytes / (double) eff;
    }

    /** 总记账内存占有效容器限额的比例（{@code current / effectiveLimit}，含页缓存）。 */
    public double totalRatio() {
        long eff = effectiveLimitBytes();
        if (eff <= 0L || currentBytes < 0L) {
            return 0.0;
        }
        return currentBytes / (double) eff;
    }
}
