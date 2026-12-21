package io.tieringkv.memory;

import io.tieringkv.storage.cold.ColdIoOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Innovation A（ADR-0407）cgroup v2/v1 跨平台探测器、MemoryAutopilotMode 解析与
 * MemoryBudgetPlanner 配额推导单元测试。
 */
class InnovationACgroupDetectorAndPlannerTest {

    @TempDir
    Path tempDir;

    @Test
    void nonLinuxPlatformDegradesCleanlyWithoutFilesystemAccess() {
        CgroupMemoryDetector detector = new CgroupMemoryDetector(tempDir.resolve("missing"), tempDir.resolve("proc"), false);
        CgroupMemorySnapshot snap = detector.sample();
        assertThat(snap.version()).isEqualTo(CgroupMemorySnapshot.CgroupVersion.NONE);
        assertThat(snap.hasFiniteLimit()).isFalse();
        assertThat(snap.effectiveLimitBytes()).isEqualTo(-1L);
        assertThat(snap.workingSetRatio()).isZero();
        assertThat(snap.totalRatio()).isZero();
        assertThat(snap.fallbackReason()).isEqualTo("non-linux");
    }

    @Test
    void detectsCgroupV2AncestorTightestLimitAndWorkingSetForSystemdScope() throws Exception {
        Path cgRoot = tempDir.resolve("cg-v2");
        Path parentSlice = cgRoot.resolve("system.slice");
        Path leafScope = parentSlice.resolve("tiering-exp.scope");
        Files.createDirectories(leafScope);
        Files.writeString(cgRoot.resolve("cgroup.controllers"), "cpu memory io\n");
        // 根无限制，父 slice 限 2 GiB，叶子 scope 限 1 GiB + memory.high 900 MiB
        Files.writeString(cgRoot.resolve("memory.max"), "max\n");
        Files.writeString(parentSlice.resolve("memory.max"), String.valueOf(2L << 30) + "\n");
        Files.writeString(leafScope.resolve("memory.max"), String.valueOf(1L << 30) + "\n");
        Files.writeString(leafScope.resolve("memory.high"), String.valueOf(900L << 20) + "\n");
        Files.writeString(leafScope.resolve("memory.current"), String.valueOf(500L << 20) + "\n");
        Files.writeString(leafScope.resolve("memory.stat"), """
                anon 320000000
                file 160000000
                inactive_file 100000000
                active_file 60000000
                """);
        Files.writeString(leafScope.resolve("memory.events"), """
                low 0
                high 3
                max 1
                oom 2
                oom_kill 0
                """);

        Path procCgroup = tempDir.resolve("proc-self-cgroup");
        Files.writeString(procCgroup, "0::/system.slice/tiering-exp.scope\n");

        CgroupMemoryDetector detector = new CgroupMemoryDetector(cgRoot, procCgroup, true);
        CgroupMemorySnapshot snap = detector.sample();

        assertThat(snap.version()).isEqualTo(CgroupMemorySnapshot.CgroupVersion.V2);
        assertThat(snap.hasFiniteLimit()).isTrue();
        assertThat(snap.limitBytes()).isEqualTo(1L << 30);
        assertThat(snap.highBytes()).isEqualTo(900L << 20);
        assertThat(snap.effectiveLimitBytes()).isEqualTo(900L << 20);
        assertThat(snap.currentBytes()).isEqualTo(500L << 20);
        assertThat(snap.workingSetBytes()).isEqualTo((500L << 20) - 100_000_000L);
        assertThat(snap.anonBytes()).isEqualTo(320_000_000L);
        assertThat(snap.fileBytes()).isEqualTo(160_000_000L);
        assertThat(snap.inactiveFileBytes()).isEqualTo(100_000_000L);
        assertThat(snap.oomEvents()).isEqualTo(2L);
        assertThat(snap.highEvents()).isEqualTo(3L);
        assertThat(snap.cgroupPath()).isEqualTo("/system.slice/tiering-exp.scope");
        assertThat(snap.fallbackReason()).isNull();

        // 若叶子是 max 但父 slice 有紧缩限额，必须沿祖先链捕获父级限额
        Files.writeString(leafScope.resolve("memory.max"), "max\n");
        Files.writeString(leafScope.resolve("memory.high"), "max\n");
        Files.writeString(parentSlice.resolve("memory.current"), String.valueOf(600L << 20) + "\n");
        Files.writeString(parentSlice.resolve("memory.stat"), "anon 400000000\nfile 200000000\ninactive_file 50000000\n");

        CgroupMemorySnapshot ancestorSnap = detector.sample();
        assertThat(ancestorSnap.hasFiniteLimit()).isTrue();
        assertThat(ancestorSnap.effectiveLimitBytes()).isEqualTo(2L << 30);
        assertThat(ancestorSnap.cgroupPath()).isEqualTo("/system.slice");
    }

