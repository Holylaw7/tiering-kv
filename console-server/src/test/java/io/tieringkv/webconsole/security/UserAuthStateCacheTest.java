package io.tieringkv.webconsole.security;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import io.tieringkv.webconsole.repository.AlertEventRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.service.RespGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Wave 4 S5 / ADR-0374：JWT 用户状态短期缓存与过滤器全分支单测。 */
class UserAuthStateCacheTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void hundredRequestsWithinTtlHitLoaderOnlyOnceAndExpireAfterTtl() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        UserAuthStateCache cache = new UserAuthStateCache(5_000L, 64, clock::get);
        AtomicInteger loads = new AtomicInteger();
        var state = new UserAuthStateCache.AuthState(1L, "admin", Role.ADMIN, 1, 3L);

        for (int i = 0; i < 100; i++) {
            Optional<UserAuthStateCache.AuthState> loaded = cache.getOrLoad(1L, 3L, id -> {
                loads.incrementAndGet();
                return Optional.of(state);
            });
            assertThat(loaded).contains(state);
        }
        assertThat(loads.get()).isEqualTo(1);
        assertThat(cache.size()).isEqualTo(1);

        // 推进单调时钟超过 5s TTL 后触发重新回源
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(5_001L));
        cache.getOrLoad(1L, 3L, id -> {
            loads.incrementAndGet();
            return Optional.of(state);
        });
        assertThat(loads.get()).isEqualTo(2);
    }

    @Test
    void higherCandidateTokenVersionTriggersStaleRefreshWhileOlderVersionHitsCache() {
        AtomicLong clock = new AtomicLong(10_000L);
        UserAuthStateCache cache = new UserAuthStateCache(5_000L, 64, clock::get);
        AtomicInteger loads = new AtomicInteger();
        var v1 = new UserAuthStateCache.AuthState(7L, "ops", Role.OPS, 1, 1L);
        var v2 = new UserAuthStateCache.AuthState(7L, "ops", Role.OPS, 1, 2L);

        // 首次加载 v1
        assertThat(cache.getOrLoad(7L, 1L, id -> {
            loads.incrementAndGet();
            return Optional.of(v1);
        })).contains(v1);
        assertThat(loads.get()).isEqualTo(1);

        // 旧版本号令牌（ver=0）直接命中缓存返回 v1，不穿透回库
        assertThat(cache.getOrLoad(7L, 0L, id -> {
            loads.incrementAndGet();
            return Optional.of(v2);
        })).contains(v1);
        assertThat(loads.get()).isEqualTo(1);

        // 跨副本重登产生更高版本号令牌（ver=2）触发穿透刷新
        assertThat(cache.getOrLoad(7L, 2L, id -> {
            loads.incrementAndGet();
            return Optional.of(v2);
        })).contains(v2);
        assertThat(loads.get()).isEqualTo(2);

        // 刷新后后续 ver=2 请求命中新缓存
        assertThat(cache.getOrLoad(7L, 2L, id -> {
            loads.incrementAndGet();
            return Optional.of(v1);
        })).contains(v2);
        assertThat(loads.get()).isEqualTo(2);
    }

    @Test
    void bypassModeWhenTtlNonPositiveAlwaysQueriesLoader() {
        AtomicLong clock = new AtomicLong(0L);
        UserAuthStateCache cache = new UserAuthStateCache(0L, 64, clock::get);
        assertThat(cache.isEnabled()).isFalse();

        AtomicInteger loads = new AtomicInteger();
        var state = new UserAuthStateCache.AuthState(2L, "viewer", Role.VIEWER, 1, 0L);
        for (int i = 0; i < 5; i++) {
            assertThat(cache.getOrLoad(2L, 0L, id -> {
                loads.incrementAndGet();
                return Optional.of(state);
            })).contains(state);
        }
        assertThat(loads.get()).isEqualTo(5);
        assertThat(cache.size()).isZero();
        assertThat(cache.getOrLoad(null, 0L, id -> Optional.of(state))).isEmpty();
    }

    @Test
    void boundedCapacityEvictsExpiredFirstThenEarliestExpiringEntries() {
        AtomicLong clock = new AtomicLong(1_000L);
        UserAuthStateCache cache = new UserAuthStateCache(1_000L, 4, clock::get);

        // 写入 4 条不同到期时间的记录
        for (long id = 1; id <= 4; id++) {
            long userId = id;
            cache.getOrLoad(userId, 0L, k -> Optional.of(
                    new UserAuthStateCache.AuthState(userId, "u" + userId, Role.VIEWER, 1, 0L)));
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100L));
        }
        assertThat(cache.size()).isEqualTo(4);

        // 所有条目未过期时写入第 5 条，淘汰最早到期的 userId=1，容量仍 <= 4
        cache.getOrLoad(5L, 0L, k -> Optional.of(
                new UserAuthStateCache.AuthState(5L, "u5", Role.VIEWER, 1, 0L)));
        assertThat(cache.size()).isLessThanOrEqualTo(4);
        AtomicInteger reload1 = new AtomicInteger();
        cache.getOrLoad(1L, 0L, k -> {
            reload1.incrementAndGet();
            return Optional.of(new UserAuthStateCache.AuthState(1L, "u1", Role.VIEWER, 1, 0L));
        });
        assertThat(reload1.get()).isEqualTo(1);

        // 推进时钟使已有条目过期，再写入新条目优先清理过期项
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(2_000L));
        cache.getOrLoad(99L, 0L, k -> Optional.empty());
        assertThat(cache.size()).isEqualTo(1);

        // 负缓存（absent）同样命中缓存不重复回源
        AtomicInteger absentLoads = new AtomicInteger();
        assertThat(cache.getOrLoad(99L, 0L, k -> {
            absentLoads.incrementAndGet();
            return Optional.empty();
        })).isEmpty();
        assertThat(absentLoads.get()).isZero();

        cache.clear();
        assertThat(cache.size()).isZero();
    }

    @Test
    void evictAfterCommitDefersUntilCommitAndSkipsOnRollback() {
        AtomicLong clock = new AtomicLong(0L);
        UserAuthStateCache cache = new UserAuthStateCache(5_000L, 16, clock::get);
        var state = new UserAuthStateCache.AuthState(10L, "alice", Role.OPS, 1, 1L);

        cache.getOrLoad(10L, 1L, k -> Optional.of(state));
        assertThat(cache.size()).isEqualTo(1);

        // 活跃事务内：提交前不驱逐，提交后才驱逐
        TransactionSynchronizationManager.initSynchronization();
        cache.evictAfterCommit(10L);
        assertThat(cache.size()).isEqualTo(1);

        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        TransactionSynchronizationManager.clearSynchronization();
        assertThat(cache.size()).isZero();

        // 无活跃事务时立即驱逐；null 参数安全忽略
        cache.getOrLoad(10L, 1L, k -> Optional.of(state));
        cache.evictAfterCommit(null);
        cache.evict(null);
        assertThat(cache.size()).isEqualTo(1);
        cache.evictAfterCommit(10L);
        assertThat(cache.size()).isZero();
    }

    @Test
    void recordsMicrometerCountersAndSizeGauge() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ConsoleMetricsBinder binder = new ConsoleMetricsBinder(
                registry, mock(RespGateway.class), mock(AlertEventRepository.class));
        ConsoleProperties props = new ConsoleProperties();
        props.getSecurity().getJwtCache().setTtlMs(5_000L);
        props.getSecurity().getJwtCache().setMaxSize(128);

        UserAuthStateCache cache = new UserAuthStateCache(props);
        cache.setMetricsBinder(binder);

        var v1 = new UserAuthStateCache.AuthState(42L, "ops", Role.OPS, 1, 1L);
        var v2 = new UserAuthStateCache.AuthState(42L, "ops", Role.OPS, 1, 2L);
        cache.getOrLoad(42L, 1L, k -> Optional.of(v1)); // miss
        cache.getOrLoad(42L, 1L, k -> Optional.of(v1)); // hit
        cache.getOrLoad(42L, 2L, k -> Optional.of(v2)); // stale_refresh
        cache.evict(42L); // evict

        assertThat(registry.get("tieringkv_console_jwt_cache_requests_total").tag("result", "miss").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("tieringkv_console_jwt_cache_requests_total").tag("result", "hit").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("tieringkv_console_jwt_cache_requests_total").tag("result", "stale_refresh").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("tieringkv_console_jwt_cache_requests_total").tag("result", "evict").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("tieringkv_console_jwt_cache_size").gauge().value()).isEqualTo(0.0);

        // null properties 安全回退默认值
        UserAuthStateCache fallbackCache = new UserAuthStateCache((ConsoleProperties) null);
        assertThat(fallbackCache.isEnabled()).isTrue();
    }

    @Test
    void jwtFilterUsesCacheForRepeatedRequestsAndRefreshesOnEvictOrNewerVersion() throws Exception {
        ConsoleProperties props = new ConsoleProperties();
        props.getJwt().setSecret("0123456789012345678901234567890123456789");
        JwtService jwtService = new JwtService(props);

        User user = new User();
        user.setId(5L);
        user.setUsername("sre");
        user.setRole(Role.ADMIN);
        user.setStatus(1);
        user.setTokenVersion(1L);

        UserRepository repo = mock(UserRepository.class);
        when(repo.findById(5L)).thenReturn(Optional.of(user));

        AtomicLong clock = new AtomicLong(1_000L);
        UserAuthStateCache cache = new UserAuthStateCache(5_000L, 64, clock::get);
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtService, repo, cache);

        String tokenV1 = jwtService.issue(user);

        // 连续 10 次认证请求只触发 1 次 DB findById
        for (int i = 0; i < 10; i++) {
            SecurityContextHolder.clearContext();
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/instances");
            req.addHeader("Authorization", "Bearer " + tokenV1);
            filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
            UserPrincipal principal = (UserPrincipal) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            assertThat(principal.username()).isEqualTo("sre");
        }
        verify(repo, times(1)).findById(5L);

        // 模拟跨副本改密后 tokenVersion 递增至 2 并签发新 token
        user.setTokenVersion(2L);
        String tokenV2 = jwtService.issue(user);

        // 新 tokenV2（ver=2 > cached ver=1）立即穿透刷新并通过认证
        SecurityContextHolder.clearContext();
        MockHttpServletRequest reqV2 = new MockHttpServletRequest("GET", "/api/v1/instances");
        reqV2.addHeader("Authorization", "Bearer " + tokenV2);
        filter.doFilter(reqV2, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        verify(repo, times(2)).findById(5L);

        // 随后旧 tokenV1 命中新缓存（ver=2）直接拒绝且不额外查库
        SecurityContextHolder.clearContext();
        MockHttpServletRequest reqV1Stale = new MockHttpServletRequest("GET", "/api/v1/instances");
        reqV1Stale.addHeader("Authorization", "Bearer " + tokenV1);
        filter.doFilter(reqV1Stale, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(repo, times(2)).findById(5L);

        // 禁用账号并主动驱逐后立即拒绝认证
        user.setStatus(0);
        cache.evict(5L);
        SecurityContextHolder.clearContext();
        MockHttpServletRequest reqDisabled = new MockHttpServletRequest("GET", "/api/v1/instances");
        reqDisabled.addHeader("Authorization", "Bearer " + tokenV2);
        filter.doFilter(reqDisabled, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(repo, times(3)).findById(5L);
    }
}
