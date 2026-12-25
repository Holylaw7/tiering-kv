package io.tieringkv.monitor;

import java.util.concurrent.atomic.LongAdder;

/** 服务端指标（ADR-0034）：连接 / 活跃请求 / QPS / 延迟 / 错误。 */
public final class MetricsRegistry {

    private final LongAdder connections = new LongAdder();
    private final LongAdder activeRequests = new LongAdder();
    private final LongAdder deferredRequests = new LongAdder();
    private final LongAdder completedCommands = new LongAdder();
    private final LongAdder latencyNanos = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder slowClientDisconnects = new LongAdder();
    private final LongAdder unexpectedDisconnects = new LongAdder();
    private final LongAdder pubsubDroppedMessages = new LongAdder();
    private final LatencyStats latencyStats = new LatencyStats();
    private final long startedAt = System.currentTimeMillis();
    private volatile boolean accepting = true;

    public void connectionOpened() {
        connections.increment();
    }

    public void connectionClosed() {
        connections.decrement();
    }

    public void requestStarted() {
        activeRequests.increment();
    }

    public void deferredAdded() {
        deferredRequests.increment();
    }

    public void deferredRemoved() {
        deferredRequests.decrement();
    }

    public void deferredRemoved(long count) {
        if (count > 0L) {
            deferredRequests.add(-count);
        }
    }

    public long deferredRequests() {
        return Math.max(0L, deferredRequests.sum());
    }

    public void requestCompleted(long latencyNanos) {
        activeRequests.decrement();
        completedCommands.increment();
        this.latencyNanos.add(latencyNanos);
        latencyStats.record(latencyNanos);
    }

    public void error() {
        errors.increment();
    }

    public void slowClientDisconnected() {
        slowClientDisconnects.increment();
    }

    public long slowClientDisconnects() {
        return slowClientDisconnects.sum();
    }

    public void unexpectedDisconnect() {
        unexpectedDisconnects.increment();
    }

    public long unexpectedDisconnects() {
        return unexpectedDisconnects.sum();
    }

    public void pubsubMessageDropped() {
        pubsubDroppedMessages.increment();
    }

    public void pubsubMessagesDropped(long count) {
        if (count > 0L) {
            pubsubDroppedMessages.add(count);
        }
    }

    public long pubsubDroppedMessages() {
        return pubsubDroppedMessages.sum();
    }

    public boolean accepting() {
        return accepting;
    }

    public void stopAccepting() {
        accepting = false;
    }

    public Snapshot snapshot() {
        long completed = completedCommands.sum();
        long elapsedMillis = Math.max(1, System.currentTimeMillis() - startedAt);
        double qps = completed * 1000.0 / elapsedMillis;
        double avgLatencyMs = completed == 0 ? 0 : latencyNanos.sum() / (double) completed / 1_000_000.0;
        LatencyStats.Snapshot latency = latencyStats.snapshot();
        return new Snapshot(connections.sum(), activeRequests.sum(), qps, avgLatencyMs,
                errors.sum(), latency.p50Millis(), latency.p95Millis(),
                latency.p99Millis(), latency.maxMillis(), latency.samples(),
                slowClientDisconnects.sum(), unexpectedDisconnects.sum(), pubsubDroppedMessages.sum());
    }

    public String infoText() {
        Snapshot s = snapshot();
        return String.format(
                "# Server\r\nconnections:%d\r\nactive_requests:%d\r\nqps:%.1f\r\n"
                        + "avg_latency_ms:%.3f\r\nerrors:%d\r\n",
                s.connections(), s.activeRequests(), s.qps(), s.avgLatencyMs(), s.errors());
    }

    public record Snapshot(
            long connections,
            long activeRequests,
            double qps,
            double avgLatencyMs,
            long errors,
            double p50Millis,
            double p95Millis,
            double p99Millis,
            long maxMillis,
            long latencySamples,
            long slowClientDisconnects,
            long unexpectedDisconnects,
            long pubsubDroppedMessages) {

        public Snapshot(
                long connections,
                long activeRequests,
                double qps,
                double avgLatencyMs,
                long errors,
                double p50Millis,
                double p95Millis,
                double p99Millis,
                long maxMillis,
                long latencySamples) {
            this(connections, activeRequests, qps, avgLatencyMs, errors,
                    p50Millis, p95Millis, p99Millis, maxMillis, latencySamples,
                    0L, 0L, 0L);
        }
    }
}