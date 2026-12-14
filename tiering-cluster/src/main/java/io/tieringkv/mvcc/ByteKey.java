package io.tieringkv.mvcc;

import java.util.Arrays;
import java.util.Objects;

/**
 * {@code byte[]} 键包装（并发 Map 友好，Wave 11B Round 2 缓存哈希与包内零克隆瞬时查找键）：
 * <ul>
 *   <li>对外公开构造 {@link #ByteKey(byte[])} 与 {@link #key()} 严格防御性克隆，保证外部不可变性；</li>
 *   <li>包内 {@link #lookup(byte[])} 仅用于瞬时只读查找/删除（绝不存入 Map 持久化），消除热路径 {@code byte[].clone()}；</li>
 *   <li>包内 {@link #wrapOwned(byte[])} 复用已由调用方独占克隆的内部字节数组（如 {@link MvccEntry#keyBytes()}）。</li>
 * </ul>
 */
public final class ByteKey {

    private final byte[] key;
    private final int hash;

    public ByteKey(byte[] key) {
        this(Objects.requireNonNull(key, "key").clone(), true);
    }

    private ByteKey(byte[] ownedOrTransient, boolean ignoredInternal) {
        this.key = ownedOrTransient;
        this.hash = Arrays.hashCode(ownedOrTransient);
    }

    /** 包内瞬时查找键（零克隆；仅限 {@code get}/{@code computeIfPresent}/{@code remove}，禁止存入 Map）。 */
    static ByteKey lookup(byte[] raw) {
        return new ByteKey(Objects.requireNonNull(raw, "raw"), true);
    }

    /** 包内独占数组零克隆封装（调用方保证数组已克隆且永不再修改）。 */
    static ByteKey wrapOwned(byte[] ownedClone) {
        return new ByteKey(Objects.requireNonNull(ownedClone, "ownedClone"), true);
    }

    public byte[] key() {
        return key.clone();
    }

    /** 零拷贝内部访问（GC/索引持久化专用）；调用方禁止修改返回数组。 */
    public byte[] keyBytes() {
        return key;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof ByteKey that
                && this.hash == that.hash
                && Arrays.equals(this.key, that.key);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public String toString() {
        return "ByteKey[key=" + Arrays.toString(key) + "]";
    }
}
