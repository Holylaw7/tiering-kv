package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** COMMAND COUNT/INFO：注册表命令元数据（ADR-0272 + v7.3.3 单一事实源收口）。 */
public final class CommandCommand implements Command {

    private final Supplier<CommandRegistry> registrySupplier;

    public CommandCommand(CommandRegistry registry) {
        this(() -> registry);
    }

    public CommandCommand(Supplier<CommandRegistry> registrySupplier) {
        if (registrySupplier == null) {
            throw new IllegalArgumentException("registrySupplier required");
        }
        this.registrySupplier = registrySupplier;
    }

    @Override
    public String name() {
        return "command";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        if (args.isEmpty()) {
            return RespError.wrongArity(name());
        }
        CommandRegistry registry = registrySupplier.get();
        String sub = CommandUtil.text(args.get(0))
                .toLowerCase(java.util.Locale.ROOT);
        switch (sub) {
            case "count" -> {
                return new RespInteger(registry.size());
            }
            case "info" -> {
                List<RespValue> result = new ArrayList<>();
                for (int i = 1; i < args.size(); i++) {
                    String commandName = CommandUtil.text(args.get(i))
                            .toLowerCase(java.util.Locale.ROOT);
                    Object[] meta = metadataFor(registry, commandName);
                    if (meta == null) {
                        result.add(RespNull.ARRAY);
                    } else {
                        result.add(new RespArray(List.of(
                                new RespBulkString(CommandUtil.bytes(
                                        commandName)),
                                new RespInteger((int) meta[0]),
                                new RespArray(List.of(
                                        new RespBulkString(
                                                CommandUtil.bytes(
                                                        (String) meta[1])))),
                                new RespInteger((int) meta[2]),
                                new RespInteger((int) meta[3]),
                                new RespInteger((int) meta[4]))));
                    }
                }
                return new RespArray(result);
            }
            default -> {
                return new RespError("ERR unknown subcommand '"
                        + sub + "'");
            }
        }
    }

    private static Object[] metadataFor(CommandRegistry registry, String commandName) {
        if (registry == null || registry.find(commandName) == null) {
            return null;
        }
        CommandMetadata meta = CommandMetadataRegistry.find(commandName);
        if (meta != null) {
            return new Object[]{
                    meta.commandInfoArity(),
                    meta.commandInfoFlag(),
                    meta.commandInfoFirstKey(),
                    meta.commandInfoLastKey(),
                    meta.commandInfoKeyStep()
            };
        }
        return new Object[]{-2, "write", 1, 1, 1};
    }
}
