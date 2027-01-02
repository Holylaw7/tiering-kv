package io.tieringkv.webconsole.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/** 控制台可配置项（前缀 console.*）。 */
@ConfigurationProperties(prefix = "console")
public class ConsoleProperties {

    private final Jwt jwt = new Jwt();
    private final Cors cors = new Cors();
    private final Metrics metrics = new Metrics();
    private final Backup backup = new Backup();
    private final Terminal terminal = new Terminal();
    private final Bootstrap bootstrap = new Bootstrap();
    private final Pool pool = new Pool();
    private final Security security = new Security();
    private final Kubernetes kubernetes = new Kubernetes();
    private final Stream stream = new Stream();
    private final Oidc oidc = new Oidc();
    private final Ops ops = new Ops();
    private final Request request = new Request();

    public Jwt getJwt() {
        return jwt;
    }

    public Cors getCors() {
        return cors;
    }

    public Metrics getMetrics() {
        return metrics;
    }

    public Backup getBackup() {
        return backup;
    }

    public Terminal getTerminal() {
        return terminal;
    }

    public Bootstrap getBootstrap() {
        return bootstrap;
    }

    public Pool getPool() {
        return pool;
    }

    public Security getSecurity() {
        return security;
    }

    public Kubernetes getKubernetes() {
        return kubernetes;
    }

    public Stream getStream() {
        return stream;
    }

    public Oidc getOidc() {
        return oidc;
    }

    public Ops getOps() {
        return ops;
    }

    public Request getRequest() {
        return request;
    }

    /** 启动引导：{@code name@host:port}，为空则沿用数据库中的实例；可选口令与 TLS/CA 仅在显式提供时同步（ADR-0383）。 */
    public static class Bootstrap {
        private String instance;
        /** 引导实例 RESP AUTH 访问口令（CONSOLE_BOOTSTRAP_INSTANCE_PASSWORD）；为空时不覆盖既有实例口令。 */
        private String instancePassword;
        /** 引导实例是否启用 TLS（CONSOLE_BOOTSTRAP_INSTANCE_TLS_ENABLED）；null 时不覆盖既有实例配置。 */
        private Boolean instanceTlsEnabled;
        /** 引导实例 TLS 主机名校验开关（CONSOLE_BOOTSTRAP_INSTANCE_TLS_VERIFY_HOSTNAME）；null 时不覆盖既有配置。 */
        private Boolean instanceTlsVerifyHostname;
        /** 引导实例自定义 CA PEM 文件路径（CONSOLE_BOOTSTRAP_INSTANCE_TLS_CA_CERT_PATH）；为空时不覆盖既有 CA。 */
        private String instanceTlsCaCertPath;
        /** 生产环境必须显式提供的初始管理员口令（ADR-0368）；dev/test 为空时用默认值。 */
        private String adminPassword;
        /** 初始管理员用户名，默认 admin。 */
        private String adminUsername = "admin";

        public String getInstance() {
            return instance;
        }

        public void setInstance(String instance) {
            this.instance = instance;
        }

        public String getInstancePassword() {
            return instancePassword;
        }

        public void setInstancePassword(String instancePassword) {
            this.instancePassword = instancePassword;
        }

        public Boolean getInstanceTlsEnabled() {
            return instanceTlsEnabled;
        }

        public void setInstanceTlsEnabled(Boolean instanceTlsEnabled) {
            this.instanceTlsEnabled = instanceTlsEnabled;
        }

        public Boolean getInstanceTlsVerifyHostname() {
            return instanceTlsVerifyHostname;
        }

        public void setInstanceTlsVerifyHostname(Boolean instanceTlsVerifyHostname) {
            this.instanceTlsVerifyHostname = instanceTlsVerifyHostname;
        }

        public String getInstanceTlsCaCertPath() {
            return instanceTlsCaCertPath;
        }

        public void setInstanceTlsCaCertPath(String instanceTlsCaCertPath) {
            this.instanceTlsCaCertPath = instanceTlsCaCertPath;
        }

        public String getAdminPassword() {
            return adminPassword;
        }

