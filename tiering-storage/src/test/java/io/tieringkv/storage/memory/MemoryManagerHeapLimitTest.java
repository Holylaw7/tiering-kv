package io.tieringkv.storage.memory;

import org.junit.jupiter.api.Test;

import java.lang.management.MemoryPoolMXBean;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** TD-083 + v7.1.0 ZGC 加固：逻辑计量与老年代真实存活水位双层 OOM 防护证伪测试。 */
class MemoryManagerHeapLimitTest {

    @Test
    void onlyAccountsBytesWhenHeapLimitDisabled() {
        MemoryManager manager = new MemoryManager(1024, 0);
        manager.add(512);
        assertThat(manager.isOverLimit()).isFalse();
        manager.add(1024);
        assertThat(manager.isOverLimit()).isTrue();
    }

    @Test
    void heapPressureAloneMarksOverLimit() {
        // 计量值远低于上限，但老年代水位超过堆阈值 → 必然视为超限
        AtomicLong oldGenBytes = new AtomicLong(64L * 1024 * 1024);
        MemoryManager manager = new MemoryManager(1024L * 1024 * 1024, 32L * 1024 * 1024, oldGenBytes::get);
        manager.add(16);
        assertThat(manager.usedBytes()).isEqualTo(16);
        assertThat(manager.isOverLimit()).isTrue();
        // 老年代 GC 回收后水位回落至阈值内，立即恢复可写
        oldGenBytes.set(16L * 1024 * 1024);
        assertThat(manager.isOverLimit()).isFalse();
    }

    @Test
    void heapBelowLimitKeepsServing() {
        MemoryManager manager = new MemoryManager(1024L * 1024 * 1024,
                Runtime.getRuntime().maxMemory());
        manager.add(16);
        assertThat(manager.isOverLimit()).isFalse();
    }

    @Test
    void defaultHeapLimitIsPositiveFractionOfMaxHeap() {
        MemoryManager manager = new MemoryManager(1024 * 1024);
        long maxHeap = Runtime.getRuntime().maxMemory();
        assertThat(manager.heapLimitBytes()).isPositive()
                .isLessThanOrEqualTo(maxHeap);
        assertThat(manager.heapUsedBytes()).isPositive();
        MemoryPoolMXBean oldPool = MemoryManager.resolveOldGenPool();
        assertThat(oldPool).isNotNull();
        assertThat(MemoryManager.sampleOldGenBytes(null)).isZero();
    }

    @Test
    void highChurnOverwriteWithSmallLiveSetDoesNotFalseTriggerOom() {
        // 模拟高吞吐年轻代瞬态垃圾分配 + 少量活键反复覆写（远低于 16 MiB 逻辑上限）
        MemoryManager manager = new MemoryManager(16L * 1024 * 1024);
        MemTable table = MemTable.create(manager);
        byte[][] keys = new byte[128][];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = ("hot:key:" + i).getBytes(StandardCharsets.US_ASCII);
        }
        int sink = 0;
        for (int i = 0; i < 40_000; i++) {
            byte[] val = ("val-" + i + "-0123456789abcdef0123456789abcdef").getBytes(StandardCharsets.US_ASCII);
            table.put(keys[i & 127], val);
            // 制造大量瞬态短命对象（年轻代垃圾），绝不应误触发 OOM
            byte[] transientGarbage = new byte[2048];
            sink ^= transientGarbage[0];
            assertThat(manager.isOverLimit()).isFalse();
        }
        assertThat(sink).isZero();
        // 真实超过逻辑 maxBytes 上限时，必须严格返回超限
        manager.setMaxBytes(1024);
        assertThat(manager.isOverLimit()).isTrue();
    }

    @Test
    void rejectsNonPositiveMaxBytes() {
        assertThat(org.junit.jupiter.api.Assertions
                .assertThrows(IllegalArgumentException.class,
                        () -> new MemoryManager(0, 0))).isNotNull();
    }
}
