package io.tieringkv.network.response;

import io.netty.buffer.ByteBuf;
import io.tieringkv.protocol.RespEncodedBuf;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.protocol.RespValue;

import java.util.function.Consumer;

/**
 * 自适应响应批处理（ADR-0032 / Wave 11C 零二次拷贝直刷）：批满阈值或本批请求归零时一次 flush，
 * 顺序由 ResponseSequencer 保证；仅由连接事件循环访问。
 */
public final class ResponseBatcher {

    /** 单批累积响应字节刷盘阈值（ADR-0404 B2-P0-2：避免 64 x 64KiB = 4MiB 尖刺）。 */
    public static final int DEFAULT_MAX_BATCH_BYTES = 256 * 1024;

    private final ResponseBuffer buffer;
    private final int batchThreshold;
    private final int maxBatchBytes;
    private final Consumer<ByteBuf> flusher;
    private int pending;
    private volatile RespVersion version = RespVersion.RESP2;

    public ResponseBatcher(ResponseBuffer buffer, int batchThreshold, Consumer<ByteBuf> flusher) {
        this(buffer, batchThreshold, DEFAULT_MAX_BATCH_BYTES, flusher);
    }

    public ResponseBatcher(ResponseBuffer buffer,
                           int batchThreshold,
                           int maxBatchBytes,
                           Consumer<ByteBuf> flusher) {
        this.buffer = buffer;
        this.batchThreshold = Math.max(1, batchThreshold);
        this.maxBatchBytes = Math.max(1024, maxBatchBytes);
        this.flusher = flusher;
    }

    public boolean isBufferEmpty() {
        return buffer.isEmpty();
    }

    public ResponseBuffer buffer() {
        return buffer;
    }

    /** 供内联直写 {@link ResponseBuffer} 路径推进批计数并在条数或字节满阈时刷出。 */
    public void onAppended() {
        pending++;
        if (pending >= batchThreshold || buffer.readableBytes() >= maxBatchBytes) {
            flush();
        }
    }

    /** 当响应缓冲为空且为单跳直出时，直接将预编码池化 {@link ByteBuf} 移交写出（零二次拷贝）。 */
    public void directFlushEncoded(RespEncodedBuf encoded) {
        ByteBuf direct = encoded.detach();
        if (direct != null) {
            flusher.accept(direct);
        }
    }

    public void offer(RespValue value, boolean noMorePending) {
        if (value instanceof RespEncodedBuf encoded && buffer.isEmpty() && noMorePending) {
            directFlushEncoded(encoded);
            return;
        }
        buffer.append(value, version);
        pending++;
        if (pending >= batchThreshold || buffer.readableBytes() >= maxBatchBytes || noMorePending) {
            flush();
        }
    }

    public void flush() {
        if (buffer.isEmpty()) {
            return;
        }
        ByteBuf out = buffer.takeAndReset();
        pending = 0;
        flusher.accept(out);
    }

    public void setVersion(RespVersion version) {
        if (version != null) {
            this.version = version;
        }
    }

    public void close() {
        buffer.releaseIfEmpty();
    }
}
