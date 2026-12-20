package io.tieringkv.command;

import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.util.Arrays;
import java.util.List;

/** APPEND key value：原子追加，返回逻辑新长度并守卫 TK 命名空间（ADR-0269 + ADR-0403）。 */
public final class AppendCommand implements Command {

    @Override
    public String name() {
        return "append";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name());
        }
        byte[] suffix = args.get(1);
        int[] logicalLen = new int[1];
        try {
            TypeSupport.update(storage, args.get(0), current -> {
                if (current != null
                        && TypedValueCodec.typeOf(current)
                        != ValueType.STRING) {
                    throw TypeSupport.wrongTypeException();
                }
                byte[] base = current == null
                        ? new byte[0]
                        : TypedValueCodec.decodeString(current);
                byte[] merged = Arrays.copyOf(base,
                        base.length + suffix.length);
                System.arraycopy(suffix, 0, merged,
                        base.length, suffix.length);
                logicalLen[0] = merged.length;
                return TypedValueCodec.encodeString(merged);
            });
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
        return new RespInteger(logicalLen[0]);
    }
}
