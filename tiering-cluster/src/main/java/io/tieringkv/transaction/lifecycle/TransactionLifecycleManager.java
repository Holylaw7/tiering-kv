package io.tieringkv.transaction.lifecycle;

import io.tieringkv.mvcc.Transaction;
import io.tieringkv.transaction.metadata.TransactionMetadataService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 事务生命周期管理（ADR-0088）：ACTIVE → PREWRITE → COMMITTED /
 * ROLLED_BACK / EXPIRED；支持 TTL 与心跳续约。
 */
public final class TransactionLifecycleManager {

    public static final class TxnHandle {
        private final Transaction txn;
        private final long startTimeMillis;
        private volatile long lastHeartbeatMillis;
        private final long ttlMillis;
        private final long maxDurationMillis;
        private volatile TxnLifecycleState state;

        private TxnHandle(Transaction txn, long startTimeMillis,
                          long lastHeartbeatMillis, long ttlMillis,
                          long maxDurationMillis, TxnLifecycleState state) {
            this.txn = txn;
            this.startTimeMillis = startTimeMillis;
            this.lastHeartbeatMillis = lastHeartbeatMillis;
            this.ttlMillis = ttlMillis;
            this.maxDurationMillis = maxDurationMillis;
            this.state = state;
        }

        public Transaction txn() {
            return txn;
        }

        public long startTimeMillis() {
            return startTimeMillis;
        }

        public long lastHeartbeatMillis() {
            return lastHeartbeatMillis;
        }

        public long ttlMillis() {
            return ttlMillis;
        }

        public long maxDurationMillis() {
            return maxDurationMillis;
        }

        public TxnLifecycleState state() {
            return state;
        }
    }

    /** 默认保留最近终态生命周期句柄数，防止长期高吞吐运行堆内存无界膨胀（ADR-0394）。 */
    public static final int DEFAULT_MAX_TERMINAL_HISTORY = 4_096;

    private final Map<String, TxnHandle> activeTxns = new ConcurrentHashMap<>();
    private final Map<String, TxnHandle> terminalTxns = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> terminalOrder = new ConcurrentLinkedQueue<>();
    private final AtomicInteger terminalCount = new AtomicInteger();
    private final int maxTerminalHistory;
    private final TransactionMetadataService metadata;

    public TransactionLifecycleManager() {
        this(null, DEFAULT_MAX_TERMINAL_HISTORY);
    }

    public TransactionLifecycleManager(TransactionMetadataService metadata) {
        this(metadata, DEFAULT_MAX_TERMINAL_HISTORY);
    }

    public TransactionLifecycleManager(TransactionMetadataService metadata,
                                       int maxTerminalHistory) {
        this.metadata = metadata;
        this.maxTerminalHistory = Math.max(1, maxTerminalHistory);
    }

    public TxnHandle begin(Transaction txn, long ttlMillis,
                           long maxDurationMillis) {
        long now = System.currentTimeMillis();
        TxnHandle handle = new TxnHandle(txn, now, now, ttlMillis,
                maxDurationMillis, TxnLifecycleState.ACTIVE);
        activeTxns.put(txn.txnId(), handle);
        terminalTxns.remove(txn.txnId());
        persist(txn.txnId(), txn.startTS(), TxnLifecycleState.ACTIVE,
                now + ttlMillis);
        return handle;
    }

    public void markPrewrite(String txnId) {
        TxnHandle handle = activeTxns.get(txnId);
        if (handle != null) {
            handle.state = TxnLifecycleState.PREWRITE;
        }
        persist(txnId, handle == null ? 0 : handle.txn().startTS(),
                TxnLifecycleState.PREWRITE,
                handle == null ? 0 : handle.lastHeartbeatMillis()
                        + handle.ttlMillis());
    }

    public void markCommitted(String txnId) {
        TxnHandle handle = transitionToTerminal(txnId, TxnLifecycleState.COMMITTED);
        persistTerminal(txnId, handle, TxnLifecycleState.COMMITTED);
    }

    public void markRolledBack(String txnId) {
        TxnHandle handle = transitionToTerminal(txnId, TxnLifecycleState.ROLLED_BACK);
        persistTerminal(txnId, handle, TxnLifecycleState.ROLLED_BACK);
    }

    public void markExpired(String txnId) {
        TxnHandle handle = transitionToTerminal(txnId, TxnLifecycleState.EXPIRED);
        persistTerminal(txnId, handle, TxnLifecycleState.EXPIRED);
    }

