package io.tieringkv.command;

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

/**
 * AUTH [username] password：绑定当前连接上下文的已认证主体。
 */
public final class AuthCommand implements Command {

    private static final Logger LOG = LoggerFactory.getLogger(AuthCommand.class);

    private final AclPolicy aclPolicy;
    private final AuthFailureLogLimiter failureLogLimiter;

    public AuthCommand(AclPolicy aclPolicy) {
        this(aclPolicy, AuthFailureLogLimiter.shared());
    }

    AuthCommand(AclPolicy aclPolicy, AuthFailureLogLimiter failureLogLimiter) {
        this.aclPolicy = Objects.requireNonNull(aclPolicy, "aclPolicy");
        this.failureLogLimiter = failureLogLimiter == null ? AuthFailureLogLimiter.shared() : failureLogLimiter;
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
            failureLogLimiter.logAuthFailure(LOG, "RESP AUTH authentication failed",
                    ctx == null ? 0L : ctx.id(), username);
            return new RespError("WRONGPASS invalid username-password pair or user is disabled.");
        }
        ConnectionContext context = ConnectionContext.current();
        if (context != null) {
            context.setAuthenticatedUser(username);
        }
        return new RespSimpleString("OK");
    }
}
