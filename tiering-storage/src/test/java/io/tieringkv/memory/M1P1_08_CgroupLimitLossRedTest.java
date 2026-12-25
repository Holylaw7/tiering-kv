package io.tieringkv.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M1-P1-08 (v7.3.2) Red test: CgroupMemoryAutopilot 失去有限 cgroup 限额时提前返回，永久保留 CRITICAL 背压。
 *
 * <p>缺陷链路：CRITICAL 进入时 applyLevelActions 443-450 行经 activateBackpressureIfNeeded()（508-514 行）
 * 置 backpressureActive=true 并回调 setter(true)；此后一旦 sampler 返回的 CgroupMemorySnapshot 失去有限限额
 * （V2 memory.max=max 即 limitBytes=-1，或 cgroup 不可用），evaluateOnce() 321-324 行只 buildSnapshot 就 return，
 * 跳过 computeNextLevel/applyLevelActions：currentLevel 永久停在 CRITICAL，
 * releaseBackpressureIfNeeded()（516-521 行）永不执行，外部写背压永久卡死。
 *
 * <p>当前 v7.3.2 上稳定 Red：限额丢失后 level 仍为 CRITICAL、externalBackpressureActive 仍为 true，
 * setter 也收不到 false 回调。
 */
class M1P1_08_CgroupLimitLossRedTest {

    private static final long LIMIT = 1000L << 20;

