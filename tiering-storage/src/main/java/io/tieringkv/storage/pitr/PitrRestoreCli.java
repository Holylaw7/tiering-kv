package io.tieringkv.storage.pitr;

import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.archive.LocalFilesystemArchiveStore;
import io.tieringkv.storage.archive.S3ArchiveStore;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 离线独立 PITR 隔离目录恢复 CLI（Wave 4 K3-3，ADR-0378）：
 * <ul>
 *   <li>支持 {@code local} 与 {@code s3}（纯 JDK 21 SigV4）双后端；</li>
 *   <li>S3 凭据强制仅从环境变量 {@code TIERING_ARCHIVE_S3_ACCESS_KEY} / {@code TIERING_ARCHIVE_S3_SECRET_KEY} 读取，
 *       明令拒绝命令行参数传密钥，防 shell 历史与 {@code ps} 泄密；</li>
 *   <li>支持 {@code --dry-run} 零落盘预演；真实恢复严禁写入非空目录或源/归档重叠目录；</li>
 *   <li>退出码：{@code 0} 成功，{@code 2} 参数或凭据错误，{@code 3} 校验/断链/隔离或恢复失败。</li>
 * </ul>
 */
public final class PitrRestoreCli {

    public static final String ENV_S3_ACCESS_KEY = "TIERING_ARCHIVE_S3_ACCESS_KEY";
    public static final String ENV_S3_SECRET_KEY = "TIERING_ARCHIVE_S3_SECRET_KEY";

    public static final int EXIT_OK = 0;
    public static final int EXIT_BAD_ARGS = 2;
    public static final int EXIT_RECOVERY_FAILED = 3;

    private PitrRestoreCli() {
    }

    public static void main(String[] args) {
        int code = execute(args, System.out, System.err, System.getenv());
        System.exit(code);
    }

    public static int execute(String[] args, PrintStream out, PrintStream err, Map<String, String> env) {
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(err, "err");
        Map<String, String> safeEnv = env == null ? Map.of() : env;

        CliOptions opts;
        try {
            opts = parseArgs(args);
        } catch (HelpRequestedException help) {
            out.println(usage());
            return EXIT_OK;
        } catch (IllegalArgumentException badArg) {
            err.println("ERROR: " + badArg.getMessage());
            err.println(usage());
            return EXIT_BAD_ARGS;
        }

        ArchiveStore store = null;
        try {
            store = openArchiveStore(opts, safeEnv);
        } catch (IllegalArgumentException badArg) {
            err.println("ERROR: " + badArg.getMessage());
            return EXIT_BAD_ARGS;
        } catch (IOException ioEx) {
            err.println("ERROR: failed opening archive store: " + ioEx.getMessage());
            return EXIT_RECOVERY_FAILED;
        }

        try (ArchiveStore closableStore = store) {
            PitrRecoveryCoordinator coordinator = new PitrRecoveryCoordinator();
            if (opts.dryRun()) {
                Path localSnapRoot = null;
                String requestedSnapId = opts.snapshotId();
                if (opts.baseSnapshotDir() != null) {
                    Path normalized = opts.baseSnapshotDir().toAbsolutePath().normalize();
                    localSnapRoot = normalized.getParent();
                    Path fn = normalized.getFileName();
                    requestedSnapId = fn == null ? null : fn.toString();
                }
                PitrPlan plan = coordinator.plan(localSnapRoot, closableStore, opts.target(), requestedSnapId);
                out.println(plan.toJson());
                if (!plan.valid()) {
                    err.println("PITR dry-run failed: " + plan.error());
                    return EXIT_RECOVERY_FAILED;
                }
                return EXIT_OK;
            }

            PitrRecoveryRequest request;
            if (opts.baseSnapshotDir() != null) {
                request = new PitrRecoveryRequest(
                        opts.baseSnapshotDir(), closableStore, opts.targetDir(), opts.target());
            } else {
                String selector = (opts.snapshotId() == null || opts.snapshotId().isBlank())
                        ? PitrRecoveryRequest.LATEST_SNAPSHOT_SELECTOR
                        : opts.snapshotId();
                request = PitrRecoveryRequest.fromArchivedSnapshot(
                        closableStore, selector, opts.targetDir(), opts.target());
            }

            PitrRecoveryReport report = coordinator.recover(request);
            out.println(report.toJson());
            return EXIT_OK;
        } catch (Exception ex) {
            err.println("PITR recovery failed: " + ex.getMessage());
            return EXIT_RECOVERY_FAILED;
        }
    }

