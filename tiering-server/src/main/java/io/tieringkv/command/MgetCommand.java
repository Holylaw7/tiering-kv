package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.util.ArrayList;
import java.util.List;

/** MGET key...：批量读，缺失或非 String 键统一返回 nil（ADR-0271 + ADR-0404）。 */
public final class MgetCommand implements Command {

    @Override
    public String name() {
        return "mget";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.isEmpty()) {
            return RespError.wrongArity(name());
        }
        long maxResponseBytes = CommandLimits.maxMultiBulkResponseBytes();
        long accumulatedBytes = 16L;
        List<RespValue> values = new ArrayList<>(args.size());
        for (byte[] key : args) {
            byte[] value = storage.get(key);
            if (value == null || TypedValueCodec.typeOf(value) != ValueType.STRING) {
                accumulatedBytes += 5L;
                if (accumulatedBytes > maxResponseBytes) {
                    return new RespError(CommandLimits.MULTI_BULK_RESPONSE_LIMIT_ERROR);
                }
                values.add(RespNull.BULK_STRING);
            } else {
                accumulatedBytes += (long) TypedValueCodec.decodedStringLength(value) + 16L;
                if (accumulatedBytes > maxResponseBytes) {
                    return new RespError(CommandLimits.MULTI_BULK_RESPONSE_LIMIT_ERROR);
                }
                values.add(new RespBulkString(TypedValueCodec.decodeString(value)));
            }
        }
        return new RespArray(values);
    }
}
