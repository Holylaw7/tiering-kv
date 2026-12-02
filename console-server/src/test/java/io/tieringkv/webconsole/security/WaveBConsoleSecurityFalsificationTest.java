package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.config.ProductionConfigGuard;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.repository.TerminalHistoryRepository;
import io.tieringkv.webconsole.resp.RespReply;
import io.tieringkv.webconsole.service.AuditService;
import io.tieringkv.webconsole.service.InstanceService;
import io.tieringkv.webconsole.service.RespGateway;
import io.tieringkv.webconsole.service.TerminalService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v6.5.1 Fix Wave B 控制面安全与并发证伪测试：
 * <ul>
 *   <li>P0-17：SSRF 封堵 AWS IPv6 IMDS（{@code fd00:ec2::254}）、RFC 2765（{@code ::ffff:0:0:0/96}）与 Link-Local；
 *       {@link ProductionConfigGuard} 生产环境硬拦截 {@code allow-insecure-http} 与 {@code allow-loopback}；</li>
 *   <li>P1-13：{@link TerminalService} 硬拦截全部 12 条连接级有状态命令，防止污染共享 {@code RespClientPool}；</li>
 *   <li>P1-16：{@link UserAuthStateCache} 单用户失效版本号杜绝并发 {@code loadAndStore} 在 {@code evictAfterCommit} 后回填已吊销旧状态。</li>
 * </ul>
 */
