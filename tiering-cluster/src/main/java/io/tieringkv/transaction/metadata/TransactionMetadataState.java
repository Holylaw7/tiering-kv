package io.tieringkv.transaction.metadata;

import io.tieringkv.transaction.lifecycle.TxnLifecycleRecord;
import io.tieringkv.transaction.lifecycle.TxnLifecycleState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全局事务状态（ADR-0084 + ADR-0394）：应用 Raft/元数据命令并支持恢复查询；
 * 终态记录（COMMITTED / ROLLED_BACK / EXPIRED）按 FIFO 有界淘汰，活跃事务永不淘汰。
 */
public final class TransactionMetadataState {

    /** 默认保留最近终态事务元数据条目上限，防止长期高并发运行 OOM。 */
    public static final int DEFAULT_MAX_TERMINAL_ENTRIES = 16_384;

    private final int maxTerminalEntries;
    private final Map<String, TxnMetaEntry> entries = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> terminalEntryOrder =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger terminalEntryCount = new AtomicInteger();

    private final Map<String, TxnLifecycleRecord> lifecycle =
            new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> terminalLifecycleOrder =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger terminalLifecycleCount = new AtomicInteger();

    public TransactionMetadataState() {
        this(DEFAULT_MAX_TERMINAL_ENTRIES);
    }

    public TransactionMetadataState(int maxTerminalEntries) {
        this.maxTerminalEntries = Math.max(1, maxTerminalEntries);
    }

    public void apply(TxnMetaCommand command) {
        switch (command.type()) {
            case REGISTER -> {
                TxnMetaEntry.State state = command.lifecycleState() == null
                        ? TxnMetaEntry.State.REGISTERED
                        : TxnMetaEntry.State.valueOf(command.lifecycleState());
                TxnMetaEntry next = new TxnMetaEntry(command.txnId(),
                        command.primary(), command.startTS(),
                        command.commitTS(), command.decisionIndex(),
                        state, command.regionMutations());
                TxnMetaEntry prev = entries.put(command.txnId(), next);
                if (next.terminal() && (prev == null || !prev.terminal())) {
                    enqueueTerminalEntry(command.txnId());
                }
            }
            case PREPARE -> update(command.txnId(), entry -> new TxnMetaEntry(
                    entry.txnId(), entry.primary(), entry.startTS(),
                    command.commitTS(), command.decisionIndex(),
                    TxnMetaEntry.State.PREPARED,
                    entry.regionMutations()));
            case COMMIT -> updateToTerminal(command.txnId(), entry -> new TxnMetaEntry(
                    entry.txnId(), entry.primary(), entry.startTS(),
                    command.commitTS(), command.decisionIndex(),
                    TxnMetaEntry.State.COMMITTED,
                    entry.regionMutations()));
            case ROLLBACK -> updateToTerminal(command.txnId(), entry -> new TxnMetaEntry(
                    entry.txnId(), entry.primary(), entry.startTS(),
                    entry.commitTS(), command.decisionIndex(),
                    TxnMetaEntry.State.ROLLED_BACK,
                    entry.regionMutations()));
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
        entries.putAll(other.entries);
        for (TxnMetaEntry entry : other.entries.values()) {
            if (entry.terminal()) {
                terminalEntryOrder.add(entry.txnId());
                terminalEntryCount.incrementAndGet();
            }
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

    private void update(String txnId,
                        java.util.function.UnaryOperator<TxnMetaEntry> updater) {
        entries.computeIfPresent(txnId, (id, entry) -> updater.apply(entry));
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
