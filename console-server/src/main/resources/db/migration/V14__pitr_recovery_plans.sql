-- Wave 4 K3-3 (ADR-0378)：PITR 隔离目录离线恢复审批计划审计台账（兼容 MySQL 8 与 H2 MODE=MySQL）
CREATE TABLE IF NOT EXISTS pitr_recovery_plan (
    id                     BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    instance_id            BIGINT       NOT NULL,
    instance_name          VARCHAR(128) NOT NULL,
    base_snapshot_id       VARCHAR(128) NOT NULL,
    target_mode            VARCHAR(16)  NOT NULL,
    target_timestamp_ms    BIGINT       NOT NULL,
    target_data_dir        VARCHAR(512) NOT NULL,
    archive_backend        VARCHAR(32)  NOT NULL,
    archive_location       VARCHAR(512) NOT NULL,
    segments_to_replay     BIGINT       NOT NULL DEFAULT 0,
    clear_barriers_crossed INT          NOT NULL DEFAULT 0,
    vector_scope           VARCHAR(96)  NOT NULL,
    cli_command            TEXT         NOT NULL,
    status                 VARCHAR(24)  NOT NULL,
    approved_by            VARCHAR(64)  NOT NULL,
    note                   VARCHAR(255) NULL,
    created_at             DATETIME(3)  NOT NULL,
    INDEX idx_pitr_plan_instance_created (instance_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
