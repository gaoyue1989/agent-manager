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

SET @ddl_uc_updated_at = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}ui_context'
     AND INDEX_NAME = 'idx_uc_updated_at') = 0,
  'ALTER TABLE ${table_prefix}ui_context ADD KEY idx_uc_updated_at (updated_at)',
  'SELECT 1');
PREPARE stmt_uc_updated_at FROM @ddl_uc_updated_at;
EXECUTE stmt_uc_updated_at;
DEALLOCATE PREPARE stmt_uc_updated_at;

SET @ddl_fa_origin_created_at = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}file_asset'
     AND INDEX_NAME = 'idx_fa_origin_created_at') = 0,
  'ALTER TABLE ${table_prefix}file_asset ADD KEY idx_fa_origin_created_at (origin, created_at)',
  'SELECT 1');
PREPARE stmt_fa_origin_created_at FROM @ddl_fa_origin_created_at;
EXECUTE stmt_fa_origin_created_at;
DEALLOCATE PREPARE stmt_fa_origin_created_at;
