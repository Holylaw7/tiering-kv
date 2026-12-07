package io.tieringkv.runtime;

import io.tieringkv.storage.archive.ArchiveStore;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 分布式集群离线 PITR 恢复 CLI 入口（Wave 7B / ADR-0387）：
 * <ul>
 *   <li>支持 {@code --target-ts <hlc>} 或 {@code --target-time-ms <epochMillis>}，支持 {@code --output-dir} 与
 *       多组 {@code --region-dir <regionId>=<dir>} 直接映射 K8s StatefulSet PVC 挂载目录；</li>
 *   <li>安全红线：严禁在命令行传入 S3 凭据（{@code --s3-access-key}/{@code --s3-secret-key}），
 *       强制仅从环境变量 {@code TIERING_CLUSTER_PITR_S3_ACCESS_KEY}/{@code TIERING_CLUSTER_PITR_S3_SECRET_KEY} 读取。</li>
 * </ul>
 */
public final class ClusterPitrRestoreCli {

    private static final Set<String> FORBIDDEN_SECRET_FLAGS = Set.of(
            "--s3-access-key", "--s3-secret-key",
            "--pitr-s3-access-key", "--pitr-s3-secret-key");

    public record ParsedArgs(
            ClusterArchiveConfig archiveConfig,
            ClusterPitrRestorer.RestoreRequest restoreRequest) {
    }

    private ClusterPitrRestoreCli() {
    }

    public static void main(String[] args) throws Exception {
        ParsedArgs parsed = parseArgs(args, System::getenv);
        try (ArchiveStore store = parsed.archiveConfig().openStore()) {
            ClusterPitrRestorer restorer = new ClusterPitrRestorer(store);
            ClusterPitrRestorer.RestoreReport report = restorer.restore(parsed.restoreRequest());
            System.out.println(report.toJson());
        }
    }

    public static ParsedArgs parseArgs(String[] args, Function<String, String> envLookup) {
        if (args == null) {
            throw new IllegalArgumentException("arguments must not be null");
        }
        Map<String, String> archiveOptions = new LinkedHashMap<>();
        archiveOptions.put("pitr-enabled", "true");
        Long targetTs = null;
        Long targetTimeMs = null;
        Path outputDir = null;
        Map<String, Path> regionDirs = new LinkedHashMap<>();
        boolean forceClean = false;

        int i = 0;
        while (i < args.length) {
            String flag = args[i];
            if (FORBIDDEN_SECRET_FLAGS.contains(flag)) {
                throw new IllegalArgumentException(
                        "forbidden plaintext S3 credential CLI flag: " + flag
                                + " (pass credentials via TIERING_CLUSTER_PITR_S3_ACCESS_KEY / "
                                + "TIERING_CLUSTER_PITR_S3_SECRET_KEY environment variables)");
            }
            if ("--force-clean".equals(flag)) {
                forceClean = true;
                i++;
                continue;
            }
            if (!flag.startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("invalid or incomplete option: " + flag);
            }
            String value = args[i + 1];
            i += 2;
            switch (flag) {
                case "--cluster-id" -> archiveOptions.put("pitr-cluster-id", value);
                case "--backend" -> archiveOptions.put("pitr-backend", value);
                case "--local-dir" -> archiveOptions.put("pitr-local-dir", value);
                case "--s3-endpoint" -> archiveOptions.put("pitr-s3-endpoint", value);
                case "--s3-region" -> archiveOptions.put("pitr-s3-region", value);
                case "--s3-bucket" -> archiveOptions.put("pitr-s3-bucket", value);
                case "--s3-prefix" -> archiveOptions.put("pitr-s3-prefix", value);
                case "--s3-path-style" -> archiveOptions.put("pitr-s3-path-style", value);
                case "--s3-auto-create-bucket" -> archiveOptions.put("pitr-s3-auto-create-bucket", value);
                case "--timeout-seconds" -> archiveOptions.put("pitr-timeout-seconds", value);
                case "--target-ts" -> targetTs = Long.parseLong(value.trim());
                case "--target-time-ms" -> targetTimeMs = Long.parseLong(value.trim());
                case "--output-dir" -> outputDir = Path.of(value.trim());
                case "--region-dir" -> {
                    int eq = value.indexOf('=');
                    if (eq <= 0 || eq == value.length() - 1) {
                        throw new IllegalArgumentException(
                                "--region-dir must be in <regionId>=<dir> format, got: " + value);
                    }
                    String regionId = value.substring(0, eq).trim();
                    Path dir = Path.of(value.substring(eq + 1).trim());
                    regionDirs.put(regionId, dir);
                }
                default -> throw new IllegalArgumentException("unknown option: " + flag);
            }
        }
        if (targetTs != null && targetTimeMs != null) {
            throw new IllegalArgumentException("specify either --target-ts or --target-time-ms, not both");
        }
        long resolvedTargetTs;
        if (targetTs != null) {
            resolvedTargetTs = targetTs;
        } else if (targetTimeMs != null) {
            resolvedTargetTs = ClusterPitrRestorer.RestoreRequest.wallMillisToTargetTs(targetTimeMs);
        } else {
            throw new IllegalArgumentException("either --target-ts or --target-time-ms is required");
        }
        ClusterArchiveConfig archiveConfig = ClusterArchiveConfig.fromOptionsAndEnv(archiveOptions, envLookup);
        ClusterPitrRestorer.RestoreRequest req = new ClusterPitrRestorer.RestoreRequest(
                archiveConfig.clusterId(), resolvedTargetTs, outputDir, regionDirs, forceClean);
        return new ParsedArgs(archiveConfig, req);
    }
}
