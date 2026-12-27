package io.tieringkv.webconsole.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 运维日志查询、脱敏诊断包与动态日志调级 DTO（v7.3.4 Phase 1）。 */
public final class OpsDtos {

    private OpsDtos() {
    }

    public record OpsLogEntry(
            String ts,
            String level,
            String service,
            String module,
            String eventCode,
            String requestId,
            String connId,
            Integer shardId,
            String msg,
            Map<String, Object> ctx) {

        public OpsLogEntry {
            ctx = ctx == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(ctx));
        }
    }

    public record OpsLogPageView(
            List<OpsLogEntry> items,
            long total,
            int page,
            int size,
            int scannedLines,
            boolean truncated,
            List<String> eventCodes) {

        public OpsLogPageView {
            items = items == null ? List.of() : List.copyOf(items);
            eventCodes = eventCodes == null ? List.of() : List.copyOf(eventCodes);
        }
    }

    public record DiagBundleRequest(
            Long instanceId,
            @Min(10) @Max(2000) Integer maxLogEntries,
            @Min(1) @Max(256) Integer slowLogLimit) {
    }

    public record LogLevelUpdateRequest(
            @NotBlank @Size(max = 128) String logger,
            @NotBlank @Size(max = 16) String level,
            @Min(1) @Max(60) Integer ttlMinutes) {
    }

    public record LogLevelOverrideView(
            String logger,
            String originalLevel,
            String activeLevel,
            String expiresAt,
            long remainingSeconds,
            String updatedBy) {
    }

    public record LogLevelStateView(
            List<String> allowedPrefixes,
            int defaultTtlMinutes,
            int maxTtlMinutes,
            List<LogLevelOverrideView> activeOverrides) {

        public LogLevelStateView {
            allowedPrefixes = allowedPrefixes == null ? List.of() : List.copyOf(allowedPrefixes);
            activeOverrides = activeOverrides == null ? List.of() : List.copyOf(activeOverrides);
        }
    }
}
