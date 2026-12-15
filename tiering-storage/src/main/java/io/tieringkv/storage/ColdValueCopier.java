package io.tieringkv.storage;

import java.nio.ByteBuffer;

/**
 * 冷层只读值拷出回调（Wave 11C / ADR-0401）：
 *
 * <p>严格在 {@code BlockCache} 分片悲观 {@code StampedLock.readLock()} 保护期内同步执行；
 * 实现方必须在本方法返回前把 {@code [offset, offset + length)} 区间拷入独立目标缓冲（堆数组或独立池化缓冲），
 * 严禁修改 {@code src} 的 {@code position}/{@code limit} 或将 {@code src} 引用/切片逃逸至锁外
 * （100% 守住 {@code v6.5.1 P0-10} 零堆外 UAF 红线）。
 *
 * @param <R> 拷出产出的结果类型
 */
@FunctionalInterface
public interface ColdValueCopier<R> {

    R copyLiveValue(ByteBuffer src, int offset, int length);
}
