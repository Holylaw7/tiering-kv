package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.common.PageBounds;
import io.tieringkv.webconsole.common.PageResult;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.SecurityUtils;
import io.tieringkv.webconsole.security.UserAuthStateCache;
import io.tieringkv.webconsole.web.dto.UserCreateRequest;
import io.tieringkv.webconsole.web.dto.UserUpdateRequest;
import io.tieringkv.webconsole.web.dto.UserView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** 用户管理（仅 ADMIN）。 */
@Service
public class UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private UserAuthStateCache authStateCache;
    private DashboardSseHub sseHub;

    public UserService(UserRepository userRepository, PasswordEncoder passwordEncoder,
                       AuditService auditService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
    }

    @Autowired(required = false)
    void setAuthStateCache(UserAuthStateCache authStateCache) {
        this.authStateCache = authStateCache;
    }

    @Autowired(required = false)
    void setSseHub(DashboardSseHub sseHub) {
        this.sseHub = sseHub;
    }

    public PageResult<UserView> page(String keyword, int page, int size) {
        SecurityUtils.rejectIfApiKey("API Key 不允许管理或查询用户账号");
        if (PageBounds.isOffsetOverflow(page, size)) {
            return PageResult.of(List.of(), 0L, PageBounds.safePage(page), PageBounds.safeSize(size));
        }
        PageRequest request = PageBounds.of(page, size);
        Page<User> result = keyword == null || keyword.isBlank()
                ? userRepository.findAll(request)
                : userRepository.findByUsernameContainingOrderByIdAsc(keyword.trim(), request);
        List<UserView> items = result.getContent().stream().map(UserView::of).toList();
        return PageResult.of(items, result.getTotalElements(),
                PageBounds.safePage(page), PageBounds.safeSize(size));
    }

    @Transactional
    public UserView create(UserCreateRequest request) {
        SecurityUtils.rejectIfApiKey("API Key 不允许创建用户账号");
        String username = request.username().trim();
        if (userRepository.existsByUsername(username)) {
            throw BusinessException.conflict("用户名已存在：" + username);
        }
        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(request.password()));
        user.setNickname(request.nickname());
        user.setEmail(request.email());
        user.setRole(request.role());
        user.setStatus(1);
        userRepository.save(user);
        auditService.record("USER_CREATE", username, "role=" + request.role(), true);
        return UserView.of(user);
    }

    @Transactional
    public UserView update(Long id, UserUpdateRequest request) {
        SecurityUtils.rejectIfApiKey("API Key 不允许修改用户账号");
        User user = find(id);
        if (request.nickname() != null) {
            user.setNickname(request.nickname());
        }
        if (request.email() != null) {
            user.setEmail(request.email());
        }
        boolean revokeToken = false;
        if (request.role() != null) {
            guardLastAdmin(user, request.role());
            if (request.role() != user.getRole()) {
                revokeToken = true;
            }
            user.setRole(request.role());
        }
        if (request.status() != null) {
            if (request.status() != 0 && request.status() != 1) {
                throw BusinessException.badRequest("状态取值只能为 0 或 1");
            }
            if (request.status() == 0) {
                guardLastAdmin(user, null);
                if (user.getId().equals(SecurityUtils.currentUser().id())) {
                    throw BusinessException.badRequest("不能禁用当前登录账号");
                }
                if (user.getStatus() != 0) {
                    revokeToken = true;
                }
            }
            user.setStatus(request.status());
        }
        if (revokeToken) {
            user.bumpTokenVersion();
        }
        userRepository.save(user);
        evictAuthCache(user.getId());
        if (revokeToken) {
            disconnectSse(user.getId(), "user_revoked");
        }
        auditService.record("USER_UPDATE", user.getUsername(),
                "role=" + user.getRole() + ",status=" + user.getStatus()
                        + (revokeToken ? ",tokenRevoked=true" : ""), true);
        return UserView.of(user);
    }

    @Transactional
    public void resetPassword(Long id, String rawPassword) {
        SecurityUtils.rejectIfApiKey("API Key 不允许重置用户口令");
        User user = find(id);
        user.setPassword(passwordEncoder.encode(rawPassword));
        user.bumpTokenVersion();
        userRepository.save(user);
        evictAuthCache(user.getId());
        disconnectSse(user.getId(), "password_reset");
        auditService.record("USER_PASSWORD_RESET", user.getUsername(), "tokenRevoked=true", true);
    }

    @Transactional
    public void delete(Long id) {
        SecurityUtils.rejectIfApiKey("API Key 不允许删除用户账号");
        User user = find(id);
        if (user.getId().equals(SecurityUtils.currentUser().id())) {
            throw BusinessException.badRequest("不能删除当前登录账号");
        }
        guardLastAdmin(user, null);
        userRepository.delete(user);
        evictAuthCache(user.getId());
        disconnectSse(user.getId(), "user_deleted");
        auditService.record("USER_DELETE", user.getUsername(), null, true);
    }

    private void evictAuthCache(Long userId) {
        if (authStateCache != null) {
            authStateCache.evictAfterCommit(userId);
        }
    }

    private void disconnectSse(Long userId, String reason) {
        if (sseHub != null) {
            sseHub.disconnectUserAfterCommit(userId, reason);
        }
    }

    private User find(Long id) {
        return userRepository.findById(id)
                .orElseThrow(() -> BusinessException.notFound("用户不存在：" + id));
    }

    /** 保护最后一个 ADMIN 不被降级/禁用/删除（v7.3.3 M4-P2-06：先悲观锁全量启用 ADMIN 行再计数，杜绝并发 TOCTOU）。 */
    private void guardLastAdmin(User target, Role newRole) {
        if (target.getRole() != Role.ADMIN) {
            return;
        }
        boolean stillAdmin = newRole == Role.ADMIN;
        if (stillAdmin) {
            return;
        }
        List<User> lockedAdmins = userRepository.findAllByRoleAndStatusForUpdate(Role.ADMIN, 1);
        long admins = (lockedAdmins != null && !lockedAdmins.isEmpty())
                ? lockedAdmins.size()
                : userRepository.countByRoleAndStatus(Role.ADMIN, 1);
        if (admins <= 1) {
            throw BusinessException.badRequest("系统必须保留至少一个启用的管理员");
        }
    }
}
