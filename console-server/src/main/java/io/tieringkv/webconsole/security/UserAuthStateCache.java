package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.observability.ConsoleMetricsBinder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * JWT 认证用户活跃状态短期缓存（Wave 4 S5 / ADR-0374）：
 * <ul>
 *   <li>零外部依赖，基于有界 {@link ConcurrentHashMap} 与单调时钟 {@link System#nanoTime()}；</li>
 *   <li>本副本写操作在事务提交后主动驱逐，保持单副本即时 401 吊销语义；</li>
 *   <li>遇到更高 {@code tokenVersion} 的合法签名令牌时自动穿透查库并刷新，避免多副本 HA 刚重登误踢；</li>
 *   <li>配置 {@code console.security.jwt-cache.ttl-ms <= 0} 时自动旁路直查数据库。</li>
 * </ul>
 */
@Component
public class UserAuthStateCache {

    /** 不可变用户鉴权快照，避免缓存 JPA 托管实体。 */
    public record AuthState(Long id, String username, Role role, int status, long tokenVersion) {
        public static AuthState from(User user) {
            return new AuthState(
                    user.getId(),
                    user.getUsername(),
                    user.getRole(),
                    user.getStatus(),
                    user.getTokenVersion());
        }

        public UserPrincipal toPrincipal() {
            return new UserPrincipal(id, username, role, tokenVersion);
        }
    }

    private record CacheEntry(AuthState state, long expireAtNanos) {
    }

    private final long ttlNanos;
    private final int maxSize;
    private final LongSupplier nanoTimeSource;
    private final ConcurrentHashMap<Long, CacheEntry> entries = new ConcurrentHashMap<>();
    /** 单用户单调失效版本号（v6.5.1 P1-16）：防止并发 loadAndStore 在 evict/evictAfterCommit 之后写回已吊销旧状态。 */
    private final ConcurrentHashMap<Long, AtomicLong> generations = new ConcurrentHashMap<>();
    private final AtomicLong clearGeneration = new AtomicLong(0L);
    private final Object generationPruneLock = new Object();
    private volatile ConsoleMetricsBinder metricsBinder;

    @Autowired
    public UserAuthStateCache(ConsoleProperties properties) {
        this(resolveTtlMs(properties), resolveMaxSize(properties), System::nanoTime);
    }

    public UserAuthStateCache(long ttlMs, int maxSize, LongSupplier nanoTimeSource) {
        this.ttlNanos = ttlMs <= 0L ? 0L : TimeUnit.MILLISECONDS.toNanos(ttlMs);
        this.maxSize = Math.max(1, maxSize);
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource");
    }

    @Autowired(required = false)
    void setMetricsBinder(ConsoleMetricsBinder metricsBinder) {
        this.metricsBinder = metricsBinder;
        if (metricsBinder != null) {
            metricsBinder.registerJwtCacheSizeGauge(this::size);
        }
    }

    public boolean isEnabled() {
        return ttlNanos > 0L;
    }

    /**
     * 查询或回源加载用户鉴权状态。
     *
     * @param userId                JWT 中的用户 ID
     * @param candidateTokenVersion JWT 声明的令牌版本号（高于缓存版本时自动穿透刷新）
     * @param loader                缓存未命中时的回源加载器
     */
    public Optional<AuthState> getOrLoad(Long userId,
                                         long candidateTokenVersion,
                                         Function<Long, Optional<AuthState>> loader) {
        if (userId == null) {
            return Optional.empty();
        }
        if (!isEnabled()) {
            recordMetric("bypass");
            return loader.apply(userId);
        }
        long now = nanoTimeSource.getAsLong();
        CacheEntry existing = entries.get(userId);
        if (existing != null && !isExpired(existing, now)) {
            AuthState cached = existing.state();
            if (cached != null && candidateTokenVersion > cached.tokenVersion()) {
                recordMetric("stale_refresh");
                return loadAndStore(userId, loader);
            }
            recordMetric("hit");
            return Optional.ofNullable(cached);
        }
        recordMetric("miss");
        return loadAndStore(userId, loader);
    }

    /** 立即驱逐指定用户缓存条目并原子递增该用户失效版本号（v6.5.1 P1-16）。 */
    public void evict(Long userId) {
        if (userId == null) {
            return;
        }
        entries.compute(userId, (k, existing) -> {
            advanceUserGeneration(k);
            return null;
        });
        pruneGenerationsIfNeeded();
        recordMetric("evict");
    }

    /**
     * 在当前 Spring 事务提交后驱逐指定用户缓存；若当前无活跃事务则立即驱逐。
     * 避免事务回滚导致误驱逐，也通过失效版本号杜绝提交前并发读回填旧值。
     */
    public void evictAfterCommit(Long userId) {
        if (userId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(userId);
                }
            });
        } else {
            evict(userId);
        }
    }

    public void clear() {
        clearGeneration.incrementAndGet();
        entries.clear();
        clearGeneration.incrementAndGet();
    }

    public int size() {
        return entries.size();
    }

    private Optional<AuthState> loadAndStore(Long userId, Function<Long, Optional<AuthState>> loader) {
        long clearGenBefore = clearGeneration.get();
        long userGenBefore = currentUserGeneration(userId);
        Optional<AuthState> loaded = loader.apply(userId);
        if (clearGeneration.get() != clearGenBefore || currentUserGeneration(userId) != userGenBefore) {
            return loaded;
        }
        long now = nanoTimeSource.getAsLong();
        if (entries.size() >= maxSize && !entries.containsKey(userId)) {
            evictForCapacity(now);
        }
        AuthState incoming = loaded.orElse(null);
        entries.compute(userId, (k, existing) -> {
            // 与 evict(userId) 共享同一键桶锁：若查询期间版本号已推进，则放弃落盘防止旧状态复活
            if (clearGeneration.get() != clearGenBefore || currentUserGeneration(k) != userGenBefore) {
                return existing;
            }
            if (existing != null && !isExpired(existing, now)
                    && existing.state() != null && incoming != null
                    && existing.state().tokenVersion() > incoming.tokenVersion()) {
                return existing;
            }
            return new CacheEntry(incoming, now + ttlNanos);
        });
        return loaded;
    }

    private long currentUserGeneration(Long userId) {
        AtomicLong counter = generations.get(userId);
        return counter == null ? 0L : counter.get();
    }

    private void advanceUserGeneration(Long userId) {
        generations.computeIfAbsent(userId, ignored -> new AtomicLong(0L)).incrementAndGet();
    }

    private void pruneGenerationsIfNeeded() {
        int limit = Math.max(maxSize * 4, 16_384);
        if (generations.size() <= limit) {
            return;
        }
        synchronized (generationPruneLock) {
            if (generations.size() <= limit) {
                return;
            }
            clearGeneration.incrementAndGet();
            generations.clear();
            clearGeneration.incrementAndGet();
        }
    }

    private void evictForCapacity(long now) {
        entries.entrySet().removeIf(e -> isExpired(e.getValue(), now));
        if (entries.size() < maxSize) {
            return;
        }
        List<Map.Entry<Long, CacheEntry>> snapshot = new ArrayList<>(entries.entrySet());
        snapshot.sort((a, b) -> Long.compare(
                a.getValue().expireAtNanos() - now,
                b.getValue().expireAtNanos() - now));
        int toRemove = Math.max(1, Math.min(snapshot.size(), Math.max(entries.size() - maxSize + 1, maxSize / 8)));
        for (int i = 0; i < toRemove; i++) {
            entries.remove(snapshot.get(i).getKey(), snapshot.get(i).getValue());
        }
    }

    private static boolean isExpired(CacheEntry entry, long now) {
        return (now - entry.expireAtNanos()) >= 0L;
    }

    private void recordMetric(String result) {
        ConsoleMetricsBinder binder = this.metricsBinder;
        if (binder != null) {
            binder.recordJwtCacheRequest(result);
        }
    }

    private static long resolveTtlMs(ConsoleProperties properties) {
        if (properties == null || properties.getSecurity() == null
                || properties.getSecurity().getJwtCache() == null) {
            return 5_000L;
        }
        return properties.getSecurity().getJwtCache().getTtlMs();
    }

    private static int resolveMaxSize(ConsoleProperties properties) {
        if (properties == null || properties.getSecurity() == null
                || properties.getSecurity().getJwtCache() == null) {
            return 4_096;
        }
        return properties.getSecurity().getJwtCache().getMaxSize();
    }
}
