package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.ExpirationMath;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.ListCodec;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import io.tieringkv.operations.BlockingListNotifier;
import io.tieringkv.session.ConnectionContext;

import java.util.ArrayList;
import java.util.List;

/** List 命令族（ADR-0278）。 */
public final class ListCommand implements Command {

    private final String name;

    public ListCommand(String name) {
        this.name = name;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        return switch (name) {
            case "lpush" -> push(args, storage, true);
            case "rpush" -> push(args, storage, false);
            case "lpop" -> pop(args, storage, true);
            case "rpop" -> pop(args, storage, false);
            case "llen" -> len(args, storage);
            case "lrange" -> range(args, storage);
            case "lindex" -> index(args, storage);
            case "lset" -> lset(args, storage);
            case "lrem" -> lrem(args, storage);
            case "ltrim" -> ltrim(args, storage);
            case "linsert" -> linsert(args, storage);
            case "lmove" -> lmove(args, storage);
            case "rpoplpush" -> rpoplpush(args, storage);
            case "blpop" -> blockingPop(args, storage, true);
            case "brpop" -> blockingPop(args, storage, false);
            default -> RespError.unknownCommand(name);
        };
    }

    record BlockingPopSpec(List<byte[]> keys, long timeoutMillis, boolean left, RespError error) { }

    static BlockingPopSpec parseBlockingSpec(String commandName, List<byte[]> args) {
        if (args.size() < 2) {
            return new BlockingPopSpec(List.of(), 0, true, RespError.wrongArity(commandName));
        }
        try {
            long timeout = Math.multiplyExact(
                    CommandUtil.parseLong(args.get(args.size() - 1)), 1000L);
            if (timeout < 0) {
                return new BlockingPopSpec(List.of(), 0, true,
                        new RespError("ERR timeout is negative"));
            }
            List<byte[]> keys = args.subList(0, args.size() - 1);
            boolean left = "blpop".equals(commandName);
            return new BlockingPopSpec(keys, timeout, left, null);
        } catch (NumberFormatException | ArithmeticException e) {
            return new BlockingPopSpec(List.of(), 0, true, new RespError(CommandUtil.NOT_INTEGER));
        }
    }

