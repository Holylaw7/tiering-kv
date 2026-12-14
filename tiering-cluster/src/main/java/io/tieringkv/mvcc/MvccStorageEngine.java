package io.tieringkv.mvcc;

import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * MVCC 存储适配器（ADR-0071 + ADR-0394 + Wave 11B ADR-0400）：
 * 底层 StorageEngine 保存 [userKey][commitTS] 版本；DELETE 以 tombstone 哨兵表示。
 *
 * <p>Wave 11B 默认使用不可变头插降序单链表 {@link VersionNode}（{@code LINKED}），
 * 将单调热键写与最新/近期快照读压至 O(1) 零数组复制，同时保留 {@code COPY_ON_WRITE}
 * 一键回退开关；所有遍历均为纯 {@code while} 迭代（零递归防深链栈溢出）。
 */
public final class MvccStorageEngine {

    public static final String VERSION_CHAIN_CLI_KEY = "mvcc-version-chain";
    public static final String VERSION_CHAIN_PROP = "tieringkv.mvcc.version-chain";
    public static final String VERSION_CHAIN_ENV = "TIERING_MVCC_VERSION_CHAIN";

    /** 内存版本链模式（Wave 11B / ADR-0400 一键回退开关）。 */
    public enum VersionChainMode {
        LINKED,
        COPY_ON_WRITE;

