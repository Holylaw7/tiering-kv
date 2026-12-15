package io.tieringkv.transaction.participant;

import io.tieringkv.mvcc.CommitExecutor;
import io.tieringkv.mvcc.LockRecord;
import io.tieringkv.mvcc.LockTable;
import io.tieringkv.mvcc.LockType;
import io.tieringkv.mvcc.MvccStorageEngine;
import io.tieringkv.mvcc.PersistentTxnJournal;
import io.tieringkv.mvcc.PrewriteExecutor;
import io.tieringkv.mvcc.RollbackExecutor;
import io.tieringkv.mvcc.TxnStateRecord;
import io.tieringkv.mvcc.WriteType;
import io.tieringkv.transaction.rpc.TxnMessages;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Region 事务参与者（ADR-0083）：状态机 LOCKED → PREPARED → COMMITTED /
 * ROLLED_BACK；全部 RPC 幂等（重试/恢复安全）。
 */
public final class TransactionParticipant {

    @FunctionalInterface
    public interface CheckpointAction {
        int execute(Map<byte[], byte[]> snapshot) throws java.io.IOException;
    }

    /** Safe-TS 一致快照落盘与可选 S3 归档回调（Wave 7A / ADR-0386）。 */
    @FunctionalInterface
    public interface SafeCheckpointAction {
        TxnMessages.CheckpointReceipt execute(String snapshotId,
                                              long safeTs,
                                              Map<byte[], byte[]> snapshot,
                                              boolean archiveToS3) throws java.io.IOException;
    }

    /** Per-Region 已提交事务日志持久化回调（Wave 7B / ADR-0387）：仅在首次真正提交时调用。 */
    @FunctionalInterface
    public interface CommitLogListener {
        void onCommit(String txnId,
                      long startTS,
                      long commitTS,
                      List<String> involvedRegions,
                      List<TxnMessages.Mutation> mutations) throws java.io.IOException;
    }

    /** Per-Region PITR 提交日志封口与归档刷新回调（Wave 7B / ADR-0387）。 */
    @FunctionalInterface
    public interface PitrFlushAction {
        String flush() throws java.io.IOException;
    }

    /** 默认保留最近终态事务数（防止长期运行 OOM，同时保留足够幂等重试窗口）。 */
    public static final int DEFAULT_MAX_TERMINAL_STATES = 65_536;
    private static final int TXN_LOCK_STRIPES = 1024;

    private final String regionId;
    private final MvccStorageEngine engine;
    private final LockTable locks;
    private final long lockTtlMillis;
    private final PersistentTxnJournal journal;
    private final CheckpointAction checkpointAction;
    private final SafeCheckpointAction safeCheckpointAction;
    private final CommitLogListener commitLogListener;
    private final PitrFlushAction pitrFlushAction;
    private final int maxTerminalStates;
    private final Map<String, TxnMessages.ParticipantState> states =
            new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> terminalOrder =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger terminalStateCount = new AtomicInteger();
    private final Object[] txnLockStripes = createLockStripes();
    private final AtomicInteger activeCheckpointCount = new AtomicInteger();
    private final AtomicLong maxCommittedTs = new AtomicLong();
    /**
     * Dekker Safe-TS 内存栅栏（Wave 10B / ADR-0395 红线 ①）：
     * {@code checkpoint(safeTs)} 先推进本字段再等 {@link LockTable} 排空；
     * {@code commit1pc(ts)} 先插入 {@link LockTable} 再校验 {@code ts > maxCheckpointSafeTs}，
     * 彻底杜绝 1PC 与 Safe-TS 快照/PITR 的静默丢数竞态。
     */
    private final AtomicLong maxCheckpointSafeTs = new AtomicLong();

    public TransactionParticipant(String regionId, MvccStorageEngine engine,
                                  LockTable locks, long lockTtlMillis) {
        this(regionId, engine, locks, lockTtlMillis, null, null, null);
    }

    public TransactionParticipant(String regionId, MvccStorageEngine engine,
                                  LockTable locks, long lockTtlMillis,
                                  PersistentTxnJournal journal) {
        this(regionId, engine, locks, lockTtlMillis, journal, null, null);
    }

