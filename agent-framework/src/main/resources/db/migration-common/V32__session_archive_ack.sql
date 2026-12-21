CREATE TABLE IF NOT EXISTS ${table_prefix}session_archive_ack (
    session_id VARCHAR(255) NOT NULL PRIMARY KEY,
    ack_id BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
