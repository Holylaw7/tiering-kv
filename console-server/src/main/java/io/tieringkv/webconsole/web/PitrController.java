package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.service.PitrService;
import io.tieringkv.webconsole.web.dto.PitrDtos;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** PITR 时间点恢复窗口查询、只读 Dry-Run 预演与 ADMIN 二次确认审批接口（Wave 4 K3-3，ADR-0378）。 */
@RestController
@RequestMapping("/api/v1/pitr")
public class PitrController {

    private final PitrService pitrService;

    public PitrController(PitrService pitrService) {
        this.pitrService = pitrService;
    }

    /** 查询目标实例 PITR 可恢复时间窗口与基线快照列表（兼容旧版数据面降级）。 */
    @GetMapping("/window")
    public ApiResponse<PitrDtos.PitrWindowView> window(@RequestParam Long instanceId) {
        return ApiResponse.ok(pitrService.window(instanceId));
    }

    /** 只读校验物理快照 SHA-256 与结构完整性（SNAPSHOT.VERIFY）。 */
    @PostMapping("/verify-snapshot")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<PitrDtos.SnapshotVerifyView> verifySnapshot(
            @RequestParam Long instanceId,
            @RequestParam(required = false) String snapshotId) {
        return ApiResponse.ok(pitrService.verifySnapshot(instanceId, snapshotId));
    }

    /** 只读 Dry-Run 预演 PITR 恢复链并生成脱敏离线 CLI 命令（零数据面写副作用）。 */
    @PostMapping("/preview")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<PitrDtos.PitrPreviewView> preview(@RequestBody PitrDtos.PitrPreviewRequest request) {
        return ApiResponse.ok(pitrService.preview(request));
    }

    /** ADMIN 二次确认生成离线恢复审批计划并持久化至 Flyway V14 审计台账。 */
    @PostMapping("/plans")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<PitrDtos.PitrPlanView> approvePlan(@RequestBody PitrDtos.PitrPlanApproveRequest request) {
        return ApiResponse.ok(pitrService.approvePlan(request));
    }

    /** 查询历史已审批 PITR 离线恢复计划台账。 */
    @GetMapping("/plans")
    public ApiResponse<List<PitrDtos.PitrPlanView>> listPlans(@RequestParam(required = false) Long instanceId) {
        return ApiResponse.ok(pitrService.listPlans(instanceId));
    }
}
