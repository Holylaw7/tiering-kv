package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.service.DiagBundleService;
import io.tieringkv.webconsole.service.DynamicLogLevelService;
import io.tieringkv.webconsole.service.OpsLogQueryService;
import io.tieringkv.webconsole.web.dto.OpsDtos.DiagBundleRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelOverrideView;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelStateView;
import io.tieringkv.webconsole.web.dto.OpsDtos.LogLevelUpdateRequest;
import io.tieringkv.webconsole.web.dto.OpsDtos.OpsLogPageView;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * 运维日志骨架、一键脱敏诊断包与动态日志调级接口（v7.3.4 Phase 1）。
 */
@RestController
@RequestMapping("/api/v1/ops")
public class OpsController {

    private static final DateTimeFormatter FILE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final OpsLogQueryService logQueryService;
    private final DiagBundleService diagBundleService;
    private final DynamicLogLevelService dynamicLogLevelService;

    public OpsController(OpsLogQueryService logQueryService,
                         DiagBundleService diagBundleService,
                         DynamicLogLevelService dynamicLogLevelService) {
        this.logQueryService = logQueryService;
        this.diagBundleService = diagBundleService;
        this.dynamicLogLevelService = dynamicLogLevelService;
    }

    /** 只读结构化运维日志倒序分页查询（仅 ADMIN / OPS 可见）。 */
    @GetMapping("/logs")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ApiResponse<OpsLogPageView> logs(
            @RequestParam(required = false) String requestId,
            @RequestParam(required = false) String eventCode,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ApiResponse.ok(logQueryService.query(requestId, eventCode, level, module, from, to, page, size));
    }

    /** 导出轻量脱敏诊断包（.zip，强制落审计，仅 ADMIN / OPS 可用）。 */
    @PostMapping("/diag-bundle")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public ResponseEntity<byte[]> diagBundle(@Valid @RequestBody(required = false) DiagBundleRequest request) {
        byte[] zip = diagBundleService.buildBundle(request);
        String filename = "tiering-kv-diag-" + FILE_STAMP.format(Instant.now()) + ".zip";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(zip);
    }

    /** 查询当前生效的动态日志级别覆盖与剩余 TTL（仅 ADMIN 可用）。 */
    @GetMapping("/log-level")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<LogLevelStateView> getLogLevels() {
        return ApiResponse.ok(dynamicLogLevelService.state());
    }

    /** 设置白名单 Logger 动态日志级别并附带自动回落 TTL（仅 ADMIN 可用，API Key 硬禁止）。 */
    @PutMapping("/log-level")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<LogLevelOverrideView> updateLogLevel(@Valid @RequestBody LogLevelUpdateRequest request) {
        return ApiResponse.ok(dynamicLogLevelService.update(request));
    }

    /** 提前手动恢复指定 Logger 到调级前原级别（仅 ADMIN 可用，API Key 硬禁止）。 */
    @DeleteMapping("/log-level")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Boolean> revertLogLevel(@RequestParam String logger) {
        return ApiResponse.ok(dynamicLogLevelService.revert(logger));
    }
}
