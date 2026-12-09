SET @ddl_sp = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'confirm_context'
     AND COLUMN_NAME = 'system_prompt') = 0,
  'ALTER TABLE confirm_context ADD COLUMN system_prompt MEDIUMTEXT NULL AFTER skills_json',
  'SELECT 1');
PREPARE stmt_sp FROM @ddl_sp;
EXECUTE stmt_sp;
DEALLOCATE PREPARE stmt_sp;
