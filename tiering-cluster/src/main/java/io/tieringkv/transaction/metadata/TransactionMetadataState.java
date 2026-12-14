package io.tieringkv.transaction.metadata;

import io.tieringkv.transaction.lifecycle.TxnLifecycleRecord;
import io.tieringkv.transaction.lifecycle.TxnLifecycleState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全局事务状态（ADR-0084 + ADR-0394 + Wave 10E ADR-0398）：应用 Raft/元数据命令并支持恢复查询；
 * 终态记录（COMMITTED / ROLLED_BACK / EXPIRED）按 FIFO 有界淘汰，活跃事务永不淘汰；
 * Presumed Abort 中止墓碑维护独立有界集合，不受正常 {@code COMMITTED} 淘汰窗驱逐，严防迟到 {@code DECIDE_COMMIT} 脑裂。
 */
public final class TransactionMetadataState {

    /** 默认保留最近终态事务元数据条目上限，防止长期高并发运行 OOM。 */
    public static final int DEFAULT_MAX_TERMINAL_ENTRIES = 16_384;
    /** 独立中止墓碑保留上限（防迟到 DECIDE_COMMIT 脑裂，ADR-0398 红线 1）。 */
    public static final int DEFAULT_MAX_ABORTED_TOMBSTONES = 16_384;

    private final int maxTerminalEntries;
    private final int maxAbortedTombstones;
    private final Map<String, TxnMetaEntry> entries = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> terminalEntryOrder =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger terminalEntryCount = new AtomicInteger();

    private final Set<String> abortedTombstones = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<String> abortedTombstoneOrder =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger abortedTombstoneCount = new AtomicInteger();

    private final Map<String, TxnLifecycleRecord> lifecycle =
            new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> terminalLifecycleOrder =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger terminalLifecycleCount = new AtomicInteger();

    public TransactionMetadataState() {
        this(DEFAULT_MAX_TERMINAL_ENTRIES, DEFAULT_MAX_ABORTED_TOMBSTONES);
    }

    public TransactionMetadataState(int maxTerminalEntries) {
        this(maxTerminalEntries, DEFAULT_MAX_ABORTED_TOMBSTONES);
    }

    public TransactionMetadataState(int maxTerminalEntries, int maxAbortedTombstones) {
        this.maxTerminalEntries = Math.max(1, maxTerminalEntries);
        this.maxAbortedTombstones = Math.max(1, maxAbortedTombstones);
    }

    /** 事务是否已落盘中止墓碑（用于拦截迟到 DECIDE_COMMIT，ADR-0398 红线 1）。 */
    public boolean isAborted(String txnId) {
        if (abortedTombstones.contains(txnId)) {
            return true;
        }
        TxnMetaEntry existing = entries.get(txnId);
        return existing != null && existing.state() == TxnMetaEntry.State.ROLLED_BACK;
    }

