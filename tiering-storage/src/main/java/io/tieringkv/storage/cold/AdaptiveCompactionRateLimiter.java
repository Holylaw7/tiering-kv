package io.tieringkv.storage.cold;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * 自适应后台 Compaction 写入限速器（Stage 3 / ADR-0405）：
 * <ul>
 *   <li><b>双信号闭环 + 迟滞区间</b>：基于冷层 SSTable 积压水位（默认 {@code low=3 / high=6 / critical=10}）
 *       执行 AIMD 平滑爬坡与迟滞回落，消除静态 {@code 20 MB/s} 在 500k 高压下的 51.18% 休眠与 300 ms 写停顿；</li>
 *   <li><b>前台 {@code walFsyncP99} 主动刹车</b>：当滑动窗口 WAL {@code fsync P99 > 25 ms} 触发温和刹车（{@code ×0.75}），
 *       {@code > 50 ms} 立即折半强刹车（{@code ×0.50}），在 HDD/饱和云盘上优先保障前台写延迟；</li>
 *   <li><b>全链路无锁</b>：复用 {@link CompactionRateLimiter} 无锁 GCRA CAS + {@code LockSupport.parkNanos}，
 *       调速节流经单 {@link AtomicLong} CAS 完成，零额外后台线程、零 {@code synchronized}、零虚拟线程钉死。</li>
 * </ul>
 */
public final class AdaptiveCompactionRateLimiter extends CompactionRateLimiter {

    public static final int DEFAULT_LOW_WATERMARK = 3;
    public static final int DEFAULT_HIGH_WATERMARK = 6;
    public static final int DEFAULT_CRITICAL_WATERMARK = 10;
    public static final double DEFAULT_MIN_MBPS = 8.0;
    public static final double DEFAULT_BASE_MBPS = 20.0;
    public static final double DEFAULT_MAX_MBPS = 128.0;
    public static final double DEFAULT_WAL_FSYNC_BRAKE_MS = 25.0;
    public static final long DEFAULT_ADJUST_INTERVAL_MILLIS = 500L;

    /** 自适应水位与 AIMD 调速策略。 */
    public record Policy(
            int lowWatermark,
            int highWatermark,
            int criticalWatermark,
            double minMbps,
            double baseMbps,
            double maxMbps,
            double walFsyncBrakeMs,
            long adjustIntervalMillis) {

        public Policy {
            if (lowWatermark < 1 || highWatermark <= lowWatermark || criticalWatermark <= highWatermark) {
                throw new IllegalArgumentException(
                        "watermarks must satisfy 1 <= low < high < critical, got: "
                                + lowWatermark + "/" + highWatermark + "/" + criticalWatermark);
            }
            CompactionRateLimitOptions.validateMbps(minMbps);
            CompactionRateLimitOptions.validateMbps(baseMbps);
            CompactionRateLimitOptions.validateMbps(maxMbps);
            if (minMbps <= 0.0 || baseMbps < minMbps || maxMbps < baseMbps) {
                throw new IllegalArgumentException(
                        "rates must satisfy 0 < min <= base <= max, got: "
                                + minMbps + "/" + baseMbps + "/" + maxMbps);
            }
            if (!Double.isFinite(walFsyncBrakeMs) || walFsyncBrakeMs <= 0.0) {
                throw new IllegalArgumentException("walFsyncBrakeMs must be finite > 0, got: " + walFsyncBrakeMs);
            }
            if (adjustIntervalMillis < 10L) {
                throw new IllegalArgumentException("adjustIntervalMillis must be >= 10, got: " + adjustIntervalMillis);
            }
        }

        public static Policy defaults() {
            return new Policy(
                    DEFAULT_LOW_WATERMARK,
                    DEFAULT_HIGH_WATERMARK,
                    DEFAULT_CRITICAL_WATERMARK,
                    DEFAULT_MIN_MBPS,
                    DEFAULT_BASE_MBPS,
                    DEFAULT_MAX_MBPS,
                    DEFAULT_WAL_FSYNC_BRAKE_MS,
                    DEFAULT_ADJUST_INTERVAL_MILLIS);
        }

        public static Policy compact() {
            return new Policy(
                    DEFAULT_LOW_WATERMARK,
                    DEFAULT_HIGH_WATERMARK,
                    DEFAULT_CRITICAL_WATERMARK,
                    8.0,
                    16.0,
                    64.0,
                    DEFAULT_WAL_FSYNC_BRAKE_MS,
                    DEFAULT_ADJUST_INTERVAL_MILLIS);
        }

        public static Policy performance() {
            return new Policy(
                    DEFAULT_LOW_WATERMARK,
                    DEFAULT_HIGH_WATERMARK,
                    DEFAULT_CRITICAL_WATERMARK,
                    16.0,
                    32.0,
                    160.0,
                    DEFAULT_WAL_FSYNC_BRAKE_MS,
                    DEFAULT_ADJUST_INTERVAL_MILLIS);
        }
    }

    private final Policy policy;
    private final long adjustIntervalNanos;
    private final IntSupplier sstableCountSupplier;
    private volatile LongSupplier walFsyncP99NanosSupplier;
    private volatile BooleanSupplier foregroundReadBusySupplier = () -> false;
    private volatile DoubleConsumer rateChangeListener;
    private volatile Runnable brakeListener;
    private final AtomicLong lastAdjustNanos;
    private final LongAdder brakeEvents = new LongAdder();
    private final LongAdder adjustments = new LongAdder();
    private volatile double currentRateMbps;

