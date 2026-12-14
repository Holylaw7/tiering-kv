package io.tieringkv.mvcc;

import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MVCC 存储适配器（ADR-0071）：底层 StorageEngine 保存
 * [userKey][commitTS] 版本；DELETE 以 tombstone 哨兵表示。
 */
public final class MvccStorageEngine {

    private final StorageEngine storage;
    // 内存版本索引：写入同步维护，读取 O(logN)，避免全表扫描 O(N²)
    private final Map<ByteKey, List<MvccEntry>> index =
            new ConcurrentHashMap<>();

    public MvccStorageEngine(StorageEngine storage) {
        this.storage = storage;
        rebuildIndex();
    }

    private MvccStorageEngine(StorageEngine storage, List<MvccEntry> preloaded) {
        this.storage = storage;
        importIndex(preloaded);
    }

    /** 从持久化索引直接构建（ADR-0080）：跳过启动全量扫描。 */
    public static MvccStorageEngine fromIndex(StorageEngine storage,
                                              List<MvccEntry> versions) {
        return new MvccStorageEngine(storage, versions);
    }

    /** 启动/快照恢复：从底层存储重建版本索引（O(N) 一次）。 */
    private void rebuildIndex() {
        index.clear();
        try (StorageIterator iterator = storage.iterator()) {
            while (iterator.hasNext()) {
                KeyValueEntry entry = iterator.next();
                byte[] userKey = MvccKey.userKey(entry.key());
                index.compute(new ByteKey(userKey), (key, list) ->
                        appendSorted(list, new MvccEntry(userKey, entry.value(),
                                MvccKey.startTS(entry.key()),
                                MvccKey.commitTS(entry.key()),
                                MvccKey.writeType(entry.key()))));
            }
        }
    }

    public StorageEngine underlying() {
        return storage;
    }

    /** 写一个可见版本（PUT/DELETE）；按键桶锁并发维护不可变版本快照列表（ADR-0394）。 */
    public void putVersion(byte[] userKey, byte[] value, long startTS,
                           long commitTS, WriteType writeType) {
        storage.put(MvccKey.encode(userKey, startTS, commitTS, writeType),
                value == null ? new byte[0] : value);
        MvccEntry added = new MvccEntry(userKey, value, startTS, commitTS, writeType);
        index.compute(new ByteKey(userKey), (key, list) -> appendSorted(list, added));
    }

    /** 删除指定版本（rollback/GC）：物理移除，不产生 tombstone。 */
    public void deleteVersion(byte[] userKey, long commitTS) {
        List<byte[]> removedPhysical = new ArrayList<>(2);
        index.computeIfPresent(new ByteKey(userKey), (key, list) -> {
            List<MvccEntry> updated = null;
            for (int i = 0; i < list.size(); i++) {
                MvccEntry entry = list.get(i);
                if (entry.commitTS() == commitTS) {
                    removedPhysical.add(MvccKey.encode(userKey, entry.startTS(),
                            commitTS, entry.writeType()));
                    if (updated == null) {
                        updated = new ArrayList<>(list.size() - 1);
                        for (int j = 0; j < i; j++) {
                            updated.add(list.get(j));
                        }
                    }
                } else if (updated != null) {
                    updated.add(entry);
                }
            }
            if (updated == null) {
                return list;
            }
            return updated.isEmpty() ? null : updated;
        });
        for (int i = 0; i < removedPhysical.size(); i++) {
            storage.removePhysical(removedPhysical.get(i));
        }
    }

    /**
     * 批量删除指定版本（ADR-0078）：按 userKey 一次重建索引，物理键
     * 在索引锁外批量移除（分段锁并行友好）。GC 高频路径。
     */
    public long deleteVersions(List<MvccEntry> versions) {
        if (versions.isEmpty()) {
            return 0;
        }
        Map<ByteKey, List<MvccEntry>> planned = new java.util.HashMap<>();
        for (MvccEntry version : versions) {
            planned.computeIfAbsent(new ByteKey(version.key()),
                    ignored -> new ArrayList<>()).add(version);
        }
        return deleteVersionGroups(planned);
    }

    /**
     * 按 userKey 预分组的批量删除（ADR-0078 + ADR-0394）：按键桶锁重建幸存快照列表，
     * 物理键在锁外批量移除。
     */
    public long deleteVersionGroups(Map<ByteKey, List<MvccEntry>> planned) {
        if (planned.isEmpty()) {
            return 0;
        }
        List<byte[]> physicalKeys = new ArrayList<>();
        for (Map.Entry<ByteKey, List<MvccEntry>> entry : planned.entrySet()) {
            ByteKey userKey = entry.getKey();
            List<MvccEntry> targets = entry.getValue();
            if (targets == null || targets.isEmpty()) {
                continue;
            }
            java.util.Set<Long> doomed = new java.util.HashSet<>(targets.size() * 2);
            for (int i = 0; i < targets.size(); i++) {
                doomed.add(targets.get(i).commitTS());
            }
            index.computeIfPresent(userKey, (k, current) -> {
                List<MvccEntry> updated = null;
                for (int i = 0; i < current.size(); i++) {
                    MvccEntry existing = current.get(i);
                    if (doomed.contains(existing.commitTS())) {
                        physicalKeys.add(MvccKey.encode(existing.keyBytes(),
                                existing.startTS(), existing.commitTS(),
                                existing.writeType()));
                        if (updated == null) {
                            updated = new ArrayList<>(current.size() - 1);
                            for (int j = 0; j < i; j++) {
                                updated.add(current.get(j));
                            }
                        }
                    } else if (updated != null) {
                        updated.add(existing);
                    }
                }
                if (updated == null) {
                    return current;
                }
                return updated.isEmpty() ? null : updated;
            });
        }
        return storage.removeAll(physicalKeys);
    }

