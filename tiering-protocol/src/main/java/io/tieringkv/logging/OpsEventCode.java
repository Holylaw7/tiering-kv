package io.tieringkv.logging;

/**
 * 运维日志可扩展事件码骨架（v7.3.4 Phase 1）：
 * 覆盖 {@code STORAGE_*}、{@code NET_BUDGET_*}、{@code AUTH_*}、{@code LIFECYCLE_*} 四大类核心故障与边界事件。
 */
public enum OpsEventCode {

    GENERAL("core", "GENERAL"),

    // 1. 存储层故障与慢盘事件（STORAGE_*）
    STORAGE_WAL_ROTATE_FAIL("wal", "STORAGE"),
    STORAGE_FSYNC_SLOW("wal", "STORAGE"),
    STORAGE_MANIFEST_COMMIT_FAIL("storage", "STORAGE"),
    STORAGE_COMPACTION_FAIL("storage", "STORAGE"),

    // 2. 网络预算、背压与慢查询事件（NET_BUDGET_*）
    NET_BUDGET_SOFT_EXCEEDED("net", "NET_BUDGET"),
    NET_BUDGET_HARD_KICK("net", "NET_BUDGET"),
    NET_BACKPRESSURE_STATE_CHANGE("net", "NET_BUDGET"),
    NET_SLOW_CMD("net", "NET_BUDGET"),

    // 3. 认证、授权与路径防护事件（AUTH_*）
    AUTH_LOGIN_FAIL("auth", "AUTH"),
    AUTH_APIKEY_DENIED("auth", "AUTH"),
    AUTH_PATH_BLOCKED("auth", "AUTH"),

    // 4. 启动守卫与优雅停机生命周期事件（LIFECYCLE_*）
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
