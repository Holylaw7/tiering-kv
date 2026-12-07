package io.tieringkv.concurrency.hotkey;

import java.util.Arrays;

/**
 * 热点检测/缓存内部字节键（v7.0.1 优化）：
 * <ul>
 *   <li>存入集合/Map 时通过 {@link #copyOf(byte[])} 创建不可变防御副本并缓存向量化哈希；</li>
 *   <li>只读查询与删除通过线程本地探针 {@link #borrowLookup(byte[])} 实现零堆分配，
 *       调用方必须在紧邻的 {@code finally} 块内调用 {@link #release()} 清空数组引用。</li>
 * </ul>
 */
final class HotKeyBytes {

    private static final ThreadLocal<HotKeyBytes> LOOKUP =
            ThreadLocal.withInitial(HotKeyBytes::new);

    private byte[] data;
    private int hash;

    private HotKeyBytes() {
    }

    private HotKeyBytes(byte[] copiedData) {
        this.data = copiedData;
        this.hash = Arrays.hashCode(copiedData);
    }

    static HotKeyBytes copyOf(byte[] key) {
        return new HotKeyBytes(key.clone());
    }

    static HotKeyBytes borrowLookup(byte[] key) {
        HotKeyBytes probe = LOOKUP.get();
        probe.data = key;
        probe.hash = Arrays.hashCode(key);
        return probe;
    }

    void release() {
        this.data = null;
        this.hash = 0;
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof HotKeyBytes that)) {
            return false;
        }
        return hash == that.hash && Arrays.equals(data, that.data);
    }
}
