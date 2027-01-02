package io.tieringkv.agentmemory.runtime;

import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.agentmemory.http.HttpMemoryServer;
import io.tieringkv.agentmemory.index.IndexBudgetManager;
import io.tieringkv.agentmemory.index.NamespaceIndexCatalog;
import io.tieringkv.agentmemory.index.SegmentCatalog;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.extension.ServerExtension;
import io.tieringkv.extension.ServerExtensionContext;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code tiering-agent-memory} SPI 入口（MVP-1）：
 * <ul>
 *   <li>默认 {@code agent-memory.enabled=false} 时直接返回 {@code false}，零线程、零端口、零索引对象、零命令；</li>
 *   <li>显式启用时在 {@link #initialize} 执行 Fail-Closed 配置与 token 校验；</li>
 *   <li>在 {@link #onStarted} 启动独立 loopback HTTP 服务与异步轻量头扫描；</li>
 *   <li>在 {@link #stopAccepting} 优先于 WAL checkpoint 排空 HTTP 写，随后 {@link #close} 释放全部资源。</li>
 * </ul>
 */
public final class AgentMemoryExtension implements ServerExtension {

    public static final String EXTENSION_ID = "tiering-agent-memory";
    private static final Logger log = LoggerFactory.getLogger(AgentMemoryExtension.class);

    private volatile AgentMemoryConfig config;
    private volatile TokenRegistry tokenRegistry;
    private volatile DefaultMemoryStore store;
    private volatile HttpMemoryServer httpServer;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Override
    public String id() {
        return EXTENSION_ID;
    }

    @Override
    public boolean initialize(ServerExtensionContext context) {
        AgentMemoryConfig resolved = AgentMemoryConfig.resolve(
                context.cliArgs(),
                context.configFile(),
                context.sysProps(),
                context.env());
        if (!resolved.enabled()) {
            return false;
        }
        resolved.validateWhenEnabled();
        enforceRespSecurityGuard(context.tieringConfig(), resolved);
        TokenRegistry tokens = TokenRegistry.fromFile(resolved.tokensFile());
        long maxHeap = Runtime.getRuntime().maxMemory();
        if (maxHeap > 0L && maxHeap < Long.MAX_VALUE && resolved.indexBudgetBytes() > maxHeap / 2L) {
            OpsStructuredLog.warn(log, OpsEventCode.GENERAL,
                    "agent-memory.index-budget-bytes exceeds 50% of JVM -Xmx; monitor dual-ledger headroom",
                    OpsStructuredLog.KV_MODULE, "agent-memory",
                    "indexBudgetBytes", resolved.indexBudgetBytes(),
                    "jvmMaxHeapBytes", maxHeap);
        }
        this.config = resolved;
        this.tokenRegistry = tokens;
        this.store = DefaultMemoryStore.forExtension(context.storage(), resolved, tokens);
        OpsStructuredLog.info(log, OpsEventCode.GENERAL,
                "Agent memory extension initialized: " + resolved.describe(),
                OpsStructuredLog.KV_MODULE, "agent-memory",
                "tenants", tokens.tenantCount());
        return true;
    }

    @Override
    public void onStarted(ServerExtensionContext context) throws Exception {
        DefaultMemoryStore currentStore = this.store;
        AgentMemoryConfig currentConfig = this.config;
        TokenRegistry currentTokens = this.tokenRegistry;
        if (currentStore == null || currentConfig == null || currentTokens == null) {
            return;
        }
        // R1：先启动后台头扫描（requireStartupScan=true 已处于 Fail-Closed 503），再暴露 HTTP 监听
        currentStore.startBackgroundReconcile();
        HttpMemoryServer server = new HttpMemoryServer(currentConfig, currentStore, currentTokens);
        this.httpServer = server;
        try {
            server.start();
        } catch (Throwable t) {
            // AM-P1-04: 启动失败（含 port-file 失败）立即清理 httpServer 引用与已绑定端口/线程
            this.httpServer = null;
            server.close();
            throw t;
        }
    }

    @Override
    public boolean stopAccepting(long drainTimeoutMillis) {
        HttpMemoryServer server = this.httpServer;
        return server == null || server.stopAcceptingAndDrain(drainTimeoutMillis);
    }

    /**
     * AM-P0-01 Fail-Closed 启动守卫：
     * K1/Episodic 记录与 RESP 共用底层 StorageEngine；因此启用 agent-memory 时默认要求 RESP 仅绑定 loopback 且配置密码，
     * 除非调用方显式配置 {@code agent-memory.allow-insecure-resp=true}（仅限本机开发/基准测试）。
     */
    private static void enforceRespSecurityGuard(TieringConfig tieringConfig, AgentMemoryConfig resolved) {
        TieringConfig.Server srv = tieringConfig == null ? null : tieringConfig.server();
        String respHost = srv == null ? null : srv.host();
        boolean respLoopback = AgentMemoryConfig.isStrictlyLoopbackHost(respHost);
        boolean respPasswordSet = srv != null && srv.password() != null && !srv.password().isBlank();
        if (respLoopback && respPasswordSet) {
            return;
        }
        if (!resolved.allowInsecureResp()) {
            throw new IllegalStateException(
                    "agent-memory startup refused (Fail-Closed): RESP data plane shares storage keyspace and must "
                            + "bind strictly to loopback with server.password configured "
                            + "(respHost=" + respHost + ", respPasswordConfigured=" + respPasswordSet
                            + "); set agent-memory.allow-insecure-resp=true only for local dev/benchmarking");
        }
        OpsStructuredLog.warn(log, OpsEventCode.GENERAL,
                "agent-memory started with allow-insecure-resp=true (dev/benchmark override); "
                        + "RESP data plane is NOT strictly isolated",
                OpsStructuredLog.KV_MODULE, "agent-memory",
                "respLoopback", respLoopback,
                "respPasswordConfigured", respPasswordSet);
    }

    @Override
    public String prometheusMetrics() {
        DefaultMemoryStore currentStore = this.store;
        AgentMemoryConfig currentConfig = this.config;
        if (currentStore == null || currentConfig == null) {
            return "";
        }
        NamespaceIndexCatalog catalog = currentStore.catalog();
        HttpMemoryServer server = this.httpServer;
        StringBuilder sb = new StringBuilder(512);
        gauge(sb, "tieringkv_agent_memory_enabled", "Whether AI Agent Memory extension is active", 1L);
        gauge(sb, "tieringkv_agent_memory_records", "Tracked live AI Agent Memory records",
                catalog.totalLiveRecordsApprox());
        gauge(sb, "tieringkv_agent_memory_index_resident_bytes",
                "Resident heap bytes of loaded ExactFlatIndex instances", catalog.totalResidentBytes());
        gauge(sb, "tieringkv_agent_memory_index_budget_bytes",
                "Configured global index byte budget", currentConfig.indexBudgetBytes());
        gauge(sb, "tieringkv_agent_memory_loaded_namespaces",
                "Currently loaded lazy ExactFlatIndex namespace count", catalog.loadedNamespaceCount());
        counter(sb, "tieringkv_agent_memory_index_evictions_total",
                "Total LRU namespace index evictions", catalog.evictionsTotal());
        counter(sb, "tieringkv_agent_memory_streaming_fallbacks_total",
                "Total budget-triggered streaming exact fallback searches", catalog.fallbackScansTotal());
        IndexBudgetManager budget = catalog.budgetManager();
        SegmentCatalog.Summary segSummary = catalog.segmentCatalog().summaryForTenant(null);
        gauge(sb, "tieringkv_agent_memory_index_peak_bytes",
                "Peak accounted heap bytes in IndexBudgetManager", budget.peakAccountedBytes());
        gauge(sb, "tieringkv_agent_memory_index_hot_bytes",
                "Accounted HOT index bytes", budget.categoryBytes(IndexBudgetManager.BudgetCategory.HOT));
        gauge(sb, "tieringkv_agent_memory_index_delta_bytes",
                "Accounted DELTA index bytes", budget.categoryBytes(IndexBudgetManager.BudgetCategory.DELTA));
        gauge(sb, "tieringkv_agent_memory_index_segment_bytes",
                "Accounted sealed SEGMENT index bytes", budget.categoryBytes(IndexBudgetManager.BudgetCategory.SEGMENT));
        gauge(sb, "tieringkv_agent_memory_index_tombstone_bytes",
                "Accounted segment TOMBSTONE bytes", budget.categoryBytes(IndexBudgetManager.BudgetCategory.TOMBSTONE));
        gauge(sb, "tieringkv_agent_memory_resident_segments",
                "Currently resident sealed memory segments", segSummary.residentSegments());
        gauge(sb, "tieringkv_agent_memory_cold_evicted_namespaces",
                "Namespaces currently evicted to cold state", segSummary.coldEvictedNamespaces());
        counter(sb, "tieringkv_agent_memory_budget_rejections_total",
                "Total index budget allocation/commit rejections", budget.budgetRejectionsTotal());
        counter(sb, "tieringkv_agent_memory_pinned_eviction_deferrals_total",
                "Total evictions deferred until active IndexLease pins reached zero", budget.pinnedDeferralsTotal());
        counter(sb, "tieringkv_agent_memory_consolidate_runs_total",
                "Total consolidate apply executions", catalog.consolidateRunsTotal());
        counter(sb, "tieringkv_agent_memory_consolidate_merged_records_total",
                "Total duplicate records merged by consolidate", catalog.consolidateMergedTotal());
        counter(sb, "tieringkv_agent_memory_consolidate_deleted_records_total",
                "Total loser records deleted by consolidate", catalog.consolidateDeletedTotal());
        if (server != null) {
            counter(sb, "tieringkv_agent_memory_http_requests_total",
                    "Total agent memory HTTP requests", server.requestsTotal());
            counter(sb, "tieringkv_agent_memory_http_auth_denied_total",
                    "Total agent memory HTTP 401/403 rejections", server.authDeniedTotal());
            counter(sb, "tieringkv_agent_memory_http_errors_total",
                    "Total agent memory HTTP error responses", server.errorsTotal());
        }
        return sb.toString();
    }

    public int boundPort() {
        HttpMemoryServer server = this.httpServer;
        return server == null ? -1 : server.boundPort();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        HttpMemoryServer server = this.httpServer;
        this.httpServer = null;
        if (server != null) {
            server.close();
        }
        DefaultMemoryStore currentStore = this.store;
        this.store = null;
        if (currentStore != null) {
            currentStore.close();
        }
    }

    private static void gauge(StringBuilder sb, String name, String help, long value) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" gauge\n");
        sb.append(name).append(' ').append(value).append('\n');
    }

    private static void counter(StringBuilder sb, String name, String help, long value) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" counter\n");
        sb.append(name).append(' ').append(value).append('\n');
    }
}
