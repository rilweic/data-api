-- Data API Platform — Initial Schema (MySQL 8.0+)
-- Strictly follows docs/architecture.md and ADR-0001..0008

CREATE TABLE sys_user (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username        VARCHAR(64)  NOT NULL,
    password_hash   VARCHAR(128) NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    email           VARCHAR(128) NULL,
    sso_provider    VARCHAR(32)  NULL,
    sso_subject     VARCHAR(128) NULL,
    platform_role   VARCHAR(32)  NOT NULL DEFAULT 'USER',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_by      BIGINT       NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted         TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_sys_user_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE workspace (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code            VARCHAR(64)  NOT NULL,
    name            VARCHAR(128) NOT NULL,
    description     VARCHAR(512) NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_by      BIGINT       NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted         TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_workspace_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE workspace_member (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    workspace_id    BIGINT       NOT NULL,
    user_id         BIGINT       NOT NULL,
    role            VARCHAR(32)  NOT NULL,
    created_by      BIGINT       NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted         TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_ws_member (workspace_id, user_id),
    KEY idx_ws_member_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE physical_endpoint (
    id                      BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    fingerprint             VARCHAR(256) NOT NULL,
    type                    VARCHAR(32)  NOT NULL,
    name                    VARCHAR(128) NOT NULL,
    max_cluster_concurrent  INT          NOT NULL DEFAULT 40,
    max_cluster_qps         INT          NOT NULL DEFAULT 500,
    dry_run_max_concurrent  INT          NOT NULL DEFAULT 4,
    max_query_execution_ms  INT          NOT NULL DEFAULT 30000,
    status                  VARCHAR(16)  NOT NULL DEFAULT 'ENABLED',
    created_by              BIGINT       NULL,
    created_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted                 TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_physical_endpoint_fp (fingerprint)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE datasource (
    id                      BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    workspace_id            BIGINT       NOT NULL,
    physical_endpoint_id    BIGINT       NOT NULL,
    code                    VARCHAR(64)  NOT NULL,
    name                    VARCHAR(128) NOT NULL,
    type                    VARCHAR(32)  NOT NULL,
    endpoint_config         JSON         NOT NULL,
    username                VARCHAR(128) NULL,
    secret_ciphertext       TEXT         NULL,
    secret_key_version      VARCHAR(32)  NOT NULL DEFAULT 'v1',
    allowed_datasets        JSON         NOT NULL,
    budget_config           JSON         NOT NULL,
    policy_epoch            BIGINT       NOT NULL DEFAULT 1,
    status                  VARCHAR(16)  NOT NULL DEFAULT 'ENABLED',
    last_health_check_at    DATETIME(3)  NULL,
    last_health_status      VARCHAR(32)  NULL,
    created_by              BIGINT       NULL,
    created_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted                 TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_ds_ws_code (workspace_id, code),
    KEY idx_ds_physical_endpoint (physical_endpoint_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE dataset_metadata (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    datasource_id   BIGINT       NOT NULL,
    dataset_name    VARCHAR(128) NOT NULL,
    dataset_type    VARCHAR(32)  NOT NULL,
    schema_snapshot JSON         NOT NULL,
    schema_hash     VARCHAR(64)  NOT NULL,
    synced_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_dataset_ds_name (datasource_id, dataset_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE data_api (
    id                  BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    workspace_id        BIGINT       NOT NULL,
    code                VARCHAR(64)  NOT NULL,
    name                VARCHAR(128) NOT NULL,
    description         VARCHAR(512) NULL,
    http_method         VARCHAR(16)  NOT NULL,
    api_path            VARCHAR(256) NOT NULL,
    access_level        VARCHAR(16)  NOT NULL DEFAULT 'RESTRICTED',
    first_published_at  DATETIME(3)  NULL,
    drift_status        VARCHAR(32)  NOT NULL DEFAULT 'NORMAL',
    drift_detail        JSON         NULL,
    created_by          BIGINT       NULL,
    created_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted             TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_api_ws_route (workspace_id, http_method, api_path),
    UNIQUE KEY uk_api_ws_code (workspace_id, code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE api_version (
    id                  BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    api_id              BIGINT       NOT NULL,
    datasource_id       BIGINT       NOT NULL,
    version_tag         VARCHAR(32)  NOT NULL,
    status              VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
    query_mode          VARCHAR(16)  NOT NULL,
    dataset_name        VARCHAR(128) NULL,
    referenced_datasets JSON         NOT NULL,
    wizard_config       JSON         NULL,
    query_template      MEDIUMTEXT   NULL,
    param_schema        JSON         NULL,
    response_schema     JSON         NULL,
    guardrail_config    JSON         NOT NULL,
    cache_config        JSON         NOT NULL,
    cache_epoch         BIGINT       NOT NULL DEFAULT 1,
    masking_rules       JSON         NULL,
    published_at        DATETIME(3)  NULL,
    published_by        BIGINT       NULL,
    created_by          BIGINT       NULL,
    created_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted             TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_api_ver_tag (api_id, version_tag),
    KEY idx_api_ver_ds (datasource_id),
    KEY idx_api_ver_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE consumer_app (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    app_code        VARCHAR(64)  NOT NULL,
    name            VARCHAR(128) NOT NULL,
    description     VARCHAR(512) NULL,
    owner_user_id   BIGINT       NOT NULL,
    department      VARCHAR(128) NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_by      BIGINT       NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted         TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_consumer_app_code (app_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE app_credential (
    id                      BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    app_id                  BIGINT       NOT NULL,
    app_key                 VARCHAR(64)  NOT NULL,
    app_secret_ciphertext   TEXT         NOT NULL,
    secret_key_version      VARCHAR(32)  NOT NULL DEFAULT 'v1',
    status                  VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    expires_at              DATETIME(3)  NULL,
    last_used_at            DATETIME(3)  NULL,
    created_by              BIGINT       NULL,
    created_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted                 TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_app_cred_key (app_key),
    KEY idx_app_cred_app (app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE subscription (
    id                      BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    app_id                  BIGINT       NOT NULL,
    api_id                  BIGINT       NOT NULL,
    api_version_id          BIGINT       NOT NULL,
    version_tag             VARCHAR(32)  NOT NULL,
    status                  VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    quota_mode              VARCHAR(16)  NOT NULL DEFAULT 'SOFT',
    apply_reason            VARCHAR(512) NULL,
    requested_qps           INT          NULL,
    requested_daily_quota   BIGINT       NULL,
    approved_qps            INT          NULL,
    approved_daily_quota    BIGINT       NULL,
    approved_monthly_quota  BIGINT       NULL,
    approver_id             BIGINT       NULL,
    approval_comment        VARCHAR(512) NULL,
    approved_at             DATETIME(3)  NULL,
    expires_at              DATETIME(3)  NULL,
    created_by              BIGINT       NULL,
    created_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted                 TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_sub_app_ver (app_id, api_version_id),
    KEY idx_sub_api_ver (api_version_id),
    KEY idx_sub_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rate_limit_policy (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    workspace_id    BIGINT       NULL,
    target_type     VARCHAR(32)  NOT NULL,
    target_id       BIGINT       NOT NULL,
    qps_limit       INT          NOT NULL,
    burst_capacity  INT          NOT NULL,
    enabled         TINYINT(1)   NOT NULL DEFAULT 1,
    created_by      BIGINT       NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted         TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_rl_target (target_type, target_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE circuit_breaker_policy (
    id                              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    workspace_id                    BIGINT       NOT NULL,
    target_type                     VARCHAR(32)  NOT NULL,
    target_id                       BIGINT       NOT NULL,
    sliding_window_type             VARCHAR(16)  NOT NULL DEFAULT 'COUNT_BASED',
    sliding_window_size             INT          NOT NULL DEFAULT 20,
    minimum_number_of_calls         INT          NOT NULL DEFAULT 10,
    failure_rate_threshold          DECIMAL(5,2) NOT NULL DEFAULT 50.00,
    slow_call_rate_threshold        DECIMAL(5,2) NULL,
    slow_call_duration_ms           INT          NULL,
    wait_duration_in_open_ms        INT          NOT NULL DEFAULT 30000,
    permitted_calls_in_half_open    INT          NOT NULL DEFAULT 5,
    fallback_type                   VARCHAR(32)  NOT NULL DEFAULT 'FAIL_FAST',
    fallback_payload                TEXT         NULL,
    enabled                         TINYINT(1)   NOT NULL DEFAULT 1,
    created_by                      BIGINT       NULL,
    created_at                      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at                      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted                         TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_cb_target (target_type, target_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Transactional gap-free sequence table (FOR UPDATE locked inside mutating transactions; ADR-0008)
CREATE TABLE metadata_sync_sequence (
    id              TINYINT      NOT NULL PRIMARY KEY,
    current_version BIGINT       NOT NULL DEFAULT 0,
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Contiguous change log; version is explicitly assigned from metadata_sync_sequence (NO AUTO_INCREMENT!)
CREATE TABLE metadata_change_log (
    version         BIGINT       NOT NULL PRIMARY KEY,
    domain          VARCHAR(32)  NOT NULL,
    target_id       BIGINT       NOT NULL,
    operation       VARCHAR(16)  NOT NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_mcl_created_at (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Partitioned Access Log (MySQL RANGE partition by TO_DAYS(requested_at))
CREATE TABLE access_log (
    id                   BIGINT       NOT NULL AUTO_INCREMENT,
    request_id           VARCHAR(64)  NOT NULL,
    requested_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    workspace_code       VARCHAR(64)  NULL,
    api_id               BIGINT       NULL,
    api_version_id       BIGINT       NULL,
    api_version_tag      VARCHAR(32)  NULL,
    datasource_id        BIGINT       NULL,
    physical_endpoint_id BIGINT       NULL,
    app_id               BIGINT       NULL,
    cred_id              BIGINT       NULL,
    app_key              VARCHAR(64)  NULL,
    client_ip            VARCHAR(64)  NULL,
    http_method          VARCHAR(16)  NULL,
    request_path         VARCHAR(256) NULL,
    http_status          INT          NOT NULL,
    error_code           VARCHAR(64)  NULL,
    governance_outcome   VARCHAR(48)  NOT NULL,
    quota_charged        TINYINT(1)   NOT NULL DEFAULT 0,
    total_latency_ms     INT          NOT NULL DEFAULT 0,
    query_latency_ms     INT          NOT NULL DEFAULT 0,
    row_count            INT          NOT NULL DEFAULT 0,
    error_message        VARCHAR(512) NULL,
    PRIMARY KEY (id, requested_at),
    KEY idx_al_request_id (request_id),
    KEY idx_al_ws_time (workspace_code, requested_at),
    KEY idx_al_app_time (app_id, requested_at),
    KEY idx_al_api_time (api_id, requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
PARTITION BY RANGE (TO_DAYS(requested_at)) (
    PARTITION p_initial VALUES LESS THAN (TO_DAYS('2027-01-01')),
    PARTITION p_future  VALUES LESS THAN MAXVALUE
);

-- Seed initial sequence row, default super admin (password: admin123, BCrypt) and default workspace
INSERT INTO metadata_sync_sequence (id, current_version) VALUES (1, 0);

INSERT INTO sys_user (id, username, password_hash, display_name, email, platform_role, status)
VALUES (1, 'admin', '$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy', '系统管理员', 'admin@data-api.local', 'SUPER_ADMIN', 'ACTIVE');

INSERT INTO workspace (id, code, name, description, status, created_by)
VALUES (1, 'default', '默认工作空间', '平台初始化默认工作空间', 'ACTIVE', 1);

INSERT INTO workspace_member (workspace_id, user_id, role, created_by)
VALUES (1, 1, 'WORKSPACE_ADMIN', 1);
