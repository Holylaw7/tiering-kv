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

/** GETSET key value：单键锁原子校验 String 类型后覆写并清除 TTL，非 String 返回 WRONGTYPE（ADR-0269 + ADR-0404）。 */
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
        byte[] encoded = TypedValueCodec.encodeString(args.get(1));
        byte[] old;
        if (storage instanceof AtomicStringOps atomic) {
            try {
                AtomicStringOps.SetResult res = atomic.setConditional(
                        args.get(0),
                        encoded,
                        StorageEngine.NO_TTL,
                        AtomicStringOps.SetCondition.ALWAYS,
                        true);
                old = res.previousValue();
            } catch (AtomicStringOps.WrongValueTypeException e) {
                return TypeSupport.wrongType();
            }
        } else {
            byte[] existing = storage.get(args.get(0));
            if (existing != null
                    && TypedValueCodec.typeOf(existing) != ValueType.STRING) {
                return TypeSupport.wrongType();
            }
            storage.put(args.get(0), encoded);
            old = existing;
        }
        return old == null ? RespNull.BULK_STRING
                : new RespBulkString(TypedValueCodec.decodeString(old));
    }
}
