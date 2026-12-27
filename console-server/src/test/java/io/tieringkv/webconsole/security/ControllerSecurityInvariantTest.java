package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.config.SecurityConfig;
import io.tieringkv.webconsole.config.SecurityConfig.PublicEndpoint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REST 鉴权反射不变量门禁：
 * <ul>
 *   <li>全量反射扫描 {@code io.tieringkv.webconsole.web} 下所有 {@code @RestController} 映射（含类级 {@code @PreAuthorize}）；</li>
 *   <li>校验每条映射严格落入且仅落入「method-aware PUBLIC_ENDPOINTS 白名单 / 显式 @PreAuthorize / 锁定仅认证基线」三集合之一；</li>
 *   <li>严禁 {@code /api/v1/auth/**} 粗放行、{@code @PreAuthorize("permitAll()")} 及未登记的新增裸端点；</li>
 *   <li>通过真实 {@code SecurityFilterChain} 验证匿名访问与错误 HTTP Method 拦截语义。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ControllerSecurityInvariantTest {

    private static final String WEB_PACKAGE = "io.tieringkv.webconsole.web";

    /**
     * 显式锁定的 36 条“仅认证兜底（anyRequest().authenticated()，无 @PreAuthorize）”基线端点：
     * 任何新增未标注 @PreAuthorize 且未登记于 PUBLIC_ENDPOINTS 的接口都会立即导致门禁失败。
     */
    private static final Set<PublicEndpoint> AUTH_ONLY_BASELINE = Set.of(
            // 认证自助（3）
            new PublicEndpoint(HttpMethod.GET, "/api/v1/auth/me"),
            new PublicEndpoint(HttpMethod.POST, "/api/v1/auth/password"),
            new PublicEndpoint(HttpMethod.POST, "/api/v1/auth/logout"),
            // API Key 自助管理（服务层强校验非 API Key 主体与角色/属主，5）
            new PublicEndpoint(HttpMethod.GET, "/api/v1/api-keys/scopes"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/api-keys"),
            new PublicEndpoint(HttpMethod.POST, "/api/v1/api-keys"),
            new PublicEndpoint(HttpMethod.POST, "/api/v1/api-keys/{id}/revoke"),
            new PublicEndpoint(HttpMethod.DELETE, "/api/v1/api-keys/{id}"),
            // 只读 / 探活 / SSE / 分析（28）
            new PublicEndpoint(HttpMethod.GET, "/api/v1/alerts/channels"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/alerts/rules"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/alerts/events"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/backups"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/backups/checkpoint/status"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/backups/schedules"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/cluster/topology"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/cluster/k8s/targets"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/cluster/k8s/clusters"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/dashboard/overview"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/dashboard/trends"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/instances"),
            new PublicEndpoint(HttpMethod.POST, "/api/v1/instances/{id}/probe"),
            new PublicEndpoint(HttpMethod.POST, "/api/v1/keys/analyze"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/keys/scan"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/keys/detail"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/multimodel/vector/collections"),
            new PublicEndpoint(HttpMethod.POST, "/api/v1/multimodel/vector/search"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/multimodel/timeseries/keys"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/multimodel/timeseries/range"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/multimodel/json/keys"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/multimodel/json/get"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/pitr/window"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/pitr/plans"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/slowlog"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/stream/dashboard"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/system/tables"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/system/info")
    );

    @Autowired
    private MockMvc mockMvc;

    private record DiscoveredEndpoint(
            PublicEndpoint endpoint,
            String handlerName,
            String preAuthorizeExpr,
            boolean classLevelPreAuthorize) {
    }

    @Test
    void allControllerMappingsAreCategorizedWithoutBareEndpointsOrWildcardAuthBypass() throws Exception {
        // 1. 禁止 /api/v1/auth/** 粗放行与非 controller 规则越界
        assertThat(SecurityConfig.PUBLIC_ENDPOINTS).hasSize(4);
        for (PublicEndpoint ep : SecurityConfig.PUBLIC_ENDPOINTS) {
            assertThat(ep.method()).isNotNull();
            assertThat(ep.path()).doesNotContain("*").doesNotContain("/**");
        }
        for (String infra : SecurityConfig.PUBLIC_INFRA_PATTERNS) {
            assertThat(infra).doesNotStartWith("/api/");
        }

        // 2. 全量反射扫描 @RestController
        List<Class<?>> controllers = scanRestControllers();
        assertThat(controllers).hasSize(20);

        Map<PublicEndpoint, DiscoveredEndpoint> discovered = new LinkedHashMap<>();
        for (Class<?> controller : controllers) {
            RequestMapping classMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            String[] classPaths = (classMapping != null && classMapping.path().length > 0)
                    ? classMapping.path() : new String[]{""};
            PreAuthorize classPreAuth = AnnotatedElementUtils.findMergedAnnotation(controller, PreAuthorize.class);

            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                PreAuthorize methodPreAuth = AnnotatedElementUtils.findMergedAnnotation(method, PreAuthorize.class);
                String expr = methodPreAuth != null
                        ? methodPreAuth.value()
                        : (classPreAuth != null ? classPreAuth.value() : null);
                if (expr != null) {
                    assertThat(expr.toLowerCase())
                            .as("禁止在 %s.%s 使用 permitAll()", controller.getSimpleName(), method.getName())
                            .doesNotContain("permitall");
                }

                RequestMethod[] httpMethods = mapping.method();
                assertThat(httpMethods)
                        .as("端点 %s.%s 必须声明明确 HTTP Method", controller.getSimpleName(), method.getName())
                        .isNotEmpty();

                String[] methodPaths = mapping.path().length > 0 ? mapping.path() : new String[]{""};
                for (String cp : classPaths) {
                    for (String mp : methodPaths) {
                        String fullPath = normalizePath(cp, mp);
                        for (RequestMethod rm : httpMethods) {
                            PublicEndpoint key = new PublicEndpoint(HttpMethod.valueOf(rm.name()), fullPath);
                            DiscoveredEndpoint prev = discovered.put(key, new DiscoveredEndpoint(
                                    key,
                                    controller.getSimpleName() + "." + method.getName(),
                                    expr,
                                    methodPreAuth == null && classPreAuth != null));
                            assertThat(prev).as("重复 HTTP 映射 %s", key).isNull();
                        }
                    }
                }
            }
        }

        assertThat(discovered).hasSize(108);

        Set<PublicEndpoint> publicSet = new LinkedHashSet<>(SecurityConfig.PUBLIC_ENDPOINTS);
        Set<PublicEndpoint> preAuthorized = new LinkedHashSet<>();
        Set<PublicEndpoint> authOnlyActual = new LinkedHashSet<>();
        int classLevelProtectedCount = 0;

        for (DiscoveredEndpoint ep : discovered.values()) {
            boolean isPublic = publicSet.contains(ep.endpoint());
            boolean hasRole = ep.preAuthorizeExpr() != null;
            if (isPublic) {
                assertThat(hasRole)
                        .as("公开白名单端点不应同时声明 @PreAuthorize: %s", ep.handlerName())
                        .isFalse();
            } else if (hasRole) {
                preAuthorized.add(ep.endpoint());
                if (ep.classLevelPreAuthorize()) {
                    classLevelProtectedCount++;
                }
            } else {
                authOnlyActual.add(ep.endpoint());
            }
        }

        // 3. 精确三集合互斥完备性校验（4 公开 + 68 显式角色含 7 类级 + 36 仅认证基线 = 108）
        assertThat(discovered.keySet()).containsAll(publicSet);
        assertThat(preAuthorized).hasSize(68);
        assertThat(classLevelProtectedCount).isEqualTo(7);
        assertThat(authOnlyActual)
                .as("仅认证端点集合与显式 36 条基线必须完全一致，新增裸端点须补 @PreAuthorize 或评审登记")
                .containsExactlyInAnyOrderElementsOf(AUTH_ONLY_BASELINE);
        assertThat(publicSet).doesNotContainAnyElementsOf(preAuthorized);
        assertThat(publicSet).doesNotContainAnyElementsOf(AUTH_ONLY_BASELINE);
        assertThat(preAuthorized).doesNotContainAnyElementsOf(AUTH_ONLY_BASELINE);
    }

    @Test
    void realSecurityFilterChainEnforcesMethodAwarePublicEndpointsAndBlocksAnonymousProtectedCalls() throws Exception {
        // 1. 4 条公开端点匿名可达（不返 401）
        assertThat(mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody_inv\",\"password\":\"wrong\"}"))
                .andReturn().getResponse().getStatus()).isIn(401, 429); // 业务 401/429 而非安全入口 40100
        String loginResp = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody_inv_2\",\"password\":\"wrong\"}"))
                .andReturn().getResponse().getContentAsString();
        assertThat(loginResp).doesNotContain("未登录或登录已过期");

        mockMvc.perform(get("/api/v1/auth/oidc/config"))
                .andExpect(status().isOk());
        assertThat(mockMvc.perform(get("/api/v1/auth/oidc/authorize"))
                .andReturn().getResponse().getStatus()).isNotEqualTo(401);
        assertThat(mockMvc.perform(get("/api/v1/auth/oidc/callback"))
                .andReturn().getResponse().getStatus()).isNotEqualTo(401);

        // 2. Method-aware 校验：对公开路径使用未授权 HTTP Method 匿名访问被拦截为 401
        mockMvc.perform(get("/api/v1/auth/login")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/oidc/config")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/oidc/authorize")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/oidc/callback")).andExpect(status().isUnauthorized());

        // 3. /api/v1/auth/* 其余非公开端点 + 基线端点 + 管理员端点匿名一律 401
        mockMvc.perform(get("/api/v1/auth/me")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/password")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"oldPassword\":\"a\",\"newPassword\":\"b1234567\"}")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/logout")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/api-keys")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/users")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/audit")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/slowlog").param("instanceId", "1")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/system/info").param("instanceId", "1")).andExpect(status().isUnauthorized());
    }

    private static List<Class<?>> scanRestControllers() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<Class<?>> result = new ArrayList<>();
        for (BeanDefinition bd : scanner.findCandidateComponents(WEB_PACKAGE)) {
            result.add(Class.forName(bd.getBeanClassName()));
        }
        result.sort(Comparator.comparing(Class::getName));
        return result;
    }

    private static String normalizePath(String classPath, String methodPath) {
        String a = classPath == null ? "" : classPath.trim();
        String b = methodPath == null ? "" : methodPath.trim();
        if (a.endsWith("/")) {
            a = a.substring(0, a.length() - 1);
        }
        if (!b.isEmpty() && !b.startsWith("/")) {
            b = "/" + b;
        }
        String joined = a + b;
        return joined.isEmpty() ? "/" : joined;
    }
}
