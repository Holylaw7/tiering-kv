package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.PitrRecoveryPlan;
import io.tieringkv.webconsole.repository.PitrRecoveryPlanRepository;
import io.tieringkv.webconsole.resp.RespReply;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.web.dto.PitrDtos;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * PITR 时间点恢复观测、只读 Dry-Run 预演与离线审批计划服务（Wave 4 K3-3，ADR-0378）：
 * 控制面仅调用数据面 {@code @admin} 只读诊断命令（{@code PITR.WINDOW} / {@code SNAPSHOT.VERIFY} / {@code PITR.PLAN}），
 * 严禁在线覆写运行中实例数据目录；真实恢复由离线独立 CLI 写向隔离空目录。
 */
@Service
public class PitrService {

    private static final String DEFAULT_VECTOR_SCOPE = "PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS";
    private static final Pattern SAFE_SNAPSHOT_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Pattern SAFE_TARGET_DIR = Pattern.compile("^[A-Za-z0-9_./:\\\\-]{2,512}$");
    private static final Pattern SAFE_S3_ENDPOINT = Pattern.compile(
            "^https?://[A-Za-z0-9._:\\[\\]-]{1,253}(/[A-Za-z0-9._~/-]{0,256})?$");
    private static final Pattern SAFE_S3_BUCKET = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$");
    private static final Pattern SAFE_S3_PREFIX = Pattern.compile("^[A-Za-z0-9._/-]{1,256}$");
    private static final Pattern SAFE_LOCAL_ARCHIVE_DIR = Pattern.compile("^[A-Za-z0-9_./:-]{1,512}$");

