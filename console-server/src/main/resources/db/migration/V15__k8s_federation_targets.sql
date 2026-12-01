-- Wave 4 U2 (ADR-0380)：多 Kubernetes 集群联邦目标配置表（兼容 MySQL 8 与 H2 MODE=MySQL）
CREATE TABLE IF NOT EXISTS k8s_federation_target (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    target_key      VARCHAR(64)  NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    region          VARCHAR(64)  NULL,
    environment     VARCHAR(32)  NOT NULL DEFAULT 'prod',
    api_server      VARCHAR(512) NOT NULL,
    namespace       VARCHAR(63)  NOT NULL DEFAULT 'tiering-kv',
    encrypted_token TEXT         NOT NULL,
    ca_cert_pem     TEXT         NULL,
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by      VARCHAR(64)  NOT NULL,
    created_at      DATETIME(3)  NOT NULL,
    updated_at      DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_k8s_target_key (target_key),
    INDEX idx_k8s_target_enabled_env (enabled, environment)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
