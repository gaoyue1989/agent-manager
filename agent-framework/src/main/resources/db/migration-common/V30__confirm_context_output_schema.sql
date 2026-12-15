SET @ddl_cc_output_schema = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}confirm_context'
     AND COLUMN_NAME = 'output_schema') = 0,
  'ALTER TABLE ${table_prefix}confirm_context ADD COLUMN output_schema MEDIUMTEXT NULL AFTER system_prompt',
  'SELECT 1');
PREPARE stmt_cc_output_schema FROM @ddl_cc_output_schema;
EXECUTE stmt_cc_output_schema;
DEALLOCATE PREPARE stmt_cc_output_schema;