        public void setAdminPassword(String adminPassword) {
            this.adminPassword = adminPassword;
        }

        public String getAdminUsername() {
            return adminUsername;
        }

        public void setAdminUsername(String adminUsername) {
            this.adminUsername = adminUsername;
        }
    }

    public static class Jwt {
        private String secret;
        private long ttlMinutes = 720;

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret;
        }

        public long getTtlMinutes() {
            return ttlMinutes;
        }

        public void setTtlMinutes(long ttlMinutes) {
            this.ttlMinutes = ttlMinutes;
        }
    }

    public static class Cors {
        private List<String> allowedOrigins = new ArrayList<>(List.of("http://localhost:5173"));

        public List<String> getAllowedOrigins() {
            return allowedOrigins;
        }

        public void setAllowedOrigins(List<String> allowedOrigins) {
            this.allowedOrigins = allowedOrigins;
        }
    }

    public static class Metrics {
        private long intervalMs = 5000;
        private int retentionHours = 72;
        private int connectTimeoutMs = 2000;
        private int readTimeoutMs = 3000;

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getRetentionHours() {
            return retentionHours;
        }

        public void setRetentionHours(int retentionHours) {
            this.retentionHours = retentionHours;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }
    }

    public static class Backup {
        private String dir = "./backups";
        /** 存储类型：local（默认本地/共享卷），预留 s3 扩展。 */
        private String storageType = "local";
        /** 是否使用 GZIP 流式压缩导出（.jsonl.gz）；恢复自动识别压缩与明文。 */
        private boolean compress = true;
        /** 单次导出最大键数；0 表示不设硬上限，流式导出全库。 */
        private long maxKeys = 0;
        /** SCAN 每批次键数。 */
        private int scanCount = 500;
        private Retention retention = new Retention();
        private Schedule schedule = new Schedule();
        private S3 s3 = new S3();

        public String getDir() {
            return dir;
        }

        public void setDir(String dir) {
            this.dir = dir;
        }

        public String getStorageType() {
            return storageType;
        }

        public void setStorageType(String storageType) {
            this.storageType = storageType;
        }

        public boolean isCompress() {
            return compress;
        }

        public void setCompress(boolean compress) {
            this.compress = compress;
        }

        public long getMaxKeys() {
            return maxKeys;
        }

        public void setMaxKeys(long maxKeys) {
            this.maxKeys = maxKeys;
        }

        public int getScanCount() {
            return scanCount;
        }

        public void setScanCount(int scanCount) {
            this.scanCount = scanCount;
        }

        private Capacity capacity = new Capacity();

        public Capacity getCapacity() {
            return capacity;
        }

        public void setCapacity(Capacity capacity) {
            this.capacity = capacity;
        }

        public Retention getRetention() {
            return retention;
        }

        public void setRetention(Retention retention) {
            this.retention = retention;
        }

        public Schedule getSchedule() {
            return schedule;
        }

        public void setSchedule(Schedule schedule) {
            this.schedule = schedule;
        }

        public S3 getS3() {
            return s3;
        }

        public void setS3(S3 s3) {
            this.s3 = s3;
        }
    }

    /** S3 / MinIO 共享对象存储备份配置（N1-A）。 */
    public static class S3 {
        private String endpoint;
        private String region = "us-east-1";
        private String bucket;
        private String prefix = "backups/";
        private String accessKey;
        private String secretKey;
        private boolean pathStyleAccess = true;
        /** 远端对象存储软配额（字节），0 表示不限额，仅校验本地暂存盘空间。 */
        private long quotaBytes = 0;
        private boolean autoCreateBucket = true;
        private String stagingDir = System.getProperty("java.io.tmpdir", "/tmp") + "/tiering-console-staging";
        private int connectTimeoutMs = 5000;
        private int socketTimeoutMs = 30000;
        private int apiCallTimeoutMs = 60000;

        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
        public String getRegion() { return region; }
        public void setRegion(String region) { this.region = region; }
        public String getBucket() { return bucket; }
        public void setBucket(String bucket) { this.bucket = bucket; }
        public String getPrefix() { return prefix; }
        public void setPrefix(String prefix) { this.prefix = prefix; }
        public String getAccessKey() { return accessKey; }
        public void setAccessKey(String accessKey) { this.accessKey = accessKey; }
        public String getSecretKey() { return secretKey; }
        public void setSecretKey(String secretKey) { this.secretKey = secretKey; }
        public boolean isPathStyleAccess() { return pathStyleAccess; }
        public void setPathStyleAccess(boolean pathStyleAccess) { this.pathStyleAccess = pathStyleAccess; }
        public long getQuotaBytes() { return quotaBytes; }
        public void setQuotaBytes(long quotaBytes) { this.quotaBytes = quotaBytes; }
        public boolean isAutoCreateBucket() { return autoCreateBucket; }
        public void setAutoCreateBucket(boolean autoCreateBucket) { this.autoCreateBucket = autoCreateBucket; }
        public String getStagingDir() { return stagingDir; }
        public void setStagingDir(String stagingDir) { this.stagingDir = stagingDir; }
        public int getConnectTimeoutMs() { return connectTimeoutMs; }
        public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }
        public int getSocketTimeoutMs() { return socketTimeoutMs; }
        public void setSocketTimeoutMs(int socketTimeoutMs) { this.socketTimeoutMs = socketTimeoutMs; }
        public int getApiCallTimeoutMs() { return apiCallTimeoutMs; }
        public void setApiCallTimeoutMs(int apiCallTimeoutMs) { this.apiCallTimeoutMs = apiCallTimeoutMs; }

        @Override
        public String toString() {
            return "S3{endpoint=" + endpoint + ", region=" + region
                    + ", bucket=" + bucket + ", prefix=" + prefix
                    + ", pathStyleAccess=" + pathStyleAccess + "}";
        }
    }

    /** 备份容量保护配置（ADR-0369）。 */
    public static class Capacity {
        /** 导出后必须保留的最小可用空间。 */
        private long minFreeBytes = 512L * 1024 * 1024;
        /** 无历史备份时的估算下限。 */
        private long estimateFloorBytes = 16L * 1024 * 1024;
        /** 有历史备份时按最近一次大小乘该系数估算。 */
        private double estimateFactor = 1.25;

        public long getMinFreeBytes() { return minFreeBytes; }
        public void setMinFreeBytes(long minFreeBytes) { this.minFreeBytes = minFreeBytes; }
        public long getEstimateFloorBytes() { return estimateFloorBytes; }
        public void setEstimateFloorBytes(long estimateFloorBytes) { this.estimateFloorBytes = estimateFloorBytes; }
        public double getEstimateFactor() { return estimateFactor; }
        public void setEstimateFactor(double estimateFactor) { this.estimateFactor = estimateFactor; }
    }

    /**
     * 备份保留配置（ADR-0367）。
     *
     * <p>只约束"保留多少个成功备份"，不保证磁盘占用，磁盘水位由容量保护单独处理。
     */
    public static class Retention {
        /** 每个实例保留的最近成功备份数量；实例可用 backup_retention 覆盖。 */
        private int defaultCount = 10;
        /** FAILED 记录保留天数。 */
        private int failedDays = 7;
        /** 认领后超过该分钟数仍未删完，允许其他实例接手。 */
        private int claimTimeoutMinutes = 30;
        /** 孤儿文件的宽限分钟数（避免误删正在写入的备份）。 */
        private int orphanGraceMinutes = 60;
        /** 定时清理间隔（毫秒），默认 1 小时。 */
        private long intervalMs = 3_600_000L;
        /** 是否启用定时清理。 */
        private boolean enabled = true;

        public int getDefaultCount() { return defaultCount; }
        public void setDefaultCount(int defaultCount) { this.defaultCount = defaultCount; }
        public int getFailedDays() { return failedDays; }
        public void setFailedDays(int failedDays) { this.failedDays = failedDays; }
        public int getClaimTimeoutMinutes() { return claimTimeoutMinutes; }
        public void setClaimTimeoutMinutes(int claimTimeoutMinutes) { this.claimTimeoutMinutes = claimTimeoutMinutes; }
        public int getOrphanGraceMinutes() { return orphanGraceMinutes; }
        public void setOrphanGraceMinutes(int orphanGraceMinutes) { this.orphanGraceMinutes = orphanGraceMinutes; }
        public long getIntervalMs() { return intervalMs; }
        public void setIntervalMs(long intervalMs) { this.intervalMs = intervalMs; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    /** 定时备份策略轮询配置（v6.1.0 A2）。 */
    public static class Schedule {
        /** 是否开启后台定时备份调度器。 */
        private boolean enabled = true;
        /** 轮询到期策略的间隔（毫秒），默认 30 秒。 */
        private long pollIntervalMs = 30_000L;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public long getPollIntervalMs() { return pollIntervalMs; }
        public void setPollIntervalMs(long pollIntervalMs) { this.pollIntervalMs = pollIntervalMs; }
    }

    public static class Terminal {
        private List<String> blockedCommands = new ArrayList<>(
                List.of("FLUSHALL", "FLUSHDB", "SHUTDOWN", "DEBUG"));

        public List<String> getBlockedCommands() {
            return blockedCommands;
        }

        public void setBlockedCommands(List<String> blockedCommands) {
            this.blockedCommands = blockedCommands;
        }
    }

    /** RESP 连接池配额配置（M3-B3）。 */
    public static class Pool {
        private int maxIdle = 4;
        private int maxTotal = 16;
        private long borrowTimeoutMs = 5000;
        private long maxIdleTimeMs = 60_000;

        public int getMaxIdle() { return maxIdle; }
        public void setMaxIdle(int maxIdle) { this.maxIdle = maxIdle; }
        public int getMaxTotal() { return maxTotal; }
        public void setMaxTotal(int maxTotal) { this.maxTotal = maxTotal; }
        public long getBorrowTimeoutMs() { return borrowTimeoutMs; }
        public void setBorrowTimeoutMs(long borrowTimeoutMs) { this.borrowTimeoutMs = borrowTimeoutMs; }
        public long getMaxIdleTimeMs() { return maxIdleTimeMs; }
        public void setMaxIdleTimeMs(long maxIdleTimeMs) { this.maxIdleTimeMs = maxIdleTimeMs; }
    }

    /** 敏感凭据加密与认证防护配置（M3-B3 + O3-A）。 */
    public static class Security {
        private String encryptionKey;
        /** 生产环境未配置主密钥时是否直接阻断启动（默认 false，输出 WARN 兼容存量部署）。 */
        private boolean requireEncryptionInProd = false;
        /** 登录防撞库：单源 IP 5 分钟窗口内允许的最大失败次数。 */
        private int ipMaxFailures = 20;
        /** 登录限流计数存储后端：memory（单机默认）| db（多副本共享 MySQL）。 */
        private String loginAttemptStore = "memory";
        /** 允许采信 X-Forwarded-For 头的受信任代理 IP 或网段（默认仅本机回环）。 */
        private List<String> trustedProxies = new ArrayList<>(
                List.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1"));
        /** 是否拦截指向环回、内网及云元数据端点的 Webhook URL（默认开启防 SSRF）。 */
        private boolean blockPrivateWebhookUrls = true;
        /** 私有化部署显式放行的 Webhook 目标 IP、CIDR 或主机名白名单。 */
        private List<String> webhookAllowedCidrs = new ArrayList<>();
        /** JWT 用户活跃状态短期缓存配置（Wave 4 S5，纯 JDK 有界堆内缓存）。 */
        private final JwtCache jwtCache = new JwtCache();

        public String getEncryptionKey() { return encryptionKey; }
        public void setEncryptionKey(String encryptionKey) { this.encryptionKey = encryptionKey; }
        public boolean isRequireEncryptionInProd() { return requireEncryptionInProd; }
        public void setRequireEncryptionInProd(boolean requireEncryptionInProd) {
            this.requireEncryptionInProd = requireEncryptionInProd;
        }
        public int getIpMaxFailures() { return ipMaxFailures; }
        public void setIpMaxFailures(int ipMaxFailures) { this.ipMaxFailures = ipMaxFailures; }
        public String getLoginAttemptStore() { return loginAttemptStore; }
        public void setLoginAttemptStore(String loginAttemptStore) { this.loginAttemptStore = loginAttemptStore; }
        public List<String> getTrustedProxies() { return trustedProxies; }
        public void setTrustedProxies(List<String> trustedProxies) { this.trustedProxies = trustedProxies; }
        public boolean isBlockPrivateWebhookUrls() { return blockPrivateWebhookUrls; }
        public void setBlockPrivateWebhookUrls(boolean blockPrivateWebhookUrls) {
            this.blockPrivateWebhookUrls = blockPrivateWebhookUrls;
        }
        public List<String> getWebhookAllowedCidrs() { return webhookAllowedCidrs; }
        public void setWebhookAllowedCidrs(List<String> webhookAllowedCidrs) {
            this.webhookAllowedCidrs = webhookAllowedCidrs == null
                    ? new ArrayList<>() : new ArrayList<>(webhookAllowedCidrs);
        }
        public JwtCache getJwtCache() { return jwtCache; }
    }

    /** JWT 认证用户状态短期缓存配置（Wave 4 S5 / ADR-0374）。 */
    public static class JwtCache {
        /** 缓存生存时间（毫秒），默认 5000ms；<= 0 时关闭缓存直接回库校验。 */
        private long ttlMs = 5_000L;
        /** 缓存最大条目上限，防止堆内存无界增长。 */
        private int maxSize = 4_096;

        public long getTtlMs() { return ttlMs; }
        public void setTtlMs(long ttlMs) { this.ttlMs = ttlMs; }
        public int getMaxSize() { return maxSize; }
        public void setMaxSize(int maxSize) { this.maxSize = maxSize; }
    }

    /** Kubernetes Operator 无依赖 REST 桥接与多集群联邦配置（v6.2.0 C2 + Wave 4 U2，纯 JDK HttpClient）。 */
    public static class Kubernetes {
        private boolean enabled = false;
        private String apiServer = "https://kubernetes.default.svc";
        private String namespace = "tiering-kv";
        private String tokenPath = "/var/run/secrets/kubernetes.io/serviceaccount/token";
        private String caCertPath = "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt";
        private String bearerToken;
        private int connectTimeoutMs = 3000;
        private int requestTimeoutMs = 8000;
        /** 联邦聚合列表单目标最大扇出超时（毫秒），默认 4000ms，防慢目标拖垮健康集群。 */
        private int fanoutTimeoutMs = 4000;
        /** 是否允许联邦目标使用非 TLS 的 http:// 协议（默认 false，仅开发测试显式开启）。 */
        private boolean allowInsecureHttp = false;
        /** 是否允许联邦目标解析到本机环回地址（默认 false，仅本机单测显式开启）。 */
        private boolean allowLoopback = false;
        /** 可选允许接入的 K8s API Server IP/CIDR/主机名白名单（默认空：放行 RFC1918 VPC 私网与公网，硬拦截云元数据与环回）。 */
        private List<String> allowedApiCidrs = new ArrayList<>();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getApiServer() { return apiServer; }
        public void setApiServer(String apiServer) { this.apiServer = apiServer; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String namespace) { this.namespace = namespace; }
        public String getTokenPath() { return tokenPath; }
        public void setTokenPath(String tokenPath) { this.tokenPath = tokenPath; }
        public String getCaCertPath() { return caCertPath; }
        public void setCaCertPath(String caCertPath) { this.caCertPath = caCertPath; }
        public String getBearerToken() { return bearerToken; }
        public void setBearerToken(String bearerToken) { this.bearerToken = bearerToken; }
        public int getConnectTimeoutMs() { return connectTimeoutMs; }
        public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }
        public int getRequestTimeoutMs() { return requestTimeoutMs; }
        public void setRequestTimeoutMs(int requestTimeoutMs) { this.requestTimeoutMs = requestTimeoutMs; }
        public int getFanoutTimeoutMs() { return fanoutTimeoutMs; }
        public void setFanoutTimeoutMs(int fanoutTimeoutMs) { this.fanoutTimeoutMs = fanoutTimeoutMs; }
        public boolean isAllowInsecureHttp() { return allowInsecureHttp; }
        public void setAllowInsecureHttp(boolean allowInsecureHttp) { this.allowInsecureHttp = allowInsecureHttp; }
        public boolean isAllowLoopback() { return allowLoopback; }
        public void setAllowLoopback(boolean allowLoopback) { this.allowLoopback = allowLoopback; }
        public List<String> getAllowedApiCidrs() { return allowedApiCidrs; }
        public void setAllowedApiCidrs(List<String> allowedApiCidrs) {
            this.allowedApiCidrs = allowedApiCidrs == null
                    ? new ArrayList<>() : new ArrayList<>(allowedApiCidrs);
        }
    }

    /** SSE 实时推送配置（Wave 4 U1-b / ADR-0375）。 */
    public static class Stream {
        private boolean enabled = true;
        private int maxConnectionsPerUser = 5;
        private int maxGlobalConnections = 200;
        private long heartbeatIntervalMs = 20_000L;
        private long standbyPollIntervalMs = 2_500L;
        private long emitterTimeoutMs = 1_800_000L;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMaxConnectionsPerUser() { return maxConnectionsPerUser; }
        public void setMaxConnectionsPerUser(int maxConnectionsPerUser) {
            this.maxConnectionsPerUser = maxConnectionsPerUser;
        }
        public int getMaxGlobalConnections() { return maxGlobalConnections; }
        public void setMaxGlobalConnections(int maxGlobalConnections) {
            this.maxGlobalConnections = maxGlobalConnections;
        }
        public long getHeartbeatIntervalMs() { return heartbeatIntervalMs; }
        public void setHeartbeatIntervalMs(long heartbeatIntervalMs) {
            this.heartbeatIntervalMs = heartbeatIntervalMs;
        }
        public long getStandbyPollIntervalMs() { return standbyPollIntervalMs; }
        public void setStandbyPollIntervalMs(long standbyPollIntervalMs) {
            this.standbyPollIntervalMs = standbyPollIntervalMs;
        }
        public long getEmitterTimeoutMs() { return emitterTimeoutMs; }
        public void setEmitterTimeoutMs(long emitterTimeoutMs) {
            this.emitterTimeoutMs = emitterTimeoutMs;
        }
    }

    /** 企业级 OIDC/OAuth2 SSO 配置（Wave 8B / ADR-0390，纯 JDK HttpClient + jjwt 零新增依赖）。 */
    public static class Oidc {
        private boolean enabled = false;
        private String providerName = "SSO";
        private String issuerUri;
        private String authorizationEndpoint;
        private String tokenEndpoint;
        private String jwksUri;
        private String clientId;
        private String clientSecret;
        private String redirectUri;
        private List<String> scopes = new ArrayList<>(List.of("openid", "profile", "email", "groups"));
        private String groupsClaim = "groups";
        private String usernameClaim = "preferred_username";
        private List<String> adminGroups = new ArrayList<>();
        private List<String> opsGroups = new ArrayList<>();
        private List<String> viewerGroups = new ArrayList<>();
        /** 未命中任何映射组时的兜底策略：DENY（默认，严格 Fail-Closed）| VIEWER（仅显式允许最低只读）。 */
        private String unmappedRolePolicy = "DENY";
        /** 是否保留本地用户名口令登录（默认 true 作为应急管理员通道）。 */
        private boolean localLoginEnabled = true;
        /** 是否允许非 TLS http:// IdP 端点（默认 false，仅限本地/CI 测试容器；prod 下启动门禁硬阻断）。 */
        private boolean allowInsecureHttp = false;
        private String frontendCallbackUrl = "/#/dashboard";
        private int connectTimeoutMs = 3000;
        private int readTimeoutMs = 5000;
        private long jwksCacheSeconds = 300;
        private long stateTtlSeconds = 300;
        private long clockSkewSeconds = 30;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getProviderName() { return providerName; }
        public void setProviderName(String providerName) { this.providerName = providerName; }
        public String getIssuerUri() { return issuerUri; }
        public void setIssuerUri(String issuerUri) { this.issuerUri = issuerUri; }
        public String getAuthorizationEndpoint() { return authorizationEndpoint; }
        public void setAuthorizationEndpoint(String authorizationEndpoint) { this.authorizationEndpoint = authorizationEndpoint; }
        public String getTokenEndpoint() { return tokenEndpoint; }
        public void setTokenEndpoint(String tokenEndpoint) { this.tokenEndpoint = tokenEndpoint; }
        public String getJwksUri() { return jwksUri; }
        public void setJwksUri(String jwksUri) { this.jwksUri = jwksUri; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
        public String getRedirectUri() { return redirectUri; }
        public void setRedirectUri(String redirectUri) { this.redirectUri = redirectUri; }
        public List<String> getScopes() { return scopes; }
        public void setScopes(List<String> scopes) {
            this.scopes = scopes == null ? new ArrayList<>() : new ArrayList<>(scopes);
        }
        public String getGroupsClaim() { return groupsClaim; }
        public void setGroupsClaim(String groupsClaim) { this.groupsClaim = groupsClaim; }
        public String getUsernameClaim() { return usernameClaim; }
        public void setUsernameClaim(String usernameClaim) { this.usernameClaim = usernameClaim; }
        public List<String> getAdminGroups() { return adminGroups; }
        public void setAdminGroups(List<String> adminGroups) {
            this.adminGroups = adminGroups == null ? new ArrayList<>() : new ArrayList<>(adminGroups);
        }
        public List<String> getOpsGroups() { return opsGroups; }
        public void setOpsGroups(List<String> opsGroups) {
            this.opsGroups = opsGroups == null ? new ArrayList<>() : new ArrayList<>(opsGroups);
        }
        public List<String> getViewerGroups() { return viewerGroups; }
        public void setViewerGroups(List<String> viewerGroups) {
            this.viewerGroups = viewerGroups == null ? new ArrayList<>() : new ArrayList<>(viewerGroups);
        }
        public String getUnmappedRolePolicy() { return unmappedRolePolicy; }
        public void setUnmappedRolePolicy(String unmappedRolePolicy) { this.unmappedRolePolicy = unmappedRolePolicy; }
        public boolean isLocalLoginEnabled() { return localLoginEnabled; }
        public void setLocalLoginEnabled(boolean localLoginEnabled) { this.localLoginEnabled = localLoginEnabled; }
        public boolean isAllowInsecureHttp() { return allowInsecureHttp; }
        public void setAllowInsecureHttp(boolean allowInsecureHttp) { this.allowInsecureHttp = allowInsecureHttp; }
        public String getFrontendCallbackUrl() { return frontendCallbackUrl; }
        public void setFrontendCallbackUrl(String frontendCallbackUrl) { this.frontendCallbackUrl = frontendCallbackUrl; }
        public int getConnectTimeoutMs() { return connectTimeoutMs; }
        public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }
        public int getReadTimeoutMs() { return readTimeoutMs; }
        public void setReadTimeoutMs(int readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }
        public long getJwksCacheSeconds() { return jwksCacheSeconds; }
        public void setJwksCacheSeconds(long jwksCacheSeconds) { this.jwksCacheSeconds = jwksCacheSeconds; }
        public long getStateTtlSeconds() { return stateTtlSeconds; }
        public void setStateTtlSeconds(long stateTtlSeconds) { this.stateTtlSeconds = stateTtlSeconds; }
        public long getClockSkewSeconds() { return clockSkewSeconds; }
        public void setClockSkewSeconds(long clockSkewSeconds) { this.clockSkewSeconds = clockSkewSeconds; }

        @Override
        public String toString() {
            return "Oidc{enabled=" + enabled + ", providerName=" + providerName
                    + ", issuerUri=" + issuerUri + ", clientId=" + clientId
                    + ", unmappedRolePolicy=" + unmappedRolePolicy + "}";
        }
    }

    /** 运维日志骨架、一键脱敏诊断包与动态调级配置（v7.3.4 Phase 1）。 */
    public static class Ops {
        private String logDir = "./logs";
        private List<String> extraLogDirs = new ArrayList<>();
        private String logMaxFileSize = "50MB";
        private int logMaxHistoryDays = 7;
        private String logTotalSizeCap = "1GB";
        private int queryMaxScanLines = 20_000;
        private long queryMaxScanBytes = 16L * 1024L * 1024L;
        private int queryMaxResponseBytes = 1_048_576;
        private int diagMaxBundleBytes = 10 * 1024 * 1024;
        private int diagMaxLogEntries = 500;
        private int logLevelDefaultTtlMinutes = 15;
        private int logLevelMaxTtlMinutes = 60;

        public String getLogDir() { return logDir; }
        public void setLogDir(String logDir) { this.logDir = logDir; }
        public List<String> getExtraLogDirs() { return new ArrayList<>(extraLogDirs); }
        public void setExtraLogDirs(List<String> extraLogDirs) {
            this.extraLogDirs = extraLogDirs == null ? new ArrayList<>() : new ArrayList<>(extraLogDirs);
        }
        public String getLogMaxFileSize() { return logMaxFileSize; }
        public void setLogMaxFileSize(String logMaxFileSize) { this.logMaxFileSize = logMaxFileSize; }
        public int getLogMaxHistoryDays() { return logMaxHistoryDays; }
        public void setLogMaxHistoryDays(int logMaxHistoryDays) { this.logMaxHistoryDays = logMaxHistoryDays; }
        public String getLogTotalSizeCap() { return logTotalSizeCap; }
        public void setLogTotalSizeCap(String logTotalSizeCap) { this.logTotalSizeCap = logTotalSizeCap; }
        public int getQueryMaxScanLines() { return queryMaxScanLines; }
        public void setQueryMaxScanLines(int queryMaxScanLines) { this.queryMaxScanLines = queryMaxScanLines; }
        public long getQueryMaxScanBytes() { return queryMaxScanBytes; }
        public void setQueryMaxScanBytes(long queryMaxScanBytes) { this.queryMaxScanBytes = queryMaxScanBytes; }
        public int getQueryMaxResponseBytes() { return queryMaxResponseBytes; }
        public void setQueryMaxResponseBytes(int queryMaxResponseBytes) {
            this.queryMaxResponseBytes = queryMaxResponseBytes;
        }
        public int getDiagMaxBundleBytes() { return diagMaxBundleBytes; }
        public void setDiagMaxBundleBytes(int diagMaxBundleBytes) { this.diagMaxBundleBytes = diagMaxBundleBytes; }
        public int getDiagMaxLogEntries() { return diagMaxLogEntries; }
        public void setDiagMaxLogEntries(int diagMaxLogEntries) { this.diagMaxLogEntries = diagMaxLogEntries; }
        public int getLogLevelDefaultTtlMinutes() { return logLevelDefaultTtlMinutes; }
        public void setLogLevelDefaultTtlMinutes(int logLevelDefaultTtlMinutes) {
            this.logLevelDefaultTtlMinutes = logLevelDefaultTtlMinutes;
        }
        public int getLogLevelMaxTtlMinutes() { return logLevelMaxTtlMinutes; }
        public void setLogLevelMaxTtlMinutes(int logLevelMaxTtlMinutes) {
            this.logLevelMaxTtlMinutes = logLevelMaxTtlMinutes;
        }
    }

    /** 控制面 HTTP 请求保护配置（P2-08：可配置的请求体字节上限，默认 2 MiB）。 */
    public static class Request {
        private long maxBodyBytes = io.tieringkv.webconsole.security.RequestBodySizeLimitFilter.DEFAULT_MAX_BODY_BYTES;

        public long getMaxBodyBytes() {
            return maxBodyBytes;
        }

        public void setMaxBodyBytes(long maxBodyBytes) {
            this.maxBodyBytes = maxBodyBytes;
        }
    }
}