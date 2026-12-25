package io.tieringkv.memory;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 3 Autopilot P2 falsification tests:
 * M1-P2-11 (lazy dynamic activation after initial unavailable cgroup sample),
 * M1-P2-12 (proportional pure-pagecache release for both 256 MiB small and 8 GiB large containers).
 */
class Wave3AutopilotP2FalsificationTest {

    private static CgroupMemorySnapshot snap(long limitBytes, double wsRatio, double totalRatio) {
        long ws = (long) Math.ceil(limitBytes * wsRatio);
        long cur = Math.max(ws, (long) Math.ceil(limitBytes * totalRatio));
        long inactive = Math.max(0L, cur - ws);
        return new CgroupMemorySnapshot(
                CgroupMemorySnapshot.CgroupVersion.V2,
                limitBytes, -1L, cur, ws,
                ws, inactive, inactive,
                0L, 0L, "/", null);
    }

    @Test
    void m1_p2_11_autoModeRecoversAndActivatesOnceFiniteCgroupLimitAppears() {
        AtomicReference<CgroupMemorySnapshot> probe = new AtomicReference<>(
                CgroupMemorySnapshot.unavailable("transient startup failure"));
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        List<Boolean> backpressure = new ArrayList<>();

        try (CgroupMemoryAutopilot autopilot = new CgroupMemoryAutopilot(
                MemoryAutopilotMode.AUTO,
                probe.get(),
                probe::get,
                null, null,
                () -> 0L, () -> 1L,
                () -> { }, () -> { },
                backpressure::add,
                clock::get,
                1000L,
                TimeUnit.SECONDS.toNanos(2L),
                TimeUnit.SECONDS.toNanos(5L))) {

            assertThat(autopilot.isActive()).isFalse();
            assertThat(autopilot.snapshot().level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.DISABLED);

            // Finite limit appears dynamically at runtime -> must activate and enforce CRITICAL backpressure
            probe.set(snap(512L << 20, 0.94, 0.95));
            CgroupMemoryAutopilot.Snapshot after = autopilot.evaluateOnce();
            assertThat(autopilot.isActive()).isTrue();
            assertThat(after.active()).isTrue();
            assertThat(after.level()).isEqualTo(CgroupMemoryAutopilot.PressureLevel.CRITICAL);
            assertThat(after.externalBackpressureActive()).isTrue();
            assertThat(backpressure).containsExactly(Boolean.TRUE);
        }
    }

    @Test
    void m1_p2_12_purePagecacheReleaseScalesProportionallyForSmallAndLargeContainers() {
        // 1) Small 256 MiB container at 95% total -> excess is ~20.48 MiB, MUST NOT be forced up to 32 MiB
        long smallLimit = 256L << 20;
        AtomicReference<CgroupMemorySnapshot> smallProbe = new AtomicReference<>(snap(smallLimit, 0.40, 0.50));
        AtomicLong smallClock = new AtomicLong(1_000_000_000L);
        List<Long> smallReleases = new ArrayList<>();
        try (CgroupMemoryAutopilot ap = CgroupMemoryAutopilot.withTargetedFadvise(
                MemoryAutopilotMode.AUTO,
                smallProbe.get(), smallProbe::get,
                null, null, () -> 0L, () -> 1L,
                () -> { }, smallReleases::add, ignored -> { },
                smallClock::get, 1000L, TimeUnit.SECONDS.toNanos(2L), TimeUnit.SECONDS.toNanos(5L))) {
            smallProbe.set(snap(smallLimit, 0.40, 0.95));
            ap.evaluateOnce();
            assertThat(smallReleases).hasSize(1);
            assertThat(smallReleases.get(0)).isBetween(18L << 20, 22L << 20);
        }

        // 2) Large 8 GiB container at 95% total -> excess is ~655 MiB, MUST NOT be capped at 80 MiB;
        //    and if total lingers at 91% (>= 88% exit line) after cooldown, triggers follow-up release
        long largeLimit = 8L << 30;
        AtomicReference<CgroupMemorySnapshot> largeProbe = new AtomicReference<>(snap(largeLimit, 0.40, 0.50));
        AtomicLong largeClock = new AtomicLong(1_000_000_000L);
        List<Long> largeReleases = new ArrayList<>();
        try (CgroupMemoryAutopilot ap = CgroupMemoryAutopilot.withTargetedFadvise(
                MemoryAutopilotMode.AUTO,
                largeProbe.get(), largeProbe::get,
                null, null, () -> 0L, () -> 1L,
                () -> { }, largeReleases::add, ignored -> { },
                largeClock::get, 1000L, TimeUnit.SECONDS.toNanos(2L), TimeUnit.SECONDS.toNanos(5L))) {
            largeProbe.set(snap(largeLimit, 0.40, 0.95));
            ap.evaluateOnce();
            assertThat(largeReleases).hasSize(1);
            assertThat(largeReleases.get(0)).isGreaterThan(600L << 20);

            // Still lingering at 0.91 after 30s cooldown -> must issue follow-up release (~327 MiB)
            largeClock.addAndGet(CgroupMemoryAutopilot.PURE_PAGECACHE_FADVISE_COOLDOWN_NANOS + 1L);
            largeProbe.set(snap(largeLimit, 0.40, 0.91));
            ap.evaluateOnce();
            assertThat(largeReleases).hasSize(2);
            assertThat(largeReleases.get(1)).isGreaterThan(300L << 20);
        }
    }
}
