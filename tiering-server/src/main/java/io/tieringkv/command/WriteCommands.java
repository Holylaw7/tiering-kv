package io.tieringkv.command;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 写命令判定（TD-083 + v7.3.3 Wave 2 Step 2.3）：
 * 已注册命令统一由 {@link CommandMetadataRegistry} 单一事实源驱动，
 * 未知自定义命令保留保守启发式兜底，确保内存超限时读命令与释放型命令放行、增量写拒绝。
 */
public final class WriteCommands {

    private static final Set<String> FREEING;

    static {
        Set<String> freeing = new LinkedHashSet<>();
        for (CommandMetadata meta : CommandMetadataRegistry.all().values()) {
            if (meta.isFreeingWrite()) {
                freeing.add(meta.name());
            }
        }
        FREEING = Collections.unmodifiableSet(freeing);
    }

    private static final String[] HINTS = {
            "set", "add", "del", "rem", "push", "pop", "incr", "decr",
            "trim", "expire", "persist", "flush", "append"
    };

    /** 供测试与文档使用：内存超限时仍放行的写命令。 */
    public static Set<String> freeingCommands() {
        return FREEING;
    }

    private WriteCommands() {
    }

    public static boolean isWrite(String commandName) {
        if (commandName == null) {
            return false;
        }
        CommandMetadata meta = CommandMetadataRegistry.find(commandName);
        if (meta != null) {
            return meta.isWrite();
        }
        String name = commandName.toLowerCase(Locale.ROOT);
        for (String hint : HINTS) {
            if (name.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    /** 内存超限时是否应拒绝：写命令减去"释放型"写命令。 */
    public static boolean isRejectedUnderPressure(String commandName) {
        if (commandName == null) {
            return false;
        }
        CommandMetadata meta = CommandMetadataRegistry.find(commandName);
        if (meta != null) {
            return meta.isRejectedUnderOom();
        }
        return isWrite(commandName);
    }
}
