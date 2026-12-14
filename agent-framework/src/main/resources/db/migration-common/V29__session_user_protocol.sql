SET @ddl_su_protocol = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}session_user'
     AND COLUMN_NAME = 'protocol') = 0,
  'ALTER TABLE ${table_prefix}session_user ADD COLUMN protocol VARCHAR(16) NOT NULL DEFAULT ''native'' AFTER model',
  'SELECT 1');
PREPARE stmt_su_protocol FROM @ddl_su_protocol;
EXECUTE stmt_su_protocol;
DEALLOCATE PREPARE stmt_su_protocol;
