package io.tieringkv.network.connection;

import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespValue;

import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * 每连接响应保序器（ADR-0023 / B1 优化 / Wave 11C 池化缓冲释放闭环 / v7.3.3 M2-P0-01 字节记账）：
 * 并行执行后按请求序号释放响应，保证 RESP“响应顺序 = 请求顺序”不被破坏。
 *
 * <p>仅由连接所属单线程 Netty EventLoop 访问：常规在途窗口（≤ 256）走 O(1) 零装箱
 * 环形数组槽位并维护原始类型字节账本 {@code pendingCount / pendingBytes}；
 * 仅超深 Pipeline（&gt; 256）时才懒初始化稀疏 {@link TreeMap} 溢出桶。
 * 所有 {@link RespEncodedBuf} 均在释放前缓存其字节数，{@link #releaseAll()} 严格幂等。
 */
public final class ResponseSequencer {

    private static final int RING_CAPACITY = 256;
    private static final int RING_MASK = RING_CAPACITY - 1;

    private record OverflowEntry(RespValue value, long bytes) { }

    private long nextSequence = 1;
    private final RespValue[] ring = new RespValue[RING_CAPACITY];
    private final long[] ringSequences = new long[RING_CAPACITY];
    private final long[] ringBytes = new long[RING_CAPACITY];
    private TreeMap<Long, OverflowEntry> overflow;
    private int pendingCount;
    private long pendingBytes;

    /** 当前滞留在保序环与溢出桶中的未排出响应条数（EventLoop 本地零分配读取）。 */
    public int pendingCount() {
        return pendingCount;
    }

    /** 当前滞留在保序环与溢出桶中的保守估算字节总数（EventLoop 本地零分配读取）。 */
    public long pendingBytes() {
        return pendingBytes;
    }

    /** 下一个待顺序释放的请求序号。 */
    public long nextSequence() {
        return nextSequence;
    }

    /**
     * 判断指定序号是否恰好为下一个顺序响应且其后续序号尚未缓冲（适用于单跳 {@code P=1} 零二次拷贝直刷）。
     */
    public boolean canDirectFlush(long sequence) {
        if (sequence != nextSequence) {
            return false;
        }
        long following = sequence + 1;
        int nextSlot = (int) (following & RING_MASK);
        if (ringSequences[nextSlot] == following) {
            return false;
        }
        return overflow == null || overflow.isEmpty() || overflow.firstKey().longValue() != following;
    }

    /** 配合 {@link #canDirectFlush(long)} 推进单条顺序响应序号。 */
    public void advanceSingle(long sequence) {
        if (sequence == nextSequence) {
            nextSequence++;
        }
    }

    public void complete(long sequence, RespValue response, Consumer<RespValue> writer) {
        if (sequence == nextSequence) {
            // 顺序到达热路径：直接透传，零存储、零装箱
            nextSequence++;
            writer.accept(response);
            drainReady(writer);
            return;
        }
        long offset = sequence - nextSequence;
        if (offset > 0 && offset < RING_CAPACITY) {
            long bytes = Math.max(0L, response.estimatedEncodedBytes());
            int slot = (int) (sequence & RING_MASK);
            RespValue prev = ring[slot];
            if (prev != null) {
                long prevBytes = ringBytes[slot];
                ring[slot] = null;
                ringBytes[slot] = 0L;
                pendingCount = Math.max(0, pendingCount - 1);
                pendingBytes = Math.max(0L, pendingBytes - prevBytes);
                RespEncodedBuf.releaseIfEncoded(prev);
            }
            ring[slot] = response;
            ringSequences[slot] = sequence;
            ringBytes[slot] = bytes;
            pendingCount++;
            pendingBytes += bytes;
        } else if (offset >= RING_CAPACITY) {
            long bytes = Math.max(0L, response.estimatedEncodedBytes());
            if (overflow == null) {
                overflow = new TreeMap<>();
            }
            OverflowEntry prev = overflow.put(sequence, new OverflowEntry(response, bytes));
            if (prev != null) {
                pendingCount = Math.max(0, pendingCount - 1);
                pendingBytes = Math.max(0L, pendingBytes - prev.bytes());
                RespEncodedBuf.releaseIfEncoded(prev.value());
            }
            pendingCount++;
            pendingBytes += bytes;
        } else {
            // 防御性兜底：过时或重复序号立即释放潜在池化缓冲
            RespEncodedBuf.releaseIfEncoded(response);
        }
    }

    /** 幂等释放所有尚未排出的乱序缓存响应（先清引用与账本再释放，杜绝重复释放与 ByteBuf 泄漏）。 */
    public void releaseAll() {
        if (pendingCount == 0 && (overflow == null || overflow.isEmpty())) {
            pendingBytes = 0L;
            return;
        }
        for (int i = 0; i < RING_CAPACITY; i++) {
            RespValue pending = ring[i];
            if (pending != null) {
                ring[i] = null;
                ringSequences[i] = 0L;
                ringBytes[i] = 0L;
                RespEncodedBuf.releaseIfEncoded(pending);
            }
        }
        if (overflow != null && !overflow.isEmpty()) {
            for (OverflowEntry entry : overflow.values()) {
                RespEncodedBuf.releaseIfEncoded(entry.value());
            }
            overflow.clear();
        }
        pendingCount = 0;
        pendingBytes = 0L;
    }

    private void drainReady(Consumer<RespValue> writer) {
        while (pendingCount > 0) {
            int slot = (int) (nextSequence & RING_MASK);
            if (ringSequences[slot] == nextSequence) {
                RespValue ready = ring[slot];
                long readyBytes = ringBytes[slot];
                ring[slot] = null;
                ringSequences[slot] = 0L;
                ringBytes[slot] = 0L;
                pendingCount = Math.max(0, pendingCount - 1);
                pendingBytes = Math.max(0L, pendingBytes - readyBytes);
                nextSequence++;
                writer.accept(ready);
                continue;
            }
            if (overflow != null && !overflow.isEmpty()
                    && overflow.firstKey().longValue() == nextSequence) {
                OverflowEntry entry = overflow.pollFirstEntry().getValue();
                pendingCount = Math.max(0, pendingCount - 1);
                pendingBytes = Math.max(0L, pendingBytes - entry.bytes());
                nextSequence++;
                writer.accept(entry.value());
                continue;
            }
            return;
        }
    }
}
