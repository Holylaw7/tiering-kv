package io.tieringkv.memory;

import io.tieringkv.cache.block.BlockCache;
import io.tieringkv.cache.block.CachePolicy;
import io.tieringkv.storage.memory.MemoryManager;
import io.tieringkv.storage.tiering.BackPressureController;
import io.tieringkv.storage.tiering.TierState;
import io.tieringkv.storage.tiering.WatermarkManager;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Innovation A（ADR-0407）CgroupMemoryAutopilot 运行期 4 档滞回防抖、纯页缓存不误杀 BlockCache、
 * 软预算渐进恢复与临界写背压 L3 外零死锁证伪测试。
 */
class InnovationACgroupAutopilotRuntimeFalsificationTest {

    private static final long LIMIT = 1000L << 20; // 1000 MiB 便于精确计算比例

    private static CgroupMemorySnapshot snapOf(double wsRatio, double totalRatio, long fileBytes) {
        long ws = (long) (LIMIT * wsRatio);
        long cur = Math.max(ws, (long) (LIMIT * totalRatio));
        long inactive = Math.max(0L, cur - ws);
        return new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V2,
                LIMIT, -1L, cur, ws,
                ws, fileBytes, inactive,
                0L, 0L, "/", null);
    }

    @Test
    void hysteresisAndCooldownPreventFlappingAcrossFullNormalElevatedHighCriticalCycle() throws Exception {
        MemoryPool pool = new MemoryPool();
        long baseCache = 16L << 20; // 16 MiB
        BlockCache cache = new BlockCache(CachePolicy.ofBytes(baseCache), pool);
        byte[] block = new byte[4158];
        for (int i = 0; i < 3000; i++) {
            cache.put(1L, i * 4608L, ByteBuffer.wrap(block));
        }
        assertThat(cache.usedBytes()).isGreaterThan(10L << 20);

        MemoryManager mm = new MemoryManager(100L << 20, -1L);
        mm.add(60L << 20); // 60% MemTable
        BackPressureController bp = new BackPressureController(
                WatermarkManager.Config.defaults() != null
                        ? new WatermarkManager(WatermarkManager.Config.defaults())
                        : null,
                mm, () -> 100L, () -> 0L);

        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(snapOf(0.40, 0.45, 10L << 20));
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        AtomicInteger flushes = new AtomicInteger();
        AtomicInteger fadvises = new AtomicInteger();

        long cooldown = TimeUnit.SECONDS.toNanos(2L);
        long recoveryStep = TimeUnit.SECONDS.toNanos(5L);

        try (CgroupMemoryAutopilot autopilot = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO,
                probe.get(),
                probe::get,
                cache,
                pool,
                mm::usedBytes,
                mm::maxBytes,
                flushes::incrementAndGet,
                fadvises::incrementAndGet,
                bp::setExternalCritical,
                fakeNanos::get,
                1000L,
                cooldown,
                recoveryStep)) {

            assertThat(autopilot.isActive()).isTrue();
            assertThat(autopilot.snapshot().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.NORMAL);

            // 1) 纯页缓存膨胀（total=0.95, workingSet=0.45, file=200M）：只触发 fadvise，绝不误杀 BlockCache！
            probe.set(snapOf(0.45, 0.95, 200L << 20));
            CgroupMemoryAutopilot.Snapshot s1 = autopilot.evaluateOnce();
            assertThat(s1.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.ELEVATED);
            assertThat(fadvises.get()).isEqualTo(1);
            assertThat(cache.effectiveMaxBytes()).isEqualTo(baseCache); // 零误杀！
            assertThat(s1.cacheShrinks()).isZero();

            // 2) 仍在滞回带内（total=0.90 >= 0.86）即使过了冷却期也不回落 NORMAL
            fakeNanos.addAndGet(cooldown * 2);
            probe.set(snapOf(0.45, 0.90, 100L << 20));
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.ELEVATED);

            // 3) 真实工作集升至 0.81 -> ELEVATED 收缩 BlockCache 至 75% (12 MiB) + trimIdle（不扰动 MemTable 刷盘节拍）
            probe.set(snapOf(0.81, 0.82, 10L << 20));
            CgroupMemoryAutopilot.Snapshot s2 = autopilot.evaluateOnce();
            assertThat(s2.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.ELEVATED);
            assertThat(cache.effectiveMaxBytes()).isEqualTo(12L << 20);
            assertThat(cache.usedBytes()).isLessThanOrEqualTo(12L << 20);
            assertThat(pool.pooledBytes()).isZero();
            assertThat(flushes.get()).isZero();
            assertThat(s2.cacheShrinks()).isEqualTo(1L);

            // 3b) 升至 HIGH (0.88) -> 收缩至 50% (8 MiB) + 触发限频提前 Flush
            probe.set(snapOf(0.88, 0.89, 10L << 20));
            CgroupMemoryAutopilot.Snapshot s2b = autopilot.evaluateOnce();
            assertThat(s2b.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.HIGH);
            assertThat(cache.effectiveMaxBytes()).isEqualTo(8L << 20);
            assertThat(flushes.get()).isEqualTo(1);

            // 4) 突刺至 0.94 -> 零冷却即时跳至 CRITICAL：收缩至 25% (4 MiB) + 激活写背压
            probe.set(snapOf(0.94, 0.95, 20L << 20));
            CgroupMemoryAutopilot.Snapshot s3 = autopilot.evaluateOnce();
            assertThat(s3.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);
            assertThat(cache.effectiveMaxBytes()).isEqualTo(4L << 20);
            assertThat(cache.usedBytes()).isLessThanOrEqualTo(4L << 20);
            assertThat(bp.currentState()).isEqualTo(TierState.CRITICAL);
            assertThat(s3.externalBackpressureActive()).isTrue();
            assertThat(s3.backpressureActivations()).isEqualTo(1L);

            // 5) 写线程被外部 CRITICAL 背压阻塞，压力回落后立即唤醒不死锁
            CountDownLatch enteredWait = new CountDownLatch(1);
            AtomicBoolean writerSucceeded = new AtomicBoolean();
            Thread writer = new Thread(() -> {
                enteredWait.countDown();
                writerSucceeded.set(bp.awaitWritable(5000L));
            });
            writer.start();
            assertThat(enteredWait.await(2, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50L);
            assertThat(writer.isAlive()).isTrue();

            // 压力降至 0.82 但冷却期未过 -> 保持 CRITICAL 防抖
            probe.set(snapOf(0.82, 0.84, 10L << 20));
            fakeNanos.addAndGet(cooldown / 2);
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);

            // 冷却期满足 -> 降级至 HIGH 并解除背压，阻塞写线程瞬间唤醒
            fakeNanos.addAndGet(cooldown);
            CgroupMemoryAutopilot.Snapshot s4 = autopilot.evaluateOnce();
            assertThat(s4.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.HIGH);
            assertThat(bp.currentState()).isEqualTo(TierState.NORMAL);
            writer.join(2000L);
            assertThat(writer.isAlive()).isFalse();
            assertThat(writerSucceeded.get()).isTrue();

            // 6) 逐级回落 HIGH -> ELEVATED -> NORMAL，并按 5s 冷却平滑恢复 BlockCache 软上限
            probe.set(snapOf(0.50, 0.55, 5L << 20));
            fakeNanos.addAndGet(cooldown);
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.ELEVATED);
            fakeNanos.addAndGet(cooldown);
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.NORMAL);
            // 刚回到 NORMAL 不立即暴涨
            assertThat(cache.effectiveMaxBytes()).isEqualTo(4L << 20);
            // 每 5s 恢复 +25% (4M -> 8M -> 12M -> 16M)
            fakeNanos.addAndGet(recoveryStep);
            autopilot.evaluateOnce();
            assertThat(cache.effectiveMaxBytes()).isEqualTo(8L << 20);
            fakeNanos.addAndGet(recoveryStep);
            autopilot.evaluateOnce();
            assertThat(cache.effectiveMaxBytes()).isEqualTo(12L << 20);
            fakeNanos.addAndGet(recoveryStep);
            autopilot.evaluateOnce();
            assertThat(cache.effectiveMaxBytes()).isEqualTo(16L << 20);
        }
    }

    @Test
    void offAndUnavailableModesStayDisabledCleanly() {
        CgroupMemorySnapshot unavail = CgroupMemorySnapshot.unavailable("non-linux");
        try (CgroupMemoryAutopilot autoDisabled = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO, unavail, () -> unavail, null, null, null, null, null, null, null);
             CgroupMemoryAutopilot onFallback = new CgroupMemoryAutopilot(
                     MemoryAutopilotMode.ON, unavail, () -> unavail, null, null, null, null, null, null, null);
             CgroupMemoryAutopilot explicitOff = new CgroupMemoryAutopilot(
                     MemoryAutopilotMode.OFF, snapOf(0.95, 0.95, 0L), () -> snapOf(0.95, 0.95, 0L),
                     null, null, null, null, null, null, null)) {

            assertThat(autoDisabled.isActive()).isFalse();
            assertThat(autoDisabled.snapshot().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.DISABLED);
            autoDisabled.start();
            assertThat(autoDisabled.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.DISABLED);

            assertThat(onFallback.isActive()).isFalse();
            assertThat(onFallback.snapshot().mode()).isEqualTo(MemoryAutopilotMode.ON);

            assertThat(explicitOff.isActive()).isFalse();
            assertThat(explicitOff.snapshot().mode()).isEqualTo(MemoryAutopilotMode.OFF);
        }
    }

    @Test
    void zgcMemfdFileAccountingDoesNotTrapElevatedOrRepeatFadviseWipes() {
        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(snapOf(0.73, 0.78, 600L << 20));
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        AtomicInteger fadvises = new AtomicInteger();
        long cooldown = TimeUnit.SECONDS.toNanos(2L);

        try (CgroupMemoryAutopilot autopilot = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO,
                probe.get(),
                probe::get,
                null,
                null,
                () -> 0L,
                () -> 1L,
                () -> { },
                fadvises::incrementAndGet,
                ignored -> { },
                fakeNanos::get,
                1000L,
                cooldown,
                TimeUnit.SECONDS.toNanos(5L))) {

            // 1) ZGC memfd (file=600M) + 短暂页缓存尖刺 (total=0.96, ws=0.73 < 0.80) -> 进入 ELEVATED 并仅触发 1 次 fadvise
            probe.set(snapOf(0.73, 0.96, 600L << 20));
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.ELEVATED);
            assertThat(fadvises.get()).isEqualTo(1);

            // 2) 页缓存回落至 0.84 (< 0.88)，即使 ws=0.73 (>= 0.72) 且 file=600M，冷却期内不重复 fadvise，冷却后立即退出回 NORMAL
            fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(1L));
            probe.set(snapOf(0.73, 0.84, 600L << 20));
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.ELEVATED);
            assertThat(fadvises.get()).isEqualTo(1);

            fakeNanos.addAndGet(cooldown * 3);
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.NORMAL);
            assertThat(fadvises.get()).isEqualTo(1);
        }
    }
}