class WaveBConsoleSecurityFalsificationTest {

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void p0_17_ssrfGuardsBlockAwsIpv6ImdsAndIpv4TranslatedAndProductionGuardRejectsK8sDevFlags() throws Exception {
        // 1. K8sEndpointGuard：正常放行 VPC IPv4 与普通 IPv6 ULA，硬拦截 fd00:ec2::254 与 ::ffff:0:169.254.169.254
        OutboundUrlGuard.HostResolver resolver = host -> switch (host) {
            case "vpc-k8s.internal" -> new InetAddress[]{InetAddress.getByName("10.20.0.10")};
            case "ula-k8s.internal" -> new InetAddress[]{InetAddress.getByName("fd12:3456:789a::1")};
            case "aws-imds-v6.internal" -> new InetAddress[]{InetAddress.getByName("fd00:ec2::254")};
            case "translated-imds.internal" -> new InetAddress[]{InetAddress.getByName("::ffff:0:169.254.169.254")};
            case "mapped-imds.internal" -> new InetAddress[]{InetAddress.getByName("::ffff:169.254.169.254")};
            case "linklocal-v6.internal" -> new InetAddress[]{InetAddress.getByName("fe80::1")};
            default -> new InetAddress[]{InetAddress.getByName(host)};
        };
        K8sEndpointGuard k8sGuard = new K8sEndpointGuard(false, false, List.of(), resolver);

        assertThat(k8sGuard.validateForRegistration("https://vpc-k8s.internal:6443"))
                .isEqualTo("https://vpc-k8s.internal:6443");
        assertThat(k8sGuard.validateForRegistration("https://ula-k8s.internal:6443"))
                .isEqualTo("https://ula-k8s.internal:6443");

        for (String blockedUrl : List.of(
                "https://[fd00:ec2::254]:6443",
                "https://aws-imds-v6.internal:6443",
                "https://[::ffff:0:169.254.169.254]:6443",
                "https://translated-imds.internal:6443",
                "https://mapped-imds.internal:6443",
                "https://linklocal-v6.internal:6443")) {
            assertThatThrownBy(() -> k8sGuard.verifyForRequest(blockedUrl))
                    .as("K8sEndpointGuard must reject %s", blockedUrl)
                    .isInstanceOf(BusinessException.class);
        }

        // 2. OutboundUrlGuard：即使主机名在白名单中，解析到 fd00:ec2::254 / fe80::1 / ::ffff:0:169.254.169.254 仍硬拦截
        OutboundUrlGuard webhookGuard = new OutboundUrlGuard(
                true,
                List.of("aws-imds-v6.internal", "translated-imds.internal", "linklocal-v6.internal"),
                resolver);
        for (String blockedUrl : List.of(
                "https://aws-imds-v6.internal/hook",
                "https://translated-imds.internal/hook",
                "https://linklocal-v6.internal/hook")) {
            assertThatThrownBy(() -> webhookGuard.resolveForDelivery(blockedUrl))
                    .as("OutboundUrlGuard must reject metadata target %s even when host is whitelisted", blockedUrl)
                    .isInstanceOf(BusinessException.class);
        }

        // 3. ProductionConfigGuard：prod 下开启 allow-insecure-http 或 allow-loopback 直接 FATAL 阻断启动
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.password", "S3cure-db-pass")
                .withProperty("spring.datasource.username", "console_app")
                .withProperty("spring.datasource.url", "jdbc:mysql://db.internal:3306/tiering_console");

        ConsoleProperties insecureHttpProps = validProdProps();
        insecureHttpProps.getKubernetes().setAllowInsecureHttp(true);
        ProductionConfigGuard g1 = new ProductionConfigGuard(insecureHttpProps, env);
        assertThat(g1.check()).anyMatch(f ->
                "FATAL".equals(f.level()) && "console.kubernetes.allow-insecure-http".equals(f.key()));
        assertThatThrownBy(g1::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("console.kubernetes.allow-insecure-http");

        ConsoleProperties loopbackProps = validProdProps();
        loopbackProps.getKubernetes().setAllowLoopback(true);
        ProductionConfigGuard g2 = new ProductionConfigGuard(loopbackProps, env);
        assertThat(g2.check()).anyMatch(f ->
                "FATAL".equals(f.level()) && "console.kubernetes.allow-loopback".equals(f.key()));
        assertThatThrownBy(g2::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("console.kubernetes.allow-loopback");
    }

    @Test
    void p1_13_terminalServiceHardBlocksAllConnectionStatefulCommandsEvenWhenCustomListIsEmpty() throws Exception {
        InstanceService instances = mock(InstanceService.class);
        RespGateway gateway = mock(RespGateway.class);
        TerminalHistoryRepository repo = mock(TerminalHistoryRepository.class);
        AuditService audit = mock(AuditService.class);

        DbInstance inst = new DbInstance();
        inst.setId(1L);
        inst.setName("prod-1");
        when(instances.require(1L)).thenReturn(inst);
        when(gateway.execute(eq(inst), any(String[].class))).thenReturn(new RespReply.Simple("PONG"));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // 即使运维把配置项清空，连接级有状态命令依然硬拦截
        ConsoleProperties props = new ConsoleProperties();
        props.getTerminal().setBlockedCommands(List.of());
        TerminalService service = new TerminalService(instances, gateway, repo, props, audit);

        List<String> statefulCommands = List.of(
                "MULTI", "exec", "DiScArD", "WATCH key1", "UNWATCH",
                "AUTH super-secret", "HELLO 3 AUTH admin pass",
                "SUBSCRIBE news", "PSUBSCRIBE news.*", "SSUBSCRIBE shard",
                "SELECT 2", "CLIENT LIST");
        for (String cmd : statefulCommands) {
            assertThatThrownBy(() -> service.execute(1L, cmd))
                    .as("stateful command '%s' must be blocked", cmd)
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("连接级有状态命令");
        }
        verify(gateway, never()).execute(eq(inst), any(String[].class));

        // 普通无状态命令仍正常放行
        var res = service.execute(1L, "PING");
        assertThat(res.error()).isFalse();
        assertThat(res.payload()).isEqualTo("PONG");
        verify(audit, org.mockito.Mockito.times(statefulCommands.size()))
                .record(eq("TERMINAL_BLOCKED"), anyString(), anyString(), eq(false));
    }

    @Test
    void p1_16_userAuthStateCacheGenerationPreventsStaleWriteAfterConcurrentEvictAfterCommit() throws Exception {
        AtomicLong clock = new AtomicLong(10_000L);
        UserAuthStateCache cache = new UserAuthStateCache(5_000L, 64, clock::get);

        Long userId = 42L;
        var staleActive = new UserAuthStateCache.AuthState(userId, "alice", Role.ADMIN, 1, 1L);
        var freshRevoked = new UserAuthStateCache.AuthState(userId, "alice", Role.ADMIN, 0, 2L);

        CountDownLatch enteredLoader = new CountDownLatch(1);
        CountDownLatch allowLoaderReturn = new CountDownLatch(1);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            // 线程 A：缓存未命中，进入 DB 查询并读出吊销前旧状态，在落盘前暂停
            Future<Optional<UserAuthStateCache.AuthState>> inflight = exec.submit(() ->
                    cache.getOrLoad(userId, 1L, id -> {
                        enteredLoader.countDown();
                        try {
                            allowLoaderReturn.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return Optional.of(staleActive);
                    }));
            assertThat(enteredLoader.await(2, TimeUnit.SECONDS)).isTrue();

            // 线程 B：事务提交吊销该账号，触发 evictAfterCommit -> afterCommit() -> evict(userId) 递增版本号
            TransactionSynchronizationManager.initSynchronization();
            cache.evictAfterCommit(userId);
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            TransactionSynchronizationManager.clearSynchronization();

            // 放行线程 A 完成 loadAndStore：版本号已推进，旧状态绝不得写入缓存
            allowLoaderReturn.countDown();
            assertThat(inflight.get(2, TimeUnit.SECONDS)).contains(staleActive);
            assertThat(cache.size()).isZero();

            // 下一次认证请求必须回源 DB，立刻看到最新已吊销状态（status=0, tokenVersion=2）
            AtomicInteger freshLoads = new AtomicInteger();
            Optional<UserAuthStateCache.AuthState> next = cache.getOrLoad(userId, 1L, id -> {
                freshLoads.incrementAndGet();
                return Optional.of(freshRevoked);
            });
            assertThat(freshLoads.get()).isEqualTo(1);
            assertThat(next).contains(freshRevoked);

            // 同样验证并发 clear() 期间的 in-flight loadAndStore 不会写回陈旧条目
            CountDownLatch entered2 = new CountDownLatch(1);
            CountDownLatch release2 = new CountDownLatch(1);
            Long user2 = 99L;
            Future<Optional<UserAuthStateCache.AuthState>> inflight2 = exec.submit(() ->
                    cache.getOrLoad(user2, 1L, id -> {
                        entered2.countDown();
                        try {
                            release2.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return Optional.of(new UserAuthStateCache.AuthState(user2, "bob", Role.OPS, 1, 1L));
                    }));
            assertThat(entered2.await(2, TimeUnit.SECONDS)).isTrue();
            cache.clear();
            release2.countDown();
            inflight2.get(2, TimeUnit.SECONDS);
            assertThat(cache.size()).isZero();
        } finally {
            exec.shutdownNow();
        }
    }

    private static ConsoleProperties validProdProps() {
        ConsoleProperties props = new ConsoleProperties();
        props.getJwt().setSecret("Zk8Qv2LmN7pR4tXyA9bC3dE6fG1hJ5kM0nP8sU2w");
        props.getBootstrap().setAdminPassword("AdminPass!2345");
        return props;
    }
}
