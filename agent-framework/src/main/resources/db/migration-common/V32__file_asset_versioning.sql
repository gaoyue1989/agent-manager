SET @ddl_fa_hash = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}file_asset'
     AND COLUMN_NAME = 'content_hash') = 0,
  'ALTER TABLE ${table_prefix}file_asset ADD COLUMN content_hash CHAR(64) NULL AFTER workspace_path',
  'SELECT 1');
PREPARE stmt_fa_hash FROM @ddl_fa_hash;
EXECUTE stmt_fa_hash;
DEALLOCATE PREPARE stmt_fa_hash;

SET @ddl_fa_ver = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}file_asset'
     AND COLUMN_NAME = 'version') = 0,
  'ALTER TABLE ${table_prefix}file_asset ADD COLUMN version INT NOT NULL DEFAULT 1 AFTER content_hash',
  'SELECT 1');
PREPARE stmt_fa_ver FROM @ddl_fa_ver;
EXECUTE stmt_fa_ver;
DEALLOCATE PREPARE stmt_fa_ver;

SET @ddl_fa_sup = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}file_asset'
     AND COLUMN_NAME = 'superseded_by') = 0,
  'ALTER TABLE ${table_prefix}file_asset ADD COLUMN superseded_by VARCHAR(36) NULL AFTER version',
  'SELECT 1');
PREPARE stmt_fa_sup FROM @ddl_fa_sup;
EXECUTE stmt_fa_sup;
DEALLOCATE PREPARE stmt_fa_sup;

SET @ddl_fa_idx = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}file_asset'
     AND INDEX_NAME = 'idx_session_path') = 0,
  'CREATE INDEX idx_session_path ON ${table_prefix}file_asset (session_id, workspace_path)',
  'SELECT 1');
PREPARE stmt_fa_idx FROM @ddl_fa_idx;
EXECUTE stmt_fa_idx;
DEALLOCATE PREPARE stmt_fa_idx;
