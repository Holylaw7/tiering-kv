package io.tieringkv.memory;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 运行期 cgroup 内存自感知闭环控制器（Innovation A / ADR-0407）：
 * <ul>
 *   <li>单守护线程低频（默认 1s）零重分配采样 Linux cgroup v2/v1 内存水位，按真实不可回收工作集比例
 *       {@code workingSet / effectiveLimit} 与总记账比例 {@code current / effectiveLimit} 驱动 4 档滞回状态机；</li>
 *   <li>严格带滞回带（7%–8%）与降级冷却期（2s）/ 缓存渐进恢复步进（每 5s +25%），杜绝贴边水位抖动；</li>
 *   <li>所有动作严守 7 层无环锁序与 {@code P0-10} 零堆外 UAF：异步 {@code fadvise}、提前异步 Flush、
 *       分片写锁内动态收缩 {@code BlockCache} + {@code MemoryPool.trimIdle()}、临界态 L3 外写入背压。</li>
 * </ul>
 */
public final class CgroupMemoryAutopilot implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CgroupMemoryAutopilot.class);

    public static final long DEFAULT_SAMPLE_INTERVAL_MILLIS = 1000L;
    public static final long DEFAULT_DOWNGRADE_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(2L);
    public static final long DEFAULT_RECOVERY_STEP_NANOS = TimeUnit.SECONDS.toNanos(5L);
    public static final long DEFAULT_HIGH_FLUSH_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(5L);
    public static final long DEFAULT_FADVISE_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(5L);
    public static final long PURE_PAGECACHE_FADVISE_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30L);

    static final double ELEVATED_ENTER_WS = 0.80;
    static final double ELEVATED_ENTER_TOTAL = 0.95;
    static final double ELEVATED_EXIT_WS = 0.72;
    static final double ELEVATED_EXIT_TOTAL = 0.88;
    static final double PURE_PAGECACHE_TARGET_TOTAL = 0.87;
    static final long PURE_PAGECACHE_MIN_RELEASE_BYTES = 64L << 10; // 64 KiB 页对齐下限（v7.3.3 M1-P2-12）
    static final double PURE_PAGECACHE_MAX_RELEASE_RATIO = 0.25; // 单次最多卸压 25% 限额（适配大容器一次退出）
    static final long PURE_PAGECACHE_MAX_RELEASE_BYTES = 80L << 20;

    static final double HIGH_ENTER_WS = 0.87;
    static final double HIGH_EXIT_WS = 0.80;

    static final double CRITICAL_ENTER_WS = 0.93;
    static final double CRITICAL_EXIT_WS = 0.86;

    static final long FILE_CACHE_FADVISE_THRESHOLD_BYTES = 32L << 20;
    static final long HIGH_CACHE_FLOOR_BYTES = 4L << 20;
    static final long CRITICAL_CACHE_FLOOR_BYTES = 2L << 20;

    public enum PressureLevel {
        DISABLED(-1, "disabled"),
        NORMAL(0, "normal"),
        ELEVATED(1, "elevated"),
        HIGH(2, "high"),
        CRITICAL(3, "critical");

        private final int code;
        private final String label;

        PressureLevel(int code, String label) {
            this.code = code;
            this.label = label;
        }

        public int code() {
            return code;
        }

        public String label() {
            return label;
        }
    }

    public record Snapshot(
            MemoryAutopilotMode mode,
            boolean active,
            PressureLevel level,
            double pressureRatio,
            long effectiveBlockCacheMaxBytes,
            long baseBlockCacheMaxBytes,
            long flushTriggers,
            long cacheShrinks,
            long fadviseTriggers,
            long backpressureActivations,
            boolean externalBackpressureActive,
            CgroupMemorySnapshot cgroup) {
    }

    private final MemoryAutopilotMode mode;
    private final Supplier<CgroupMemorySnapshot> sampler;
    private final BlockCache blockCache;
    private final MemoryPool memoryPool;
    private final LongSupplier memTableUsedSupplier;
    private final LongSupplier memTableMaxSupplier;
    private final Runnable flushTrigger;
    private final LongConsumer fadviseTrigger;
    private final Consumer<Boolean> backpressureSetter;
    private final LongSupplier nanoTimeSource;
    private final long sampleIntervalMillis;
    private final long downgradeCooldownNanos;
    private final long recoveryStepNanos;
    private final long baseBlockCacheMaxBytes;

    private volatile boolean active;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile ScheduledExecutorService scheduler;

    // 仅在单线程 evaluateOnce / 构造期访问
    private PressureLevel currentLevel;
    private boolean elevatedByWorkingSet;
    private long lastTransitionNanos;
    private long lastRecoveryStepNanos;
    private long lastHighFlushNanos;
    private long lastFadviseNanos;
    private long currentBlockCacheTargetBytes;
    private boolean backpressureActive;
    private long flushTriggers;
    private long cacheShrinks;
    private long fadviseTriggers;
    private long backpressureActivations;

    private volatile Snapshot latestSnapshot;

    public CgroupMemoryAutopilot(
            MemoryAutopilotMode mode,
            CgroupMemorySnapshot initialSample,
            Supplier<CgroupMemorySnapshot> sampler,
            BlockCache blockCache,
            MemoryPool memoryPool,
            LongSupplier memTableUsedSupplier,
            LongSupplier memTableMaxSupplier,
            Runnable flushTrigger,
            Runnable fadviseTrigger,
            Consumer<Boolean> backpressureSetter) {
        this(mode, initialSample, sampler, blockCache, memoryPool,
                memTableUsedSupplier, memTableMaxSupplier, flushTrigger,
                fadviseTrigger == null ? ignored -> { } : ignored -> fadviseTrigger.run(),
                backpressureSetter,
                System::nanoTime, DEFAULT_SAMPLE_INTERVAL_MILLIS,
                DEFAULT_DOWNGRADE_COOLDOWN_NANOS, DEFAULT_RECOVERY_STEP_NANOS,
                true);
    }

    public CgroupMemoryAutopilot(
            MemoryAutopilotMode mode,
            CgroupMemorySnapshot initialSample,
            Supplier<CgroupMemorySnapshot> sampler,
            BlockCache blockCache,
            MemoryPool memoryPool,
            LongSupplier memTableUsedSupplier,
            LongSupplier memTableMaxSupplier,
            Runnable flushTrigger,
            Runnable fadviseTrigger,
            Consumer<Boolean> backpressureSetter,
            LongSupplier nanoTimeSource,
            long sampleIntervalMillis,
            long downgradeCooldownNanos,
            long recoveryStepNanos) {
        this(mode, initialSample, sampler, blockCache, memoryPool,
                memTableUsedSupplier, memTableMaxSupplier, flushTrigger,
                fadviseTrigger == null ? ignored -> { } : ignored -> fadviseTrigger.run(),
                backpressureSetter, nanoTimeSource, sampleIntervalMillis,
                downgradeCooldownNanos, recoveryStepNanos,
                true);
    }

    /** 构造支持按目标字节精准页缓存卸压（{@code targetBytes <= 0} 表示全量）的 Autopilot 实例。 */
    public static CgroupMemoryAutopilot withTargetedFadvise(
            MemoryAutopilotMode mode,
            CgroupMemorySnapshot initialSample,
            Supplier<CgroupMemorySnapshot> sampler,
            BlockCache blockCache,
            MemoryPool memoryPool,
            LongSupplier memTableUsedSupplier,
            LongSupplier memTableMaxSupplier,
            Runnable flushTrigger,
            LongConsumer fadviseTargetTrigger,
            Consumer<Boolean> backpressureSetter) {
        return new CgroupMemoryAutopilot(
                mode, initialSample, sampler, blockCache, memoryPool,
                memTableUsedSupplier, memTableMaxSupplier, flushTrigger,
                fadviseTargetTrigger, backpressureSetter,
                System::nanoTime, DEFAULT_SAMPLE_INTERVAL_MILLIS,
                DEFAULT_DOWNGRADE_COOLDOWN_NANOS, DEFAULT_RECOVERY_STEP_NANOS,
                true);
    }

    /** 可注入时钟与冷却参数的精准页缓存卸压工厂（供确定性单测）。 */
    public static CgroupMemoryAutopilot withTargetedFadvise(
            MemoryAutopilotMode mode,
            CgroupMemorySnapshot initialSample,
            Supplier<CgroupMemorySnapshot> sampler,
            BlockCache blockCache,
            MemoryPool memoryPool,
            LongSupplier memTableUsedSupplier,
            LongSupplier memTableMaxSupplier,
            Runnable flushTrigger,
            LongConsumer fadviseTargetTrigger,
            Consumer<Boolean> backpressureSetter,
            LongSupplier nanoTimeSource,
            long sampleIntervalMillis,
            long downgradeCooldownNanos,
            long recoveryStepNanos) {
        return new CgroupMemoryAutopilot(
                mode, initialSample, sampler, blockCache, memoryPool,
                memTableUsedSupplier, memTableMaxSupplier, flushTrigger,
                fadviseTargetTrigger, backpressureSetter, nanoTimeSource,
                sampleIntervalMillis, downgradeCooldownNanos, recoveryStepNanos,
                true);
    }

    private CgroupMemoryAutopilot(
            MemoryAutopilotMode mode,
            CgroupMemorySnapshot initialSample,
            Supplier<CgroupMemorySnapshot> sampler,
            BlockCache blockCache,
            MemoryPool memoryPool,
            LongSupplier memTableUsedSupplier,
            LongSupplier memTableMaxSupplier,
            Runnable flushTrigger,
            LongConsumer fadviseTargetTrigger,
            Consumer<Boolean> backpressureSetter,
            LongSupplier nanoTimeSource,
            long sampleIntervalMillis,
            long downgradeCooldownNanos,
            long recoveryStepNanos,
            boolean internalMarker) {
        this.mode = mode == null ? MemoryAutopilotMode.AUTO : mode;
        this.sampler = sampler;
        this.blockCache = blockCache;
        this.memoryPool = memoryPool;
        this.memTableUsedSupplier = memTableUsedSupplier == null ? () -> 0L : memTableUsedSupplier;
        this.memTableMaxSupplier = memTableMaxSupplier == null ? () -> 0L : memTableMaxSupplier;
        this.flushTrigger = flushTrigger == null ? () -> { } : flushTrigger;
        this.fadviseTrigger = fadviseTargetTrigger == null ? ignored -> { } : fadviseTargetTrigger;
        this.backpressureSetter = backpressureSetter == null ? ignored -> { } : backpressureSetter;
        this.nanoTimeSource = nanoTimeSource == null ? System::nanoTime : nanoTimeSource;
        this.sampleIntervalMillis = Math.max(50L, sampleIntervalMillis);
        this.downgradeCooldownNanos = Math.max(0L, downgradeCooldownNanos);
        this.recoveryStepNanos = Math.max(0L, recoveryStepNanos);
        this.baseBlockCacheMaxBytes = blockCache == null ? 0L : Math.max(0L, blockCache.maxBytes());
        this.currentBlockCacheTargetBytes = blockCache == null ? 0L : blockCache.effectiveMaxBytes();

        CgroupMemorySnapshot first = initialSample != null
                ? initialSample
                : (sampler != null ? sampler.get() : CgroupMemorySnapshot.unavailable("no-sampler"));
        boolean finite = first != null && first.hasFiniteLimit();
        if (this.mode == MemoryAutopilotMode.OFF) {
            this.active = false;
            this.currentLevel = PressureLevel.DISABLED;
        } else if (finite) {
            this.active = true;
            this.currentLevel = PressureLevel.NORMAL;
        } else {
            this.active = false;
            this.currentLevel = PressureLevel.DISABLED;
            if (this.mode == MemoryAutopilotMode.ON) {
                log.warn("memory.autopilot=on requested but no finite cgroup limit detected (reason={}); "
                        + "falling back to JVM heap guardrail", first == null ? "null" : first.fallbackReason());
            }
        }
        long now = this.nanoTimeSource.getAsLong();
        this.lastTransitionNanos = now;
        this.lastRecoveryStepNanos = now;
        this.latestSnapshot = buildSnapshot(first == null ? CgroupMemorySnapshot.unavailable("null") : first);
    }

    public boolean isActive() {
        return active;
    }

    public Snapshot snapshot() {
        return latestSnapshot;
    }

    /** 启动低频后台巡检线程（仅 OFF 或已关闭时为安全 no-op；AUTO/ON 允许首次采样失败后持续重探测并自愈激活，M1-P2-11）。 */
    public void start() {
        if (mode == MemoryAutopilotMode.OFF || closed.get()) {
            return;
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tiering-mem-autopilot");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = exec;
        exec.scheduleWithFixedDelay(this::safeTick, sampleIntervalMillis, sampleIntervalMillis, TimeUnit.MILLISECONDS);
    }

    private void safeTick() {
        if (closed.get()) {
            return;
        }
        try {
            evaluateOnce();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) {
                throw vme;
            }
            log.debug("Autopilot tick encountered non-fatal error: {}", t.getMessage());
        }
    }

    /** 单次同步评估与动作执行（线程安全，亦供单测确定性驱动）。 */
    public synchronized Snapshot evaluateOnce() {
        if (mode == MemoryAutopilotMode.OFF || closed.get()) {
            return latestSnapshot;
        }
        CgroupMemorySnapshot cg = sampler == null
                ? CgroupMemorySnapshot.unavailable("no-sampler")
                : sampler.get();
        if (!active) {
            // v7.3.3 M1-P2-11：启动首采无有限限额后允许后续周期重探测；一旦出现有限限额立即激活状态机
            if (cg == null || !cg.hasFiniteLimit()) {
                latestSnapshot = buildSnapshot(cg == null ? CgroupMemorySnapshot.unavailable("null") : cg);
                return latestSnapshot;
            }
            this.active = true;
            this.currentLevel = PressureLevel.NORMAL;
            long activatedAt = nanoTimeSource.getAsLong();
            this.lastTransitionNanos = activatedAt;
            this.lastRecoveryStepNanos = activatedAt;
            log.info("Memory Autopilot activated dynamically after finite cgroup limit detected (limitBytes={})",
                    cg.effectiveLimitBytes());
        }
        if (cg == null || !cg.hasFiniteLimit()) {
            // v7.3.3 M1-P1-08：cgroup 限额消失或变为无界时立即解除外部写背压并重置压力状态与缓存上限，避免永久卡死 CRITICAL
            releaseBackpressureIfNeeded();
            if (blockCache != null && baseBlockCacheMaxBytes > 0L
                    && currentBlockCacheTargetBytes < baseBlockCacheMaxBytes) {
                currentBlockCacheTargetBytes = blockCache.setEffectiveMaxBytes(baseBlockCacheMaxBytes);
            }
            elevatedByWorkingSet = false;
            if (currentLevel != PressureLevel.DISABLED) {
                currentLevel = PressureLevel.NORMAL;
            }
            latestSnapshot = buildSnapshot(cg == null ? CgroupMemorySnapshot.unavailable("null") : cg);
            return latestSnapshot;
        }
        if (cg.currentBytes() < 0L || cg.workingSetBytes() < 0L) {
            // v7.3.3 M1-P2-10：memory.current 瞬时读取失败时严禁按 0.0 fail-open 降级解背压，维持当前级别等待下次采样
            latestSnapshot = buildSnapshot(cg);
            return latestSnapshot;
        }

        long now = nanoTimeSource.getAsLong();
        double wsRatio = cg.workingSetRatio();
        double totalRatio = cg.totalRatio();

        PressureLevel prev = currentLevel;
        PressureLevel next = computeNextLevel(prev, wsRatio, totalRatio, now);
        if (next == PressureLevel.NORMAL || next == PressureLevel.DISABLED) {
            elevatedByWorkingSet = false;
        } else if (wsRatio >= ELEVATED_ENTER_WS) {
            elevatedByWorkingSet = true;
        }
        if (next != prev) {
            currentLevel = next;
            lastTransitionNanos = now;
            if (next == PressureLevel.NORMAL) {
                lastRecoveryStepNanos = now;
            }
            if (next == PressureLevel.HIGH || next == PressureLevel.CRITICAL) {
                OpsStructuredLog.warn(log, OpsEventCode.NET_BACKPRESSURE_STATE_CHANGE,
                        "Memory Autopilot transition: " + prev.label() + " -> " + next.label(),
                        "from", prev.label(),
                        "to", next.label(),
                        "workingSetRatio", Double.parseDouble(String.format(java.util.Locale.ROOT, "%.3f", wsRatio)),
                        "totalRatio", Double.parseDouble(String.format(java.util.Locale.ROOT, "%.3f", totalRatio)),
                        "limitBytes", cg.effectiveLimitBytes());
            } else {
                OpsStructuredLog.info(log, OpsEventCode.NET_BACKPRESSURE_STATE_CHANGE,
                        "Memory Autopilot transition: " + prev.label() + " -> " + next.label(),
                        "from", prev.label(),
                        "to", next.label(),
                        "workingSetRatio", Double.parseDouble(String.format(java.util.Locale.ROOT, "%.3f", wsRatio)),
                        "totalRatio", Double.parseDouble(String.format(java.util.Locale.ROOT, "%.3f", totalRatio)),
                        "limitBytes", cg.effectiveLimitBytes());
            }
        }

        applyLevelActions(next, cg, wsRatio, totalRatio, now);
        latestSnapshot = buildSnapshot(cg);
        return latestSnapshot;
    }

    private PressureLevel computeNextLevel(PressureLevel cur, double ws, double total, long now) {
        // 1) 紧急升级：零冷却即时响应防 OOM
        if (ws >= CRITICAL_ENTER_WS) {
            return PressureLevel.CRITICAL;
        }
        if (ws >= HIGH_ENTER_WS) {
            if (cur == PressureLevel.CRITICAL) {
                return PressureLevel.CRITICAL; // 仍在 >= 0.85 滞回带内保持 CRITICAL
            }
            return PressureLevel.HIGH;
        }
        if (ws >= ELEVATED_ENTER_WS || total >= ELEVATED_ENTER_TOTAL) {
            if (cur == PressureLevel.CRITICAL) {
                // v7.3.3 M1-P2-13：显式检查 ws < CRITICAL_EXIT_WS(0.86)，使 86% 滞回退出门限真实生效
                return (ws < CRITICAL_EXIT_WS && canDowngrade(now)) ? PressureLevel.HIGH : PressureLevel.CRITICAL;
            }
            if (cur == PressureLevel.HIGH) {
                return (ws < HIGH_EXIT_WS && canDowngrade(now)) ? PressureLevel.ELEVATED : PressureLevel.HIGH;
            }
            return PressureLevel.ELEVATED;
        }

        // 2) 逐级滞回降级：须同时越过滞回退出门限并满足冷却期
        if (!canDowngrade(now)) {
            return cur;
        }
        return switch (cur) {
            case CRITICAL -> ws < CRITICAL_EXIT_WS ? PressureLevel.HIGH : PressureLevel.CRITICAL;
            case HIGH -> ws < HIGH_EXIT_WS ? PressureLevel.ELEVATED : PressureLevel.HIGH;
            case ELEVATED -> {
                boolean wsClear = elevatedByWorkingSet ? (ws < ELEVATED_EXIT_WS) : (ws < ELEVATED_ENTER_WS);
                yield (wsClear && total < ELEVATED_EXIT_TOTAL)
                        ? PressureLevel.NORMAL
                        : PressureLevel.ELEVATED;
            }
            default -> PressureLevel.NORMAL;
        };
    }

    private boolean canDowngrade(long now) {
        return downgradeCooldownNanos <= 0L || (now - lastTransitionNanos) >= downgradeCooldownNanos;
    }

    private void applyLevelActions(
            PressureLevel level, CgroupMemorySnapshot cg, double wsRatio, double totalRatio, long now) {
        long memUsed = Math.max(0L, memTableUsedSupplier.getAsLong());
        long memMax = Math.max(1L, memTableMaxSupplier.getAsLong());
        double memRatio = memUsed / (double) memMax;
        // 仅用真实可回收页缓存（inactive_file / current - workingSet），避免 ZGC memfd 堆被计入 file 触发误扫
        long reclaimableFileBytes = cg.inactiveFileBytes() > 0L
                ? cg.inactiveFileBytes()
                : Math.max(0L, cg.currentBytes() - cg.workingSetBytes());

        switch (level) {
            case NORMAL -> {
                releaseBackpressureIfNeeded();
                maybeRecoverBlockCache(now);
            }
            case ELEVATED -> {
                releaseBackpressureIfNeeded();
                if (wsRatio >= ELEVATED_ENTER_WS && reclaimableFileBytes >= FILE_CACHE_FADVISE_THRESHOLD_BYTES) {
                    maybeTriggerFadvise(now, false, DEFAULT_FADVISE_COOLDOWN_NANOS, 0L);
                } else if (totalRatio >= ELEVATED_EXIT_TOTAL) {
                    // v7.3.3 M1-P2-12：按容器限额精确计算超额页缓存（目标压回 87% < 88% 退出线），
                    // 取消固定 32~80 MiB 截断（小容器不过度卸压、大容器可一次退出且滞留 [0.88, 0.95) 时冷却后继续收敛）
                    long limitBytes = Math.max(0L, cg.effectiveLimitBytes());
                    long excessBytes = cg.currentBytes() - (long) (limitBytes * PURE_PAGECACHE_TARGET_TOTAL);
                    long proportionalCap = Math.max(
                            PURE_PAGECACHE_MAX_RELEASE_BYTES,
                            (long) (limitBytes * PURE_PAGECACHE_MAX_RELEASE_RATIO));
                    long targetRelease = Math.min(
                            proportionalCap,
                            Math.max(PURE_PAGECACHE_MIN_RELEASE_BYTES, excessBytes));
                    maybeTriggerFadvise(now, false, PURE_PAGECACHE_FADVISE_COOLDOWN_NANOS, targetRelease);
                }
                // ELEVATED 阶段仅做无感卸压（限频异步 fadvise + BlockCache 75% 软收缩），不打断正常 MemTable 刷盘节拍防 1C 写放大风暴
                if (wsRatio >= ELEVATED_ENTER_WS) {
                    shrinkBlockCache(scaledBudget(0.75, HIGH_CACHE_FLOOR_BYTES));
                }
            }
            case HIGH -> {
                releaseBackpressureIfNeeded();
                if (reclaimableFileBytes >= (16L << 20) || totalRatio >= ELEVATED_EXIT_TOTAL) {
                    maybeTriggerFadvise(now, false, DEFAULT_FADVISE_COOLDOWN_NANOS, 0L);
                }
                if (memUsed > 0L && memRatio >= 0.50
                        && (lastHighFlushNanos == 0L || (now - lastHighFlushNanos) >= DEFAULT_HIGH_FLUSH_COOLDOWN_NANOS)) {
                    lastHighFlushNanos = now;
                    triggerFlush();
                }
                shrinkBlockCache(scaledBudget(0.50, HIGH_CACHE_FLOOR_BYTES));
            }
            case CRITICAL -> {
                maybeTriggerFadvise(now, true, DEFAULT_FADVISE_COOLDOWN_NANOS, 0L);
                if (memUsed > 0L) {
                    triggerFlush();
                }
                shrinkBlockCache(scaledBudget(0.25, CRITICAL_CACHE_FLOOR_BYTES));
                activateBackpressureIfNeeded();
            }
            case DISABLED -> releaseBackpressureIfNeeded();
        }
    }

    private long scaledBudget(double fraction, long floorBytes) {
        if (baseBlockCacheMaxBytes <= 0L) {
            return 0L;
        }
        long target = (long) (baseBlockCacheMaxBytes * fraction);
        long boundedFloor = Math.min(baseBlockCacheMaxBytes, floorBytes);
        return Math.min(baseBlockCacheMaxBytes, Math.max(boundedFloor, target));
    }

    private void shrinkBlockCache(long targetBytes) {
        if (blockCache == null || baseBlockCacheMaxBytes <= 0L) {
            return;
        }
        if (targetBytes < currentBlockCacheTargetBytes) {
            long applied = blockCache.setEffectiveMaxBytes(targetBytes);
            currentBlockCacheTargetBytes = applied;
            cacheShrinks++;
            if (memoryPool != null) {
                memoryPool.trimIdle();
            }
        }
    }

    private void maybeRecoverBlockCache(long now) {
        if (blockCache == null || baseBlockCacheMaxBytes <= 0L) {
            return;
        }
        if (currentBlockCacheTargetBytes >= baseBlockCacheMaxBytes) {
            return;
        }
        if (recoveryStepNanos > 0L && (now - lastRecoveryStepNanos) < recoveryStepNanos) {
            return;
        }
        long step = Math.max(4L << 20, baseBlockCacheMaxBytes / 4L);
        long nextTarget = Math.min(baseBlockCacheMaxBytes, currentBlockCacheTargetBytes + step);
        currentBlockCacheTargetBytes = blockCache.setEffectiveMaxBytes(nextTarget);
        lastRecoveryStepNanos = now;
    }

    private void triggerFlush() {
        flushTriggers++;
        flushTrigger.run();
    }

    private void maybeTriggerFadvise(long now, boolean immediate, long cooldownNanos, long targetReleaseBytes) {
        if (!immediate && lastFadviseNanos != 0L && (now - lastFadviseNanos) < cooldownNanos) {
            return;
        }
        lastFadviseNanos = now;
        fadviseTriggers++;
        fadviseTrigger.accept(targetReleaseBytes);
    }

    private void activateBackpressureIfNeeded() {
        if (!backpressureActive) {
            backpressureActive = true;
            backpressureActivations++;
            backpressureSetter.accept(true);
        }
    }

    private void releaseBackpressureIfNeeded() {
        if (backpressureActive) {
            backpressureActive = false;
            backpressureSetter.accept(false);
        }
    }

    private Snapshot buildSnapshot(CgroupMemorySnapshot cg) {
        long effCache = blockCache == null ? 0L : blockCache.effectiveMaxBytes();
        return new Snapshot(
                mode,
                active,
                currentLevel,
                cg.workingSetRatio(),
                effCache,
                baseBlockCacheMaxBytes,
                flushTriggers,
                cacheShrinks,
                fadviseTriggers,
                backpressureActivations,
                backpressureActive,
                cg);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService exec = this.scheduler;
        if (exec != null) {
            exec.shutdownNow();
        }
        synchronized (this) {
            releaseBackpressureIfNeeded();
        }
    }
}
