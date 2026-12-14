package io.tieringkv.runtime;

import io.tieringkv.cluster.sharding.HashSlotRouter;
import io.tieringkv.distributed.harness.RespClient;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 容器级磁盘故障闭环（ADR-0350 + ADR-0395 Wave 10B 双磁盘故障覆盖）：
 * 仅 Linux + TIERINGKV_CONTAINER_CHAOS=true 时运行（CI Runner），本地跳过。
 *
 * <p>覆盖双阶段真实块设备故障：
 * <ul>
 *   <li>Phase A（{@code txn-meta:/data} 挂载只读块设备）：校验 TSO/单键 SET 与跨 Region 2PC MSET 必须失败；</li>
 *   <li>Phase B（{@code txn-participant-a:/data} 挂载只读块设备、{@code txn-meta} 保持健康）：
 *       校验归属 r1（{@code slot % 2 == 0}）的单 Region 1PC SET 必须因 RegionCommitLog EROFS 失败，
 *       恢复 rw 后 SET/GET 正常。</li>
 * </ul>
 */
@Tag("container")
@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "TIERINGKV_CONTAINER_CHAOS",
        matches = "true")
class RealContainerDiskChaosTest {

    private static final int IO_TIMEOUT_MILLIS = 15_000;

    private static String gatewayHost() {
        return System.getenv().getOrDefault(
                "TIERINGKV_GATEWAY_HOST", "127.0.0.1");
    }

    private static int gatewayPort() {
        return Integer.parseInt(System.getenv().getOrDefault(
                "TIERINGKV_GATEWAY_PORT", "6379"));
    }

    private static String expectedMode() {
        return System.getenv().getOrDefault(
                "TIERINGKV_BLOCK_EXPECT", "recovered");
    }

    /** 查找哈希槽位满足 {@code slot % 2 == targetMod} 的确定性测试键。 */
    static String keyForRegionParity(String prefix, int targetMod) {
        for (int i = 0; i < 10_000; i++) {
            String candidate = prefix + "-" + i;
            if ((HashSlotRouter.slot(candidate.getBytes(StandardCharsets.UTF_8)) & 1) == targetMod) {
                return candidate;
            }
        }
        throw new IllegalStateException("unable to find key for parity " + targetMod);
    }

    @Test
    void setMustFailUnderDiskFault() {
        assertThat(expectedMode()).isEqualTo("failure");
        assertThatThrownBy(() -> {
            try (RespClient client = new RespClient(
                    gatewayHost(), gatewayPort())) {
                client.setTimeout(IO_TIMEOUT_MILLIS);
                client.put("disk-fault-key", "v");
            }
        }).isInstanceOf(IOException.class);
    }

    @Test
    void crossRegionMsetMustFailUnderDiskFault() {
        assertThat(expectedMode()).isEqualTo("failure");
        String keyR1 = keyForRegionParity("disk-fault-2pc-r1", 0);
        String keyR2 = keyForRegionParity("disk-fault-2pc-r2", 1);
        assertThatThrownBy(() -> {
            try (RespClient client = new RespClient(
                    gatewayHost(), gatewayPort())) {
                client.setTimeout(IO_TIMEOUT_MILLIS);
                client.mset(keyR1, "v1", keyR2, "v2");
            }
        }).isInstanceOf(IOException.class);
    }

    @Test
    void singleRegion1pcSetMustFailUnderParticipantDiskFault() {
        assertThat(expectedMode()).isEqualTo("failure");
        String keyR1 = keyForRegionParity("disk-fault-1pc-r1", 0);
        assertThatThrownBy(() -> {
            try (RespClient client = new RespClient(
                    gatewayHost(), gatewayPort())) {
                client.setTimeout(IO_TIMEOUT_MILLIS);
                client.put(keyR1, "v-1pc-ro");
            }
        }).isInstanceOf(IOException.class);
    }

    @Test
    void crossRegionMsetMustFailUnderParticipantDiskFault() {
        assertThat(expectedMode()).isEqualTo("failure");
        String keyR1 = keyForRegionParity("disk-fault-2pc-part-r1", 0);
        String keyR2 = keyForRegionParity("disk-fault-2pc-part-r2", 1);
        assertThatThrownBy(() -> {
            try (RespClient client = new RespClient(
                    gatewayHost(), gatewayPort())) {
                client.setTimeout(IO_TIMEOUT_MILLIS);
                client.mset(keyR1, "v-r1-ro", keyR2, "v-r2-ro");
            }
        }).isInstanceOf(IOException.class);
    }

    @Test
    void setGetSucceedsAfterRecovery() throws Exception {
        assertThat(expectedMode()).isEqualTo("recovered");
        IOException last = null;
        int succeeded = 0;
        for (int attempt = 0; attempt < 10 && succeeded < 3; attempt++) {
            try (RespClient client = new RespClient(
                    gatewayHost(), gatewayPort())) {
                client.setTimeout(IO_TIMEOUT_MILLIS);
                String key = "disk-recovered-" + attempt;
                client.put(key, "v" + attempt);
                assertThat(client.get(key)).isEqualTo("v" + attempt);
                succeeded++;
            } catch (IOException e) {
                last = e; // 恢复期 Raft/元数据/Participant 重启就绪可能仍需短暂重试
                Thread.sleep(300L);
            }
        }
        if (succeeded < 3 && last != null) {
            throw last;
        }
        assertThat(succeeded).as(
                "磁盘恢复后 3 轮 SET/GET 应成功").isEqualTo(3);
    }
}
