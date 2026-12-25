package io.tieringkv.webconsole.web;

import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.UserPrincipal;
import io.tieringkv.webconsole.service.DashboardSseHub;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 实时推送流接口（Wave 4 U1-b / ADR-0375）：
 * 仅接受标准 {@code Authorization: Bearer} 请求头鉴权（严禁 URL Query 传 Token）。
 */
@RestController
@RequestMapping("/api/v1/stream")
public class StreamController {

    private final DashboardSseHub sseHub;

    public StreamController(DashboardSseHub sseHub) {
        this.sseHub = sseHub;
    }

    @GetMapping("/dashboard")
    public SseEmitter dashboardStream(@RequestParam(required = false) Long instanceId,
                                      HttpServletResponse response) {
        UserPrincipal current = SecurityUtils.currentUser();
        SseEmitter emitter = sseHub.subscribe(
                current.id(), instanceId, current.tokenVersion(), current.authMethod(), current.apiKeyId());
        // 显式关闭反向代理缓冲与缓存，与 Nginx location /api/v1/stream/ 形成双保险
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
        return emitter;
    }
}
