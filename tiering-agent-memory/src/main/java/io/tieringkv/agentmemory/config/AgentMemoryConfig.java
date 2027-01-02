package io.tieringkv.agentmemory.config;

import io.tieringkv.agentmemory.index.IndexMode;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * {@code tiering-agent-memory} 运行配置（MVP-1）：
 * <ul>
 *   <li>严格优先级：{@code CLI (--agent-memory.*) > -D (tieringkv.agent-memory.*) > ENV (TIERING_AGENT_MEMORY_*) > YAML (agent-memory:) > 默认值}；</li>
 *   <li>默认 {@code enabled=false}、{@code host=127.0.0.1}、{@code port=0}；启用时强制校验 loopback 地址与合法 token 文件（Fail-Closed）。</li>
 * </ul>
 */
public final class AgentMemoryConfig {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 0;
    public static final long DEFAULT_INDEX_BUDGET_BYTES = 256L << 20;
    public static final int DEFAULT_MAX_RECORDS_PER_NAMESPACE = 10_000;
    public static final int DEFAULT_MAX_IDEMPOTENCY_ENTRIES = 10_000;
    public static final int DEFAULT_MAX_REQUEST_BYTES = 2 * 1024 * 1024;
    public static final int DEFAULT_MAX_SEARCH_RESPONSE_BYTES = 32 * 1024;
    public static final int DEFAULT_SNIPPET_MAX_CHARS = 512;
    public static final int DEFAULT_HTTP_MAX_CONCURRENT = 64;
    public static final int DEFAULT_EPISODIC_MAX_EVENTS_PER_BUCKET = 256;
    public static final int DEFAULT_EPISODIC_MAX_BUCKETS_PER_SESSION = 16;
    public static final long DEFAULT_EPISODIC_BUCKET_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000L;
    public static final long DEFAULT_RECENCY_HALF_LIFE_MILLIS = 7L * 24 * 60 * 60 * 1000L;
    public static final IndexMode DEFAULT_INDEX_MODE = IndexMode.EXACT;
    public static final int DEFAULT_HNSW_M = 16;
    public static final int DEFAULT_HNSW_EF_CONSTRUCTION = 64;
    public static final int DEFAULT_HNSW_EF_SEARCH = 48;
    public static final int DEFAULT_HNSW_EXACT_THRESHOLD = 256;
    public static final int DEFAULT_SEGMENT_MAX_RECORDS = 2_048;
    public static final boolean DEFAULT_ENFORCE_TENANT_QUOTA = true;
    public static final boolean DEFAULT_MCP_ENABLED = true;

    private final boolean enabled;
    private final String host;
    private final int port;
    private final Path tokensFile;
    private final Path portFile;
    private final long indexBudgetBytes;
    private final int maxRecordsPerNamespace;
    private final int maxIdempotencyEntries;
    private final int httpWorkerThreads;
    private final int httpMaxConcurrentRequests;
    private final int maxRequestBytes;
    private final int maxSearchResponseBytes;
    private final int snippetMaxChars;
    private final int episodicMaxEventsPerBucket;
    private final int episodicMaxBucketsPerSession;
    private final long episodicBucketTtlMillis;
    private final boolean allowInsecureResp;
    private final IndexMode indexMode;
    private final int hnswM;
    private final int hnswEfConstruction;
    private final int hnswEfSearch;
    private final int hnswExactThreshold;
    private final int segmentMaxRecords;
    private final boolean enforceTenantQuota;
    private final boolean mcpEnabled;
    private final Set<String> mcpAllowedOrigins;

