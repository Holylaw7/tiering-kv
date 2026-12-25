package io.tieringkv.protocol;

import java.util.List;

/**
 * RESP2 协议值类型（ADR-0006）。
 * sealed 封闭类型集合，Decoder / Encoder 可穷举处理，避免隐式状态。
 */
public sealed interface RespValue
        permits RespSimpleString, RespError, RespInteger,
        RespBulkString, RespEncodedBuf, RespArray, RespNull, RespMap, RespSet,
        RespDouble, RespBigNumber, RespPush {

    /**
     * 估算响应值在 RESP 线格式/出站缓冲中的保守字节占用（收口面 1 单连接全链路字节预算）：
     * 对标量、{@link RespBulkString} 与 {@link RespEncodedBuf} 为 O(1) 零分配。
     */
    default long estimatedEncodedBytes() {
        return switch (this) {
            case RespBulkString bulk -> (long) bulk.bytes().length + 16L;
            case RespEncodedBuf encoded -> encoded.encodedBytes();
            case RespSimpleString simple -> (long) simple.value().length() + 3L;
            case RespError err -> (long) err.message().length() + 3L;
            case RespBigNumber big -> (long) big.value().length() + 3L;
            case RespInteger ignored -> 16L;
            case RespDouble ignored -> 24L;
            case RespNull ignored -> 8L;
            case RespArray arr -> sumChildrenBytes(arr.values(), 16L);
            case RespSet set -> sumChildrenBytes(set.values(), 16L);
            case RespMap map -> sumChildrenBytes(map.pairs(), 16L);
            case RespPush push -> sumChildrenBytes(push.values(), (long) push.type().length() + 16L);
        };
    }

    private static long sumChildrenBytes(List<RespValue> children, long overhead) {
        long total = overhead;
        for (int i = 0, n = children.size(); i < n; i++) {
            total += children.get(i).estimatedEncodedBytes();
        }
        return total;
    }
}
