package io.tieringkv.command;

import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;

import java.util.List;

/** SELECT index（ADR-0404 B2-P1-10）：单逻辑库兼容，仅接受 DB 0。 */
public final class SelectCommand implements Command {

    @Override
    public String name() {
        return "select";
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        if (args.size() != 1) {
            return RespError.wrongArity(name());
        }
        final long dbIndex;
        try {
            dbIndex = CommandUtil.parseLong(args.get(0));
        } catch (NumberFormatException e) {
            return new RespError(CommandUtil.NOT_INTEGER);
        }
        if (dbIndex != 0L) {
            return new RespError("ERR DB index is out of range");
        }
        return new RespSimpleString("OK");
    }
}