    public AgentMemoryConfig(
            boolean enabled,
            String host,
            int port,
            Path tokensFile,
            Path portFile,
            long indexBudgetBytes,
            int maxRecordsPerNamespace,
            int maxIdempotencyEntries,
            int httpWorkerThreads,
            int httpMaxConcurrentRequests,
            int maxRequestBytes,
            int maxSearchResponseBytes,
            int snippetMaxChars,
            int episodicMaxEventsPerBucket,
            int episodicMaxBucketsPerSession,
            long episodicBucketTtlMillis) {
        this(enabled, host, port, tokensFile, portFile, indexBudgetBytes, maxRecordsPerNamespace,
                maxIdempotencyEntries, httpWorkerThreads, httpMaxConcurrentRequests, maxRequestBytes,
                maxSearchResponseBytes, snippetMaxChars, episodicMaxEventsPerBucket,
                episodicMaxBucketsPerSession, episodicBucketTtlMillis, false);
    }

    public AgentMemoryConfig(
            boolean enabled,
            String host,
            int port,
            Path tokensFile,
            Path portFile,
            long indexBudgetBytes,
            int maxRecordsPerNamespace,
            int maxIdempotencyEntries,
            int httpWorkerThreads,
            int httpMaxConcurrentRequests,
            int maxRequestBytes,
            int maxSearchResponseBytes,
            int snippetMaxChars,
            int episodicMaxEventsPerBucket,
            int episodicMaxBucketsPerSession,
            long episodicBucketTtlMillis,
            boolean allowInsecureResp) {
        this(enabled, host, port, tokensFile, portFile, indexBudgetBytes, maxRecordsPerNamespace,
                maxIdempotencyEntries, httpWorkerThreads, httpMaxConcurrentRequests, maxRequestBytes,
                maxSearchResponseBytes, snippetMaxChars, episodicMaxEventsPerBucket,
                episodicMaxBucketsPerSession, episodicBucketTtlMillis, allowInsecureResp,
                DEFAULT_INDEX_MODE, DEFAULT_HNSW_M, DEFAULT_HNSW_EF_CONSTRUCTION, DEFAULT_HNSW_EF_SEARCH,
                DEFAULT_HNSW_EXACT_THRESHOLD, DEFAULT_SEGMENT_MAX_RECORDS,
                DEFAULT_ENFORCE_TENANT_QUOTA, DEFAULT_MCP_ENABLED, Set.of());
    }

    public AgentMemoryConfig(
            boolean enabled,
            String host,
            int port,
            Path tokensFile,
            Path portFile,
            long indexBudgetBytes,
            int maxRecordsPerNamespace,
            int maxIdempotencyEntries,
            int httpWorkerThreads,
            int httpMaxConcurrentRequests,
            int maxRequestBytes,
            int maxSearchResponseBytes,
            int snippetMaxChars,
            int episodicMaxEventsPerBucket,
            int episodicMaxBucketsPerSession,
            long episodicBucketTtlMillis,
            boolean allowInsecureResp,
            IndexMode indexMode,
            int hnswM,
            int hnswEfConstruction,
            int hnswEfSearch,
            int hnswExactThreshold,
            int segmentMaxRecords,
            boolean enforceTenantQuota,
            boolean mcpEnabled,
            Set<String> mcpAllowedOrigins) {
        this.enabled = enabled;
        this.host = host == null ? DEFAULT_HOST : host.trim();
        this.port = port;
        this.tokensFile = tokensFile;
        this.portFile = portFile;
        this.indexBudgetBytes = indexBudgetBytes;
        this.maxRecordsPerNamespace = maxRecordsPerNamespace;
        this.maxIdempotencyEntries = maxIdempotencyEntries;
        this.httpWorkerThreads = httpWorkerThreads;
        this.httpMaxConcurrentRequests = httpMaxConcurrentRequests;
        this.maxRequestBytes = maxRequestBytes;
        this.maxSearchResponseBytes = maxSearchResponseBytes;
        this.snippetMaxChars = snippetMaxChars;
        this.episodicMaxEventsPerBucket = episodicMaxEventsPerBucket;
        this.episodicMaxBucketsPerSession = episodicMaxBucketsPerSession;
        this.episodicBucketTtlMillis = episodicBucketTtlMillis;
        this.allowInsecureResp = allowInsecureResp;
        this.indexMode = indexMode == null ? DEFAULT_INDEX_MODE : indexMode;
        this.hnswM = hnswM;
        this.hnswEfConstruction = hnswEfConstruction;
        this.hnswEfSearch = hnswEfSearch;
        this.hnswExactThreshold = hnswExactThreshold;
        this.segmentMaxRecords = segmentMaxRecords;
        this.enforceTenantQuota = enforceTenantQuota;
        this.mcpEnabled = mcpEnabled;
        this.mcpAllowedOrigins = mcpAllowedOrigins == null || mcpAllowedOrigins.isEmpty()
                ? Set.of() : Set.copyOf(mcpAllowedOrigins);
    }

