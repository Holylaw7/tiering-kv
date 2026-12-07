package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.service.ApiKeyService;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.ApiKeyCreateResponse;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.ApiKeyScopeView;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.ApiKeyView;
import io.tieringkv.webconsole.web.dto.ApiKeyDtos.CreateApiKeyRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 细粒度 API Key 管理接口（Wave 8A / ADR-0389）：支持按当前角色上限自助创建、查询与即时吊销。 */
@RestController
@RequestMapping("/api/v1/api-keys")
public class ApiKeyController {

    private final ApiKeyService apiKeyService;

    public ApiKeyController(ApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    /** 查询全部可选 Scope 字典及当前用户角色是否允许勾选。 */
    @GetMapping("/scopes")
    public ApiResponse<List<ApiKeyScopeView>> scopes() {
        return ApiResponse.ok(apiKeyService.availableScopes());
    }

    /** 列出 API Key（ADMIN 可查看全部或按 ownerUserId 过滤，非 ADMIN 仅见本人名下 Key）。 */
    @GetMapping
    public ApiResponse<List<ApiKeyView>> list(
            @RequestParam(required = false) Long ownerUserId,
            @RequestParam(defaultValue = "true") boolean includeRevoked) {
        return ApiResponse.ok(apiKeyService.list(ownerUserId, includeRevoked));
    }

    /** 创建新 API Key（明文仅本次返回，库内只存前缀与 SHA-256 摘要）。 */
    @PostMapping
    public ApiResponse<ApiKeyCreateResponse> create(@Valid @RequestBody CreateApiKeyRequest request) {
        return ApiResponse.ok(apiKeyService.create(request));
    }

    /** 即时吊销指定 API Key（幂等，属主或 ADMIN 可操作）。 */
    @PostMapping("/{id}/revoke")
    public ApiResponse<ApiKeyView> revoke(@PathVariable Long id) {
        return ApiResponse.ok(apiKeyService.revoke(id));
    }

    /** DELETE 语义别名：即时吊销指定 API Key。 */
    @DeleteMapping("/{id}")
    public ApiResponse<ApiKeyView> delete(@PathVariable Long id) {
        return ApiResponse.ok(apiKeyService.revoke(id));
    }
}
