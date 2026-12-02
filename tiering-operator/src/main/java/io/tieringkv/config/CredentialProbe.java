package io.tieringkv.config;

import io.tieringkv.datamesh.S3ObjectStorage;
import io.tieringkv.observability.cost.SpotMarketDataSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 真实凭据探测（ADR-0218）：S3/Spot 端点连通性 + 凭据有效性；
 * 探测失败必须降级并登记，禁止伪报可用。
 */
public final class CredentialProbe {

    /** 探测模式：REAL 强制真实；SIMULATED 强制模拟；AUTO 按配置切换。 */
    public enum Mode {
        REAL,
        SIMULATED,
        AUTO
    }

    /** 探测结果。 */
    public record ProbeResult(String target, Mode mode,
                              boolean reachable,
                              boolean credentialValid,
                              boolean degraded, String detail) {
        public boolean ok() {
            return reachable && credentialValid;
        }
    }

    /** 失败登记。 */
    public record ProbeFailure(String target, String detail,
                               long timestampMillis) {
    }

    /** 端点探针：生产环境为 HTTP 探测，测试注入 fake。 */
    @FunctionalInterface
    public interface EndpointProber {
        boolean reachable(String endpoint, long timeoutMillis);
    }

    /** 认证验证器（ADR-0232）：真实实现由 Runner 注入，测试注入 fake。 */
    @FunctionalInterface
    public interface AuthVerifier {
        boolean valid(String endpoint, String credential);
    }

    /** 权限校验器（ADR-0239）：真实实现由 Runner 注入。 */
    @FunctionalInterface
    public interface PermissionCheck {
        boolean allowed(String endpoint, String credential);
    }

    /** 配额校验器（ADR-0246）：真实实现由 Runner 注入。 */
    @FunctionalInterface
    public interface QuotaCheck {
        boolean withinQuota(String endpoint, String credential);
    }

    /** 延迟探针（ADR-0253）：返回毫秒延迟；-1 表示不可达。 */
    @FunctionalInterface
    public interface LatencyProbe {
        long latencyMillis(String endpoint, long timeoutMillis);
    }

    /** 抖动探针（ADR-0260）：返回毫秒抖动；-1 表示不可测。 */
    @FunctionalInterface
    public interface JitterProbe {
        long jitterMillis(String endpoint, long timeoutMillis);
    }

    /** v7 网络握手结果：可达性 + 认证 + 权限 + 配额 + 延迟 + 抖动。 */
    public record NetworkProbeResult(String target, Mode mode,
                                     boolean reachable,
                                     boolean credentialValid,
                                     boolean permissionAllowed,
                                     boolean quotaOk,
                                     long latencyMillis,
                                     long jitterMillis,
                                     boolean degraded,
                                     String detail) {
        public boolean ok() {
            return reachable && credentialValid
                    && permissionAllowed && quotaOk && !degraded;
        }
    }