    public TransactionParticipant(String regionId, MvccStorageEngine engine,
                                  LockTable locks, long lockTtlMillis,
                                  PersistentTxnJournal journal,
                                  CheckpointAction checkpointAction) {
        this(regionId, engine, locks, lockTtlMillis, journal, checkpointAction, null);
    }

    public TransactionParticipant(String regionId, MvccStorageEngine engine,
                                  LockTable locks, long lockTtlMillis,
                                  PersistentTxnJournal journal,
                                  CheckpointAction checkpointAction,
                                  SafeCheckpointAction safeCheckpointAction) {
        this(regionId, engine, locks, lockTtlMillis, journal,
                checkpointAction, safeCheckpointAction, null, null);
    }

    public TransactionParticipant(String regionId, MvccStorageEngine engine,
                                  LockTable locks, long lockTtlMillis,
                                  PersistentTxnJournal journal,
                                  CheckpointAction checkpointAction,
                                  SafeCheckpointAction safeCheckpointAction,
                                  CommitLogListener commitLogListener,
                                  PitrFlushAction pitrFlushAction) {
        this(regionId, engine, locks, lockTtlMillis, journal,
                checkpointAction, safeCheckpointAction, commitLogListener,
                pitrFlushAction, DEFAULT_MAX_TERMINAL_STATES);
    }

    public TransactionParticipant(String regionId, MvccStorageEngine engine,
                                  LockTable locks, long lockTtlMillis,
                                  PersistentTxnJournal journal,
                                  CheckpointAction checkpointAction,
                                  SafeCheckpointAction safeCheckpointAction,
                                  CommitLogListener commitLogListener,
                                  PitrFlushAction pitrFlushAction,
                                  int maxTerminalStates) {
        this.regionId = regionId;
        this.engine = engine;
        this.locks = locks;
        this.lockTtlMillis = lockTtlMillis;
        this.journal = journal;
        this.checkpointAction = checkpointAction;
        this.safeCheckpointAction = safeCheckpointAction;
        this.commitLogListener = commitLogListener;
        this.pitrFlushAction = pitrFlushAction;
        this.maxTerminalStates = Math.max(1, maxTerminalStates);
    }