    private final InstanceService instanceService;
    private final RespGateway gateway;
    private final PitrRecoveryPlanRepository planRepository;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public PitrService(
            InstanceService instanceService,
            RespGateway gateway,
            PitrRecoveryPlanRepository planRepository,
            AuditService auditService,
            ObjectMapper objectMapper) {
        this.instanceService = instanceService;
        this.gateway = gateway;
        this.planRepository = planRepository;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    /** 只读查询实例可恢复时间窗口与基线快照清单（旧版数据面不支持时优雅降级 supported=false）。 */
    public PitrDtos.PitrWindowView window(Long instanceId) {
        DbInstance instance = instanceService.require(instanceId);
        try {
            RespReply reply = gateway.execute(instance, "PITR.WINDOW");
            if (reply instanceof RespReply.Error err) {
                String msg = err.message() == null ? "" : err.message();
                if (msg.toLowerCase(Locale.ROOT).contains("unknown command")) {
                    return new PitrDtos.PitrWindowView(
                            false, false, "unsupported", "", 0L, 0L, DEFAULT_VECTOR_SCOPE, List.of());
                }
                throw BusinessException.upstream("查询 PITR.WINDOW 失败：" + msg);
            }
            if (!(reply instanceof RespReply.Bulk bulk)) {
                throw BusinessException.upstream("PITR.WINDOW 返回异常响应类型");
            }
            JsonNode root = objectMapper.readTree(bulk.utf8());
            List<PitrDtos.PitrSnapshotSummary> snaps = new ArrayList<>();
            JsonNode arr = root.path("snapshots");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    snaps.add(new PitrDtos.PitrSnapshotSummary(
                            n.path("snapshotId").asText(""),
                            n.path("createdAtEpochMillis").asLong(0L),
                            n.path("clearEpoch").asLong(0L),
                            n.path("walShardCount").asInt(0),
                            n.path("memTableEntries").asInt(0),
                            n.path("coldTableCount").asInt(0),
                            n.path("localAvailable").asBoolean(false),
                            n.path("archivedInStore").asBoolean(false)));
                }
            }
            boolean canViewSensitiveInfra = canViewSensitivePitrDetails();
            String rawArchiveLocation = root.path("archiveLocation").asText("");
            return new PitrDtos.PitrWindowView(
                    root.path("supported").asBoolean(true),
                    root.path("archiveEnabled").asBoolean(false),
                    root.path("archiveBackend").asText("disabled"),
                    canViewSensitiveInfra ? rawArchiveLocation : "",
                    root.path("earliestTimestampMillis").asLong(0L),
                    root.path("latestTimestampMillis").asLong(0L),
                    root.path("vectorScope").asText(DEFAULT_VECTOR_SCOPE),
                    List.copyOf(snaps));
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw BusinessException.upstream("查询 PITR.WINDOW 失败：" + ex.getMessage());
        }
    }

    /** 只读校验数据面物理快照完整性（SNAPSHOT.VERIFY），记录审计。 */
    public PitrDtos.SnapshotVerifyView verifySnapshot(Long instanceId, String snapshotId) {
        DbInstance instance = instanceService.require(instanceId);
        String sanitizedId = sanitizeOptionalSnapshotId(snapshotId);
        RespReply reply;
        JsonNode root = null;
        try {
            reply = sanitizedId == null
                    ? gateway.execute(instance, "SNAPSHOT.VERIFY")
                    : gateway.execute(instance, "SNAPSHOT.VERIFY", sanitizedId);
            if (reply instanceof RespReply.Bulk bulk) {
                root = objectMapper.readTree(bulk.utf8());
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            auditService.recordBestEffort("SNAPSHOT_VERIFY", instance.getName(), truncate(ex.getMessage()), false);
            throw BusinessException.upstream("校验物理快照失败：" + ex.getMessage());
        }
        if (reply instanceof RespReply.Error err) {
            String msg = err.message() == null ? "" : err.message();
            if (msg.toLowerCase(Locale.ROOT).contains("unknown command")) {
                auditService.recordBestEffort("SNAPSHOT_VERIFY", instance.getName(), "unsupported", false);
                return new PitrDtos.SnapshotVerifyView(
                        false, false, sanitizedId, 0L, 0L, 0, 0, 0, 0, false,
                        List.of("目标实例不支持 SNAPSHOT.VERIFY"));
            }
            auditService.recordBestEffort("SNAPSHOT_VERIFY", instance.getName(), truncate(msg), false);
            throw BusinessException.upstream("校验物理快照失败：" + msg);
        }
        if (!(reply instanceof RespReply.Bulk) || root == null) {
            auditService.recordBestEffort("SNAPSHOT_VERIFY", instance.getName(), "响应类型异常", false);
            throw BusinessException.upstream("SNAPSHOT.VERIFY 返回异常响应类型");
        }
        List<String> errors = new ArrayList<>();
        JsonNode errArr = root.path("errors");
        if (errArr.isArray()) {
            for (JsonNode e : errArr) {
                errors.add(e.asText(""));
            }
        }
        boolean valid = root.path("valid").asBoolean(false);
        String resolvedId = root.path("snapshotId").isNull() ? sanitizedId : root.path("snapshotId").asText(null);
        auditService.recordBestEffort("SNAPSHOT_VERIFY", instance.getName(),
                "snapshot=" + resolvedId + " valid=" + valid, valid);
        return new PitrDtos.SnapshotVerifyView(
                true,
                valid,
                resolvedId,
                root.path("createdAtEpochMillis").asLong(0L),
                root.path("clearEpoch").asLong(0L),
                root.path("walShardCount").asInt(0),
                root.path("memTableEntries").asInt(0),
                root.path("coldTableCount").asInt(0),
                root.path("fileCount").asInt(0),
                root.path("archivedInStore").asBoolean(false),
                List.copyOf(errors));
    }

    /** 只读 Dry-Run 预演（调用 PITR.PLAN 并生成脱敏离线恢复 CLI 命令），绝不修改实例数据。 */
    public PitrDtos.PitrPreviewView preview(PitrDtos.PitrPreviewRequest request) {
        if (request == null || request.instanceId() == null) {
            throw BusinessException.badRequest("instanceId 不能为空");
        }
        DbInstance instance = instanceService.require(request.instanceId());
        ValidatedTarget validated = validateTargetArgs(
                request.targetMode(), request.targetTimestampMillis(),
                request.baseSnapshotId(), request.targetDataDir());
        PitrDtos.PitrPreviewView view = executeDryRunPlan(instance, validated);
        auditService.recordBestEffort("PITR_PLAN_PREVIEW", instance.getName(),
                "mode=" + validated.targetMode() + " valid=" + view.valid()
                        + " snap=" + view.selectedSnapshotId()
                        + " targetDir=" + validated.targetDataDir(),
                view.valid());
        return view;
    }

    /**
     * ADMIN 二次确认审批：先校验实例名确认口令，再向数据面二次重跑只读 {@code PITR.PLAN} 验真通过后
     * 持久化至 Flyway V14 审计台账并生成脱敏离线 CLI 命令，严禁在线修改运行中实例目录。
     */
    public PitrDtos.PitrPlanView approvePlan(PitrDtos.PitrPlanApproveRequest request) {
        if (request == null || request.instanceId() == null) {
            throw BusinessException.badRequest("instanceId 不能为空");
        }
        DbInstance instance = instanceService.require(request.instanceId());
        String confirm = request.confirmInstanceName() == null ? "" : request.confirmInstanceName().trim();
        if (!instance.getName().equals(confirm)) {
            auditService.record("PITR_PLAN_APPROVE", instance.getName(), "二次确认实例名不匹配", false);
            throw BusinessException.badRequest("二次确认失败：请输入精确的目标实例名称 " + instance.getName());
        }

        ValidatedTarget validated = validateTargetArgs(
                request.targetMode(), request.targetTimestampMillis(),
                request.baseSnapshotId(), request.targetDataDir());

        PitrDtos.PitrPreviewView preview = executeDryRunPlan(instance, validated);
        if (!preview.valid()) {
            String reason = preview.error() == null ? "PITR Dry-Run 预演未通过" : preview.error();
            auditService.record("PITR_PLAN_APPROVE", instance.getName(), "Dry-Run 失败拒绝审批: " + truncate(reason), false);
            throw BusinessException.badRequest("PITR Dry-Run 校验未通过，拒绝生成审批计划：" + reason);
        }

        String approver = SecurityUtils.currentUser().username();
        PitrRecoveryPlan entity = new PitrRecoveryPlan();
        entity.setInstanceId(instance.getId());
        entity.setInstanceName(instance.getName());
        entity.setBaseSnapshotId(preview.selectedSnapshotId() == null ? "" : preview.selectedSnapshotId());
        entity.setTargetMode(preview.targetMode());
        entity.setTargetTimestampMs(preview.targetTimestampMillis());
        entity.setTargetDataDir(validated.targetDataDir());
        entity.setArchiveBackend(preview.archiveBackend());
        entity.setArchiveLocation(preview.archiveLocation());
        entity.setSegmentsToReplay(preview.segmentsToReplay());
        entity.setClearBarriersCrossed(preview.clearBarriersCrossed());
        entity.setVectorScope(preview.vectorScope());
        entity.setCliCommand(preview.cliCommand());
        entity.setStatus("APPROVED");
        entity.setApprovedBy(approver);
        entity.setNote(request.note() == null ? null : truncate(request.note().trim(), 255));
        PitrRecoveryPlan saved = planRepository.save(entity);

        auditService.record("PITR_PLAN_APPROVE", instance.getName(),
                "planId=" + saved.getId() + " snap=" + saved.getBaseSnapshotId()
                        + " targetDir=" + saved.getTargetDataDir(),
                true);
        return toView(saved);
    }

    public List<PitrDtos.PitrPlanView> listPlans(Long instanceId) {
        List<PitrRecoveryPlan> rows = instanceId == null
                ? planRepository.findTop50ByOrderByCreatedAtDesc()
                : planRepository.findByInstanceIdOrderByCreatedAtDesc(instanceId);
        boolean includeSensitive = canViewSensitivePitrDetails();
        return rows.stream().map(row -> toView(row, includeSensitive)).toList();
    }

    private PitrDtos.PitrPreviewView executeDryRunPlan(DbInstance instance, ValidatedTarget validated) {
        String targetArg = "LATEST".equals(validated.targetMode())
                ? "LATEST"
                : Long.toString(validated.targetTimestampMillis());
        try {
            RespReply reply = validated.baseSnapshotId() == null
                    ? gateway.execute(instance, "PITR.PLAN", targetArg)
                    : gateway.execute(instance, "PITR.PLAN", targetArg, validated.baseSnapshotId());
            if (reply instanceof RespReply.Error err) {
                String msg = err.message() == null ? "" : err.message();
                if (msg.toLowerCase(Locale.ROOT).contains("unknown command")) {
                    throw BusinessException.badRequest("目标实例不支持 PITR.PLAN 命令：" + msg);
                }
                throw BusinessException.upstream("执行 PITR.PLAN 失败：" + msg);
            }
            if (!(reply instanceof RespReply.Bulk bulk)) {
                throw BusinessException.upstream("PITR.PLAN 返回异常响应类型");
            }
            JsonNode root = objectMapper.readTree(bulk.utf8());
            boolean valid = root.path("valid").asBoolean(false);
            String selectedSnap = root.path("selectedSnapshotId").isNull()
                    ? null
                    : root.path("selectedSnapshotId").asText(null);
            String snapshotSource = root.path("snapshotSource").isNull()
                    ? null
                    : root.path("snapshotSource").asText(null);
            String mode = root.path("targetMode").asText(validated.targetMode());
            long targetTs = root.path("targetTimestampMillis").asLong(
                    validated.targetTimestampMillis() == null ? 0L : validated.targetTimestampMillis());
            String archiveBackend = root.path("archiveBackend").asText("disabled");
            String archiveLocation = root.path("archiveLocation").asText("");
            List<PitrDtos.PitrGapDetail> gaps = new ArrayList<>();
            JsonNode gapsNode = root.path("gaps");
            if (gapsNode.isArray()) {
                for (JsonNode g : gapsNode) {
                    gaps.add(new PitrDtos.PitrGapDetail(
                            g.path("shardId").asInt(0),
                            g.path("fromSequence").asLong(0L),
                            g.path("toSequence").asLong(0L),
                            g.path("reason").asText("")));
                }
            }
            String error = root.path("error").isNull() ? null : root.path("error").asText(null);
            String cli = valid
                    ? buildSanitizedCliCommand(
                            archiveBackend, archiveLocation, selectedSnap,
                            validated.targetMode(), targetTs, validated.targetDataDir())
                    : "";
            return new PitrDtos.PitrPreviewView(
                    valid,
                    selectedSnap,
                    snapshotSource,
                    mode,
                    targetTs,
                    root.path("baseCreatedAtEpochMillis").asLong(0L),
                    root.path("baseClearEpoch").asLong(0L),
                    root.path("estimatedClearEpoch").asLong(0L),
                    root.path("clearBarriersCrossed").asInt(0),
                    root.path("shardCount").asInt(0),
                    root.path("segmentsToReplay").asLong(0L),
                    root.path("bytesToReplay").asLong(0L),
                    root.path("vectorScope").asText(DEFAULT_VECTOR_SCOPE),
                    archiveBackend,
                    archiveLocation,
                    List.copyOf(gaps),
                    error,
                    cli);
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw BusinessException.upstream("执行 PITR.PLAN 失败：" + ex.getMessage());
        }
    }

    static String buildSanitizedCliCommand(
            String archiveBackend,
            String archiveLocation,
            String selectedSnapshotId,
            String targetMode,
            long targetTimestampMillis,
            String targetDataDir) {
        String snapArg = (selectedSnapshotId == null || selectedSnapshotId.isBlank())
                ? "LATEST"
                : requireSafeResponseSnapshotId(selectedSnapshotId);
        String tsArg = "LATEST".equalsIgnoreCase(targetMode) ? "LATEST" : Long.toString(targetTimestampMillis);
        String safeTargetDir = validateIsolatedTargetDir(targetDataDir);
        String backend = archiveBackend == null ? "local" : archiveBackend.trim().toLowerCase(Locale.ROOT);

        if ("s3".equals(backend)) {
            S3ParsedLocation s3 = parseAndValidateS3Location(archiveLocation);
            StringBuilder cmd = new StringBuilder();
            cmd.append("TIERING_ARCHIVE_S3_ACCESS_KEY=\"<YOUR_ACCESS_KEY>\" ")
                    .append("TIERING_ARCHIVE_S3_SECRET_KEY=\"<YOUR_SECRET_KEY>\" ")
                    .append("scripts/pitr-restore.sh --archive-type s3 ")
                    .append("--s3-endpoint ").append(s3.endpoint()).append(' ')
                    .append("--s3-bucket ").append(s3.bucket()).append(' ');
            if (!s3.prefix().isEmpty()) {
                cmd.append("--s3-prefix ").append(s3.prefix()).append(' ');
            }
            cmd.append("--snapshot-id ").append(snapArg).append(' ')
                    .append("--target-ts ").append(tsArg).append(' ')
                    .append("--target-dir ").append(safeTargetDir);
            return cmd.toString();
        }

        String localArchiveDir = (archiveLocation == null || archiveLocation.isBlank())
                ? "/path/to/archive"
                : requireSafeLocalArchiveDir(archiveLocation.trim());
        return "scripts/pitr-restore.sh --archive-type local"
                + " --archive-dir " + localArchiveDir
                + " --snapshot-id " + snapArg
                + " --target-ts " + tsArg
                + " --target-dir " + safeTargetDir;
    }

    private static String requireSafeResponseSnapshotId(String raw) {
        String trimmed = raw.trim();
        if (trimmed.contains("..") || trimmed.startsWith("-") || !SAFE_SNAPSHOT_ID.matcher(trimmed).matches()) {
            throw BusinessException.upstream("PITR.PLAN 返回非法 snapshotId，已拒绝生成恢复命令");
        }
        return trimmed;
    }

    private static String requireSafeLocalArchiveDir(String raw) {
        if (raw.contains("..") || raw.startsWith("-") || !SAFE_LOCAL_ARCHIVE_DIR.matcher(raw).matches()) {
            throw BusinessException.upstream("PITR.PLAN 返回非法本地归档路径，已拒绝生成恢复命令");
        }
        return raw;
    }

    private static S3ParsedLocation parseAndValidateS3Location(String location) {
        String endpoint = "http://rustfs:9000";
        String bucket = "<S3_BUCKET>";
        String prefix = "";
        if (location == null || location.isBlank()) {
            return new S3ParsedLocation(endpoint, bucket, prefix);
        }
        String trimmed = location.trim();
        int openParen = trimmed.lastIndexOf('(');
        int closeParen = trimmed.lastIndexOf(')');
        String s3Part = trimmed;
        if (openParen > 0 && closeParen > openParen) {
            if (closeParen != trimmed.length() - 1) {
                throw BusinessException.upstream("PITR.PLAN 返回非法 S3 归档地址格式");
            }
            endpoint = trimmed.substring(openParen + 1, closeParen).trim();
            s3Part = trimmed.substring(0, openParen).trim();
        }
        if (s3Part.startsWith("s3://")) {
            String rest = s3Part.substring("s3://".length());
            int slash = rest.indexOf('/');
            if (slash < 0) {
                bucket = rest;
            } else {
                bucket = rest.substring(0, slash);
                prefix = rest.substring(slash + 1);
            }
        } else {
            throw BusinessException.upstream("PITR.PLAN 返回非法 S3 归档地址前缀");
        }
        if (!SAFE_S3_ENDPOINT.matcher(endpoint).matches() || endpoint.contains("..")) {
            throw BusinessException.upstream("PITR.PLAN 返回非法 S3 endpoint，已拒绝生成恢复命令");
        }
        if (!"<S3_BUCKET>".equals(bucket) && !SAFE_S3_BUCKET.matcher(bucket).matches()) {
            throw BusinessException.upstream("PITR.PLAN 返回非法 S3 bucket，已拒绝生成恢复命令");
        }
        if (!prefix.isEmpty() && (prefix.contains("..") || prefix.startsWith("-")
                || !SAFE_S3_PREFIX.matcher(prefix).matches())) {
            throw BusinessException.upstream("PITR.PLAN 返回非法 S3 prefix，已拒绝生成恢复命令");
        }
        return new S3ParsedLocation(endpoint, bucket, prefix);
    }

    private static ValidatedTarget validateTargetArgs(
            String rawMode, Long targetTimestampMillis, String rawSnapshotId, String rawTargetDataDir) {
        String mode = rawMode == null ? "LATEST" : rawMode.trim().toUpperCase(Locale.ROOT);
        if (!"LATEST".equals(mode) && !"TIMESTAMP".equals(mode)) {
            throw BusinessException.badRequest("targetMode 仅支持 LATEST 或 TIMESTAMP");
        }
        if ("TIMESTAMP".equals(mode) && (targetTimestampMillis == null || targetTimestampMillis <= 0L)) {
            throw BusinessException.badRequest("TIMESTAMP 模式下 targetTimestampMillis 必须大于 0");
        }
        String snapshotId = sanitizeOptionalSnapshotId(rawSnapshotId);
        String targetDir = validateIsolatedTargetDir(rawTargetDataDir);
        return new ValidatedTarget(mode, targetTimestampMillis, snapshotId, targetDir);
    }

    private static String sanitizeOptionalSnapshotId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.contains("..") || !SAFE_SNAPSHOT_ID.matcher(trimmed).matches()) {
            throw BusinessException.badRequest("非法 snapshotId 参数");
        }
        return trimmed;
    }

    private static String validateIsolatedTargetDir(String raw) {
        if (raw == null || raw.isBlank()) {
            throw BusinessException.badRequest("隔离目标数据目录 targetDataDir 不能为空");
        }
        String trimmed = raw.trim();
        boolean isAbsoluteUnix = trimmed.startsWith("/");
        boolean isAbsoluteWin = trimmed.length() >= 3
                && Character.isLetter(trimmed.charAt(0))
                && trimmed.charAt(1) == ':'
                && (trimmed.charAt(2) == '/' || trimmed.charAt(2) == '\\');
        if (!isAbsoluteUnix && !isAbsoluteWin) {
            throw BusinessException.badRequest("targetDataDir 必须为隔离绝对路径（例如 /var/lib/tiering-kv/pitr-restore）");
        }
        if (trimmed.contains("..") || !SAFE_TARGET_DIR.matcher(trimmed).matches()) {
            throw BusinessException.badRequest("targetDataDir 包含非法字符或路径穿越");
        }
        if ("/".equals(trimmed) || trimmed.matches("^[A-Za-z]:[/\\\\]$")) {
            throw BusinessException.badRequest("targetDataDir 不可为根目录");
        }
        return trimmed;
    }

    /**
     * v7.3.3 M4-P2-09：仅 ADMIN / OPS（且若为 API Key 须持有 backup:write 或 cluster:admin）
     * 可查看内部 S3 endpoint/bucket、宿主机目标路径与离线 CLI；VIEWER / backup:read 仅获知只读时间窗与审批状态。
     */
    private static boolean canViewSensitivePitrDetails() {
        try {
            var principal = SecurityUtils.currentUser();
            if (principal == null || principal.role() == null) {
                return false;
            }
            boolean opsOrAdmin = principal.role() == io.tieringkv.webconsole.domain.Role.ADMIN
                    || principal.role() == io.tieringkv.webconsole.domain.Role.OPS;
            if (!opsOrAdmin) {
                return false;
            }
            if (principal.isApiKey()) {
                return principal.apiKeyScopes().contains(io.tieringkv.webconsole.domain.ApiKeyScope.BACKUP_WRITE)
                        || principal.apiKeyScopes().contains(io.tieringkv.webconsole.domain.ApiKeyScope.CLUSTER_ADMIN);
            }
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static PitrDtos.PitrPlanView toView(PitrRecoveryPlan p) {
        return toView(p, true);
    }

    private static PitrDtos.PitrPlanView toView(PitrRecoveryPlan p, boolean includeSensitive) {
        return new PitrDtos.PitrPlanView(
                p.getId(),
                p.getInstanceId(),
                p.getInstanceName(),
                p.getBaseSnapshotId(),
                p.getTargetMode(),
                p.getTargetTimestampMs(),
                includeSensitive ? p.getTargetDataDir() : "",
                p.getArchiveBackend(),
                includeSensitive ? p.getArchiveLocation() : "",
                p.getSegmentsToReplay(),
                p.getClearBarriersCrossed(),
                p.getVectorScope(),
                includeSensitive ? p.getCliCommand() : "",
                p.getStatus(),
                p.getApprovedBy(),
                p.getNote(),
                p.getCreatedAt());
    }

    private static String truncate(String s) {
        return truncate(s, 200);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private record ValidatedTarget(
            String targetMode, Long targetTimestampMillis, String baseSnapshotId, String targetDataDir) {
    }

    private record S3ParsedLocation(String endpoint, String bucket, String prefix) {
    }
}
