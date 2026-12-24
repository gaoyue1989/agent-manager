SET @ddl_sb_idle = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}sandbox_binding'
     AND COLUMN_NAME = 'idle_marked_at') = 0,
  'ALTER TABLE ${table_prefix}sandbox_binding ADD COLUMN idle_marked_at DATETIME(3) NULL AFTER updated_at',
  'SELECT 1');
PREPARE stmt_sb_idle FROM @ddl_sb_idle;
EXECUTE stmt_sb_idle;
DEALLOCATE PREPARE stmt_sb_idle;