    private static Object[] createLockStripes() {
        Object[] stripes = new Object[TXN_LOCK_STRIPES];
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    public String regionId() {
        return regionId;
    }

    public MvccStorageEngine engine() {
        return engine;
    }

    public LockTable locks() {
        return locks;
    }

    public TxnMessages.ParticipantState state(String txnId) {
        return states.getOrDefault(txnId, null);
    }

    /** 当前内存跟踪的事务状态总数（用于观测与有界内存验证）。 */
    public int trackedStateCount() {
        return states.size();
    }

    /** 当前是否存在活跃 Safe-TS 快照（供 MVCC GC 安全避让）。 */
    public boolean hasActiveCheckpoint() {
        return activeCheckpointCount.get() > 0;
    }

    /** 已观测到的最大提交时间戳（供 MVCC GC 计算安全点）。 */
    public long maxCommittedTs() {
        return maxCommittedTs.get();
    }

    /** 当前已推进的 Safe-TS 快照栅栏上限（Wave 10B / ADR-0395）。 */
    public long maxCheckpointSafeTs() {
        return maxCheckpointSafeTs.get();
    }

    /** PREWRITE：写锁 + provisional；重复/已完成幂等。 */
    public TxnMessages.Response prewrite(TxnMessages.Prewrite request) {
        synchronized (txnLock(request.txnId())) {
            return prewriteLocked(request);
        }
    }

    private TxnMessages.Response prewriteLocked(
            TxnMessages.Prewrite request) {
        TxnMessages.ParticipantState current = states.get(request.txnId());
        if (current == TxnMessages.ParticipantState.COMMITTED
                || current == TxnMessages.ParticipantState.ROLLED_BACK) {
            return TxnMessages.Response.already();
        }
        try {
            PrewriteExecutor prewrite = new PrewriteExecutor();
            long now = System.currentTimeMillis();
            for (TxnMessages.Mutation mutation : request.mutations()) {
                LockRecord existing = locks.check(mutation.key());
                if (existing != null) {
                    if (existing.txnId().equals(request.txnId())) {
                        continue; // 部分 prewrite 后重试：跳过已锁定 key
                    }
                    if (existing.expired(now)) {
                        return TxnMessages.Response.conflict("expired lock held by "
                                + existing.txnId() + " startTS=" + existing.startTS());
                    }
                    return TxnMessages.Response.conflict("lock held by " + existing.txnId());
                }
                prewrite.prewrite(engine, locks, mutation.key(),
                        mutation.value(), mutation.deleted(), request.txnId(),
                        request.primary(), request.startTS(), lockTtlMillis,
                        now, java.util.Set.of());
            }
            states.put(request.txnId(), TxnMessages.ParticipantState.LOCKED);
            journal(TxnStateRecord.State.PREWRITE, request.txnId(),
                    request.startTS(), 0, request.primary(),
                    request.mutations());
            return TxnMessages.Response.ok();
        } catch (RuntimeException e) {
            return TxnMessages.Response.conflict(e.getMessage());
        }
    }

    /** COMMIT：写 WriteRecord + 释放锁；无锁但已提交 → 幂等成功。 */
    public TxnMessages.Response commit(TxnMessages.Commit request) {
        synchronized (txnLock(request.txnId())) {
            return commitLocked(request);
        }
    }

    private TxnMessages.Response commitLocked(TxnMessages.Commit request) {
        if (states.get(request.txnId())
                == TxnMessages.ParticipantState.COMMITTED) {
            return TxnMessages.Response.already();
        }
        if (states.get(request.txnId())
                == TxnMessages.ParticipantState.ROLLED_BACK) {
            return TxnMessages.Response.conflict("rolled back");
        }
        try {
            List<TxnMessages.Mutation> mutations = request.mutations();
            List<TxnMessages.Mutation> lockedMutations = new ArrayList<>(mutations.size());
            for (int i = 0; i < mutations.size(); i++) {
                TxnMessages.Mutation mutation = mutations.get(i);
                LockRecord lock = locks.check(mutation.key());
                if (lock != null && lock.txnId().equals(request.txnId())) {
                    lockedMutations.add(mutation);
                }
            }
            boolean any = !lockedMutations.isEmpty();
            // ADR-0395 红线 ②：严格 WAL-before-Apply —— 持锁期间先完成 RegionCommitLog 落盘，
            // 若 ENOSPC/EROFS 失败则绝不污染内存 MvccStorageEngine 且保留锁供恢复。
            if (any && commitLogListener != null) {
                List<String> involved = request.involvedRegions().isEmpty()
                        ? List.of(regionId) : request.involvedRegions();
                commitLogListener.onCommit(request.txnId(), request.startTS(),
                        request.commitTS(), involved, mutations);
            }
            if (any) {
                CommitExecutor commit = new CommitExecutor();
                for (int i = 0; i < lockedMutations.size(); i++) {
                    TxnMessages.Mutation mutation = lockedMutations.get(i);
                    commit.commit(engine, locks, mutation.key(),
                            mutation.value(), mutation.deleted(), request.txnId(),
                            request.startTS(), request.commitTS());
                }
            }
            maxCommittedTs.accumulateAndGet(request.commitTS(), Math::max);
            recordTerminalState(request.txnId(),
                    TxnMessages.ParticipantState.COMMITTED);
            journal(TxnStateRecord.State.COMMIT, request.txnId(),
                    request.startTS(), request.commitTS(), request.primary(),
                    mutations);
            return any ? TxnMessages.Response.ok()
                    : TxnMessages.Response.already();
        } catch (java.io.IOException | RuntimeException e) {
            return TxnMessages.Response.error(e.getMessage());
        }
    }

    /**
     * 单 Region 1PC 原子提交（Wave 10B / ADR-0395）：
     * <ol>
     *   <li>按键无符号字典序排重加锁，与并发跨 Region 2PC 严格互斥；</li>
     *   <li>Dekker 栅栏校验 {@code ts > maxCheckpointSafeTs}，不满足返回 {@code STALE_TS_RETRY}；</li>
     *   <li>零拷贝写写冲突校验；</li>
     *   <li>持锁期间先落盘 {@link CommitLogListener}（WAL-before-Apply），成功后再发布 MVCC 可见版本并释放锁。</li>
     * </ol>
     */
    public TxnMessages.Response commit1pc(TxnMessages.Commit1Pc request) {
        synchronized (txnLock(request.txnId())) {
            return commit1pcLocked(request);
        }
    }

    private TxnMessages.Response commit1pcLocked(TxnMessages.Commit1Pc request) {
        TxnMessages.ParticipantState current = states.get(request.txnId());
        if (current == TxnMessages.ParticipantState.COMMITTED) {
            return TxnMessages.Response.already();
        }
        if (current == TxnMessages.ParticipantState.ROLLED_BACK) {
            return TxnMessages.Response.conflict("rolled back");
        }
        List<TxnMessages.Mutation> raw = request.mutations();
        if (raw.isEmpty()) {
            return TxnMessages.Response.ok();
        }
        List<TxnMessages.Mutation> ordered;
        if (raw.size() == 1) {
            ordered = raw;
        } else {
            TreeMap<byte[], TxnMessages.Mutation> sorted =
                    new TreeMap<>(Arrays::compareUnsigned);
            for (int i = 0; i < raw.size(); i++) {
                TxnMessages.Mutation m = raw.get(i);
                sorted.put(m.key(), m);
            }
            ordered = new ArrayList<>(sorted.values());
        }
        byte[] primary = ordered.get(0).key();
        long ts = request.ts();
        long now = System.currentTimeMillis();
        List<byte[]> acquiredKeys = new ArrayList<>(ordered.size());
        try {
            // 1. 按字典序加锁（与并发 2PC PREWRITE 严格互斥，防死锁）
            for (int i = 0; i < ordered.size(); i++) {
                byte[] key = ordered.get(i).key();
                LockRecord lock = new LockRecord(key, request.txnId(), primary,
                        ts, lockTtlMillis, LockType.WRITE, now);
                if (!locks.acquire(key, lock)) {
                    LockRecord holder = locks.check(key);
                    if (holder != null && holder.expired(now)) {
                        return TxnMessages.Response.conflict("expired lock held by "
                                + holder.txnId() + " startTS=" + holder.startTS());
                    }
                    return TxnMessages.Response.conflict("lock held by "
                            + (holder == null ? "concurrent txn" : holder.txnId()));
                }
                acquiredKeys.add(key);
            }
            // 2. Dekker Safe-TS 栅栏（红线 ①）：先写 LockTable，再读 maxCheckpointSafeTs
            long fence = maxCheckpointSafeTs.get();
            if (ts <= fence) {
                return TxnMessages.Response.staleTsRetry(
                        "ts=" + ts + " <= maxCheckpointSafeTs=" + fence);
            }
            // 3. 写写冲突校验（防覆盖更大 commitTS 的并发已提交事务）
            for (int i = 0; i < ordered.size(); i++) {
                long latestCommit = engine.latestVisibleCommitTs(ordered.get(i).key());
                if (latestCommit >= ts) {
                    return TxnMessages.Response.conflict(
                            "write conflict on key at " + latestCommit);
                }
            }
            // 4. 红线 ②：严格 WAL-before-Apply（持锁期间先落盘 RegionCommitLog，失败绝不改 MVCC）
            if (commitLogListener != null) {
                commitLogListener.onCommit(request.txnId(), ts, ts,
                        List.of(regionId), ordered);
            }
            // 5. 落盘成功后再发布内存可见版本
            for (int i = 0; i < ordered.size(); i++) {
                TxnMessages.Mutation m = ordered.get(i);
                engine.putVersion(m.key(), m.value(), ts, ts,
                        m.deleted() ? WriteType.DELETE : WriteType.PUT);
            }
            maxCommittedTs.accumulateAndGet(ts, Math::max);
            recordTerminalState(request.txnId(),
                    TxnMessages.ParticipantState.COMMITTED);
            journal(TxnStateRecord.State.COMMIT, request.txnId(),
                    ts, ts, primary, ordered);
            return TxnMessages.Response.ok();
        } catch (java.io.IOException | RuntimeException e) {
            return TxnMessages.Response.error(e.getMessage());
        } finally {
            for (int i = 0; i < acquiredKeys.size(); i++) {
                locks.release(acquiredKeys.get(i), request.txnId());
            }
        }
    }

    /** ROLLBACK：清理锁与 provisional；幂等。 */
    public TxnMessages.Response rollback(TxnMessages.Rollback request) {
        synchronized (txnLock(request.txnId())) {
            return rollbackLocked(request);
        }
    }

    private TxnMessages.Response rollbackLocked(
            TxnMessages.Rollback request) {
        TxnMessages.ParticipantState current = states.get(request.txnId());
        if (current == TxnMessages.ParticipantState.COMMITTED
                || current == TxnMessages.ParticipantState.ROLLED_BACK) {
            return TxnMessages.Response.already();
        }
        try {
            RollbackExecutor rollback = new RollbackExecutor();
            for (Map.Entry<io.tieringkv.mvcc.ByteKey, LockRecord> entry
                    : locks.snapshot().entrySet()) {
                LockRecord lock = entry.getValue();
                if (lock.txnId().equals(request.txnId())) {
                    rollback.rollback(engine, locks, lock.key(),
                            request.txnId(), lock.startTS());
                }
            }
            recordTerminalState(request.txnId(),
                    TxnMessages.ParticipantState.ROLLED_BACK);
            journal(TxnStateRecord.State.ROLLBACK, request.txnId(),
                    request.startTS(), 0, request.primary(), List.of());
            return TxnMessages.Response.ok();
        } catch (RuntimeException e) {
            return TxnMessages.Response.error(e.getMessage());
        }
    }

    /** HEARTBEAT：刷新锁 TTL，防止超时回滚误杀活跃事务。 */
    public TxnMessages.Response heartbeat(TxnMessages.Heartbeat request) {
        long now = System.currentTimeMillis();
        boolean any = false;
        for (Map.Entry<io.tieringkv.mvcc.ByteKey, LockRecord> entry
                : locks.snapshot().entrySet()) {
            LockRecord lock = entry.getValue();
            if (lock.txnId().equals(request.txnId())) {
                locks.refresh(lock.key(), request.txnId(), now,
                        request.ttlMillis());
                any = true;
            }
        }
        return any ? TxnMessages.Response.ok()
                : TxnMessages.Response.already();
    }

    /** CHECK_TXN_STATUS（ADR-0092）：返回本 participant 记录的事务状态。 */
    public TxnMessages.Response checkStatus(String txnId) {
        TxnMessages.ParticipantState state = states.get(txnId);
        return state == null
                ? TxnMessages.Response.error("UNKNOWN")
                : new TxnMessages.Response(TxnMessages.Status.OK,
                state.name());
    }

    /** RESOLVE_LOCK（ADR-0092）：按本地状态补完 commit 或回滚（幂等）。 */
    public TxnMessages.Response resolveLock(TxnMessages.Commit commit,
                                            boolean rollbackDecision) {
        if (rollbackDecision) {
            return rollback(new TxnMessages.Rollback(commit.txnId(),
                    commit.startTS(), commit.primary()));
        }
        return commit(commit);
    }

    /** TXN_GET（Wave 11A / ADR-0399）：读最新已提交原始字节值（二进制无损、区分空串与 null）。 */
    public byte[] getRaw(byte[] key) {
        return engine.latestValue(key);
    }

    /** TXN_GET 只读零拷贝内部路径（Wave 11B Round 2）：仅供 RPC 编码器立即序列化，禁止修改返回数组。 */
    public byte[] getRawReadOnly(byte[] key) {
        return engine.latestValueReadOnly(key);
    }

    /** TXN_GET（兼容旧 UTF-8 响应签名）：读最新已提交值。 */
    public TxnMessages.Response get(byte[] key) {
        byte[] value = engine.latestValue(key);
        return value == null
                ? new TxnMessages.Response(TxnMessages.Status.ALREADY, "")
                : new TxnMessages.Response(TxnMessages.Status.OK,
                new String(value, java.nio.charset.StandardCharsets.UTF_8));
    }

    /** TXN_SCAN：返回本 Region 全部已提交存活键值（供网关 SCAN / DBSIZE 汇聚）。 */
    public List<TxnMessages.ScanEntry> scan() {
        Map<byte[], byte[]> live = engine.scan(null, null, Long.MAX_VALUE);
        List<TxnMessages.ScanEntry> entries = new ArrayList<>(live.size());
        for (Map.Entry<byte[], byte[]> entry : live.entrySet()) {
            entries.add(new TxnMessages.ScanEntry(entry.getKey(), entry.getValue()));
        }
        return entries;
    }

    /** TXN_CHECKPOINT（兼容旧无参调用）：以无界时间戳落盘。 */
    public TxnMessages.Response checkpoint() {
        return checkpoint(TxnMessages.CheckpointRequest.legacyUnbounded());
    }

    /**
     * TXN_CHECKPOINT（Wave 7A / ADR-0386）：
     * <ol>
     *   <li>若 {@code safeTs < Long.MAX_VALUE}，有界等待 {@link LockTable} 中所有
     *       {@code startTS <= safeTs} 的在途锁排空（不阻塞 {@code startTS > safeTs} 的新写）；
     *       超时未排空则 Fail-Closed 返回 {@code LOCK_WAIT_TIMEOUT}，绝不产出撕裂快照；</li>
     *   <li>在 {@code safeTs} 执行 MVCC 一致扫描 {@code engine.scan(null, null, safeTs)}；</li>
     *   <li>调用 {@link SafeCheckpointAction} 原子写 {@code TKVS v2} 并按需流式归档至 S3。</li>
     * </ol>
     */
    public TxnMessages.Response checkpoint(TxnMessages.CheckpointRequest request) {
        activeCheckpointCount.incrementAndGet();
        try {
            return executeCheckpoint(request);
        } finally {
            activeCheckpointCount.decrementAndGet();
        }
    }

    private TxnMessages.Response executeCheckpoint(TxnMessages.CheckpointRequest request) {
        TxnMessages.CheckpointRequest req = request == null
                ? TxnMessages.CheckpointRequest.legacyUnbounded() : request;
        long safeTs = req.safeTs();
        if (safeTs < Long.MAX_VALUE) {
            // Dekker 栅栏（ADR-0395 红线 ①）：先原子推进 maxCheckpointSafeTs，再等待全部在途锁排空
            maxCheckpointSafeTs.accumulateAndGet(safeTs, Math::max);
            long waitMillis = req.lockWaitTimeoutMillis() > 0L ? req.lockWaitTimeoutMillis() : 5_000L;
            long deadline = System.nanoTime() + waitMillis * 1_000_000L;
            while (hasBlockingLockAtOrBefore(safeTs)) {
                if (System.nanoTime() >= deadline) {
                    LockRecord expired = findExpiredBlockingLockAtOrBefore(
                            safeTs, System.currentTimeMillis());
                    String expiredHint = expired == null ? ""
                            : " expiredTxn=" + expired.txnId() + " startTS=" + expired.startTS();
                    return TxnMessages.Response.error(
                            "LOCK_WAIT_TIMEOUT: active lock with startTS <= safeTs=" + safeTs
                                    + " on region=" + regionId + expiredHint);
                }
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return TxnMessages.Response.error("checkpoint interrupted while draining safeTs locks");
                }
            }
        }
        Map<byte[], byte[]> live = engine.scan(null, null, safeTs);
        if (safeCheckpointAction != null) {
            try {
                TxnMessages.CheckpointReceipt receipt = safeCheckpointAction.execute(
                        req.snapshotId(), safeTs, live, req.archiveToS3());
                return new TxnMessages.Response(TxnMessages.Status.OK,
                        io.tieringkv.transaction.rpc.TxnRpcCodec.encodeCheckpointReceiptMessage(receipt));
            } catch (java.io.IOException | RuntimeException ex) {
                String msg = ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                return TxnMessages.Response.error("checkpoint failed: " + msg);
            }
        }
        if (checkpointAction == null) {
            return new TxnMessages.Response(TxnMessages.Status.OK,
                    "entries=" + live.size());
        }
        try {
            int written = checkpointAction.execute(live);
            return new TxnMessages.Response(TxnMessages.Status.OK,
                    "entries=" + written);
        } catch (java.io.IOException | RuntimeException ex) {
            String msg = ex.getMessage() == null
                    ? ex.getClass().getSimpleName() : ex.getMessage();
            return TxnMessages.Response.error("checkpoint failed: " + msg);
        }
    }

