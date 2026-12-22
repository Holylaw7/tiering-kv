package io.tieringkv.network.response;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespEncoder;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.protocol.RespValue;

import java.nio.ByteBuffer;

/**
 * 每连接复用响应缓冲（ADR-0033 / Wave 11C Round 2 自适应初始容量与零包装直写）：
 * 编码累积于单个 ByteBuf，批处理一次写出，消除流水线批次多次扩容拷贝与热/冷读中间包装对象。
 */
public final class ResponseBuffer {

    private static final int MIN_INITIAL_CAPACITY = 512;
    private static final int MAX_INITIAL_CAPACITY = 16_384;

    private final ByteBufAllocator allocator;
    private ByteBuf buffer;
    private int nextInitialCapacity = MIN_INITIAL_CAPACITY;

    public ResponseBuffer(ByteBufAllocator allocator) {
        this.allocator = allocator;
    }

    private ByteBuf ensureBuffer(int minWritable) {
        if (buffer == null) {
            int init = Math.max(nextInitialCapacity, minWritable);
            buffer = allocator.buffer(init);
        }
        return buffer;
    }

    public void append(RespValue value) {
        append(value, RespVersion.RESP2);
    }

    public void append(RespValue value, RespVersion version) {
        RespEncoder.write(ensureBuffer(64), value, version);
    }

    /** 零 {@code RespBulkString} 包装直接写入字节数组响应（Wave 11C Round 2 热读内联优化）。 */
    public void appendBulkStringBytes(byte[] bytes) {
        int needed = RespEncoder.bulkHeaderLength(bytes.length) + bytes.length + 2;
        RespEncoder.writeBulkString(ensureBuffer(needed), bytes);
    }

    /**
     * 零 {@code RespEncodedBuf} / 零二次拷贝从只读 {@link ByteBuffer} 绝对区间直写完整 RESP Bulk 帧
     * （Wave 11C Round 2 冷读 BlockCache 命中内联直写，严格在悲观读锁内完成拷出，绝不修改 {@code src} 游标）。
     */
    public void appendBulkFromNio(ByteBuffer src, int offset, int length) {
        int needed = RespEncoder.bulkHeaderLength(length) + length + 2;
        RespEncodedBuf.writeBulkStringFromNio(ensureBuffer(needed), src, offset, length);
    }

    public boolean isEmpty() {
        return buffer == null || buffer.readableBytes() == 0;
    }

    public int readableBytes() {
        return buffer == null ? 0 : buffer.readableBytes();
    }

    /** 取出缓冲（所有权移交写出方），按本批实测字节数自适应调整下批初始容量以消除扩容拷贝。 */
    public ByteBuf takeAndReset() {
        ByteBuf out = buffer;
        buffer = null;
        if (out != null) {
            int written = out.readableBytes();
            if (written > nextInitialCapacity) {
                int pow2 = Integer.highestOneBit(written - 1) << 1;
                nextInitialCapacity = Math.min(MAX_INITIAL_CAPACITY, Math.max(MIN_INITIAL_CAPACITY, pow2));
            } else if (written < (nextInitialCapacity >>> 2) && nextInitialCapacity > MIN_INITIAL_CAPACITY) {
                nextInitialCapacity = Math.max(MIN_INITIAL_CAPACITY, nextInitialCapacity >>> 1);
            }
        }
        return out;
    }

    public void releaseIfEmpty() {
        if (buffer != null) {
            buffer.release();
            buffer = null;
        }
    }
}
