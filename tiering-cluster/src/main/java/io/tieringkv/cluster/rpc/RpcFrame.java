package io.tieringkv.cluster.rpc;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * 线协议帧（ADR-0041 + Wave 11A / ADR-0399 零克隆内部通路与零拷贝信封前缀）：
 * {@code LENGTH(4B) | REQUEST_ID(8B) | TYPE(1B) | PAYLOAD_LENGTH(4B) | [PREFIX] | PAYLOAD}。
 * <p>公共构造器与 {@link #payload()} 严格保留防御拷贝契约；同包底层编解码/传输路径通过
 * {@link #wrapOwned(long, RpcMessageType, byte[])} / {@link #wrapOwnedWithPrefix(long, RpcMessageType, byte[], byte[])}
 * 直接流式写入 Netty 池化 {@code ByteBuf}，免除信封拼装与多轮克隆。</p>
 */
public final class RpcFrame {

    public static final byte[] EMPTY_BYTES = new byte[0];

    private final long requestId;
    private final RpcMessageType type;
    private final byte[] prefix;
    private final byte[] payload;

    public RpcFrame(long requestId, RpcMessageType type, byte[] payload) {
        this.requestId = requestId;
        this.type = Objects.requireNonNull(type, "type");
        Objects.requireNonNull(payload, "payload");
        this.prefix = null;
        this.payload = payload.length == 0 ? EMPTY_BYTES : payload.clone();
    }

    private RpcFrame(long requestId, RpcMessageType type, byte[] ownedPrefix, byte[] ownedPayload) {
        this.requestId = requestId;
        this.type = Objects.requireNonNull(type, "type");
        Objects.requireNonNull(ownedPayload, "ownedPayload");
        this.prefix = (ownedPrefix == null || ownedPrefix.length == 0) ? null : ownedPrefix;
        this.payload = ownedPayload.length == 0 ? EMPTY_BYTES : ownedPayload;
    }

    /** 所有权转移构造：调用方保证不再修改 {@code ownedPayload}，跳过防御克隆。 */
    public static RpcFrame wrapOwned(long requestId, RpcMessageType type, byte[] ownedPayload) {
        return new RpcFrame(requestId, type, null, ownedPayload);
    }

    /**
     * 零拷贝前缀拼装构造（Wave 11A Round 2）：发送端无需分配并拷贝 {@code [groupId header + payload]}
     * 中间数组，由 {@link RpcCodec.Encoder} 顺序写出两段字节。
     */
    public static RpcFrame wrapOwnedWithPrefix(long requestId, RpcMessageType type,
                                               byte[] ownedPrefix, byte[] ownedPayload) {
        return new RpcFrame(requestId, type, ownedPrefix, ownedPayload);
    }

    public long requestId() {
        return requestId;
    }

    public RpcMessageType type() {
        return type;
    }

    /** 返回防御拷贝后的完整载荷字节数组，防止外部误改帧内部状态。 */
    public byte[] payload() {
        if (prefix == null) {
            return payload.length == 0 ? EMPTY_BYTES : payload.clone();
        }
        byte[] combined = new byte[prefix.length + payload.length];
        System.arraycopy(prefix, 0, combined, 0, prefix.length);
        if (payload.length > 0) {
            System.arraycopy(payload, 0, combined, prefix.length, payload.length);
        }
        return combined;
    }

    /** 完整载荷字节长度（零拷贝）。 */
    public int payloadLength() {
        return (prefix == null ? 0 : prefix.length) + payload.length;
    }

    /** 读取载荷指定下标字节（零拷贝，用于响应首字节状态码快速判定）。 */
    public byte payloadByte(int index) {
        if (prefix == null) {
            return payload[index];
        }
        return index < prefix.length ? prefix[index] : payload[index - prefix.length];
    }

    /** 复制载荷子区间 {@code [from, to)}，避免先全量克隆再二次切片。 */
    public byte[] copyPayloadRange(int from, int to) {
        int total = payloadLength();
        if (from < 0 || to < from || to > total) {
            throw new IndexOutOfBoundsException(
                    "range [" + from + ", " + to + ") out of bounds for length " + total);
        }
        if (from == to) {
            return EMPTY_BYTES;
        }
        if (prefix == null) {
            return Arrays.copyOfRange(payload, from, to);
        }
        byte[] all = payload();
        return Arrays.copyOfRange(all, from, to);
    }

    /** 将载荷子区间直接按 UTF-8 解码为字符串（零中间数组拷贝）。 */
    public String payloadUtf8(int offset, int length) {
        if (length == 0) {
            return "";
        }
        if (prefix == null) {
            return new String(payload, offset, length, StandardCharsets.UTF_8);
        }
        byte[] all = payload();
        return new String(all, offset, length, StandardCharsets.UTF_8);
    }

    byte[] rawPrefix() {
        return prefix;
    }

    /** 包内只读访问原始载荷字节数组，仅限 {@code io.tieringkv.cluster.rpc} 编解码与信封路由使用。 */
    byte[] rawPayload() {
        return payload;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RpcFrame other)) {
            return false;
        }
        return requestId == other.requestId
                && type == other.type
                && Arrays.equals(payload(), other.payload());
    }

    @Override
    public int hashCode() {
        int result = Long.hashCode(requestId);
        result = 31 * result + type.hashCode();
        result = 31 * result + Arrays.hashCode(payload());
        return result;
    }

    @Override
    public String toString() {
        return "RpcFrame[requestId=" + requestId + ", type=" + type
                + ", payloadLength=" + payloadLength() + "]";
    }
}
