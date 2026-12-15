package io.tieringkv.runtime;

import io.tieringkv.ServerVersion;
import io.tieringkv.command.Command;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.command.RuntimeConfigBridge;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.execution.BoundedVirtualKeyExecutor;
import io.tieringkv.execution.CommandExecutor;
import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.observability.ServerInfoProvider;
import io.tieringkv.observability.SlowLog;
import io.tieringkv.observability.tracing.Tracer;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespDecoder;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.runtime.CoordinatorRuntime.RegionEndpoint;
import io.tieringkv.runtime.CoordinatorRuntime.RuntimeCoordinator;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.storage.StorageEngine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Redis RESP 网关运行时（ADR-0093 + M2-A1）：
 * 复用 Netty {@link TieringKvServer} 与全量 {@link CommandEngine}，
 * 经 {@link CoordinatorStorageEngine} 将请求路由至多 Region 分布式事务协调器。
 */
public final class GatewayRuntime {

    private static final Logger log = LoggerFactory.getLogger(GatewayRuntime.class);

    /** Gateway 默认最大在途并发许可（Wave 11A / ADR-0399：适配 c=64 P=8 512 流水线并发，仍受 MAX_INFLIGHT_LIMIT=4096 封顶）。 */
    public static final int DEFAULT_GATEWAY_MAX_INFLIGHT = 1024;
    public static final String SYSPROP_GATEWAY_MAX_INFLIGHT = "tieringkv.gateway.max-inflight";
    public static final String SYSPROP_GATEWAY_ASYNC_GET = "tieringkv.gateway.async-get";
    public static final String ENV_GATEWAY_MAX_INFLIGHT = "TIERING_GATEWAY_MAX_INFLIGHT";
    public static final String ENV_GATEWAY_ASYNC_GET = "TIERING_GATEWAY_ASYNC_GET";

    private GatewayRuntime() {
    }

    public static void start(Map<String, String> options) throws Exception {
        start(options, null);
    }

    /** 启动 Netty RESP 网关并阻塞至进程退出。 */
    public static void start(Map<String, String> options,
                             Tracer tracer) throws Exception {
        String password = resolvePassword(options, System::getenv);
        ServerConfig.TlsConfig tlsConfig = resolveTlsConfig(options, System::getenv);
        int maxInFlight = resolveMaxInFlight(options, System::getProperty, System::getenv);
        boolean asyncGetEnabled = resolveAsyncGetEnabled(options, System::getProperty, System::getenv);
        boolean fastCommandEnabled = resolveFastCommandEnabled(options, System::getProperty, System::getenv);
        RuntimeCoordinator coordinator = RuntimeCoordinator.start(options);
        int port = TxnRuntimeMain.port(options, "gateway-port", 6379);
        RunningGateway gateway = startServer(
                coordinator, port, password, tlsConfig, maxInFlight, asyncGetEnabled, fastCommandEnabled);
        log.info("GatewayRuntime {} ready on {} (tls={}, auth={}, maxInFlight={}, asyncGet={}, fastCmd={})",
                coordinator.nodeId(), gateway.port(),
                tlsConfig.enabled(), password != null && !password.isBlank(),
                maxInFlight, asyncGetEnabled, fastCommandEnabled);
        Runtime.getRuntime().addShutdownHook(new Thread(gateway::close));
        gateway.awaitTermination();
    }

    /** 解析网关认证口令：优先 CLI --password，缺省回退 TIERING_PASSWORD 环境变量（ADR-0383）。 */
    static String resolvePassword(Map<String, String> options, Function<String, String> envLookup) {
        String fromOpt = options == null ? null : options.get("password");
        if (fromOpt != null && !fromOpt.isBlank()) {
            return fromOpt;
        }
        String fromEnv = envLookup == null ? null : envLookup.apply("TIERING_PASSWORD");
        return (fromEnv == null || fromEnv.isBlank()) ? null : fromEnv;
    }

