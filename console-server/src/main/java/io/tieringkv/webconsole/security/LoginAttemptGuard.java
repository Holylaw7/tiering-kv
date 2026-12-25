package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.config.ConsoleProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录失败双维度限流（O3-A）：
 * <ul>
 *   <li>账号维度：5 分钟内连续失败 5 次锁定；</li>
 *   <li>来源 IP 维度：5 分钟内累计失败默认 20 次锁定，防止轮换用户名撞库。</li>
 * </ul>
 *
 * <p>计数存储通过 {@link LoginAttemptStore} 抽象，默认使用有界内存实现。
 */
@Component
public class LoginAttemptGuard {

    private static final int MAX_USER_FAILURES = 5;
    private static final int DEFAULT_IP_MAX_FAILURES = 20;
    private static final Duration WINDOW = Duration.ofMinutes(5);
    /** v7.3.3 M4-P2-05：OIDC 公开入口每 IP 每分钟独立上限（60 req/min = 30 次完整 authorize+callback），兼顾企业 NAT 正常登录与防洪。 */
    private static final int OIDC_MAX_REQUESTS_PER_IP = 60;
    private static final Duration OIDC_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_TRACKED_BUCKETS = 10_000;

    private final LoginAttemptStore store;
    private final int ipMaxFailures;

    public LoginAttemptGuard() {
        this(new InMemoryLoginAttemptStore(MAX_TRACKED_BUCKETS), DEFAULT_IP_MAX_FAILURES);
    }

    public LoginAttemptGuard(ConsoleProperties properties) {
        this(new InMemoryLoginAttemptStore(MAX_TRACKED_BUCKETS),
                properties != null && properties.getSecurity() != null
                        ? Math.max(5, properties.getSecurity().getIpMaxFailures())
                        : DEFAULT_IP_MAX_FAILURES);
    }

    @Autowired
    public LoginAttemptGuard(ConsoleProperties properties, ObjectProvider<LoginAttemptStore> storeProvider) {
        this(resolveStore(storeProvider),
                properties != null && properties.getSecurity() != null
                        ? Math.max(5, properties.getSecurity().getIpMaxFailures())
                        : DEFAULT_IP_MAX_FAILURES);
    }

    private static LoginAttemptStore resolveStore(ObjectProvider<LoginAttemptStore> provider) {
        LoginAttemptStore provided = provider == null ? null : provider.getIfAvailable();
        return provided != null ? provided : new InMemoryLoginAttemptStore(MAX_TRACKED_BUCKETS);
    }

    public LoginAttemptGuard(LoginAttemptStore store, int ipMaxFailures) {
        this.store = store;
        this.ipMaxFailures = Math.max(5, ipMaxFailures);
    }

    public boolean blocked(String username) {
        return blocked(username, null);
    }

    public boolean blocked(String username, String clientIp) {
        return store.isBlocked(userKey(username, clientIp), MAX_USER_FAILURES, WINDOW);
    }

    public void recordFailure(String username) {
        recordFailure(username, null);
    }

    public void recordFailure(String username, String clientIp) {
        store.recordFailure(userKey(username, clientIp), WINDOW);
    }

    /** v7.3.3 M4-P2-02/04：按「用户名 + 来源 IP」组合桶原子预占尝试配额，既消并发放大又防定向跨 IP 锁号。 */
    public boolean tryAcquireUserAttempt(String username, String clientIp) {
        return store.tryAcquireAttempt(userKey(username, clientIp), MAX_USER_FAILURES, WINDOW);
    }

    public void recordSuccess(String username) {
        recordSuccess(username, null);
    }

    public void recordSuccess(String username, String clientIp) {
        store.clear(userKey(username, clientIp));
    }

    /** 剩余账号锁定时间（秒），用于提示。 */
    public long remainingSeconds(String username) {
        return remainingSeconds(username, null);
    }

    public long remainingSeconds(String username, String clientIp) {
        return store.remainingSeconds(userKey(username, clientIp), MAX_USER_FAILURES, WINDOW);
    }

