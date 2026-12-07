package io.tieringkv.runtime;

import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.S3ArchiveStore;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * 分布式集群一致快照与 PITR 对象存储归档配置（Wave 7A / ADR-0386）：
 * 直接复用 {@code tiering-storage} 零新增依赖的 {@link S3ArchiveStore} 与 {@link LocalFilesystemArchiveStore}，
 * 支持 CLI 选项与环境变量（{@code TIERING_CLUSTER_PITR_*}）双入口；密钥绝不进入日志或异常。
 */
public record ClusterArchiveConfig(
        boolean enabled,
        String clusterId,
        String backend,
        Path localDir,
        String s3Endpoint,
        String s3Region,
        String s3Bucket,
        String s3Prefix,
        boolean s3PathStyle,
        boolean s3AutoCreateBucket,
        String s3AccessKey,
        String s3SecretKey,
        long timeoutSeconds) {

    public static ClusterArchiveConfig disabled() {
        return new ClusterArchiveConfig(
                false, "default", "local", null,
                null, "us-east-1", null, "", true, true, null, null, 15L);
    }

    public static ClusterArchiveConfig fromOptionsAndEnv(Map<String, String> options) {
        return fromOptionsAndEnv(options, System::getenv);
    }

    public static ClusterArchiveConfig fromOptionsAndEnv(Map<String, String> options,
                                                         Function<String, String> envLookup) {
        String enabledRaw = firstNonBlank(options, "pitr-enabled", envLookup, "TIERING_CLUSTER_PITR_ENABLED");
        if (!"true".equalsIgnoreCase(enabledRaw)) {
            return disabled();
        }
        String clusterId = defaultIfBlank(
                firstNonBlank(options, "pitr-cluster-id", envLookup, "TIERING_CLUSTER_ID"),
                "default");
        String backend = defaultIfBlank(
                firstNonBlank(options, "pitr-backend", envLookup, "TIERING_CLUSTER_PITR_BACKEND"),
                "local").toLowerCase(Locale.ROOT);
        long timeoutSec = parsePositiveLong(
                firstNonBlank(options, "pitr-timeout-seconds", envLookup, "TIERING_CLUSTER_PITR_TIMEOUT_SECONDS"),
                15L);
        if ("local".equals(backend)) {
            String dir = firstNonBlank(options, "pitr-local-dir", envLookup, "TIERING_CLUSTER_PITR_LOCAL_DIR");
            if (dir == null) {
                throw new IllegalArgumentException(
                        "cluster PITR local backend requires pitr-local-dir / TIERING_CLUSTER_PITR_LOCAL_DIR");
            }
            return new ClusterArchiveConfig(
                    true, clusterId, "local", Path.of(dir),
                    null, "us-east-1", null, "", true, true, null, null, timeoutSec);
        }
        if ("s3".equals(backend)) {
            String endpoint = requireNonBlank(
                    firstNonBlank(options, "pitr-s3-endpoint", envLookup, "TIERING_CLUSTER_PITR_S3_ENDPOINT"),
                    "pitr-s3-endpoint / TIERING_CLUSTER_PITR_S3_ENDPOINT");
            String region = defaultIfBlank(
                    firstNonBlank(options, "pitr-s3-region", envLookup, "TIERING_CLUSTER_PITR_S3_REGION"),
                    "us-east-1");
            String bucket = requireNonBlank(
                    firstNonBlank(options, "pitr-s3-bucket", envLookup, "TIERING_CLUSTER_PITR_S3_BUCKET"),
                    "pitr-s3-bucket / TIERING_CLUSTER_PITR_S3_BUCKET");
            String prefix = defaultIfBlank(
                    firstNonBlank(options, "pitr-s3-prefix", envLookup, "TIERING_CLUSTER_PITR_S3_PREFIX"),
                    "");
            boolean pathStyle = !"false".equalsIgnoreCase(
                    firstNonBlank(options, "pitr-s3-path-style", envLookup, "TIERING_CLUSTER_PITR_S3_PATH_STYLE"));
            boolean autoCreate = !"false".equalsIgnoreCase(
                    firstNonBlank(options, "pitr-s3-auto-create-bucket", envLookup, "TIERING_CLUSTER_PITR_S3_AUTO_CREATE_BUCKET"));
            String accessKey = requireNonBlank(
                    firstNonBlank(options, "pitr-s3-access-key", envLookup, "TIERING_CLUSTER_PITR_S3_ACCESS_KEY"),
                    "TIERING_CLUSTER_PITR_S3_ACCESS_KEY");
            String secretKey = requireNonBlank(
                    firstNonBlank(options, "pitr-s3-secret-key", envLookup, "TIERING_CLUSTER_PITR_S3_SECRET_KEY"),
                    "TIERING_CLUSTER_PITR_S3_SECRET_KEY");
            return new ClusterArchiveConfig(
                    true, clusterId, "s3", null,
                    endpoint, region, bucket, prefix, pathStyle, autoCreate,
                    accessKey, secretKey, timeoutSec);
        }
        throw new IllegalArgumentException("unsupported cluster PITR backend: " + backend);
    }

    /** 打开底层不可变归档存储（未启用返回 null）。 */
    public ArchiveStore openStore() throws IOException {
        if (!enabled) {
            return null;
        }
        if ("local".equals(backend)) {
            return new LocalFilesystemArchiveStore(localDir);
        }
        if ("s3".equals(backend)) {
            Duration timeout = Duration.ofSeconds(Math.max(3L, timeoutSeconds));
            S3ArchiveStore.Config cfg = new S3ArchiveStore.Config(
                    s3Endpoint, s3Region, s3Bucket, s3Prefix,
                    s3AccessKey, s3SecretKey, s3PathStyle, s3AutoCreateBucket,
                    timeout, timeout, 3, 200L);
            return new S3ArchiveStore(cfg);
        }
        throw new IllegalArgumentException("unsupported cluster PITR backend: " + backend);
    }

    /** 脱敏摘要，严禁泄露任何密钥。 */
    @Override
    public String toString() {
        return "ClusterArchiveConfig[enabled=" + enabled
                + ", clusterId=" + clusterId
                + ", backend=" + backend
                + ", endpoint=" + (s3Endpoint == null ? "-" : s3Endpoint)
                + ", bucket=" + (s3Bucket == null ? "-" : s3Bucket) + "]";
    }

    public static String snapshotRegionKey(String clusterId, String snapshotId, String regionId) {
        return "clusters/" + sanitize(clusterId) + "/snapshots/" + sanitize(snapshotId)
                + "/regions/" + sanitize(regionId) + "/checkpoint.snap";
    }

    public static String snapshotRegionMetaKey(String clusterId, String snapshotId, String regionId) {
        return "clusters/" + sanitize(clusterId) + "/snapshots/" + sanitize(snapshotId)
                + "/regions/" + sanitize(regionId) + "/region-meta.json";
    }

    public static String snapshotManifestKey(String clusterId, String snapshotId) {
        return "clusters/" + sanitize(clusterId) + "/snapshots/" + sanitize(snapshotId)
                + "/cluster-manifest.json";
    }

    public static String snapshotsPrefix(String clusterId) {
        return "clusters/" + sanitize(clusterId) + "/snapshots/";
    }

    public static String regionWalPrefix(String clusterId, String regionId) {
        return "clusters/" + sanitize(clusterId) + "/wal/" + sanitize(regionId) + "/";
    }

    public static String metadataDecisionsPrefix(String clusterId) {
        return "clusters/" + sanitize(clusterId) + "/metadata/";
    }

    private static String sanitize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "default";
        }
        return raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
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

    private static String defaultIfBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static String requireNonBlank(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("cluster PITR requires " + label);
        }
        return value;
    }

    private static long parsePositiveLong(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long v = Long.parseLong(raw.trim());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
