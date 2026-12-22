package io.tieringkv.command;

import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * INCRBYFLOAT key increment（ADR-0404 B2-P1-10）：
 * 单 L3 锁内原子增量浮点更新，保留原键 TTL，拒绝 NaN/Infinity 及非字符串类型。
 */
public final class IncrByFloatCommand implements Command {

    @Override
    public String name() {
        return "incrbyfloat";
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name());
        }
        final BigDecimal delta;
        try {
            delta = parseFiniteDecimal(args.get(1));
        } catch (NumberFormatException e) {
            return new RespError("ERR value is not a valid float");
        }
        byte[] key = args.get(0);
        String[] formatted = new String[1];
        try {
            TypeSupport.update(storage, key, current -> {
                BigDecimal base;
                if (current == null) {
                    base = BigDecimal.ZERO;
                } else {
                    if (TypedValueCodec.typeOf(current) != ValueType.STRING) {
                        throw TypeSupport.wrongTypeException();
                    }
                    base = parseFiniteDecimal(TypedValueCodec.decodeString(current));
                }
                BigDecimal next = base.add(delta);
                double asDouble = next.doubleValue();
                if (!Double.isFinite(asDouble)) {
                    throw new ArithmeticException("ERR increment would produce NaN or Infinity");
                }
                String out = formatDecimal(next);
                formatted[0] = out;
                return TypedValueCodec.encodeString(out.getBytes(StandardCharsets.US_ASCII));
            });
            return new RespBulkString(formatted[0].getBytes(StandardCharsets.US_ASCII));
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        } catch (NumberFormatException e) {
            return new RespError("ERR value is not a valid float");
        } catch (ArithmeticException e) {
            return new RespError("ERR increment would produce NaN or Infinity");
        }
    }

    private static BigDecimal parseFiniteDecimal(byte[] raw) {
        if (raw == null || raw.length == 0) {
            throw new NumberFormatException("empty");
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        // 与 Redis 保持一致：拒绝前后空白、NaN 与 Infinity
        if (!text.equals(text.trim())) {
            throw new NumberFormatException("whitespace");
        }
        double parsedDouble = Double.parseDouble(text);
        if (!Double.isFinite(parsedDouble)) {
            throw new NumberFormatException("non-finite");
        }
        return new BigDecimal(text);
    }

    private static String formatDecimal(BigDecimal value) {
        if (value.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            return stripped.toPlainString();
        }
        return stripped.toPlainString();
    }
}
