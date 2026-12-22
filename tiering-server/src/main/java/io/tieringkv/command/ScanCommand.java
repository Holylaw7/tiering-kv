package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.util.GlobMatcher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * SCAN cursor [MATCH pattern] [COUNT n]（ADR-0272 + ADR-0404 B2-P1-6）：
 * 无全库快照流式游标遍历，仅缓存上次扫描键字节 + 所属用户，
 * 使用无符号字典序（{@link Arrays#compareUnsigned}）对齐 {@link StorageIterator}，
 * 并联动线性时间 {@link GlobMatcher} 与 {@link AclPolicy#allowsKey} 过滤无权键。
 */
public final class ScanCommand implements Command {

    private final AclPolicy aclPolicy;
    private final ScanCursorTable cursors = new ScanCursorTable();

    public ScanCommand() {
        this(null);
    }

    public ScanCommand(AclPolicy aclPolicy) {
        this.aclPolicy = aclPolicy;
    }

    @Override
    public String name() {
        return "scan";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.isEmpty()) {
            return RespError.wrongArity(name());
        }
        final long cursor;
        try {
            cursor = CommandUtil.parseLong(args.get(0));
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        }
        if (cursor < 0L) {
            return new RespError(CommandUtil.NOT_INTEGER);
        }
        final ScanCursorTable.ScanOptions options;
        try {
            options = ScanCursorTable.parseOptions(args, 1);
        } catch (IllegalArgumentException e) {
            return new RespError(e.getMessage());
        }

        long now = System.currentTimeMillis();
        ConnectionContext ctx = ConnectionContext.current();
        String owner = ctx == null ? null : ctx.authenticatedUser();
        byte[] lastKey = null;
        if (cursor > 0L) {
            ScanCursorTable.CursorState state = cursors.take(cursor, owner, now);
            if (state == null) {
                return new RespArray(List.of(
                        new RespBulkString(CommandUtil.bytes(0)),
                        new RespArray(List.of())));
            }
            lastKey = state.lastKey();
        }

        List<RespValue> keys = new ArrayList<>();
        byte[] lastScanned = null;
        int scanned = 0;
        boolean hasMore = false;
        try (StorageIterator iterator = storage.iterator()) {
            while (iterator.hasNext()) {
                byte[] key = iterator.next().key();
                if (lastKey != null && Arrays.compareUnsigned(key, lastKey) <= 0) {
                    continue;
                }
                if (scanned >= options.count()) {
                    hasMore = true;
                    break;
                }
                scanned++;
                lastScanned = key;
                if ((options.match() == null || options.match().matches(key))
                        && (aclPolicy == null || aclPolicy.allowsKey(owner, key))) {
                    keys.add(new RespBulkString(key));
                }
            }
        }

        long next = 0L;
        if (hasMore && lastScanned != null) {
            next = cursors.save(cursor, lastScanned, owner, now);
        }
        return new RespArray(List.of(
                new RespBulkString(CommandUtil.bytes(next)),
                new RespArray(keys)));
    }

    static boolean globMatches(String pattern, byte[] key) {
        return GlobMatcher.matches(pattern, key);
    }
}
