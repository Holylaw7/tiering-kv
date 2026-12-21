package io.tieringkv.command;

import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageEngine;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * CLIENT SETNAME/GETNAME/ID/LIST（ADR-0272 + ADR-0404 B2-P1-10）：
 * 绑定 {@link ConnectionContext} 连接级会话态，无上下文时兼容既有单测回落。
 */
public final class ClientCommand implements Command {

    @Override
    public String name() {
        return "client";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.isEmpty()) {
            return RespError.wrongArity(name());
        }
        String sub = CommandUtil.text(args.get(0))
                .toLowerCase(Locale.ROOT);
        ConnectionContext context = ConnectionContext.current();
        switch (sub) {
            case "setname" -> {
                if (args.size() != 2) {
                    return RespError.wrongArity(name());
                }
                String clientName = CommandUtil.text(args.get(1));
                if (!clientName.isEmpty() && !ConnectionContext.isValidClientName(clientName)) {
                    return new RespError(
                            "ERR Client names cannot contain spaces, newlines or special characters.");
                }
                if (context != null) {
                    context.setClientName(clientName);
                }
                return new RespSimpleString("OK");
            }
            case "getname" -> {
                if (args.size() != 1) {
                    return RespError.wrongArity(name());
                }
                if (context == null || context.clientName() == null) {
                    return RespNull.BULK_STRING;
                }
                return new RespBulkString(context.clientName().getBytes(StandardCharsets.UTF_8));
            }
            case "id" -> {
                if (args.size() != 1) {
                    return RespError.wrongArity(name());
                }
                return new RespInteger(context != null ? context.id() : 0L);
            }
            case "list" -> {
                if (args.size() != 1) {
                    return RespError.wrongArity(name());
                }
                Collection<ConnectionContext> active = ConnectionContext.activeConnections();
                if (active.isEmpty() && context != null) {
                    active = List.of(context);
                }
                long now = System.currentTimeMillis();
                StringBuilder sb = new StringBuilder();
                for (ConnectionContext c : active) {
                    long ageSec = Math.max(0L, (now - c.connectedAtMillis()) / 1000L);
                    String name = c.clientName() == null ? "" : c.clientName();
                    sb.append("id=").append(c.id())
                            .append(" addr=").append(c.remoteAddress())
                            .append(" name=").append(name)
                            .append(" age=").append(ageSec)
                            .append(" db=0")
                            .append(" sub=").append(c.channelSubscriptionCount())
                            .append(" psub=").append(c.patternSubscriptionCount())
                            .append(" cmd=").append(c.lastCommandName())
                            .append('\n');
                }
                return new RespBulkString(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            default -> {
                return new RespError("ERR unknown subcommand '"
                        + sub + "'");
            }
        }
    }
}
