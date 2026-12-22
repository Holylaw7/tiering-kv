package io.tieringkv.memory;

import java.util.Locale;
import java.util.function.Function;

/**
 * cgroup 内存自感知 Autopilot 模式（Innovation A / ADR-0407）：
 * <ul>
 *   <li>{@link #AUTO}（默认）：检测到有限 Linux cgroup v2/v1 内存限额时自动激活启动配额与运行期反压闭环；否则零开销静默跳过；</li>
 *   <li>{@link #ON}：显式强制启用（若无 cgroup 限额则打印 WARN 并平滑退化至 JVM 堆水位兜底，不崩溃）；</li>
 *   <li>{@link #OFF}：完全关闭自动配额与运行期反压（完全保留既有 Profile / YAML 行为）。</li>
 * </ul>
 */
public enum MemoryAutopilotMode {

    AUTO("auto"),
    ON("on"),
    OFF("off");

    public static final String SYSPROP_AUTOPILOT = "tieringkv.memory.autopilot";
    public static final String ENV_AUTOPILOT = "TIERING_MEMORY_AUTOPILOT";

    private final String configName;

    MemoryAutopilotMode(String configName) {
        this.configName = configName;
    }

    public String configName() {
        return configName;
    }

    /** 严格 Fail-Closed 解析，拒绝拼写错误。 */
    public static MemoryAutopilotMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "memory.autopilot must not be blank (expected auto | on | off)");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "auto" -> AUTO;
            case "on" -> ON;
            case "off" -> OFF;
            default -> throw new IllegalArgumentException(
                    "invalid memory.autopilot: " + raw + " (expected auto | on | off)");
        };
    }

    /** 按严格优先级解析：CLI > -D > ENV > YAML > AUTO。 */
    public static MemoryAutopilotMode resolve(
            String cliOverride,
            String yamlOverride,
            Function<String, String> propLookup,
            Function<String, String> envLookup) {
        String raw = firstNonBlank(
                cliOverride,
                propLookup == null ? null : propLookup.apply(SYSPROP_AUTOPILOT),
                envLookup == null ? null : envLookup.apply(ENV_AUTOPILOT),
                yamlOverride);
        return raw == null ? AUTO : parse(raw);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
