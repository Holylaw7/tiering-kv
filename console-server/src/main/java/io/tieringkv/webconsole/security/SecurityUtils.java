package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.BusinessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** 当前登录用户访问器。 */
public final class SecurityUtils {

    private SecurityUtils() {
    }

    public static UserPrincipal currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal principal)) {
            throw BusinessException.unauthorized("未登录或登录已过期");
        }
        return principal;
    }

    public static String currentUsername() {
        return currentUser().username();
    }

    /**
     * 纵深防御（v7.3.3 M4-P1-01）：若当前上下文认证主体为 API Key，立即拒绝操作。
     * 用于用户管理、API Key 管理等硬禁止领域服务层，独立于 Servlet Filter 生效。
     */
    public static void rejectIfApiKey(String message) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.getPrincipal() instanceof UserPrincipal principal
                && principal.isApiKey()) {
            throw BusinessException.forbidden(message);
        }
    }
}
