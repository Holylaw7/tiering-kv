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
 * INCRBYFLOAT key increment（ADR-0404 B2-P1-10 + v7.3.3 M2-P0-03）：
 * 单 L3 锁内原子增量浮点更新，保留原键 TTL，拒绝 NaN/Infinity、极端负指数展开 OOM 及超长字符串。
 */
public final class IncrByFloatCommand implements Command {

    /**
     * 允许参与 BigDecimal 精确加法与十进制展开的最大小数位数（防 1e-1000000000 在 add/toPlainString 触发 OOM）。
     * 覆盖 IEEE-754 double 全有限范围（最大绝对值 ~1.8e308、最小次正规数 ~4.9e-324）并保留充足十进制精度余量。
     */
    static final int MAX_DECIMAL_SCALE = 1_024;

    @Override
    public String name() {
        return "incrbyfloat";
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name());
        }
        final int maxStringBytes = CommandLimits.maxStringBytes();
        final BigDecimal delta;
        try {
            delta = parseFiniteDecimal(args.get(1), maxStringBytes);
        } catch (NumberFormatException e) {
            return new RespError("ERR value is not a valid float");
        } catch (DecimalOutOfRangeException e) {
            return new RespError(e.getMessage());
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
                    base = parseFiniteDecimal(TypedValueCodec.decodeString(current), maxStringBytes);
                }
                BigDecimal next = base.add(delta);
                double asDouble = next.doubleValue();
                if (!Double.isFinite(asDouble)) {
                    throw new ArithmeticException("ERR increment would produce NaN or Infinity");
                }
                String out = formatDecimal(next, maxStringBytes);
                formatted[0] = out;
                return TypedValueCodec.encodeString(out.getBytes(StandardCharsets.US_ASCII));
            });
            return new RespBulkString(formatted[0].getBytes(StandardCharsets.US_ASCII));
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        } catch (DecimalOutOfRangeException e) {
            return new RespError(e.getMessage());
        } catch (NumberFormatException e) {
            return new RespError("ERR value is not a valid float");
        } catch (ArithmeticException e) {
            return new RespError("ERR increment would produce NaN or Infinity");
        }
    }

    private static BigDecimal parseFiniteDecimal(byte[] raw, int maxStringBytes) {
        if (raw == null || raw.length == 0) {
            throw new NumberFormatException("empty");
        }
        if (raw.length > maxStringBytes) {
            throw new DecimalOutOfRangeException("ERR string exceeds maximum allowed size");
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
        BigDecimal parsed = new BigDecimal(text);
        int scale = parsed.scale();
        if (scale > MAX_DECIMAL_SCALE || scale < -MAX_DECIMAL_SCALE) {
            throw new DecimalOutOfRangeException("ERR float precision or scale out of range");
        }
        if (parsed.signum() == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal normalized = parsed.stripTrailingZeros();
        if (estimatedPlainLength(normalized) > maxStringBytes) {
            throw new DecimalOutOfRangeException("ERR string exceeds maximum allowed size");
        }
        return normalized;
    }

    private static String formatDecimal(BigDecimal value, int maxStringBytes) {
        if (value.signum() == 0) {
            return "0";
        }
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() > MAX_DECIMAL_SCALE || stripped.scale() < -MAX_DECIMAL_SCALE) {
            throw new DecimalOutOfRangeException("ERR float precision or scale out of range");
        }
        if (estimatedPlainLength(stripped) > maxStringBytes) {
            throw new DecimalOutOfRangeException("ERR string exceeds maximum allowed size");
        }
        return stripped.toPlainString();
    }

    static long estimatedPlainLength(BigDecimal value) {
        if (value.signum() == 0) {
            return 1L;
        }
        long sign = value.signum() < 0 ? 1L : 0L;
        long precision = value.precision();
        long scale = value.scale();
        if (scale <= 0L) {
            return sign + precision - scale;
        }
        if (precision > scale) {
            return sign + precision + 1L;
        }
        return sign + 2L + scale;
    }

    private static final class DecimalOutOfRangeException extends RuntimeException {
        DecimalOutOfRangeException(String message) {
            super(message);
        }
    }
}
