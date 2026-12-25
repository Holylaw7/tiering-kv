package io.tieringkv.command;

import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.ByteArrayKey;

import java.util.List;

/** WATCH key...：记录被观察键防 ABA 版本令牌（ADR-0290 + v7.3.3 M2-P1-05）。 */
public final class WatchCommand implements Command {

    @Override
    public String name() {
        return "watch";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.isEmpty()) {
            return RespError.wrongArity(name());
        }
        ConnectionContext context = ConnectionContext.current();
        if (context != null) {
            if (context.inMulti()) {
                return new RespError("ERR WATCH inside MULTI is not allowed");
            }
            for (byte[] key : args) {
                long token = storage.watchTokenOf(key);
                context.watch(new ByteArrayKey(key), token);
            }
        }
        return new RespSimpleString("OK");
    }
}
