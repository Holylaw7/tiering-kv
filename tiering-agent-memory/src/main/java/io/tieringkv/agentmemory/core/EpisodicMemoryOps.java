package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.AppendEventResult;
import io.tieringkv.agentmemory.api.MemoryException;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.SessionEvent;
import io.tieringkv.agentmemory.api.SessionEventsPage;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.store.KvMemoryRepository;
import io.tieringkv.storage.types.ByteArrayKey;
import io.tieringkv.storage.types.CodecBounds;
import io.tieringkv.storage.types.StreamCodec;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 分桶 Episodic 情景记忆实现（IB-5）：
 * <ul>
 *   <li>底层复用既有 {@link ValueType#STREAM} + {@link StreamCodec}（零新 {@code ValueType}，自带 {@link CodecBounds}）；</li>
 *   <li>按定长事件数切桶（默认 256 条/桶、最多保留 16 桶、整桶 TTL），配合 {@code am:v1:epm:...} 桶元信息键实现 O(1) 定位最新桶与游标分页；</li>
 *   <li>响应体严格受 {@code maxSearchResponseBytes}（≤ 32 KiB）保护并显式置 {@code truncated}。</li>
 * </ul>
 */
public final class EpisodicMemoryOps {

    public static final int MAX_AFTER_ID_CHARS = 64;
    private static final byte META_MAGIC_0 = 'A';
    private static final byte META_MAGIC_1 = 'E';
    private static final byte META_VERSION = 1;
    private static final int META_BYTES = 3 + 32;
    private static final int ENVELOPE_BASE_BYTES = 36; // {"items":[],"cursor":null,"truncated":false}
    private static final int ITEM_BASE_BYTES = 62; // {"event_id":"","timestamp":"yyyy-MM-ddTHH:mm:ss.SSSZ","event":""}
    private static final ByteArrayKey FIELD_EVENT =
            new ByteArrayKey("e".getBytes(StandardCharsets.UTF_8));

    private final KvMemoryRepository repository;
    private final ScopeLocks scopeLocks;
    private final AgentMemoryConfig config;

    public EpisodicMemoryOps(KvMemoryRepository repository, ScopeLocks scopeLocks, AgentMemoryConfig config) {
        this.repository = Objects.requireNonNull(repository, "repository required");
        this.scopeLocks = Objects.requireNonNull(scopeLocks, "scopeLocks required");
        this.config = Objects.requireNonNull(config, "config required");
    }

    public AppendEventResult appendEvent(MemoryScope sessionScope, String eventJson, Integer maxEventsOverride) {
        requireSession(sessionScope);
        if (eventJson == null || eventJson.isEmpty()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "event must not be empty");
        }
        byte[] eventBytes = eventJson.getBytes(StandardCharsets.UTF_8);
        if (eventBytes.length > MemoryLimits.MAX_EVENT_JSON_BYTES) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "event exceeds max size " + MemoryLimits.MAX_EVENT_JSON_BYTES + " bytes");
        }
        int configuredMax = config.episodicMaxEventsPerBucket();
        int maxPerBucket = maxEventsOverride == null ? configuredMax : maxEventsOverride;
        // AM-P2-06: 请求级 max_events_per_bucket 严禁高于服务端配置上限
        if (maxPerBucket < 1 || maxPerBucket > configuredMax) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "max_events_per_bucket must be in [1, " + configuredMax + "]");
        }

        String tenant = sessionScope.tenantId();
        String agent = sessionScope.agentId();
        String session = sessionScope.sessionId();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);
        byte[] metaKey = NamespaceKeys.episodicMetaKey(tenant, agent, session);

        return scopeLocks.withWriteLock(nsHash, () -> {
            BucketMeta meta = loadMeta(metaKey);
            long minBucket = meta.minBucket;
            long maxBucket = meta.maxBucket;
            long lastMs = meta.lastMs;
            long lastSeq = meta.lastSeq;

            byte[] currentBucketKey = NamespaceKeys.episodicBucketKey(tenant, agent, session, maxBucket);
            List<StreamCodec.Entry> entries = loadBucketEntries(currentBucketKey);

            if (entries.size() >= maxPerBucket) {
                maxBucket++;
                entries = new ArrayList<>();
                while (maxBucket - minBucket + 1L > config.episodicMaxBucketsPerSession()) {
                    byte[] expiredKey = NamespaceKeys.episodicBucketKey(tenant, agent, session, minBucket);
                    repository.deleteRaw(expiredKey);
                    minBucket++;
                }
                currentBucketKey = NamespaceKeys.episodicBucketKey(tenant, agent, session, maxBucket);
            }

            long now = repository.nowMillis();
            long entryMs;
            long entrySeq;
            if (now > lastMs) {
                entryMs = now;
                entrySeq = 0L;
            } else {
                entryMs = lastMs;
                entrySeq = lastSeq + 1L;
            }
            StreamCodec.Entry added = new StreamCodec.Entry(
                    entryMs, entrySeq, Map.of(FIELD_EVENT, eventBytes));
            entries.add(added);

            byte[] streamPayload;
            try {
                streamPayload = TypedValueCodec.encode(ValueType.STREAM, StreamCodec.encode(entries));
            } catch (CodecBounds.CollectionLimitExceededException ex) {
                // AM-P2-06: 底层流集合触顶映射为 422 而非 500
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "episodic bucket exceeds storage codec limit");
            }
            long ttl = config.episodicBucketTtlMillis();
            repository.putRaw(currentBucketKey, streamPayload, ttl);
            repository.putRaw(metaKey, encodeMeta(minBucket, maxBucket, entryMs, entrySeq), ttl);
            String eventId = added.id();
            return new AppendEventResult(eventId, maxBucket, eventId);
        });
    }

    public SessionEventsPage recentEvents(MemoryScope sessionScope, String afterId, int limit) {
        requireSession(sessionScope);
        if (limit < 1 || limit > MemoryLimits.MAX_RECENT_EVENTS_LIMIT) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "limit must be in [1, " + MemoryLimits.MAX_RECENT_EVENTS_LIMIT + "]");
        }
        StreamIdCursor afterCursor = afterId == null || afterId.isBlank() ? null : parseStreamId(afterId.trim());
        String normalizedAfterId = afterCursor == null ? null : (afterCursor.ms + "-" + afterCursor.seq);

        String tenant = sessionScope.tenantId();
        String agent = sessionScope.agentId();
        String session = sessionScope.sessionId();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);
        byte[] metaKey = NamespaceKeys.episodicMetaKey(tenant, agent, session);

        return scopeLocks.withReadLock(nsHash, () -> {
            byte[] metaRaw = repository.getRaw(metaKey);
            if (metaRaw == null) {
                return new SessionEventsPage(List.of(), normalizedAfterId, false);
            }
            BucketMeta meta = decodeMeta(metaRaw);
            List<SessionEvent> collected = new ArrayList<>(Math.min(limit, 64));
            boolean truncated = false;
            // AM-P2-05: 按真实 JSON 转义后 UTF-8 字节严格守住 maxSearchResponseBytes（≤ 32 KiB），取消首条豁免
            int maxResponseBytes = config.maxSearchResponseBytes();
            int cursorOverhead = (normalizedAfterId == null ? 4 : normalizedAfterId.length() + 2);
            int maxCursorReserve = Math.max(cursorOverhead, 48);
            int byteBudget = Math.max(0, maxResponseBytes - ENVELOPE_BASE_BYTES - maxCursorReserve);
            int usedBytes = 0;

            if (afterCursor != null) {
                // 正向增量游标：从 minBucket -> maxBucket 顺序拉取严格大于 afterCursor 的事件
                outerForward:
                for (long b = meta.minBucket; b <= meta.maxBucket; b++) {
                    List<StreamCodec.Entry> entries = loadBucketEntries(
                            NamespaceKeys.episodicBucketKey(tenant, agent, session, b));
                    for (StreamCodec.Entry entry : entries) {
                        if (!isStrictlyAfter(entry.ms(), entry.seq(), afterCursor)) {
                            continue;
                        }
                        if (collected.size() >= limit) {
                            truncated = true;
                            break outerForward;
                        }
                        SessionEvent ev = toSessionEvent(entry);
                        int evBytes = exactJsonItemBytes(ev) + (collected.isEmpty() ? 0 : 1);
                        if (usedBytes + evBytes > byteBudget) {
                            truncated = true;
                            break outerForward;
                        }
                        collected.add(ev);
                        usedBytes += evBytes;
                    }
                }
            } else {
                // 无游标：从 maxBucket -> minBucket 倒序取最近 limit 条，最后恢复时间正序输出
                List<SessionEvent> reversed = new ArrayList<>(Math.min(limit, 64));
                outerBackward:
                for (long b = meta.maxBucket; b >= meta.minBucket; b--) {
                    List<StreamCodec.Entry> entries = loadBucketEntries(
                            NamespaceKeys.episodicBucketKey(tenant, agent, session, b));
                    for (int i = entries.size() - 1; i >= 0; i--) {
                        if (reversed.size() >= limit) {
                            truncated = true;
                            break outerBackward;
                        }
                        SessionEvent ev = toSessionEvent(entries.get(i));
                        int evBytes = exactJsonItemBytes(ev) + (reversed.isEmpty() ? 0 : 1);
                        if (usedBytes + evBytes > byteBudget) {
                            truncated = true;
                            break outerBackward;
                        }
                        reversed.add(ev);
                        usedBytes += evBytes;
                    }
                }
                Collections.reverse(reversed);
                collected = reversed;
            }
            String nextCursor = collected.isEmpty()
                    ? normalizedAfterId : collected.get(collected.size() - 1).eventId();
            return new SessionEventsPage(collected, nextCursor, truncated);
        });
    }

    private static void requireSession(MemoryScope scope) {
        if (scope == null || scope.sessionId() == null || scope.sessionId().isBlank()) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR, "session_id is required");
        }
    }

    private List<StreamCodec.Entry> loadBucketEntries(byte[] bucketKey) {
        byte[] raw = repository.getRaw(bucketKey);
        if (raw == null || TypedValueCodec.typeOf(raw) != ValueType.STREAM) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(StreamCodec.decode(TypedValueCodec.payload(raw)));
        } catch (CodecBounds.CorruptValueException ex) {
            return new ArrayList<>();
        }
    }

    private BucketMeta loadMeta(byte[] metaKey) {
        byte[] raw = repository.getRaw(metaKey);
        if (raw == null) {
            return new BucketMeta(0L, 0L, 0L, 0L);
        }
        return decodeMeta(raw);
    }

    private static byte[] encodeMeta(long minBucket, long maxBucket, long lastMs, long lastSeq) {
        byte[] bytes = new byte[META_BYTES];
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        buf.put(META_MAGIC_0);
        buf.put(META_MAGIC_1);
        buf.put(META_VERSION);
        buf.putLong(minBucket);
        buf.putLong(maxBucket);
        buf.putLong(lastMs);
        buf.putLong(lastSeq);
        return bytes;
    }

    private static BucketMeta decodeMeta(byte[] raw) {
        if (raw.length != META_BYTES
                || raw[0] != META_MAGIC_0
                || raw[1] != META_MAGIC_1
                || raw[2] != META_VERSION) {
            return new BucketMeta(0L, 0L, 0L, 0L);
        }
        ByteBuffer buf = ByteBuffer.wrap(raw, 3, 32).order(ByteOrder.BIG_ENDIAN);
        return new BucketMeta(buf.getLong(), buf.getLong(), buf.getLong(), buf.getLong());
    }

    private static SessionEvent toSessionEvent(StreamCodec.Entry entry) {
        byte[] raw = entry.fields().get(FIELD_EVENT);
        String json = raw == null ? "{}" : new String(raw, StandardCharsets.UTF_8);
        return new SessionEvent(entry.id(), entry.ms(), json);
    }

    /** 精确计算单条 SessionEvent 经 RFC 8259 / Jackson 转义后的 UTF-8 JSON 字节数。 */
    static int exactJsonItemBytes(SessionEvent ev) {
        return ITEM_BASE_BYTES
                + jsonEscapedUtf8Length(ev.eventId())
                + jsonEscapedUtf8Length(ev.payloadJson());
    }

    static int jsonEscapedUtf8Length(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int total = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\' || c == '\b' || c == '\f' || c == '\n' || c == '\r' || c == '\t') {
                total += 2;
            } else if (c < 0x20) {
                total += 6; // 6-byte JSON unicode escape
            } else if (c < 0x80) {
                total += 1;
            } else if (c < 0x800) {
                total += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                total += 4;
                i++;
            } else {
                total += 3;
            }
        }
        return total;
    }

    private static StreamIdCursor parseStreamId(String raw) {
        if (raw.length() > MAX_AFTER_ID_CHARS) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "after_id must be at most " + MAX_AFTER_ID_CHARS + " characters");
        }
        int dash = raw.indexOf('-');
        if (dash <= 0 || dash >= raw.length() - 1 || raw.indexOf('-', dash + 1) >= 0) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "after_id must have format '<ms>-<seq>'");
        }
        try {
            long ms = Long.parseLong(raw.substring(0, dash));
            long seq = Long.parseLong(raw.substring(dash + 1));
            if (ms < 0L || seq < 0L) {
                throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                        "after_id components must be non-negative");
            }
            return new StreamIdCursor(ms, seq);
        } catch (NumberFormatException ex) {
            throw new MemoryException(MemoryException.Code.VALIDATION_ERROR,
                    "after_id must have format '<ms>-<seq>'");
        }
    }

    private static boolean isStrictlyAfter(long ms, long seq, StreamIdCursor cursor) {
        return ms > cursor.ms || (ms == cursor.ms && seq > cursor.seq);
    }

    private record BucketMeta(long minBucket, long maxBucket, long lastMs, long lastSeq) {
    }

    private record StreamIdCursor(long ms, long seq) {
    }
}
