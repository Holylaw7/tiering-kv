package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.ByteArrayKey;
import io.tieringkv.storage.types.SetCodec;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import io.tieringkv.protocol.RespSet;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.session.ConnectionContext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/** Set 命令族（ADR-0279）。 */
public final class SetFamilyCommand implements Command {

    private static final ScanCursorTable SSCAN_CURSORS = new ScanCursorTable();

    private final String name;
    private final Random random = new Random();

    public SetFamilyCommand(String name) {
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
            case "sadd" -> sadd(args, storage);
            case "srem" -> srem(args, storage);
            case "sismember" -> sismember(args, storage);
            case "scard" -> scard(args, storage);
            case "smembers" -> smembers(args, storage);
            case "spop" -> spop(args, storage);
            case "srandmember" -> srandmember(args, storage);
            case "sinter" -> setOp(args, storage, "sinter");
            case "sunion" -> setOp(args, storage, "sunion");
            case "sdiff" -> setOp(args, storage, "sdiff");
            case "sinterstore" -> setOpStore(args, storage,
                    "sinter");
            case "sunionstore" -> setOpStore(args, storage,
                    "sunion");
            case "sdiffstore" -> setOpStore(args, storage,
                    "sdiff");
            case "sscan" -> sscan(args, storage);
            default -> RespError.unknownCommand(name);
        };
    }

    private RespValue sscan(List<byte[]> args, StorageEngine storage) {
        if (args.size() < 2) {
            return RespError.wrongArity(name);
        }
        final long cursor;
        try {
            cursor = CommandUtil.parseLong(args.get(1));
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        }
        if (cursor < 0L) {
            return new RespError(CommandUtil.NOT_INTEGER);
        }
        final ScanCursorTable.ScanOptions options;
        try {
            options = ScanCursorTable.parseOptions(args, 2);
        } catch (IllegalArgumentException e) {
            return new RespError(e.getMessage());
        }
        try {
            Set<ByteArrayKey> members = decode(storage.get(args.get(0)));
            if (members.isEmpty()) {
                return new RespArray(List.of(
                        new RespBulkString(CommandUtil.bytes(0)),
                        new RespArray(List.of())));
            }
            long now = System.currentTimeMillis();
            ConnectionContext ctx = ConnectionContext.current();
            String owner = ctx == null ? null : ctx.authenticatedUser();
            byte[] lastKey = null;
            if (cursor > 0L) {
                ScanCursorTable.CursorState state = SSCAN_CURSORS.take(cursor, owner, now);
                if (state == null) {
                    return new RespArray(List.of(
                            new RespBulkString(CommandUtil.bytes(0)),
                            new RespArray(List.of())));
                }
                lastKey = state.lastKey();
            }
            List<ByteArrayKey> sorted = new ArrayList<>(members);
            sorted.sort((a, b) -> Arrays.compareUnsigned(a.data(), b.data()));
            int start = 0;
            if (lastKey != null) {
                while (start < sorted.size()
                        && Arrays.compareUnsigned(sorted.get(start).data(), lastKey) <= 0) {
                    start++;
                }
            }
            int end = Math.min(sorted.size(), start + options.count());
            List<RespValue> out = new ArrayList<>();
            for (int i = start; i < end; i++) {
                byte[] memberBytes = sorted.get(i).data();
                if (options.match() == null || options.match().matches(memberBytes)) {
                    out.add(new RespBulkString(memberBytes));
                }
            }
            long next = 0L;
            if (end < sorted.size()) {
                next = SSCAN_CURSORS.save(cursor, sorted.get(end - 1).data(), owner, now);
            }
            return new RespArray(List.of(
                    new RespBulkString(CommandUtil.bytes(next)),
                    new RespArray(out)));
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue sadd(List<byte[]> args,
                           StorageEngine storage) {
        if (args.size() < 2) {
            return RespError.wrongArity(name);
        }
        try {
            byte[] key = args.get(0);
            long[] addedHolder = {0L};
            TypeSupport.update(storage, key,
                    current -> {
                        Set<ByteArrayKey> members = decode(current);
                        long added = 0L;
                        for (int i = 1; i < args.size(); i++) {
                            if (members.add(new ByteArrayKey(args.get(i)))) {
                                added++;
                            }
                        }
                        addedHolder[0] = added;
                        return TypedValueCodec.encode(
                                ValueType.SET,
                                SetCodec.encode(members));
                    });
            return new RespInteger(addedHolder[0]);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue srem(List<byte[]> args,
                           StorageEngine storage) {
        if (args.size() < 2) {
            return RespError.wrongArity(name);
        }
        try {
            byte[] key = args.get(0);
            long[] removedHolder = {0L};
            TypeSupport.update(storage, key, current -> {
                if (current == null) {
                    removedHolder[0] = 0L;
                    return null;
                }
                Set<ByteArrayKey> members = decode(current);
                long removed = 0L;
                for (int i = 1; i < args.size(); i++) {
                    if (members.remove(new ByteArrayKey(args.get(i)))) {
                        removed++;
                    }
                }
                removedHolder[0] = removed;
                return members.isEmpty() ? null
                        : TypedValueCodec.encode(ValueType.SET,
                        SetCodec.encode(members));
            });
            return new RespInteger(removedHolder[0]);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue sismember(List<byte[]> args,
                                StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name);
        }
        try {
            return new RespInteger(decode(storage.get(args.get(0)))
                    .contains(new ByteArrayKey(args.get(1)))
                    ? 1 : 0);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue scard(List<byte[]> args,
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

    private RespValue smembers(List<byte[]> args,
                               StorageEngine storage) {
        if (args.size() != 1) {
            return RespError.wrongArity(name);
        }
        try {
            Set<ByteArrayKey> members =
                    decode(storage.get(args.get(0)));
            ConnectionContext context =
                    ConnectionContext.current();
            if (context != null
                    && context.version() == RespVersion.RESP3) {
                List<RespValue> values = new ArrayList<>();
                for (ByteArrayKey member : members) {
                    values.add(new RespBulkString(member.data()));
                }
                return new RespSet(values);
            }
            return toArray(members);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue spop(List<byte[]> args,
                           StorageEngine storage) {
        if (args.size() < 1 || args.size() > 2) {
            return RespError.wrongArity(name);
        }
        try {
            long requested = args.size() == 2
                    ? CommandUtil.parseLong(args.get(1))
                    : 1L;
            if (requested < 0L) {
                return new RespError(
                        "ERR value is out of range, must be "
                                + "positive");
            }
            byte[] key = args.get(0);
            List<ByteArrayKey> removed = new ArrayList<>();
            TypeSupport.update(storage, key, current -> {
                if (current == null) {
                    return null;
                }
                Set<ByteArrayKey> members = decode(current);
                if (requested == 0L || members.isEmpty()) {
                    return current;
                }
                int toPop = (int) Math.min(requested, members.size());
                List<ByteArrayKey> ordered = new ArrayList<>(members);
                for (int i = 0; i < toPop; i++) {
                    ByteArrayKey chosen = ordered.remove(random.nextInt(ordered.size()));
                    removed.add(chosen);
                    members.remove(chosen);
                }
                return members.isEmpty() ? null
                        : TypedValueCodec.encode(ValueType.SET,
                        SetCodec.encode(members));
            });
            if (args.size() == 1) {
                return removed.isEmpty() ? RespNull.BULK_STRING
                        : new RespBulkString(
                        removed.get(0).data());
            }
            Set<ByteArrayKey> removedSet =
                    new LinkedHashSet<>(removed);
            ConnectionContext context =
                    ConnectionContext.current();
            if (context != null
                    && context.version() == RespVersion.RESP3) {
                return toSet(removedSet);
            }
            return toArray(removedSet);
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue srandmember(List<byte[]> args,
                                  StorageEngine storage) {
        if (args.size() < 1 || args.size() > 2) {
            return RespError.wrongArity(name);
        }
        try {
            Set<ByteArrayKey> members =
                    decode(storage.get(args.get(0)));
            List<ByteArrayKey> ordered = new ArrayList<>(members);
            if (args.size() == 1) {
                return ordered.isEmpty() ? RespNull.BULK_STRING
                        : new RespBulkString(ordered.get(
                        random.nextInt(ordered.size())).data());
            }
            long count = CommandUtil.parseLong(args.get(1));
            long maxRandom = CommandLimits.maxRandomCount();
            if (count == Long.MIN_VALUE || Math.abs(count) > maxRandom) {
                return new RespError("ERR value is out of range");
            }
            if (ordered.isEmpty() || count == 0L) {
                return new RespArray(List.of());
            }
            List<ByteArrayKey> result = new ArrayList<>();
            if (count >= 0) {
                // 正值：抽后移除，保证结果去重（Redis 语义）
                List<ByteArrayKey> pool = new ArrayList<>(ordered);
                for (long i = 0; i < count && !pool.isEmpty(); i++) {
                    result.add(pool.remove(random.nextInt(
                            pool.size())));
                }
            } else {
                // 负值：允许重复元素
                for (long i = 0; i < -count; i++) {
                    result.add(ordered.get(random.nextInt(
                            ordered.size())));
                }
            }
            return toArray(result);
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue setOp(List<byte[]> args,
                            StorageEngine storage, String op) {
        if (args.isEmpty()) {
            return RespError.wrongArity(name);
        }
        try {
            Set<ByteArrayKey> result = computeOp(args, storage, op);
            ConnectionContext context =
                    ConnectionContext.current();
            if (context != null
                    && context.version() == RespVersion.RESP3) {
                return toSet(result);
            }
            return toArray(result);
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private RespValue setOpStore(List<byte[]> args,
                                 StorageEngine storage,
                                 String op) {
        if (args.size() < 3) {
            return RespError.wrongArity(name);
        }
        try {
            byte[] dest = args.get(0);
            List<byte[]> sources = args.subList(1, args.size());
            Set<ByteArrayKey> result = computeOp(sources,
                    storage, op);
            if (result.isEmpty()) {
                storage.delete(dest);
            } else {
                storage.put(dest, TypedValueCodec.encode(
                        ValueType.SET, SetCodec.encode(result)));
            }
            return new RespInteger(result.size());
        } catch (TypeSupport.WrongTypeException e) {
            return TypeSupport.wrongType();
        }
    }

    private Set<ByteArrayKey> computeOp(
            List<byte[]> args, StorageEngine storage, String op) {
        List<Set<ByteArrayKey>> sets = new ArrayList<>();
        for (byte[] key : args) {
            sets.add(decode(storage.get(key)));
        }
        return switch (op) {
            case "sinter" -> {
                Set<ByteArrayKey> result =
                        new LinkedHashSet<>(sets.get(0));
                for (int i = 1; i < sets.size(); i++) {
                    result.retainAll(sets.get(i));
                }
                yield result;
            }
            case "sunion" -> {
                Set<ByteArrayKey> result =
                        new LinkedHashSet<>();
                for (Set<ByteArrayKey> set : sets) {
                    result.addAll(set);
                }
                yield result;
            }
            case "sdiff" -> {
                Set<ByteArrayKey> result =
                        new LinkedHashSet<>(sets.get(0));
                for (int i = 1; i < sets.size(); i++) {
                    result.removeAll(sets.get(i));
                }
                yield result;
            }
            default -> throw new AssertionError(op);
        };
    }

    static Set<ByteArrayKey> decode(byte[] value) {
        if (value == null) {
            return new LinkedHashSet<>();
        }
        if (TypedValueCodec.typeOf(value) != ValueType.SET) {
            throw TypeSupport.wrongTypeException();
        }
        return SetCodec.decode(TypedValueCodec.payload(value));
    }

    private static RespArray toArray(Set<ByteArrayKey> members) {
        List<RespValue> values = new ArrayList<>();
        for (ByteArrayKey member : members) {
            values.add(new RespBulkString(member.data()));
        }
        return new RespArray(values);
    }

    /** 保留重复元素的数组输出（SRANDMEMBER 负值语义）。 */
    private static RespArray toArray(List<ByteArrayKey> members) {
        List<RespValue> values = new ArrayList<>();
        for (ByteArrayKey member : members) {
            values.add(new RespBulkString(member.data()));
        }
        return new RespArray(values);
    }

    private static RespSet toSet(Set<ByteArrayKey> members) {
        List<RespValue> values = new ArrayList<>();
        for (ByteArrayKey member : members) {
            values.add(new RespBulkString(member.data()));
        }
        return new RespSet(values);
    }
}
