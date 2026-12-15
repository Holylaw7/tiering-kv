package io.tieringkv.network.connection;

import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespValue;

import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * 每连接响应保序器（ADR-0023 / B1 优化 / Wave 11C 池化缓冲释放闭环）：并行执行后按请求序号释放响应，
 * 保证 RESP“响应顺序 = 请求顺序”不被破坏。
 *
 * <p>仅由连接所属单线程 Netty EventLoop 访问：常规在途窗口（≤ 256）走 O(1) 零装箱
 * 环形数组槽位，仅超深 Pipeline（&gt; 256）时才懒初始化稀疏 {@link TreeMap} 溢出桶。
 */
public final class ResponseSequencer {

    private static final int RING_CAPACITY = 256;
    private static final int RING_MASK = RING_CAPACITY - 1;

    private long nextSequence = 1;
    private final RespValue[] ring = new RespValue[RING_CAPACITY];
    private final long[] ringSequences = new long[RING_CAPACITY];
    private TreeMap<Long, RespValue> overflow;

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
            int slot = (int) (sequence & RING_MASK);
            RespValue prev = ring[slot];
            if (prev != null) {
                RespEncodedBuf.releaseIfEncoded(prev);
            }
            ring[slot] = response;
            ringSequences[slot] = sequence;
        } else if (offset >= RING_CAPACITY) {
            if (overflow == null) {
                overflow = new TreeMap<>();
            }
            RespValue prev = overflow.put(sequence, response);
            if (prev != null) {
                RespEncodedBuf.releaseIfEncoded(prev);
            }
        } else {
            // 防御性兜底：过时或重复序号立即释放潜在池化缓冲
            RespEncodedBuf.releaseIfEncoded(response);
        }
    }

    /** 释放所有尚未排出的乱序缓存响应（用于连接断开或异常关闭时的零泄漏收口）。 */
    public void releaseAll() {
        for (int i = 0; i < RING_CAPACITY; i++) {
            RespValue pending = ring[i];
            if (pending != null) {
                RespEncodedBuf.releaseIfEncoded(pending);
                ring[i] = null;
            }
            ringSequences[i] = 0L;
        }
        if (overflow != null && !overflow.isEmpty()) {
            for (RespValue pending : overflow.values()) {
                RespEncodedBuf.releaseIfEncoded(pending);
            }
            overflow.clear();
        }
    }

    private void drainReady(Consumer<RespValue> writer) {
        while (true) {
            int slot = (int) (nextSequence & RING_MASK);
            if (ringSequences[slot] == nextSequence) {
                RespValue ready = ring[slot];
                ring[slot] = null;
                ringSequences[slot] = 0L;
                nextSequence++;
                writer.accept(ready);
                continue;
            }
            if (overflow != null && !overflow.isEmpty()
                    && overflow.firstKey().longValue() == nextSequence) {
                RespValue ready = overflow.pollFirstEntry().getValue();
                nextSequence++;
                writer.accept(ready);
                continue;
            }
            return;
        }
    }
}
