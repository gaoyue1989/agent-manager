SET @ddl_sm_created_at = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}session_message'
     AND INDEX_NAME = 'idx_sm_created_at') = 0,
  'ALTER TABLE ${table_prefix}session_message ADD KEY idx_sm_created_at (created_at)',
  'SELECT 1');
PREPARE stmt_sm_created_at FROM @ddl_sm_created_at;
EXECUTE stmt_sm_created_at;
DEALLOCATE PREPARE stmt_sm_created_at;

SET @ddl_su_updated_at = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}session_user'
     AND INDEX_NAME = 'idx_su_updated_at') = 0,
  'ALTER TABLE ${table_prefix}session_user ADD KEY idx_su_updated_at (updated_at)',
  'SELECT 1');
PREPARE stmt_su_updated_at FROM @ddl_su_updated_at;
EXECUTE stmt_su_updated_at;
DEALLOCATE PREPARE stmt_su_updated_at;
