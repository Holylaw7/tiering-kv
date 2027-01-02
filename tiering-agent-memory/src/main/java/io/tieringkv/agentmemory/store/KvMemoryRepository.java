package io.tieringkv.agentmemory.store;

import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.codec.CorruptRecordException;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.codec.RecordCodec;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 记忆模块唯一直接调用 {@link StorageEngine} 的底层适配层（MVP-1 零存储层改动）：
 * 所有写/删均走标准 {@code StorageEngine.put/delete}，天然继承 WAL、冷热分层与墓碑防复活。
 */
public final class KvMemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(KvMemoryRepository.class);

    private final StorageEngine storage;
    private final LongSupplier clockMillis;

    public KvMemoryRepository(StorageEngine storage) {
        this(storage, System::currentTimeMillis);
    }

    public KvMemoryRepository(StorageEngine storage, LongSupplier clockMillis) {
        this.storage = Objects.requireNonNull(storage, "storage required");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis required");
    }

    public void putRecord(MemoryRecord record, long ttlMillis) {
        byte[] key = NamespaceKeys.recordKey(
                record.scope().tenantId(), record.scope().agentId(), record.id());
        byte[] encoded = RecordCodec.encode(record);
        long effectiveTtl = ttlMillis > 0L ? ttlMillis : StorageEngine.NO_TTL;
        storage.putOwned(key, encoded, effectiveTtl);
    }

    public Optional<MemoryRecord> getRecord(MemoryKey key, boolean includeEmbedding) {
        return getRecord(key, includeEmbedding, clockMillis.getAsLong());
    }

    /** 显式传入统一时钟 {@code nowMillis} 的点查（AM-P2-08 避免读写两次读时钟跨 TTL 边界）。 */
    public Optional<MemoryRecord> getRecord(MemoryKey key, boolean includeEmbedding, long nowMillis) {
        byte[] keyBytes = NamespaceKeys.recordKey(
                key.scope().tenantId(), key.scope().agentId(), key.id());
        byte[] raw = storage.get(keyBytes);
        if (raw == null) {
            return Optional.empty();
        }
        MemoryRecord decoded;
        try {
            decoded = RecordCodec.decode(raw, includeEmbedding);
        } catch (CorruptRecordException ex) {
            OpsStructuredLog.warn(log, OpsEventCode.GENERAL, ex,
                    "Skipped corrupt K1 record on point read",
                    OpsStructuredLog.KV_MODULE, "agent-memory",
                    "tenant", key.scope().tenantId(),
                    "agent", key.scope().agentId());
            return Optional.empty();
        }
        if (decoded.isExpiredAt(nowMillis)) {
            return Optional.empty();
        }
        // AM-P2-09: 严格校验解码后的 tenant/agent/id 与请求键完全一致
        if (!decoded.scope().tenantId().equals(key.scope().tenantId())
                || !decoded.scope().agentId().equals(key.scope().agentId())
                || !decoded.id().equals(key.id())) {
            OpsStructuredLog.warn(log, OpsEventCode.GENERAL,
                    "Skipped K1 record whose payload identity did not match storage key",
                    OpsStructuredLog.KV_MODULE, "agent-memory",
                    "tenant", key.scope().tenantId(),
                    "agent", key.scope().agentId());
            return Optional.empty();
        }
        if (key.scope().sessionId() != null
                && !key.scope().sessionId().equals(decoded.scope().sessionId())) {
            return Optional.empty();
        }
        return Optional.of(decoded);
    }

    public boolean deleteRecord(MemoryKey key) {
        byte[] keyBytes = NamespaceKeys.recordKey(
                key.scope().tenantId(), key.scope().agentId(), key.id());
        return storage.delete(keyBytes);
    }

    /**
     * 版本条件删除（S5 consolidate 专用，调用方须持有对应 namespace 写锁）：
     * 仅当底层权威记录存活且 {@code version == expectedVersion} 时执行删除，防止误删并发更新的新版本。
     */
    public boolean deleteRecordIfVersionMatches(MemoryKey key, long expectedVersion, long nowMillis) {
        Optional<MemoryRecord> current = getRecord(key, false, nowMillis);
        if (current.isEmpty() || current.get().version() != expectedVersion) {
            return false;
        }
        return deleteRecord(key);
    }

    /**
     * 按字典序前缀扫描单个 namespace 的全部存活 K1 记录（越过前缀上界即提前结束迭代）。
     */
    public void scanNamespaceRecords(
            String tenantId,
            String agentId,
            boolean includeEmbedding,
            Consumer<MemoryRecord> consumer) {
        byte[] prefix = NamespaceKeys.recordNamespacePrefix(tenantId, agentId);
        long now = clockMillis.getAsLong();
        try (StorageIterator it = storage.iterator()) {
            while (it.hasNext()) {
                KeyValueEntry entry = it.next();
                int cmp = NamespaceKeys.compareToPrefix(entry.key(), prefix);
                if (cmp < 0) {
                    continue;
                }
                if (cmp > 0) {
                    break;
                }
                if (!entry.isLive(now)) {
                    continue;
                }
                try {
                    MemoryRecord rec = RecordCodec.decode(entry.value(), includeEmbedding);
                    if (!rec.isExpiredAt(now)
                            && tenantId.equals(rec.scope().tenantId())
                            && agentId.equals(rec.scope().agentId())
                            && Arrays.equals(entry.key(), NamespaceKeys.recordKey(tenantId, agentId, rec.id()))) {
                        consumer.accept(rec);
                    }
                } catch (CorruptRecordException ex) {
                    OpsStructuredLog.warn(log, OpsEventCode.GENERAL, ex,
                            "Skipped corrupt K1 record during namespace scan",
                            OpsStructuredLog.KV_MODULE, "agent-memory",
                            "tenant", tenantId,
                            "agent", agentId);
                }
            }
        }
    }

    /**
     * 启动期全库轻量头扫描（IB-2）：仅解 {@link RecordCodec.RecordHeader}，零向量/零正文分配；
     * 越过 {@code am:v1:rec:} 前缀上界即刻停止。
     */
    public void scanAllRecordHeaders(Consumer<RecordCodec.RecordHeader> consumer) {
        scanAllRecordHeaders(() -> false, consumer);
    }

    /** 支持优雅停机取消检查的启动期全库轻量头扫描（AM-P2-10）。 */
    public void scanAllRecordHeaders(
            BooleanSupplier cancelled,
            Consumer<RecordCodec.RecordHeader> consumer) {
        long now = clockMillis.getAsLong();
        try (StorageIterator it = storage.iterator()) {
            while (it.hasNext()) {
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                KeyValueEntry entry = it.next();
                int cmp = NamespaceKeys.compareToPrefix(entry.key(), NamespaceKeys.RECORD_PREFIX_BYTES);
                if (cmp < 0) {
                    continue;
                }
                if (cmp > 0) {
                    break;
                }
                if (!entry.isLive(now)) {
                    continue;
                }
                try {
                    RecordCodec.RecordHeader header = RecordCodec.decodeHeaderOnly(entry.value());
                    if (!header.isExpiredAt(now)
                            && Arrays.equals(entry.key(), NamespaceKeys.recordKey(
                                    header.tenantId(), header.agentId(), header.recordId()))) {
                        consumer.accept(header);
                    }
                } catch (CorruptRecordException ex) {
                    OpsStructuredLog.warn(log, OpsEventCode.GENERAL, ex,
                            "Skipped corrupt K1 record during startup header scan",
                            OpsStructuredLog.KV_MODULE, "agent-memory");
                }
            }
        }
    }

    public byte[] getRaw(byte[] key) {
        return storage.get(key);
    }

    public void putRaw(byte[] key, byte[] value, long ttlMillis) {
        long effectiveTtl = ttlMillis > 0L ? ttlMillis : StorageEngine.NO_TTL;
        storage.putOwned(key, value, effectiveTtl);
    }

    public boolean deleteRaw(byte[] key) {
        return storage.delete(key);
    }

    public long nowMillis() {
        return clockMillis.getAsLong();
    }
}
