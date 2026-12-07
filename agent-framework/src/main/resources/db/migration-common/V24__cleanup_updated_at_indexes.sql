SET @ddl_af_updated_at = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}agent_fs'
     AND INDEX_NAME = 'idx_af_updated_at') = 0,
  'ALTER TABLE ${table_prefix}agent_fs ADD KEY idx_af_updated_at (updated_at)',
  'SELECT 1');
PREPARE stmt_af_updated_at FROM @ddl_af_updated_at;
EXECUTE stmt_af_updated_at;
DEALLOCATE PREPARE stmt_af_updated_at;

SET @ddl_as_updated_at = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}agent_state'
     AND INDEX_NAME = 'idx_as_updated_at') = 0,
  'ALTER TABLE ${table_prefix}agent_state ADD KEY idx_as_updated_at (updated_at)',
  'SELECT 1');
PREPARE stmt_as_updated_at FROM @ddl_as_updated_at;
EXECUTE stmt_as_updated_at;
DEALLOCATE PREPARE stmt_as_updated_at;