    public static AgentMemoryConfig disabled() {
        return new AgentMemoryConfig(
                false,
                DEFAULT_HOST,
                DEFAULT_PORT,
                null,
                null,
                DEFAULT_INDEX_BUDGET_BYTES,
                DEFAULT_MAX_RECORDS_PER_NAMESPACE,
                DEFAULT_MAX_IDEMPOTENCY_ENTRIES,
                defaultHttpWorkers(),
                DEFAULT_HTTP_MAX_CONCURRENT,
                DEFAULT_MAX_REQUEST_BYTES,
                DEFAULT_MAX_SEARCH_RESPONSE_BYTES,
                DEFAULT_SNIPPET_MAX_CHARS,
                DEFAULT_EPISODIC_MAX_EVENTS_PER_BUCKET,
                DEFAULT_EPISODIC_MAX_BUCKETS_PER_SESSION,
                DEFAULT_EPISODIC_BUCKET_TTL_MILLIS);
    }

    public static int defaultHttpWorkers() {
        return Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors()));
    }

    public static AgentMemoryConfig resolve(
            Map<String, String> cliArgs,
            Path yamlConfigFile,
            Function<String, String> sysProps,
            Function<String, String> env) {
        Map<String, String> cli = cliArgs == null ? Map.of() : cliArgs;

        // AM-P2-11: 先只读 enabled；显式为 false 或未启用时直接短路返回，不解析其余扩展字段
        String directEnabled = rawLookupNoYaml("enabled", cli, sysProps, env);
        Map<String, Object> yamlSection;
        boolean enabled;
        if (!isBlank(directEnabled)) {
            enabled = parseStrictBoolean("enabled", directEnabled);
            if (!enabled) {
                return disabled();
            }
            yamlSection = loadYamlSection(yamlConfigFile);
        } else {
            yamlSection = loadYamlSection(yamlConfigFile);
            Object yamlEnabled = yamlSection.get("enabled");
            if (yamlEnabled == null || isBlank(String.valueOf(yamlEnabled))) {
                return disabled();
            }
            enabled = parseStrictBoolean("enabled", String.valueOf(yamlEnabled).trim());
            if (!enabled) {
                return disabled();
            }
        }

        String host = resolveString("host", DEFAULT_HOST, cli, yamlSection, sysProps, env);
        int port = resolveInt("port", DEFAULT_PORT, cli, yamlSection, sysProps, env);
        String tokensFileRaw = resolveString("tokens-file", null, cli, yamlSection, sysProps, env);
        String portFileRaw = resolveString("port-file", null, cli, yamlSection, sysProps, env);
        long indexBudgetBytes = resolveLong("index-budget-bytes", DEFAULT_INDEX_BUDGET_BYTES,
                cli, yamlSection, sysProps, env);
        int maxRecordsPerNs = resolveInt("max-records-per-namespace", DEFAULT_MAX_RECORDS_PER_NAMESPACE,
                cli, yamlSection, sysProps, env);
        int maxIdem = resolveInt("max-idempotency-entries", DEFAULT_MAX_IDEMPOTENCY_ENTRIES,
                cli, yamlSection, sysProps, env);
        int workers = resolveInt("http-worker-threads", defaultHttpWorkers(),
                cli, yamlSection, sysProps, env);
        int maxConcurrent = resolveInt("http-max-concurrent", DEFAULT_HTTP_MAX_CONCURRENT,
                cli, yamlSection, sysProps, env);
        int maxReqBytes = resolveInt("max-request-bytes", DEFAULT_MAX_REQUEST_BYTES,
                cli, yamlSection, sysProps, env);
        int maxRespBytes = resolveInt("max-search-response-bytes", DEFAULT_MAX_SEARCH_RESPONSE_BYTES,
                cli, yamlSection, sysProps, env);
        int snippetChars = resolveInt("snippet-max-chars", DEFAULT_SNIPPET_MAX_CHARS,
                cli, yamlSection, sysProps, env);
        int epMaxEvents = resolveInt("episodic-max-events-per-bucket", DEFAULT_EPISODIC_MAX_EVENTS_PER_BUCKET,
                cli, yamlSection, sysProps, env);
        int epMaxBuckets = resolveInt("episodic-max-buckets", DEFAULT_EPISODIC_MAX_BUCKETS_PER_SESSION,
                cli, yamlSection, sysProps, env);
        long epBucketTtlMs = resolveLong("episodic-bucket-ttl-ms", DEFAULT_EPISODIC_BUCKET_TTL_MILLIS,
                cli, yamlSection, sysProps, env);
        boolean allowInsecureResp = resolveBoolean("allow-insecure-resp", false,
                cli, yamlSection, sysProps, env);
        IndexMode indexMode = IndexMode.parse(resolveString("index-mode", DEFAULT_INDEX_MODE.configValue(),
                cli, yamlSection, sysProps, env));
        int hnswM = resolveInt("hnsw-m", DEFAULT_HNSW_M, cli, yamlSection, sysProps, env);
        int hnswEfConstruction = resolveInt("hnsw-ef-construction", DEFAULT_HNSW_EF_CONSTRUCTION,
                cli, yamlSection, sysProps, env);
        int hnswEfSearch = resolveInt("hnsw-ef-search", DEFAULT_HNSW_EF_SEARCH,
                cli, yamlSection, sysProps, env);
        int hnswExactThreshold = resolveInt("hnsw-exact-threshold", DEFAULT_HNSW_EXACT_THRESHOLD,
                cli, yamlSection, sysProps, env);
        int segmentMaxRecords = resolveInt("segment-max-records", DEFAULT_SEGMENT_MAX_RECORDS,
                cli, yamlSection, sysProps, env);
        boolean enforceTenantQuota = resolveBoolean("enforce-tenant-quota", DEFAULT_ENFORCE_TENANT_QUOTA,
                cli, yamlSection, sysProps, env);
        boolean mcpEnabled = resolveBoolean("mcp-enabled", DEFAULT_MCP_ENABLED,
                cli, yamlSection, sysProps, env);
        Set<String> mcpAllowedOrigins = parseOriginSet(resolveString("mcp-allowed-origins", "",
                cli, yamlSection, sysProps, env));

        return new AgentMemoryConfig(
                enabled,
                host,
                port,
                isBlank(tokensFileRaw) ? null : Path.of(tokensFileRaw.trim()),
                isBlank(portFileRaw) ? null : Path.of(portFileRaw.trim()),
                indexBudgetBytes,
                maxRecordsPerNs,
                maxIdem,
                workers,
                maxConcurrent,
                maxReqBytes,
                maxRespBytes,
                snippetChars,
                epMaxEvents,
                epMaxBuckets,
                epBucketTtlMs,
                allowInsecureResp,
                indexMode,
                hnswM,
                hnswEfConstruction,
                hnswEfSearch,
                hnswExactThreshold,
                segmentMaxRecords,
                enforceTenantQuota,
                mcpEnabled,
                mcpAllowedOrigins);
    }

    /** 仅当 {@code enabled=true} 时执行严格 Fail-Closed 校验。 */
    public void validateWhenEnabled() {
        if (!enabled) {
            return;
        }
        validateLoopbackHost(host);
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("agent-memory.port must be in [0, 65535], got: " + port);
        }
        if (tokensFile == null) {
            throw new IllegalArgumentException(
                    "agent-memory.tokens-file must be configured when agent-memory.enabled=true");
        }
        if (indexBudgetBytes <= 0L) {
            throw new IllegalArgumentException("agent-memory.index-budget-bytes must be positive");
        }
        if (maxRecordsPerNamespace < 1) {
            throw new IllegalArgumentException("agent-memory.max-records-per-namespace must be >= 1");
        }
        if (maxIdempotencyEntries < 1) {
            throw new IllegalArgumentException("agent-memory.max-idempotency-entries must be >= 1");
        }
        if (httpWorkerThreads < 1 || httpWorkerThreads > 128) {
            throw new IllegalArgumentException("agent-memory.http-worker-threads must be in [1, 128]");
        }
        if (httpMaxConcurrentRequests < 1 || httpMaxConcurrentRequests > 4096) {
            throw new IllegalArgumentException("agent-memory.http-max-concurrent must be in [1, 4096]");
        }
        if (maxRequestBytes < 1024 || maxRequestBytes > 16 * 1024 * 1024) {
            throw new IllegalArgumentException("agent-memory.max-request-bytes must be in [1024, 16MiB]");
        }
        if (maxSearchResponseBytes < 1024 || maxSearchResponseBytes > DEFAULT_MAX_SEARCH_RESPONSE_BYTES) {
            throw new IllegalArgumentException(
                    "agent-memory.max-search-response-bytes must be in [1024, 32768]");
        }
        if (snippetMaxChars < 32 || snippetMaxChars > 2048) {
            throw new IllegalArgumentException("agent-memory.snippet-max-chars must be in [32, 2048]");
        }
        if (episodicMaxEventsPerBucket < 1 || episodicMaxEventsPerBucket > 4096) {
            throw new IllegalArgumentException("agent-memory.episodic-max-events-per-bucket must be in [1, 4096]");
        }
        if (episodicMaxBucketsPerSession < 1 || episodicMaxBucketsPerSession > 256) {
            throw new IllegalArgumentException("agent-memory.episodic-max-buckets must be in [1, 256]");
        }
        if (episodicBucketTtlMillis < 1000L) {
            throw new IllegalArgumentException("agent-memory.episodic-bucket-ttl-ms must be >= 1000");
        }
        if (hnswM < 4 || hnswM > 64) {
            throw new IllegalArgumentException("agent-memory.hnsw-m must be in [4, 64]");
        }
        if (hnswEfConstruction < 8 || hnswEfConstruction > 512) {
            throw new IllegalArgumentException("agent-memory.hnsw-ef-construction must be in [8, 512]");
        }
        if (hnswEfSearch < 8 || hnswEfSearch > 512) {
            throw new IllegalArgumentException("agent-memory.hnsw-ef-search must be in [8, 512]");
        }
        if (hnswExactThreshold < 0 || hnswExactThreshold > 10_000) {
            throw new IllegalArgumentException("agent-memory.hnsw-exact-threshold must be in [0, 10000]");
        }
        if (segmentMaxRecords < 16 || segmentMaxRecords > 100_000) {
            throw new IllegalArgumentException("agent-memory.segment-max-records must be in [16, 100000]");
        }
    }

    /** 校验主机名/IP 解析出的全部地址均严格为 loopback（杜绝意外暴露到公网/局域网）。 */
    public static InetAddress validateLoopbackHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("agent-memory.host must not be blank");
        }
        String trimmed = rawHost.trim();
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(trimmed);
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("agent-memory.host could not be resolved: " + trimmed, ex);
        }
        if (addresses.length == 0) {
            throw new IllegalArgumentException("agent-memory.host did not resolve to any address: " + trimmed);
        }
        InetAddress preferred = addresses[0];
        for (InetAddress addr : addresses) {
            if (!addr.isLoopbackAddress()) {
                throw new IllegalArgumentException(
                        "agent-memory.host must resolve exclusively to loopback addresses, rejected: " + trimmed);
            }
            if (addr.getAddress().length == 4 && preferred.getAddress().length != 4) {
                preferred = addr;
            }
        }
        return preferred;
    }

    /** 非抛错版本：判断主机名/IP 解析出的全部地址是否均严格为 loopback。 */
    public static boolean isStrictlyLoopbackHost(String rawHost) {
        try {
            validateLoopbackHost(rawHost);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public Path tokensFile() {
        return tokensFile;
    }

    public Path portFile() {
        return portFile;
    }

    public long indexBudgetBytes() {
        return indexBudgetBytes;
    }

    public int maxRecordsPerNamespace() {
        return maxRecordsPerNamespace;
    }

    public int maxIdempotencyEntries() {
        return maxIdempotencyEntries;
    }

    public int httpWorkerThreads() {
        return httpWorkerThreads;
    }

    public int httpMaxConcurrentRequests() {
        return httpMaxConcurrentRequests;
    }

    public int maxRequestBytes() {
        return maxRequestBytes;
    }

    public int maxSearchResponseBytes() {
        return maxSearchResponseBytes;
    }

    public int snippetMaxChars() {
        return snippetMaxChars;
    }

    public int episodicMaxEventsPerBucket() {
        return episodicMaxEventsPerBucket;
    }

    public int episodicMaxBucketsPerSession() {
        return episodicMaxBucketsPerSession;
    }

    public long episodicBucketTtlMillis() {
        return episodicBucketTtlMillis;
    }

    public boolean allowInsecureResp() {
        return allowInsecureResp;
    }

    public IndexMode indexMode() {
        return indexMode;
    }

    public int hnswM() {
        return hnswM;
    }

    public int hnswEfConstruction() {
        return hnswEfConstruction;
    }

    public int hnswEfSearch() {
        return hnswEfSearch;
    }

    public int hnswExactThreshold() {
        return hnswExactThreshold;
    }

    public int segmentMaxRecords() {
        return segmentMaxRecords;
    }

    public boolean enforceTenantQuota() {
        return enforceTenantQuota;
    }

    public boolean mcpEnabled() {
        return mcpEnabled;
    }

    public Set<String> mcpAllowedOrigins() {
        return mcpAllowedOrigins;
    }

    public AgentMemoryConfig withMvp2Options(
            IndexMode newIndexMode,
            int newHnswExactThreshold,
            int newSegmentMaxRecords,
            boolean newEnforceTenantQuota,
            boolean newMcpEnabled,
            Set<String> newMcpAllowedOrigins) {
        return new AgentMemoryConfig(
                enabled, host, port, tokensFile, portFile, indexBudgetBytes, maxRecordsPerNamespace,
                maxIdempotencyEntries, httpWorkerThreads, httpMaxConcurrentRequests, maxRequestBytes,
                maxSearchResponseBytes, snippetMaxChars, episodicMaxEventsPerBucket,
                episodicMaxBucketsPerSession, episodicBucketTtlMillis, allowInsecureResp,
                newIndexMode, hnswM, hnswEfConstruction, hnswEfSearch,
                newHnswExactThreshold, newSegmentMaxRecords, newEnforceTenantQuota,
                newMcpEnabled, newMcpAllowedOrigins);
    }

    /** 脱敏配置摘要（绝不包含 token 明文或完整磁盘敏感路径）。 */
    public String describe() {
        return "enabled=" + enabled
                + " host=" + host
                + " port=" + port
                + " tokensFile=" + (tokensFile == null ? "<none>" : tokensFile.getFileName())
                + " indexMode=" + indexMode.configValue()
                + " indexBudgetBytes=" + indexBudgetBytes
                + " enforceTenantQuota=" + enforceTenantQuota
                + " segmentMaxRecords=" + segmentMaxRecords
                + " mcpEnabled=" + mcpEnabled
                + " maxRecordsPerNamespace=" + maxRecordsPerNamespace
                + " maxIdempotencyEntries=" + maxIdempotencyEntries
                + " httpWorkers=" + httpWorkerThreads
                + " maxConcurrent=" + httpMaxConcurrentRequests
                + " allowInsecureResp=" + allowInsecureResp;
    }

    private static Set<String> parseOriginSet(String raw) {
        if (isBlank(raw)) {
            return Set.of();
        }
        Set<String> origins = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                origins.add(trimmed);
            }
        }
        return origins.isEmpty() ? Set.of() : Set.copyOf(origins);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadYamlSection(Path yamlConfigFile) {
        if (yamlConfigFile == null || !Files.exists(yamlConfigFile) || !Files.isRegularFile(yamlConfigFile)) {
            return Map.of();
        }
        try {
            String raw = Files.readString(yamlConfigFile, StandardCharsets.UTF_8);
            Object parsed = new Yaml().load(raw);
            if (!(parsed instanceof Map<?, ?> root)) {
                return Map.of();
            }
            Object section = root.get("agent-memory");
            if (section == null) {
                return Map.of();
            }
            if (!(section instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException("YAML section 'agent-memory' must be a mapping");
            }
            return (Map<String, Object>) m;
        } catch (IOException ex) {
            throw new IllegalStateException("failed to read YAML config for agent-memory", ex);
        }
    }

    private static String rawLookupNoYaml(
            String key,
            Map<String, String> cli,
            Function<String, String> sysProps,
            Function<String, String> env) {
        String cliVal = cli.get("agent-memory." + key);
        if (!isBlank(cliVal)) {
            return cliVal.trim();
        }
        String propVal = sysProps == null ? null : sysProps.apply("tieringkv.agent-memory." + key);
        if (!isBlank(propVal)) {
            return propVal.trim();
        }
        String envKey = "TIERING_AGENT_MEMORY_" + key.toUpperCase(Locale.ROOT).replace('-', '_');
        String envVal = env == null ? null : env.apply(envKey);
        if (!isBlank(envVal)) {
            return envVal.trim();
        }
        return null;
    }

    private static String rawLookup(
            String key,
            Map<String, String> cli,
            Map<String, Object> yaml,
            Function<String, String> sysProps,
            Function<String, String> env) {
        String direct = rawLookupNoYaml(key, cli, sysProps, env);
        if (!isBlank(direct)) {
            return direct;
        }
        Object yamlVal = yaml.get(key);
        return yamlVal == null ? null : String.valueOf(yamlVal).trim();
    }

    private static boolean parseStrictBoolean(String key, String val) {
        String lower = val.toLowerCase(Locale.ROOT);
        if ("true".equals(lower)) {
            return true;
        }
        if ("false".equals(lower)) {
            return false;
        }
        throw new IllegalArgumentException("invalid boolean for agent-memory." + key + ": " + val);
    }

    private static String resolveString(
            String key,
            String fallback,
            Map<String, String> cli,
            Map<String, Object> yaml,
            Function<String, String> sysProps,
            Function<String, String> env) {
        String val = rawLookup(key, cli, yaml, sysProps, env);
        return isBlank(val) ? fallback : val;
    }

    private static boolean resolveBoolean(
            String key,
            boolean fallback,
            Map<String, String> cli,
            Map<String, Object> yaml,
            Function<String, String> sysProps,
            Function<String, String> env) {
        String val = rawLookup(key, cli, yaml, sysProps, env);
        if (isBlank(val)) {
            return fallback;
        }
        return parseStrictBoolean(key, val);
    }

    private static int resolveInt(
            String key,
            int fallback,
            Map<String, String> cli,
            Map<String, Object> yaml,
            Function<String, String> sysProps,
            Function<String, String> env) {
        String val = rawLookup(key, cli, yaml, sysProps, env);
        if (isBlank(val)) {
            return fallback;
        }
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid integer for agent-memory." + key + ": " + val, ex);
        }
    }

    private static long resolveLong(
            String key,
            long fallback,
            Map<String, String> cli,
            Map<String, Object> yaml,
            Function<String, String> sysProps,
            Function<String, String> env) {
        String val = rawLookup(key, cli, yaml, sysProps, env);
        if (isBlank(val)) {
            return fallback;
        }
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid long for agent-memory." + key + ": " + val, ex);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