    /** 解析网关 TLS/mTLS 配置：优先 CLI --tls-*，缺省回退 TIERING_TLS_* 环境变量，启用时 Fail-Closed 校验文件。 */
    static ServerConfig.TlsConfig resolveTlsConfig(Map<String, String> options, Function<String, String> envLookup) {
        String enabledRaw = firstNonBlank(options, "tls-enabled", envLookup, "TIERING_TLS_ENABLED");
        if (!"true".equalsIgnoreCase(enabledRaw)) {
            return ServerConfig.TlsConfig.disabled();
        }
        String certRaw = firstNonBlank(options, "tls-cert-path", envLookup, "TIERING_TLS_CERT_PATH");
        String keyRaw = firstNonBlank(options, "tls-key-path", envLookup, "TIERING_TLS_KEY_PATH");
        if (certRaw == null || keyRaw == null) {
            throw new IllegalArgumentException(
                    "gateway TLS enabled requires tls-cert-path/TIERING_TLS_CERT_PATH and tls-key-path/TIERING_TLS_KEY_PATH");
        }
        Path certPath = requireReadableFile(certRaw, "tls-cert-path");
        Path keyPath = requireReadableFile(keyRaw, "tls-key-path");
        boolean requireClientAuth = "true".equalsIgnoreCase(
                firstNonBlank(options, "tls-require-client-auth", envLookup, "TIERING_TLS_REQUIRE_CLIENT_AUTH"));
        String caRaw = firstNonBlank(options, "tls-ca-path", envLookup, "TIERING_TLS_CA_PATH");
        Path caPath = null;
        if (caRaw != null) {
            caPath = requireReadableFile(caRaw, "tls-ca-path");
        } else if (requireClientAuth) {
            throw new IllegalArgumentException(
                    "gateway mTLS (require-client-auth=true) requires tls-ca-path/TIERING_TLS_CA_PATH");
        }
        return new ServerConfig.TlsConfig(true, certPath, keyPath, caPath, requireClientAuth);
    }

    private static String firstNonBlank(Map<String, String> options, String optKey,
                                        Function<String, String> envLookup, String envKey) {
        String v = options == null ? null : options.get(optKey);
        if (v != null && !v.isBlank()) {
            return v.trim();
        }
        String e = envLookup == null ? null : envLookup.apply(envKey);
        return (e == null || e.isBlank()) ? null : e.trim();
    }

    private static Path requireReadableFile(String rawPath, String label) {
        Path p = Path.of(rawPath);
        if (!Files.isRegularFile(p) || !Files.isReadable(p)) {
            throw new IllegalArgumentException("gateway " + label + " is missing or unreadable: " + p);
        }
        return p;
    }

    /** 解析网关最大在途并发许可（兼容旧 2 参签名）：CLI > JVM -D > ENV > 默认 1024。 */
    static int resolveMaxInFlight(Map<String, String> options, Function<String, String> envLookup) {
        return resolveMaxInFlight(options, System::getProperty, envLookup);
    }

    /** 解析网关最大在途并发许可（ADR-0394 + Wave 11A / ADR-0399）：CLI > JVM -D > ENV > 默认 1024。 */
    static int resolveMaxInFlight(Map<String, String> options,
                                  Function<String, String> propLookup,
                                  Function<String, String> envLookup) {
        String raw = firstNonBlank(options, "gateway-max-inflight",
                propLookup, SYSPROP_GATEWAY_MAX_INFLIGHT,
                envLookup, ENV_GATEWAY_MAX_INFLIGHT);
        if (raw == null) {
            return DEFAULT_GATEWAY_MAX_INFLIGHT;
        }
        try {
            int parsed = Integer.parseInt(raw);
            return Math.max(16, Math.min(BoundedVirtualKeyExecutor.MAX_INFLIGHT_LIMIT, parsed));
        } catch (NumberFormatException ignored) {
            return DEFAULT_GATEWAY_MAX_INFLIGHT;
        }
    }

    /** 解析 Gateway 无冲突异步直通 GET 开关（Wave 11A / ADR-0399）：CLI > JVM -D > ENV > 默认 true。 */
    static boolean resolveAsyncGetEnabled(Map<String, String> options,
                                          Function<String, String> propLookup,
                                          Function<String, String> envLookup) {
        String raw = firstNonBlank(options, "gateway-async-get",
                propLookup, SYSPROP_GATEWAY_ASYNC_GET,
                envLookup, ENV_GATEWAY_ASYNC_GET);
        if (raw == null) {
            return true;
        }
        return !"false".equalsIgnoreCase(raw) && !"0".equals(raw);
    }

    private static String firstNonBlank(Map<String, String> options, String optKey,
                                        Function<String, String> propLookup, String propKey,
                                        Function<String, String> envLookup, String envKey) {
        String v = options == null ? null : options.get(optKey);
        if (v != null && !v.isBlank()) {
            return v.trim();
        }
        String p = propLookup == null ? null : propLookup.apply(propKey);
        if (p != null && !p.isBlank()) {
            return p.trim();
        }
        String e = envLookup == null ? null : envLookup.apply(envKey);
        return (e == null || e.isBlank()) ? null : e.trim();
    }

