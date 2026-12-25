package io.tieringkv.command;

import io.tieringkv.util.GlobMatcher;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 轻量无快照游标表（ADR-0404 B2-P1-6 + v7.3.3 M2-P1-02）：
 * <ul>
 *   <li>仅保存上次返回的 {@code byte[] lastKey}、所属用户与创建时间戳；</li>
 *   <li>同时受条数上限（{@code MAX_STATES=1024}）与总字节硬预算（默认 1 MiB）双重约束，
 *       采用 FIFO {@link LinkedHashMap} O(1) 淘汰最旧游标，杜绝大字段/大成员游标克隆导致堆内存放大；</li>
 *   <li>配合 {@link java.util.Arrays#compareUnsigned(byte[], byte[])} 实现单调收敛、零重复分页。</li>
 * </ul>
 */
final class ScanCursorTable {

    static final int DEFAULT_COUNT = 10;
    static final String SYSPROP_MAX_TOTAL_BYTES = "tieringkv.scan.max-cursor-table-bytes";
    static final String ENV_MAX_TOTAL_BYTES = "TIERING_SCAN_MAX_CURSOR_TABLE_BYTES";
    static final long DEFAULT_MAX_TOTAL_BYTES = 1024L * 1024L;
    private static final int MAX_STATES = 1024;
    private static final long STATE_TTL_MILLIS = 60_000L;

    record CursorState(byte[] lastKey, String ownerUser, long createdAtMillis) {
    }

    record ScanOptions(GlobMatcher.Compiled match, int count) {
    }

    private final long maxTotalBytes;
    private final LinkedHashMap<Long, CursorState> states = new LinkedHashMap<>();
    private final AtomicLong nextId = new AtomicLong(0L);
    private long totalBytes;

    ScanCursorTable() {
        this(resolveMaxTotalBytes());
    }

    ScanCursorTable(long maxTotalBytes) {
        this.maxTotalBytes = Math.max(4096L, maxTotalBytes);
    }

    private static long resolveMaxTotalBytes() {
        String raw = System.getProperty(SYSPROP_MAX_TOTAL_BYTES);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENV_MAX_TOTAL_BYTES);
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= 4096L) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认
            }
        }
        return DEFAULT_MAX_TOTAL_BYTES;
    }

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
                    count = DEFAULT_COUNT;
                } else {
                    count = (int) Math.min(maxCount, parsed);
                }
            } else {
                throw new IllegalArgumentException("ERR syntax error");
            }
        }
        return new ScanOptions(match, count);
    }

    /** 取出并校验游标；已过期、不存在或不属于当前用户时返回 {@code null}。 */
    synchronized CursorState take(long cursor, String currentUser, long nowMillis) {
        evictExpiredLocked(nowMillis);
        CursorState state = states.remove(cursor);
        if (state == null) {
            return null;
        }
        totalBytes = Math.max(0L, totalBytes - state.lastKey().length);
        if (nowMillis - state.createdAtMillis() > STATE_TTL_MILLIS) {
            return null;
        }
        if (!Objects.equals(state.ownerUser(), currentUser)) {
            return null;
        }
        return state;
    }

    /** 保存本轮最后扫描位置，返回正游标 ID；若单键超过表总字节预算则拒绝保留并返回 0。 */
    synchronized long save(long previousCursor, byte[] lastKey, String ownerUser, long nowMillis) {
        evictExpiredLocked(nowMillis);
        long keyBytes = lastKey.length;
        if (keyBytes > maxTotalBytes) {
            return 0L;
        }
        long id = previousCursor > 0L ? previousCursor : nextId.incrementAndGet();
        if (id <= 0L) {
            id = nextId.incrementAndGet();
        }
        CursorState replaced = states.remove(id);
        if (replaced != null) {
            totalBytes = Math.max(0L, totalBytes - replaced.lastKey().length);
        }
        evictOldestUntilFitsLocked(keyBytes);
        states.put(id, new CursorState(lastKey.clone(), ownerUser, nowMillis));
        totalBytes += keyBytes;
        return id;
    }

    synchronized int size() {
        return states.size();
    }

    synchronized long totalBytes() {
        return totalBytes;
    }

    synchronized void clear() {
        states.clear();
        totalBytes = 0L;
    }

    private void evictExpiredLocked(long nowMillis) {
        Iterator<Map.Entry<Long, CursorState>> it = states.entrySet().iterator();
        while (it.hasNext()) {
            CursorState state = it.next().getValue();
            if (nowMillis - state.createdAtMillis() > STATE_TTL_MILLIS) {
                totalBytes = Math.max(0L, totalBytes - state.lastKey().length);
                it.remove();
            }
        }
    }

    private void evictOldestUntilFitsLocked(long incomingBytes) {
        Iterator<Map.Entry<Long, CursorState>> it = states.entrySet().iterator();
        while (it.hasNext() && (states.size() >= MAX_STATES || totalBytes + incomingBytes > maxTotalBytes)) {
            CursorState oldest = it.next().getValue();
            totalBytes = Math.max(0L, totalBytes - oldest.lastKey().length);
            it.remove();
        }
    }
}
