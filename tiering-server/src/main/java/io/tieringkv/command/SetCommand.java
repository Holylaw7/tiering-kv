package io.tieringkv.command;

import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * SET key value [NX | XX] [GET] [EX seconds | PX milliseconds | EXAT unix-time-seconds | PXAT unix-time-milliseconds | KEEPTTL]
 * （ADR-0404 B2-P1-10）：单 L3 原子条件写，兼容 Batch 1 TK\x00 字符串隔离与 GET 非字符串 WRONGTYPE 保护。
 */
public final class SetCommand implements Command {

    @Override
    public String name() {
        return "set";
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        if (args.size() < 2) {
            return RespError.wrongArity(name());
        }
        byte[] key = args.get(0);
        byte[] rawValue = args.get(1);
        if (args.size() == 2) {
            storage.putOwned(key, TypedValueCodec.encodeString(rawValue), StorageEngine.NO_TTL);
            return new RespSimpleString("OK");
        }

        AtomicStringOps.SetCondition condition = AtomicStringOps.SetCondition.ALWAYS;
        boolean hasCondition = false;
        boolean hasTtlOption = false;
        boolean returnPrevious = false;
        long ttlMillis = StorageEngine.NO_TTL;

        int i = 2;
        try {
            while (i < args.size()) {
                String opt = new String(args.get(i), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                switch (opt) {
                    case "nx" -> {
                        if (hasCondition) {
                            return new RespError("ERR syntax error");
                        }
                        condition = AtomicStringOps.SetCondition.IF_ABSENT;
                        hasCondition = true;
                        i++;
                    }
                    case "xx" -> {
                        if (hasCondition) {
                            return new RespError("ERR syntax error");
                        }
                        condition = AtomicStringOps.SetCondition.IF_PRESENT;
                        hasCondition = true;
                        i++;
                    }
                    case "get" -> {
                        returnPrevious = true;
                        i++;
                    }
                    case "keepttl" -> {
                        if (hasTtlOption) {
                            return new RespError("ERR syntax error");
                        }
                        ttlMillis = AtomicStringOps.KEEP_TTL;
                        hasTtlOption = true;
                        i++;
                    }
                    case "ex" -> {
                        if (hasTtlOption || i + 1 >= args.size()) {
                            return new RespError("ERR syntax error");
                        }
                        ttlMillis = parsePositiveSecondsToMillis(args.get(i + 1));
                        hasTtlOption = true;
                        i += 2;
                    }
                    case "px" -> {
                        if (hasTtlOption || i + 1 >= args.size()) {
                            return new RespError("ERR syntax error");
                        }
                        ttlMillis = parsePositiveMillis(args.get(i + 1));
                        hasTtlOption = true;
                        i += 2;
                    }
                    case "exat" -> {
                        if (hasTtlOption || i + 1 >= args.size()) {
                            return new RespError("ERR syntax error");
                        }
                        long targetMs = parsePositiveSecondsToMillis(args.get(i + 1));
                        ttlMillis = Math.min(targetMs - System.currentTimeMillis(), Long.MAX_VALUE);
                        if (ttlMillis == StorageEngine.NO_TTL || ttlMillis == AtomicStringOps.KEEP_TTL) {
                            ttlMillis = 0L;
                        }
                        hasTtlOption = true;
                        i += 2;
                    }
                    case "pxat" -> {
                        if (hasTtlOption || i + 1 >= args.size()) {
                            return new RespError("ERR syntax error");
                        }
                        long targetMs = parsePositiveMillis(args.get(i + 1));
                        ttlMillis = targetMs - System.currentTimeMillis();
                        if (ttlMillis == StorageEngine.NO_TTL || ttlMillis == AtomicStringOps.KEEP_TTL) {
                            ttlMillis = 0L;
                        }
                        hasTtlOption = true;
                        i += 2;
                    }
                    default -> {
                        if (hasTtlOption && i == args.size() - 1) {
                            return RespError.wrongArity(name());
                        }
                        return new RespError("ERR syntax error");
                    }
                }
            }
        } catch (InvalidExpireTimeException e) {
            return new RespError("ERR invalid expire time in 'set' command");
        } catch (TtlParseException e) {
            return new RespError("ERR value is not an integer or out of range");
        }

        byte[] encoded = TypedValueCodec.encodeString(rawValue);
        if (condition == AtomicStringOps.SetCondition.ALWAYS
                && !returnPrevious
                && ttlMillis != AtomicStringOps.KEEP_TTL) {
            if (ttlMillis != StorageEngine.NO_TTL && ttlMillis <= 0L) {
                storage.delete(key);
            } else {
                storage.putOwned(key, encoded, ttlMillis);
            }
            return new RespSimpleString("OK");
        }

        if (storage instanceof AtomicStringOps atomic) {
            try {
                AtomicStringOps.SetResult res = atomic.setConditional(
                        key, encoded, ttlMillis, condition, returnPrevious);
                if (returnPrevious) {
                    return res.previousValue() == null
                            ? RespNull.BULK_STRING
                            : new RespBulkString(TypedValueCodec.decodeString(res.previousValue()));
                }
                return res.applied() ? new RespSimpleString("OK") : RespNull.BULK_STRING;
            } catch (AtomicStringOps.WrongValueTypeException e) {
                return TypeSupport.wrongType();
            }
        }

        // 非原子存储回退（仅单测 mock 引擎）
        byte[] old = storage.get(key);
        if (returnPrevious && old != null && TypedValueCodec.typeOf(old) != ValueType.STRING) {
            return TypeSupport.wrongType();
        }
        if ((condition == AtomicStringOps.SetCondition.IF_ABSENT && old != null)
                || (condition == AtomicStringOps.SetCondition.IF_PRESENT && old == null)) {
            if (returnPrevious) {
                return old == null ? RespNull.BULK_STRING
                        : new RespBulkString(TypedValueCodec.decodeString(old));
            }
            return RespNull.BULK_STRING;
        }
        long effectiveTtl = ttlMillis == AtomicStringOps.KEEP_TTL ? StorageEngine.NO_TTL : ttlMillis;
        if (effectiveTtl != StorageEngine.NO_TTL && effectiveTtl <= 0L) {
            storage.delete(key);
        } else {
            storage.putOwned(key, encoded, effectiveTtl);
        }
        if (returnPrevious) {
            return old == null ? RespNull.BULK_STRING
                    : new RespBulkString(TypedValueCodec.decodeString(old));
        }
        return new RespSimpleString("OK");
    }

    private static long parsePositiveSecondsToMillis(byte[] bytes) {
        try {
            long seconds = Long.parseLong(new String(bytes, StandardCharsets.UTF_8).trim());
            if (seconds <= 0L) {
                throw new InvalidExpireTimeException();
            }
            return Math.multiplyExact(seconds, 1000L);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new TtlParseException();
        }
    }

    private static long parsePositiveMillis(byte[] bytes) {
        try {
            long millis = Long.parseLong(new String(bytes, StandardCharsets.UTF_8).trim());
            if (millis <= 0L) {
                throw new InvalidExpireTimeException();
            }
            return millis;
        } catch (NumberFormatException e) {
            throw new TtlParseException();
        }
    }

    private static final class TtlParseException extends RuntimeException {
    }

    private static final class InvalidExpireTimeException extends RuntimeException {
    }
}