    private static ArchiveStore openArchiveStore(CliOptions opts, Map<String, String> env) throws IOException {
        if ("local".equals(opts.archiveType())) {
            if (opts.archiveDir() == null) {
                throw new IllegalArgumentException("--archive-dir is required when --archive-type=local");
            }
            return new LocalFilesystemArchiveStore(opts.archiveDir());
        }
        if ("s3".equals(opts.archiveType())) {
            if (opts.s3Endpoint() == null || opts.s3Endpoint().isBlank()) {
                throw new IllegalArgumentException("--s3-endpoint is required when --archive-type=s3");
            }
            if (opts.s3Bucket() == null || opts.s3Bucket().isBlank()) {
                throw new IllegalArgumentException("--s3-bucket is required when --archive-type=s3");
            }
            String accessKey = env.get(ENV_S3_ACCESS_KEY);
            String secretKey = env.get(ENV_S3_SECRET_KEY);
            if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
                throw new IllegalArgumentException(
                        "S3 credentials must be supplied via environment variables "
                                + ENV_S3_ACCESS_KEY + " and " + ENV_S3_SECRET_KEY);
            }
            S3ArchiveStore.Config cfg = new S3ArchiveStore.Config(
                    opts.s3Endpoint(),
                    opts.s3Region(),
                    opts.s3Bucket(),
                    opts.s3Prefix(),
                    accessKey,
                    secretKey,
                    opts.s3PathStyle(),
                    false,
                    null,
                    null,
                    3,
                    200L);
            return new S3ArchiveStore(cfg);
        }
        throw new IllegalArgumentException("unsupported --archive-type: " + opts.archiveType() + " (use local or s3)");
    }

    private static CliOptions parseArgs(String[] args) {
        if (args == null || args.length == 0) {
            throw new IllegalArgumentException("no arguments provided");
        }
        String archiveType = null;
        Path archiveDir = null;
        String s3Endpoint = null;
        String s3Bucket = null;
        String s3Region = "us-east-1";
        String s3Prefix = "";
        boolean s3PathStyle = true;
        Path baseSnapshotDir = null;
        String snapshotId = null;
        PitrTarget target = null;
        Path targetDir = null;
        boolean dryRun = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--help", "-h" -> throw new HelpRequestedException();
                case "--dry-run" -> dryRun = true;
                case "--archive-type" -> archiveType = requireValue(args, ++i, arg).toLowerCase(Locale.ROOT);
                case "--archive-dir" -> archiveDir = Path.of(requireValue(args, ++i, arg));
                case "--s3-endpoint" -> s3Endpoint = requireValue(args, ++i, arg);
                case "--s3-bucket" -> s3Bucket = requireValue(args, ++i, arg);
                case "--s3-region" -> s3Region = requireValue(args, ++i, arg);
                case "--s3-prefix" -> s3Prefix = requireValue(args, ++i, arg);
                case "--s3-path-style" -> s3PathStyle = Boolean.parseBoolean(requireValue(args, ++i, arg));
                case "--base-snapshot-dir" -> baseSnapshotDir = Path.of(requireValue(args, ++i, arg));
                case "--snapshot-id" -> snapshotId = requireValue(args, ++i, arg);
                case "--target-ts" -> target = parseTarget(requireValue(args, ++i, arg));
                case "--target-dir" -> targetDir = Path.of(requireValue(args, ++i, arg));
                case "--s3-access-key", "--s3-secret-key" -> throw new IllegalArgumentException(
                        "Passing S3 credentials on CLI is forbidden; set "
                                + ENV_S3_ACCESS_KEY + " and " + ENV_S3_SECRET_KEY + " environment variables instead");
                default -> throw new IllegalArgumentException("unknown argument: " + arg);
            }
        }

        if (archiveType == null || archiveType.isBlank()) {
            throw new IllegalArgumentException("--archive-type is required (local or s3)");
        }
        if (target == null) {
            throw new IllegalArgumentException("--target-ts is required (<epochMillis> or LATEST)");
        }
        if (baseSnapshotDir != null && snapshotId != null && !snapshotId.isBlank()) {
            throw new IllegalArgumentException("--base-snapshot-dir and --snapshot-id are mutually exclusive");
        }
        if (!dryRun && targetDir == null) {
            throw new IllegalArgumentException("--target-dir is required unless --dry-run is set");
        }

        return new CliOptions(
                archiveType, archiveDir, s3Endpoint, s3Bucket, s3Region, s3Prefix, s3PathStyle,
                baseSnapshotDir, snapshotId, target, targetDir, dryRun);
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length || args[index] == null || args[index].isBlank()) {
            throw new IllegalArgumentException("missing value for " + flag);
        }
        return args[index].trim();
    }

    private static PitrTarget parseTarget(String raw) {
        if ("LATEST".equalsIgnoreCase(raw)) {
            return PitrTarget.latest();
        }
        try {
            long ts = Long.parseLong(raw);
            return PitrTarget.atTimestamp(ts);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid --target-ts (expected epochMillis or LATEST): " + raw);
        }
    }

    static String usage() {
        return """
                Usage: pitr-restore.sh --archive-type <local|s3> [options]
                  --archive-type <local|s3>       Archive backend type (required)
                  --archive-dir <path>            Local archive directory (required for local)
                  --s3-endpoint <url>             S3 endpoint URL (required for s3)
                  --s3-bucket <name>              S3 bucket name (required for s3)
                  --s3-region <region>            S3 region (default: us-east-1)
                  --s3-prefix <prefix>            S3 key prefix (optional)
                  --s3-path-style <true|false>    Use path-style addressing (default: true)
                  --base-snapshot-dir <path>      Local base snapshot directory (optional)
                  --snapshot-id <id|LATEST>       Archived snapshot ID or LATEST (default: LATEST)
                  --target-ts <epochMs|LATEST>    Target recovery point (required)
                  --target-dir <emptyDir>         Isolated empty output data dir (required unless --dry-run)
                  --dry-run                       Validate snapshot & WAL chain only; do not write target-dir
                Environment (for --archive-type s3):
                  TIERING_ARCHIVE_S3_ACCESS_KEY   S3 access key ID
                  TIERING_ARCHIVE_S3_SECRET_KEY   S3 secret access key""";
    }

    private static final class HelpRequestedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private record CliOptions(
            String archiveType,
            Path archiveDir,
            String s3Endpoint,
            String s3Bucket,
            String s3Region,
            String s3Prefix,
            boolean s3PathStyle,
            Path baseSnapshotDir,
            String snapshotId,
            PitrTarget target,
            Path targetDir,
            boolean dryRun) {
    }
}
