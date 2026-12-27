package io.tieringkv.command;

import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AUTH [username] password：绑定当前连接上下文的已认证主体。
 */
public final class AuthCommand implements Command {

    private static final Logger LOG = LoggerFactory.getLogger(AuthCommand.class);
    private static final long FAIL_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);
    private static final AtomicLong LAST_FAIL_LOG_NANOS = new AtomicLong(0L);
    private static final AtomicLong SUPPRESSED_FAIL_LOGS = new AtomicLong(0L);

    private final AclPolicy aclPolicy;

    public AuthCommand(AclPolicy aclPolicy) {
        this.aclPolicy = Objects.requireNonNull(aclPolicy, "aclPolicy");
    }

    @Override
    public String name() {
        return "auth";
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        if (args.size() != 1 && args.size() != 2) {
            return RespError.wrongArity(name());
        }
        String username = args.size() == 1
                ? AclPolicy.DEFAULT_USER
                : new String(args.get(0), StandardCharsets.UTF_8);
        String password = new String(args.get(args.size() - 1), StandardCharsets.UTF_8);
        if (!aclPolicy.authenticate(username, password)) {
            ConnectionContext ctx = ConnectionContext.current();
            logAuthFailure(ctx == null ? 0L : ctx.id(), username);
            return new RespError("WRONGPASS invalid username-password pair or user is disabled.");
        }
        ConnectionContext context = ConnectionContext.current();
        if (context != null) {
            context.setAuthenticatedUser(username);
        }
        return new RespSimpleString("OK");
    }

    private static void logAuthFailure(long connId, String username) {
        long now = System.nanoTime();
        long prev = LAST_FAIL_LOG_NANOS.get();
        if (prev != 0L && (now - prev) < FAIL_LOG_INTERVAL_NANOS) {
            SUPPRESSED_FAIL_LOGS.incrementAndGet();
            return;
        }
        if (LAST_FAIL_LOG_NANOS.compareAndSet(prev, now)) {
            long suppressed = SUPPRESSED_FAIL_LOGS.getAndSet(0L);
            OpsStructuredLog.warn(LOG, OpsEventCode.AUTH_LOGIN_FAIL,
                    "RESP AUTH authentication failed",
                    OpsStructuredLog.KV_CONN_ID, connId,
                    "user", username,
                    "suppressed", suppressed);
        } else {
            SUPPRESSED_FAIL_LOGS.incrementAndGet();
        }
    }
}
