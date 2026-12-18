SET @ddl_cc_connectors = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}confirm_context'
     AND COLUMN_NAME = 'connectors_json') = 0,
  'ALTER TABLE ${table_prefix}confirm_context ADD COLUMN connectors_json MEDIUMTEXT NULL AFTER system_prompt',
  'SELECT 1');
PREPARE stmt_cc_connectors FROM @ddl_cc_connectors;
EXECUTE stmt_cc_connectors;
DEALLOCATE PREPARE stmt_cc_connectors;
