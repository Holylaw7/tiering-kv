package io.tieringkv.operator.k8s;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Operator 零依赖 Prometheus 指标采集与文本导出器（Wave 6B / ADR-0384）。
 *
 * <p>导出标准 Prometheus 0.0.4 文本格式，覆盖调谐计数、耗时、选主状态、
 * 纳管集群数、活跃锁条目数与已下发动作分类计数，无需引入额外运行态依赖。</p>
 */
public final class OperatorMetrics {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final LongAdder reconcileSuccess = new LongAdder();
    private final LongAdder reconcileError = new LongAdder();
    private final LongAdder reconcileDurationNanos = new LongAdder();
    private final ConcurrentHashMap<String, LongAdder> actionCounts = new ConcurrentHashMap<>();
    private final BooleanSupplier leaderActiveSupplier;
    private final IntSupplier managedClustersSupplier;
    private final IntSupplier trackedLocksSupplier;

    public OperatorMetrics(BooleanSupplier leaderActiveSupplier,
                           IntSupplier managedClustersSupplier,
                           IntSupplier trackedLocksSupplier) {
        this.leaderActiveSupplier = leaderActiveSupplier == null ? () -> false : leaderActiveSupplier;
        this.managedClustersSupplier = managedClustersSupplier == null ? () -> 0 : managedClustersSupplier;
        this.trackedLocksSupplier = trackedLocksSupplier == null ? () -> 0 : trackedLocksSupplier;
    }

    public void recordReconcileSuccess(long durationNanos) {
        reconcileSuccess.increment();
        reconcileDurationNanos.add(Math.max(0L, durationNanos));
    }

    public void recordReconcileError(long durationNanos) {
        reconcileError.increment();
        reconcileDurationNanos.add(Math.max(0L, durationNanos));
    }

    public void recordAction(String actionType) {
        String key = (actionType == null || actionType.isBlank()) ? "UNKNOWN" : actionType.trim();
        actionCounts.computeIfAbsent(key, ignored -> new LongAdder()).increment();
    }

    public long reconcileSuccessTotal() {
        return reconcileSuccess.sum();
    }

    public long reconcileErrorTotal() {
        return reconcileError.sum();
    }

    public long actionTotal(String actionType) {
        LongAdder adder = actionCounts.get(actionType);
        return adder == null ? 0L : adder.sum();
    }

    /** 渲染 Prometheus text/plain; version=0.0.4 格式快照。 */
    public String renderPrometheus() {
        long success = reconcileSuccess.sum();
        long error = reconcileError.sum();
        long total = success + error;
        double durationSeconds = reconcileDurationNanos.sum() / NANOS_PER_SECOND;
        int leader = leaderActiveSupplier.getAsBoolean() ? 1 : 0;
        int managed = Math.max(0, managedClustersSupplier.getAsInt());
        int locks = Math.max(0, trackedLocksSupplier.getAsInt());

        StringBuilder sb = new StringBuilder(1024);
        sb.append("# HELP tieringkv_operator_reconcile_total Total TieringKVCluster reconcile attempts by result.\n");
        sb.append("# TYPE tieringkv_operator_reconcile_total counter\n");
        sb.append("tieringkv_operator_reconcile_total{result=\"success\"} ").append(success).append('\n');
        sb.append("tieringkv_operator_reconcile_total{result=\"error\"} ").append(error).append('\n');

        sb.append("# HELP tieringkv_operator_reconcile_duration_seconds_sum Cumulative reconcile duration in seconds.\n");
        sb.append("# TYPE tieringkv_operator_reconcile_duration_seconds_sum counter\n");
        sb.append("tieringkv_operator_reconcile_duration_seconds_sum ")
                .append(String.format(Locale.ROOT, "%.6f", durationSeconds)).append('\n');
        sb.append("# HELP tieringkv_operator_reconcile_duration_seconds_count Total timed reconcile invocations.\n");
        sb.append("# TYPE tieringkv_operator_reconcile_duration_seconds_count counter\n");
        sb.append("tieringkv_operator_reconcile_duration_seconds_count ").append(total).append('\n');

        sb.append("# HELP tieringkv_operator_leader_active Whether this operator instance currently holds leadership (1=leader, 0=standby).\n");
        sb.append("# TYPE tieringkv_operator_leader_active gauge\n");
        sb.append("tieringkv_operator_leader_active ").append(leader).append('\n');

        sb.append("# HELP tieringkv_operator_managed_clusters Current number of TieringKVCluster state machines tracked.\n");
        sb.append("# TYPE tieringkv_operator_managed_clusters gauge\n");
        sb.append("tieringkv_operator_managed_clusters ").append(managed).append('\n');

        sb.append("# HELP tieringkv_operator_tracked_locks Current number of per-CR reconcile locks tracked.\n");
        sb.append("# TYPE tieringkv_operator_tracked_locks gauge\n");
        sb.append("tieringkv_operator_tracked_locks ").append(locks).append('\n');

        sb.append("# HELP tieringkv_operator_actions_total Total operator reconcile actions applied by type.\n");
        sb.append("# TYPE tieringkv_operator_actions_total counter\n");
        Map<String, Long> sortedActions = new TreeMap<>();
        for (Map.Entry<String, LongAdder> entry : actionCounts.entrySet()) {
            sortedActions.put(entry.getKey(), entry.getValue().sum());
        }
        for (Map.Entry<String, Long> entry : sortedActions.entrySet()) {
            sb.append("tieringkv_operator_actions_total{type=\"")
                    .append(escapeLabelValue(entry.getKey()))
                    .append("\"} ")
                    .append(entry.getValue())
                    .append('\n');
        }
        return sb.toString();
    }

    private static String escapeLabelValue(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