    /** 真实 HTTP 探针（ADR-0225 + v6.5.2 P1-32）：GET 端点，2xx/3xx/4xx 视为可达；按次关闭 HttpClient 且保留中断位。 */
    public static EndpointProber realHttpProber(long timeoutMillis) {
        long safeTimeout = Math.max(100L, timeoutMillis);
        return (endpoint, timeout) -> {
            long effective = timeout > 0 ? timeout : safeTimeout;
            try (java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofMillis(effective))
                    .build()) {
                var request = java.net.http.HttpRequest
                        .newBuilder()
                        .uri(java.net.URI.create(endpoint))
                        .timeout(java.time.Duration.ofMillis(effective))
                        .GET().build();
                var response = client.send(request,
                        java.net.http.HttpResponse.BodyHandlers
                                .discarding());
                return response.statusCode() >= 200
                        && response.statusCode() < 500;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            } catch (java.io.IOException | IllegalArgumentException | SecurityException ignored) {
                return false;
            }
        };
    }

    /** 真实认证验证器：凭据非空视为可握手（真实签名由 Runner 注入）。 */
    public static AuthVerifier realAuthVerifier() {
        return (endpoint, credential) -> credential != null
                && !credential.isBlank();
    }

    /** 认证握手探测：连通性 + 认证有效性，失败降级登记。 */
    public ProbeResult probeAuthenticated(
            String target, String endpoint, String credential,
            EndpointProber transport, AuthVerifier auth) {
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException(
                    "target required");
        }
        if (transport == null || auth == null) {
            throw new IllegalArgumentException(
                    "transport and auth required");
        }
        boolean reachable = endpoint != null
                && !endpoint.isBlank()
                && transport.reachable(endpoint, timeoutMillis);
        boolean authenticated = auth.valid(endpoint, credential);
        boolean ok = reachable && authenticated;
        if (!ok) {
            registerFailure(target,
                    reachable ? "authentication failed"
                            : "endpoint unreachable or missing");
        }
        return new ProbeResult(target, Mode.REAL, reachable,
                authenticated, !ok,
                ok ? "reachable and authenticated"
                        : "degraded: " + (reachable
                        ? "authentication failed"
                        : "endpoint unreachable or missing"));
    }

    /** 带权限校验的网络握手：可达性 + 认证 + 权限。 */
    public ProbeResult probeWithPermission(
            String target, String endpoint, String credential,
            EndpointProber transport, AuthVerifier auth,
            PermissionCheck permission) {
        if (transport == null || auth == null
                || permission == null) {
            throw new IllegalArgumentException(
                    "transport, auth and permission required");
        }
        ProbeResult base = probeAuthenticated(target,
                endpoint, credential, transport, auth);
        if (!base.ok()) {
            return base;
        }
        boolean allowed = permission.allowed(endpoint,
                credential);
        if (!allowed) {
            registerFailure(target, "permission denied");
            return new ProbeResult(target, Mode.REAL, true,
                    false, true,
                    "degraded: permission denied");
        }
        return new ProbeResult(target, Mode.REAL, true, true,
                false, "reachable, authenticated and authorized");
    }

    /** 带配额校验的网络握手：可达性 + 认证 + 权限 + 配额。 */
    public ProbeResult probeWithQuota(
            String target, String endpoint, String credential,
            EndpointProber transport, AuthVerifier auth,
            PermissionCheck permission, QuotaCheck quota) {
        if (quota == null) {
            throw new IllegalArgumentException(
                    "quota required");
        }
        ProbeResult base = probeWithPermission(target,
                endpoint, credential, transport, auth,
                permission);
        if (!base.ok()) {
            return base;
        }
        boolean withinQuota = quota.withinQuota(endpoint,
                credential);
        if (!withinQuota) {
            registerFailure(target, "quota exceeded");
            return new ProbeResult(target, Mode.REAL, true,
                    false, true,
                    "degraded: quota exceeded");
        }
        return new ProbeResult(target, Mode.REAL, true, true,
                false,
                "reachable, authenticated, authorized "
                        + "and within quota");
    }

    /** 带延迟探测的网络握手：可达性 + 认证 + 权限 + 配额 + 延迟。 */
    public ProbeResult probeWithLatency(
            String target, String endpoint, String credential,
            EndpointProber transport, AuthVerifier auth,
            PermissionCheck permission, QuotaCheck quota,
            LatencyProbe latency, long maxLatencyMillis) {
        if (latency == null || maxLatencyMillis < 0) {
            throw new IllegalArgumentException(
                    "latency required and maxLatency must be "
                            + "non-negative");
        }
        ProbeResult base = probeWithQuota(target, endpoint,
                credential, transport, auth, permission, quota);
        if (!base.ok()) {
            return base;
        }
        long observed = latency.latencyMillis(endpoint,
                timeoutMillis);
        if (observed < 0 || observed > maxLatencyMillis) {
            registerFailure(target,
                    "latency " + observed + "ms exceeds limit "
                            + maxLatencyMillis + "ms");
            return new ProbeResult(target, Mode.REAL, true,
                    false, true,
                    "degraded: latency exceeds limit");
        }
        return new ProbeResult(target, Mode.REAL, true, true,
                false,
                "reachable, authenticated, authorized, within "
                        + "quota and latency " + observed + "ms");
    }

    /** v7 网络握手矩阵：六项检查 + 失败登记 + 自动降级。 */
    public NetworkProbeResult probeNetworkV7(
            String target, String endpoint, String credential,
            EndpointProber transport, AuthVerifier auth,
            PermissionCheck permission, QuotaCheck quota,
            LatencyProbe latency, JitterProbe jitter,
            long maxLatencyMillis, long maxJitterMillis) {
        if (jitter == null || maxJitterMillis < 0) {
            throw new IllegalArgumentException(
                    "jitter required and maxJitter must be "
                            + "non-negative");
        }
        ProbeResult base = probeWithLatency(target, endpoint,
                credential, transport, auth, permission, quota,
                latency, maxLatencyMillis);
        long observedLatency = latency.latencyMillis(endpoint,
                timeoutMillis);
        if (!base.ok()) {
            return new NetworkProbeResult(target, base.mode(),
                    base.reachable(), base.credentialValid(),
                    false, false, observedLatency, -1, true,
                    base.detail());
        }
        long observedJitter = jitter.jitterMillis(endpoint,
                timeoutMillis);
        if (observedJitter < 0
                || observedJitter > maxJitterMillis) {
            registerFailure(target,
                    "jitter " + observedJitter + "ms exceeds "
                            + "limit " + maxJitterMillis + "ms");
            return new NetworkProbeResult(target, Mode.REAL,
                    true, true, true, true, observedLatency,
                    observedJitter, true,
                    "degraded: jitter exceeds limit");
        }
        return new NetworkProbeResult(target, Mode.REAL, true,
                true, true, true, observedLatency,
                observedJitter, false,
                "v7 network handshake ok: latency "
                        + observedLatency + "ms, jitter "
                        + observedJitter + "ms");
    }

    private final Mode mode;
    private final EndpointProber prober;
    private final long timeoutMillis;
    private final List<ProbeFailure> failures =
            new CopyOnWriteArrayList<>();

    public CredentialProbe(Mode mode, EndpointProber prober,
                           long timeoutMillis) {
        if (mode == null || prober == null
                || timeoutMillis <= 0) {
            throw new IllegalArgumentException(
                    "mode/prober required and timeout must be "
                            + "positive");
        }
        this.mode = mode;
        this.prober = prober;
        this.timeoutMillis = timeoutMillis;
    }

    /** 探测 S3 端点。 */
    public ProbeResult probeS3(S3ObjectStorage storage,
                               String credential) {
        if (storage == null) {
            throw new IllegalArgumentException(
                    "storage required");
        }
        return probe("s3", storage.endpoint(), credential);
    }

    /** 探测 Spot 端点。 */
    public ProbeResult probeSpot(SpotMarketDataSource source,
                                 String credential) {
        if (source == null) {
            throw new IllegalArgumentException(
                    "source required");
        }
        return probe("spot", source.endpoint(), credential);
    }

    /** 通用探测：连通性 + 凭据，失败登记到 failures。 */
    public ProbeResult probe(String target, String endpoint,
                             String credential) {
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException(
                    "target required");
        }
        Mode effective = effectiveMode(endpoint, credential);
        boolean credentialValid = credential != null
                && !credential.isBlank();
        if (effective == Mode.SIMULATED) {
            boolean reachable = credentialValid;
            if (!credentialValid) {
                registerFailure(target,
                        "simulated credential missing");
            }
            return new ProbeResult(target, effective, reachable,
                    credentialValid, !reachable,
                    "simulated endpoint and credential");
        }
        boolean endpointConfigured = endpoint != null
                && !endpoint.isBlank();
        boolean probed = endpointConfigured
                && prober.reachable(endpoint, timeoutMillis);
        boolean reachable = probed && credentialValid;
        if (!endpointConfigured) {
            registerFailure(target, "real endpoint missing");
        } else if (!probed) {
            registerFailure(target, "real endpoint unreachable");
        } else if (!credentialValid) {
            registerFailure(target, "credential missing");
        }
        return new ProbeResult(target, effective, reachable,
                credentialValid, !reachable || !credentialValid,
                !endpointConfigured ? "real endpoint missing"
                        : probed ? "real endpoint reachable"
                        : "real endpoint unreachable");
    }

    private Mode effectiveMode(String endpoint,
                               String credential) {
        if (mode != Mode.AUTO) {
            return mode;
        }
        return endpoint != null && !endpoint.isBlank()
                && credential != null && !credential.isBlank()
                ? Mode.REAL : Mode.SIMULATED;
    }

    private void registerFailure(String target, String detail) {
        failures.add(new ProbeFailure(target, detail,
                System.currentTimeMillis()));
    }

    public List<ProbeFailure> failures() {
        return List.copyOf(failures);
    }

    public boolean degraded() {
        return !failures.isEmpty();
    }
}