    public void apply(TxnMetaCommand command) {
        switch (command.type()) {
            case REGISTER -> {
                TxnMetaEntry.State state = command.lifecycleState() == null
                        ? TxnMetaEntry.State.REGISTERED
                        : TxnMetaEntry.State.valueOf(command.lifecycleState());
                if (state == TxnMetaEntry.State.ROLLED_BACK) {
                    recordAbortedTombstone(command.txnId());
                } else if (isAborted(command.txnId())) {
                    throw new IllegalStateException("txn already aborted: " + command.txnId());
                }
                TxnMetaEntry next = new TxnMetaEntry(command.txnId(),
                        command.primary(), command.startTS(),
                        command.commitTS(), command.decisionIndex(),
                        state, command.regionMutations());
                TxnMetaEntry prev = entries.put(command.txnId(), next);
                if (next.terminal() && (prev == null || !prev.terminal())) {
                    enqueueTerminalEntry(command.txnId());
                }
            }
            case PREPARE -> {
                if (isAborted(command.txnId())) {
                    throw new IllegalStateException("txn already aborted: " + command.txnId());
                }
                entries.compute(command.txnId(), (id, entry) -> {
                    if (entry == null) {
                        // Wave 10E Presumed Abort：仅当携带完整变更集（decideCommit）时原子创建 PREPARED；
                        // 空变更集保持存量 no-op 契约（CoordinatorCrashRecoveryTest.metadataStateApplyUnknownTxnNoop）。
                        if (command.regionMutations() != null && !command.regionMutations().isEmpty()) {
                            return new TxnMetaEntry(id, command.primary(), command.startTS(),
                                    command.commitTS(), command.decisionIndex(),
                                    TxnMetaEntry.State.PREPARED, command.regionMutations());
                        }
                        return null;
                    }
                    if (entry.state() == TxnMetaEntry.State.ROLLED_BACK) {
                        throw new IllegalStateException("txn already aborted: " + id);
                    }
                    if (entry.state() == TxnMetaEntry.State.COMMITTED) {
                        return entry;
                    }
                    Map<String, List<io.tieringkv.transaction.rpc.TxnMessages.Mutation>> mutations =
                            entry.regionMutations().isEmpty()
                                    && command.regionMutations() != null
                                    && !command.regionMutations().isEmpty()
                                    ? command.regionMutations()
                                    : entry.regionMutations();
                    byte[] primary = (entry.primary() == null || entry.primary().length == 0)
                            && command.primary() != null
                            ? command.primary() : entry.primary();
                    long startTS = entry.startTS() > 0 ? entry.startTS() : command.startTS();
                    return new TxnMetaEntry(
                            entry.txnId(), primary, startTS,
                            command.commitTS(), command.decisionIndex(),
                            TxnMetaEntry.State.PREPARED,
                            mutations);
                });
            }
            case COMMIT -> updateToTerminal(command.txnId(), entry -> {
                if (entry.state() == TxnMetaEntry.State.ROLLED_BACK) {
                    return entry;
                }
                return new TxnMetaEntry(
                        entry.txnId(), entry.primary(), entry.startTS(),
                        command.commitTS(), command.decisionIndex(),
                        TxnMetaEntry.State.COMMITTED,
                        entry.regionMutations());
            });
            case ROLLBACK -> {
                recordAbortedTombstone(command.txnId());
                updateToTerminal(command.txnId(), entry -> new TxnMetaEntry(
                        entry.txnId(), entry.primary(), entry.startTS(),
                        entry.commitTS(), command.decisionIndex(),
                        TxnMetaEntry.State.ROLLED_BACK,
                        entry.regionMutations()));
            }
            case LIFECYCLE -> {
                TxnLifecycleState nextState = TxnLifecycleState.valueOf(
                        command.lifecycleState());
                TxnLifecycleRecord prev = lifecycle.put(command.txnId(),
                        new TxnLifecycleRecord(
                                command.txnId(), command.startTS(),
                                command.expireAtMillis(),
                                nextState,
                                command.decisionIndex()));
                if (isTerminalLifecycle(nextState)
                        && (prev == null || !isTerminalLifecycle(prev.state()))) {
                    enqueueTerminalLifecycle(command.txnId());
                }
            }
        }
    }

    public TxnMetaEntry get(String txnId) {
        return entries.get(txnId);
    }

    public Map<String, TxnMetaEntry> snapshot() {
        return Map.copyOf(entries);
    }

    /** 待恢复事务（未终态）。 */
    public List<TxnMetaEntry> pending() {
        List<TxnMetaEntry> pending = new ArrayList<>();
        for (TxnMetaEntry entry : entries.values()) {
            if (!entry.terminal()) {
                pending.add(entry);
            }
        }
        return pending;
    }

    public Map<String, TxnLifecycleRecord> lifecycleSnapshot() {
        return Map.copyOf(lifecycle);
    }

    public int size() {
        return entries.size();
    }