    @Test
    void detectsCgroupV2UnlimitedAndContainerRootFallback() throws Exception {
        Path cgRoot = tempDir.resolve("cg-v2-root");
        Files.createDirectories(cgRoot);
        Files.writeString(cgRoot.resolve("cgroup.controllers"), "memory\n");
        Files.writeString(cgRoot.resolve("memory.max"), "max\n");
        Files.writeString(cgRoot.resolve("memory.current"), "104857600\n");

        // 容器 cgroup namespace：/proc/self/cgroup 路径在挂载根下不存在时回退至 cgroupRoot
        Path procCgroup = tempDir.resolve("proc-v2-ns");
        Files.writeString(procCgroup, "0::/docker/nonexistent-id\n");

        CgroupMemoryDetector detector = new CgroupMemoryDetector(cgRoot, procCgroup, true);
        CgroupMemorySnapshot unlimited = detector.sample();
        assertThat(unlimited.version()).isEqualTo(CgroupMemorySnapshot.CgroupVersion.V2);
        assertThat(unlimited.hasFiniteLimit()).isFalse();
        assertThat(unlimited.fallbackReason()).isEqualTo("unlimited");

        // 容器根设置 512 MiB
        Files.writeString(cgRoot.resolve("memory.max"), String.valueOf(512L << 20) + "\n");
        CgroupMemorySnapshot limited = detector.sample();
        assertThat(limited.hasFiniteLimit()).isTrue();
        assertThat(limited.effectiveLimitBytes()).isEqualTo(512L << 20);
        assertThat(limited.cgroupPath()).isEqualTo("/");
    }

    @Test
    void detectsCgroupV1HierarchicalLimitAndFiltersUnlimitedSentinel() throws Exception {
        Path cgRoot = tempDir.resolve("cg-v1");
        Path memSub = cgRoot.resolve("memory/kubepods/pod1");
        Files.createDirectories(memSub);
        // direct limit 是经典 Linux 无限哨兵 9223372036854771712，但 hierarchical_memory_limit 为 512 MiB
        Files.writeString(memSub.resolve("memory.limit_in_bytes"), "9223372036854771712\n");
        Files.writeString(memSub.resolve("memory.usage_in_bytes"), String.valueOf(300L << 20) + "\n");
        Files.writeString(memSub.resolve("memory.stat"), """
                cache 80000000
                rss 200000000
                total_cache 90000000
                total_rss 210000000
                total_inactive_file 40000000
                hierarchical_memory_limit 536870912
                """);
        Files.writeString(memSub.resolve("memory.oom_control"), "oom_kill_disable 0\nunder_oom 0\noom_kill 1\n");

        Path procCgroup = tempDir.resolve("proc-v1");
        Files.writeString(procCgroup, "6:cpu,cpuacct:/kubepods/pod1\n4:memory:/kubepods/pod1\n");

        CgroupMemoryDetector detector = new CgroupMemoryDetector(cgRoot, procCgroup, true);
        CgroupMemorySnapshot snap = detector.sample();

        assertThat(snap.version()).isEqualTo(CgroupMemorySnapshot.CgroupVersion.V1);
        assertThat(snap.hasFiniteLimit()).isTrue();
        assertThat(snap.effectiveLimitBytes()).isEqualTo(512L << 20);
        assertThat(snap.workingSetBytes()).isEqualTo((300L << 20) - 40_000_000L);
        assertThat(snap.anonBytes()).isEqualTo(210_000_000L);
        assertThat(snap.fileBytes()).isEqualTo(90_000_000L);
        assertThat(snap.oomEvents()).isEqualTo(1L);
    }

