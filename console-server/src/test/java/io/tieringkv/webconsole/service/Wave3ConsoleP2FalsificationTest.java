package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.common.BusinessException;
import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.config.OidcConfigValidator;
import io.tieringkv.webconsole.domain.AlertChannel;
import io.tieringkv.webconsole.domain.AlertEvent;
import io.tieringkv.webconsole.domain.AlertStatus;
import io.tieringkv.webconsole.domain.ApiKey;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import io.tieringkv.webconsole.repository.AlertChannelRepository;
import io.tieringkv.webconsole.repository.ApiKeyRepository;
import io.tieringkv.webconsole.repository.DbInstanceRepository;
import io.tieringkv.webconsole.repository.UserRepository;
import io.tieringkv.webconsole.security.InstanceCredentialCipher;
import io.tieringkv.webconsole.security.K8sEndpointGuard;
import io.tieringkv.webconsole.security.LoginAttemptGuard;
import io.tieringkv.webconsole.security.OutboundUrlGuard;
import io.tieringkv.webconsole.security.UserPrincipal;
import io.tieringkv.webconsole.web.dto.InstanceRequest;
import io.tieringkv.webconsole.web.dto.LoginRequest;
import io.tieringkv.webconsole.web.dto.UserUpdateRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 3 Console P2 comprehensive falsification tests covering:
 * M4-P2-01 (OIDC redirect-uri enforces HTTPS unless allowInsecureHttp=true),
 * M4-P2-02 (atomic rate limit tryAcquire prevents concurrent burst amplification),
 * M4-P2-03 (unified 401 message for disabled/non-existent/wrong-password accounts),
 * M4-P2-04 (per username+IP bucket prevents cross-IP admin lockout DoS),
 * M4-P2-05 (OIDC rate limiting per IP),
 * M4-P2-06 (pessimistic lock prevents concurrent last-admin demotion/disable),
 * M4-P2-07 (revoked API Key SSE disconnects; valid API Key SSE survives owner tokenVersion > 0),
 * M4-P2-08 (CSV export neutralizes formula injection prefixes),
 * M4-P2-10 (PITR.PLAN malicious fields rejected fail-closed before CLI generation),
 * M4-P2-11 (updating instance host clears stored password if not re-entered),
 * M4-P2-14 (online terminal blocks BLPOP and BRPOP),
 * M4-P2-15 (AlertWebhookDispatcher claims dedup only inside worker; rejected task never burns silence key),
 * M4-P2-16 (OutboundUrlGuard & K8sEndpointGuard block Azure WireServer IP).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class Wave3ConsoleP2FalsificationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private UserService userService;

    @Autowired
    private InstanceService instanceService;

    @Autowired
    private DbInstanceRepository instanceRepository;

    @Autowired
    private ApiKeyRepository apiKeyRepository;

    @Test
    void m4_p2_01_oidcRedirectUriRejectsPlainHttpWhenAllowInsecureHttpIsFalse() {
        ConsoleProperties.Oidc oidc = new ConsoleProperties.Oidc();
        oidc.setEnabled(true);
        oidc.setAllowInsecureHttp(false);
        oidc.setIssuerUri("https://idp.example.com");
        oidc.setClientId("cid");
        oidc.setClientSecret("csec");
        oidc.setRedirectUri("http://console.example.com/api/v1/auth/oidc/callback");
        oidc.setAdminGroups(List.of("admins"));

        List<String> errors = OidcConfigValidator.validate(oidc);
        assertThat(errors).anyMatch(e -> e.contains("redirect-uri") && e.contains("https://"));

        oidc.setAllowInsecureHttp(true);
        assertThat(OidcConfigValidator.validate(oidc)).isEmpty();
    }

    @Test
    void m4_p2_02_and_04_atomicRateLimitPreventsConcurrentAmplificationAndCrossIpLockout() throws Exception {
        LoginAttemptGuard guard = new LoginAttemptGuard();
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger acquired = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (guard.tryAcquireUserAttempt("admin", "198.51.100.10")) {
                        acquired.incrementAndGet();
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
            // M4-P2-02: strictly at most 5 concurrent attempts admitted
            assertThat(acquired.get()).isEqualTo(5);
            // M4-P2-04: attacker locking admin from IP A does NOT lock admin from legitimate IP B
            assertThat(guard.blocked("admin", "198.51.100.10")).isTrue();
            assertThat(guard.blocked("admin", "203.0.113.20")).isFalse();
            assertThat(guard.tryAcquireUserAttempt("admin", "203.0.113.20")).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void m4_p2_03_disabledAndNonExistentAccountsReturnIdenticalUnauthorizedMessage() throws Exception {
        String disabledUser = "disabled_enum_" + System.nanoTime();
        User u = new User();
        u.setUsername(disabledUser);
        u.setPassword(passwordEncoder.encode("secret123"));
        u.setRole(Role.VIEWER);
        u.setStatus(0);
        userRepository.save(u);
        try {
            mockMvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + disabledUser + "\",\"password\":\"secret123\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value("用户名或密码错误"));

            mockMvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"no_such_user_xyz\",\"password\":\"secret123\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value("用户名或密码错误"));
        } finally {
            userRepository.deleteById(u.getId());
        }
    }

    @Test
    void m4_p2_05_oidcAttemptGuardLimitsFloodPerIp() {
        LoginAttemptGuard guard = new LoginAttemptGuard();
        String ip = "198.51.100.99";
        for (int i = 0; i < 60; i++) {
            assertThat(guard.tryAcquireOidcAttempt(ip)).isTrue();
        }
        assertThat(guard.tryAcquireOidcAttempt(ip)).isFalse();
        assertThat(guard.tryAcquireOidcAttempt("198.51.100.100")).isTrue();
    }

    @Test
    void m4_p2_06_concurrentLastAdminDemotionPreservesAtLeastOneEnabledAdmin() throws Exception {
        // Ensure exactly two enabled admins exist for this test (keep existing admin + add a temporary second admin)
        List<User> existingAdmins = userRepository.findByRoleAndStatus(Role.ADMIN, 1);
        List<User> extraDisabled = new ArrayList<>();
        User adminA;
        if (existingAdmins.isEmpty()) {
            adminA = new User();
            adminA.setUsername("adm_a_" + System.nanoTime());
            adminA.setPassword(passwordEncoder.encode("AdmA123!"));
            adminA.setRole(Role.ADMIN);
            adminA.setStatus(1);
            adminA = userRepository.save(adminA);
        } else {
            adminA = existingAdmins.get(0);
            for (int i = 1; i < existingAdmins.size(); i++) {
                User other = existingAdmins.get(i);
                other.setStatus(0);
                userRepository.save(other);
                extraDisabled.add(other);
            }
        }
        User adminB = new User();
        adminB.setUsername("adm_b_" + System.nanoTime());
        adminB.setPassword(passwordEncoder.encode("AdmB123!"));
        adminB.setRole(Role.ADMIN);
        adminB.setStatus(1);
        adminB = userRepository.save(adminB);

        Long idA = adminA.getId();
        Long idB = adminB.getId();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        try {
            Runnable demoteA = () -> {
                try {
                    start.await();
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                                    new UserPrincipal(idB, "adminB", Role.ADMIN), null, List.of()));
                    userService.update(idA, new UserUpdateRequest(null, null, Role.VIEWER, null));
                    succeeded.incrementAndGet();
                } catch (Exception ignored) {
                } finally {
                    org.springframework.security.core.context.SecurityContextHolder.clearContext();
                }
            };
            Runnable demoteB = () -> {
                try {
                    start.await();
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                                    new UserPrincipal(idA, "adminA", Role.ADMIN), null, List.of()));
                    userService.update(idB, new UserUpdateRequest(null, null, Role.VIEWER, null));
                    succeeded.incrementAndGet();
                } catch (Exception ignored) {
                } finally {
                    org.springframework.security.core.context.SecurityContextHolder.clearContext();
                }
            };
            Future<?> f1 = pool.submit(demoteA);
            Future<?> f2 = pool.submit(demoteB);
            start.countDown();
            f1.get();
            f2.get();

            // At least one enabled ADMIN MUST survive concurrent demotion!
            assertThat(succeeded.get()).isLessThanOrEqualTo(1);
            assertThat(userRepository.countByRoleAndStatus(Role.ADMIN, 1)).isGreaterThanOrEqualTo(1L);
        } finally {
            pool.shutdownNow();
            // Restore adminA to ADMIN and remove temporary adminB
            User reloadA = userRepository.findById(idA).orElse(null);
            if (reloadA != null) {
                reloadA.setRole(Role.ADMIN);
                reloadA.setStatus(1);
                userRepository.save(reloadA);
            }
            userRepository.deleteById(idB);
            for (User u : extraDisabled) {
                u.setStatus(1);
                userRepository.save(u);
            }
        }
    }

    @Test
    void m4_p2_07_apiKeySseDisconnectsOnRevokeAndIgnoresOwnerTokenVersionSentinel() {
        ConsoleProperties props = new ConsoleProperties();
        DashboardSseHub hub = new DashboardSseHub(props, null, null, null);
        User owner = new User();
        owner.setId(901L);
        owner.setUsername("sse_owner");
        owner.setRole(Role.ADMIN);
        owner.setStatus(1);
        owner.bumpTokenVersion(); // tokenVersion = 1 (non-zero!)

        ApiKey key = new ApiKey();
        key.setId(501L);
        key.setOwnerUserId(901L);
        key.setStatus(ApiKey.STATUS_ACTIVE);
        key.setScopes("metrics:read");

        UserRepository mockUsers = mock(UserRepository.class);
        ApiKeyRepository mockKeys = mock(ApiKeyRepository.class);
        when(mockUsers.findAllById(any())).thenReturn(List.of(owner));
        when(mockKeys.findAllById(any())).thenReturn(List.of(key));
        hub.setUserRepository(mockUsers);
        hub.setApiKeyRepository(mockKeys);

        // Scenario B: API Key SSE has tokenVersion=0 sentinel while owner.tokenVersion=1 -> MUST stay connected!
        hub.subscribe(901L, null, 0L, UserPrincipal.AuthMethod.API_KEY, 501L);
        assertThat(hub.activeConnectionCount()).isEqualTo(1);
        hub.sendHeartbeats();
        assertThat(hub.activeConnectionCount()).isEqualTo(1);

        // Scenario A: API Key revoked -> heartbeat MUST disconnect SSE immediately
        key.setStatus(ApiKey.STATUS_REVOKED);
        hub.sendHeartbeats();
        assertThat(hub.activeConnectionCount()).isZero();

        // Direct disconnectApiKey also disconnects immediately
        key.setStatus(ApiKey.STATUS_ACTIVE);
        hub.subscribe(901L, null, 0L, UserPrincipal.AuthMethod.API_KEY, 501L);
        assertThat(hub.disconnectApiKey(501L, "api_key_revoked")).isEqualTo(1);
        assertThat(hub.activeConnectionCount()).isZero();
    }

    @Test
    void m4_p2_08_auditCsvNeutralizesFormulaInjectionPrefixes() {
        assertThat(AuditService.csvCell("=SUM(1,1)")).isEqualTo("\"'=SUM(1,1)\"");
        assertThat(AuditService.csvCell("+cmd|' /C calc'!A0")).isEqualTo("'+cmd|' /C calc'!A0");
        assertThat(AuditService.csvCell("-2+3")).isEqualTo("'-2+3");
        assertThat(AuditService.csvCell("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(AuditService.csvCell("  =HYPERLINK(\"http://x\")")).isEqualTo("\"'  =HYPERLINK(\"\"http://x\"\")\"");
        assertThat(AuditService.csvCell("\t=1+1")).isEqualTo("'\t=1+1");
        assertThat(AuditService.csvCell("normal_user")).isEqualTo("normal_user");
    }

    @Test
    void m4_p2_09_pitrWindowAndPlansRedactSensitiveDetailsForViewer() throws Exception {
        InstanceService instSvc = mock(InstanceService.class);
        RespGateway gateway = mock(RespGateway.class);
        io.tieringkv.webconsole.repository.PitrRecoveryPlanRepository planRepo =
                mock(io.tieringkv.webconsole.repository.PitrRecoveryPlanRepository.class);
        AuditService auditSvc = mock(AuditService.class);
        DbInstance inst = new DbInstance();
        inst.setId(42L);
        inst.setName("prod-1");
        when(instSvc.require(42L)).thenReturn(inst);
        when(gateway.execute(inst, "PITR.WINDOW")).thenReturn(new io.tieringkv.webconsole.resp.RespReply.Bulk(
                """
                {"supported":true,"archiveEnabled":true,"archiveBackend":"s3",
                 "archiveLocation":"s3://tkv-prod/wal (http://10.0.0.5:9000)",
                 "earliestTimestampMillis":1000,"latestTimestampMillis":2000,"snapshots":[]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        io.tieringkv.webconsole.domain.PitrRecoveryPlan plan = new io.tieringkv.webconsole.domain.PitrRecoveryPlan();
        plan.setId(7L);
        plan.setInstanceId(42L);
        plan.setInstanceName("prod-1");
        plan.setBaseSnapshotId("snap-1");
        plan.setTargetMode("LATEST");
        plan.setTargetDataDir("/var/lib/tiering-kv/pitr-restore");
        plan.setArchiveBackend("s3");
        plan.setArchiveLocation("s3://tkv-prod/wal (http://10.0.0.5:9000)");
        plan.setCliCommand("scripts/pitr-restore.sh --s3-bucket tkv-prod");
        plan.setStatus("APPROVED");
        when(planRepo.findByInstanceIdOrderByCreatedAtDesc(42L)).thenReturn(List.of(plan));

        PitrService pitrSvc = new PitrService(instSvc, gateway, planRepo, auditSvc, new ObjectMapper());
        try {
            // VIEWER sees empty archiveLocation / targetDataDir / cliCommand
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            new UserPrincipal(10L, "viewer1", Role.VIEWER), null, List.of()));
            var viewerWin = pitrSvc.window(42L);
            assertThat(viewerWin.supported()).isTrue();
            assertThat(viewerWin.archiveLocation()).isEmpty();
            var viewerPlans = pitrSvc.listPlans(42L);
            assertThat(viewerPlans).hasSize(1);
            assertThat(viewerPlans.get(0).archiveLocation()).isEmpty();
            assertThat(viewerPlans.get(0).targetDataDir()).isEmpty();
            assertThat(viewerPlans.get(0).cliCommand()).isEmpty();

            // OPS sees full details
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            new UserPrincipal(11L, "ops1", Role.OPS), null, List.of()));
            var opsWin = pitrSvc.window(42L);
            assertThat(opsWin.archiveLocation()).contains("tkv-prod");
            var opsPlans = pitrSvc.listPlans(42L);
            assertThat(opsPlans.get(0).cliCommand()).contains("--s3-bucket tkv-prod");
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void m4_p2_10_pitrCliRejectsShellInjectionFromDataPlaneFields() {
        // Safe values succeed
        String ok = PitrService.buildSanitizedCliCommand(
                "s3", "s3://tkv-prod/wal-pitr/ (http://rustfs:9000)",
                "snap-2026-01", "LATEST", 0L, "/var/lib/tiering-kv/pitr-out");
        assertThat(ok).contains("--s3-bucket tkv-prod").contains("--snapshot-id snap-2026-01");

        // Shell command substitution in snapshotId -> rejected fail-closed
        assertThatThrownBy(() -> PitrService.buildSanitizedCliCommand(
                "s3", "s3://tkv-prod/wal-pitr/ (http://rustfs:9000)",
                "snap$(id)", "LATEST", 0L, "/var/lib/tiering-kv/pitr-out"))
                .isInstanceOf(BusinessException.class);

        // Semicolon / backtick injection in S3 endpoint -> rejected fail-closed
        assertThatThrownBy(() -> PitrService.buildSanitizedCliCommand(
                "s3", "s3://tkv-prod/wal (http://rustfs:9000;curl evil)",
                "snap-1", "LATEST", 0L, "/var/lib/tiering-kv/pitr-out"))
                .isInstanceOf(BusinessException.class);

        // Pipe injection in local archive dir -> rejected fail-closed
        assertThatThrownBy(() -> PitrService.buildSanitizedCliCommand(
                "local", "/tmp/arch|sh",
                "snap-1", "LATEST", 0L, "/var/lib/tiering-kv/pitr-out"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void m4_p2_11_changingInstanceHostClearsStoredPasswordWhenNotReentered() {
        DbInstance inst = new DbInstance();
        inst.setName("inst-host-chg-" + System.nanoTime());
        inst.setHost("10.0.0.10");
        inst.setPort(6379);
        inst.setPassword("enc-secret-value");
        inst.setEnabled(true);
        inst = instanceRepository.save(inst);
        try {
            InstanceRequest changeHostNoPwd = new InstanceRequest(
                    inst.getName(), "10.0.0.99", 6379, "", null, true, false, true, null);
            var updated = instanceService.update(inst.getId(), changeHostNoPwd);
            assertThat(updated.hasPassword()).isFalse();
            assertThat(instanceRepository.findById(inst.getId()).orElseThrow().getPassword()).isNull();
        } finally {
            instanceRepository.deleteById(inst.getId());
        }
    }

    @Test
    void m4_p2_14_terminalBlocksBlpopAndBrpopBeforeTouchingGateway() {
        RespGateway gateway = mock(RespGateway.class);
        InstanceService instSvc = mock(InstanceService.class);
        DbInstance inst = new DbInstance();
        inst.setId(1L);
        inst.setName("term-inst");
        when(instSvc.require(1L)).thenReturn(inst);
        AuditService auditSvc = mock(AuditService.class);
        TerminalService service = new TerminalService(instSvc, gateway, null, new ConsoleProperties(), auditSvc);

        assertThatThrownBy(() -> service.execute(1L, "BLPOP q 5"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("BLPOP");
        assertThatThrownBy(() -> service.execute(1L, "BRPOP q 5"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("BRPOP");
        verifyNoInteractions(gateway);
    }

    @Test
    void m4_p2_15_rejectedWebhookTaskNeverConsumesSilenceDedupKey() {
        AlertChannel ch = new AlertChannel();
        ch.setId(77L);
        ch.setName("ops-hook");
        ch.setUrl("https://hooks.example.com/alert");
        ch.setEnabled(true);
        ch.setSilenceSeconds(300);

        AlertEvent ev = new AlertEvent();
        ev.setId(88L);
        ev.setRuleId(1L);
        ev.setInstanceId(2L);
        ev.setStatus(AlertStatus.FIRING);
        ev.setMessage("high memory");

        AlertChannelRepository repo = mock(AlertChannelRepository.class);
        when(repo.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(ch));
        AlertStateStore store = AlertStateStore.inMemoryOnly(null);

        AlertWebhookDispatcher rejectingDispatcher = new AlertWebhookDispatcher(
                repo, new InstanceCredentialCipher((String) null), new ObjectMapper(),
                task -> { throw new RejectedExecutionException("queue full"); },
                OutboundUrlGuard.permissive(), null, store);

        // Should NOT throw and MUST NOT claim silence key in store
        rejectingDispatcher.dispatchAsync(ev);
        assertThat(store.tryClaimWebhookDelivery(77L, 1L, 2L, 88L, 300, false))
                .as("rejected webhook task must NOT have burned the dedup/silence key")
                .isTrue();
    }

    @Test
    void m4_p2_16_azureWireServerAddressBlockedByBothOutboundAndK8sGuards() throws Exception {
        InetAddress wireServer = InetAddress.getByName("168.63.129.16");
        OutboundUrlGuard webhookGuard = new OutboundUrlGuard(
                true, List.of("wireserver.example.com"), host -> new InetAddress[]{wireServer});
        assertThatThrownBy(() -> webhookGuard.resolveForDelivery("https://wireserver.example.com/hook"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> webhookGuard.resolveForDelivery("http://168.63.129.16/machine"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> webhookGuard.resolveForDelivery("http://[::ffff:168.63.129.16]/machine"))
                .isInstanceOf(BusinessException.class);

        K8sEndpointGuard k8sGuard = new K8sEndpointGuard(
                false, false, List.of("168.63.129.16/32"), host -> new InetAddress[]{wireServer});
        assertThatThrownBy(() -> k8sGuard.validateForRegistration("https://168.63.129.16:6443"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> k8sGuard.validateForRegistration("https://[::ffff:168.63.129.16]:6443"))
                .isInstanceOf(BusinessException.class);
    }
}