        public static VersionChainMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return LINKED;
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "linked" -> LINKED;
                case "copy-on-write", "copy_on_write", "legacy" -> COPY_ON_WRITE;
                default -> throw new IllegalArgumentException(
                        "invalid " + VERSION_CHAIN_CLI_KEY + " value: '" + raw
                                + "' (expected linked or copy-on-write)");
            };
        }
    }

    /**
     * 不可变降序版本链表节点（head 为最新 commitTS；{@code final} 字段满足 JLS §17.5 安全发布）。
     * {@code length} 在 JDK 25 压缩指针下恰好落入 24B 对象对齐空隙，零额外堆占用。
     */
    static final class VersionNode {
        final MvccEntry entry;
        final VersionNode next;
        final int length;

        VersionNode(MvccEntry entry, VersionNode next) {
            this.entry = entry;
            this.next = next;
            this.length = next == null ? 1 : next.length + 1;
        }
    }

    private final StorageEngine storage;
    private final VersionChainMode versionChainMode;
    private final ConcurrentHashMap<ByteKey, VersionNode> linkedIndex;
    private final ConcurrentHashMap<ByteKey, List<MvccEntry>> legacyIndex;

    public MvccStorageEngine(StorageEngine storage) {
        this(storage, resolveVersionChainMode(Map.of(), System::getProperty, System::getenv));
    }

    public MvccStorageEngine(StorageEngine storage, VersionChainMode versionChainMode) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.versionChainMode = Objects.requireNonNull(versionChainMode, "versionChainMode");
        this.linkedIndex = versionChainMode == VersionChainMode.LINKED ? new ConcurrentHashMap<>() : null;
        this.legacyIndex = versionChainMode == VersionChainMode.COPY_ON_WRITE ? new ConcurrentHashMap<>() : null;
        rebuildIndex();
    }

    private MvccStorageEngine(StorageEngine storage, List<MvccEntry> preloaded,
                              VersionChainMode versionChainMode) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.versionChainMode = Objects.requireNonNull(versionChainMode, "versionChainMode");
        this.linkedIndex = versionChainMode == VersionChainMode.LINKED ? new ConcurrentHashMap<>() : null;
        this.legacyIndex = versionChainMode == VersionChainMode.COPY_ON_WRITE ? new ConcurrentHashMap<>() : null;
        importIndex(preloaded);
    }

    /** 按 {@code CLI > JVM -D > ENV > 默认(LINKED)} 优先级解析版本链模式，非法值 Fail-Closed。 */
    public static VersionChainMode resolveVersionChainMode(Map<String, String> options,
                                                           Function<String, String> sysProps,
                                                           Function<String, String> env) {
        String cli = options == null ? null : options.get(VERSION_CHAIN_CLI_KEY);
        if (cli != null && !cli.isBlank()) {
            return VersionChainMode.parse(cli);
        }
        String prop = sysProps == null ? null : sysProps.apply(VERSION_CHAIN_PROP);
        if (prop != null && !prop.isBlank()) {
            return VersionChainMode.parse(prop);
        }
        String envVal = env == null ? null : env.apply(VERSION_CHAIN_ENV);
        if (envVal != null && !envVal.isBlank()) {
            return VersionChainMode.parse(envVal);
        }
        return VersionChainMode.LINKED;
    }

    /** 从持久化索引直接构建（ADR-0080）：跳过启动全量扫描。 */
    public static MvccStorageEngine fromIndex(StorageEngine storage,
                                              List<MvccEntry> versions) {
        return new MvccStorageEngine(storage, versions,
                resolveVersionChainMode(Map.of(), System::getProperty, System::getenv));
    }

    public static MvccStorageEngine fromIndex(StorageEngine storage,
                                              List<MvccEntry> versions,
                                              VersionChainMode mode) {
        return new MvccStorageEngine(storage, versions, mode);
    }

    public VersionChainMode versionChainMode() {
        return versionChainMode;
    }

    /** 启动/快照恢复：从底层存储重建版本索引（O(N) 一次）。 */
    private void rebuildIndex() {
        clearIndex();
        try (StorageIterator iterator = storage.iterator()) {
            while (iterator.hasNext()) {
                KeyValueEntry entry = iterator.next();
                byte[] userKey = MvccKey.userKey(entry.key());
                MvccEntry mvccEntry = new MvccEntry(userKey, entry.value(),
                        MvccKey.startTS(entry.key()),
                        MvccKey.commitTS(entry.key()),
                        MvccKey.writeType(entry.key()));
                insertEntry(new ByteKey(userKey), mvccEntry);
            }
        }
    }

    public StorageEngine underlying() {
        return storage;
    }

    /** 写一个可见版本（PUT/DELETE）；按键桶锁 O(1) 并发发布不可变版本链（ADR-0400）。 */
    public void putVersion(byte[] userKey, byte[] value, long startTS,
                           long commitTS, WriteType writeType) {
        storage.put(MvccKey.encode(userKey, startTS, commitTS, writeType),
                value == null ? new byte[0] : value);
        MvccEntry added = new MvccEntry(userKey, value, startTS, commitTS, writeType);
        insertEntry(ByteKey.wrapOwned(added.keyBytes()), added);
    }

    /** 删除指定版本（rollback/GC）：物理移除，不产生 tombstone。 */
    public void deleteVersion(byte[] userKey, long commitTS) {
        List<byte[]> removedPhysical = new ArrayList<>(2);
        ByteKey bk = ByteKey.lookup(userKey);
        if (linkedIndex != null) {
            linkedIndex.computeIfPresent(bk, (key, head) ->
                    removeByCommitTs(head, commitTS, removedPhysical));
        } else {
            legacyIndex.computeIfPresent(bk, (key, list) ->
                    removeByCommitTsLegacy(list, commitTS, removedPhysical));
        }
        for (int i = 0; i < removedPhysical.size(); i++) {
            storage.removePhysical(removedPhysical.get(i));
        }
    }

    /**
     * 批量删除指定版本（ADR-0078）：按 userKey 一次重建索引，物理键
     * 在索引锁外批量移除（分段锁并行友好）。
     */
    public long deleteVersions(List<MvccEntry> versions) {
        if (versions.isEmpty()) {
            return 0;
        }
        Map<ByteKey, List<MvccEntry>> planned = new HashMap<>();
        for (MvccEntry version : versions) {
            planned.computeIfAbsent(new ByteKey(version.key()),
                    ignored -> new ArrayList<>()).add(version);
        }
        return deleteVersionGroups(planned);
    }

    /**
     * 按 userKey 预分组的批量删除（ADR-0078 + ADR-0394 + ADR-0400）：
     * 按键桶锁重建幸存不可变版本链，物理键在锁外批量移除。
     */
    public long deleteVersionGroups(Map<ByteKey, List<MvccEntry>> planned) {
        return deleteVersionGroupsInternal(planned, false);
    }

    /**
     * GC 专用安全批量删除（Wave 11B / ADR-0400）：
     * 在按键桶锁内二次守卫——永不删除 {@link WriteType#LOCK}、永不删除当前键的最新可见已提交版本，
     * 即使多个 GC 线程与并发写交错执行亦保证最新可见版本零丢失。
     */
    public long deleteGcVersionGroups(Map<ByteKey, List<MvccEntry>> planned) {
        return deleteVersionGroupsInternal(planned, true);
    }

    private long deleteVersionGroupsInternal(Map<ByteKey, List<MvccEntry>> planned,
                                             boolean guardLatestVisible) {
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
            Set<Long> doomed = new HashSet<>(targets.size() * 2);
            long minDoomedTs = Long.MAX_VALUE;
            for (int i = 0; i < targets.size(); i++) {
                long ts = targets.get(i).commitTS();
                doomed.add(ts);
                if (ts < minDoomedTs) {
                    minDoomedTs = ts;
                }
            }
            final long minTs = minDoomedTs;
            if (linkedIndex != null) {
                linkedIndex.computeIfPresent(userKey, (k, head) ->
                        removeDoomedLinked(head, doomed, minTs, guardLatestVisible, physicalKeys));
            } else {
                legacyIndex.computeIfPresent(userKey, (k, current) ->
                        removeDoomedLegacy(current, doomed, guardLatestVisible, physicalKeys));
            }
        }
        return storage.removeAll(physicalKeys);
    }

    /**
     * 零列表物化 GC 候选版本直扫（Wave 11B / ADR-0400）：
     * 供 {@link io.tieringkv.mvcc.gc.BatchGcExecutor} 直接遍历每键不可变版本链，
     * 单版本键 O(1) 零分配跳过，严格保留每键最新可见已提交版本并跳过 {@link WriteType#LOCK}。
     */
    public void collectGarbageCandidates(SafePoint safePoint,
                                         BiConsumer<ByteKey, List<MvccEntry>> consumer) {
        Objects.requireNonNull(safePoint, "safePoint");
        Objects.requireNonNull(consumer, "consumer");
        if (linkedIndex != null) {
            for (Map.Entry<ByteKey, VersionNode> entry : linkedIndex.entrySet()) {
                VersionNode head = entry.getValue();
                if (head == null || head.next == null) {
                    continue; // 单版本键 O(1) 零分配跳过
                }
                VersionNode cursor = head;
                while (cursor != null && !cursor.entry.isVisible()) {
                    cursor = cursor.next;
                }
                if (cursor == null || cursor.next == null) {
                    continue; // 无可见版本，或仅有唯一最新可见版本
                }
                List<MvccEntry> doomed = null;
                cursor = cursor.next; // 仅扫描严格早于最新可见版本的历史节点
                while (cursor != null) {
                    MvccEntry version = cursor.entry;
                    if (version.isVisible() && safePoint.canCollect(version.commitTS())) {
                        if (doomed == null) {
                            doomed = new ArrayList<>(4);
                        }
                        doomed.add(version);
                    }
                    cursor = cursor.next;
                }
                if (doomed != null) {
                    consumer.accept(entry.getKey(), doomed);
                }
            }
        } else {
            for (Map.Entry<ByteKey, List<MvccEntry>> entry : legacyIndex.entrySet()) {
                List<MvccEntry> versions = entry.getValue();
                if (versions == null || versions.size() <= 1) {
                    continue;
                }
                int lastVisibleIdx = -1;
                for (int i = versions.size() - 1; i >= 0; i--) {
                    if (versions.get(i).isVisible()) {
                        lastVisibleIdx = i;
                        break;
                    }
                }
                if (lastVisibleIdx <= 0) {
                    continue;
                }
                List<MvccEntry> doomed = null;
                for (int i = 0; i < lastVisibleIdx; i++) {
                    MvccEntry version = versions.get(i);
                    if (version.isVisible() && safePoint.canCollect(version.commitTS())) {
                        if (doomed == null) {
                            doomed = new ArrayList<>(4);
                        }
                        doomed.add(version);
                    }
                }
                if (doomed != null) {
                    consumer.accept(entry.getKey(), doomed);
                }
            }
        }
    }

    /** 版本组快照（ADR-0078 + ADR-0394）：每键按 {@code commitTS} 升序返回，兼容持久化索引与测试。 */
    public Map<ByteKey, List<MvccEntry>> versionGroups() {
        if (linkedIndex != null) {
            Map<ByteKey, List<MvccEntry>> snapshot = new HashMap<>(linkedIndex.size() * 2);
            for (Map.Entry<ByteKey, VersionNode> entry : linkedIndex.entrySet()) {
                VersionNode head = entry.getValue();
                if (head != null) {
                    snapshot.put(entry.getKey(), toAscendingList(head));
                }
            }
            return snapshot;
        }
        return new HashMap<>(legacyIndex);
    }

    /** 从持久化索引导入版本链（ADR-0080）：启动/快照恢复加速。 */
    public void importIndex(List<MvccEntry> versions) {
        clearIndex();
        for (MvccEntry version : versions) {
            insertEntry(new ByteKey(version.keyBytes()), version);
        }
    }

    /** 用户键全部版本（{@code commitTS} 升序，含 tombstone 与 LOCK）。 */
    public List<MvccEntry> versions(byte[] userKey) {
        ByteKey bk = ByteKey.lookup(userKey);
        if (linkedIndex != null) {
            return toAscendingList(linkedIndex.get(bk));
        }
        List<MvccEntry> list = legacyIndex.get(bk);
        return list == null ? List.of() : List.copyOf(list);
    }

    /** Snapshot 读：最大 {@code commitTS <= readTS} 的可见版本（无锁 O(1) 短路直读不可变链）。 */
    public MvccEntry read(byte[] userKey, long readTS) {
        ByteKey bk = ByteKey.lookup(userKey);
        if (linkedIndex != null) {
            VersionNode cursor = linkedIndex.get(bk);
            while (cursor != null) {
                MvccEntry entry = cursor.entry;
                if (entry.commitTS() <= readTS && entry.isVisible()) {
                    return entry;
                }
                cursor = cursor.next;
            }
            return null;
        }
        List<MvccEntry> list = legacyIndex.get(bk);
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

    /** 最近已提交版本（Redis 默认读：无锁 O(1) 直读不可变版本链）。 */
    public byte[] latestValue(byte[] userKey) {
        byte[] raw = latestValueReadOnly(userKey);
        return raw == null ? null : raw.clone();
    }

    /**
     * 最近已提交版本只读零拷贝访问（Wave 11B Round 2）：
     * 仅供 RPC 编码器立即序列化使用；调用方严禁修改返回数组。
     */
    public byte[] latestValueReadOnly(byte[] userKey) {
        ByteKey bk = ByteKey.lookup(userKey);
        if (linkedIndex != null) {
            VersionNode cursor = linkedIndex.get(bk);
            while (cursor != null) {
                MvccEntry version = cursor.entry;
                if (version.writeType() != WriteType.LOCK) {
                    return version.isDelete() ? null : version.valueBytes();
                }
                cursor = cursor.next;
            }
            return null;
        }
        List<MvccEntry> list = legacyIndex.get(bk);
        if (list == null || list.isEmpty()) {
            return null;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            MvccEntry version = list.get(i);
            if (version.writeType() == WriteType.LOCK) {
                continue; // provisional 不可见
            }
            return version.isDelete() ? null : version.valueBytes();
        }
        return null;
    }

    /** 最近可见已提交版本的 {@code commitTS}（无可见版本返回 -1；无锁 O(1)，供 1PC/2PC 写写冲突校验）。 */
    public long latestVisibleCommitTs(byte[] userKey) {
        ByteKey bk = ByteKey.lookup(userKey);
        if (linkedIndex != null) {
            VersionNode cursor = linkedIndex.get(bk);
            while (cursor != null) {
                MvccEntry version = cursor.entry;
                if (version.isVisible()) {
                    return version.commitTS();
                }
                cursor = cursor.next;
            }
            return -1L;
        }
        List<MvccEntry> list = legacyIndex.get(bk);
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

    /** 范围扫描（Snapshot）：按 userKey 分组，返回 {@code readTS} 可见值。 */
    public Map<byte[], byte[]> scan(byte[] startKey, byte[] endKey, long readTS) {
        Map<byte[], byte[]> result = new TreeMap<>(java.util.Arrays::compareUnsigned);
        if (linkedIndex != null) {
            for (Map.Entry<ByteKey, VersionNode> entry : linkedIndex.entrySet()) {
                byte[] userKey = entry.getKey().keyBytes();
                if (!inRange(userKey, startKey, endKey)) {
                    continue;
                }
                VersionNode cursor = entry.getValue();
                while (cursor != null) {
                    MvccEntry version = cursor.entry;
                    if (version.commitTS() <= readTS && version.isVisible()) {
                        if (!version.isDelete()) {
                            result.put(entry.getKey().key(), version.value());
                        }
                        break;
                    }
                    cursor = cursor.next;
                }
            }
            return result;
        }
        for (Map.Entry<ByteKey, List<MvccEntry>> entry : legacyIndex.entrySet()) {
            byte[] userKey = entry.getKey().keyBytes();
            if (!inRange(userKey, startKey, endKey)) {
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
                result.put(entry.getKey().key(), visible.value());
            }
        }
        return result;
    }

    public long versionCount() {
        long count = 0L;
        if (linkedIndex != null) {
            for (VersionNode head : linkedIndex.values()) {
                if (head != null) {
                    count += head.length;
                }
            }
            return count;
        }
        for (List<MvccEntry> list : legacyIndex.values()) {
            count += list.size();
        }
        return count;
    }

    private void clearIndex() {
        if (linkedIndex != null) {
            linkedIndex.clear();
        } else {
            legacyIndex.clear();
        }
    }

    private void insertEntry(ByteKey bk, MvccEntry added) {
        if (linkedIndex != null) {
            linkedIndex.compute(bk, (key, head) -> insertDescending(head, added));
        } else {
            legacyIndex.compute(bk, (key, list) -> appendSortedLegacy(list, added));
        }
    }

    /**
     * 不可变降序插入（纯迭代、零递归）：
     * <ul>
     *   <li>单调快路径 {@code added.commitTS() >= head.entry.commitTS()}：O(1) 头插；</li>
     *   <li>乱序慢路径：仅复制插入点之上的短前缀并结构共享尾部，相等 {@code commitTS} 置于前侧
     *       （与稳定升序尾追加决胜语义 100% 等价）。</li>
     * </ul>
     */
    private static VersionNode insertDescending(VersionNode head, MvccEntry added) {
        if (head == null || added.commitTS() >= head.entry.commitTS()) {
            return new VersionNode(added, head);
        }
        long addedTs = added.commitTS();
        ArrayList<MvccEntry> prefix = new ArrayList<>(4);
        VersionNode cursor = head;
        while (cursor != null && cursor.entry.commitTS() > addedTs) {
            prefix.add(cursor.entry);
            cursor = cursor.next;
        }
        VersionNode rebuilt = new VersionNode(added, cursor);
        for (int i = prefix.size() - 1; i >= 0; i--) {
            rebuilt = new VersionNode(prefix.get(i), rebuilt);
        }
        return rebuilt;
    }

    private static VersionNode removeByCommitTs(VersionNode head, long commitTS,
                                                List<byte[]> removedPhysical) {
        // Wave 11B Round 2 快路径：2PC commit 删除链头唯一 provisional LOCK（O(1) 零 ArrayList 分配）
        if (head.entry.commitTS() == commitTS
                && (head.next == null || head.next.entry.commitTS() < commitTS)) {
            MvccEntry e = head.entry;
            removedPhysical.add(MvccKey.encode(e.keyBytes(), e.startTS(),
                    e.commitTS(), e.writeType()));
            return head.next;
        }
        // 降序链短路扫描：一遇 entry.commitTS() < commitTS 立即跳出（绝不扫全链）
        int idx = 0;
        int lastMatch = -1;
        VersionNode cursor = head;
        while (cursor != null) {
            long ts = cursor.entry.commitTS();
            if (ts == commitTS) {
                lastMatch = idx;
            } else if (ts < commitTS) {
                break;
            }
            cursor = cursor.next;
            idx++;
        }
        if (lastMatch < 0) {
            return head;
        }
        ArrayList<MvccEntry> keptPrefix = new ArrayList<>(lastMatch);
        cursor = head;
        for (int i = 0; i <= lastMatch; i++) {
            MvccEntry e = cursor.entry;
            if (e.commitTS() == commitTS) {
                removedPhysical.add(MvccKey.encode(e.keyBytes(), e.startTS(),
                        e.commitTS(), e.writeType()));
            } else {
                keptPrefix.add(e);
            }
            cursor = cursor.next;
        }
        VersionNode rebuilt = cursor;
        for (int i = keptPrefix.size() - 1; i >= 0; i--) {
            rebuilt = new VersionNode(keptPrefix.get(i), rebuilt);
        }
        return rebuilt;
    }

    private static VersionNode removeDoomedLinked(VersionNode head,
                                                  Set<Long> doomed,
                                                  long minDoomedTs,
                                                  boolean guardLatestVisible,
                                                  List<byte[]> physicalKeys) {
        int idx = 0;
        int lastMatch = -1;
        boolean seenLatestVisible = false;
        VersionNode cursor = head;
        while (cursor != null) {
            MvccEntry e = cursor.entry;
            long ts = e.commitTS();
            if (ts < minDoomedTs) {
                break; // 降序链短路：下方不可能命中任何 doomed 集合
            }
            boolean removable;
            if (guardLatestVisible) {
                if (!e.isVisible()) {
                    removable = false;
                } else if (!seenLatestVisible) {
                    seenLatestVisible = true;
                    removable = false; // 强制保留当前链最新可见已提交版本
                } else {
                    removable = doomed.contains(ts);
                }
            } else {
                removable = doomed.contains(ts);
            }
            if (removable) {
                lastMatch = idx;
            }
            cursor = cursor.next;
            idx++;
        }
        if (lastMatch < 0) {
            return head;
        }
        ArrayList<MvccEntry> keptPrefix = new ArrayList<>(lastMatch);
        seenLatestVisible = false;
        cursor = head;
        for (int i = 0; i <= lastMatch; i++) {
            MvccEntry e = cursor.entry;
            boolean removable;
            if (guardLatestVisible) {
                if (!e.isVisible()) {
                    removable = false;
                } else if (!seenLatestVisible) {
                    seenLatestVisible = true;
                    removable = false;
                } else {
                    removable = doomed.contains(e.commitTS());
                }
            } else {
                removable = doomed.contains(e.commitTS());
            }
            if (removable) {
                physicalKeys.add(MvccKey.encode(e.keyBytes(), e.startTS(),
                        e.commitTS(), e.writeType()));
            } else {
                keptPrefix.add(e);
            }
            cursor = cursor.next;
        }
        VersionNode rebuilt = cursor;
        for (int i = keptPrefix.size() - 1; i >= 0; i--) {
            rebuilt = new VersionNode(keptPrefix.get(i), rebuilt);
        }
        return rebuilt;
    }

    private static List<MvccEntry> toAscendingList(VersionNode head) {
        if (head == null) {
            return List.of();
        }
        if (head.next == null) {
            return List.of(head.entry);
        }
        MvccEntry[] arr = new MvccEntry[head.length];
        int pos = arr.length;
        VersionNode cursor = head;
        while (cursor != null) {
            arr[--pos] = cursor.entry;
            cursor = cursor.next;
        }
        return List.of(arr);
    }

    private static boolean inRange(byte[] userKey, byte[] startKey, byte[] endKey) {
        if (endKey != null && java.util.Arrays.compareUnsigned(userKey, endKey) >= 0) {
            return false;
        }
        return startKey == null || java.util.Arrays.compareUnsigned(userKey, startKey) >= 0;
    }

    // ---- COPY_ON_WRITE 回退实现（与 Wave 11A 行为 100% 一致） ----

    private static List<MvccEntry> appendSortedLegacy(List<MvccEntry> list, MvccEntry added) {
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

    private static List<MvccEntry> removeByCommitTsLegacy(List<MvccEntry> list,
                                                          long commitTS,
                                                          List<byte[]> removedPhysical) {
        List<MvccEntry> updated = null;
        for (int i = 0; i < list.size(); i++) {
            MvccEntry entry = list.get(i);
            if (entry.commitTS() == commitTS) {
                removedPhysical.add(MvccKey.encode(entry.keyBytes(), entry.startTS(),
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
    }

    private static List<MvccEntry> removeDoomedLegacy(List<MvccEntry> current,
                                                      Set<Long> doomed,
                                                      boolean guardLatestVisible,
                                                      List<byte[]> physicalKeys) {
        int latestVisibleIdx = -1;
        if (guardLatestVisible) {
            for (int i = current.size() - 1; i >= 0; i--) {
                if (current.get(i).isVisible()) {
                    latestVisibleIdx = i;
                    break;
                }
            }
        }
        List<MvccEntry> updated = null;
        for (int i = 0; i < current.size(); i++) {
            MvccEntry existing = current.get(i);
            boolean removable = doomed.contains(existing.commitTS())
                    && (!guardLatestVisible || (existing.isVisible() && i != latestVisibleIdx));
            if (removable) {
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
    }
}