    /** O3-A：来源 IP 是否已触发防撞库限流。 */
    public boolean blockedIp(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return false;
        }
        return store.isBlocked(ipKey(clientIp), ipMaxFailures, WINDOW);
    }

    /** O3-A：记录来源 IP 登录失败。 */
    public void recordIpFailure(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return;
        }
        store.recordFailure(ipKey(clientIp), WINDOW);
    }

    /** v7.3.3 M4-P2-02：来源 IP 维度原子预占配额。 */
    public boolean tryAcquireIpAttempt(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return true;
        }
        return store.tryAcquireAttempt(ipKey(clientIp), ipMaxFailures, WINDOW);
    }

    /** 合法登录成功或被账号桶拦截时归还本次预占的 IP 槽位，避免同 NAT IP 合法用户被误限流。 */
    public void releaseIpAttempt(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return;
        }
        store.releaseAttempt(ipKey(clientIp));
    }

    /** O3-A：来源 IP 剩余锁定时间（秒）。 */
    public long remainingIpSeconds(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return 0;
        }
        return store.remainingSeconds(ipKey(clientIp), ipMaxFailures, WINDOW);
    }

    /** v7.3.3 M4-P2-05：OIDC 公开端点（/authorize 与 /callback）按来源 IP 独立限流，防止 DB 写与外呼放大。 */
    public boolean tryAcquireOidcAttempt(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return true;
        }
        return store.tryAcquireAttempt(oidcKey(clientIp), OIDC_MAX_REQUESTS_PER_IP, OIDC_WINDOW);
    }

    public long remainingOidcSeconds(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return 0;
        }
        return store.remainingSeconds(oidcKey(clientIp), OIDC_MAX_REQUESTS_PER_IP, OIDC_WINDOW);
    }

    private String userKey(String username, String clientIp) {
        String normUser = username == null ? "" : username.trim().toLowerCase();
        if (clientIp == null || clientIp.isBlank()) {
            return "u:" + normUser;
        }
        return "u:" + normUser + "|ip:" + clientIp.trim().toLowerCase();
    }

    private String ipKey(String clientIp) {
        return "ip:" + clientIp.trim().toLowerCase();
    }

    private String oidcKey(String clientIp) {
        return "oidc:" + clientIp.trim().toLowerCase();
    }

    /** 默认单机有界内存存储实现。 */
    static final class InMemoryLoginAttemptStore implements LoginAttemptStore {

        private final int maxBuckets;
        private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();

        InMemoryLoginAttemptStore(int maxBuckets) {
            this.maxBuckets = maxBuckets;
        }

        @Override
        public boolean isBlocked(String bucketKey, int maxFailures, Duration window) {
            Deque<Instant> attempts = failures.get(bucketKey);
            if (attempts == null) {
                return false;
            }
            synchronized (attempts) {
                prune(attempts, window);
                return attempts.size() >= maxFailures;
            }
        }

        @Override
        public void recordFailure(String bucketKey, Duration window) {
            ensureCapacity(bucketKey, window);
            failures.compute(bucketKey, (k, existing) -> {
                Deque<Instant> attempts = existing == null ? new ArrayDeque<>() : existing;
                prune(attempts, window);
                attempts.addLast(Instant.now());
                return attempts;
            });
        }

        @Override
        public boolean tryAcquireAttempt(String bucketKey, int maxFailures, Duration window) {
            if (maxFailures <= 0) {
                return false;
            }
            ensureCapacity(bucketKey, window);
            boolean[] acquired = new boolean[1];
            failures.compute(bucketKey, (k, existing) -> {
                Deque<Instant> attempts = existing == null ? new ArrayDeque<>() : existing;
                prune(attempts, window);
                if (attempts.size() >= maxFailures) {
                    return attempts;
                }
                attempts.addLast(Instant.now());
                acquired[0] = true;
                return attempts;
            });
            return acquired[0];
        }

        @Override
        public void releaseAttempt(String bucketKey) {
            failures.computeIfPresent(bucketKey, (k, attempts) -> {
                if (!attempts.isEmpty()) {
                    attempts.pollLast();
                }
                return attempts.isEmpty() ? null : attempts;
            });
        }

        private void ensureCapacity(String bucketKey, Duration window) {
            if (failures.size() >= maxBuckets && !failures.containsKey(bucketKey)) {
                pruneMap(window);
                if (failures.size() >= maxBuckets) {
                    Iterator<String> it = failures.keySet().iterator();
                    while (failures.size() >= maxBuckets && it.hasNext()) {
                        it.next();
                        it.remove();
                    }
                }
            }
        }

        @Override
        public void clear(String bucketKey) {
            failures.remove(bucketKey);
        }

        @Override
        public long remainingSeconds(String bucketKey, int maxFailures, Duration window) {
            Deque<Instant> attempts = failures.get(bucketKey);
            if (attempts == null || attempts.isEmpty()) {
                return 0;
            }
            synchronized (attempts) {
                prune(attempts, window);
                if (attempts.size() < maxFailures) {
                    return 0;
                }
                Instant first = attempts.peekFirst();
                long left = window.getSeconds() - Duration.between(first, Instant.now()).getSeconds();
                return Math.max(1, left);
            }
        }

        private void pruneMap(Duration window) {
            failures.entrySet().removeIf(entry -> {
                Deque<Instant> deque = entry.getValue();
                synchronized (deque) {
                    prune(deque, window);
                    return deque.isEmpty();
                }
            });
        }

        private void prune(Deque<Instant> attempts, Duration window) {
            Instant threshold = Instant.now().minus(window);
            while (!attempts.isEmpty() && attempts.peekFirst().isBefore(threshold)) {
                attempts.pollFirst();
            }
        }
    }
}
