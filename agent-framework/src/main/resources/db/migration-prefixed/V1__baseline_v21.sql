CREATE TABLE IF NOT EXISTS ${table_prefix}agent_state (
  session_id VARCHAR(255) NOT NULL,
  state_key  VARCHAR(255) NOT NULL,
  item_index INT NOT NULL DEFAULT 0,
  state_data LONGTEXT NOT NULL,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  version    BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (session_id, state_key, item_index)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}agent_fs (
  namespace_path VARCHAR(512) NOT NULL,
  item_key       VARCHAR(255) NOT NULL,
  value_json     LONGTEXT NOT NULL,
  version        BIGINT NOT NULL,
  updated_at     BIGINT NOT NULL,
  PRIMARY KEY (namespace_path, item_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}session_user (
  session_id VARCHAR(255) NOT NULL,
  user_id    VARCHAR(255) NOT NULL,
  remark     VARCHAR(512) DEFAULT '',
  model      VARCHAR(128) DEFAULT '',
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (session_id),
  KEY idx_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}confirm_context (
  session_id         VARCHAR(255) NOT NULL,
  confirm_key        VARCHAR(191) NOT NULL DEFAULT 'local',
  tool_calls_json    MEDIUMTEXT NOT NULL,
  skills_json        MEDIUMTEXT NULL,
  remote_task        MEDIUMTEXT NULL,
  reply_id           VARCHAR(64) DEFAULT NULL,
  runtime_session_id VARCHAR(255) DEFAULT NULL,
  runtime_user_id    VARCHAR(255) DEFAULT NULL,
  created_at         DATETIME(3) NOT NULL,
  consumed           TINYINT(1) NOT NULL DEFAULT 0,
  PRIMARY KEY (session_id, confirm_key),
  KEY idx_created_at (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}turn_lease (
  session_id VARCHAR(255) NOT NULL,
  token      CHAR(36) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  PRIMARY KEY (session_id),
  KEY idx_expires_at (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}file_asset (
  id             VARCHAR(36) NOT NULL,
  user_key       VARCHAR(255) NOT NULL,
  session_id     VARCHAR(255) DEFAULT NULL,
  reply_id       VARCHAR(64) DEFAULT NULL,
  file_name      VARCHAR(255) NOT NULL,
  workspace_path VARCHAR(512) DEFAULT NULL,
  mime_type      VARCHAR(128) NOT NULL,
  size           BIGINT NOT NULL,
  storage_type   VARCHAR(16) NOT NULL,
  storage_key    VARCHAR(512) NOT NULL,
  origin         VARCHAR(16) NOT NULL,
  status         VARCHAR(16) NOT NULL DEFAULT 'pending',
  created_at     DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_storage (storage_type, storage_key),
  KEY idx_user_status (user_key, status),
  KEY idx_session (session_id, created_at),
  KEY idx_reply (reply_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}tool_audit_log (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id   VARCHAR(255) NOT NULL,
  tool_name    VARCHAR(255) NOT NULL,
  tool_call_id VARCHAR(64) DEFAULT NULL,
  state        VARCHAR(32) DEFAULT NULL,
  result_state VARCHAR(32) DEFAULT NULL,
  payload_json MEDIUMTEXT,
  created_at   DATETIME(3) NOT NULL,
  KEY idx_session (session_id, id),
  KEY idx_created_at (created_at),
  KEY idx_tool_created (tool_name, created_at),
  KEY idx_tool_call_id (tool_call_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}ui_context (
  session_id         VARCHAR(255) NOT NULL,
  content            MEDIUMTEXT,
  structured_context JSON DEFAULT NULL,
  updated_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}model_config (
  id                VARCHAR(64) NOT NULL PRIMARY KEY,
  name              VARCHAR(128) NOT NULL,
  provider          VARCHAR(32) NOT NULL DEFAULT 'openai',
  model_id          VARCHAR(128) NOT NULL,
  base_url          VARCHAR(512) NOT NULL,
  api_key           VARCHAR(512) DEFAULT NULL,
  temperature       DOUBLE NOT NULL DEFAULT 0.3,
  max_tokens        INT NOT NULL DEFAULT 16384,
  timeout_seconds   INT NOT NULL DEFAULT 120,
  enable_thinking   TINYINT(1) NOT NULL DEFAULT 0,
  reasoning_effort  VARCHAR(16) DEFAULT NULL,
  frequency_penalty DOUBLE DEFAULT NULL,
  context_length    INT NOT NULL DEFAULT 0,
  enabled           TINYINT(1) NOT NULL DEFAULT 1,
  is_default        TINYINT(1) NOT NULL DEFAULT 0,
  is_fallback       TINYINT(1) NOT NULL DEFAULT 0,
  created_at        DATETIME(3) NOT NULL,
  updated_at        DATETIME(3) NOT NULL,
  UNIQUE KEY uk_model_name (name),
  KEY idx_model_is_default (is_default),
  KEY idx_model_is_fallback (is_fallback)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}session_message (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id VARCHAR(255) NOT NULL,
  msg_id     VARCHAR(128) NOT NULL,
  kind       VARCHAR(32) NOT NULL DEFAULT 'message',
  role       VARCHAR(32) DEFAULT NULL,
  reply_id   VARCHAR(64) DEFAULT NULL,
  trace_id   VARCHAR(32) DEFAULT NULL,
  msg_data   LONGTEXT NOT NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_session_msg (session_id, msg_id),
  KEY idx_session_id (session_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}remote_task_registry (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id VARCHAR(191) NOT NULL,
  task_id    VARCHAR(191) NOT NULL,
  service    VARCHAR(191) NOT NULL,
  endpoint   VARCHAR(512) NOT NULL,
  status     VARCHAR(16) NOT NULL DEFAULT 'IN_FLIGHT',
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_session_task (session_id, task_id),
  KEY idx_status_created (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ${table_prefix}turn_intent (
  session_id  VARCHAR(255) NOT NULL,
  reply_id    VARCHAR(64) NOT NULL,
  state       VARCHAR(16) NOT NULL,
  error_text  VARCHAR(1024) DEFAULT NULL,
  created_at  DATETIME(3) NOT NULL,
  expires_at  DATETIME(3) NOT NULL,
  PRIMARY KEY (session_id),
  KEY idx_turn_intent_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}turn_stop (
  session_id   VARCHAR(255) NOT NULL,
  reply_id     VARCHAR(64) NOT NULL,
  requested_by VARCHAR(255) DEFAULT NULL,
  requested_at DATETIME(3) NOT NULL,
  PRIMARY KEY (session_id),
  KEY idx_turn_stop_reply (reply_id),
  KEY idx_turn_stop_requested (requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}sandbox_user (
  user_key      VARCHAR(255) NOT NULL,
  binding_count INT NOT NULL DEFAULT 0,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (user_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ${table_prefix}sandbox_binding (
  id         BIGINT NOT NULL AUTO_INCREMENT,
  user_key   VARCHAR(255) NOT NULL,
  session_id VARCHAR(255) NOT NULL,
  sandbox_id VARCHAR(128) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_sandbox (sandbox_id),
  UNIQUE KEY uk_session (session_id),
  KEY idx_user (user_key, expires_at),
  KEY idx_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ${table_prefix}session_context (
  id            BIGINT NOT NULL AUTO_INCREMENT,
  session_id    VARCHAR(255) NOT NULL,
  context_key   VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
  title         VARCHAR(255) DEFAULT NULL,
  content       MEDIUMTEXT NOT NULL,
  content_chars INT NOT NULL,
  user_id       VARCHAR(255) NOT NULL,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_session_context (session_id, context_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ${table_prefix}skill_state (
  agent_slug VARCHAR(128) NOT NULL,
  skill_name VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
  disabled   BOOLEAN NOT NULL DEFAULT TRUE,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (agent_slug, skill_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
