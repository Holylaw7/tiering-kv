package io.tieringkv.agentmemory.api;

import java.util.Locale;

/** 记忆记录类型（稳定磁盘编码 0..3，禁止修改既有枚举值）。 */
public enum MemoryKind {
    WORKING((byte) 0, "working"),
    EPISODIC((byte) 1, "episodic"),
    SEMANTIC((byte) 2, "semantic"),
    PROFILE((byte) 3, "profile");

    private final byte code;
    private final String apiName;

    MemoryKind(byte code, String apiName) {
        this.code = code;
        this.apiName = apiName;
    }

    public byte code() {
        return code;
    }

    public String apiName() {
        return apiName;
    }

    public static MemoryKind fromCode(byte code) {
        return switch (code) {
            case 0 -> WORKING;
            case 1 -> EPISODIC;
            case 2 -> SEMANTIC;
            case 3 -> PROFILE;
            default -> throw new IllegalArgumentException("unknown MemoryKind code: " + code);
        };
    }

    public static MemoryKind parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("kind must be one of: working, episodic, semantic, profile");
        }
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "working" -> WORKING;
            case "episodic" -> EPISODIC;
            case "semantic" -> SEMANTIC;
            case "profile" -> PROFILE;
            default -> throw new IllegalArgumentException(
                    "kind must be one of: working, episodic, semantic, profile");
        };
    }
}