    /** 解析 RESP2 FastCommand 直解开关（Wave 11C / ADR-0401）：CLI > JVM -D > ENV > 默认 true。 */
    static boolean resolveFastCommandEnabled(Map<String, String> options,
                                             Function<String, String> propLookup,
                                             Function<String, String> envLookup) {
        String cli = options == null ? null : options.get("resp-fast-command");
        return RespDecoder.resolveFastCommandEnabled(cli, null, propLookup, envLookup);
    }

    /** 可测试启停句柄：直接绑定已启动的 RuntimeCoordinator（默认关闭 TLS）。 */
    public static RunningGateway startServer(RuntimeCoordinator coordinator,
                                             int port,
                                             String password) throws InterruptedException {
        return startServer(coordinator, port, password, ServerConfig.TlsConfig.disabled(),
                DEFAULT_GATEWAY_MAX_INFLIGHT,
                resolveAsyncGetEnabled(null, System::getProperty, System::getenv));
    }

    /** 可测试启停句柄：直接绑定已启动的 RuntimeCoordinator 并支持 TLS/mTLS（ADR-0383）。 */
    public static RunningGateway startServer(RuntimeCoordinator coordinator,
                                             int port,
                                             String password,
                                             ServerConfig.TlsConfig tlsConfig) throws InterruptedException {
        return startServer(coordinator, port, password, tlsConfig,
                DEFAULT_GATEWAY_MAX_INFLIGHT,
                resolveAsyncGetEnabled(null, System::getProperty, System::getenv));
    }

    /** 可测试启停句柄：直接绑定已启动的 RuntimeCoordinator，支持 TLS/mTLS 与有界并发上限（ADR-0394）。 */
    public static RunningGateway startServer(RuntimeCoordinator coordinator,
                                             int port,
                                             String password,
                                             ServerConfig.TlsConfig tlsConfig,
                                             int maxInFlight) throws InterruptedException {
        return startServer(coordinator, port, password, tlsConfig, maxInFlight,
                resolveAsyncGetEnabled(null, System::getProperty, System::getenv));
    }

    /** 可测试启停句柄：完整控制 TLS/mTLS、有界并发上限与无冲突异步直通 GET 开关（Wave 11A / ADR-0399）。 */
    public static RunningGateway startServer(RuntimeCoordinator coordinator,
                                             int port,
                                             String password,
                                             ServerConfig.TlsConfig tlsConfig,
                                             int maxInFlight,
                                             boolean asyncGetEnabled) throws InterruptedException {
        return startServer(coordinator, port, password, tlsConfig, maxInFlight, asyncGetEnabled,
                RespDecoder.resolveFastCommandEnabled());
    }

