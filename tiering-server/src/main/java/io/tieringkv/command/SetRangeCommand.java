package io.tieringkv.command;

import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.util.List;

/** SETRANGE key offset value：按逻辑偏移零字节填充覆盖，保留 TTL 并守卫 TK 转义（ADR-0269 + ADR-0403）。 */
public final class SetRangeCommand implements Command {

    @Override
    public String name() {
        return "setrange";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.size() != 3) {
            return RespError.wrongArity(name());
        }
        try {
            byte[] existing = storage.get(args.get(0));
            if (existing != null
                    && TypedValueCodec.typeOf(existing)
                    != ValueType.STRING) {
                return TypeSupport.wrongType();
            }
            long offset = CommandUtil.parseLong(args.get(1));
            if (offset < 0) {
                return new RespError("ERR offset is out of range");
            }
            byte[] patch = args.get(2);
            long maxStringBytes = CommandLimits.maxStringBytes();
            if (offset > maxStringBytes || offset + patch.length > maxStringBytes) {
                return new RespError(
                        "ERR string exceeds maximum allowed size");
            }
            int[] logicalLen = new int[1];
            TypeSupport.update(storage, args.get(0), current -> {
                if (current != null
                        && TypedValueCodec.typeOf(current)
                        != ValueType.STRING) {
                    throw TypeSupport.wrongTypeException();
                }
                byte[] decoded = current == null
                        ? null
                        : TypedValueCodec.decodeString(current);
                int curLen = decoded == null ? 0 : decoded.length;
                int needed = (int) offset + patch.length;
                byte[] result = new byte[Math.max(needed, curLen)];
                if (decoded != null) {
                    System.arraycopy(decoded, 0, result, 0, curLen);
                }
                System.arraycopy(patch, 0, result,
                        (int) offset, patch.length);
                logicalLen[0] = result.length;
                return TypedValueCodec.encodeString(result);
            });
            return new RespInteger(logicalLen[0]);
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }
}
