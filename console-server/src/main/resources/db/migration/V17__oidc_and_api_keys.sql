-- Wave 8A/8B (ADR-0389 / ADR-0390)：企业级 OIDC SSO 与细粒度 API Key 架构（兼容 MySQL 8 与 H2 MODE=MySQL）

ALTER TABLE sys_user ADD COLUMN auth_source VARCHAR(16) NOT NULL DEFAULT 'LOCAL';
ALTER TABLE sys_user ADD COLUMN external_issuer VARCHAR(255) NULL;
ALTER TABLE sys_user ADD COLUMN external_subject VARCHAR(191) NULL;
CREATE UNIQUE INDEX uk_sys_user_external ON sys_user (external_issuer, external_subject);

CREATE TABLE IF NOT EXISTS sys_api_key (
    id             BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name           VARCHAR(64)  NOT NULL,
    description    VARCHAR(255) NULL,
    key_prefix     VARCHAR(16)  NOT NULL,
    key_hash       VARCHAR(64)  NOT NULL,
    scopes         VARCHAR(512) NOT NULL,
    owner_user_id  BIGINT       NOT NULL,
    owner_username VARCHAR(64)  NOT NULL,
    status         TINYINT      NOT NULL DEFAULT 1,
    expires_at     DATETIME(3)  NULL,
    last_used_at   DATETIME(3)  NULL,
    last_used_ip   VARCHAR(64)  NULL,
    revoked_at     DATETIME(3)  NULL,
    revoked_by     VARCHAR(64)  NULL,
    created_at     DATETIME(3)  NOT NULL,
    updated_at     DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_sys_api_key_prefix (key_prefix),
    INDEX idx_sys_api_key_owner_status (owner_user_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sys_oidc_auth_state (
    id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    state_hash    VARCHAR(64)  NOT NULL,
    tx_hash       VARCHAR(64)  NOT NULL,
    nonce         VARCHAR(128) NOT NULL,
    code_verifier VARCHAR(128) NOT NULL,
    redirect_path VARCHAR(255) NOT NULL,
    consumed      TINYINT      NOT NULL DEFAULT 0,
    expires_at    DATETIME(3)  NOT NULL,
    created_at    DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_sys_oidc_state_hash (state_hash),
    INDEX idx_sys_oidc_state_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