    /** 可测试启停句柄：完整控制 TLS/mTLS、有界并发上限、异步直通 GET 与 FastCommand 开关（Wave 11C / ADR-0401）。 */
    public static RunningGateway startServer(RuntimeCoordinator coordinator,
                                             int port,
                                             String password,
                                             ServerConfig.TlsConfig tlsConfig,
                                             int maxInFlight,
                                             boolean asyncGetEnabled,
                                             boolean fastCommandEnabled) throws InterruptedException {
        CoordinatorStorageEngine storage = new CoordinatorStorageEngine(coordinator, asyncGetEnabled);
        AclPolicy aclPolicy = new AclPolicy();
        if (password != null && !password.isBlank()) {
            aclPolicy.configureRequirePass(password);
        }
        MetricsRegistry metrics = new MetricsRegistry();
        ServerConfig.TlsConfig effectiveTls = tlsConfig == null ? ServerConfig.TlsConfig.disabled() : tlsConfig;
        ServerConfig config = new ServerConfig(
                "0.0.0.0", port, 10_000, 0, password, effectiveTls, fastCommandEnabled);
        TieringKvServer.RuntimeOptions options =
                new TieringKvServer.RuntimeOptions(config.maxClients(), config.idleTimeoutSeconds());
        RuntimeConfigBridge runtimeConfig = RuntimeConfigBridge.builder()
                .maxClients(options::maxClients, options::setMaxClients)
                .timeout(options::idleTimeoutSeconds, options::setIdleTimeoutSeconds)
                .requirePass(aclPolicy::requiresAuthForAnonymous, aclPolicy::configureRequirePass)
                .build();
        SlowLog slowLog = new SlowLog(10_000L, 128);
        PhysicalSnapshotCoordinator snapshotCoordinator =
                new PhysicalSnapshotCoordinator(storage::checkpointAll);
        ServerInfoProvider info = new ServerInfoProvider(
                metrics, null, storage::size, port, ServerVersion.current(),
                null, null, null, snapshotCoordinator);
        Supplier<String> clusterSection = () -> renderClusterSection(coordinator);
        Supplier<String> txnSection = () -> coordinator.metrics().sectionText();
        Supplier<String> pitrSection = () -> renderPitrSection(coordinator);
        Map<String, Supplier<String>> infoSections = new LinkedHashMap<>(info.sections());
        infoSections.put("cluster", clusterSection);
        infoSections.put("transaction", txnSection);
        infoSections.put("txn", txnSection);
        infoSections.put("pitr", pitrSection);
        Supplier<String> fullInfo = () -> info.render()
                + clusterSection.get()
                + txnSection.get()
                + pitrSection.get();
        List<Command> gatewayCommands = List.of(
                createClusterTsoCommand(coordinator),
                createClusterPitrFlushCommand(coordinator));
        int effectiveMaxInFlight = Math.max(16,
                Math.min(BoundedVirtualKeyExecutor.MAX_INFLIGHT_LIMIT, maxInFlight));
        CommandExecutor executor = new BoundedVirtualKeyExecutor(
                BoundedVirtualKeyExecutor.DEFAULT_STRIPES,
                effectiveMaxInFlight,
                effectiveMaxInFlight * 16,
                "gateway-resp-" + coordinator.nodeId());
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefaultWithRuntime(
                        fullInfo, Map.copyOf(infoSections), null, null, null,
                        aclPolicy, runtimeConfig, slowLog, snapshotCoordinator, null,
                        gatewayCommands),
                storage, executor, null, aclPolicy, slowLog);
        TieringKvServer server = new TieringKvServer(config, engine, metrics, options);
        server.start();
        return new RunningGateway(coordinator, executor, server, snapshotCoordinator);
    }

    private static String renderClusterSection(RuntimeCoordinator coordinator) {
        StringBuilder sb = new StringBuilder("# Cluster\r\n");
        sb.append("cluster_enabled:1\r\n");
        sb.append("cluster_mode:distributed\r\n");
        sb.append("cluster_node_id:").append(coordinator.nodeId()).append("\r\n");
        sb.append("cluster_regions:").append(coordinator.regions().size()).append("\r\n");
        sb.append("cluster_slots_total:16384\r\n");
        for (RegionEndpoint ep : coordinator.regionEndpoints()) {
            sb.append("region_").append(ep.index()).append(':')
                    .append(ep.regionId()).append('@')
                    .append(ep.host()).append(':').append(ep.port()).append("\r\n");
        }
        return sb.toString();
    }

    private static String renderPitrSection(RuntimeCoordinator coordinator) {
        ClusterArchiveConfig cfg = coordinator.archiveConfig();
        boolean enabled = cfg != null && cfg.enabled() && coordinator.archiveStore() != null;
        StringBuilder sb = new StringBuilder("# PITR\r\n");
        sb.append("cluster_pitr_enabled:").append(enabled ? 1 : 0).append("\r\n");
        sb.append("cluster_pitr_backend:").append(enabled ? cfg.backend() : "disabled").append("\r\n");
        sb.append("cluster_pitr_cluster_id:").append(cfg == null ? "default" : cfg.clusterId()).append("\r\n");
        sb.append("cluster_tso_last:").append(coordinator.lastTsoAllocated()).append("\r\n");
        return sb.toString();
    }

    private static Command createClusterTsoCommand(RuntimeCoordinator coordinator) {
        return new Command() {
            @Override
            public String name() {
                return "cluster.tso";
            }

            @Override
            public RespValue execute(List<byte[]> args, StorageEngine storage) {
                if (!args.isEmpty()) {
                    return RespError.wrongArity(name());
                }
                try {
                    long ts = coordinator.oracle().nextTimestamp();
                    return new RespBulkString(Long.toString(ts).getBytes(StandardCharsets.UTF_8));
                } catch (RuntimeException ex) {
                    return new RespError("ERR cluster TSO failed: " + ex.getMessage());
                }
            }
        };
    }

    private static Command createClusterPitrFlushCommand(RuntimeCoordinator coordinator) {
        return new Command() {
            @Override
            public String name() {
                return "cluster.pitr.flush";
            }

            @Override
            public RespValue execute(List<byte[]> args, StorageEngine storage) {
                if (!args.isEmpty()) {
                    return RespError.wrongArity(name());
                }
                try {
                    String summary = coordinator.flushPitrArchives();
                    return new RespBulkString(summary.getBytes(StandardCharsets.UTF_8));
                } catch (IOException | RuntimeException ex) {
                    return new RespError("ERR cluster PITR flush failed: " + ex.getMessage());
                }
            }
        };
    }

    public static final class RunningGateway implements AutoCloseable {
        private final RuntimeCoordinator coordinator;
        private final CommandExecutor executor;
        private final TieringKvServer server;
        private final PhysicalSnapshotCoordinator snapshotCoordinator;

        RunningGateway(RuntimeCoordinator coordinator, CommandExecutor executor,
                       TieringKvServer server, PhysicalSnapshotCoordinator snapshotCoordinator) {
            this.coordinator = coordinator;
            this.executor = executor;
            this.server = server;
            this.snapshotCoordinator = snapshotCoordinator;
        }

        public int port() {
            return server.boundPort();
        }

        public void awaitTermination() throws InterruptedException {
            server.awaitTermination();
        }

        @Override
        public void close() {
            server.shutdown();
            snapshotCoordinator.close();
            executor.close();
            try {
                coordinator.close();
            } catch (Exception ignored) {
                // 停机路径尽力清理
            }
        }
    }

    /**
     * 工作执行器（ADR-0331，TD-002）：JDK 21 反射创建虚拟线程执行器，
     * JDK 17 回退 cached pool（POC 开关 --virtual-threads true）。
     */
    static ExecutorService createWorkerExecutor(boolean virtualThreads) {
        if (!virtualThreads) {
            return Executors.newCachedThreadPool();
        }
        try {
            return (ExecutorService) Executors.class
                    .getMethod("newVirtualThreadPerTaskExecutor")
                    .invoke(null);
        } catch (ReflectiveOperationException e) {
            return Executors.newCachedThreadPool();
        }
    }

    /**
     * 解析 RESP2 命令数组（ADR-0343）：{@code *N} 后跟 N 个
     * {@code $len\r\n<bytes>\r\n} bulk。EOF 返回 null（连接关闭）。
     * 非数组/截断/非法长度抛 IOException，由 serve 的异常边界兜底。
     */
    static String[] parseCommand(BufferedReader in) throws IOException {
        String line = in.readLine();
        if (line == null) {
            return null;
        }
        if (!line.startsWith("*")) {
            throw new IOException("expected RESP array, got: " + line);
        }
        int argc;
        try {
            argc = Integer.parseInt(line.substring(1));
        } catch (NumberFormatException e) {
            throw new IOException("invalid RESP array length", e);
        }
        if (argc <= 0) {
            throw new IOException("invalid RESP array length: " + argc);
        }
        String[] parts = new String[argc];
        for (int i = 0; i < argc; i++) {
            String lenLine = in.readLine();
            if (lenLine == null || !lenLine.startsWith("$")) {
                throw new IOException("expected RESP bulk string");
            }
            int len;
            try {
                len = Integer.parseInt(lenLine.substring(1));
            } catch (NumberFormatException e) {
                throw new IOException("invalid RESP bulk length", e);
            }
            if (len < 0) {
                throw new IOException("negative RESP bulk length: " + len);
            }
            char[] buf = new char[len];
            int read = 0;
            while (read < len) {
                int n = in.read(buf, read, len - read);
                if (n == -1) {
                    throw new IOException("truncated RESP bulk string");
                }
                read += n;
            }
            if (in.read() != '\r' || in.read() != '\n') {
                throw new IOException("malformed RESP bulk terminator");
            }
            parts[i] = new String(buf);
        }
        return parts;
    }

    static void writeSimple(OutputStream out, String value)
            throws IOException {
        out.write(('+' + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    static void writeError(OutputStream out, String message)
            throws IOException {
        out.write(('-' + message + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    static void writeBulk(OutputStream out, byte[] value)
            throws IOException {
        out.write(("$" + value.length + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(value);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    static void writeNullBulk(OutputStream out) throws IOException {
        out.write("$-1\r\n".getBytes(StandardCharsets.UTF_8));
    }

}
