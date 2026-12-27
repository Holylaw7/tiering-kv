package io.tieringkv.webconsole.observability;

/**
 * 控制台侧运维事件码骨架（v7.3.4 Phase 1），与内核 {@code io.tieringkv.logging.OpsEventCode} 保持严格同契约。
 */
public enum OpsEventCode {

    GENERAL("console", "GENERAL"),

    // 1. 存储层（用于查询与枚举元数据对齐）
    STORAGE_WAL_ROTATE_FAIL("wal", "STORAGE"),
    STORAGE_FSYNC_SLOW("wal", "STORAGE"),
    STORAGE_MANIFEST_COMMIT_FAIL("storage", "STORAGE"),
    STORAGE_COMPACTION_FAIL("storage", "STORAGE"),

    // 2. 网络预算与慢查询
    NET_BUDGET_SOFT_EXCEEDED("net", "NET_BUDGET"),
    NET_BUDGET_HARD_KICK("net", "NET_BUDGET"),
    NET_BACKPRESSURE_STATE_CHANGE("net", "NET_BUDGET"),
    NET_SLOW_CMD("net", "NET_BUDGET"),

    // 3. 认证与路径安全
    AUTH_LOGIN_FAIL("auth", "AUTH"),
    AUTH_APIKEY_DENIED("auth", "AUTH"),
    AUTH_PATH_BLOCKED("auth", "AUTH"),

    // 4. 启动守卫与优雅停机
    LIFECYCLE_BOOT_GUARD_FAIL("lifecycle", "LIFECYCLE"),
    LIFECYCLE_SHUTDOWN_DRAIN_START("lifecycle", "LIFECYCLE"),
    LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT("lifecycle", "LIFECYCLE");

    private final String defaultModule;
    private final String category;

    OpsEventCode(String defaultModule, String category) {
        this.defaultModule = defaultModule;
        this.category = category;
    }

    public String defaultModule() {
        return defaultModule;
    }

    public String category() {
        return category;
    }
}
