package io.tieringkv.command;

import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.util.List;

/** GETDEL key：原子校验 String 类型后返回旧值并删除，非 String 返回 WRONGTYPE 且不破坏原键（ADR-0269 + ADR-0404）。 */
public final class GetDelCommand implements Command {

    @Override
    public String name() {
        return "getdel";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.size() != 1) {
            return RespError.wrongArity(name());
        }
        byte[][] prevHolder = new byte[1][];
        try {
            TypeSupport.update(storage, args.get(0), current -> {
                if (current == null) {
                    return null;
                }
                if (TypedValueCodec.typeOf(current) != ValueType.STRING) {
                    throw TypeSupport.wrongTypeException();
                }
                prevHolder[0] = current;
                return null;
            });
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
        return prevHolder[0] == null ? RespNull.BULK_STRING
                : new RespBulkString(TypedValueCodec.decodeString(prevHolder[0]));
    }
}
