package io.tieringkv.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * 预编码 RESP2/RESP3 Bulk String 池化响应缓冲载体（Wave 11C / ADR-0401）：
 *
 * <p>用于在冷读路径上于 {@code BlockCache} 悲观 {@code StampedLock.readLock()} 保护期内将载荷
 * 一次性直写进独立的 Netty 池化 {@link ByteBuf}（含 {@code $<len>\r\n<val>\r\n} 完整帧），
 * 严禁与存储层 {@code DirectBufferPool} 共享底层内存（100% 守住 {@code v6.5.1 P0-10} 零堆外 UAF 红线）。
 *
 * <p>生命周期契约：严格限定在网络入站→响应保序→批刷写出边界内传递，通过原子状态位保证
 * {@link #detach()} / {@link #writeToAndRelease(ByteBuf)} / {@link #release()} 恰好消费/释放底层
 * {@link ByteBuf} 一次，彻底杜绝重复释放或连接中途强断导致的直接内存泄漏。
 */
public final class RespEncodedBuf implements RespValue {

    private static final int FALLBACK_COPY_CHUNK = 4096;
    private static final AtomicIntegerFieldUpdater<RespEncodedBuf> CONSUMED =
            AtomicIntegerFieldUpdater.newUpdater(RespEncodedBuf.class, "consumed");

    private volatile int consumed;
    private final int encodedBytes;
    private ByteBuf buffer;

    public RespEncodedBuf(ByteBuf buffer) {
        this.buffer = Objects.requireNonNull(buffer, "buffer");
        this.encodedBytes = Math.max(0, this.buffer.readableBytes());
    }

    /**
     * 在调用方持锁保护期内，直接从只读 {@link ByteBuffer} 的 {@code [offset, offset + length)}
     * 绝对区间编码完整 RESP Bulk String 帧至独立 Netty 池化 {@link ByteBuf}。
     *
     * <p>绝对不修改 {@code src} 的 {@code position}/{@code limit}，多线程共享 {@code src} 并发调用安全。
     */
    public static RespEncodedBuf encodeBulkStringFromNio(ByteBuffer src, int offset, int length) {
        if (length < 0) {
            throw new IllegalArgumentException("negative bulk length: " + length);
        }
        int headerLen = RespEncoder.bulkHeaderLength(length);
        int total = headerLen + length + 2;
        ByteBuf out = PooledByteBufAllocator.DEFAULT.ioBuffer(total, total);
        boolean success = false;
        try {
            writeBulkStringFromNio(out, src, offset, length);
            RespEncodedBuf wrapped = new RespEncodedBuf(out);
            success = true;
            return wrapped;
        } finally {
            if (!success) {
                out.release();
            }
        }
    }

    /**
     * 将只读 {@link ByteBuffer} 的 {@code [offset, offset + length)} 绝对区间直接编码为完整 RESP Bulk String 帧
     * 写入目标 {@link ByteBuf}（如连接所属 {@code ResponseBuffer}），绝不修改 {@code src} 的 {@code position}/{@code limit}。
     */
    public static void writeBulkStringFromNio(ByteBuf out, ByteBuffer src, int offset, int length) {
        if (length < 0) {
            throw new IllegalArgumentException("negative bulk length: " + length);
        }
        int total = RespEncoder.bulkHeaderLength(length) + length + 2;
        out.ensureWritable(total);
        RespEncoder.writeBulkHeader(out, length);
        if (length > 0) {
            int dstIdx = out.writerIndex();
            if (out.nioBufferCount() == 1) {
                ByteBuffer dst = out.internalNioBuffer(dstIdx, length);
                // 注意：PooledDirectByteBuf.internalNioBuffer 的 position() 指向 PoolChunk 内真实起始偏移，绝不可写 0
                dst.put(dst.position(), src, offset, length);
                out.writerIndex(dstIdx + length);
            } else {
                copyNioFallback(src, offset, length, out);
            }
        }
        out.writeByte('\r').writeByte('\n');
    }

    private static void copyNioFallback(ByteBuffer src, int offset, int length, ByteBuf out) {
        byte[] chunk = new byte[Math.min(length, FALLBACK_COPY_CHUNK)];
        int remaining = length;
        int pos = offset;
        while (remaining > 0) {
            int n = Math.min(remaining, chunk.length);
            src.get(pos, chunk, 0, n);
            out.writeBytes(chunk, 0, n);
            pos += n;
            remaining -= n;
        }
    }

    /** 构造时缓存的帧总字节数（即使底层 ByteBuf 已释放也可安全读取，零 IllegalReferenceCountException）。 */
    public int encodedBytes() {
        return encodedBytes;
    }

    public int readableBytes() {
        ByteBuf b = this.buffer;
        return (consumed == 0 && b != null) ? b.readableBytes() : 0;
    }

    public boolean isReleased() {
        return consumed != 0;
    }

    /** 原子移交底层 {@link ByteBuf} 所有权（供零二次拷贝直接 flush）；已消费则返回 null。 */
    public ByteBuf detach() {
        if (!CONSUMED.compareAndSet(this, 0, 1)) {
            return null;
        }
        ByteBuf b = this.buffer;
        this.buffer = null;
        return b;
    }

    /** 将预编码帧写入目标响应缓冲并立即释放底层池化 {@link ByteBuf}。 */
    public void writeToAndRelease(ByteBuf out) {
        ByteBuf b = detach();
        if (b == null) {
            return;
        }
        try {
            out.writeBytes(b, b.readerIndex(), b.readableBytes());
        } finally {
            b.release();
        }
    }

    /** 幂等释放底层 {@link ByteBuf}（用于连接关闭、异常丢弃或停机排空）。 */
    public void release() {
        ByteBuf b = detach();
        if (b != null) {
            b.release();
        }
    }

    /** 工具方法：安全释放可能为 {@link RespEncodedBuf} 的响应对象。 */
    public static void releaseIfEncoded(RespValue value) {
        if (value instanceof RespEncodedBuf encoded) {
            encoded.release();
        }
    }
}
