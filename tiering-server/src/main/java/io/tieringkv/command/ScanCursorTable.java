package io.tieringkv.command;

import io.tieringkv.util.GlobMatcher;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 轻量无快照游标表（ADR-0404 B2-P1-6）：仅保存上次返回的 {@code byte[] lastKey}、
 * 所属用户与创建时间戳（不持有任何全库/全集合快照），总量上限 1024 条（< 64 KiB）。
 * 配合 {@link java.util.Arrays#compareUnsigned(byte[], byte[])} 实现单调收敛、零重复分页。
 */
final class ScanCursorTable {

    static final int DEFAULT_COUNT = 10;
    private static final int MAX_STATES = 1024;
    private static final long STATE_TTL_MILLIS = 60_000L;

    record CursorState(byte[] lastKey, String ownerUser, long createdAtMillis) {
    }

    record ScanOptions(GlobMatcher.Compiled match, int count) {
    }

    private final Map<Long, CursorState> states = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(0L);

    /**
     * 解析 {@code [MATCH pattern] [COUNT count]} 选项（从 {@code startIndex} 开始）；
     * 奇数尾参、未知选项、非正数或非法整数一律抛出 {@link IllegalArgumentException}（含具体 RESP 错误文案）。
     */
    static ScanOptions parseOptions(List<byte[]> args, int startIndex) {
        int remaining = args.size() - startIndex;
        if ((remaining & 1) != 0) {
            throw new IllegalArgumentException("ERR syntax error");
        }
        GlobMatcher.Compiled match = null;
        int count = DEFAULT_COUNT;
        int maxCount = CommandLimits.maxScanCount();
        for (int i = startIndex; i < args.size(); i += 2) {
            String option = CommandUtil.text(args.get(i)).toLowerCase(Locale.ROOT);
            if ("match".equals(option)) {
                match = GlobMatcher.compile(CommandUtil.text(args.get(i + 1)));
            } else if ("count".equals(option)) {
                long parsed;
                try {
                    parsed = CommandUtil.parseLong(args.get(i + 1));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(CommandUtil.NOT_INTEGER);
                }
                if (parsed <= 0L) {
                    throw new IllegalArgumentException("ERR syntax error");
                }
                count = (int) Math.min(maxCount, parsed);
            } else {
                throw new IllegalArgumentException("ERR syntax error");
            }
        }
        return new ScanOptions(match, count);
    }

    /** 取出并校验游标；已过期、不存在或不属于当前用户时返回 {@code null}。 */
    CursorState take(long cursor, String currentUser, long nowMillis) {
        evictExpired(nowMillis);
        CursorState state = states.remove(cursor);
        if (state == null || nowMillis - state.createdAtMillis() > STATE_TTL_MILLIS) {
            return null;
        }
        if (!Objects.equals(state.ownerUser(), currentUser)) {
            return null;
        }
        return state;
    }

    /** 保存本轮最后扫描位置，返回正游标 ID。 */
    long save(long previousCursor, byte[] lastKey, String ownerUser, long nowMillis) {
        evictExpired(nowMillis);
        evictOldestIfFull();
        long id = previousCursor > 0L ? previousCursor : nextId.incrementAndGet();
        if (id <= 0L) {
            id = nextId.incrementAndGet();
        }
        states.put(id, new CursorState(lastKey.clone(), ownerUser, nowMillis));
        return id;
    }

    int size() {
        return states.size();
    }

    void clear() {
        states.clear();
    }

    private void evictExpired(long nowMillis) {
        states.entrySet().removeIf(e -> nowMillis - e.getValue().createdAtMillis() > STATE_TTL_MILLIS);
    }

    private void evictOldestIfFull() {
        while (states.size() >= MAX_STATES) {
            Long oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<Long, CursorState> entry : states.entrySet()) {
                if (entry.getValue().createdAtMillis() < oldestTs) {
                    oldestTs = entry.getValue().createdAtMillis();
                    oldestKey = entry.getKey();
                }
            }
            if (oldestKey == null) {
                break;
            }
            states.remove(oldestKey);
        }
    }
}