    /** 版本组快照（ADR-0078 + ADR-0394）：索引内列表发布后不可变，零每键拷贝直接快照。 */
    public Map<ByteKey, List<MvccEntry>> versionGroups() {
        return new java.util.HashMap<>(index);
    }

    /** 从持久化索引导入版本链（ADR-0080）：启动/快照恢复加速。 */
    public void importIndex(List<MvccEntry> versions) {
        index.clear();
        for (MvccEntry version : versions) {
            index.compute(new ByteKey(version.key()), (key, list) ->
                    appendSorted(list, version));
        }
    }

    /** 用户键全部版本（commitTS 升序，含 tombstone）。 */
    public List<MvccEntry> versions(byte[] userKey) {
        List<MvccEntry> list = index.get(new ByteKey(userKey));
        return list == null ? List.of() : List.copyOf(list);
    }

    /** Snapshot 读：最大 commitTS <= readTS 的可见版本（零拷贝直读不可变版本链）。 */
    public MvccEntry read(byte[] userKey, long readTS) {
        List<MvccEntry> list = index.get(new ByteKey(userKey));
        if (list == null || list.isEmpty()) {
            return null;
        }
        MvccEntry latest = null;
        for (int i = 0; i < list.size(); i++) {
            MvccEntry entry = list.get(i);
            if (entry.commitTS() <= readTS) {
                if (entry.isVisible()) {
                    latest = entry;
                }
            } else {
                break;
            }
        }
        return latest;
    }

    /** 最近已提交版本（Redis 默认读：零拷贝直读不可变版本链，彻底消除 List.copyOf）。 */
    public byte[] latestValue(byte[] userKey) {
        List<MvccEntry> list = index.get(new ByteKey(userKey));
        if (list == null || list.isEmpty()) {
            return null;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            MvccEntry version = list.get(i);
            if (version.writeType() == WriteType.LOCK) {
                continue; // provisional 不可见
            }
            return version.isDelete() ? null : version.value();
        }
        return null;
    }

    /** 最近可见已提交版本的 commitTS（无可见版本返回 -1；零拷贝 O(1)，供 1PC 写写冲突校验）。 */
    public long latestVisibleCommitTs(byte[] userKey) {
        List<MvccEntry> list = index.get(new ByteKey(userKey));
        if (list == null || list.isEmpty()) {
            return -1L;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            MvccEntry version = list.get(i);
            if (version.isVisible()) {
                return version.commitTS();
            }
        }
        return -1L;
    }

    /** 范围扫描（Snapshot）：按 userKey 分组，readTS 可见值。 */
    public Map<byte[], byte[]> scan(byte[] startKey, byte[] endKey, long readTS) {
        Map<byte[], byte[]> result = new TreeMap<>(
                (a, b) -> java.util.Arrays.compareUnsigned(a, b));
        for (Map.Entry<ByteKey, List<MvccEntry>> entry : index.entrySet()) {
            byte[] userKey = entry.getKey().key();
            if (endKey != null
                    && java.util.Arrays.compareUnsigned(userKey, endKey) >= 0) {
                continue;
            }
            if (startKey != null
                    && java.util.Arrays.compareUnsigned(userKey, startKey) < 0) {
                continue;
            }
            List<MvccEntry> chain = entry.getValue();
            if (chain == null || chain.isEmpty()) {
                continue;
            }
            MvccEntry visible = null;
            for (int i = 0; i < chain.size(); i++) {
                MvccEntry version = chain.get(i);
                if (version.commitTS() <= readTS && version.isVisible()) {
                    visible = version;
                }
            }
            if (visible != null && !visible.isDelete()) {
                result.put(userKey, visible.value());
            }
        }
        return result;
    }

    public long versionCount() {
        long count = 0L;
        for (List<MvccEntry> list : index.values()) {
            count += list.size();
        }
        return count;
    }

    private static List<MvccEntry> appendSorted(List<MvccEntry> list, MvccEntry added) {
        if (list == null || list.isEmpty()) {
            return List.of(added);
        }
        int size = list.size();
        List<MvccEntry> updated = new ArrayList<>(size + 1);
        updated.addAll(list);
        updated.add(added);
        if (added.commitTS() < list.get(size - 1).commitTS()) {
            updated.sort(Comparator.comparingLong(MvccEntry::commitTS));
        }
        return updated;
    }

    private static void flush(byte[] userKey, MvccEntry visible,
                              Map<byte[], byte[]> result) {
        if (userKey != null && visible != null && !visible.isDelete()) {
            result.put(userKey, visible.value());
        }
    }
}