    private static CgroupMemorySnapshot finiteCriticalSample() {
        long ws = (long) (LIMIT * 0.94);
        long current = (long) (LIMIT * 0.95);
        return new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V2,
                LIMIT, -1L, current, ws,
                ws, 20L << 20, current - ws,
                0L, 0L, "/", null);
    }

    /** V2 且 memory.max=max：limitBytes=-1 表示无限，hasFiniteLimit() == false。 */
    private static CgroupMemorySnapshot unlimitedV2Sample() {
        return new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V2,
                -1L, -1L, 950L << 20, 940L << 20, 900L << 20, 50L << 20, 10L << 20,
                0L, 0L, "/", null);
    }

    @Test
    @Timeout(15)
    void criticalBackpressureIsReleasedWhenCgroupLimitBecomesUnlimited() {
        assertCriticalBackpressureReleasedAfterLimitLoss(
                unlimitedV2Sample(), "V2 unlimited/max (limitBytes=-1)");
    }

    @Test
    @Timeout(15)
    void criticalBackpressureIsReleasedWhenCgroupSnapshotBecomesUnavailable() {
        assertCriticalBackpressureReleasedAfterLimitLoss(
                CgroupMemorySnapshot.unavailable("cgroup files disappeared"),
                "CgroupMemorySnapshot.unavailable()");
    }

    private static void assertCriticalBackpressureReleasedAfterLimitLoss(
            CgroupMemorySnapshot nonFinite, String label) {
        assertThat(nonFinite.hasFiniteLimit())
                .as("%s must not be treated as a finite cgroup limit", label)
                .isFalse();

        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(finiteCriticalSample());
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        List<Boolean> backpressureCalls = new ArrayList<>();

        try (CgroupMemoryAutopilot autopilot = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO,
                probe.get(),
                probe::get,
                null,
                null,
                () -> 0L,
                () -> 1L,
                () -> { },
                () -> { },
                backpressureCalls::add,
                fakeNanos::get,
                1000L,
                TimeUnit.SECONDS.toNanos(2L),
                TimeUnit.SECONDS.toNanos(5L))) {

            // 1) 有限限额 1000 MiB、workingSet=94% -> CRITICAL，必须激活外部写背压。
            CgroupMemoryAutopilot.Snapshot critical = autopilot.evaluateOnce();
            assertThat(critical.level())
                    .as("precondition: 94%% working set under a finite 1000 MiB limit must enter CRITICAL")
                    .isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);
            assertThat(critical.externalBackpressureActive())
                    .as("precondition: CRITICAL must activate external write backpressure")
                    .isTrue();
            assertThat(backpressureCalls)
                    .as("precondition: CRITICAL must call the backpressure setter once with true")
                    .containsExactly(Boolean.TRUE);

            // 2) 限额消失（memory.max=max 或 cgroup 不可用）。同时推进假时钟越过 2s 降级冷却期，
            //    排除 "只是还没到降级冷却" 的借口：正确的修复必须解除背压并让级别离开 CRITICAL
            //    （可立即复位到 NORMAL/DISABLED，或除以有限步滞回下降；下方允许至多 4 步收敛）。
            probe.set(nonFinite);
            fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(10L));

            CgroupMemoryAutopilot.Snapshot after = autopilot.evaluateOnce();
            // A correct fix may either reset immediately (NORMAL/DISABLED) or simply stop the early
            // return and let the existing hysteresis step down. Allow bounded convergence (each step
            // advances the fake clock past the 2s downgrade cooldown). v7.3.2 stays CRITICAL forever.
            for (int step = 0; step < 4
                    && after.level() != CgroupMemoryAutopilot.PressureLevel.NORMAL
                    && after.level() != CgroupMemoryAutopilot.PressureLevel.DISABLED; step++) {
                fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(10L));
                after = autopilot.evaluateOnce();
            }

            assertThat(after.externalBackpressureActive())
                    .as("externalBackpressureActive must be false once the finite cgroup limit is gone (%s)", label)
                    .isFalse();
            assertThat(backpressureCalls.get(backpressureCalls.size() - 1))
                    .as("the backpressure setter must receive false when the finite limit is gone (%s)", label)
                    .isFalse();
            assertThat(after.level())
                    .as("stale CRITICAL level must be reset to NORMAL or DISABLED when the finite limit is gone (%s)",
                            label)
                    .isIn(CgroupMemoryAutopilot.PressureLevel.NORMAL, CgroupMemoryAutopilot.PressureLevel.DISABLED);
        }
    }

    @Test
    @Timeout(15)
    void m1_p2_10_transientMemoryCurrentReadFailureMustNotFailOpenDowngrade() {
        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(finiteCriticalSample());
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        List<Boolean> backpressureCalls = new ArrayList<>();

        try (CgroupMemoryAutopilot autopilot = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO,
                probe.get(),
                probe::get,
                null, null,
                () -> 0L, () -> 1L, () -> { }, () -> { },
                backpressureCalls::add,
                fakeNanos::get,
                1000L,
                TimeUnit.SECONDS.toNanos(2L),
                TimeUnit.SECONDS.toNanos(5L))) {
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);

            // M1-P2-10: memory.max 仍有限，但 memory.current 读取失败 (-1) 时严禁按 0.0 fail-open 降级解背压
            probe.set(new CgroupMemorySnapshot(
                    CgroupMemorySnapshot.CgroupVersion.V2,
                    LIMIT, -1L, -1L, -1L, -1L, -1L, -1L, 0L, 0L, "/", "read error"));
            fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(10L));

            CgroupMemoryAutopilot.Snapshot after = autopilot.evaluateOnce();
            assertThat(after.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);
            assertThat(after.externalBackpressureActive()).isTrue();
            assertThat(backpressureCalls).containsExactly(Boolean.TRUE);
        }
    }

    @Test
    @Timeout(15)
    void m1_p2_13_criticalHysteresisExitThreshold86PercentIsEnforced() {
        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(finiteCriticalSample());
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        List<Boolean> backpressureCalls = new ArrayList<>();

        try (CgroupMemoryAutopilot autopilot = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO,
                probe.get(),
                probe::get,
                null, null,
                () -> 0L, () -> 1L, () -> { }, () -> { },
                backpressureCalls::add,
                fakeNanos::get,
                1000L,
                TimeUnit.SECONDS.toNanos(2L),
                TimeUnit.SECONDS.toNanos(5L))) {
            assertThat(autopilot.evaluateOnce().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);

            // ws=0.865 > CRITICAL_EXIT_WS(0.86) 即使冷却已满也必须保持 CRITICAL
            long ws865 = (long) (LIMIT * 0.865);
            probe.set(new CgroupMemorySnapshot(
                    CgroupMemorySnapshot.CgroupVersion.V2,
                    LIMIT, -1L, ws865, ws865, ws865, 0L, 0L, 0L, 0L, "/", null));
            fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(10L));
            CgroupMemoryAutopilot.Snapshot hold = autopilot.evaluateOnce();
            assertThat(hold.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);
            assertThat(hold.externalBackpressureActive()).isTrue();

            // ws=0.855 < CRITICAL_EXIT_WS(0.86) 且冷却满足后允许降级为 HIGH 并解除外部写背压
            long ws855 = (long) (LIMIT * 0.855);
            probe.set(new CgroupMemorySnapshot(
                    CgroupMemorySnapshot.CgroupVersion.V2,
                    LIMIT, -1L, ws855, ws855, ws855, 0L, 0L, 0L, 0L, "/", null));
            fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(10L));
            CgroupMemoryAutopilot.Snapshot downgraded = autopilot.evaluateOnce();
            assertThat(downgraded.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.HIGH);
            assertThat(downgraded.externalBackpressureActive()).isFalse();
        }
    }
}
