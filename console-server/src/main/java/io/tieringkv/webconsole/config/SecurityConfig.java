package io.tieringkv.webconsole.config;

import tools.jackson.databind.ObjectMapper;
import io.tieringkv.webconsole.common.ApiResponse;
import io.tieringkv.webconsole.security.ApiKeyScopeEnforcementFilter;
import io.tieringkv.webconsole.security.CookieCsrfFilter;
import io.tieringkv.webconsole.security.JwtAuthenticationFilter;
import io.tieringkv.webconsole.security.RequestBodySizeLimitFilter;
import io.tieringkv.webconsole.service.AuditService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

/** 无状态 JWT 安全配置。 */
@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    /** Method-aware 公开端点定义。 */
    public record PublicEndpoint(HttpMethod method, String path) {
    }

    /**
     * 全站唯一 Controller 匿名端点事实源（精确 method-aware，严禁 /api/v1/auth/** 粗放行）。
     * {@code SecurityFilterChain}、{@code ControllerSecurityInvariantTest} 与抗日志放大测试共享此单一常量。
     */
    public static final List<PublicEndpoint> PUBLIC_ENDPOINTS = List.of(
            new PublicEndpoint(HttpMethod.POST, "/api/v1/auth/login"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/auth/oidc/config"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/auth/oidc/authorize"),
            new PublicEndpoint(HttpMethod.GET, "/api/v1/auth/oidc/callback")
    );

    /** 非 Controller 基础设施匿名 URL 模式（健康探针、OpenAPI 文档与 Boot /error）。 */
    public static final List<String> PUBLIC_INFRA_PATTERNS = List.of(
            "/actuator/health",
            "/actuator/health/**",
            "/v3/api-docs/**",
            "/swagger-ui/**",
            "/swagger-ui.html",
            "/error"
    );

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;

    public SecurityConfig(ConsoleProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   JwtAuthenticationFilter jwtFilter,
                                                   ObjectProvider<AuditService> auditServiceProvider) throws Exception {
        RequestBodySizeLimitFilter bodySizeLimitFilter =
                new RequestBodySizeLimitFilter(objectMapper, properties.getRequest().getMaxBodyBytes());
        ApiKeyScopeEnforcementFilter apiKeyScopeFilter =
                new ApiKeyScopeEnforcementFilter(auditServiceProvider.getIfAvailable(), objectMapper);
        CookieCsrfFilter cookieCsrfFilter = new CookieCsrfFilter(objectMapper);
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll();
                    for (PublicEndpoint ep : PUBLIC_ENDPOINTS) {
                        auth.requestMatchers(ep.method(), ep.path()).permitAll();
                    }
                    auth.requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                            .requestMatchers("/actuator/info", "/actuator/metrics/**", "/actuator/prometheus")
                            .hasAnyAuthority("ROLE_ADMIN", "SCOPE_metrics:read")
                            // OpenAPI 契约与文档页（TD-088）：只读、无敏感数据；prod 下通过 springdoc.*.enabled=false 关闭
                            .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html")
                            .permitAll()
                            .requestMatchers("/error").permitAll()
                            .anyRequest().authenticated();
                })
                .exceptionHandling(handler -> handler
                        .authenticationEntryPoint((request, response, ex) ->
                                writeJson(response, HttpServletResponse.SC_UNAUTHORIZED,
                                        ApiResponse.error(40100, "未登录或登录已过期")))
                        .accessDeniedHandler((request, response, ex) ->
                                writeJson(response, HttpServletResponse.SC_FORBIDDEN,
                                        ApiResponse.error(40300, "权限不足"))))
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(bodySizeLimitFilter, JwtAuthenticationFilter.class)
                .addFilterAfter(apiKeyScopeFilter, JwtAuthenticationFilter.class)
                .addFilterAfter(cookieCsrfFilter, ApiKeyScopeEnforcementFilter.class);
        return http.build();
    }

    private void writeJson(HttpServletResponse response, int status, ApiResponse<?> body) {
        try {
            response.setStatus(status);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(objectMapper.writeValueAsString(body));
        } catch (Exception ignored) {
            // 响应已提交或连接中断时忽略
        }
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(properties.getCors().getAllowedOrigins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(List.of("Authorization", "X-Request-Id"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
