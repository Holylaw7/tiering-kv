package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SCRIPT / EVAL / EVALSHA 命令族（ADR-0340 + ADR-0404 权衡 3 选项 1）：
 * 无 Lua 运行时下对 {@code EVAL}/{@code EVALSHA}/{@code SCRIPT LOAD} 保持一致的诚实 Fail-Fast 语义，
 * 并移除无界内存脚本缓存；{@code SCRIPT EXISTS} 返回全 0、{@code SCRIPT FLUSH} 返回 OK。
 */
public final class ScriptCommand implements Command {

    public static final String NOT_AVAILABLE =
            "ERR scripting engine not available in this build "
                    + "(no Lua runtime)";

    private final String name;

    public ScriptCommand(String name) {
        this.name = name;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (name.equals("eval") || name.equals("evalsha")) {
            return new RespError(NOT_AVAILABLE);
        }
        if (args.isEmpty()) {
            return RespError.wrongArity(name());
        }
        String subcommand = text(args.get(0))
                .toLowerCase(Locale.ROOT);
        return switch (subcommand) {
            case "load" -> load(args);
            case "exists" -> exists(args);
            case "flush" -> flush(args);
            default -> new RespError(
                    "ERR Unknown SCRIPT subcommand");
        };
    }

    private RespValue load(List<byte[]> args) {
        if (args.size() != 2) {
            return RespError.wrongArity(name());
        }
        return new RespError(NOT_AVAILABLE);
    }

    private RespValue exists(List<byte[]> args) {
        if (args.size() < 2) {
            return RespError.wrongArity(name());
        }
        List<RespValue> flags = new ArrayList<>(args.size() - 1);
        for (int i = 1; i < args.size(); i++) {
            flags.add(new RespInteger(0));
        }
        return new RespArray(flags);
    }

    private RespValue flush(List<byte[]> args) {
        if (args.size() != 1) {
            return RespError.wrongArity(name());
        }
        return new RespSimpleString("OK");
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.UTF_8);
    }
}
