package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.domain.BackupRecord;
import io.tieringkv.webconsole.service.AuditService;
import io.tieringkv.webconsole.service.BackupCapacityService;
import io.tieringkv.webconsole.service.BackupRetentionService;
import io.tieringkv.webconsole.service.BackupService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 备份与恢复接口。 */
@RestController
@RequestMapping("/api/v1/backups")
public class BackupController {

    private final BackupService backupService;
    private final BackupRetentionService retentionService;
    private final BackupCapacityService capacityService;
    private AuditService auditService;

    public BackupController(BackupService backupService, BackupRetentionService retentionService,
                            BackupCapacityService capacityService) {
        this.backupService = backupService;
        this.retentionService = retentionService;
        this.capacityService = capacityService;
    }

    @Autowired(required = false)
    void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    @GetMapping
    public ApiResponse<List<BackupRecord>> list(@RequestParam(required = false) Long instanceId) {
        return ApiResponse.ok(backupService.list(instanceId));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<BackupRecord> create(@RequestParam Long instanceId) {
        return ApiResponse.ok(backupService.export(instanceId));
    }

    @PostMapping("/{id}/restore")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<BackupRecord> restore(
            @PathVariable Long id,
            @RequestBody(required = false) BackupService.RestoreRequest request) {
        boolean safetySnapshot = request != null && request.createSafetySnapshot();
        return ApiResponse.ok(backupService.restore(id, safetySnapshot));
    }

    /** 校验备份归档 SHA-256 摘要与 Gzip/JSONL 结构完整性（v6.4.0 D1）。 */
    @PostMapping("/{id}/verify")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<BackupService.BackupVerifyResult> verify(@PathVariable Long id) {
        return ApiResponse.ok(backupService.verify(id));
    }

    /** 恢复前只读 Dry-Run 冲突预览（基于 RESP Pipeline EXISTS，不修改任何键值，v6.4.0 D1）。 */
    @PostMapping("/{id}/restore/preview")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<BackupService.RestorePreviewView> previewRestore(@PathVariable Long id) {
        return ApiResponse.ok(backupService.previewRestore(id));
    }

    @GetMapping("/{id}/download")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ResponseEntity<Resource> download(@PathVariable Long id) {
        BackupService.DownloadStream stream = backupService.openDownload(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + stream.fileName() + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new InputStreamResource(stream.inputStream()));
    }

    /** 手工触发一次保留清理（ADR-0367 + v6.5.2 P2 审计留痕）。 */
    @PostMapping("/purge")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<BackupRetentionService.PurgeReport> purge() {
        BackupRetentionService.PurgeReport report = retentionService.purge();
        if (auditService != null) {
            auditService.record("BACKUP_PURGE", "retention",
                    "deleted=" + report.deleted() + ",failed=" + report.failed()
                            + ",orphans=" + report.orphanRemoved(),
                    report.failed() == 0);
        }
        return ApiResponse.ok(report);
    }

    /** 磁盘容量视图（ADR-0369）。 */
    @GetMapping("/capacity")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<BackupCapacityService.CapacityView> capacity() {
        return ApiResponse.ok(capacityService.view());
    }

    /** 保留策略与上次清理结果。 */
    @GetMapping("/retention")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<BackupRetentionService.RetentionView> retention() {
        return ApiResponse.ok(retentionService.view());
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        try {
            retentionService.delete(id);
            if (auditService != null) {
                auditService.record("BACKUP_DELETE", "backup#" + id, "deleted", true);
            }
            return ApiResponse.ok();
        } catch (RuntimeException ex) {
            if (auditService != null) {
                auditService.record("BACKUP_DELETE", "backup#" + id, ex.getMessage(), false);
            }
            throw ex;
        }
    }

    /** 手工触发数据面物理快照 BGSAVE（N1-B）。 */
    @PostMapping("/checkpoint")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<BackupService.CheckpointResult> checkpoint(@RequestParam Long instanceId) {
        return ApiResponse.ok(backupService.triggerCheckpoint(instanceId));
    }

    /** 查询最近一次物理快照状态（N1-B）。 */
    @GetMapping("/checkpoint/status")
    public ApiResponse<BackupService.CheckpointStatusView> checkpointStatus(@RequestParam Long instanceId) {
        return ApiResponse.ok(backupService.checkpointStatus(instanceId));
    }
}