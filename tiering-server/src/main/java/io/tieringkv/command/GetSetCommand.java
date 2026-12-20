package io.tieringkv.command;

import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.util.List;

/** GETSET key value：返回旧值并清除 TTL（ADR-0269）。 */
public final class GetSetCommand implements Command {

    @Override
    public String name() {
        return "getset";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name());
        }
        byte[] existing = storage.get(args.get(0));
        if (existing != null
                && TypedValueCodec.typeOf(existing)
                != ValueType.STRING) {
            return TypeSupport.wrongType();
        }
        byte[] old;
        byte[] encoded = TypedValueCodec.encodeString(args.get(1));
        if (storage instanceof AtomicStringOps atomic) {
            old = atomic.getSet(args.get(0), encoded);
        } else {
            old = storage.get(args.get(0));
            storage.put(args.get(0), encoded);
        }
        return old == null ? RespNull.BULK_STRING
                : new RespBulkString(TypedValueCodec.decodeString(old));
    }
}