    /** 用另一状态替换内容（ADR-0099）：快照安装/恢复时整组替换。 */
    public void copyFrom(TransactionMetadataState other) {
        entries.clear();
        terminalEntryOrder.clear();
        terminalEntryCount.set(0);
        abortedTombstones.clear();
        abortedTombstoneOrder.clear();
        abortedTombstoneCount.set(0);
        entries.putAll(other.entries);
        for (TxnMetaEntry entry : other.entries.values()) {
            if (entry.state() == TxnMetaEntry.State.ROLLED_BACK) {
                recordAbortedTombstone(entry.txnId());
            }
            if (entry.terminal()) {
                terminalEntryOrder.add(entry.txnId());
                terminalEntryCount.incrementAndGet();
            }
        }
        for (String abortedId : other.abortedTombstones) {
            recordAbortedTombstone(abortedId);
        }
        evictExcessTerminalEntries();

        lifecycle.clear();
        terminalLifecycleOrder.clear();
        terminalLifecycleCount.set(0);
        lifecycle.putAll(other.lifecycle);
        for (TxnLifecycleRecord rec : other.lifecycle.values()) {
            if (isTerminalLifecycle(rec.state())) {
                terminalLifecycleOrder.add(rec.txnId());
                terminalLifecycleCount.incrementAndGet();
            }
        }
        evictExcessTerminalLifecycles();
    }

    private void recordAbortedTombstone(String txnId) {
        if (abortedTombstones.add(txnId)) {
            abortedTombstoneOrder.add(txnId);
            if (abortedTombstoneCount.incrementAndGet() > maxAbortedTombstones) {
                while (abortedTombstoneCount.get() > maxAbortedTombstones) {
                    String evicted = abortedTombstoneOrder.poll();
                    if (evicted == null) {
                        break;
                    }
                    abortedTombstoneCount.decrementAndGet();
                    abortedTombstones.remove(evicted);
                }
            }
        }
    }

    private void updateToTerminal(String txnId,
                                  java.util.function.UnaryOperator<TxnMetaEntry> updater) {
        boolean[] transitioned = {false};
        entries.computeIfPresent(txnId, (id, entry) -> {
            if (!entry.terminal()) {
                transitioned[0] = true;
            }
            return updater.apply(entry);
        });
        if (transitioned[0]) {
            enqueueTerminalEntry(txnId);
        }
    }

    private void enqueueTerminalEntry(String txnId) {
        terminalEntryOrder.add(txnId);
        if (terminalEntryCount.incrementAndGet() > maxTerminalEntries) {
            evictExcessTerminalEntries();
        }
    }

    private void evictExcessTerminalEntries() {
        while (terminalEntryCount.get() > maxTerminalEntries) {
            String evicted = terminalEntryOrder.poll();
            if (evicted == null) {
                break;
            }
            terminalEntryCount.decrementAndGet();
            entries.computeIfPresent(evicted, (id, entry) ->
                    entry.terminal() ? null : entry);
        }
    }

    private void enqueueTerminalLifecycle(String txnId) {
        terminalLifecycleOrder.add(txnId);
        if (terminalLifecycleCount.incrementAndGet() > maxTerminalEntries) {
            evictExcessTerminalLifecycles();
        }
    }

    private void evictExcessTerminalLifecycles() {
        while (terminalLifecycleCount.get() > maxTerminalEntries) {
            String evicted = terminalLifecycleOrder.poll();
            if (evicted == null) {
                break;
            }
            terminalLifecycleCount.decrementAndGet();
            lifecycle.computeIfPresent(evicted, (id, rec) ->
                    isTerminalLifecycle(rec.state()) ? null : rec);
        }
    }

    private static boolean isTerminalLifecycle(TxnLifecycleState state) {
        return state == TxnLifecycleState.COMMITTED
                || state == TxnLifecycleState.ROLLED_BACK
                || state == TxnLifecycleState.EXPIRED;
    }
}