    /** TXN_PITR_FLUSH（Wave 7B / ADR-0387）：封口并同步归档增量提交日志。 */
    public TxnMessages.Response pitrFlush() {
        if (pitrFlushAction == null) {
            return new TxnMessages.Response(TxnMessages.Status.OK,
                    "regionId=" + regionId + "\narchived=0\nmaxCommitTs=0");
        }
        try {
            String summary = pitrFlushAction.flush();
            return new TxnMessages.Response(TxnMessages.Status.OK,
                    summary == null ? "" : summary);
        } catch (java.io.IOException | RuntimeException ex) {
            String msg = ex.getMessage() == null
                    ? ex.getClass().getSimpleName() : ex.getMessage();
            return TxnMessages.Response.error("pitr flush failed: " + msg);
        }
    }

    /** 是否存在可能影响 {@code safeTs} 切面的活跃锁（{@code lock.startTS() <= safeTs}）。 */
    public boolean hasBlockingLockAtOrBefore(long safeTs) {
        for (LockRecord lock : locks.snapshot().values()) {
            if (lock.startTS() <= safeTs) {
                return true;
            }
        }
        return false;
    }

    private LockRecord findExpiredBlockingLockAtOrBefore(long safeTs, long nowMillis) {
        for (LockRecord lock : locks.snapshot().values()) {
            if (lock.startTS() <= safeTs && lock.expired(nowMillis)) {
                return lock;
            }
        }
        return null;
    }

