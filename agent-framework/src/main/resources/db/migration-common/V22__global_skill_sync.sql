CREATE TABLE IF NOT EXISTS ${table_prefix}global_skill_sync (
  sync_key            VARCHAR(255) NOT NULL PRIMARY KEY,
  package_version     VARCHAR(128) NOT NULL DEFAULT '',
  skill_revision      BIGINT       NOT NULL DEFAULT 0,
  deleted_skills_json MEDIUMTEXT   NULL,
  updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
