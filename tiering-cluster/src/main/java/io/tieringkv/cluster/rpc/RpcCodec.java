package io.tieringkv.cluster.rpc;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.MessageToByteEncoder;

import java.util.List;

/** RPC 帧编解码（ADR-0041 + Wave 11A / ADR-0399 零克隆编码、前缀直写与 Fail-Closed 校验）。 */
public final class RpcCodec {

    private static final int HEADER_BYTES = 13;
    private static final int MAX_FRAME_LENGTH = 64 * 1024 * 1024;

    private RpcCodec() {
    }

    public static final class Encoder extends MessageToByteEncoder<RpcFrame> {
        @Override
        protected void encode(ChannelHandlerContext ctx, RpcFrame frame, ByteBuf out) {
            byte[] prefix = frame.rawPrefix();
            byte[] raw = frame.rawPayload();
            int prefixLen = prefix == null ? 0 : prefix.length;
            int totalPayloadLen = prefixLen + raw.length;
            out.writeInt(HEADER_BYTES + totalPayloadLen);
            out.writeLong(frame.requestId());
            out.writeByte(frame.type().wireValue());
            out.writeInt(totalPayloadLen);
            if (prefixLen > 0) {
                out.writeBytes(prefix);
            }
            if (raw.length > 0) {
                out.writeBytes(raw);
            }
        }
    }

    public static final class Decoder extends ByteToMessageDecoder {
        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            if (in.readableBytes() < 4) {
                return;
            }
            in.markReaderIndex();
            int length = in.readInt();
            if (length < HEADER_BYTES || length > MAX_FRAME_LENGTH) {
                throw new IllegalArgumentException("bad frame length " + length);
            }
            if (in.readableBytes() < length) {
                in.resetReaderIndex();
                return;
            }
            long requestId = in.readLong();
            RpcMessageType type = RpcMessageType.fromWire(in.readByte());
            int payloadLength = in.readInt();
            int expectedPayloadLength = length - HEADER_BYTES;
            if (payloadLength != expectedPayloadLength) {
                throw new IllegalArgumentException(
                        "bad payload length " + payloadLength + " for frame length " + length);
            }
            byte[] payload = payloadLength == 0 ? RpcFrame.EMPTY_BYTES : new byte[payloadLength];
            if (payloadLength > 0) {
                in.readBytes(payload);
            }
            out.add(RpcFrame.wrapOwned(requestId, type, payload));
        }
    }
}
