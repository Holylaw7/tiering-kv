package io.tieringkv.webconsole.web.dto;

import io.tieringkv.webconsole.domain.ApiKey;
import io.tieringkv.webconsole.domain.ApiKeyScope;
import io.tieringkv.webconsole.domain.Role;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

/** API Key 管理 DTO（Wave 8A / ADR-0389）。 */
public final class ApiKeyDtos {

    private ApiKeyDtos() {
    }

    public record CreateApiKeyRequest(
            @NotBlank(message = "API Key 名称不能为空")
            @Size(max = 64, message = "API Key 名称最长 64 字符")
            String name,
            @Size(max = 255, message = "描述最长 255 字符")
            String description,
            @NotEmpty(message = "至少选择一个权限 Scope")
            List<String> scopes,
            @Min(value = 1, message = "有效天数最小为 1 天")
            @Max(value = 365, message = "有效天数最大为 365 天")
            Integer expiresInDays) {
    }

    /** 列表/详情视图：仅暴露脱敏前缀（如 tkv_aB3x9Kq2），绝不含哈希或明文。 */
    public record ApiKeyView(
            Long id,
            String name,
            String description,
            String keyPrefix,
            List<String> scopes,
            Long ownerUserId,
            String ownerUsername,
            int status,
            boolean expired,
            LocalDateTime expiresAt,
            LocalDateTime lastUsedAt,
            String lastUsedIp,
            LocalDateTime revokedAt,
            String revokedBy,
            LocalDateTime createdAt) {

        public static ApiKeyView of(ApiKey key) {
            boolean isExpired = key.getExpiresAt() != null
                    && !key.getExpiresAt().isAfter(LocalDateTime.now());
            List<String> scopeCodes = ApiKeyScope.parseCsv(key.getScopes()).stream()
                    .map(ApiKeyScope::code)
                    .toList();
            return new ApiKeyView(
                    key.getId(),
                    key.getName(),
                    key.getDescription(),
                    key.getKeyPrefix(),
                    scopeCodes,
                    key.getOwnerUserId(),
                    key.getOwnerUsername(),
                    key.getStatus(),
                    isExpired,
                    key.getExpiresAt(),
                    key.getLastUsedAt(),
                    key.getLastUsedIp(),
                    key.getRevokedAt(),
                    key.getRevokedBy(),
                    key.getCreatedAt());
        }
    }

    /** 创建响应：plaintextKey 仅在创建瞬间返回这一次，服务端不存明文。 */
    public record ApiKeyCreateResponse(ApiKeyView key, String plaintextKey) {
    }

    /** 可选 Scope 字典视图（按当前登录用户角色标明是否允许勾选）。 */
    public record ApiKeyScopeView(
            String code,
            Role minRole,
            String description,
            boolean allowedForCurrentUser) {
    }
}
