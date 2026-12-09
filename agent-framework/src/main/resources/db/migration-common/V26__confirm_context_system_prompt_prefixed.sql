SET @ddl_sp_prefixed = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}confirm_context'
     AND COLUMN_NAME = 'system_prompt') = 0,
  'ALTER TABLE ${table_prefix}confirm_context ADD COLUMN system_prompt MEDIUMTEXT NULL AFTER skills_json',
  'SELECT 1');
PREPARE stmt_sp_prefixed FROM @ddl_sp_prefixed;
EXECUTE stmt_sp_prefixed;
DEALLOCATE PREPARE stmt_sp_prefixed;