    private void journal(TxnStateRecord.State state, String txnId,
                         long startTS, long commitTS, byte[] primary,
                         List<TxnMessages.Mutation> mutations) {
        if (journal == null) {
            return;
        }
        List<TxnStateRecord.Mutation> converted = new ArrayList<>();
        for (TxnMessages.Mutation mutation : mutations) {
            converted.add(new TxnStateRecord.Mutation(mutation.key(),
                    mutation.value(), mutation.deleted()));
        }
        journal.recordState(new TxnStateRecord(txnId, state, startTS,
                commitTS, primary, converted))
                .exceptionally(error -> null).join();
    }

    private void recordTerminalState(String txnId,
                                     TxnMessages.ParticipantState state) {
        TxnMessages.ParticipantState prev = states.put(txnId, state);
        boolean wasTerminal = prev == TxnMessages.ParticipantState.COMMITTED
                || prev == TxnMessages.ParticipantState.ROLLED_BACK;
        if (!wasTerminal) {
            terminalOrder.add(txnId);
            if (terminalStateCount.incrementAndGet() > maxTerminalStates) {
                evictExcessTerminalStates();
            }
        }
    }

    private void evictExcessTerminalStates() {
        while (terminalStateCount.get() > maxTerminalStates) {
            String evicted = terminalOrder.poll();
            if (evicted == null) {
                break;
            }
            terminalStateCount.decrementAndGet();
            states.computeIfPresent(evicted, (id, st) ->
                    (st == TxnMessages.ParticipantState.COMMITTED
                            || st == TxnMessages.ParticipantState.ROLLED_BACK)
                            ? null : st);
        }
    }

    private Object txnLock(String txnId) {
        int hash = txnId == null ? 0 : txnId.hashCode();
        return txnLockStripes[(hash & 0x7fffffff) & (TXN_LOCK_STRIPES - 1)];
    }
}