    RespValue tryBlockingPopNow(BlockingPopSpec spec, StorageEngine storage) {
        try {
            for (byte[] key : spec.keys()) {
                RespValue popped = popSingle(storage, key, spec.left());
                if (popped != RespNull.BULK_STRING) {
                    return new RespArray(List.of(
                            new RespBulkString(key), popped));
                }
            }
            return null;
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue blockingPop(List<byte[]> args,
                                  StorageEngine storage,
                                  boolean left) {
        BlockingPopSpec spec = parseBlockingSpec(name, args);
        if (spec.error() != null) {
            return spec.error();
        }
        ConnectionContext ctx = ConnectionContext.current();
        if (ctx != null && ctx.isClosed()) {
            return RespNull.ARRAY;
        }
        RespValue immediate = tryBlockingPopNow(spec, storage);
        if (immediate != null) {
            return immediate;
        }
        // Redis 语义 + v7.3.3 M2-P0-06：MULTI/EXEC 事务内禁止阻塞，列表为空时立即返回 nil，防止分片 worker 死锁
        if (ctx != null && ctx.isExecutingTransaction()) {
            return RespNull.ARRAY;
        }
        long deadline = spec.timeoutMillis() == 0
                ? Long.MAX_VALUE
                : ExpirationMath.saturatingDeadline(System.currentTimeMillis(), spec.timeoutMillis());
        while (System.currentTimeMillis() < deadline) {
            if (ctx != null && ctx.isClosed()) {
                return RespNull.ARRAY;
            }
            long remaining = deadline == Long.MAX_VALUE
                    ? 50 : ExpirationMath.remainingMillis(deadline, System.currentTimeMillis());
            if (remaining <= 0) {
                break;
            }
            boolean ok = BlockingListNotifier.awaitAnyPush(
                    spec.keys(),
                    Math.min(remaining, 50),
                    ctx == null ? null : ctx::isClosed,
                    ctx == null ? null : ctx::registerDisconnectHook);
            if (!ok || (ctx != null && ctx.isClosed())) {
                return RespNull.ARRAY;
            }
            RespValue popped = tryBlockingPopNow(spec, storage);
            if (popped != null) {
                return popped;
            }
        }
        return RespNull.ARRAY;
    }

    private RespValue linsert(List<byte[]> args,
                              StorageEngine storage) {
        if (args.size() != 4) {
            return RespError.wrongArity(name);
        }
        try {
            if (storage.get(args.get(0)) == null) {
                return new RespInteger(0);
            }
            String where = CommandUtil.text(args.get(1))
                    .toLowerCase(java.util.Locale.ROOT);
            if (!"before".equals(where) && !"after".equals(where)) {
                return new RespError("ERR syntax error");
            }
            byte[] key = args.get(0);
            byte[] pivot = args.get(2);
            byte[] value = args.get(3);
            byte[] result = TypeSupport.update(storage, key,
                    current -> {
                        List<byte[]> elements = decode(current);
                        int index = -1;
                        for (int i = 0; i < elements.size(); i++) {
                            if (java.util.Arrays.equals(
                                    elements.get(i), pivot)) {
                                index = i;
                                break;
                            }
                        }
                        if (index == -1) {
                            throw new PivotNotFoundException();
                        }
                        elements.add("after".equals(where)
                                ? index + 1 : index, value);
                        return TypedValueCodec.encode(
                                ValueType.LIST,
                                ListCodec.encode(elements));
                    });
            BlockingListNotifier.notifyPush(key);
            return new RespInteger(decode(result).size());
        } catch (PivotNotFoundException e) {
            return new RespInteger(-1);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue lmove(List<byte[]> args,
                            StorageEngine storage) {
        if (args.size() != 4) {
            return RespError.wrongArity(name);
        }
        try {
            String fromSide = CommandUtil.text(args.get(2))
                    .toLowerCase(java.util.Locale.ROOT);
            String toSide = CommandUtil.text(args.get(3))
                    .toLowerCase(java.util.Locale.ROOT);
            if (!"left".equals(fromSide)
                    && !"right".equals(fromSide)
                    || !"left".equals(toSide)
                    && !"right".equals(toSide)) {
                return new RespError("ERR syntax error");
            }
            return moveElement(storage, args.get(0), args.get(1),
                    "left".equals(fromSide), "left".equals(toSide));
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue rpoplpush(List<byte[]> args,
                                StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name);
        }
        try {
            return moveElement(storage, args.get(0), args.get(1), false, true);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue moveElement(StorageEngine storage,
                                  byte[] srcKey,
                                  byte[] dstKey,
                                  boolean fromLeft,
                                  boolean toLeft) {
        byte[] srcRaw = storage.get(srcKey);
        if (srcRaw == null) {
            return RespNull.BULK_STRING;
        }
        if (TypedValueCodec.typeOf(srcRaw) != ValueType.LIST) {
            return TypeSupport.wrongType();
        }
        byte[] dstRaw = storage.get(dstKey);
        if (dstRaw != null && TypedValueCodec.typeOf(dstRaw) != ValueType.LIST) {
            return TypeSupport.wrongType();
        }
        RespValue popped = popSingle(storage, srcKey, fromLeft);
        if (popped == RespNull.BULK_STRING) {
            return RespNull.BULK_STRING;
        }
        byte[] value = ((RespBulkString) popped).bytes();
        try {
            pushSingle(storage, dstKey, value, toLeft);
        } catch (RuntimeException e) {
            try {
                pushSingle(storage, srcKey, value, fromLeft);
            } catch (RuntimeException ignored) {
                // 尽力回补源列表（覆盖 WrongType / CollectionLimitExceeded / 存储写失败等全部路径）
            }
            throw e;
        }
        return new RespBulkString(value);
    }

    private RespValue popSingle(StorageEngine storage,
                                byte[] key, boolean left) {
        List<byte[]> popped = new ArrayList<>();
        TypeSupport.update(storage, key, current -> {
            List<byte[]> elements = decode(current);
            if (elements.isEmpty()) {
                return null;
            }
            popped.add(elements.remove(left
                    ? 0 : elements.size() - 1));
            return elements.isEmpty() ? null
                    : TypedValueCodec.encode(ValueType.LIST,
                    ListCodec.encode(elements));
        });
        return popped.isEmpty() ? RespNull.BULK_STRING
                : new RespBulkString(popped.get(0));
    }

    private void pushSingle(StorageEngine storage, byte[] key,
                            byte[] value, boolean left) {
        TypeSupport.update(storage, key, current -> {
            List<byte[]> elements = decode(current);
            if (left) {
                elements.add(0, value);
            } else {
                elements.add(value);
            }
            return TypedValueCodec.encode(ValueType.LIST,
                    ListCodec.encode(elements));
        });
        BlockingListNotifier.notifyPush(key);
    }

    private static final class PivotNotFoundException
            extends RuntimeException {
    }

    private RespValue push(List<byte[]> args,
                           StorageEngine storage, boolean left) {
        if (args.size() < 2) {
            return RespError.wrongArity(name);
        }
        try {
            byte[] key = args.get(0);
            byte[] result = TypeSupport.update(storage, key,
                    current -> {
                        List<byte[]> elements = decode(current);
                        for (int i = 1; i < args.size(); i++) {
                            if (left) {
                                elements.add(0, args.get(i));
                            } else {
                                elements.add(args.get(i));
                            }
                        }
                        return TypedValueCodec.encode(
                                ValueType.LIST,
                                ListCodec.encode(elements));
                    });
            BlockingListNotifier.notifyPush(key);
            return new RespInteger(decode(result).size());
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue pop(List<byte[]> args,
                          StorageEngine storage, boolean left) {
        if (args.size() < 1 || args.size() > 2) {
            return RespError.wrongArity(name);
        }
        try {
            final long requestedCount;
            final boolean multi;
            if (args.size() == 2) {
                requestedCount = CommandUtil.parseLong(args.get(1));
                if (requestedCount < 0L) {
                    return new RespError(
                            "ERR value is out of range, must "
                            + "be positive");
                }
                multi = true;
            } else {
                requestedCount = 1L;
                multi = false;
            }
            byte[] key = args.get(0);
            List<byte[]> popped = new ArrayList<>();
            TypeSupport.update(storage, key,
                    current -> {
                        List<byte[]> elements = decode(current);
                        if (!multi) {
                            if (elements.isEmpty()) {
                                return null;
                            }
                            popped.add(elements.remove(left
                                    ? 0 : elements.size() - 1));
                        } else {
                            int remove = (int) Math.min(requestedCount,
                                    (long) elements.size());
                            for (int i = 0; i < remove; i++) {
                                popped.add(elements.remove(left
                                        ? 0
                                        : elements.size() - 1));
                            }
                        }
                        return elements.isEmpty() ? null
                                : TypedValueCodec.encode(
                                ValueType.LIST,
                                ListCodec.encode(elements));
                    });
            if (!multi) {
                if (popped.isEmpty()) {
                    return RespNull.BULK_STRING;
                }
                return new RespBulkString(popped.get(0));
            }
            return new RespArray(popped.stream()
                    .map(RespBulkString::new)
                    .map(RespValue.class::cast)
                    .toList());
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        }
    }

    private RespValue len(List<byte[]> args,
                          StorageEngine storage) {
        if (args.size() != 1) {
            return RespError.wrongArity(name);
        }
        try {
            return new RespInteger(decode(storage.get(args.get(0)))
                    .size());
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue range(List<byte[]> args,
                            StorageEngine storage) {
        if (args.size() != 3) {
            return RespError.wrongArity(name);
        }
        try {
            List<byte[]> elements =
                    decode(storage.get(args.get(0)));
            long start = CommandUtil.parseLong(args.get(1));
            long end = CommandUtil.parseLong(args.get(2));
            int size = elements.size();
            long from = start < 0 ? size + start : start;
            long to = end < 0 ? size + end : end;
            from = Math.max(0, from);
            to = Math.min(size - 1L, to);
            List<RespValue> values = new ArrayList<>();
            if (from <= to && from < size) {
                for (long i = from; i <= to; i++) {
                    values.add(new RespBulkString(
                            elements.get((int) i)));
                }
            }
            return new RespArray(values);
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue index(List<byte[]> args,
                            StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name);
        }
        try {
            List<byte[]> elements =
                    decode(storage.get(args.get(0)));
            long index = CommandUtil.parseLong(args.get(1));
            long actual = index < 0
                    ? elements.size() + index : index;
            if (actual < 0 || actual >= elements.size()) {
                return RespNull.BULK_STRING;
            }
            return new RespBulkString(
                    elements.get((int) actual));
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue lset(List<byte[]> args,
                           StorageEngine storage) {
        if (args.size() != 3) {
            return RespError.wrongArity(name);
        }
        try {
            byte[] key = args.get(0);
            long index = CommandUtil.parseLong(args.get(1));
            byte[] result = TypeSupport.update(storage, key,
                    current -> {
                        List<byte[]> elements = decode(current);
                        long actual = index < 0
                                ? elements.size() + index : index;
                        if (actual < 0
                                || actual >= elements.size()) {
                            throw new IndexOutOfBoundsException();
                        }
                        elements.set((int) actual, args.get(2));
                        return TypedValueCodec.encode(
                                ValueType.LIST,
                                ListCodec.encode(elements));
                    });
            return new RespSimpleString("OK");
        } catch (IndexOutOfBoundsException e) {
            return new RespError(
                    "ERR index out of range");
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue lrem(List<byte[]> args,
                           StorageEngine storage) {
        if (args.size() != 3) {
            return RespError.wrongArity(name);
        }
        try {
            byte[] key = args.get(0);
            long count = CommandUtil.parseLong(args.get(1));
            byte[] target = args.get(2);
            int before = decode(storage.get(key)).size();
            byte[] result = TypeSupport.update(storage, key,
                    current -> {
                        List<byte[]> elements = decode(current);
                        int removed = 0;
                        if (count >= 0) {
                            long limit = count == 0
                                    ? elements.size() : count;
                            for (int i = 0; i < elements.size()
                                    && removed < limit; ) {
                                if (java.util.Arrays.equals(
                                        elements.get(i), target)) {
                                    elements.remove(i);
                                    removed++;
                                } else {
                                    i++;
                                }
                            }
                        } else {
                            long limit = count == Long.MIN_VALUE ? Long.MAX_VALUE : -count;
                            for (int i = elements.size() - 1;
                                 i >= 0 && removed < limit; i--) {
                                if (java.util.Arrays.equals(
                                        elements.get(i), target)) {
                                    elements.remove(i);
                                    removed++;
                                }
                            }
                        }
                        return elements.isEmpty() ? null
                                : TypedValueCodec.encode(
                                ValueType.LIST,
                                ListCodec.encode(elements));
                    });
            List<byte[]> after = result == null
                    ? List.of() : decode(result);
            return new RespInteger(before - after.size());
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue ltrim(List<byte[]> args,
                            StorageEngine storage) {
        if (args.size() != 3) {
            return RespError.wrongArity(name);
        }
        try {
            byte[] key = args.get(0);
            long start = CommandUtil.parseLong(args.get(1));
            long end = CommandUtil.parseLong(args.get(2));
            TypeSupport.update(storage, key, current -> {
                List<byte[]> elements = decode(current);
                int size = elements.size();
                long from = start < 0 ? size + start : start;
                long to = end < 0 ? size + end : end;
                from = Math.max(0, from);
                to = Math.min(size - 1L, to);
                if (from > to || from >= size) {
                    return null;
                }
                List<byte[]> trimmed = new ArrayList<>();
                for (long i = from; i <= to; i++) {
                    trimmed.add(elements.get((int) i));
                }
                return TypedValueCodec.encode(ValueType.LIST,
                        ListCodec.encode(trimmed));
            });
            return new RespSimpleString("OK");
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    static List<byte[]> decode(byte[] value) {
        if (value == null) {
            return new ArrayList<>();
        }
        if (TypedValueCodec.typeOf(value) != ValueType.LIST) {
            throw TypeSupport.wrongTypeException();
        }
        return ListCodec.decode(TypedValueCodec.payload(value));
    }
}