    @Test
    void plannerProducesSafeBudgetsAcross512Mi1Gi2Gi4GiAndHonorsJvmHeapCap() {
        long mib = 1L << 20;

        // 512 MiB 容器（auto -Xmx216m）
        MemoryBudgetPlanner.BudgetPlan p512 = MemoryBudgetPlanner.plan(512L * mib, 216L * mib);
        assertThat(p512.memTableLimitBytes()).isEqualTo(48L * mib);
        assertThat(p512.blockCacheMaxBytes()).isEqualTo(24L * mib);
        assertThat(p512.walShards()).isEqualTo(2);
        assertThat(p512.walMaxSegmentBytes()).isEqualTo(8L * mib);
        assertThat(p512.migrationWorkers()).isEqualTo(1);
        assertThat(p512.coldFadviseMode()).isEqualTo(ColdIoOptions.ColdFadviseMode.ALWAYS);

        // 1 GiB 容器（auto -Xmx432m）
        MemoryBudgetPlanner.BudgetPlan p1g = MemoryBudgetPlanner.plan(1024L * mib, 432L * mib);
        assertThat(p1g.memTableLimitBytes()).isBetween(120L * mib, 132L * mib);
        assertThat(p1g.blockCacheMaxBytes()).isEqualTo(64L * mib);
        assertThat(p1g.walShards()).isEqualTo(4);
        assertThat(p1g.workerShardCount()).isEqualTo(4);
        assertThat(p1g.coldFadviseMode()).isEqualTo(ColdIoOptions.ColdFadviseMode.ALWAYS);

        // 2 GiB 容器（auto -Xmx942m）
        MemoryBudgetPlanner.BudgetPlan p2g = MemoryBudgetPlanner.plan(2048L * mib, 942L * mib);
        assertThat(p2g.memTableLimitBytes()).isBetween(256L * mib, 320L * mib);
        assertThat(p2g.blockCacheMaxBytes()).isBetween(128L * mib, 144L * mib);
        assertThat(p2g.walShards()).isEqualTo(8);
        assertThat(p2g.coldFadviseMode()).isEqualTo(ColdIoOptions.ColdFadviseMode.ALWAYS);

        // 4 GiB 容器（-Xmx2048m）
        MemoryBudgetPlanner.BudgetPlan p4g = MemoryBudgetPlanner.plan(4096L * mib, 2048L * mib);
        assertThat(p4g.memTableLimitBytes()).isBetween(512L * mib, 716L * mib);
        assertThat(p4g.blockCacheMaxBytes()).isBetween(256L * mib, 320L * mib);
        assertThat(p4g.walShards()).isEqualTo(16);
        assertThat(p4g.coldFadviseMode()).isEqualTo(ColdIoOptions.ColdFadviseMode.WRITE_SCAN);

        // 护栏验证：4 GiB 容器但手动传了极小 -Xmx128m -> MemTable 必须受 0.35 * 128m 夹紧防 OOM
        MemoryBudgetPlanner.BudgetPlan smallHeap = MemoryBudgetPlanner.plan(4096L * mib, 128L * mib);
        assertThat(smallHeap.memTableLimitBytes()).isLessThanOrEqualTo((long) (128L * mib * 0.35));

        assertThatThrownBy(() -> MemoryBudgetPlanner.plan(0L, 128L * mib))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void autopilotModePrecedenceAndFailClosed() {
        Map<String, String> props = Map.of(MemoryAutopilotMode.SYSPROP_AUTOPILOT, "on");
        Map<String, String> envs = Map.of(MemoryAutopilotMode.ENV_AUTOPILOT, "off");

        assertThat(MemoryAutopilotMode.resolve("off", "on", props::get, envs::get))
                .isEqualTo(MemoryAutopilotMode.OFF);
        assertThat(MemoryAutopilotMode.resolve(null, "off", props::get, envs::get))
                .isEqualTo(MemoryAutopilotMode.ON);
        assertThat(MemoryAutopilotMode.resolve(null, "on", k -> null, envs::get))
                .isEqualTo(MemoryAutopilotMode.OFF);
        assertThat(MemoryAutopilotMode.resolve(null, "on", k -> null, k -> null))
                .isEqualTo(MemoryAutopilotMode.ON);
        assertThat(MemoryAutopilotMode.resolve(null, null, k -> null, k -> null))
                .isEqualTo(MemoryAutopilotMode.AUTO);

        assertThatThrownBy(() -> MemoryAutopilotMode.parse("turbo"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MemoryAutopilotMode.parse("  "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