    public AdaptiveCompactionRateLimiter(
            Policy policy,
            IntSupplier sstableCountSupplier,
            LongSupplier walFsyncP99NanosSupplier,
            LongConsumer throttledListener) {
        super(CompactionRateLimitOptions.mbpsToBytesPerSec(
                (policy == null ? Policy.defaults() : policy).baseMbps()), throttledListener);
        this.policy = policy == null ? Policy.defaults() : policy;
        this.adjustIntervalNanos = this.policy.adjustIntervalMillis() * 1_000_000L;
        this.sstableCountSupplier = sstableCountSupplier == null ? () -> 0 : sstableCountSupplier;
        this.walFsyncP99NanosSupplier = walFsyncP99NanosSupplier == null ? () -> 0L : walFsyncP99NanosSupplier;
        this.currentRateMbps = this.policy.baseMbps();
        // 初始化为过去时间点，确保首轮合并启动即按当前水位快速评估一次
        this.lastAdjustNanos = new AtomicLong(System.nanoTime() - this.adjustIntervalNanos);
    }

    public Policy policy() {
        return policy;
    }

    public void setWalFsyncP99NanosSupplier(LongSupplier supplier) {
        this.walFsyncP99NanosSupplier = supplier == null ? () -> 0L : supplier;
    }

    /** 设置前台冷读活跃检测器（1C 环境下前台冷盘随机读繁忙且未触及 critical 水位时自动退让至 minMbps）。 */
    public void setForegroundReadBusySupplier(BooleanSupplier supplier) {
        this.foregroundReadBusySupplier = supplier == null ? () -> false : supplier;
    }

    public void setRateChangeListener(DoubleConsumer listener) {
        this.rateChangeListener = listener;
    }

    public void setBrakeListener(Runnable listener) {
        this.brakeListener = listener;
    }

    public double currentRateMbps() {
        return currentRateMbps;
    }

    public long brakeCount() {
        return brakeEvents.sum();
    }

    public long adjustmentCount() {
        return adjustments.sum();
    }

    @Override
    protected void beforeAcquireChunk() {
        long now = System.nanoTime();
        long prev = lastAdjustNanos.get();
        if (now - prev < adjustIntervalNanos) {
            return;
        }
        if (lastAdjustNanos.compareAndSet(prev, now)) {
            evaluateNow();
        }
    }

    /** 立即基于当前 SSTable 积压水位与 WAL fsync P99 执行一次 AIMD 评估并更新生效速率。 */
    public double evaluateNow() {
        int sst = Math.max(0, sstableCountSupplier.getAsInt());
        long fsyncNanos = Math.max(0L, walFsyncP99NanosSupplier.getAsLong());
        double fsyncP99Ms = fsyncNanos / 1_000_000.0;
        double cur = this.currentRateMbps;
        boolean braked = fsyncP99Ms > policy.walFsyncBrakeMs();
        boolean readYield = !braked && sst < policy.criticalWatermark() && foregroundReadBusySupplier.getAsBoolean();
        double next = readYield
                ? policy.minMbps()
                : computeNextRateMbps(policy, cur, sst, fsyncP99Ms);
        this.currentRateMbps = next;
        updateRateBytesPerSec(CompactionRateLimitOptions.mbpsToBytesPerSec(next));
        adjustments.increment();
        if (braked) {
            brakeEvents.increment();
            Runnable onBrake = this.brakeListener;
            if (onBrake != null) {
                onBrake.run();
            }
        }
        DoubleConsumer onRate = this.rateChangeListener;
        if (onRate != null) {
            onRate.accept(next);
        }
        return next;
    }

    /** 纯函数 AIMD + 迟滞 + 前台刹车算子（便于单测穷尽验证边界条件）。 */
    public static double computeNextRateMbps(
            Policy policy, double currentMbps, int sstableCount, double walFsyncP99Ms) {
        double cur = Math.max(policy.minMbps(), Math.min(policy.maxMbps(), currentMbps));
        // 1) 前台 WAL fsync P99 主动刹车（Multiplicative Decrease）
        if (walFsyncP99Ms > policy.walFsyncBrakeMs() * 2.0) {
            return Math.max(policy.minMbps(), cur * 0.5);
        }
        if (walFsyncP99Ms > policy.walFsyncBrakeMs()) {
            return Math.max(policy.minMbps(), cur * 0.75);
        }
        // 2) 前台盘健康：按 SSTable 积压水位执行 AIMD 爬坡 + 迟滞回落
        if (sstableCount >= policy.criticalWatermark()) {
            return Math.min(policy.maxMbps(), Math.max(cur * 1.5, cur + 16.0));
        }
        if (sstableCount >= policy.highWatermark()) {
            return Math.min(policy.maxMbps(), cur + 8.0);
        }
        if (sstableCount > policy.lowWatermark()) {
            return Math.min(policy.maxMbps(), cur + 4.0);
        }
        // 水位回落至 <= lowWatermark 时才迟滞缓降回 baseMbps，避免边界震荡
        return Math.max(policy.baseMbps(), cur * 0.90);
    }
}