    public void heartbeat(String txnId, long nowMillis) {
        TxnHandle handle = activeTxns.get(txnId);
        if (handle != null) {
            handle.lastHeartbeatMillis = nowMillis;
            persist(handle.txn().txnId(), handle.txn().startTS(),
                    handle.state(), nowMillis + handle.ttlMillis());
        }
    }

    /** 从元数据 Raft 恢复生命周期（ADR-0091）：重建句柄并 abort 过期。 */
    public int recoverFromMetadata(long ttlMillis, long maxDurationMillis) {
        int restored = 0;
        if (metadata == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        for (TxnLifecycleRecord record : metadata.lifecycleSnapshot().values()) {
            if (record.state() == TxnLifecycleState.COMMITTED
                    || record.state() == TxnLifecycleState.ROLLED_BACK
                    || record.state() == TxnLifecycleState.EXPIRED) {
                continue;
            }
            Transaction txn = new Transaction(record.txnId(), record.startTS());
            TxnHandle handle = new TxnHandle(txn, record.startTS(),
                    now, ttlMillis, maxDurationMillis, record.state());
            if (record.expireAtMillis() < now) {
                handle.state = TxnLifecycleState.EXPIRED;
                recordTerminal(record.txnId(), handle);
            } else {
                activeTxns.put(record.txnId(), handle);
            }
            restored++;
        }
        return restored;
    }

    public TxnHandle get(String txnId) {
        TxnHandle active = activeTxns.get(txnId);
        return active != null ? active : terminalTxns.get(txnId);
    }

    public int activeCount() {
        return activeTxns.size();
    }

    public int preparedCount() {
        int count = 0;
        for (TxnHandle handle : activeTxns.values()) {
            if (handle.state() == TxnLifecycleState.PREWRITE) {
                count++;
            }
        }
        return count;
    }

    /** 超过 TTL（无心跳）或超过最大时长的活跃事务（仅扫描活跃表，O(active)）。 */
    public List<TxnHandle> expiredCandidates(long nowMillis) {
        List<TxnHandle> expired = new ArrayList<>();
        for (TxnHandle handle : activeTxns.values()) {
            if (handle.state() != TxnLifecycleState.ACTIVE
                    && handle.state() != TxnLifecycleState.PREWRITE) {
                continue;
            }
            boolean ttlExpired = nowMillis - handle.lastHeartbeatMillis()
                    > handle.ttlMillis();
            boolean durationExpired = nowMillis - handle.startTimeMillis()
                    > handle.maxDurationMillis();
            if (ttlExpired || durationExpired) {
                expired.add(handle);
            }
        }
        return expired;
    }

    public int size() {
        return activeTxns.size() + terminalTxns.size();
    }

    private TxnHandle transitionToTerminal(String txnId, TxnLifecycleState state) {
        TxnHandle handle = activeTxns.remove(txnId);
        if (handle == null) {
            handle = terminalTxns.get(txnId);
            if (handle != null) {
                handle.state = state;
            }
            return handle;
        }
        handle.state = state;
        recordTerminal(txnId, handle);
        return handle;
    }

    private void recordTerminal(String txnId, TxnHandle handle) {
        TxnHandle prev = terminalTxns.put(txnId, handle);
        if (prev == null) {
            terminalOrder.add(txnId);
            if (terminalCount.incrementAndGet() > maxTerminalHistory) {
                evictExcessTerminal();
            }
        }
    }

    private void evictExcessTerminal() {
        while (terminalCount.get() > maxTerminalHistory) {
            String evicted = terminalOrder.poll();
            if (evicted == null) {
                break;
            }
            terminalCount.decrementAndGet();
            terminalTxns.remove(evicted);
        }
    }

    private void persist(String txnId, long startTS,
                         TxnLifecycleState state, long expireAtMillis) {
        if (metadata != null) {
            try {
                metadata.recordLifecycle(txnId, startTS, state,
                        expireAtMillis).join();
            } catch (RuntimeException ignored) {
                // 生命周期持久化尽力而为；内存状态仍可用
            }
        }
    }

    private void persistTerminal(String txnId, TxnHandle handle,
                                 TxnLifecycleState state) {
        if (handle != null) {
            persist(txnId, handle.txn().startTS(), state,
                    System.currentTimeMillis() + handle.ttlMillis());
        }
    }
}
